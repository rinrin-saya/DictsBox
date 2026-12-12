package box.dicts.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessingEstimateTest {
    @Test
    fun excludesPreInitializationDurationFromFirstEstimate() {
        val estimator = ProcessingTimeEstimator()
        // Simulate 3 seconds of pinyin/aux table loading before active row processing starts.
        estimator.onActivePhaseStarted(3_000L)
        // 10% completed in 1 second of active processing -> ~9 seconds remaining (not ~36s).
        val firstEstimate = estimator.update(4_000L, 0.10f)
        assertEquals(9, firstEstimate)
    }

    @Test
    fun adaptsQuicklyWhenWorkerPoolRampsUpSpeed() {
        val estimator = ProcessingTimeEstimator()
        estimator.onActivePhaseStarted(1_000L)
        // Early slow phase (e.g. 2 workers): 5% per second -> ~19s remaining at 5%.
        val early = estimator.update(2_000L, 0.05f)
        assertEquals(19, early)

        // Faster phase (e.g. 4 workers): 15% per second over the next 3 ticks.
        estimator.update(3_000L, 0.20f)
        estimator.update(4_000L, 0.35f)
        val ramped = estimator.update(5_000L, 0.50f)
        // At 15%/s remaining 50% takes ~3.3s; cumulative rate is 50%/4s = 12.5%/s (4s).
        // Blended estimate should converge to 4s rather than staying near early slow projections.
        assertTrue("Expected estimate around 4s after ramp-up, got $ramped", ramped in 3..5)
    }

    @Test
    fun countsDownSmoothlyWhenProgressSampleRepeatsAndClearsAtCompletion() {
        val estimator = ProcessingTimeEstimator()
        estimator.onActivePhaseStarted(1_000L)
        val initial = estimator.update(2_000L, 0.20f)
        assertEquals(4, initial)

        // Duplicate fraction 1 second later should count down instead of resetting.
        val afterOneSecond = estimator.update(3_000L, 0.20f)
        assertEquals(3, afterOneSecond)

        assertEquals(0, estimator.update(4_000L, 1.0f))
    }
}
