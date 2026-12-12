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

/**
 * Tracks per-file processing progress and estimates remaining seconds.
 *
 * - Ignores one-time pre-processing initialization by starting the rate clock when the first
 *   positive progress sample arrives (or when explicitly marked ready after initialization).
 * - Blends an exponentially weighted moving average (EWMA) of recent throughput with cumulative
 *   active throughput so worker pool ramp-up (2 -> 4 threads) and I/O warm-up are reflected
 *   promptly without wild early spikes.
 */
internal class ProcessingTimeEstimator(
    private val ewmaAlpha: Double = 0.35,
    private val recentWeight: Double = 0.65,
) {
    private var activeStartedAtMillis: Long = 0L
    private var lastSampleAtMillis: Long = 0L
    private var lastFraction: Float = 0f
    private var smoothedRatePerMillis: Double = 0.0
    private var lastEstimateSeconds: Int = 0

    fun reset(nowMillis: Long = 0L) {
        activeStartedAtMillis = nowMillis.coerceAtLeast(0L)
        lastSampleAtMillis = 0L
        lastFraction = 0f
        smoothedRatePerMillis = 0.0
        lastEstimateSeconds = 0
    }

    /** Marks the end of one-time initialization so subsequent progress measures active work. */
    fun onActivePhaseStarted(nowMillis: Long) {
        if (nowMillis > 0L && lastFraction <= 0f) {
            activeStartedAtMillis = nowMillis
            lastSampleAtMillis = nowMillis
        }
    }

    fun update(nowMillis: Long, rawFraction: Float): Int {
        if (!rawFraction.isFinite() || rawFraction <= 0f || nowMillis <= 0L) return 0
        if (rawFraction >= 1f) {
            lastFraction = 1f
            lastSampleAtMillis = nowMillis
            lastEstimateSeconds = 0
            return 0
        }
        val fraction = rawFraction.coerceIn(0f, 0.9999f)
        if (activeStartedAtMillis <= 0L) {
            activeStartedAtMillis = nowMillis
        }
        val prevFraction = lastFraction
        val prevSampleAt = lastSampleAtMillis
        val deltaFraction = (fraction - prevFraction).toDouble()
        val deltaMillis = if (prevSampleAt > 0L) (nowMillis - prevSampleAt).coerceAtLeast(0L) else 0L

        if (deltaFraction <= 1e-6) {
            if (lastEstimateSeconds > 0 && prevSampleAt > 0L && nowMillis > prevSampleAt) {
                return countdownSeconds(lastEstimateSeconds, prevSampleAt, nowMillis)
            }
            return lastEstimateSeconds
        }

        if (prevFraction > 0f && deltaMillis >= 40L) {
            val instantRate = deltaFraction / deltaMillis.toDouble()
            if (instantRate.isFinite() && instantRate > 0.0) {
                smoothedRatePerMillis = if (smoothedRatePerMillis > 0.0) {
                    ewmaAlpha * instantRate + (1.0 - ewmaAlpha) * smoothedRatePerMillis
                } else {
                    instantRate
                }
            }
        }

        lastFraction = fraction
        lastSampleAtMillis = nowMillis

        val activeElapsedMillis = (nowMillis - activeStartedAtMillis).coerceAtLeast(0L)
        if (activeElapsedMillis < 60L && smoothedRatePerMillis <= 0.0) {
            return lastEstimateSeconds
        }
        val cumulativeRate = if (activeElapsedMillis > 0L) {
            fraction.toDouble() / activeElapsedMillis.toDouble()
        } else {
            0.0
        }
        val effectiveRate = when {
            smoothedRatePerMillis > 0.0 && cumulativeRate > 0.0 ->
                recentWeight * smoothedRatePerMillis + (1.0 - recentWeight) * cumulativeRate
            smoothedRatePerMillis > 0.0 -> smoothedRatePerMillis
            else -> cumulativeRate
        }
        if (!effectiveRate.isFinite() || effectiveRate <= 0.0) return lastEstimateSeconds

        val remainingMillis = (1.0 - fraction.toDouble()) / effectiveRate
        val rawSeconds = ceil(remainingMillis / 1000.0).coerceIn(1.0, Int.MAX_VALUE.toDouble()).toInt()
        val stabilized = if (lastEstimateSeconds > 0 && rawSeconds > lastEstimateSeconds) {
            val maxStepUp = (lastEstimateSeconds * 0.25).toInt().coerceAtLeast(2)
            rawSeconds.coerceAtMost(lastEstimateSeconds + maxStepUp)
        } else {
            rawSeconds
        }
        lastEstimateSeconds = stabilized
        return stabilized
    }
}
