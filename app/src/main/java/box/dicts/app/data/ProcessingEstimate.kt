package box.dicts.app.data

import kotlin.math.ceil

/** Progress estimates can be revised; unknown progress never invents a duration. */
internal fun estimateRemainingSeconds(elapsedMillis: Long, fraction: Float): Int {
    if (!fraction.isFinite() || fraction <= 0f || elapsedMillis < 0L || fraction >= 1f) return 0
    val remaining = elapsedMillis / 1000.0 * (1.0 - fraction) / fraction
    return ceil(remaining).coerceIn(1.0, Int.MAX_VALUE.toDouble()).toInt()
}

/** Count down between estimates using elapsedRealtime, not a wall clock that can jump. */
internal fun countdownSeconds(estimate: Int, updatedAt: Long, now: Long): Int {
    if (estimate <= 0 || updatedAt <= 0L) return 0
    val elapsed = (now - updatedAt).coerceAtLeast(0L)
    val remaining = (estimate.toLong() * 1_000L - elapsed).coerceAtLeast(0L)
    return ((remaining + 999L) / 1_000L).toInt()
}
