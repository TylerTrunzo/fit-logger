package com.fitlogger.app

/**
 * Monotonic-corrected wall clock: epoch ms captured once at trip start, advanced by the monotonic
 * [elapsed] source (e.g. SystemClock.elapsedRealtime), so a phone clock jump mid-trip cannot break ordering.
 */
class WallClock(
    private val wallAtStart: Long,
    private val elapsedAtStart: Long,
    private val elapsed: () -> Long,
) {
    fun now(): Long = wallAtStart + (elapsed() - elapsedAtStart)
}
