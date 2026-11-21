package com.fitlogger.obd

enum class ErrorKind {
    UNABLE_TO_CONNECT, CAN_ERROR, BUS_INIT, BUS_ERROR, STOPPED, UNKNOWN_COMMAND, BUFFER_FULL, OTHER
}

/** Classified adapter reply. [raw] is exactly what arrived, including `\r` and `>`. */
sealed interface ElmResponse {
    val raw: String

    data class Lines(override val raw: String, val lines: List<String>) : ElmResponse
    data class NoData(override val raw: String) : ElmResponse
    data class AdapterError(override val raw: String, val kind: ErrorKind) : ElmResponse
    data class Timeout(override val raw: String) : ElmResponse
}
