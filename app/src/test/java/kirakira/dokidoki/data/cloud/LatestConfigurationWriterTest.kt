package kirakira.dokidoki.data.cloud

import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class LatestConfigurationWriterTest {
    @Test fun loadingAndInitialEmptyCredentialsNeverWrite() {
        val writes = mutableListOf<String>()
        val store = LatestConfigurationWriter("") { writes += it }
        store.replaceLoaded("already-encrypted-credential")
        store.flush()
        assertEquals("already-encrypted-credential", store.current())
        assertTrue(writes.isEmpty())
    }

    @Test fun rapidEditsAreCoalescedToTheLatestValue() {
        val writes = mutableListOf<Int>()
        val store = LatestConfigurationWriter(0) { writes += it }
        repeat(100) { store.update { it + 1 } }
        assertTrue(store.hasPending())
        store.flush()
        store.flush()
        assertEquals(listOf(100), writes)
        assertFalse(store.hasPending())
    }

    @Test fun concurrentFlushesSerializeAndDrainEditsDuringAnActiveWrite() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val active = AtomicInteger()
        val maximum = AtomicInteger()
        val writes = Collections.synchronizedList(mutableListOf<Int>())
        val store = LatestConfigurationWriter(0) { value: Int ->
            val count = active.incrementAndGet()
            maximum.updateAndGet { maxOf(it, count) }
            try {
                if (value == 1) { started.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
                writes += value
            } finally { active.decrementAndGet() }
        }
        val executor = Executors.newFixedThreadPool(2)
        try {
            store.update { 1 }
            val first = executor.submit { store.flush() }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            store.update { 2 }
            val second = executor.submit { store.flush() }
            release.countDown()
            first.get(5, TimeUnit.SECONDS); second.get(5, TimeUnit.SECONDS)
            assertEquals(listOf(1, 2), writes)
            assertEquals(1, maximum.get())
            assertFalse(store.hasPending())
        } finally { release.countDown(); executor.shutdownNow() }
    }

    @Test fun aFailedWriteRemainsPendingAndTheNextFlushUsesTheLatestEdit() {
        var fail = true
        val writes = mutableListOf<Int>()
        val store = LatestConfigurationWriter(0) { value: Int ->
            if (fail) throw IOException("fake storage error")
            writes += value
        }
        store.update { 1 }
        assertThrows(IOException::class.java) { store.flush() }
        assertTrue(store.hasPending())
        store.update { 2 }; fail = false; store.flush()
        assertEquals(listOf(2), writes)
        assertFalse(store.hasPending())
    }

    @Test fun clearingCredentialsAndUpdatingAnUnrelatedFieldCannotResurrectTheOldCredential() {
        data class Settings(val name: String, val credential: String)
        val writes = mutableListOf<Settings>()
        val store = LatestConfigurationWriter(Settings("old", "sample")) { writes += it }
        store.update { it.copy(credential = "") }
        store.update { it.copy(name = "new") }
        store.flush()
        assertEquals(Settings("new", ""), writes.single())
    }

    @Test fun reloadingCannotDiscardPendingUnsavedEdits() {
        val store = LatestConfigurationWriter(0) { _: Int -> }
        store.update { 1 }
        assertThrows(IllegalStateException::class.java) { store.replaceLoaded(0) }
        assertEquals(1, store.current())
    }
}
