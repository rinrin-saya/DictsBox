package box.dicts.app.data.cloud

import java.io.Closeable
import box.dicts.app.data.BackgroundTaskRegistry
import box.dicts.app.data.BackgroundWork
import box.dicts.app.data.launchWithBackgroundWork
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class BackgroundWorkTest {
    @Test fun overlappingLeasesKeepIndependentOwnershipAndOldIdsCannotReleaseNewWork() {
        val registry = BackgroundTaskRegistry()
        var stopped = 0
        val download = registry.add("下载") { stopped++ }
        val processing = registry.add("处理") { stopped++ }
        registry.remove(download)
        assertEquals(listOf("处理"), registry.labels())
        registry.stopAll()
        assertEquals(1, stopped)
        assertThrows(IllegalStateException::class.java) { registry.add("新上传") {} }
        registry.remove(processing)
        val upload = registry.add("上传") {}
        registry.remove(download)
        assertEquals(listOf("上传"), registry.labels())
        registry.remove(upload)
        assertTrue(registry.labels().isEmpty())
    }

    @Test fun leaseIsReleasedOnlyAfterCancelledWorkActuallyFinishesCleanup() = runBlocking {
        withTimeout(5_000) {
            val owner = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val cleaning = CompletableDeferred<Unit>()
            val allowCleanup = CompletableDeferred<Unit>()
            var releases = 0
            var stop: (() -> Unit)? = null
            val work = BackgroundWork { _, onStop -> stop = onStop; Closeable { releases++ } }
            try {
                val task = owner.launchWithBackgroundWork(work, "处理") {
                    try { awaitCancellation() } finally {
                        withContext(NonCancellable) { cleaning.complete(Unit); allowCleanup.await() }
                    }
                }
                requireNotNull(stop).invoke()
                cleaning.await()
                assertEquals(0, releases)
                assertFalse(task.isCompleted)
                allowCleanup.complete(Unit)
                task.join()
                assertEquals(1, releases)
            } finally { allowCleanup.complete(Unit); owner.cancel() }
        }
    }

    @Test fun failureToAcquireForegroundOwnershipNeverRunsTheOperation() = runBlocking {
        var ran = false
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            assertThrows(IllegalStateException::class.java) {
                owner.launchWithBackgroundWork(BackgroundWork { _, _ -> throw IllegalStateException("denied") }, "上传") { ran = true }
            }
            assertFalse(ran)
        } finally { owner.cancel() }
    }
}
