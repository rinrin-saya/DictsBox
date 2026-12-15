package box.dicts.app.data.cloud

import java.io.Closeable
import box.dicts.app.data.BackgroundTaskRegistry
import box.dicts.app.data.BackgroundWork
import box.dicts.app.data.ProgressLease
import box.dicts.app.data.WorkProgress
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
    @Test fun progressFollowsTheOldestReportingLeaseAndIgnoresLateUpdates() {
        val registry = BackgroundTaskRegistry()
        val plain = registry.add("导入") {}
        assertNull(registry.snapshot().progress)
        val download = registry.add("下载") {}
        val upload = registry.add("上传") {}
        val partial = WorkProgress("下载中", 42)
        assertTrue(registry.update(download, partial))
        assertFalse(registry.update(download, partial))
        assertTrue(registry.update(upload, WorkProgress.upload(1, 2)))
        assertEquals("下载 · 另有 2 项", registry.snapshot().title)
        assertEquals("下载中 · 42%", registry.snapshot().text)
        registry.remove(download)
        assertFalse(registry.update(download, WorkProgress("写入中")))
        assertEquals(WorkProgress("上传文件 · 1/2", 50), registry.snapshot().progress)
        registry.stopAll()
        assertFalse(registry.update(upload, WorkProgress.upload(2, 2)))
        registry.remove(upload)
        assertNull(registry.snapshot().progress)
        assertEquals("导入", registry.snapshot().text)
        registry.remove(plain)
        assertEquals("任务已结束", registry.snapshot().text)
    }

    @Test fun uploadHasNoPercentageUntilMeasuredOrWhileCommitting() {
        assertNull(WorkProgress.upload(0, 0).percent)
        assertEquals(WorkProgress("上传文件 · 0/3", 0), WorkProgress.upload(0, 3))
        assertEquals(WorkProgress("提交中 · 已上传 3 个文件"), WorkProgress.upload(3, 3))
    }

    @Test fun reportsUseOnlyTheirOwnLeaseAndPlainLeasesStillWork() = runBlocking {
        val events = mutableListOf<String>()
        val work = BackgroundWork { label, _ -> object : ProgressLease {
            override fun update(progress: WorkProgress) { events += label + progress.stage }
            override fun close() { events += "完成" }
        } }
        launchWithBackgroundWork(work, "词库") { report -> report(WorkProgress("保存中")) }.join()
        launchWithBackgroundWork(BackgroundWork.None, "预览") { report -> report(WorkProgress("检查中")) }.join()
        assertEquals(listOf("词库保存中", "完成"), events)
    }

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
