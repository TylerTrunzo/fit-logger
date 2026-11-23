package com.fitlogger.obd.scan

/** How one scan request ended, as far as the reply bytes can tell. */
sealed interface ScanOutcome {
    /** A positive response (first byte is the service + 0x40). */
    data object Positive : ScanOutcome

    /** A negative response; [nrc] is the negative response code byte. */
    data class Negative(val nrc: Int) : ScanOutcome

    /** Nothing came back. */
    data object NoReply : ScanOutcome

    /** The adapter or the reply was unusable (malformed, or a reply to some other service). */
    data object AdapterError : ScanOutcome

    /** NRC 0x78: the module is still working, keep reading for the final reply. */
    data object Pending : ScanOutcome

    /** NRC 0x21: the module is busy, retry the request. */
    data object Busy : ScanOutcome
}

/** Classifies a reassembled reply payload (service byte first, no header or PCI bytes). */
object ScanReply {
    private const val NEGATIVE_RESPONSE = 0x7F
    private const val NRC_BUSY = 0x21
    private const val NRC_PENDING = 0x78

    /** [service] is the requested service; a null or empty [payload] means no reply. */
    fun classify(service: Int, payload: ByteArray?): ScanOutcome {
        if (payload == null || payload.isEmpty()) return ScanOutcome.NoReply
        val first = payload[0].toInt() and 0xFF
        if (first == NEGATIVE_RESPONSE) {
            if (payload.size < 3 || (payload[1].toInt() and 0xFF) != service) return ScanOutcome.AdapterError
            return when (val nrc = payload[2].toInt() and 0xFF) {
                NRC_PENDING -> ScanOutcome.Pending
                NRC_BUSY -> ScanOutcome.Busy
                else -> ScanOutcome.Negative(nrc)
            }
        }
        return if (first == service + 0x40) ScanOutcome.Positive else ScanOutcome.AdapterError
    }
}
