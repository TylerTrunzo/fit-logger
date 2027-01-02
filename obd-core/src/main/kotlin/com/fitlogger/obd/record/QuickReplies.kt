package com.fitlogger.obd.record

import com.fitlogger.obd.CanFrame
import com.fitlogger.obd.reassembleAll

/**
 * Quick replies: the bookkeeping for sending a request with the number of reply lines to wait for.
 *
 * An ELM327-style adapter does not know how many modules will answer, so after a reply it waits for more before it
 * gives its prompt: on the owner's car about 30 ms of the 52 ms a request takes. A single hex digit after the request
 * tells it how many lines to wait for; it then answers at once. The digit goes to the adapter only, never to the car.
 *
 * A count is learned per module and request from a reply received without one, and only if that reply was one
 * complete positive message of at most [MAX_LINES] lines from the module addressed. A counted reply that does not
 * hold one complete message was cut short (the reply was longer than the one the count came from): it is dropped, the
 * count is forgotten so the request goes out plain again, and after [MAX_CUT_SHORT] of those the trip goes on without
 * counts. A complete reply with another number of lines than counted (e.g. a refusal) is kept and the count relearned.
 *
 * The point of a count is a quicker reply. Should an adapter take the digit to mean something else and wait longer
 * than it did for the plain request, that shows in the time: [MAX_SLOWER] counted replies in a row that each took
 * over [SLOWER_MARGIN_MS] longer than their request's plain reply also end the counts for the connection.
 */
internal class QuickReplies(private val enabled: Boolean) {
    private val lines = HashMap<Pair<Int, String>, Int>()
    /** What the plain reply the count was learned from took. */
    private val plainMs = HashMap<Pair<Int, String>, Long>()
    private var slowerRun = 0
    private var countedMsSum = 0L
    private var plainMsSum = 0L
    private var plainReplies = 0

    /** Why the counts were turned off ("cut short" or "slower"), or null. */
    var offReason: String? = null
        private set

    var on = enabled
        private set
    var requests = 0
        private set
    var counted = 0
        private set
    var cutShort = 0
        private set

    /** The line count to send after [cmd] to the module answering with [header], or null to send it plain. */
    fun countFor(header: Int, cmd: String): Int? {
        requests++
        if (!on || !eligible(cmd)) return null
        return lines[header to cmd]?.also { counted++ }
    }

    /** Takes the frames of a reply to [cmd] that was sent plain and took [tookMs]. */
    fun learn(header: Int, cmd: String, frames: List<CanFrame>, tookMs: Long) {
        if (!eligible(cmd)) return
        plainMsSum += tookMs
        plainReplies++
        if (!on) return
        val whole = frames.size in 1..MAX_LINES && frames.all { it.header == header } && complete(header, frames)?.let { positive(cmd, it) } == true
        if (whole) {
            lines[header to cmd] = frames.size
            plainMs[header to cmd] = tookMs
        }
    }

    /**
     * Takes the frames of a reply to [cmd] that was sent with a count and took [tookMs]. False: the reply was cut
     * short and must be dropped. Either way [offReason] says afterwards whether this reply ended the counts.
     */
    fun accept(header: Int, cmd: String, frames: List<CanFrame>, tookMs: Long): Boolean {
        val key = header to cmd
        countedMsSum += tookMs
        if (complete(header, frames) == null) {
            lines.remove(key)
            cutShort++
            if (cutShort >= MAX_CUT_SHORT) turnOff("cut short")
            return false
        }
        val slower = plainMs[key]?.let { tookMs > it + SLOWER_MARGIN_MS } == true
        slowerRun = if (slower) slowerRun + 1 else 0
        if (slowerRun >= MAX_SLOWER) turnOff("slower")
        if (frames.size != lines[key]) {
            // Complete, but another shape than counted (e.g. a refusal): keep it, and count anew from it.
            val took = plainMs[key]
            lines.remove(key)
            val whole = on && frames.size in 1..MAX_LINES && frames.all { it.header == header } && complete(header, frames)?.let { positive(cmd, it) } == true
            if (whole && took != null) lines[key] = frames.size
        }
        return true
    }

    private fun turnOff(reason: String) {
        if (!on) return
        on = false
        offReason = reason
        lines.clear()
    }

    /** For the trip's `quick_replies` event; null when the setting is off. The request counters restart. */
    fun summaryAndReset(): String? {
        val text = if (!enabled) null else {
            fun avg(sum: Long, n: Int) = if (n > 0) "${sum / n} ms" else "none"
            "$counted of $requests requests counted, $cutShort cut short; on average a counted reply took " +
                "${avg(countedMsSum, counted)}, a plain one ${avg(plainMsSum, plainReplies)}"
        }
        requests = 0
        counted = 0
        countedMsSum = 0
        plainMsSum = 0
        plainReplies = 0
        return text
    }

    private fun complete(header: Int, frames: List<CanFrame>): ByteArray? =
        reassembleAll(frames)[header]?.singleOrNull()?.takeIf { it.isNotEmpty() }

    private fun positive(cmd: String, message: ByteArray): Boolean =
        (message[0].toInt() and 0xFF) == cmd.take(2).toInt(16) + 0x40

    companion object {
        /** One hex digit: at most 15 lines. */
        const val MAX_LINES = 15
        const val MAX_CUT_SHORT = 3
        /** A counted reply this much slower than the plain one was: the count did not help. */
        const val SLOWER_MARGIN_MS = 25L
        const val MAX_SLOWER = 5
        /** After a cut-short reply: time for the rest of that message to pass before the next request. */
        const val SETTLE_MS = 100L

        /** Only the two services the trip polls; what the command guard allows a count on. */
        fun eligible(cmd: String): Boolean = cmd.length >= 4 && (cmd.startsWith("01") || cmd.startsWith("22"))
    }
}
