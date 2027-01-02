package com.fitlogger.obd.record

import com.fitlogger.obd.DiscoveryReport
import com.fitlogger.obd.headerName
import com.fitlogger.obd.honda.BlockId
import com.fitlogger.obd.honda.BlockScheduler
import com.fitlogger.obd.honda.HondaBlocks
import com.fitlogger.obd.honda.ClusterSchedule
import com.fitlogger.obd.honda.PriorityBlocks
import com.fitlogger.obd.honda.learningBudgetMs
import com.fitlogger.obd.honda.learningCarryMs

// Honda learning in the trip recorder: raw Mode 22 block reads in the time the standard polling leaves, and the
// cluster's blocks (the odometer on every Honda trip, the others with learning on).

/** `poll_stat` pid of a Honda block: `0x220000 or did`. */
internal const val BLOCK_STAT_BASE = 0x220000

/** A speed reading older than this does not count as standing still. */
internal const val STOPPED_MAX_AGE_MS = 5_000L

/**
 * The adapter's reply timeout on trips that read Honda blocks or the odometer: 200 ms (0x32 × 4 ms, the adapter's
 * default), so a silent block cannot stall a round. Adaptive timing stays on and may shorten it.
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
 * Whether this trip reads the cluster's odometer: the Honda engine ECU (29-bit CAN) was found and discovery did not
 * need the slow reply timeout (`SLOW_TIMING`): there a silent cluster would cost about 1 s and stall the standard
 * readings. Unlike [learningApplies] it holds with learning off.
 */
internal fun odometerApplies(report: DiscoveryReport): Boolean =
    "SLOW_TIMING" !in report.adapterInfo && report.ecus.any { it.responseHeader == HondaBlocks.ENGINE_RESPONSE }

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
 * One learning turn after a standard round that took [standardMs]: reads the due [priority] blocks, then the blocks
 * [scheduler] picks with what is left of the share, then addresses the engine again. Before each read, with the time
 * actually spent so far (slow replies and switches included):
 * - share (scheduler picks only): one more [BlockScheduler.EST_READ_MS] must fit the budget (90 % share when
 *   [isStopped], else 50 %); priority reads use it up first;
 * - floor: the standard round, plus that read, plus one estimate per header switch it needs (to its module and back
 *   to the engine), must fit [BlockScheduler.FAST_TIER_TARGET_MS].
 * Switches are reserved against the floor only: against a small moving share a VSA block would never fit and starve.
 * A block that misses the floor only because of its switches is skipped (it keeps its turn); the round goes on.
 * Each answer is stored as a raw `did_xxxx` sample; every read is counted in `poll_stat`.
 */
internal suspend fun Recorder.learnRound(scheduler: BlockScheduler, priority: PriorityBlocks, standardMs: Long) {
    val start = clock()
    val stopped = isStopped(start)
    // Quick replies: rounds are short, so they pool their share ([learningCarryMs]), and a read is estimated at what
    // reads have taken lately instead of the fixed 50 ms. Without quick replies both are as they always were.
    val carry = if (quickReplies) learnCarryMs else 0L
    val est = if (quickReplies) blockReadMs else BlockScheduler.EST_READ_MS
    val budget = learningBudgetMs(standardMs, stopped, carry)
    var outcome = ReadOutcome.READ
    for (id in priority.due(start)) {
        outcome = readFitting(id, standardMs + clock() - start) { t, data -> priority.onRead(id, t, data != null) }
        if (outcome.stops) break
    }
    if (!outcome.stops) {
        val now = clock()
        // The scheduler counts reads at EST_READ_MS each: scale what is left so it counts them at [est].
        val left = (budget - (now - start)).coerceAtLeast(0) * BlockScheduler.EST_READ_MS / est
        for (id in scheduler.next(now, left)) {
            val spent = clock() - start
            if (spent + est > budget) break
            if (readFitting(id, standardMs + spent) { t, data -> scheduler.onRead(id, t, data) }.stops) break
        }
    }
    // Switch back here so the switch counts as learning time, not as the next standard round's.
    select(HondaBlocks.ENGINE_RESPONSE)
    if (quickReplies) learnCarryMs = learningCarryMs(standardMs, stopped, carry, clock() - start)
}

/**
 * The cluster turn, after the learning turn of a round that started at [roundStart]: reads the one cluster block
 * [schedule] says is due (the odometer, or with learning on also the fuel, temperature, range and raw blocks) if it
 * fits the floor like any block (else it stays due for the next round), stores the answer as a raw `did_70xx` sample,
 * counts it in `poll_stat`, and addresses the engine again.
 */
internal suspend fun Recorder.clusterTurn(schedule: ClusterSchedule, roundStart: Long) {
    val id = schedule.next(clock(), clusterBoost()) ?: return
    readFitting(id, clock() - roundStart) { t, data -> schedule.onRead(id, t, data != null) }
    select(HondaBlocks.ENGINE_RESPONSE)
}

/** What [readFitting] did; [stops]: nothing more fits this round, or a header switch failed. */
private enum class ReadOutcome(val stops: Boolean) { READ(false), SKIPPED(false), NO_TIME(true), SWITCH_FAILED(true) }

/**
 * Reads [id] if the round so far ([usedMs]), that read and its header switches (to its module and back to the engine)
 * fit [BlockScheduler.FAST_TIER_TARGET_MS] at [BlockScheduler.EST_READ_MS] each. SKIPPED: it misses only because of
 * its switches, so a block on the current header may still fit. A failed header switch sends and counts nothing.
 * After a read, [onRead] gets its time and data (null when refused or silent).
 */
private suspend fun Recorder.readFitting(id: BlockId, usedMs: Long, onRead: (Long, ByteArray?) -> Unit): ReadOutcome {
    val est = BlockScheduler.EST_READ_MS
    val floor = BlockScheduler.FAST_TIER_TARGET_MS
    val h = HondaBlocks.responseHeader(id.module)
    val switches = (if (lastHeader != h) 1 else 0) + (if (h != HondaBlocks.ENGINE_RESPONSE) 1 else 0)
    if (usedMs + est * (1 + switches) > floor) {
        // Too long only because of its header switches: skip it, a block on the current header may still fit
        // (else a leading VSA block would stop every round once standard rounds take over 650 ms).
        return if (usedMs + est <= floor) ReadOutcome.SKIPPED else ReadOutcome.NO_TIME
    }
    // A failed header switch: the request is not sent, not counted, and the block keeps its turn.
    if (!select(h)) return ReadOutcome.SWITCH_FAILED
    val s = stat(h, BLOCK_STAT_BASE or id.did)
    s.requests++
    val sentAt = clock()
    val data = readBlock(id)
    val t = clock()
    onRead(t, data)
    if (data != null) {
        // A running estimate of what an answered read takes (a silent one is the adapter's timeout, not a read).
        blockReadMs = ((3 * blockReadMs + (t - sentAt)) / 4).coerceIn(BlockScheduler.MIN_READ_MS, BlockScheduler.EST_READ_MS)
        s.answered++
        addRaw(t, headerName(h), "did_%04x".format(id.did), data)
    }
    return ReadOutcome.READ
}

/** Standing still: the latest speed reading is 0 and at most [STOPPED_MAX_AGE_MS] old. */
private fun Recorder.isStopped(nowMs: Long): Boolean {
    val (v, t) = latest["speed"] ?: return false
    return v == 0.0 && nowMs - t <= STOPPED_MAX_AGE_MS
}
