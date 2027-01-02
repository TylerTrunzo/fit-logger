package com.fitlogger.obd.pids

/*
 * Built-in plain descriptions of generic (SAE J2012 / ISO 15031-6) trouble codes, so no network is needed.
 *
 * Table `dtc-meanings.tsv` (code, tab, English title) is taken from OBDex, https://github.com/foerbsnavi/OBDex
 * (commit 143c98a), whose data files are CC0 1.0 (its LICENSE-DATA). The titles are used unchanged.
 * Left out: maker-specific ranges (P1, P30–P33, B1/B2, C1/C2, U1/U2), codes whose OBDex entry says they are
 * missing from the public J2012 lists or only reserved there, so their meaning may differ per maker, and all body
 * and chassis codes (B, C): the source's titles for those could not be cross-checked against a second list.
 */

private val CODE = Regex("[PCBU][0-9A-F]{4}")
private val CODE_IN_TEXT = Regex("\\b[PCBU][0-9A-F]{4}\\b")
private val MAKER_SPECIFIC = Regex("P(1|3[0-3])[0-9A-F]*|[BCU][12][0-9A-F]*")

object DtcMeanings {
    private val table: Map<String, String> by lazy {
        val stream = checkNotNull(DtcMeanings::class.java.getResourceAsStream("dtc-meanings.tsv")) { "dtc-meanings.tsv missing" }
        stream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.associate { it.substringBefore('\t') to it.substringAfter('\t') }
        }
    }

    private fun normal(code: String) = code.trim().uppercase()

    /** The generic meaning of [code], or null when the app has none (unknown or maker-specific). */
    fun meaning(code: String): String? = table[normal(code)]

    /** `P0420: <meaning>`, or a line saying that there is no built-in meaning. */
    fun label(code: String): String {
        val c = normal(code)
        val meaning = table[c]
        return when {
            meaning != null -> "$c: $meaning"
            CODE.matches(c) && MAKER_SPECIFIC.matches(c) -> "$c: no built-in meaning (maker-specific code)"
            else -> "$c: no built-in meaning"
        }
    }

    /** [label] for each distinct code named in [text], in order of first appearance. */
    fun labelsIn(text: String): List<String> = CODE_IN_TEXT.findAll(text).map { it.value }.distinct().map(::label).toList()
}
