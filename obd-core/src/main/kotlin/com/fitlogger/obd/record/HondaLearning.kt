package com.fitlogger.obd.record

import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.headerName
import com.fitlogger.obd.honda.BlockId
import com.fitlogger.obd.honda.BlockScheduler
import com.fitlogger.obd.honda.HondaBlocks
import com.fitlogger.obd.honda.learningBudgetMs

// Honda learning in the trip recorder: raw Mode 22 block reads in the time the standard polling leaves.

/** `poll_stat` pid of a Honda block: `0x220000 or did`. */
internal const val BLOCK_STAT_BASE = 0x220000

/** A speed reading older than this does not count as standing still. */
internal const val STOPPED_MAX_AGE_MS = 5_000L

/** Whether this trip reads Honda blocks: learning is on and the Honda engine ECU (29-bit CAN) was found. */
internal fun learningApplies(cfg: RecorderConfig, report: DiscoveryReport): Boolean =
    cfg.learning && report.ecus.any { it.responseHeader == HondaBlocks.ENGINE_RESPONSE }

/**
 * Reads [id] from its module. Returns the data bytes after `62 DD DD`, or null when the module refused, stayed
 * silent, or answered something other than a positive reply echoing [id] with at least one data byte.
 */
internal suspend fun Recorder.readBlock(id: BlockId): ByteArray? {
    val msgs = requestFrom(HondaBlocks.responseHeader(id.module), HondaBlocks.command(id)) ?: return null
    return msgs.firstNotNullOfOrNull { p ->
        val positive = p.size > 3 && p[0] == 0x62.toByte()
        val echo = if (positive) ((p[1].toInt() and 0xFF) shl 8) or (p[2].toInt() and 0xFF) else -1
        if (echo == id.did) p.copyOfRange(3, p.size) else null
    }
}

/**
 * One learning turn after a standard round that took [standardMs]: reads the blocks [scheduler] picks within the
 * budget (90 % share when [isStopped], else 50 %). The time actually spent, header switches and slow or multi-frame
 * replies included, is checked before each read: a read starts only if one more [BlockScheduler.EST_READ_MS] fits.
 * (The switch itself is not estimated up front, or a VSA block could never fit a small budget and would starve.)
 * Each answer is stored as a raw `did_xxxx` sample; every read is counted in `poll_stat`.
 */
internal suspend fun Recorder.learnRound(scheduler: BlockScheduler, standardMs: Long) {
    val start = clock()
    val budget = learningBudgetMs(standardMs, isStopped(start))
    for (id in scheduler.next(start, budget)) {
        if (clock() - start + BlockScheduler.EST_READ_MS > budget) break
        val h = HondaBlocks.responseHeader(id.module)
        val s = stat(h, BLOCK_STAT_BASE or id.did)
        s.requests++
        val data = readBlock(id)
        val t = clock()
        scheduler.onRead(id, t, data)
        if (data != null) {
            s.answered++
            addRaw(t, headerName(h), "did_%04x".format(id.did), data)
        }
    }
}

/** Standing still: the latest speed reading is 0 and at most [STOPPED_MAX_AGE_MS] old. */
private fun Recorder.isStopped(nowMs: Long): Boolean {
    val (v, t) = latest["speed"] ?: return false
    return v == 0.0 && nowMs - t <= STOPPED_MAX_AGE_MS
}
