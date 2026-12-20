package box.dicts.app.data

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Isolated persistence/lifecycle tests, NOT native-engine accuracy tests.
 * Only a disposable cloudpreview no-backup directory is written; ThemeStore(base) is read-only.
 */
@RunWith(AndroidJUnit4::class)
class SessionRecoveryAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val base get() = instrumentation.targetContext
    private lateinit var root: File
    private lateinit var context: Context
    private val owners = mutableListOf<OwnedVm>()
    private val options = ProcessOptions(mode = ProcessMode.PINYIN_ONLY, weight = 321)
    private val sessionDirectory get() = File(context.noBackupFilesDir, "kirakira-session")
    private val sessionFile get() = File(sessionDirectory, "session.json")
    private val outputDirectory get() = ProcessingArtifactCache(context).outputs
    private fun input(id: String) = File(sessionDirectory, "inputs/" + id + ".bin")
    private fun inputText(id: String) = "fixture input " + id + "\n"

    @Before fun createFixture() {
        check(base.packageName == "box.dicts.app.cloudpreview") { "Never run against production" }
        root = File(base.cacheDir, "session-recovery-" + UUID.randomUUID()).apply { check(mkdirs()) }
        context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = File(root, "no-backup").apply { mkdirs() }
            override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
            override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        }
    }

    @After fun closeFixture() {
        owners.toList().asReversed().forEach(::closeVm)
        if (::root.isInitialized) {
            // Resolve and verify the exact disposable tree before deleting anything.
            check(root.canonicalFile.parentFile == base.cacheDir.canonicalFile)
            check(root.name.startsWith("session-recovery-"))
            check(root.deleteRecursively())
        }
    }

    private data class OwnedVm(
        val vm: MainViewModel,
        val store: ViewModelStore,
        val scopeJob: Job,
        val work: TrackingWork,
    )

    private fun newVm(engine: ProcessingEngine): OwnedVm {
        lateinit var owned: OwnedVm
        instrumentation.runOnMainSync {
            val work = TrackingWork()
            val vm = MainViewModel(context, ThemeStore(base), work, engine)
            val store = ViewModelStore().also { it.put("session-recovery", vm) }
            owned = OwnedVm(vm, store, requireNotNull(vm.viewModelScope.coroutineContext[Job]), work)
        }
        owners.add(owned)
        val restore = MainViewModel::class.java.getDeclaredField("sessionRestoreJob")
            .apply { isAccessible = true }.get(owned.vm) as Job
        await { restore.join() }
        instrumentation.waitForIdleSync()
        return owned
    }

    private fun closeVm(owned: OwnedVm) {
        instrumentation.runOnMainSync {
            owned.vm.sessionWriteInterceptor = null
            owned.vm.sessionWriteCompleted = null
            owned.store.clear()
        }
        await { owned.scopeJob.join() }
        owners.remove(owned)
    }

    private fun <T> await(block: suspend () -> T): T = runBlocking {
        withTimeout(20_000L) { block() }
    }

    /** Exercise real task controls without starting an Android service. */
    private class TrackingWork : BackgroundWork {
        private val registry = BackgroundTaskRegistry()
        private val active = MutableStateFlow<Map<Long, String>>(emptyMap())
        override fun begin(label: String, onStop: () -> Unit): Closeable =
            begin(label, onStop, null, null, null, null)
        override fun begin(label: String, onStop: () -> Unit, onCancel: (() -> Unit)?,
            onPause: (() -> Unit)?, onResume: (() -> Unit)?, secondaryAction: String?,
            onConfirm: (() -> Unit)?): ProgressLease {
            val id = registry.add(label, onStop, onCancel, onPause, onResume, secondaryAction)
            active.update { it + (id to label) }
            return object : ProgressLease {
                override fun update(progress: WorkProgress) { registry.update(id, progress) }
                override fun close() { registry.remove(id); active.update { it - id } }
            }
        }
        override fun clearPaused(label: String) = registry.clearPaused(label)
        fun snapshot() = registry.snapshot()
        fun pause() = registry.pause(requireNotNull(snapshot().taskId))
        fun resume() = registry.resume(requireNotNull(snapshot().taskId))
        fun cancel() = registry.cancel(requireNotNull(snapshot().taskId))
        fun stopAll() = registry.stopAll()
        suspend fun awaitIdle() { active.first { it.isEmpty() } }
        suspend fun awaitImportIdle() { active.first { "导入词库" !in it.values } }
    }

    private data class EngineCall(val id: String, val options: ProcessOptions)

    /** B and C cannot finish until explicitly released; no sleeps or native processing. */
    private inner class GateEngine(private val cancellationCleanup: CompletableDeferred<Unit>? = null) : ProcessingEngine {
        val entered = Channel<EngineCall>(Channel.UNLIMITED)
        val cancelled = Channel<EngineCall>(Channel.UNLIMITED)
        private val recorded = mutableListOf<EngineCall>()
        private val gates = listOf("B", "C").associateWith { CompletableDeferred<Unit>() }
        fun calls(): List<EngineCall> = synchronized(recorded) { recorded.toList() }
        fun release(id: String) { check(gates.getValue(id).complete(Unit)) }
        override suspend fun process(
            file: InputFile,
            options: ProcessOptions,
            onProgress: (Float) -> Unit,
        ): ProcessOutcome {
            val call = EngineCall(file.id, options)
            synchronized(recorded) { recorded.add(call) }
            entered.send(call)
            onProgress(0.25f)
            try {
                // Imported IDs have no gate and complete normally after the original queue.
                gates[file.id]?.await()
            } catch (error: CancellationException) {
                cancelled.trySend(call).getOrThrow()
                withContext(NonCancellable) { cancellationCleanup?.await() }
                throw error
            }
            val output = withContext(Dispatchers.IO) {
                File.createTempFile("session-" + file.id + "-", ".bin", context.cacheDir).apply {
                    writeText("fake processed " + file.id + "\n")
                }
            }
            val result = emptyProcessResult().copy(outputName = file.name)
            onProgress(1f)
            return ProcessOutcome(result, listOf(ProcessOutput(file.name, output, result = result)))
        }
    }

    private fun writeFixture(file: File, text: String): File = file.apply {
        check(parentFile!!.isDirectory || parentFile!!.mkdirs())
        writeText(text, Charsets.UTF_8)
    }

    private fun fileJson(id: String, done: Boolean): JSONObject = JSONObject()
        .put("id", id).put("name", id + ".dict.yaml").put("meta", "fixture")
        .put("status", if (done) FileStatus.PINYIN_DONE.name else FileStatus.PENDING.name)
        .put("hasOutput", done).put("sizeBytes", if (done) 1L else input(id).length())
        .put("uri", JSONObject.NULL).put("modifiedAt", 1L).put("importedAt", 2L)
        .put("processedAt", if (done) 3L else 0L).put("cancelledAt", 0L)
        .put("polyphonicHandled", false).put("specialFormat", JSONObject.NULL)
        .put("sourceDirectory", JSONObject.NULL)

    private fun seedSession() {
        writeFixture(input("B"), inputText("B"))
        writeFixture(input("C"), inputText("C"))
        val completed = writeFixture(File(outputDirectory, "A-0.bin"), "already completed A\n")
        val result = JSONObject().put("totalLines", 0).put("pinyinAdded", 0)
            .put("auxReplaced", 0).put("ambiguousCount", 0).put("elapsedSeconds", 0.0)
            .put("outputName", "A.dict.yaml").put("ambiguousFiles", JSONArray())
            .put("counts", JSONObject()).put("samples", JSONArray()).put("missingChars", "")
        val snapshot = JSONObject().put("version", 5).put("artifactStorage", "cache-v1").put("currentFileId", "B")
            // Deliberately different from queue order: do not infer B,C from library sorting.
            .put("files", JSONArray().put(fileJson("C", false)).put(fileJson("A", true)).put(fileJson("B", false)))
            .put("processingQueue", processingQueueJson(listOf("B", "C").map {
                ProcessingQueueItem(it, autoCandidate = true, options = options)
            }))
            .put("outputsByFile", JSONObject().put("A", JSONArray().put(JSONObject()
                .put("name", "A.dict.yaml").put("file", completed.name).put("sizeBytes", completed.length())
                .put("outputId", "A:0").put("revision", 0L).put("receipt", JSONObject.NULL))))
            .put("resultsByFile", JSONObject().put("A", result))
            .put("lastRunFileIds", JSONArray().put("A")).put("readingOverrides", JSONObject())
        writeFixture(sessionFile, snapshot.toString())
    }

    private fun queueIds(array: JSONArray): List<String> =
        List(array.length()) { array.getJSONObject(it).getString("fileId") }

    private fun assertRecovered(owned: OwnedVm, engine: GateEngine, ids: List<String> = listOf("B", "C")) {
        val state = owned.vm.state.value
        assertFalse(state.recoveryBlocked)
        assertFalse(state.processing)
        assertTrue(state.queuePaused)
        assertTrue(state.canContinueQueue)
        assertTrue(state.showQueue)
        assertEquals(ids, state.queueFiles.map { it.id })
        assertTrue(state.queueFiles.none { it.processing })
        assertFalse(state.autoExportPending)
        assertTrue("Cold restoration must never call the engine", engine.calls().isEmpty())
        ids.forEach { id ->
            assertEquals(FileStatus.PENDING, state.files.single { it.id == id }.status)
            assertFalse(state.files.single { it.id == id }.hasOutput)
            assertTrue(input(id).isFile)
        }
    }

    private fun startTwice(owned: OwnedVm, engine: GateEngine) {
        instrumentation.runOnMainSync { owned.vm.startProcessing(); owned.vm.startProcessing() }
        assertEquals(EngineCall("B", options), await { engine.entered.receive() })
        assertEquals(listOf("B"), engine.calls().map { it.id })
        assertEquals(listOf("B", "C"), owned.vm.state.value.queueFiles.map { it.id })
    }

    private fun finishQueue(owned: OwnedVm, engine: GateEngine) {
        engine.release("B")
        assertEquals(EngineCall("C", options), await { engine.entered.receive() })
        assertEquals(listOf("B", "C"), engine.calls().map { it.id })
        assertTrue(owned.vm.state.value.files.single { it.id == "B" }.hasOutput)
        assertFalse("B input is disposable only after commit", input("B").exists())
        engine.release("C")
        await { owned.work.awaitIdle() }
        val state = owned.vm.state.value
        assertFalse(state.processing)
        assertFalse(state.showQueue)
        assertTrue(state.queueFiles.isEmpty())
        assertFalse(state.autoExportPending)
        listOf("A", "B", "C").forEach { id ->
            assertTrue(state.files.single { it.id == id }.hasOutput)
            assertEquals(FileStatus.PINYIN_DONE, state.files.single { it.id == id }.status)
            assertTrue(state.files.single { it.id == id }.hasOutput)
        }
        assertFalse(input("C").exists())
        assertTrue(queueIds(JSONObject(sessionFile.readText()).getJSONArray("processingQueue")).isEmpty())
        var automatic: ExportPayload? = null
        instrumentation.runOnMainSync { automatic = owned.vm.takeAutoExport() }
        assertNull("Cold-restored autoCandidate must not replay an automatic export", automatic)
    }

    @Test fun coldRecoveryWaitsForContinueAndStartsEachPendingItemExactlyOnce() {
        seedSession()
        val completedBytes = File(outputDirectory, "A-0.bin").readBytes()
        val engine = GateEngine()
        val owned = newVm(engine)
        assertRecovered(owned, engine)
        assertEquals(listOf("C", "A", "B"), owned.vm.state.value.files.map { it.id })
        startTwice(owned, engine)
        finishQueue(owned, engine)
        assertArrayEquals(completedBytes, File(outputDirectory, "A-0.bin").readBytes())
        closeVm(owned)

        // Test actual durable outputs after another ViewModel, not just the published UI flags.
        val freshEngine = GateEngine()
        val fresh = newVm(freshEngine)
        assertTrue(freshEngine.calls().isEmpty())
        assertFalse(fresh.vm.state.value.showQueue)
        assertFalse(fresh.vm.state.value.autoExportPending)
        listOf("A", "B", "C").forEach { id ->
            assertTrue("Durable output lost after recreation: " + id,
                fresh.vm.state.value.files.single { it.id == id }.hasOutput)
        }
    }

    private fun pausedImport(resumeFromHome: Boolean, holdCleanup: Boolean) {
        seedSession()
        val completedBytes = File(outputDirectory, "A-0.bin").readBytes()
        val cleanup = if (holdCleanup) CompletableDeferred<Unit>() else null
        val engine = GateEngine(cleanup)
        val owned = newVm(engine)
        startTwice(owned, engine)
        try {
            instrumentation.runOnMainSync { owned.work.pause() }
            assertEquals(EngineCall("B", options), await { engine.cancelled.receive() })
            val source = writeFixture(File(root, "provider/new.dict.yaml"), "new provider input\n")
            val uri = Uri.parse("content://fixture.session.documents/document/new.dict.yaml")
            val wrapped = resolver(AtomicInteger(), source)
            instrumentation.runOnMainSync { owned.vm.importFiles(wrapped, listOf(uri)) }
            await { owned.work.awaitImportIdle() }
            val state = owned.vm.state.value
            val id = requireNotNull(state.files.single { it.uri == uri.toString() }.id)
            assertTrue("Import must preserve the user's pause", state.queuePaused)
            assertFalse(state.processing)
            assertTrue(state.canContinueQueue)
            assertTrue(state.message.orEmpty().contains("已追加到待继续队列"))
            assertTrue(owned.work.snapshot().paused)
            assertEquals(listOf("B", "C", id), state.queueFiles.map { it.id })
            assertEquals(listOf("B"), engine.calls().map { it.id })
            assertArrayEquals(source.readBytes(), input(id).readBytes())
            assertEquals(listOf("B", "C", id), queueIds(JSONObject(sessionFile.readText()).getJSONArray("processingQueue")))
            instrumentation.runOnMainSync {
                if (resumeFromHome) { owned.vm.startProcessing(); owned.vm.startProcessing() }
                else { owned.work.resume(); owned.work.resume() }
            }
            assertFalse(owned.work.snapshot().paused)
            if (cleanup != null) {
                assertEquals("A new attempt must wait for cancelled engine cleanup", listOf("B"), engine.calls().map { it.id })
                cleanup.complete(Unit)
            }
            assertEquals(EngineCall("B", options), await { engine.entered.receive() })
            engine.release("B")
            assertEquals(EngineCall("C", options), await { engine.entered.receive() })
            engine.release("C")
            assertEquals(EngineCall(id, options), await { engine.entered.receive() })
            await { owned.work.awaitIdle() }
            assertEquals(listOf("B", "B", "C", id), engine.calls().map { it.id })
            assertTrue(owned.vm.state.value.queueFiles.isEmpty())
            assertFalse(owned.vm.state.value.processing)
            listOf("A", "B", "C", id).forEach { fileId ->
                assertEquals(FileStatus.PINYIN_DONE, owned.vm.state.value.files.single { it.id == fileId }.status)
            }
            assertArrayEquals(completedBytes, File(outputDirectory, "A-0.bin").readBytes())
        } finally {
            cleanup?.complete(Unit)
        }
    }

    @Test fun importDuringPauseWaitsForHomeContinueAndKeepsNotificationInSync() {
        pausedImport(resumeFromHome = true, holdCleanup = false)
    }

    @Test fun importDuringCancelledItemCleanupWaitsForNotificationResume() {
        pausedImport(resumeFromHome = false, holdCleanup = true)
    }

    @Test fun rapidResumeThenPauseDuringCleanupDoesNotLoseTheInterruptedItem() {
        seedSession()
        val cleanup = CompletableDeferred<Unit>()
        val engine = GateEngine(cleanup)
        val owned = newVm(engine)
        startTwice(owned, engine)
        try {
            instrumentation.runOnMainSync {
                owned.work.pause()
                owned.vm.startProcessing()
                owned.work.pause()
            }
            assertEquals(EngineCall("B", options), await { engine.cancelled.receive() })
            assertTrue(owned.vm.state.value.queuePaused)
            assertTrue(owned.work.snapshot().paused)
            assertEquals(listOf("B"), engine.calls().map { it.id })
            cleanup.complete(Unit)
            instrumentation.runOnMainSync { owned.work.resume() }
            assertEquals(EngineCall("B", options), await { engine.entered.receive() })
            engine.release("B")
            assertEquals(EngineCall("C", options), await { engine.entered.receive() })
            engine.release("C")
            await { owned.work.awaitIdle() }
            assertEquals(listOf("B", "B", "C"), engine.calls().map { it.id })
            assertTrue(owned.vm.state.value.queueFiles.isEmpty())
            assertFalse(owned.vm.state.value.processing)
        } finally {
            cleanup.complete(Unit)
        }
    }

    @Test fun cancellingTheLastPausedItemKeepsCompletedOutputAndDoesNotReplay() {
        seedSession()
        val saved = JSONObject(sessionFile.readText())
            .put("files", JSONArray().put(fileJson("A", true)).put(fileJson("B", false)))
            .put("processingQueue", processingQueueJson(listOf(ProcessingQueueItem("B", options = options))))
        sessionFile.writeText(saved.toString())
        val completed = File(outputDirectory, "A-0.bin").readBytes()
        val engine = GateEngine()
        val owned = newVm(engine)
        instrumentation.runOnMainSync { owned.vm.startProcessing() }
        assertEquals(EngineCall("B", options), await { engine.entered.receive() })
        instrumentation.runOnMainSync { owned.work.pause() }
        assertEquals(EngineCall("B", options), await { engine.cancelled.receive() })
        instrumentation.runOnMainSync { owned.work.cancel() }
        await { owned.work.awaitIdle() }
        runIdleMaintenance(owned)
        val state = owned.vm.state.value
        assertEquals(listOf("B"), engine.calls().map { it.id })
        assertFalse(state.processing)
        assertFalse(state.canContinueQueue)
        assertTrue(state.queueFiles.isEmpty())
        assertEquals(FileStatus.CANCELLED, state.files.single { it.id == "B" }.status)
        assertEquals(FileStatus.PINYIN_DONE, state.files.single { it.id == "A" }.status)
        assertArrayEquals(completed, File(outputDirectory, "A-0.bin").readBytes())
        assertTrue(queueIds(JSONObject(sessionFile.readText()).getJSONArray("processingQueue")).isEmpty())
    }

    @Test fun failedResultSnapshotDoesNotPublishExportOrConsumePendingInputs() {
        seedSession()
        val engine = GateEngine()
        val owned = newVm(engine)
        assertRecovered(owned, engine)
        startTwice(owned, engine)
        // B's gate proves the continue snapshot is already committed. Install the fault now,
        // rather than guessing that the Nth write is the result snapshot.
        val beforeResult = sessionFile.readBytes()
        val faultReached = CompletableDeferred<Unit>()
        instrumentation.runOnMainSync {
            owned.vm.sessionWriteInterceptor = {
                faultReached.complete(Unit)
                throw IOException("fixture result snapshot failure")
            }
        }
        engine.release("B")
        await { faultReached.await() }
        await { owned.work.awaitIdle() }
        val state = owned.vm.state.value
        assertEquals(listOf("B"), engine.calls().map { it.id })
        assertFalse(state.processing)
        assertTrue(state.queuePaused)
        assertTrue(state.canContinueQueue)
        assertEquals(listOf("B", "C"), state.queueFiles.map { it.id })
        assertEquals(FileStatus.PENDING, state.files.single { it.id == "B" }.status)
        assertFalse(state.files.single { it.id == "B" }.hasOutput)
        assertFalse(state.files.single { it.id == "B" }.hasOutput)
        assertFalse(state.autoExportPending)
        var automatic: ExportPayload? = null
        instrumentation.runOnMainSync { automatic = owned.vm.takeAutoExport() }
        assertNull(automatic)
        assertArrayEquals(beforeResult, sessionFile.readBytes())
        assertEquals(inputText("B"), input("B").readText())
        assertEquals(inputText("C"), input("C").readText())
        assertFalse(JSONObject(sessionFile.readText()).getJSONObject("outputsByFile").has("B"))
        closeVm(owned)

        val retryEngine = GateEngine()
        val retry = newVm(retryEngine)
        assertRecovered(retry, retryEngine)
        assertEquals(inputText("B"), input("B").readText())
        startTwice(retry, retryEngine)
        finishQueue(retry, retryEngine)
    }

    private fun resolver(calls: AtomicInteger, source: File? = null): ContentResolver {
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri): String { calls.incrementAndGet(); return "text/plain" }
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
                calls.incrementAndGet()
                if (source == null) return null
                val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
                return MatrixCursor(columns).apply {
                    addRow(columns.map<String, Any?> { column -> when (column) {
                        OpenableColumns.DISPLAY_NAME -> "new.dict.yaml"
                        OpenableColumns.SIZE -> source.length()
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED -> source.lastModified()
                        else -> null
                    } }.toTypedArray())
                }
            }
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                calls.incrementAndGet()
                check(source != null) { "Blocked recovery must not open the provider" }
                return ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
                throw UnsupportedOperationException()
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
                throw UnsupportedOperationException()
        }
        provider.attachInfo(context, ProviderInfo().apply {
            authority = "fixture.session.documents"
            applicationInfo = context.applicationInfo
            exported = false
            grantUriPermissions = true
        })
        return ContentResolver.wrap(provider)
    }

    private fun assertBlockedImport(original: String) {
        writeFixture(sessionFile, original)
        val oldInput = writeFixture(input("B"), inputText("B"))
        val oldOutput = writeFixture(File(outputDirectory, "A-0.bin"), "keep old output\n")
        val oldDetail = writeFixture(File(sessionDirectory, "details/keep.jsonl"), "keep old detail\n")
        val oldBytes = listOf(sessionFile, oldInput, oldOutput, oldDetail).associateWith { it.readBytes() }
        val engine = GateEngine()
        val owned = newVm(engine)
        assertTrue(owned.vm.state.value.recoveryBlocked)
        assertFalse(owned.vm.state.value.canContinueQueue)
        val calls = AtomicInteger()
        val wrapped = resolver(calls)
        instrumentation.runOnMainSync {
            owned.vm.importFiles(wrapped, listOf(Uri.parse("content://fixture.session.documents/document/dummy.dict.yaml")))
            owned.vm.startProcessing()
        }
        await { owned.work.awaitIdle() }
        assertEquals("Recovery must reject import before any provider I/O", 0, calls.get())
        assertTrue(owned.vm.state.value.recoveryBlocked)
        assertTrue(engine.calls().isEmpty())
        oldBytes.forEach { (file, bytes) -> assertArrayEquals("Protected artifact changed: " + file.name, bytes, file.readBytes()) }
        assertFalse(File(sessionFile.path + ".new").exists())
        assertFalse(File(sessionFile.path + ".bak").exists())
    }

    @Test fun malformedSessionBlocksImportWithoutOpeningOrReplacingOldData() {
        assertBlockedImport("{broken-session")
    }

    @Test fun unsupportedSessionVersionBlocksImportWithoutOpeningOrReplacingOldData() {
        assertBlockedImport(JSONObject().put("version", SESSION_FORMAT_VERSION + 1).put("protected", "future schema").toString())
    }

    @Test fun incompleteCurrentSessionIsProtectedRatherThanTreatedAsEmpty() {
        assertBlockedImport(JSONObject().put("version", 5).put("processingQueue", JSONArray()).toString())
    }

    @Test fun duplicateCurrentFileIdsBlockCleanupAndReplacement() {
        seedSession()
        val root = JSONObject(sessionFile.readText())
        val entries = root.getJSONArray("files")
        entries.put(JSONObject(entries.getJSONObject(0).toString()))
        assertBlockedImport(root.toString())
    }

    @Test fun foregroundStopAfterImportCommitKeepsSnapshotAndInputConsistent() {
        seedSession()
        val engine = GateEngine()
        val owned = newVm(engine)
        assertRecovered(owned, engine)
        val source = writeFixture(File(root, "provider/new.dict.yaml"), "new provider input\n")
        val uri = Uri.parse("content://fixture.session.documents/document/new.dict.yaml")
        val providerCalls = AtomicInteger()
        val wrapped = resolver(providerCalls, source)
        val hookReached = CompletableDeferred<Unit>()
        val stopRequested = AtomicBoolean()
        val stopped = CountDownLatch(1)
        instrumentation.runOnMainSync {
            owned.vm.sessionWriteCompleted = {
                if (stopRequested.compareAndSet(false, true)) {
                    // The writer is on IO and Main is suspended in the commit. Post cancellation
                    // back to Main, never block Main while waiting for an IO hook.
                    check(Handler(Looper.getMainLooper()).post {
                        try { owned.work.stopAll() } finally { stopped.countDown() }
                    })
                    check(stopped.await(20, TimeUnit.SECONDS)) { "Main did not receive foreground stop" }
                    hookReached.complete(Unit)
                }
            }
            owned.vm.importFiles(wrapped, listOf(uri))
        }
        await { hookReached.await() }
        await { owned.work.awaitIdle() }
        instrumentation.runOnMainSync { owned.vm.sessionWriteCompleted = null }
        assertTrue(providerCalls.get() > 0)
        assertTrue(stopRequested.get())
        assertTrue(engine.calls().isEmpty())
        val saved = JSONObject(sessionFile.readText())
        val savedFiles = saved.getJSONArray("files")
        val imported = (0 until savedFiles.length()).map { savedFiles.getJSONObject(it) }
            .single { it.optString("uri") == uri.toString() }
        val id = imported.getString("id")
        assertEquals(FileStatus.PENDING.name, imported.getString("status"))
        assertArrayEquals(source.readBytes(), input(id).readBytes())
        assertEquals(listOf("B", "C", id), queueIds(saved.getJSONArray("processingQueue")))
        assertEquals(FileStatus.PENDING, owned.vm.state.value.files.single { it.id == id }.status)
        closeVm(owned)

        val freshEngine = GateEngine()
        val fresh = newVm(freshEngine)
        assertRecovered(fresh, freshEngine, listOf("B", "C", id))
        assertArrayEquals(source.readBytes(), input(id).readBytes())
    }

    private fun seedLegacySession(): Pair<File, List<File>> {
        seedSession()
        val cache = ProcessingArtifactCache(context)
        val current = File(cache.outputs, "A-0.bin")
        val legacy = writeFixture(File(cache.legacyOutputs, current.name), current.readText())
        check(current.canonicalFile.parentFile == cache.outputs.canonicalFile)
        check(current.delete())
        val data = writeFixture(File(cache.legacyDetails, "dict-details-legacy.jsonl"), "legacy details\n")
        val index = writeFixture(File(cache.legacyDetails, "dict-details-legacy.idx"), "legacy index\n")
        val json = JSONObject(sessionFile.readText())
        json.remove("artifactStorage")
        json.getJSONObject("resultsByFile").getJSONObject("A")
            .put("ambiguousCount", 1).put("ambiguousFiles", JSONArray().put(JSONObject()
                .put("fileId", "A").put("fileName", "A.dict.yaml").put("count", 1)
                .put("dataFile", data.name).put("indexFile", index.name).put("startIndex", 0).put("modifiedAt", 1L)))
        sessionFile.writeText(json.toString())
        return legacy to listOf(data, index)
    }

    private fun clearGeneratedCache() {
        val cache = ProcessingArtifactCache(context).directory
        check(cache.canonicalFile.parentFile == context.cacheDir.canonicalFile)
        if (cache.exists()) check(cache.deleteRecursively())
    }

    private fun runIdleMaintenance(owned: OwnedVm) {
        lateinit var cleanup: Job
        instrumentation.runOnMainSync {
            cleanup = MainViewModel::class.java.getDeclaredMethod("scheduleArtifactCleanup")
                .apply { isAccessible = true }.invoke(owned.vm) as Job
        }
        await { cleanup.join() }
    }

    @Test fun legacyArtifactsMigrateThenClearCachePreservesQueueSettingsAndDoesNotResurrectResults() {
        val (legacy, oldDetails) = seedLegacySession()
        val bytes = legacy.readBytes()
        val detailBytes = oldDetails.associate { it.name to it.readBytes() }
        val settings = writeFixture(File(context.filesDir, "fixture-settings.txt"), "preserve settings")
        val auxiliary = writeFixture(File(context.filesDir, "custom-auxiliary/other.csv"), "preserve user table")
        val engine = GateEngine()
        val owned = newVm(engine)
        assertRecovered(owned, engine)
        assertTrue(owned.vm.state.value.files.single { it.id == "A" }.hasOutput)
        assertEquals("cache-v1", JSONObject(sessionFile.readText()).getString("artifactStorage"))
        val cache = ProcessingArtifactCache(context)
        assertArrayEquals(bytes, File(cache.outputs, legacy.name).readBytes())
        detailBytes.forEach { (name, content) -> assertArrayEquals(content, File(cache.details, name).readBytes()) }
        assertFalse(legacy.exists())
        assertTrue(oldDetails.none { it.exists() })
        closeVm(owned)

        // A leftover old copy must not revive cleared cache once cache-v1 has committed.
        writeFixture(legacy, "obsolete legacy result")
        clearGeneratedCache()
        val freshEngine = GateEngine()
        val fresh = newVm(freshEngine)
        assertRecovered(fresh, freshEngine)
        val cleared = fresh.vm.state.value.files.single { it.id == "A" }
        assertFalse(cleared.hasOutput)
        assertEquals(FileStatus.FAILED, cleared.status)
        assertTrue(cleared.meta.contains("缓存已清理"))
        assertFalse(File(cache.outputs, legacy.name).exists())
        assertFalse(legacy.exists())
        assertTrue(fresh.vm.reportAmbiguityGroups().isEmpty())
        assertEquals("preserve settings", settings.readText())
        assertEquals("preserve user table", auxiliary.readText())
        assertEquals(inputText("B"), input("B").readText())
        assertEquals(inputText("C"), input("C").readText())
    }

    @Test fun currentCacheFormatWithoutStorageMarkerDoesNotGuessLegacyLocations() {
        seedSession()
        val json = JSONObject(sessionFile.readText()).put("version", SESSION_FORMAT_VERSION)
        json.remove("artifactStorage")
        assertBlockedImport(json.toString())
    }

    @Test fun migrationConflictPreservesAuthoritativeLegacyRecordAndAllSourceFiles() {
        val (legacy, details) = seedLegacySession()
        val before = sessionFile.readBytes()
        val originals = (listOf(legacy, input("B"), input("C")) + details).associateWith { it.readBytes() }
        val collision = writeFixture(File(ProcessingArtifactCache(context).outputs, legacy.name), "different cache bytes")
        val collisionBytes = collision.readBytes()
        val owned = newVm(GateEngine())
        assertTrue(owned.vm.state.value.recoveryBlocked)
        assertArrayEquals(before, sessionFile.readBytes())
        originals.forEach { (file, bytes) -> assertArrayEquals(bytes, file.readBytes()) }
        assertEquals("different cache bytes", collision.readText())
        assertArrayEquals(collisionBytes, collision.readBytes())
        assertFalse(JSONObject(sessionFile.readText()).has("artifactStorage"))
    }

    @Test fun exportedReceiptRemainsUsableAfterGeneratedCacheIsCleared() {
        seedSession()
        val cached = File(outputDirectory, "A-0.bin")
        val exported = writeFixture(File(root, "exported/A.dict.yaml"), cached.readText())
        val digest = OutputReceiptAccess.digestFile(exported)
        val receipt = ExternalOutputReceipt("A:0", 0L, localPath = exported.path,
            displayName = exported.name, sizeBytes = digest.sizeBytes, sha256 = digest.sha256)
        val json = JSONObject(sessionFile.readText())
        json.getJSONObject("outputsByFile").getJSONArray("A").getJSONObject(0).put("receipt", receipt.toJsonObject())
        sessionFile.writeText(json.toString())
        val owned = newVm(GateEngine())
        assertTrue(owned.vm.state.value.files.single { it.id == "A" }.hasOutput)
        closeVm(owned)
        clearGeneratedCache()
        val restored = newVm(GateEngine())
        assertTrue(restored.vm.state.value.files.single { it.id == "A" }.hasOutput)
        assertEquals(FileStatus.PINYIN_DONE, restored.vm.state.value.files.single { it.id == "A" }.status)
        var payload: ExportPayload? = null
        instrumentation.runOnMainSync { payload = restored.vm.requestExportFiles(setOf("A")) }
        val savedReceipt = requireNotNull(payload).entries.single().receipt
        assertEquals(receipt, savedReceipt)
        assertEquals(digest, OutputReceiptAccess.copyVerified(context, requireNotNull(savedReceipt), null))
        assertEquals("already completed A\n", exported.readText())
    }

    @Test fun idleCleanupBoundsAbandonedCandidatesWithoutRestartAndKeepsPendingInputs() {
        seedSession()
        val engine = GateEngine()
        val owned = newVm(engine)
        val cache = ProcessingArtifactCache(context)
        val stable = File(cache.outputs, "A-0.bin").readBytes()
        var expectedDurableBytes = -1L
        repeat(4) { round ->
            val abandoned = mutableListOf<File>()
            repeat(12) { index ->
                abandoned += writeFixture(File(cache.outputs, "B-0-v0-" + round + "-" + index + ".bin"), "abandoned candidate")
                abandoned += writeFixture(File(cache.details, "dict-details-" + round + "-" + index + ".jsonl"), "abandoned detail")
                abandoned += writeFixture(File(cache.details, "dict-details-" + round + "-" + index + ".idx"), "abandoned index")
            }
            abandoned += writeFixture(File(cache.outputs, "dict-zip-entry-" + round + ".tmp"), "extracted entry")
            abandoned += writeFixture(File(cache.outputs, "dict-zip-patch-" + round + ".tmp"), "rebuilt archive")
            abandoned += writeFixture(File(cache.outputs, "B-0.bin.migrate-" + round + ".tmp"), "migration temporary")
            abandoned += writeFixture(File(cache.directory, "dict-out-" + round + ".txt"), "abandoned native block")
            runIdleMaintenance(owned)
            assertTrue("All unreferenced candidates must be reclaimed while still in this process", abandoned.none { it.exists() })
            assertArrayEquals(stable, File(cache.outputs, "A-0.bin").readBytes())
            assertEquals(listOf("B", "C"), owned.vm.state.value.queueFiles.map { it.id })
            assertEquals(inputText("B"), input("B").readText())
            assertEquals(inputText("C"), input("C").readText())
            val durableBytes = sessionDirectory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            if (round == 0) expectedDurableBytes = durableBytes else assertEquals(expectedDurableBytes, durableBytes)
            assertTrue(engine.calls().isEmpty())
        }
    }

}
