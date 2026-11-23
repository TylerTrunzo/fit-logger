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

/**
 * The adapter's reply timeout on learning trips: 200 ms (0x32 × 4 ms, the adapter's default), so a silent block
 * cannot stall a round. Adaptive timing stays on and may shorten it.
 */
internal const val BLOCK_REPLY_TIMEOUT = "ATST32"

/**
 * Whether this trip reads Honda blocks: learning is on, the Honda engine ECU (29-bit CAN) was found, and discovery did
 * not need the slow reply timeout (`SLOW_TIMING`, ATSTFF): there a silent block would cost about 1 s, and
 * [BLOCK_REPLY_TIMEOUT] would break the standard readings.
 */
internal fun learningApplies(cfg: RecorderConfig, report: DiscoveryReport): Boolean =
    cfg.learning && "SLOW_TIMING" !in report.adapterInfo &&
        report.ecus.any { it.responseHeader == HondaBlocks.ENGINE_RESPONSE }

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
 * One learning turn after a standard round that took [standardMs]: reads the blocks [scheduler] picks, then addresses
 * the engine again. Before each read, with the time actually spent so far (slow replies and switches included):
 * - share: one more [BlockScheduler.EST_READ_MS] must fit the budget (90 % share when [isStopped], else 50 %);
 * - floor: the standard round, plus that read, plus one estimate per header switch it needs (to its module and back
 *   to the engine), must fit [BlockScheduler.FAST_TIER_TARGET_MS].
 * Switches are reserved against the floor only: against a small moving share a VSA block would never fit and starve.
 * A block that misses the floor only because of its switches is skipped (it keeps its turn); the round goes on.
 * Each answer is stored as a raw `did_xxxx` sample; every read is counted in `poll_stat`.
 */
internal suspend fun Recorder.learnRound(scheduler: BlockScheduler, standardMs: Long) {
    val start = clock()
    val budget = learningBudgetMs(standardMs, isStopped(start))
    val est = BlockScheduler.EST_READ_MS
    val floor = BlockScheduler.FAST_TIER_TARGET_MS
    for (id in scheduler.next(start, budget)) {
        val h = HondaBlocks.responseHeader(id.module)
        val spent = clock() - start
        if (spent + est > budget) break
        val switches = (if (lastHeader != h) 1 else 0) + (if (h != HondaBlocks.ENGINE_RESPONSE) 1 else 0)
        if (standardMs + spent + est * (1 + switches) > floor) {
            // Too long only because of its header switches: skip it, a block on the current header may still fit
            // (else a leading VSA block would stop every round once standard rounds take over 650 ms).
            if (standardMs + spent + est <= floor) continue
            break
        }
        // A failed header switch: the request is not sent, not counted, and the block keeps its turn.
        if (!select(h)) break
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
    // Switch back here so the switch counts as learning time, not as the next standard round's.
    select(HondaBlocks.ENGINE_RESPONSE)
}

/** Standing still: the latest speed reading is 0 and at most [STOPPED_MAX_AGE_MS] old. */
private fun Recorder.isStopped(nowMs: Long): Boolean {
    val (v, t) = latest["speed"] ?: return false
    return v == 0.0 && nowMs - t <= STOPPED_MAX_AGE_MS
}
