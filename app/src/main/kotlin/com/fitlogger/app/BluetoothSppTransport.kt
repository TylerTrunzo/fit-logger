package com.fitlogger.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.fitlogger.obd.Transport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/**
 * Bluetooth Classic SPP link to the adapter. Caller must hold BLUETOOTH_CONNECT.
 *
 * With a [context], the transport listens for `ACTION_ACL_DISCONNECTED` of [device] once connected and closes the
 * socket at once, so reads and writes fail fast instead of waiting for 30 s of silence.
 */
@SuppressLint("MissingPermission")
class BluetoothSppTransport(private val device: BluetoothDevice, private val context: Context? = null) : Transport {
    @Volatile private var socket: BluetoothSocket? = null
    private var aclReceiver: BroadcastReceiver? = null

    /** The socket method of the current connection (null until [connect] succeeded): worth trying first next time. */
    @Volatile var connectedMethod: SocketMethod? = null
        private set

    /**
     * Tries the socket methods in [socketOrder] of [preferred] (secure RFCOMM, insecure RFCOMM, then a direct
     * channel-1 socket, the workaround many OBD apps use for "read failed, socket might closed"), for up to [ROUNDS]
     * rounds with a pause between. [onAttemptFailed] receives a description of each failed attempt (for the
     * transcript). Throws [IOException] with the first error if every attempt fails. [rounds] 1 = a single quick try
     * (probing). [preferred] only changes the order: a round still tries every method.
     */
    suspend fun connect(
        onAttemptFailed: (String) -> Unit = {},
        rounds: Int = ROUNDS,
        preferred: SocketMethod? = null,
    ) = withContext(Dispatchers.IO) {
        var first: Exception? = null
        for (round in 1..rounds) {
            for (method in socketOrder(preferred)) {
                currentCoroutineContext().ensureActive()
                val s = try {
                    createSocket(method)
                } catch (e: Exception) {
                    onAttemptFailed("round $round ${method.label}: could not create socket: ${e.message ?: e.javaClass.simpleName}")
                    first = first ?: e
                    continue
                }
                try {
                    s.connect()
                    socket = s
                    connectedMethod = method
                    watchAclDisconnect()
                    // connect() is not cancellable; if cancelled meanwhile, throw so callers close us.
                    currentCoroutineContext().ensureActive()
                    return@withContext
                } catch (e: IOException) {
                    onAttemptFailed("round $round ${method.label}: ${e.message ?: e.javaClass.simpleName}")
                    first = first ?: e
                    runCatching { s.close() }
                }
            }
            if (round < rounds) delay(RETRY_PAUSE_MS)
        }
        throw first as? IOException ?: IOException("could not open RFCOMM socket", first)
    }

    private fun createSocket(method: SocketMethod): BluetoothSocket = when (method) {
        SocketMethod.SECURE -> device.createRfcommSocketToServiceRecord(SPP_UUID)
        SocketMethod.INSECURE -> device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
        SocketMethod.CHANNEL1 -> device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
            .invoke(device, 1) as BluetoothSocket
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

    private fun watchAclDisconnect() {
        val ctx = context ?: return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                @Suppress("DEPRECATION")
                val d: BluetoothDevice? = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                if (d?.address == device.address) runCatching { socket?.close() }
            }
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(
                ctx, r, IntentFilter(BluetoothDevice.ACTION_ACL_DISCONNECTED), ContextCompat.RECEIVER_EXPORTED,
            )
        }.isSuccess
        if (registered) synchronized(this) { aclReceiver = r }
    }

    override fun close() {
        runCatching { socket?.close() }
        val r = synchronized(this) { aclReceiver.also { aclReceiver = null } }
        if (r != null) runCatching { context?.unregisterReceiver(r) }
    }

    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val POLL_MS = 5L
        private const val ROUNDS = 3
        private const val RETRY_PAUSE_MS = 1500L
    }
}

/** The ways [BluetoothSppTransport] opens an RFCOMM socket, in default order; [label] names it in transcripts. */
enum class SocketMethod(val label: String) {
    SECURE("secure"),
    INSECURE("insecure"),
    CHANNEL1("channel 1"),
}

/** Methods to try: [last] (the one that last connected to this adapter) first, then the rest in default order. */
fun socketOrder(last: SocketMethod?): List<SocketMethod> =
    if (last == null) SocketMethod.entries else listOf(last) + SocketMethod.entries.filter { it != last }
