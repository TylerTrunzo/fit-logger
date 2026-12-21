package com.fitlogger.obd.scan

/**
 * The steps of a scan, in run order: [DISCOVER], [ENGINE] and [MODULES] for the Honda scan ([ScanKind.MODULES] skips
 * [ENGINE]); [LISTEN] is the only step of the [ScanKind.LISTEN] test.
 */
enum class ScanStep { DISCOVER, ENGINE, MODULES, LISTEN }

/**
 * What a scan run asks. [STANDARD] is the Honda scan (discovery, the engine sweep, the other modules);
 * [CLUSTER_FULL] asks only the instrument cluster (module [ScanPlan.CLUSTER]) for every Mode 22 identifier, to find
 * the odometer. [MODULES] is the shorter module scan: a wider discovery ([ScanPlanSource.moduleDiscovery]) and the
 * smart sweep of every module that answered, without the engine sweep. [MODULES_FULL] is the full module scan: the
 * same wide discovery, then every Mode 22 identifier ([ScanPlanSource.moduleFull]) of every module found except the
 * engine and the cluster, the VSA module last ([ScanPlan.fullSweepModules]). [LISTEN] only listens to the bus
 * ([BusListen]). [dbName] is the `scan_run.kind` value.
 */
enum class ScanKind(val dbName: String) {
    STANDARD("standard"),
    CLUSTER_FULL("cluster_full"),
    MODULES("modules"),

    /** The full module scan: [MODULES]'s discovery, then identifiers 0000 to FFFF of each module found. */
    MODULES_FULL("modules_full"),

    /** The listen-only test ([BusListen]): does the car broadcast its own frames on the OBD port? */
    LISTEN("listen"),
    ;

    companion object {
        /** The kind stored as [db]; null (a run from before kinds existed) and any unknown value are [STANDARD]. */
        fun of(db: String?): ScanKind = entries.firstOrNull { it.dbName == db } ?: STANDARD
    }
}

/**
 * One request of the scan. [header] is the ATSH argument (6 hex), [ident] the identifier part of the request
 * (DID / PID / sub-function plus parameters) and [command] the full request, upper-case hex without spaces.
 */
data class ScanRequest(
    val step: ScanStep,
    val module: String,
    val header: String,
    val service: Int,
    val ident: String,
    val command: String,
)

/** Where the runner gets its requests from; [ScanPlan] is the real one, tests inject a tiny one. */
interface ScanPlanSource {
    /** Step 1: `22F190` to every physical address except the tester, then the functional address. */
    fun discovery(): List<ScanRequest>

    /** Step 2 sweep of the engine ECU, in run order. */
    fun engineBase(): List<ScanRequest>

    /** Stored DTC lists (modes 03, 07, 0A) from the engine ECU; run after [engineBase], before mode 19. */
    fun engineDtcReads(): List<ScanRequest>

    /** Mode 19 reports; [dtcs] are 3-byte hex DTCs from the identification reports. */
    fun engineMode19(dtcs: List<String>): List<ScanRequest>

    /** Mode 24 for the DIDs that answered positively in mode 22. */
    fun engineMode24(positiveDids: List<Int>): List<ScanRequest>

    /** Step 3: mode 22 over the common DID ranges of another module (two hex digits, e.g. "28"). */
    fun moduleSmart(module: String): List<ScanRequest>

    /** Mode 22 for every identifier 0000 to FFFF of [module] (two hex digits): the [ScanKind.CLUSTER_FULL] sweep. */
    fun moduleFull(module: String): List<ScanRequest>

    /**
     * The [ScanKind.MODULES] discovery: every [discovery] request, then the KWP identification probe
     * [ScanPlan.IDENT_PROBE] (`1A87`) to each physical address of [discovery] (`DAxxF1`, never the tester F1), in the
     * same order. The functional address gets only `22F190`.
     */
    fun moduleDiscovery(): List<ScanRequest> {
        val base = discovery()
        val probes = base.filter { ScanPlan.isPhysicalModuleHeader(it.header) }.map {
            ScanRequest(ScanStep.DISCOVER, it.module, it.header, 0x1A, ScanPlan.IDENT_PROBE_IDENT, ScanPlan.IDENT_PROBE)
        }.distinctBy { it.header }
        return base + probes
    }
}

/**
 * The real scan plan. Large sweeps are lazy random-access lists (no 65,536 objects held at once), so the runner
 * can resume at any index cheaply.
 */
object ScanPlan : ScanPlanSource {
    const val ENGINE = "0E"

    /** The instrument cluster (requests `DA60F1`, answers `18DAF160`). */
    const val CLUSTER = "60"

    /** The VSA (stability control) module; most of its data is known, so the full module scan sweeps it last. */
    const val VSA = "28"
    private const val ENGINE_HEADER = "DA0EF1"
    private const val FUNCTIONAL_HEADER = "DB33F1"
    private const val TESTER = 0xF1

    /** Discovery's UDS probe (read the VIN / identifier F190), sent to every address by every discovery. */
    const val DISCOVERY_PROBE = "22F190"

    /** The [ScanKind.MODULES] discovery's second probe: KWP read ECU identification (service 1A, identifier 87). */
    const val IDENT_PROBE = "1A87"
    internal const val IDENT_PROBE_IDENT = "87"
    private val PHYSICAL_MODULE_HEADER = Regex("DA([0-9A-F]{2})F1")

    /** True for a physical request header `DAxxF1` whose address xx is not the tester F1. */
    fun isPhysicalModuleHeader(header: String): Boolean =
        PHYSICAL_MODULE_HEADER.matchEntire(header.uppercase())?.groupValues?.get(1)?.let { it != hex2(TESTER) } ?: false

    /**
     * Whether a stored row of ([module], [request]) is a discovery probe whose reply names modules: every
     * [DISCOVERY_PROBE], and [IDENT_PROBE] to any module except the engine. The standard scan's engine sweep sends
     * `1A87` to [ENGINE] (its 1A byte sweep), which is not a probe, so the standard scan's module list is unchanged.
     */
    fun isDiscoveryProbe(module: String, request: String): Boolean = when (request.uppercase()) {
        DISCOVERY_PROBE -> true
        IDENT_PROBE -> !module.equals(ENGINE, ignoreCase = true)
        else -> false
    }

    /**
     * The modules a [ScanKind.MODULES_FULL] run sweeps, in sweep order: [modules] (two-hex addresses, as found by
     * discovery) without the [ENGINE] (the Honda scan covers it) and the [CLUSTER] (the full cluster scan covers it),
     * in address order but with [VSA] last, so the never-scanned computers come first.
     */
    fun fullSweepModules(modules: List<String>): List<String> =
        modules.map { it.uppercase() }.filter { it != ENGINE && it != CLUSTER }.distinct()
            .sortedWith(compareBy<String>({ it == VSA }, { it.toIntOrNull(16) ?: Int.MAX_VALUE }, { it }))

    val SMART_RANGES: List<IntRange> = listOf(
        0x0000..0x0FFF, 0x1000..0x10FF, 0x2000..0x20FF, 0x3000..0x30FF, 0x4000..0x40FF, 0x5000..0x50FF,
        0xF100..0xF1FF, 0xF400..0xF4FF, 0xF800..0xF8FF,
    )

    private fun hex2(v: Int) = "%02X".format(v)
    private fun hex4(v: Int) = "%04X".format(v)

    private fun lazyList(size: Int, make: (Int) -> ScanRequest): List<ScanRequest> =
        object : AbstractList<ScanRequest>() {
            override val size: Int = size
            override fun get(index: Int): ScanRequest {
                if (index !in 0 until size) throw IndexOutOfBoundsException("index $index, size $size")
                return make(index)
            }
        }

    private fun concat(parts: List<List<ScanRequest>>): List<ScanRequest> =
        object : AbstractList<ScanRequest>() {
            override val size: Int = parts.sumOf { it.size }
            override fun get(index: Int): ScanRequest {
                if (index !in 0 until size) throw IndexOutOfBoundsException("index $index, size $size")
                var i = index
                for (p in parts) {
                    if (i < p.size) return p[i]
                    i -= p.size
                }
                throw IndexOutOfBoundsException("index $index")
            }
        }

    private fun engine(service: Int, ident: String) =
        ScanRequest(ScanStep.ENGINE, ENGINE, ENGINE_HEADER, service, ident, hex2(service) + ident)

    private fun byteSweep(service: Int): List<ScanRequest> =
        lazyList(256) { engine(service, hex2(it)) }

    override fun discovery(): List<ScanRequest> {
        val physical = (0..0xFF).filter { it != TESTER }.map {
            ScanRequest(ScanStep.DISCOVER, hex2(it), "DA${hex2(it)}F1", 0x22, "F190", "22F190")
        }
        return physical + ScanRequest(ScanStep.DISCOVER, "func", FUNCTIONAL_HEADER, 0x22, "F190", "22F190")
    }

    override fun engineBase(): List<ScanRequest> = concat(
        listOf(
            lazyList(0x10000) { engine(0x22, hex4(it)) },
            byteSweep(0x21),
            byteSweep(0x1A),
            byteSweep(0x01),
            lazyList(256) { engine(0x02, hex2(it) + "00") },
            byteSweep(0x06),
            byteSweep(0x09),
        ),
    )

    override fun engineDtcReads(): List<ScanRequest> =
        listOf(0x03, 0x07, 0x0A).map { engine(it, "") }

    override fun engineMode19(dtcs: List<String>): List<ScanRequest> {
        val out = ArrayList<ScanRequest>()
        for (sub in 0x01..0x7F) {
            val s = hex2(sub)
            val params: List<String> = when (sub) {
                0x01, 0x02, 0x0F, 0x11, 0x12, 0x13, 0x05, 0x16 -> listOf("FF")
                0x07, 0x08 -> listOf("FFFF")
                0x17 -> listOf("FF00")
                0x04, 0x06, 0x10 -> dtcs.map { it + "FF" }
                0x09 -> dtcs
                0x18, 0x19 -> dtcs.map { it + "FF00" }
                else -> listOf("")
            }
            params.forEach { out += engine(0x19, s + it) }
        }
        return out
    }

    override fun engineMode24(positiveDids: List<Int>): List<ScanRequest> =
        positiveDids.map { engine(0x24, hex4(it)) }

    override fun moduleSmart(module: String): List<ScanRequest> = concat(SMART_RANGES.map { moduleRange(module, it) })

    override fun moduleFull(module: String): List<ScanRequest> = moduleRange(module, 0x0000..0xFFFF)

    /** Mode 22 to [module] for every DID in [range], lazily. */
    private fun moduleRange(module: String, range: IntRange): List<ScanRequest> {
        val mod = module.uppercase()
        val header = "DA${mod}F1"
        return lazyList(range.last - range.first + 1) {
            val did = hex4(range.first + it)
            ScanRequest(ScanStep.MODULES, mod, header, 0x22, did, "22$did")
        }
    }
}
