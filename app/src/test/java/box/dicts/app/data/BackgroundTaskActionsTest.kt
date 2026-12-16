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
}
