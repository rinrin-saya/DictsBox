package box.dicts.app.data

import org.junit.Assert.*
import org.junit.Test

class BackgroundTaskActionsTest {
    @Test fun controlsAreIdempotentAndBoundToTheirLease() {
        val registry = BackgroundTaskRegistry(); val calls = mutableListOf<String>()
        val first = registry.add("processing", { calls += "stop" }, { calls += "cancel" }, { calls += "pause" }, { calls += "resume" }, null)
        val next = registry.add("next", { calls += "next" })
        registry.update(first, WorkProgress("processing", 25))
        registry.pause(first); registry.pause(first); assertTrue(registry.snapshot().paused)
        registry.resume(first); registry.resume(first); assertFalse(registry.snapshot().paused)
        registry.pause(first); assertTrue(registry.clearPaused("processing")); assertFalse(registry.snapshot().paused)
        registry.cancel(first); registry.cancel(first); registry.pause(first); registry.resume(first)
        assertEquals(listOf("pause", "resume", "pause", "cancel"), calls)
        registry.remove(first); registry.cancel(first); registry.pause(first); registry.resume(first)
        assertEquals(next, registry.snapshot().taskId); assertEquals(listOf("pause", "resume", "pause", "cancel"), calls)
    }

    @Test fun nonCancellableLeaseHasNoNotificationCancelAction() {
        val registry = BackgroundTaskRegistry(); var stopped = false
        val id = registry.add("operation", { stopped = true })
        assertFalse(registry.snapshot().supportsCancel); registry.cancel(id); assertFalse(stopped)
        registry.stopAll(); assertTrue(stopped)
    }
    @Test fun categoriesKeepTheirProgressAndActionsIndependent() {
        val registry = BackgroundTaskRegistry()
        val ids = TaskCategory.entries.associateWith { category ->
            registry.add(category.title, {}, {}, {}, {}, null, category)
        }
        ids.forEach { (category, id) -> registry.update(id, WorkProgress(category.title, id.toInt() * 10)) }
        val snapshots = registry.snapshots()
        assertEquals(3, snapshots.size)
        snapshots.forEach { snapshot ->
            assertEquals(ids[snapshot.category], snapshot.taskId)
            assertEquals(snapshot.category.title, snapshot.title)
            assertEquals(snapshot.category.title, snapshot.progress?.stage)
            assertEquals(snapshot.category != TaskCategory.DICTIONARY, snapshot.supportsPauseResume)
        }
        registry.cancel(ids.getValue(TaskCategory.DICTIONARY))
        registry.remove(ids.getValue(TaskCategory.DICTIONARY))
        assertEquals(setOf(TaskCategory.DOWNLOAD, TaskCategory.UPLOAD), registry.snapshots().map { it.category }.toSet())
        assertTrue(registry.snapshot(TaskCategory.DOWNLOAD).supportsCancel)
    }
    @Test fun uploadConfirmationIsBoundToItsLeaseAndCanOnlyRunOnce() {
        val registry = BackgroundTaskRegistry()
        var confirmations = 0
        var cancellations = 0
        val id = registry.add(
            label = "确认上传", onStop = {}, onCancel = { cancellations++ }, onPause = null, onResume = null,
            secondaryAction = null, category = TaskCategory.UPLOAD, onConfirm = { confirmations++ },
        )
        registry.update(id, WorkProgress("等待确认", confirmationTitle = "覆盖"))
        assertEquals("覆盖", registry.snapshot().confirmationTitle)
        registry.confirm(id); registry.confirm(id); registry.cancel(id)
        assertEquals(1, confirmations)
        assertEquals(0, cancellations)
        registry.remove(id)
        registry.confirm(id)
        val next = registry.add("新上传", {}, {}, null, { confirmations++ }, null, TaskCategory.UPLOAD)
        registry.confirm(next)
        assertEquals(1, confirmations)
    }
}
