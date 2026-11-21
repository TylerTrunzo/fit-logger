package com.fitlogger.obd

/** Byte pipe to the adapter (Bluetooth SPP in the app, a fake in tests). */
interface Transport {
    suspend fun write(bytes: ByteArray)

    /** Reads available bytes into [buf]; returns the count, or -1 when closed. */
    suspend fun read(buf: ByteArray): Int

    fun close()
}
