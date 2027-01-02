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
 * complete positive answer to that very request, of at most [MAX_LINES] lines, all from the module addressed.
 *
 * Three things can go wrong, and all are watched on every counted request:
 * - The reply is not one complete positive answer to the request, of the same length as the one the count came from:
 *   it was cut short (the answer has more lines than counted), or it is something else (a refusal, a "please wait",
 *   another request's late answer). It is dropped, never stored; the count is forgotten, so the request goes out
 *   plain again; and after [MAX_DROPPED] of those the connection goes on without counts.
 * - There is no data reply at all (`?`, NO DATA, an error, a timeout) where the plain request got one: the adapter may
 *   not take the digit. `?` ends the counts at once. Otherwise the count is forgotten; a request that fails counted
 *   [MAX_FAILED] times without a counted reply in between stays plain, and [MAX_FAILED_REQUESTS] such requests end
 *   the counts. (When the engine is switched off every request fails once, plain ones too: that ends nothing.)
 * - The reply is right but no quicker: an adapter may take the digit to mean something else and wait longer than it
 *   did for the plain request. A request whose counted reply took over [SLOWER_MARGIN_MS] longer than its plain one
 *   [MAX_SLOWER] times in a row is asked plain for the rest of the connection.
 */
internal class QuickReplies(private val enabled: Boolean) {
    private val lines = HashMap<Pair<Int, String>, Int>()
    /** What the plain reply the count was learned from took. */
    private val plainMs = HashMap<Pair<Int, String>, Long>()
    private val slowerRun = HashMap<Pair<Int, String>, Int>()
    /** Bytes of the plain answer the count was learned from: a counted answer must be as long. */
    private val bytes = HashMap<Pair<Int, String>, Int>()
    private val failedRun = HashMap<Pair<Int, String>, Int>()
    /** Requests that stay plain: their counted replies were slower, or did not come. */
    private val plainOnly = HashSet<Pair<Int, String>>()
    private var slower = 0
    var failedRequests = 0
        private set
    var failed = 0
        private set
    private var countedMsSum = 0L
    private var plainMsSum = 0L
    private var plainReplies = 0

    var on = enabled
        private set
    var requests = 0
        private set
    var counted = 0
        private set
    var dropped = 0
        private set
    val slowerRequests: Int get() = slower

    enum class Verdict { KEEP, KEEP_BUT_SLOWER, DROP, DROP_AND_OFF }

    /** What a counted request without a data reply led to. */
    enum class Failure { AGAIN_PLAIN, STAYS_PLAIN, OFF }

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
        val key = header to cmd
        if (!on || key in plainOnly) return
        val message = whole(header, cmd, frames) ?: return
        lines[key] = frames.size
        bytes[key] = message.size
        plainMs[key] = tookMs
    }

    /**
     * A counted request got no data reply ([unknownCommand]: the adapter answered `?`). The count is forgotten either
     * way, so the request is asked plain next time.
     */
    fun failed(header: Int, cmd: String, unknownCommand: Boolean): Failure {
        val key = header to cmd
        failed++
        lines.remove(key)
        if (unknownCommand) return off()
        val run = (failedRun[key] ?: 0) + 1
        failedRun[key] = run
        if (run < MAX_FAILED) return Failure.AGAIN_PLAIN
        plainOnly += key
        failedRequests++
        return if (failedRequests >= MAX_FAILED_REQUESTS) off() else Failure.STAYS_PLAIN
    }

    private fun off(): Failure {
        on = false
        lines.clear()
        return Failure.OFF
    }

    /**
     * Takes the frames of a reply to [cmd] that was sent with a count and took [tookMs]. A DROP reply must not be
     * used; KEEP_BUT_SLOWER says this request just went back to plain for good.
     */
    fun accept(header: Int, cmd: String, frames: List<CanFrame>, tookMs: Long): Verdict {
        val key = header to cmd
        countedMsSum += tookMs
        if (whole(header, cmd, frames)?.size != bytes[key]) {
            lines.remove(key)
            dropped++
            if (dropped < MAX_DROPPED) return Verdict.DROP
            off()
            return Verdict.DROP_AND_OFF
        }
        failedRun.remove(key)
        val late = plainMs[key]?.let { tookMs > it + SLOWER_MARGIN_MS } == true
        if (!late) {
            slowerRun.remove(key)
            return Verdict.KEEP
        }
        val run = (slowerRun[key] ?: 0) + 1
        slowerRun[key] = run
        if (run < MAX_SLOWER) return Verdict.KEEP
        lines.remove(key)
        plainOnly += key
        slower++
        return Verdict.KEEP_BUT_SLOWER
    }

    /** For the trip's `quick_replies` event; null when the setting is off. The request counters restart. */
    fun summaryAndReset(): String? {
        val text = if (!enabled) null else {
            fun avg(sum: Long, n: Int) = if (n > 0) "${sum / n} ms" else "none"
            "$counted of $requests requests counted, $dropped dropped, $failed without an answer, $slowerRequests back to plain for being slower; " +
                "on average a counted reply took ${avg(countedMsSum, counted)}, a plain one ${avg(plainMsSum, plainReplies)}"
        }
        requests = 0
        counted = 0
        countedMsSum = 0
        plainMsSum = 0
        plainReplies = 0
        return text
    }

    /** The one complete positive answer to [cmd], of 1 to [MAX_LINES] lines, every line from [header]; else null. */
    private fun whole(header: Int, cmd: String, frames: List<CanFrame>): ByteArray? {
        if (frames.size !in 1..MAX_LINES || frames.any { it.header != header }) return null
        val message = reassembleAll(frames)[header]?.singleOrNull() ?: return null
        return message.takeIf { answers(cmd, it) }
    }

    companion object {
        /** One hex digit: at most 15 lines. */
        const val MAX_LINES = 15
        const val MAX_DROPPED = 3
        /** A counted reply this much slower than the plain one was: the count did not help. */
        const val SLOWER_MARGIN_MS = 25L
        const val MAX_SLOWER = 2
        const val MAX_FAILED = 2
        const val MAX_FAILED_REQUESTS = 3
        /** After a dropped reply: time for the rest of that answer, or a late one, to pass before the next request. */
        const val SETTLE_MS = 100L

        /** Only the two services the trip polls; what the command guard allows a count on. */
        fun eligible(cmd: String): Boolean = cmd.length >= 4 && (cmd.startsWith("01") || cmd.startsWith("22"))

        /**
         * Whether [message] can be the positive answer to [cmd]: the service byte plus 0x40, then the request's own
         * identifier. Mode 22: its two-byte data identifier. Mode 01: its first PID, and every further PID it asked
         * for somewhere after it, in the order asked (an answer lists them in that order, each before its data).
         */
        fun answers(cmd: String, message: ByteArray): Boolean {
            val request = cmd.chunked(2).map { it.toInt(16) }
            val echo = if (request[0] == 0x22) 3 else 2
            if (request.size < echo || message.size < echo) return false
            if ((message[0].toInt() and 0xFF) != request[0] + 0x40) return false
            if (!(1 until echo).all { (message[it].toInt() and 0xFF) == request[it] }) return false
            if (request[0] != 0x01) return true
            var at = echo
            for (pid in request.drop(echo)) {
                while (at < message.size && (message[at].toInt() and 0xFF) != pid) at++
                if (at++ >= message.size) return false
            }
            return true
        }
    }
}
