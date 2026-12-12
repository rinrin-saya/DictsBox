package box.dicts.app.data

import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Tests real output patching and session commits with only isolated synthetic dictionary data. */
@RunWith(AndroidJUnit4::class)
class ReadingEditQueueAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val base get() = instrumentation.targetContext
    private lateinit var root: File
    private lateinit var context: Context
    private val owners = mutableListOf<OwnedVm>()
    private val release = CountDownLatch(1)
    private val sessionDirectory get() = File(context.noBackupFilesDir, "kirakira-session")
    private val sessionFile get() = File(sessionDirectory, "session.json")
    private val ownerId = "reading-fixture"

    private data class OwnedVm(val vm: MainViewModel, val store: ViewModelStore, val job: Job)

    @Before fun createFixture() {
        check(base.packageName == "box.dicts.app.cloudpreview") { "Never run against production" }
        root = File(base.cacheDir, "reading-queue-" + UUID.randomUUID()).apply { check(mkdirs()) }
        context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = File(root, "no-backup").apply { mkdirs() }
            override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        }
        seedSession()
    }

    @After fun closeFixture() {
        release.countDown()
        owners.toList().asReversed().forEach(::closeVm)
        if (::root.isInitialized) {
            check(root.canonicalFile.parentFile == base.cacheDir.canonicalFile)
            check(root.name.startsWith("reading-queue-"))
            check(root.deleteRecursively())
        }
    }

    private fun <T> await(block: suspend () -> T): T = runBlocking { withTimeout(20_000) { block() } }

    private fun newVm(): OwnedVm {
        lateinit var owned: OwnedVm
        instrumentation.runOnMainSync {
            val vm = MainViewModel(context, ThemeStore(base))
            val store = ViewModelStore().also { it.put("reading-queue", vm) }
            owned = OwnedVm(vm, store, requireNotNull(vm.viewModelScope.coroutineContext[Job]))
        }
        owners.add(owned)
        val restore = MainViewModel::class.java.getDeclaredField("sessionRestoreJob")
            .apply { isAccessible = true }.get(owned.vm) as Job
        await { restore.join() }
        instrumentation.waitForIdleSync()
        assertFalse(owned.vm.state.value.recoveryBlocked)
        assertTrue(owned.vm.state.value.files.single().hasOutput)
        return owned
    }

    private fun closeVm(owned: OwnedVm) {
        instrumentation.runOnMainSync {
            owned.vm.sessionWriteInterceptor = null
            owned.vm.sessionWriteCompleted = null
            owned.store.clear()
        }
        await { owned.job.join() }
        owners.remove(owned)
    }

    private fun seedSession() {
        check(sessionDirectory.isDirectory || sessionDirectory.mkdirs())
        val outputDirectory = ProcessingArtifactCache(context).outputs.apply { check(mkdirs()) }
        val source = File(outputDirectory, ownerId + "-0.bin").apply { writeText("啊\tā\t5\n") }
        val writer = AmbiguousDetailWriter(ProcessingArtifactCache(context).details)
        writer.appendEncodedEntry(JSONObject().put("fileId", ownerId).put("fileName", "words.txt")
            .put("line", 1).put("word", "啊").put("pinyin", "ā").put("message", "多音字：啊")
            .put("readings", JSONArray().put(JSONObject().put("character", "啊").put("used", "ā")
                .put("others", JSONArray(listOf("á", "ǎ"))).put("index", 0)
                .put("replacementValues", JSONObject().put("ā", "ā").put("á", "á").put("ǎ", "ǎ")))))
        writer.close()
        val summary = writer.summaries().single()
        val result = JSONObject().put("totalLines", 1).put("pinyinAdded", 1).put("auxReplaced", 0)
            .put("ambiguousCount", 1).put("elapsedSeconds", 0.1).put("outputName", "words.txt")
            .put("counts", JSONObject()).put("samples", JSONArray()).put("missingChars", "")
            .put("ambiguousFiles", JSONArray().put(JSONObject().put("fileId", ownerId).put("fileName", "words.txt")
                .put("count", summary.count).put("dataFile", File(summary.dataPath).name)
                .put("indexFile", File(summary.indexPath).name).put("startIndex", summary.startIndex).put("modifiedAt", 1L)))
        val snapshot = JSONObject().put("version", 5).put("artifactStorage", "cache-v1").put("currentFileId", ownerId)
            .put("files", JSONArray().put(JSONObject().put("id", ownerId).put("name", "words.txt")
                .put("meta", "已处理").put("status", FileStatus.PINYIN_DONE.name).put("hasOutput", true)
                .put("sizeBytes", source.length()).put("processedAt", 1L)))
            .put("processingQueue", JSONArray()).put("readingOverrides", JSONObject())
            .put("lastRunFileIds", JSONArray().put(ownerId))
            .put("resultsByFile", JSONObject().put(ownerId, result))
            .put("outputsByFile", JSONObject().put(ownerId, JSONArray().put(JSONObject()
                .put("outputId", ownerId + ":0").put("revision", 0L).put("file", source.name)
                .put("name", "words.txt").put("sizeBytes", source.length()).put("receipt", JSONObject.NULL))))
        sessionFile.writeText(snapshot.toString())
    }

    private fun enqueue(owned: OwnedVm, selected: String, displayedExpected: String) {
        instrumentation.runOnMainSync {
            owned.vm.enqueueAmbiguousReading(ownerId, 1, 0, selected,
                replacementValue = selected, expectedValue = displayedExpected, expectedWord = "啊")
        }
    }

    private fun persistedOutput(): File {
        val json = JSONObject(sessionFile.readText())
        val name = json.getJSONObject("outputsByFile").getJSONArray(ownerId).getJSONObject(0).getString("file")
        return File(ProcessingArtifactCache(context).outputs, name)
    }

    private fun assertReading(owned: OwnedVm, expected: String, label: String?) {
        assertEquals("啊\t" + expected + "\t5\n", persistedOutput().readText())
        val entry = await { owned.vm.readAmbiguousPage(ownerId, 0, 10, "") }.entries.single()
        assertEquals(expected, entry.pinyin)
        assertEquals(expected, entry.readings.single().used)
        assertEquals(label, entry.readings.single().replacementLabel)
    }

    private fun exerciseQueuedReplacement(failFirstCommit: Boolean) {
        val owned = newVm()
        val firstWrite = CountDownLatch(1)
        val writes = AtomicInteger()
        instrumentation.runOnMainSync {
            owned.vm.sessionWriteInterceptor = {
                if (writes.incrementAndGet() == 1) {
                    firstWrite.countDown()
                    check(release.await(20, TimeUnit.SECONDS)) { "Test did not release first commit" }
                    if (failFirstCommit) throw IOException("one-shot injected snapshot failure")
                }
            }
        }
        enqueue(owned, "á", "ā")
        try {
            assertTrue("First request must reach the real snapshot writer", firstWrite.await(20, TimeUnit.SECONDS))
            enqueue(owned, "ǎ", "á")
            assertEquals("ǎ", owned.vm.state.value.readingPreviews[ownerId]?.get("1:0"))
        } finally { release.countDown() }
        await { owned.vm.state.first { it.readingPreviews.isEmpty() && it.readingEditRevision >= 2L } }
        assertTrue("Both commits must have been attempted", writes.get() >= 2)
        assertReading(owned, "ǎ", "ā→ǎ")
        closeVm(owned)

        val restored = newVm()
        assertReading(restored, "ǎ", "ā→ǎ")
        enqueue(restored, "ā", "ǎ")
        await { restored.vm.state.first { it.readingPreviews.isEmpty() && it.readingEditRevision > 0L } }
        assertReading(restored, "ā", null)
        assertTrue(restored.vm.state.value.files.single().hasOutput)
    }

    @Test fun queuedEditsOutliveRowsAndPreserveOriginalIdentityAfterReload() {
        exerciseQueuedReplacement(failFirstCommit = false)
    }

    @Test fun laterTapRebasesOnSavedReadingAfterFirstCommitFails() {
        exerciseQueuedReplacement(failFirstCommit = true)
    }
}
