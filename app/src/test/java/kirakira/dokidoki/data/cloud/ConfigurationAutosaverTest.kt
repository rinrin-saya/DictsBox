package kirakira.dokidoki.data.cloud

import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ConfigurationAutosaverTest {
    @Test fun loadingAMaskedCredentialDoesNotSaveAnInitialEmptyField() = runBlocking {
        val writes = mutableListOf<String>()
        val writer = LatestConfigurationWriter("") { writes += it }
        writer.replaceLoaded("stored-credential")
        val saver = ConfigurationAutosaver(writer::flush, { throw AssertionError(it) }, 60_000)
        withTimeout(5_000) { saver.flush()!!.join(); saver.close().join() }
        assertTrue(writes.isEmpty())
        assertEquals("stored-credential", writer.current())
    }

    @Test fun rapidTaskEditsPersistOnlyTheLatestCompleteConfiguration() = runBlocking {
        data class Config(val tasks: List<DownloadTask>, val token: String)
        var savedTasks = ""
        var savedToken = ""
        val writes = AtomicInteger()
        val writer = LatestConfigurationWriter(Config(listOf(DownloadTask("draft")), "")) { value ->
            savedTasks = JSONObject().put("downloadTasks", DownloadTasks.json(value.tasks)).toString()
            savedToken = value.token
            writes.incrementAndGet()
        }
        val saver = ConfigurationAutosaver(writer::flush, { throw AssertionError(it) }, 60_000)
        try {
            repeat(100) { index ->
                writer.update { it.copy(tasks = listOf(DownloadTask("draft", "任务 $index", "https://example.com/$index")), token = "sample-$index") }
                saver.request()
            }
            withTimeout(5_000) { saver.flush()!!.join() }
            assertEquals(1, writes.get())
            assertEquals(writer.current().tasks, DownloadTasks.read(JSONObject(savedTasks)))
            assertEquals("sample-99", savedToken)
        } finally { withTimeout(5_000) { saver.close().join() } }
    }

    @Test fun closeDrainsTheLastEditEvenIfTheCallingUiScopeHasBeenCancelled() = runBlocking {
        val writes = mutableListOf<String>()
        val writer = LatestConfigurationWriter("old") { writes += it }
        val saver = ConfigurationAutosaver(writer::flush, { throw AssertionError(it) }, 60_000)
        val caller = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        caller.launch { writer.update { "last edit" }; saver.request() }.join()
        caller.cancel()
        withTimeout(5_000) { saver.close().join() }
        assertEquals(listOf("last edit"), writes)
        assertFalse(writer.hasPending())
        assertSame(saver.close(), saver.close())
    }

    @Test fun editsDuringAnActiveWriteAreDrainedOnceWithoutConcurrentFileWriters() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val active = AtomicInteger()
        val maximum = AtomicInteger()
        val writes = Collections.synchronizedList(mutableListOf<Int>())
        val writer = LatestConfigurationWriter(0) { value: Int ->
            val count = active.incrementAndGet()
            maximum.updateAndGet { maxOf(it, count) }
            try {
                if (value == 1) { started.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
                writes += value
            } finally { active.decrementAndGet() }
        }
        val saver = ConfigurationAutosaver(writer::flush, { throw AssertionError(it) }, 60_000)
        try {
            writer.update { 1 }; saver.flush()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            writer.update { 2 }; saver.request()
            val closing = saver.close()
            release.countDown()
            withTimeout(5_000) { closing.join() }
            assertEquals(listOf(1, 2), writes)
            assertEquals(1, maximum.get())
            assertFalse(writer.hasPending())
        } finally { release.countDown(); withTimeout(5_000) { saver.close().join() } }
    }

    @Test fun failedAutomaticSaveKeepsPendingAndExplicitFlushRetriesTheNewestEdit() = runBlocking {
        var fail = true
        val errors = Collections.synchronizedList(mutableListOf<Exception>())
        val writes = mutableListOf<Int>()
        val writer = LatestConfigurationWriter(0) { value: Int ->
            if (fail) throw IOException("sample storage failure")
            writes += value
        }
        val saver = ConfigurationAutosaver(writer::flush, { errors += it }, 60_000)
        try {
            writer.update { 1 }; withTimeout(5_000) { saver.flush()!!.join() }
            assertTrue(writer.hasPending())
            assertEquals(1, errors.size)
            fail = false; writer.update { 2 }
            withTimeout(5_000) { saver.flush()!!.join() }
            assertEquals(listOf(2), writes)
            assertFalse(writer.hasPending())
        } finally { withTimeout(5_000) { saver.close().join() } }
    }

    @Test fun pendingTokenClearSurvivesPageCloseAndUnrelatedTaskEdits() = runBlocking {
        data class Config(val name: String, val token: String)
        val writes = mutableListOf<Config>()
        val writer = LatestConfigurationWriter(Config("before", "old-credential")) { writes += it }
        val saver = ConfigurationAutosaver(writer::flush, { throw AssertionError(it) }, 60_000)
        writer.update { it.copy(token = "") }; saver.request()
        writer.update { it.copy(name = "after") }; saver.request()
        withTimeout(5_000) { saver.close().join() }
        assertEquals(listOf(Config("after", "")), writes)
    }
}
