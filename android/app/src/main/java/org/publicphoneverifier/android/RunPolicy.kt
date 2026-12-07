package org.publicphoneverifier.android

internal object RunPolicy {
    const val MIN_INTERVAL_MINUTES = 15L
    const val MAX_RUN_MS = 5 * 60 * 1000L
    const val POLL_MS = 10 * 1000L
    const val MAX_TEMP_C = 40

    fun mayRun(charging: Boolean, unmetered: Boolean, batteryLow: Boolean) = charging && unmetered && !batteryLow
    fun mustStop(temperatureTenthsC: Int, charging: Boolean) = temperatureTenthsC >= MAX_TEMP_C * 10 || !charging
    fun timeLimitReached(startElapsedMs: Long, nowElapsedMs: Long) = nowElapsedMs - startElapsedMs >= MAX_RUN_MS
}
