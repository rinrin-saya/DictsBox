package box.dicts.app.data

import org.junit.Assert.assertEquals
import org.junit.Test

class ProcessingEstimateTest {
    @Test fun usesRemainingRatherThanTotalDuration() {
        assertEquals(10, estimateRemainingSeconds(10_000L, 0.5f))
        assertEquals(30, estimateRemainingSeconds(10_000L, 0.25f))
        assertEquals(2, estimateRemainingSeconds(8_000L, 0.8f))
    }
    @Test fun countdownTicksWithoutAnotherProgressCallback() {
        assertEquals(10, countdownSeconds(10, 1_000L, 1_000L))
        assertEquals(9, countdownSeconds(10, 1_000L, 2_000L))
        assertEquals(1, countdownSeconds(10, 1_000L, 10_999L))
        assertEquals(0, countdownSeconds(10, 1_000L, 11_000L))
        assertEquals(0, countdownSeconds(10, 1_000L, 50_000L))
    }
    @Test fun unavailableAndCompletedProgressHaveNoInventedDuration() {
        for (fraction in listOf(0f, -0.1f, Float.NaN, Float.POSITIVE_INFINITY, 1f, 1.1f)) {
            assertEquals(0, estimateRemainingSeconds(10_000L, fraction))
        }
        assertEquals(0, countdownSeconds(10, 0L, 5_000L))
        assertEquals(0, countdownSeconds(0, 5_000L, 6_000L))
    }
    @Test fun revisedEstimateAndFileResetGetNewAnchors() {
        assertEquals(5, countdownSeconds(10, 1_000L, 6_000L))
        assertEquals(7, countdownSeconds(7, 6_000L, 6_000L))
        assertEquals(0, countdownSeconds(0, 0L, 6_000L))
        assertEquals(5, countdownSeconds(5, 10_000L, 9_000L))
    }
}
