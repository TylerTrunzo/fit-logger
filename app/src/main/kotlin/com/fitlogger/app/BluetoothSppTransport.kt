package com.fitlogger.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import com.fitlogger.obd.Transport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/** Bluetooth Classic SPP link to the adapter. Caller must hold BLUETOOTH_CONNECT. */
@SuppressLint("MissingPermission")
class BluetoothSppTransport(private val device: BluetoothDevice) : Transport {
    private var socket: BluetoothSocket? = null

    /** Secure RFCOMM first, insecure on failure; throws [IOException] if both fail. */
    suspend fun connect() = withContext(Dispatchers.IO) {
        var first: IOException? = null
        for (secure in booleanArrayOf(true, false)) {
            val s = try {
                if (secure) device.createRfcommSocketToServiceRecord(SPP_UUID)
                else device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
            } catch (e: IOException) {
                first = first ?: e
                continue
            }
            try {
                s.connect()
                socket = s
                // connect() is not cancellable; if cancelled meanwhile, throw so callers close us.
                currentCoroutineContext().ensureActive()
                return@withContext
            } catch (e: IOException) {
                first = first ?: e
                runCatching { s.close() }
            }
        }
        throw first ?: IOException("could not open RFCOMM socket")
    }

    override suspend fun write(bytes: ByteArray) {
        val s = socket ?: throw IOException("not connected")
        withContext(Dispatchers.IO) {
            s.outputStream.write(bytes)
            s.outputStream.flush()
        }
    }

    /**
     * Cancellable: a blocking InputStream.read ignores coroutine cancellation, so poll available()
     * and delay between checks. Returns -1 when the stream reports end of data.
     */
    override suspend fun read(buf: ByteArray): Int {
        val s = socket ?: return -1
        while (true) {
            val n = withContext(Dispatchers.IO) {
                if (s.inputStream.available() > 0) s.inputStream.read(buf) else 0
            }
            if (n != 0) return n
            if (!s.isConnected) return -1
            delay(POLL_MS)
        }
    }

    override fun close() {
        runCatching { socket?.close() }
    }

    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val POLL_MS = 5L
    }
}
