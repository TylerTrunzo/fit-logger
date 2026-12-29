package com.fitlogger.obd.honda

/** One Mode 22 data identifier on one module ([module] is the ECU's low address byte as hex, `0E` or `28`). */
data class BlockId(val module: String, val did: Int)

/**
 * The committed catalog of Honda data blocks the learning reader may request: only identifiers that answered
 * positively in the owner's scan. Anything not listed here (including the [locked] ones) is never requested.
 */
object HondaBlocks {
    const val ENGINE = "0E"
    const val VSA = "28"
    const val CLUSTER = "60"
    val ENGINE_RESPONSE = 0x18DAF10E
    val VSA_RESPONSE = 0x18DAF128
    val CLUSTER_RESPONSE = 0x18DAF160

    private val ENGINE_DATA = (
        "2300 2301 2311 2320 2321 2322 2323 2330 2331 2332 2333 2340 2341 2342 23E0 23E1 23E2 23E3 23E4 2600 2601 " +
            "2610 2611 2612 2613 2615 2620 2621 2622 2623 2625 2630 2660 2661 2662 2663 2664 2665 2668 266A 266C " +
            "266D 266F 2673 2676 2678 2679 267A 267B 267C 267E 267F 2680 2681 2683 2684 2685 2686 2688 268E 2693 " +
            "3000 3001 3004 3008 300C E411 E412 E413 E414 E415 E41F E500 E501 E50A E50B E50C E50D E50E E50F E5FF " +
            "E600 E602"
        ).dids(ENGINE)

    private val VSA_DATA: List<BlockId> =
        ((0x4000..0x4008) + (0x4030..0x4039) + (0x4070..0x4073)).map { BlockId(VSA, it) }

    /** 83 engine data blocks followed by 23 VSA data blocks. */
    val data: List<BlockId> = ENGINE_DATA + VSA_DATA

    /** The instrument cluster's odometer block (module 60). Read on its own schedule, so not part of [data]. */
    val ODOMETER: BlockId = BlockId(CLUSTER, 0x7022)

    /**
     * The instrument cluster's other data blocks: every identifier besides the odometer that answered positively in
     * the owner's full cluster scan (2026-11-25), left out the identification ones. The first three carry the fuel in
     * the tank, the outside air temperature and the range (per the public OBDb Honda Fit data; not yet checked on this
     * car); the rest are recorded raw, their meaning is unknown. Read on the cluster's own schedule with [ODOMETER].
     */
    val CLUSTER_DATA: List<BlockId> =
        "7029 7028 702A 7010 7012 7020 7021 702B 7068 70A8 70C0 70C1 70C2".dids(CLUSTER)

    /** Every cluster block a trip may read: the odometer first, then [CLUSTER_DATA]. */
    val cluster: List<BlockId> = listOf(ODOMETER) + CLUSTER_DATA

    /** Blocks that never changed a byte in trips 10-18 (see the decode findings): candidates for the slow rate. */
    val neverChanged: Set<BlockId> = (
        "2300 2311 2330 2331 2332 2333 2341 2342 23E1 23E2 23E3 23E4 2600 2601 2615 2620 2621 2622 2623 2625 2630 " +
            "2676 267E 267F 2688 3000 3001 3008 300C E5FF"
        ).dids(ENGINE).toSet() +
        "4000 4002 4003 4006 4030 4031 4032 4034 4035 4036 4037 4038 4039".dids(VSA).toSet()

    /** The blocks that carry the CVT and wheel-speed readings; read first and most often. */
    val priority: List<BlockId> = listOf(BlockId(ENGINE, 0x2301), BlockId(ENGINE, 0x2322), BlockId(VSA, 0x4004))

    /** Identification blocks, read once per trip. */
    val identification: List<BlockId> =
        "F190 F100 F110 F112 F181 F806 E800 E801 E80E".dids(ENGINE) + "F100 F110 F112 F181".dids(VSA)

    /** Identifiers that answered NRC 0x33 (security locked): never read. */
    val locked: Set<BlockId> = "2682 E402 E40E E813".dids(ENGINE).toSet()

    /** The CAN response header (29-bit) a module answers with. */
    fun responseHeader(module: String): Int = when (module) {
        ENGINE -> ENGINE_RESPONSE
        VSA -> VSA_RESPONSE
        CLUSTER -> CLUSTER_RESPONSE
        else -> throw IllegalArgumentException("unknown module $module")
    }

    /** The Mode 22 request for [id], e.g. `222610`. */
    fun command(id: BlockId): String = "22%04X".format(id.did)

    private fun String.dids(module: String): List<BlockId> =
        split(" ").map { BlockId(module, it.toInt(16)) }
}
