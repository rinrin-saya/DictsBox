package box.dicts.app.data

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.BufferedOutputStream
import java.util.UUID
import java.nio.charset.Charset
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val MAX_SOURCE_DIRECTORY_SEARCH_DOCUMENTS = 10_000
private const val MAX_RIME_HEADER_SCAN_CHARS = 2 * 1024 * 1024
private const val MAX_RIME_HEADER_LINE_CHARS = 256 * 1024
private val RIME_HEADER_NAME_REGEX = Regex("^name\\s*:\\s*(.*?)\\s*$")

class MainViewModel(
    context: Context,
    private val themeStore: ThemeStore,
    private val backgroundWork: BackgroundWork = BackgroundWork.None,
    private val processingEngineOverride: ProcessingEngine? = null,
) : ViewModel() {
    private val appContext = context.applicationContext
    private val engineDelegate = lazy { KotlinProcessingEngine(appContext) }
    private val engine by engineDelegate
    private val processor: ProcessingEngine get() = processingEngineOverride ?: engine
    private val exportStore by lazy { ExportStore(appContext) }
    private val inputFiles = HashMap<String, InputFile>()
    private val outputsByFile = LinkedHashMap<String, List<ProcessOutput>>()
    private val resultsByFile = LinkedHashMap<String, ProcessResult>()
    private var lastRunFileIds = mutableListOf<String>()
    private var pendingExport: ExportPayload? = null
    private var autoExportPayload: ExportPayload? = null
    private val _outputRelinkRequest = MutableStateFlow<ExternalOutputReceipt?>(null)
    val outputRelinkRequest = _outputRelinkRequest.asStateFlow()
    private var pendingOutputRelink: ExternalOutputReceipt? = null

    private val processingQueue = ArrayDeque<ProcessingQueueItem>()
    private data class QueuedReadingEdit(val token: String, val fileId: String, val line: Int, val index: Int, val reading: String, val toneChange: Boolean, val expectedWord: String?, val replacementValue: String?)
    private val queuedReadingEdits = ArrayDeque<QueuedReadingEdit>()
    private val latestReadingEditTokens = HashMap<String, String>()
    private var readingEditQueueRunning = false
    private var readingEditSequence = 0L
    private var activeQueueItem: ProcessingQueueItem? = null
    private var queuePaused = false
    private var queuePauseSignal: CompletableDeferred<Unit>? = null
    private var pausedItemJob: Job? = null
    private var queueStarting = false
    private var queueRunning = false
    private var queueDisplayEnabled = false
    private var processingJob: Job? = null
    @Volatile private var cancelRequested = false
    private var activeFileId: String? = null
    // Queue and publication are confined to Main; the active child can be cancelled independently.
    private var activeItemJob: Job? = null

    private val _state = MutableStateFlow(DictUiState())
    val state: StateFlow<DictUiState> = _state.asStateFlow()

    private val sessionDirectory = File(appContext.noBackupFilesDir, "kirakira-session")
    private val sessionInputDirectory = File(sessionDirectory, "inputs")
    private val artifactCache = ProcessingArtifactCache(appContext)
    private val sessionOutputDirectory = artifactCache.outputs
    private val sessionDetailDirectory = artifactCache.details
    private val sessionFile = File(sessionDirectory, "session.json")
    private val sessionWriteMutex = Mutex()
    private val sessionMutationMutex = Mutex()
    @Volatile private var sessionRecoveryBlocked = false
    internal var sessionWriteInterceptor: (() -> Unit)? = null
    internal var sessionWriteCompleted: (() -> Unit)? = null
    private val outputPatchMutex = Mutex()
    private val ambiguousReadingOverrides = LinkedHashMap<String, LinkedHashMap<String, String>>()
    private val sessionRevision = AtomicLong()
    private var lastWrittenSessionRevision = 0L
    private var restoredLegacySession = false
    private var migratedProcessingArtifacts = false

    private data class SessionSnapshot(
        val files: List<DictFile>,
        val currentFileId: String?,
        val outputsByFile: Map<String, List<ProcessOutput>>,
        val resultsByFile: Map<String, ProcessResult>,
        val lastRunFileIds: List<String>,
        val readingOverrides: Map<String, Map<String, String>> = emptyMap(),
        val processingQueue: List<ProcessingQueueItem>? = null,
        val artifactsInCache: Boolean = true,
    )

    private val sessionRestoreJob = viewModelScope.launch(Dispatchers.IO) { restoreSession() }

    init {
        viewModelScope.launch {
            themeStore.snapshot.collect { snapshot ->
                val saved = snapshot.settings
                _state.update {
                    it.copy(
                        themeMode = snapshot.themeMode,
                        processMode = saved.processMode,
                        auxType = saved.auxType,
                        tone = saved.tone,
                        outputDelimiter = saved.outputDelimiter,
                        inputEncoding = saved.inputEncoding,
                        weight = saved.weight,
                        replaceAux = saved.replaceAux,
                        replacePinyin = saved.replacePinyin,
                        wordColumn = saved.wordColumn,
                        pinyinColumn = saved.pinyinColumn,
                        sortMode = saved.sortMode,
                        sortDescending = saved.sortDescending,
                        reportSortMode = saved.reportSortMode,
                        reportSortDescending = saved.reportSortDescending,
                        sourceDirectoryUri = saved.sourceDirectoryUri,
                        sourceDirectoryName = saved.sourceDirectoryName,
                        exportPathMode = saved.exportPathMode,
                        exportToSourceDirectory = saved.exportToSourceDirectory,
                        exportDirectoryUri = saved.exportDirectoryUri,
                        exportDirectoryName = saved.exportDirectoryName,
                        exportConflictMode = saved.exportConflictMode,
                        multiFileExportMode = saved.multiFileExportMode,
                        blurBars = saved.blurBars,
                        specialProfiles = saved.specialProfiles,
                    )
                }
            }
        }
    }

    private suspend fun restoreSession() {
        val snapshot = try {
            readSessionSnapshot()?.let { saved -> if (saved.artifactsInCache) saved else migrateProcessingArtifacts(saved) }
        } catch (error: Exception) {
            withContext(Dispatchers.Main.immediate) {
                sessionRecoveryBlocked = true
                _state.update { it.copy(recoveryBlocked = true, message = "本地处理记录读取失败，旧记录与文件已保护：${error.message ?: "记录格式无效"}") }
            }
            return
        } ?: run {
            // A forced stop can leave copied inputs before the first session snapshot is saved.
            // With no session or backup, those files are unreferenced; invalid sessions are kept above.
            val temporaryClean = AppTemporaryFiles.pruneProcessingOutputs(artifactCache.directory)
            val inputsClean = AppTemporaryFiles.pruneInputs(sessionInputDirectory, emptySet())
            val outputsClean = AppTemporaryFiles.pruneSessionArtifacts(sessionOutputDirectory, emptySet(), details = false)
            val detailsClean = AppTemporaryFiles.pruneSessionArtifacts(sessionDetailDirectory, emptySet(), details = true)
            val legacyOutputsClean = AppTemporaryFiles.pruneSessionArtifacts(artifactCache.legacyOutputs, emptySet(), details = false)
            val legacyDetailsClean = AppTemporaryFiles.pruneSessionArtifacts(artifactCache.legacyDetails, emptySet(), details = true)
            if (!temporaryClean || !inputsClean || !outputsClean || !detailsClean || !legacyOutputsClean || !legacyDetailsClean) {
                _state.update { it.copy(message = "部分词库输入缓存未能清理，将在下次启动重试") }
            }
            return
        }

        val restoredInputs = linkedMapOf<String, InputFile>()
        val restoredOutputs = linkedMapOf<String, List<ProcessOutput>>()
        val restoredResults = linkedMapOf<String, ProcessResult>()
        var cacheWasCleared = false
        val lostOutputIds = mutableSetOf<String>()
        val restoredFiles = snapshot.files.map { file ->
            val id = file.id
            if (id == null || !isSafeSessionId(id)) return@map file

            val input = File(sessionInputDirectory, "$id.bin")
            val needsInput = file.status == FileStatus.PENDING
            if (needsInput && input.isFile) restoredInputs[id] = InputFile(id, file.name, input, input.length())

            val result = snapshot.resultsByFile[id]?.let { saved ->
                val available = saved.ambiguousFiles.filter { summary ->
                    cacheArtifactReadable(sessionDetailDirectory, File(summary.dataPath)) &&
                        cacheArtifactReadable(sessionDetailDirectory, File(summary.indexPath))
                }
                if (available.size != saved.ambiguousFiles.size) cacheWasCleared = true
                saved.copy(ambiguousFiles = available)
            }
            if (result != null) restoredResults[id] = result
            val outputs = snapshot.outputsByFile[id].orEmpty().mapNotNull { output ->
                if (parseOutputIdentity(output.outputId)?.ownerFileId != id) return@mapNotNull null
                val receipt = output.receipt?.takeIf { it.matches(output.outputId, output.revision) }
                val restored = output.copy(result = result ?: output.result, receipt = receipt)
                when {
                    OutputReceiptAccess.isManagedOutput(sessionOutputDirectory, restored) -> {
                        val durable = restored.copy(sizeBytes = restored.sizeBytes.takeIf { it > 0L } ?: restored.file.length())
                        if (receipt != null) releaseDuplicate(durable)
                        durable
                    }
                    receipt != null -> restored.copy(sizeBytes = receipt.sizeBytes)
                    else -> null
                }
            }
            if (outputs.isNotEmpty()) restoredOutputs[id] = outputs

            // 早期记录没有 processedAt 字段：用输出文件的写入时间补回来。
            // 输出文件正是在处理完成那一刻写出的，所以这是真实处理时间，
            // 比回退到源文件修改时间（那只是文件自己的时间）可靠。
            val restoredFile = if (file.processedAt <= 0L && outputs.isNotEmpty()) {
                val writtenAt = outputs.maxOf { it.file.lastModified() }
                if (writtenAt > 0L) file.copy(processedAt = writtenAt) else file
            } else {
                file
            }

            when {
                restoredFile.hasOutput && outputs.isEmpty() -> {
                    cacheWasCleared = true
                    lostOutputIds.add(id)
                    restoredFile.copy(status = FileStatus.FAILED, hasOutput = false, polyphonicHandled = false,
                        meta = formatSize(restoredFile.sizeBytes) + " · 缓存已清理，请重新导入")
                }
                (restoredFile.status == FileStatus.PENDING || restoredFile.status == FileStatus.FAILED) &&
                    id !in restoredInputs -> restoredFile.copy(
                    status = FileStatus.FAILED,
                    meta = if (restoredFile.meta.contains("重新导入") || restoredFile.meta.contains("缓存已清理")) restoredFile.meta
                        else restoredFile.meta + " · 输入文件缺失，请重新导入",
                )
                else -> restoredFile
            }
        }
        val runIds = snapshot.lastRunFileIds.filter { it in restoredResults }
        val restoredResult = if (runIds.isEmpty()) emptyProcessResult() else {
            mergeResults(
                runIds.mapNotNull { restoredResults[it] },
                runIds.flatMap { restoredOutputs[it].orEmpty() },
            )
        }
        withContext(Dispatchers.Main.immediate) {
            val restoredQueue = recoverProcessingQueue(snapshot.processingQueue, restoredFiles, restoredInputs.keys)
            processingQueue.clear()
            processingQueue.addAll(restoredQueue)
            queuePaused = restoredQueue.isNotEmpty()
            queueDisplayEnabled = restoredQueue.isNotEmpty()
            inputFiles.clear()
            inputFiles.putAll(restoredInputs)
            outputsByFile.clear()
            outputsByFile.putAll(restoredOutputs)
            resultsByFile.clear()
            resultsByFile.putAll(restoredResults)
            lastRunFileIds = runIds.toMutableList()
            synchronized(ambiguousReadingOverrides) {
                ambiguousReadingOverrides.clear()
                snapshot.readingOverrides.forEach { (id, values) ->
                    val owner = parseZipDetailTarget(id)?.ownerFileId ?: id
                    if (owner !in lostOutputIds) ambiguousReadingOverrides[id] = LinkedHashMap(values)
                }
            }
            _state.update { current ->
                current.copy(
                    files = restoredFiles,
                    currentFileId = snapshot.currentFileId?.takeIf { id -> restoredFiles.any { it.id == id } }
                        ?: restoredFiles.firstOrNull { it.id != null }?.id,
                    result = restoredResult,
                    hasResult = runIds.isNotEmpty(),
                    processedLines = restoredResults.values.sumOf { it.totalLines },
                    processedPinyin = restoredResults.values.sumOf { it.pinyinAdded },
                    processing = false,
                    progress = 0f,
                    processingFile = null,
                    estimatedSeconds = 0,
                    estimateUpdatedAt = 0L,
                    queueFiles = emptyList(),
                    showQueue = restoredQueue.isNotEmpty(),
                    queuePaused = restoredQueue.isNotEmpty(),
                    canContinueQueue = restoredQueue.isNotEmpty(),
                    message = when {
                        restoredQueue.isNotEmpty() -> "处理已中断，请在首页队列菜单中继续处理"
                        cacheWasCleared -> "处理缓存已清理，请重新导入"
                        else -> current.message
                    },
                    autoExportPending = false,
                )
            }
            syncQueueState()
        }
        if (restoredLegacySession || migratedProcessingArtifacts || cacheWasCleared) {
            if (!persistSession()) {
                if (migratedProcessingArtifacts) {
                    sessionRecoveryBlocked = true
                    _state.update { it.copy(recoveryBlocked = true, message = "处理缓存迁移记录保存失败，旧数据已保留，请释放空间后重新启动") }
                }
                return
            }
            restoredLegacySession = false
            migratedProcessingArtifacts = false
        }
        // Cold recovery owns all these directories until sessionRestoreJob completes.
        val temporaryClean = AppTemporaryFiles.pruneProcessingOutputs(artifactCache.directory)
        val keptOutputs = snapshot.outputsByFile.values.flatten().mapTo(mutableSetOf()) { it.file.name }
        val keptDetails = snapshot.resultsByFile.values.flatMap { result ->
            result.ambiguousFiles.flatMap { listOf(File(it.dataPath).name, File(it.indexPath).name) }
        }.toSet()
        val backupPresent = File(sessionFile.path + ".bak").exists() || File(sessionFile.path + ".new").exists()
        val outputsClean = backupPresent || AppTemporaryFiles.pruneSessionArtifacts(sessionOutputDirectory, keptOutputs, false)
        val detailsClean = backupPresent || AppTemporaryFiles.pruneSessionArtifacts(sessionDetailDirectory, keptDetails, true)
        val legacyOutputsClean = backupPresent || AppTemporaryFiles.pruneSessionArtifacts(artifactCache.legacyOutputs, emptySet(), false)
        val legacyDetailsClean = backupPresent || AppTemporaryFiles.pruneSessionArtifacts(artifactCache.legacyDetails, emptySet(), true)
        if (!temporaryClean || !AppTemporaryFiles.pruneInputs(sessionInputDirectory, restoredInputs.keys) || !outputsClean || !detailsClean || !legacyOutputsClean || !legacyDetailsClean) {
            _state.update { it.copy(message = "部分词库输入缓存未能清理，将在下次启动重试") }
        }
    }

    private fun readSessionSnapshot(): SessionSnapshot? {
        if (!sessionFile.exists() && !File(sessionFile.path + ".bak").exists()) return null
        val root = AtomicFile(sessionFile).openRead().bufferedReader(Charsets.UTF_8).use { reader ->
            readSessionMetadata(reader, artifactCache.legacyDetails).also { restoredLegacySession = it.optInt("version") == 1 }
        }
        require(isSupportedSessionVersion(root.optInt("version"))) { "不支持的记录版本" }
        if (root.getInt("version") >= 5) {
            // A syntactically valid but incomplete document is not an empty session.
            val entries = root.getJSONArray("files")
            root.getJSONObject("resultsByFile")
            root.getJSONObject("outputsByFile")
            root.getJSONObject("readingOverrides")
            root.getJSONArray("lastRunFileIds")
            val ids = HashSet<String>()
            for (index in 0 until entries.length()) {
                val entry = entries.getJSONObject(index)
                val id = entry.getString("id")
                require(isSafeSessionId(id) && ids.add(id)) { "词库记录标识无效或重复" }
                FileStatus.valueOf(entry.getString("status"))
            }
        }
        val storage = root.optNullableString("artifactStorage")
        require(storage == null || storage == "cache-v1") { "不支持的处理缓存格式" }
        if (root.getInt("version") >= 6) require(storage == "cache-v1") { "处理缓存位置记录缺失" }
        val artifactsInCache = storage == "cache-v1"
        val outputDirectory = if (artifactsInCache) sessionOutputDirectory else artifactCache.legacyOutputs
        val detailDirectory = if (artifactsInCache) sessionDetailDirectory else artifactCache.legacyDetails
        val files = root.optJSONArray("files") ?: JSONArray()
        val restoredFiles = List(files.length()) { index ->
            val item = files.getJSONObject(index)
            val status = runCatching { FileStatus.valueOf(item.optString("status")) }.getOrDefault(FileStatus.FAILED)
            DictFile(
                name = item.optString("name"),
                meta = item.optString("meta"),
                status = status,
                id = item.optNullableString("id"),
                sizeBytes = item.optLong("sizeBytes"),
                uri = item.optNullableString("uri"),
                hasOutput = item.optBoolean("hasOutput"),
                modifiedAt = item.optLong("modifiedAt"),
                importedAt = item.optLong("importedAt", 0L),
                sourceDirectory = item.optJSONObject("sourceDirectory")?.let { source ->
                    val localDirectoryPath = source.optNullableString("localDirectoryPath")?.takeIf { it.isNotBlank() }
                    val treeUri = source.optString("treeUri").takeIf { it.startsWith("content://") }
                    val parentDocumentId = source.optString("parentDocumentId").takeIf { it.isNotBlank() }
                    when {
                        localDirectoryPath != null -> SourceDirectoryLocation(
                            treeUri = "",
                            parentDocumentId = "",
                            relativePath = source.optString("relativePath"),
                            localDirectoryPath = localDirectoryPath,
                        )
                        treeUri != null && parentDocumentId != null -> SourceDirectoryLocation(
                            treeUri = treeUri,
                            parentDocumentId = parentDocumentId,
                            relativePath = source.optString("relativePath"),
                        )
                        else -> null
                    }
                },
                polyphonicHandled = item.optBoolean("polyphonicHandled"),
                processedAt = item.optLong("processedAt"),
                cancelledAt = item.optLong("cancelledAt", 0L),
                specialFormat = item.optJSONObject("specialFormat")?.let { SpecialDictionaryFormat.fromJsonObject(it) },
            )
        }
        val resultObject = root.optJSONObject("resultsByFile") ?: JSONObject()
        val results = linkedMapOf<String, ProcessResult>()
        resultObject.keys().forEach { id ->
            if (isSafeSessionId(id)) results[id] = decodeProcessResult(resultObject.getJSONObject(id), detailDirectory)
        }
        val outputObject = root.optJSONObject("outputsByFile") ?: JSONObject()
        val outputs = linkedMapOf<String, List<ProcessOutput>>()
        outputObject.keys().forEach { id ->
            if (!isSafeSessionId(id)) return@forEach
            val array = outputObject.optJSONArray(id) ?: return@forEach
            val result = results[id] ?: emptyProcessResult()
            outputs[id] = List(array.length()) { index ->
                val item = array.getJSONObject(index)
                val outputId=item.optString("outputId").ifBlank{"$id:$index"};val revision=item.optLong("revision",0L);val stored=safeSessionArtifact(item.optString("file"))?:error("输出文件名无效");val receipt=ExternalOutputReceipt.fromJsonObject(item.optJSONObject("receipt"))?.takeIf{it.matches(outputId,revision)}
                ProcessOutput(item.optString("name"),File(outputDirectory,stored),item.optLong("sizeBytes"),result,outputId,revision,receipt)
            }
        }
        val runIdsJson = root.optJSONArray("lastRunFileIds") ?: JSONArray()
        val runIds = List(runIdsJson.length()) { runIdsJson.optString(it) }.filter(::isSafeSessionId)
        val overridesJson = root.optJSONObject("readingOverrides") ?: JSONObject()
        val readingOverrides = linkedMapOf<String, Map<String, String>>()
        val validOverrideIds = results.flatMap { (ownerId, result) ->
            listOf(ownerId) + result.ambiguousFiles.mapNotNull { summary ->
                parseZipDetailTarget(summary.fileId)?.takeIf { it.ownerFileId == ownerId }?.let { summary.fileId }
            }
        }.toSet()
        val overrideIds = overridesJson.keys()
        while (overrideIds.hasNext()) {
            val id = overrideIds.next()
            if (id !in validOverrideIds) continue
            val valuesJson = overridesJson.optJSONObject(id) ?: continue
            val values = linkedMapOf<String, String>()
            val keys = valuesJson.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (!Regex("^[1-9]\\d*:[0-9]+$").matches(key)) continue
                val value = valuesJson.optString(key).takeIf { it.isNotBlank() && it != "null" && it.length <= 64 } ?: continue
                values[key] = value
            }
            if (values.isNotEmpty()) readingOverrides[id] = values
        }
        return SessionSnapshot(
            files = restoredFiles,
            currentFileId = root.optNullableString("currentFileId"),
            outputsByFile = outputs,
            resultsByFile = results,
            lastRunFileIds = runIds,
            readingOverrides = readingOverrides,
            processingQueue = readProcessingQueue(root),
            artifactsInCache = artifactsInCache,
        )
    }

    /** An idle sweep cannot race unpublished engine chunks, patch candidates or exports. */
    private fun scheduleArtifactCleanup(): Job {
        return viewModelScope.launch {
            outputPatchMutex.withLock {
                sessionMutationMutex.withLock cleanup@{
                    if (sessionRecoveryBlocked || migratedProcessingArtifacts || queueRunning || queueStarting || activeQueueItem != null) return@cleanup
                    val saved = currentSessionSnapshot()
                    if (!writeSessionSnapshot(saved)) return@cleanup
                    val keepOutputs = saved.outputsByFile.values.flatten().mapTo(mutableSetOf()) { it.file.name }
                    val keepDetails = saved.resultsByFile.values.flatMap { result ->
                        result.ambiguousFiles.flatMap { listOf(File(it.dataPath).name, File(it.indexPath).name) }
                    }.toSet()
                    val cleaned = withContext(NonCancellable + Dispatchers.IO) {
                        if (File(sessionFile.path + ".bak").exists() || File(sessionFile.path + ".new").exists()) return@withContext true
                        val temporary = AppTemporaryFiles.pruneProcessingOutputs(artifactCache.directory)
                        val outputs = AppTemporaryFiles.pruneSessionArtifacts(sessionOutputDirectory, keepOutputs, false)
                        val details = AppTemporaryFiles.pruneSessionArtifacts(sessionDetailDirectory, keepDetails, true)
                        val oldOutputs = AppTemporaryFiles.pruneSessionArtifacts(artifactCache.legacyOutputs, emptySet(), false)
                        val oldDetails = AppTemporaryFiles.pruneSessionArtifacts(artifactCache.legacyDetails, emptySet(), true)
                        temporary && outputs && details && oldOutputs && oldDetails
                    }
                    if (!cleaned) _state.update { it.copy(message = "部分处理缓存未能回收，将在下次空闲时重试") }
                }
            }
        }
    }

    private fun cacheArtifactReadable(directory: File, file: File): Boolean = runCatching {
        !java.nio.file.Files.isSymbolicLink(directory.toPath()) &&
            !java.nio.file.Files.isSymbolicLink(file.toPath()) &&
            java.nio.file.Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
            file.canonicalFile.parentFile == directory.canonicalFile
    }.getOrDefault(false)

    private fun migrateProcessingArtifacts(saved: SessionSnapshot): SessionSnapshot {
        val results = saved.resultsByFile.mapValues { (_, result) ->
            result.copy(ambiguousFiles = result.ambiguousFiles.map { summary ->
                summary.copy(dataPath = artifactCache.copyLegacy(File(summary.dataPath), true).absolutePath,
                    indexPath = artifactCache.copyLegacy(File(summary.indexPath), true).absolutePath)
            })
        }
        val outputs = saved.outputsByFile.mapValues { (owner, versions) -> versions.map { output ->
            output.copy(file = artifactCache.copyLegacy(output.file, false), result = results[owner] ?: output.result)
        } }
        migratedProcessingArtifacts = true
        return saved.copy(resultsByFile = results, outputsByFile = outputs, artifactsInCache = true)
    }

    private fun currentSessionSnapshot(): SessionSnapshot {
        val current = _state.value
        val pending = (listOfNotNull(activeQueueItem) + processingQueue.toList())
            .distinctBy { it.fileId }.filter { item -> current.files.any { it.id == item.fileId && it.status == FileStatus.PENDING } }
        return SessionSnapshot(current.files.toList(), current.currentFileId,
            outputsByFile.mapValues { it.value.toList() }, resultsByFile.toMap(),
            lastRunFileIds.toList(), readingOverridesSnapshot(), pending)
    }

    private suspend fun persistSession(): Boolean = withContext(NonCancellable + Dispatchers.Main.immediate) {
        sessionMutationMutex.withLock { writeSessionSnapshot(currentSessionSnapshot()) }
    }

    private suspend fun writeSessionSnapshot(snapshot: SessionSnapshot): Boolean {
        if (sessionRecoveryBlocked) {
            _state.update { it.copy(recoveryBlocked = true, message = "旧记录尚未恢复，已阻止覆盖，请先处理恢复异常") }
            return false
        }
        val revision = sessionRevision.incrementAndGet()
        return try {
            withContext(NonCancellable + Dispatchers.IO) {
                sessionWriteMutex.withLock {
                    if (revision <= lastWrittenSessionRevision) return@withLock true
                    if (!sessionDirectory.exists() && !sessionDirectory.mkdirs()) error("无法创建本地记录目录")
                    val atomicFile = AtomicFile(sessionFile)
                    var stream: FileOutputStream? = null
                    try {
                        sessionWriteInterceptor?.invoke()
                        val bytes = encodeSessionSnapshot(snapshot).toString().toByteArray(Charsets.UTF_8)
                        val output = atomicFile.startWrite()
                        stream = output
                        SpaceCheckingOutputStream(output, sessionDirectory).write(bytes)
                        output.fd.sync()
                        atomicFile.finishWrite(output)
                        stream = null
                        check(atomicFile.openRead().use { it.readBytes().contentEquals(bytes) }) { "无法确认本地记录已保存" }
                        lastWrittenSessionRevision = revision
                        sessionWriteCompleted?.invoke()
                        true
                    } catch (error: Throwable) {
                        stream?.let { failed -> runCatching { atomicFile.failWrite(failed) } }
                        throw error
                    }
                }
            }
        } catch (error: Throwable) {
            _state.update { it.copy(message = "本地处理记录保存失败：" + (error.message ?: "存储错误")) }
            false
        }
    }

    private fun encodeSessionSnapshot(snapshot: SessionSnapshot): JSONObject = JSONObject().apply {
        put("version", SESSION_FORMAT_VERSION)
        put("artifactStorage", "cache-v1")
        put("processingQueue", processingQueueJson(snapshot.processingQueue.orEmpty()))
        put("currentFileId", snapshot.currentFileId ?: JSONObject.NULL)
        put("files", JSONArray().apply { snapshot.files.forEach { put(encodeDictFile(it)) } })
        put("resultsByFile", JSONObject().apply {
            snapshot.resultsByFile.forEach { (id, result) -> put(id, encodeProcessResult(result)) }
        })
        put("outputsByFile", JSONObject().apply {
            snapshot.outputsByFile.forEach { (id, outputs) ->
                put(id, JSONArray().apply {
                    outputs.forEach { output ->
                        put(JSONObject().apply {
                            put("name",output.name);put("file",output.file.name);put("sizeBytes",output.sizeBytes);put("outputId",output.outputId);put("revision",output.revision);put("receipt",output.receipt?.toJsonObject()?:JSONObject.NULL)
                        })
                    }
                })
            }
        })
        put("lastRunFileIds", JSONArray().apply { snapshot.lastRunFileIds.forEach { put(it) } })
        put("readingOverrides", JSONObject().apply {
            snapshot.readingOverrides.forEach { (id, values) ->
                put(id, JSONObject().apply { values.forEach { (key, value) -> put(key, value) } })
            }
        })
    }

    private fun encodeDictFile(file: DictFile) = JSONObject().apply {
        put("name", file.name)
        put("meta", file.meta)
        put("status", file.status.name)
        put("id", file.id ?: JSONObject.NULL)
        put("sizeBytes", file.sizeBytes)
        put("uri", file.uri ?: JSONObject.NULL)
        put("hasOutput", file.hasOutput)
        put("modifiedAt", file.modifiedAt)
        put("importedAt", file.importedAt)
        put("sourceDirectory", file.sourceDirectory?.let { source -> JSONObject().apply {
            put("treeUri", source.treeUri)
            put("parentDocumentId", source.parentDocumentId)
            put("relativePath", source.relativePath)
            put("localDirectoryPath", source.localDirectoryPath ?: JSONObject.NULL)
        } } ?: JSONObject.NULL)
        put("polyphonicHandled", file.polyphonicHandled)
        put("processedAt", file.processedAt)
        put("cancelledAt", file.cancelledAt)
        put("specialFormat", file.specialFormat?.toJsonObject() ?: JSONObject.NULL)
    }

    private fun encodeProcessResult(result: ProcessResult) = JSONObject().apply {
        put("totalLines", result.totalLines)
        put("pinyinAdded", result.pinyinAdded)
        put("auxReplaced", result.auxReplaced)
        put("ambiguousCount", result.ambiguousCount)
        put("elapsedSeconds", result.elapsedSeconds)
        put("outputName", result.outputName)
        put("counts", JSONObject().apply { result.counts.forEach { (key, value) -> put(key, value) } })
        put("samples", JSONArray().apply { result.samples.forEach { put(it) } })
        put("missingChars", result.missingChars)
        put("ambiguousFiles", JSONArray().apply {
            result.ambiguousFiles.forEach { summary ->
                put(JSONObject().apply {
                    put("fileId", summary.fileId)
                    put("fileName", summary.fileName)
                    put("count", summary.count)
                    put("dataFile", File(summary.dataPath).name)
                    put("indexFile", File(summary.indexPath).name)
                    put("startIndex", summary.startIndex)
                    put("modifiedAt", summary.modifiedAt)
                })
            }
        })
    }

    private fun decodeProcessResult(json: JSONObject, detailDirectory: File): ProcessResult {
        val countObject = json.optJSONObject("counts") ?: JSONObject()
        val counts = linkedMapOf<String, Int>()
        countObject.keys().forEach { counts[it] = countObject.optInt(it) }
        val samplesJson = json.optJSONArray("samples") ?: JSONArray()
        val summariesJson = json.optJSONArray("ambiguousFiles")
        val summaries = if (summariesJson != null) {
            List(summariesJson.length()) { i ->
                val item = summariesJson.getJSONObject(i)
                val dataName = safeSessionArtifact(item.optString("dataFile")) ?: error("多音字明细文件名无效")
                val indexName = safeSessionArtifact(item.optString("indexFile")) ?: error("多音字索引文件名无效")
                AmbiguousFileSummary(
                    fileId = item.optString("fileId"),
                    fileName = item.optString("fileName"),
                    count = item.optInt("count"),
                    dataPath = File(detailDirectory, dataName).absolutePath,
                    indexPath = File(detailDirectory, indexName).absolutePath,
                    startIndex = item.optInt("startIndex"),
                    modifiedAt = item.optLong("modifiedAt"),
                )
            }
        } else {
            emptyList()
        }
        return ProcessResult(
            totalLines = json.optInt("totalLines"),
            pinyinAdded = json.optInt("pinyinAdded"),
            auxReplaced = json.optInt("auxReplaced"),
            ambiguousCount = json.optInt("ambiguousCount"),

            elapsedSeconds = json.optDouble("elapsedSeconds"),
            ambiguousFiles = summaries,
            outputName = json.optString("outputName"),
            counts = counts,
            samples = List(samplesJson.length()) { samplesJson.optString(it) },
            missingChars = json.optString("missingChars"),
        )
    }

    private fun readingOverridesSnapshot(): Map<String, Map<String, String>> = synchronized(ambiguousReadingOverrides) {
        ambiguousReadingOverrides.mapValues { it.value.toMap() }
    }

    private fun clearReadingOverrides(fileId: String) {
        synchronized(ambiguousReadingOverrides) {
            ambiguousReadingOverrides.keys.removeAll { it == fileId || it.startsWith(fileId + "/") }
        }
    }

    private fun safeSessionArtifact(name: String): String? =
        name.takeIf { it.isNotBlank() && it != "." && it != ".." && it == File(it).name && it.all { ch -> ch.isLetterOrDigit() || ch == '-' || ch == '.' || ch == '_' } }

    private fun JSONObject.optNullableString(key: String): String? =
        if (isNull(key)) null else optString(key).takeUnless { it == "null" }

    private fun isSafeSessionId(id: String): Boolean =
        id.isNotBlank() && id.all { it.isLetterOrDigit() || it == '-' }

    fun readingDisplayOverrides(fileId: String): Map<String, String> {
        val confirmed = synchronized(ambiguousReadingOverrides) { ambiguousReadingOverrides[fileId]?.toMap().orEmpty() }
        return confirmed + _state.value.readingPreviews[fileId].orEmpty()
    }

    /** All retained ambiguity groups, including earlier processing batches in the current session. */
    fun reportAmbiguityGroups(): List<AmbiguousFileGroup> = resultsByFile.values.flatMap { result ->
        result.ambiguityGroups().map { group ->
            if (group.summary != null || group.entries.isEmpty()) group else {
                val overrides = synchronized(ambiguousReadingOverrides) { ambiguousReadingOverrides[group.fileId]?.toMap().orEmpty() }
                val align = _state.value.files.firstOrNull { it.id == group.fileId }?.specialFormat?.alignFlypy == true
                group.copy(entries = group.entries.withReadingOverrides(overrides, alignFlypy = align))
            }
        }
    }

    fun selectTab(index: Int) = _state.update {
        it.copy(selectedTab = index, selectionMode = false, selectedFileIds = emptySet())
    }

    fun setThemeMode(mode: ThemeMode) {
        _state.update { it.copy(themeMode = mode) }
        viewModelScope.launch { themeStore.setThemeMode(mode) }
    }

    fun setBlurBars(value: Boolean) {
        _state.update { it.copy(blurBars = value) }
        viewModelScope.launch { themeStore.setBlurBars(value) }
    }

    fun setProcessMode(mode: ProcessMode) {
        _state.update { it.copy(processMode = mode) }
        viewModelScope.launch { themeStore.setProcessMode(mode) }
    }

    fun setAuxType(type: AuxType) {
        _state.update { it.copy(auxType = type) }
        viewModelScope.launch { themeStore.setAuxType(type) }
    }

    fun setReplaceAux(value: Boolean) {
        _state.update { it.copy(replaceAux = value) }
        viewModelScope.launch { themeStore.setReplaceAux(value) }
    }

    fun setReplacePinyin(value: Boolean) {
        _state.update { it.copy(replacePinyin = value) }
        viewModelScope.launch { themeStore.setReplacePinyin(value) }
    }

    fun setTone(value: ToneMode) {
        _state.update { it.copy(tone = value) }
        viewModelScope.launch { themeStore.setTone(value) }
    }

    fun setOutputDelimiter(value: OutputDelimiter) {
        _state.update { it.copy(outputDelimiter = value) }
        viewModelScope.launch { themeStore.setOutputDelimiter(value) }
    }

    fun setInputEncoding(value: InputEncoding) {
        _state.update { it.copy(inputEncoding = value) }
        viewModelScope.launch { themeStore.setInputEncoding(value) }
    }

    fun setColumns(word: Int, pinyin: Int) {
        _state.update { it.copy(wordColumn = word, pinyinColumn = pinyin) }
        viewModelScope.launch { themeStore.setColumns(word, pinyin) }
    }

    suspend fun detectSpecialFormatColumns(
        example: String,
        pinyinSeparator: String,
        auxiliarySeparator: String,
        alignFlypy: Boolean,
    ): Pair<Int, Int>? = engine.detectSpecialFormatColumns(example, pinyinSeparator, auxiliarySeparator, alignFlypy)

    fun saveSpecialFormat(format: SpecialDictionaryFormat) {
        if (!format.isValid()) return
        val current = _state.value.specialProfiles
        val updated = if (current.any { it.id == format.id }) {
            current.map { if (it.id == format.id) format else it }
        } else {
            if (current.size >= 32) {
                _state.update { it.copy(message = "最多保存 32 个特殊格式") }
                return
            }
            current + format
        }
        _state.update { it.copy(specialProfiles = updated, message = "特殊格式已保存") }
        viewModelScope.launch { themeStore.setSpecialProfiles(updated) }
    }

    fun removeSpecialFormat(id: String) {
        viewModelScope.launch { sessionMutationMutex.withLock { removeSpecialFormatLocked(id) } }
    }

    private fun removeSpecialFormatLocked(id: String) {
        val updated = _state.value.specialProfiles.filterNot { it.id == id }
        val queuedItems = processingQueue.map { item ->
            if (item.specialFormat?.id == id) item.copy(specialFormat = null) else item
        }
        processingQueue.clear()
        processingQueue.addAll(queuedItems)
        _state.update { current ->
            current.copy(
                specialProfiles = updated,
                files = current.files.map { file ->
                    if (file.id != activeFileId && !file.hasOutput && file.specialFormat?.id == id) {
                        file.copy(specialFormat = null)
                    } else {
                        file
                    }
                },
                message = "已删除特殊格式；未处理和排队文件将使用常规格式",
            )
        }
        syncQueueState()
        viewModelScope.launch {
            themeStore.setSpecialProfiles(updated)
            persistSession()
        }
    }

    fun setSortMode(mode: FileSortMode) {
        _state.update { it.copy(sortMode = mode) }
        viewModelScope.launch { themeStore.setSortMode(mode) }
    }

    fun setSortDescending(descending: Boolean) {
        _state.update { it.copy(sortDescending = descending) }
        viewModelScope.launch { themeStore.setSortDescending(descending) }
    }

    fun setReportSortMode(mode: FileSortMode) {
        _state.update { it.copy(reportSortMode = mode) }
        viewModelScope.launch { themeStore.setReportSortMode(mode) }
    }

    fun setReportSortDescending(descending: Boolean) {
        _state.update { it.copy(reportSortDescending = descending) }
        viewModelScope.launch { themeStore.setReportSortDescending(descending) }
    }

    fun setExportConflictMode(mode: ExportConflictMode) {
        _state.update { it.copy(exportConflictMode = mode) }
        viewModelScope.launch { themeStore.setExportConflictMode(mode) }
    }

    fun setMultiFileExportMode(mode: MultiFileExportMode) {
        _state.update { it.copy(multiFileExportMode = mode) }
        viewModelScope.launch { themeStore.setMultiFileExportMode(mode) }
    }

    fun setExportPathMode(mode: ExportPathMode) {
        _state.update {
            it.copy(
                exportPathMode = mode,
                exportToSourceDirectory = mode == ExportPathMode.SOURCE,
            )
        }
        viewModelScope.launch { themeStore.setExportPathMode(mode) }
    }

    fun setSourceDirectory(uri: Uri, enableWriteback: Boolean = false) {
        viewModelScope.launch {
            runCatching {
                appContext.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }.onFailure {
                _state.update { state -> state.copy(message = "目录授权失败，请重新选择") }
                return@launch
            }
            val name = withContext(Dispatchers.IO) {
                exportStore.directoryName(uri) ?: "未选择"
            }
            _state.update {
                it.copy(
                    sourceDirectoryUri = uri.toString(),
                    sourceDirectoryName = name,
                    exportPathMode = if (enableWriteback) ExportPathMode.SOURCE else it.exportPathMode,
                    exportToSourceDirectory = it.exportToSourceDirectory || enableWriteback,
                    message = "导入文件夹已设为：" + name,
                )
            }
            themeStore.setSourceDirectory(uri.toString(), name)
            if (enableWriteback) themeStore.setExportPathMode(ExportPathMode.SOURCE)
        }
    }

    fun setExportDirectory(uri: Uri) {
        viewModelScope.launch {
            runCatching {
                appContext.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }.onFailure {
                _state.update { state -> state.copy(message = "目录授权失败，请重新选择") }
                return@launch
            }
            val name = withContext(Dispatchers.IO) {
                exportStore.directoryName(uri) ?: "已选目录"
            }
            _state.update {
                it.copy(
                    exportDirectoryUri = uri.toString(),
                    exportDirectoryName = name,
                    message = "导出路径已设为：$name",
                )
            }
            themeStore.setExportDirectory(uri.toString(), name)
        }
    }

    fun setWeight(value: Int) {
        val weight = value.coerceIn(1, 999999)
        _state.update { it.copy(weight = weight) }
        viewModelScope.launch { themeStore.setWeight(weight) }
    }

    fun clearMessage() = _state.update { it.copy(message = null) }

    override fun onCleared() {
        super.onCleared()
        if (engineDelegate.isInitialized()) engine.close()
        // Session-owned input/output files survive ViewModel and process recreation.
        inputFiles.clear()
        outputsByFile.clear()
    }

    /** A lease follows real Job completion, including non-cancellable stream/engine cleanup. */
    private fun launchBackground(
        label: String, onStop: () -> Unit = {}, onCancel: (() -> Unit)? = null,
        onPause: (() -> Unit)? = null, onResume: (() -> Unit)? = null,
        block: suspend CoroutineScope.(ReportProgress) -> Unit,
    ): Job? = try {
        viewModelScope.launchWithBackgroundWork(backgroundWork, label, onStop, onCancel, onPause, onResume, block = block)
    }
        catch (_: Exception) {
            _state.update { it.copy(message = "无法启动后台任务，请返回前台后重试") }
            null
        }

    private data class ImportedFile(val file: DictFile, val input: InputFile)

    /** Resolve the selected file's parent within the retained SAF tree permission. */
    private fun sourceDirectoryFor(
        resolver: ContentResolver,
        sourceTreeUri: String,
        selectedUri: Uri,
        signal: CancellationSignal? = null,
    ): SourceDirectoryLocation? {
        signal?.throwIfCanceled()
        return try {
            val treeUri = Uri.parse(sourceTreeUri)
            if (treeUri.scheme != "content" || selectedUri.scheme != "content" ||
                treeUri.authority != selectedUri.authority || !DocumentsContract.isTreeUri(treeUri)) return null
            val treeDocumentId = DocumentsContract.getTreeDocumentId(treeUri)
            val selectedDocumentId = DocumentsContract.getDocumentId(selectedUri)
            val treeAwareUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, selectedDocumentId)
            val pathIds = runCatching { DocumentsContract.findDocumentPath(resolver, treeAwareUri)?.path.orEmpty() }
                .getOrDefault(emptyList())
            signal?.throwIfCanceled()
            if (pathIds.size >= 2 && pathIds.first() == treeDocumentId && pathIds.last() == selectedDocumentId) {
                val parentDocumentId = pathIds[pathIds.lastIndex - 1]
                val relativePath = pathIds.drop(1).dropLast(1).mapNotNull { documentId ->
                    runCatching {
                        queryName(resolver, DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId))
                    }.getOrNull()?.takeIf { it.isNotBlank() && it != "未命名词库" }
                }.joinToString("/")
                SourceDirectoryLocation(sourceTreeUri, parentDocumentId, relativePath)
            } else {
                // ExternalStorageProvider IDs contain a relative path; use it when findDocumentPath is unsupported.
                val prefix = if (treeDocumentId.endsWith(":")) treeDocumentId else treeDocumentId + "/"
                if (selectedDocumentId.startsWith(prefix)) {
                    val components = selectedDocumentId.removePrefix(prefix).trim('/').split('/').filter { it.isNotEmpty() }
                    if (components.isEmpty()) return null
                    val parentComponents = components.dropLast(1)
                    val parentDocumentId = if (parentComponents.isEmpty()) treeDocumentId
                        else prefix + parentComponents.joinToString("/")
                    SourceDirectoryLocation(sourceTreeUri, parentDocumentId, parentComponents.joinToString("/"))
                } else {
                    sourceDirectoryByChildren(resolver, treeUri, selectedDocumentId, signal)
                }
            }
        } catch (error: OperationCanceledException) {
            throw error
        } catch (_: Exception) {
            null
        }
    }

    /** Resolve opaque provider IDs only by finding the selected file under the granted tree. */
    private fun sourceDirectoryByChildren(
        resolver: ContentResolver,
        treeUri: Uri,
        selectedDocumentId: String,
        signal: CancellationSignal?,
    ): SourceDirectoryLocation? {
        val treeDocumentId = DocumentsContract.getTreeDocumentId(treeUri)
        if (selectedDocumentId == treeDocumentId) return null
        val pending = ArrayDeque<Pair<String, String>>()
        pending.addLast(treeDocumentId to "")
        val visited = mutableSetOf(treeDocumentId)
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        )
        var examined = 0
        while (pending.isNotEmpty()) {
            signal?.throwIfCanceled()
            val (parentId, relativePath) = pending.removeFirst()
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
            try {
                resolver.query(childrenUri, columns, null, null, null, signal)?.use { cursor ->
                    val idColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val typeColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val nameColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    while (cursor.moveToNext()) {
                        signal?.throwIfCanceled()
                        if (++examined > MAX_SOURCE_DIRECTORY_SEARCH_DOCUMENTS) return null
                        val childId = cursor.getString(idColumn)?.takeIf { it.isNotBlank() } ?: continue
                        val isDirectory = cursor.getString(typeColumn) == DocumentsContract.Document.MIME_TYPE_DIR
                        if (childId == selectedDocumentId && !isDirectory) {
                            return SourceDirectoryLocation(treeUri.toString(), parentId, relativePath)
                        }
                        if (isDirectory && visited.add(childId)) {
                            val name = cursor.getString(nameColumn).orEmpty()
                            val path = listOf(relativePath, name).filter { it.isNotBlank() }.joinToString("/")
                            pending.addLast(childId to path)
                        }
                    }
                }
            } catch (error: OperationCanceledException) {
                throw error
            } catch (_: Exception) {
                signal?.throwIfCanceled()
            }
        }
        signal?.throwIfCanceled()
        return null
    }

    private fun candidateSourceTreeUris(uri: Uri, snapshot: DictUiState = _state.value): List<String> {
        val authority = uri.authority?.takeIf { uri.scheme == "content" && it.isNotBlank() } ?: return emptyList()
        val persistedTrees = runCatching {
            appContext.contentResolver.persistedUriPermissions.mapNotNull { permission ->
                val tree = permission.uri
                if (permission.isWritePermission && tree.scheme == "content" &&
                    tree.authority == authority && DocumentsContract.isTreeUri(tree)
                ) tree.toString() else null
            }
        }.getOrDefault(emptyList())
        val configuredTrees = listOfNotNull(snapshot.sourceDirectoryUri, snapshot.exportDirectoryUri).filter { candidate ->
            runCatching {
                val tree = Uri.parse(candidate)
                tree.scheme == "content" && tree.authority == authority && DocumentsContract.isTreeUri(tree)
            }.getOrDefault(false)
        }
        return (persistedTrees + configuredTrees).distinct()
    }

    private fun grantedTreeSourceDirectoryFor(
        resolver: ContentResolver,
        uri: Uri,
        treeUris: Iterable<String> = candidateSourceTreeUris(uri),
    ): SourceDirectoryLocation? = grantedTreeSourceDirectoryFor(resolver, uri, treeUris, null)

    private fun grantedTreeSourceDirectoryFor(
        resolver: ContentResolver,
        uri: Uri,
        treeUris: Iterable<String>,
        signal: CancellationSignal?,
    ): SourceDirectoryLocation? {
        if (uri.scheme != "content" || uri.authority.isNullOrBlank()) return null
        val authority = uri.authority
        var best: SourceDirectoryLocation? = null
        var bestDepth = -1
        for (candidate in treeUris.distinct()) {
            signal?.throwIfCanceled()
            val treeUri = runCatching { Uri.parse(candidate) }.getOrNull() ?: continue
            if (treeUri.scheme != "content" || treeUri.authority != authority) continue
            val resolved = sourceDirectoryFor(resolver, candidate, uri, signal) ?: continue
            val depth = runCatching { DocumentsContract.getTreeDocumentId(treeUri).length }.getOrDefault(0)
            if (best == null || depth > bestDepth) {
                best = resolved
                bestDepth = depth
            }
        }
        return best
    }

    /** Link provider opens to the caller's cancellation; never reopen unknown URIs at cold start. */
    private suspend fun cancellableLocalSourceDirectoryFor(
        resolver: ContentResolver,
        uri: Uri,
        snapshot: DictUiState = _state.value,
    ): SourceDirectoryLocation? =
        suspendCancellableCoroutine { continuation ->
            val signal = CancellationSignal()
            continuation.invokeOnCancellation { signal.cancel() }
            try {
                val source = localSourceDirectoryFor(resolver, uri, signal)
                    ?: grantedTreeSourceDirectoryFor(resolver, uri, candidateSourceTreeUris(uri, snapshot), signal)
                if (continuation.isActive) continuation.resume(source)
            } catch (error: Exception) {
                if (continuation.isActive) continuation.resumeWithException(error)
            }
        }

    /** Provider IDs are not paths; unknown providers must expose a real shared-storage file descriptor. */
    private fun localSourceDirectoryFor(resolver: ContentResolver, uri: Uri,
        signal: CancellationSignal? = null): SourceDirectoryLocation? {
        return try {
            val roots = mutableListOf<File>()
            val primaryRoot = runCatching { Environment.getExternalStorageDirectory().canonicalFile }.getOrNull()
            primaryRoot?.let(roots::add)
            appContext.getExternalFilesDirs(null).filterNotNull().forEach { appFiles ->
                var root: File? = runCatching { appFiles.canonicalFile }.getOrNull()
                repeat(4) { root = root?.parentFile }
                root?.takeIf { it.isDirectory }?.let { candidate ->
                    if (roots.none { it.path == candidate.path }) roots.add(candidate)
                }
            }

            val sourcePath = when {
                uri.scheme == "file" -> uri.path ?: return null
                uri.authority == "com.android.externalstorage.documents" -> {
                    val documentId = DocumentsContract.getDocumentId(uri)
                    val separator = documentId.indexOf(':')
                    if (separator <= 0) return null
                    val volume = documentId.substring(0, separator)
                    val relative = documentId.substring(separator + 1).trim('/')
                    if (relative.isBlank() || relative.split('/').any { it == "." || it == ".." }) return null
                    val root = if (volume.equals("primary", ignoreCase = true)) {
                        primaryRoot
                    } else {
                        roots.firstOrNull { it.name.equals(volume, ignoreCase = true) }
                    } ?: return null
                    File(root, relative).path
                }
                uri.scheme == "content" -> resolver.openFileDescriptor(uri, "r", signal)?.use { descriptor ->
                    val opened = Os.fstat(descriptor.fileDescriptor)
                    if (!OsConstants.S_ISREG(opened.st_mode)) return@use null
                    val linkedPath = Os.readlink("/proc/self/fd/" + descriptor.fd)
                    if (!linkedPath.startsWith("/") || linkedPath.endsWith(" (deleted)")) return@use null
                    val candidate = File(linkedPath).canonicalFile
                    val current = try { Os.stat(candidate.path) } catch (error: ErrnoException) {
                        // Missing/replaced paths are not permission failures and must not be accepted.
                        if (error.errno != OsConstants.EACCES && error.errno != OsConstants.EPERM) throw error
                        null
                    }
                    if (current != null && (current.st_dev != opened.st_dev || current.st_ino != opened.st_ino)) return@use null
                    candidate.path
                } ?: return null
                else -> return null
            }
            val file = File(sourcePath).canonicalFile
            // A successfully imported document can be readable via SAF before all-files access is granted.
            // Retain its recognized parent now; the writer still checks permission/existence before saving.
            if (file.isDirectory) return null
            val parent = file.parentFile?.canonicalFile ?: return null
            val root = roots.firstOrNull { parent.path == it.path || parent.path.startsWith(it.path + File.separator) }
                ?: return null
            val relativePath = parent.relativeTo(root).invariantSeparatorsPath
            if (relativePath == "Android" || relativePath.startsWith("Android/")) return null
            SourceDirectoryLocation(
                treeUri = "",
                parentDocumentId = "",
                relativePath = relativePath,
                localDirectoryPath = parent.path,
            )
        } catch (_: Exception) {
            null
        }
    }

    fun importFiles(
        resolver: ContentResolver,
        uris: List<Uri>,
        sourceTreeUri: String? = null,
    ) {
        if (uris.isEmpty()) return
        val importSettings = _state.value
        val formatSnapshot = importSettings.specialProfiles.map {
            it.copy(wordColumn = importSettings.wordColumn, codeColumn = importSettings.pinyinColumn)
        }
        val encodingSnapshot = importSettings.inputEncoding
        launchBackground("导入词库") {
            sessionRestoreJob.join()
            if (sessionRecoveryBlocked) {
                _state.update { it.copy(message = "旧记录尚未恢复，已阻止新导入覆盖；请先处理恢复异常") }
                return@launchBackground
            }
            val importContext = coroutineContext
            val importedArtifacts = mutableListOf<ImportedFile>()
            var publicationAttempted = false
            var committed = false
            val importFailures = mutableListOf<String>()
            val optionsForImport = activeQueueItem?.options ?: processingQueue.firstOrNull()?.options ?: processOptions(importSettings)
            try {
                val queueOptions = freezeQueueOptions(optionsForImport)
                val imported = withContext(Dispatchers.IO) {
                    val sourceDirectories = sourceTreeUri?.let { treeUri ->
                        uris.mapNotNull { uri ->
                            sourceDirectoryFor(resolver, treeUri, uri)?.let { uri.toString() to it }
                        }.toMap()
                    }.orEmpty()
                    if (!sessionInputDirectory.exists() && !sessionInputDirectory.mkdirs()) {
                        throw IllegalStateException("无法创建导入暂存目录")
                    }
                    uris.mapNotNull { uri ->
                        try {
                            val sourceDirectory = if (sourceTreeUri != null) sourceDirectories[uri.toString()]
                                else cancellableLocalSourceDirectoryFor(resolver, uri, importSettings)
                            if (sourceTreeUri != null && sourceDirectory == null) {
                                throw IllegalArgumentException("所选文件不在授权目录内，无法确定原文件夹")
                            }
                            val name = queryName(resolver, uri)
                            if (name.endsWith(".tsv", ignoreCase = true)) {
                                throw IllegalArgumentException("暂不支持 TSV 文件")
                            }
                            val id = UUID.randomUUID().toString()
                            val target = File(sessionInputDirectory, "$id.bin")
                            val temporary = File(sessionInputDirectory, "$id.tmp")
                            var copied = false
                            try {
                                resolver.openInputStream(uri)?.use { input ->
                                    val rawCopy = FileOutputStream(temporary)
                                    BufferedOutputStream(
                                        SpaceCheckingOutputStream(rawCopy, sessionInputDirectory),
                                        64 * 1024,
                                    ).use { out ->
                                        val buffer = ByteArray(64 * 1024)
                                        while (true) {
                                            coroutineContext.ensureActive()
                                            val read = input.read(buffer)
                                            if (read < 0) break
                                            out.write(buffer, 0, read)
                                        }
                                        out.flush()
                                        rawCopy.fd.sync()
                                    }
                                } ?: throw IllegalStateException("文件读取失败")
                                if (temporary.length() == 0L) throw IllegalStateException("文件为空")
                                if (!temporary.renameTo(target)) throw IllegalStateException("无法保存导入文件")
                                val inputFile = InputFile(id, name, target, target.length())
                                val dictFile = DictFile(
                                    name = name,
                                    meta = formatSize(target.length()) + " · 等待处理",
                                    status = FileStatus.PENDING,
                                    id = id,
                                    sizeBytes = target.length(),
                                    uri = uri.toString(),
                                    sourceDirectory = sourceDirectory,
                                    modifiedAt = queryModified(resolver, uri),
                                    importedAt = System.currentTimeMillis(),
                                    specialFormat = detectSpecialFormat(name, target, formatSnapshot, encodingSnapshot),
                                )
                                ImportedFile(dictFile, inputFile).also { imported ->
                                    importedArtifacts.add(imported)
                                    copied = true
                                }
                            } finally {
                                if (!copied) {
                                    runCatching { temporary.delete() }
                                    runCatching { target.delete() }
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            importFailures.add(e.message ?: "文件读取失败")
                            null
                        }
                    }
                }
                if (imported.isEmpty()) {
                    _state.update { it.copy(message = importFailures.firstOrNull() ?: "没有读到可处理的文件") }
                    return@launchBackground
                }
                val shouldStart = withContext(NonCancellable + Dispatchers.Main.immediate) {
                    sessionMutationMutex.withLock {
                        importContext.ensureActive()
                        val currentFormatIds = _state.value.specialProfiles.mapTo(mutableSetOf()) { it.id }
                        val files = imported.map { it.file.copy(specialFormat = it.file.specialFormat?.takeIf { f -> f.id in currentFormatIds }) }
                        val newItems = files.map { ProcessingQueueItem(requireNotNull(it.id), files.size == 1, it.specialFormat, queueOptions) }
                        val prior = currentSessionSnapshot()
                        val next = prior.copy(files = files + prior.files, currentFileId = files.last().id,
                            processingQueue = prior.processingQueue.orEmpty() + newItems)
                        publicationAttempted = true
                        if (!writeSessionSnapshot(next)) throw IOException("本地记录未能保存，输入副本已保留以保护可能已写入的记录")
                        // Ownership changes inside the same non-cancellable commit as the snapshot.
                        committed = true
                        val start = !queuePaused && !queueRunning && !queueStarting
                        imported.forEach { inputFiles[it.input.id] = it.input }
                        processingQueue.addAll(newItems)
                        // Appending work must not resume a live queue paused by the user.
                        queuePaused = queuePaused || !queueRunning
                        queueDisplayEnabled = true
                        _state.update { current -> current.copy(files = files + current.files, currentFileId = files.last().id,
                            selectionMode = false, selectedFileIds = emptySet(),
                            message = buildString {
                                append("已导入 ").append(files.size).append(" 个文件")
                                append(if (start || (queueRunning && !queuePaused)) "，开始排队处理" else "，已追加到待继续队列")
                                if (importFailures.isNotEmpty()) append("；另有 ").append(importFailures.size).append(" 个未导入：").append(importFailures.first().take(80))
                            }) }
                        syncQueueState()
                        start
                    }
                }
                importContext.ensureActive()
                if (shouldStart) startProcessing()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                val message = if (error is OutOfMemoryError) "导入时内存不足，已清除本次临时文件"
                    else error.message ?: "导入失败，已清除本次临时文件"
                _state.update { it.copy(message = message) }
            } finally {
                if (!committed && !publicationAttempted) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        importedArtifacts.forEach { runCatching { it.input.file.delete() } }
                    }
                }
            }
        }
    }

    private suspend fun freezeQueueOptions(options: ProcessOptions): ProcessOptions = withContext(Dispatchers.IO) {
        if (options.auxType != AuxType.OTHER || options.mode == ProcessMode.PINYIN_ONLY || options.mode == ProcessMode.AUX_STRIP) options
        else if (options.customAuxFingerprint != null) options
        else options.copy(customAuxFingerprint = CustomAuxTableStore(appContext).fingerprint())
    }

    fun startProcessing() {
        if (queueRunning && queuePauseSignal != null) { resumeProcessing(); return }
        if (queueStarting || queueRunning || sessionRecoveryBlocked) return
        if (readingEditQueueRunning || queuedReadingEdits.isNotEmpty()) {
            _state.update { it.copy(message = "多音字替换尚未完成，请稍后继续处理") }
            return
        }
        queueStarting = true
        syncQueueState()
        viewModelScope.launch {
            val activeContext = coroutineContext
            try {
                sessionRestoreJob.join()
                if (sessionRecoveryBlocked) return@launch
                // Freeze options while holding the same mutation lock used by imports.
                // Imports arriving during the fingerprint read wait for this snapshot;
                // their later append cannot be overwritten by a stale frozen list.
                val started = withContext(NonCancellable + Dispatchers.Main.immediate) {
                    sessionMutationMutex.withLock {
                        activeContext.ensureActive()
                        if (queueRunning || sessionRecoveryBlocked) return@withLock false
                        if (processingQueue.isEmpty()) {
                            _state.value.files.filter { it.status == FileStatus.PENDING && it.id in inputFiles }
                                .forEach { file -> processingQueue.addLast(ProcessingQueueItem(requireNotNull(file.id), specialFormat = file.specialFormat)) }
                        }
                        if (processingQueue.isEmpty()) {
                            _state.update { it.copy(message = "没有可继续的词库，请重新导入") }
                            return@withLock false
                        }
                        val frozen = processingQueue.map { item ->
                            item.copy(options = freezeQueueOptions(item.options ?: processOptions(_state.value)))
                        }
                        activeContext.ensureActive()
                        val valid = frozen.filter { item ->
                            _state.value.files.any { it.id == item.fileId && it.status == FileStatus.PENDING } &&
                                inputFiles[item.fileId]?.file?.isFile == true
                        }
                        if (!writeSessionSnapshot(currentSessionSnapshot().copy(processingQueue = valid))) return@withLock false
                        processingQueue.clear()
                        processingQueue.addAll(valid)
                        queuePaused = false
                        if (valid.isNotEmpty()) { cancelRequested = false; queueRunning = true }
                        valid.isNotEmpty()
                    }
                }
                if (started) {
                    cancelRequested = false
                    queueRunning = true
                    launchQueue()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                queuePaused = true
                _state.update { it.copy(message = error.message ?: "无法继续处理") }
            } finally {
                queueStarting = false
                if (!queueRunning && processingQueue.isNotEmpty()) queuePaused = true
                syncQueueState()
            }
        }
    }

    private fun launchQueue() {
        processingJob = launchBackground("词库处理", onStop = {
            cancelRequested = true
            queuePaused = true
            autoExportPayload = null
            syncQueueState()
            _state.update { it.copy(autoExportPending = false, message = "后台处理已停止，请在首页队列菜单中继续处理") }
        }, onCancel = ::cancelProcessing, onPause = ::pauseProcessing, onResume = ::resumeProcessing) { report -> drainQueue(report) }
        if (processingJob == null) {
            queueRunning = false
            queuePaused = true
            syncQueueState()
        }
    }

    private fun pauseProcessing() {
        if (!queueRunning || cancelRequested || queuePaused) return
        queuePaused = true
        queuePauseSignal = CompletableDeferred()
        pausedItemJob = activeItemJob
        activeItemJob?.cancel(CancellationException("词库处理已暂停"))
        _state.update { it.copy(processing = false, processingFile = null, estimatedSeconds = 0, estimateUpdatedAt = 0L) }
        syncQueueState()
    }

    private fun resumeProcessing() {
        val signal = queuePauseSignal ?: return
        backgroundWork.clearPaused("词库处理")
        queuePaused = false
        queuePauseSignal = null
        signal.complete(Unit)
        _state.update { it.copy(processing = true) }
        syncQueueState()
    }

    private fun syncQueueState() {
        _state.update { current ->
            val filesById = current.files.mapNotNull { file -> file.id?.let { it to file } }.toMap()
            val queue = buildList {
                activeFileId?.let { id ->
                    filesById[id]?.let { file ->
                        add(QueueFile(file.id ?: id, file.name, processing = !queuePaused))
                    }
                }
                processingQueue.forEach { item ->
                    filesById[item.fileId]?.let { file ->
                        add(QueueFile(file.id ?: item.fileId, file.name))
                    }
                }
            }
            current.copy(
                queueFiles = queue,
                showQueue = queue.isNotEmpty(),
                queuePaused = queuePaused,
                canContinueQueue = queue.isNotEmpty() && (!queueRunning || queuePauseSignal != null) && !queueStarting && !sessionRecoveryBlocked,
            )
        }
    }

    fun cancelProcessing() {
        if (sessionRecoveryBlocked) return
        viewModelScope.launch { sessionMutationMutex.withLock { cancelProcessingLocked() } }
    }

    private fun cancelProcessingLocked() {
        if (!_state.value.processing && processingQueue.isEmpty() && activeQueueItem == null) return
        val cancelledAt = System.currentTimeMillis()
        cancelRequested = true
        queuePaused = false
        queuePauseSignal?.complete(Unit)
        queuePauseSignal = null
        pausedItemJob = null
        queueStarting = false
        activeQueueItem = null
        val cancelledIds = linkedSetOf<String>().apply {
            activeFileId?.let { id -> if (_state.value.files.any { it.id == id && it.status == FileStatus.PENDING }) add(id) }
            processingQueue.forEach { item -> if (_state.value.files.any { it.id == item.fileId && it.status == FileStatus.PENDING }) add(item.fileId) }
        }
        processingQueue.clear()
        queueDisplayEnabled = false
        val cancelledJob = processingJob
        cancelledJob?.cancel()
        autoExportPayload = null
        val cancelledArtifacts = mutableListOf<File>()
        cancelledIds.forEach { id ->
            clearReadingOverrides(id)
            inputFiles.remove(id)?.file?.let(cancelledArtifacts::add)
            outputsByFile.remove(id)?.forEach { output ->
                cancelledArtifacts.add(output.file)
                collectDetailArtifacts(output.result, cancelledArtifacts)
            }
            collectDetailArtifacts(resultsByFile.remove(id), cancelledArtifacts)
            updateFile(id) { file ->
                file.copy(
                    status = FileStatus.CANCELLED,
                    hasOutput = false,
                    cancelledAt = cancelledAt,
                    meta = formatSize(file.sizeBytes) + " · 取消",
                )
            }
        }
        activeFileId = null
        lastRunFileIds.removeAll(cancelledIds)
        val remainingIds = lastRunFileIds.toList()
        val remainingResult = if (remainingIds.isEmpty()) emptyProcessResult() else mergeResults(
            remainingIds.mapNotNull { resultsByFile[it] },
            remainingIds.flatMap { outputsByFile[it].orEmpty() },
        )
        _state.update {
            it.copy(
                result = remainingResult,
                hasResult = remainingIds.isNotEmpty(),
                processedLines = resultsByFile.values.sumOf { result -> result.totalLines },
                processedPinyin = resultsByFile.values.sumOf { result -> result.pinyinAdded },
                processing = false,
                processingFile = null,
                progress = 0f,
                autoExportPending = false,
                message = "已取消处理，重新导入词库后可继续",
            )
        }
        syncQueueState()
        viewModelScope.launch(NonCancellable) {
            // Wait before the final snapshot: the cancelled worker can no longer publish a later state.
            cancelledJob?.join()
            if (persistSession()) {
                val cleaned = withContext(Dispatchers.IO) {
                    cancelledArtifacts.distinct().map { artifact ->
                        runCatching { !artifact.exists() || artifact.delete() }.getOrDefault(false)
                    }.all { it }
                }
                if (!cleaned) _state.update { it.copy(message = "已取消处理；部分临时缓存未能清理，将在下次启动重试") }
                scheduleArtifactCleanup()
            }
        }
    }

    private suspend fun drainQueue(report: ReportProgress) {
        var fileNumber = 0
        autoExportPayload = null
        val processedIds = mutableListOf<String>()
        lastRunFileIds.clear()
        val failures = linkedMapOf<String, String>()
        var automaticExportId: String? = null

        _state.update {
            it.copy(
                processing = true,
                estimatedSeconds = 0,
                estimateUpdatedAt = 0L,
                processingFile = null,
                progress = 0f,
                hasResult = false,
                result = emptyProcessResult(),
                autoExportPending = false,
            )
        }
        syncQueueState()

        try {
            while (processingQueue.isNotEmpty()) {
                if (cancelRequested) break
                if (queuePaused) {
                    val resumeSignal = queuePauseSignal ?: break
                    resumeSignal.await()
                    continue
                }
                val item = processingQueue.removeFirst()
                val snapshot = _state.value
                val file = snapshot.files.firstOrNull { it.id == item.fileId } ?: continue
                val input = inputFiles[item.fileId] ?: continue
                activeQueueItem = item
                val options = item.options ?: processOptions(snapshot)
                val itemOptions = item.specialFormat?.let { format ->
                    val effectiveFormat = format.copy(wordColumn = options.wordColumn, codeColumn = options.pinyinColumn)
                    options.copy(
                        mode = if (!format.alignFlypy && format.auxiliarySeparator.isNotEmpty()) options.mode else ProcessMode.PINYIN_ONLY,
                        specialFormat = effectiveFormat,
                    )
                } ?: options
                activeFileId = item.fileId
                // 进度与预计用时都只针对当前文件：每个文件单独从 0 开始。
                val timeEstimator = ProcessingTimeEstimator()
                _state.update {
                    it.copy(
                        processingFile = file.name,
                        progress = 0f,
                        estimatedSeconds = 0,
                        estimateUpdatedAt = 0L,
                    )
                }
                syncQueueState()
                val number = ++fileNumber
                fun reportFile(stage: String, percent: Int? = null) {
                    // Engine callbacks may run off Main. Only read the published queue snapshot.
                    val remaining = (_state.value.queueFiles.size - 1).coerceAtLeast(0)
                    report(WorkProgress(stage, percent, detail = "第 $number 个文件 · 待处理 $remaining 个"))
                }
                reportFile("处理中", 0)
                val stagedDurableFiles = mutableListOf<File>()
                var processOutcome: ProcessOutcome? = null
                var committedOutput = false
                var preserveArtifacts = false
                var disposableInput: File? = null
                val itemJob = Job(coroutineContext.job)
                activeItemJob = itemJob
                try {
                    val durableOutputs = withContext(itemJob) {
                        val engineStageStarted = System.nanoTime()
                        val outcome = processor.process(input, itemOptions) { fraction ->
                            if (itemJob.isActive) {
                                val itemFraction = fraction.coerceIn(0f, 1f)
                                reportFile("处理中", (itemFraction * 100).toInt())
                                val now = SystemClock.elapsedRealtime()
                                if (itemFraction <= 0f) {
                                    timeEstimator.onActivePhaseStarted(now)
                                }
                                val estimated = timeEstimator.update(now, itemFraction)
                                _state.update {
                                    it.copy(
                                        progress = itemFraction,
                                        // 当前文件剩余时间；UI 在进度回调之间按单调时钟倒计时。
                                        estimatedSeconds = estimated,
                                        estimateUpdatedAt = if (estimated > 0) now else 0L,
                                    )
                                }
                            }
                        }
                        processOutcome = outcome
                        reportFile("保存中")
                        Log.i("DictsBoxTiming", "stage=engineOutcome elapsedMs=" + (System.nanoTime() - engineStageStarted) / 1_000_000.0)
                        coroutineContext.ensureActive()
                        withContext(Dispatchers.IO) {
                            if (!sessionOutputDirectory.isDirectory && !sessionOutputDirectory.mkdirs()) {
                                throw ProcessingException("无法保存处理结果")
                            }
                            val durableStageStarted = System.nanoTime()
                            outcome.outputs.mapIndexed { index, output ->
                                coroutineContext.ensureActive()
                                val logicalBytes = output.file.length()
                                val durable = File(sessionOutputDirectory, item.fileId + "-" + index + "-v0-" + UUID.randomUUID() + ".bin")
                                stagedDurableFiles.add(durable)
                                val isZipOutput = output.name.endsWith(".zip", ignoreCase = true) ||
                                    output.file.name.endsWith(".zip", ignoreCase = true)
                                if (!isZipOutput && logicalBytes >= 64 * 1024L) {
                                    output.file.inputStream().use { source ->
                                        FileOutputStream(durable).use { sink ->
                                            ManagedOutputStreamCodec.openGzipOutput(
                                                SpaceCheckingOutputStream(sink, sessionOutputDirectory),
                                            ).use { gzOut ->
                                                val buffer = ByteArray(64 * 1024)
                                                while (true) {
                                                    coroutineContext.ensureActive()
                                                    val read = source.read(buffer)
                                                    if (read < 0) break
                                                    gzOut.write(buffer, 0, read)
                                                }
                                                gzOut.finish()
                                                gzOut.flush()
                                                sink.fd.sync()
                                            }
                                        }
                                    }
                                    runCatching { output.file.delete() }
                                } else if (!output.file.renameTo(durable)) {
                                    output.file.inputStream().use { source ->
                                        FileOutputStream(durable).use { sink ->
                                            val out = SpaceCheckingOutputStream(sink, sessionOutputDirectory)
                                            val buffer = ByteArray(64 * 1024)
                                            while (true) {
                                                coroutineContext.ensureActive()
                                                val read = source.read(buffer)
                                                if (read < 0) break
                                                out.write(buffer, 0, read)
                                            }
                                        }
                                    }
                                }
                                output.copy(file=durable,sizeBytes=logicalBytes,outputId="${item.fileId}:$index-${UUID.randomUUID()}",revision=0L,receipt=null)
                            }.also {
                                Log.i("DictsBoxTiming", "stage=durableOutputStage elapsedMs=" + (System.nanoTime() - durableStageStarted) / 1_000_000.0)
                            }
                        }
                    }
                    coroutineContext.ensureActive()
                    if (!itemJob.isActive || cancelRequested || !isTrackedFile(item.fileId)) continue
                    val result = requireNotNull(processOutcome).result
                    val status = when (itemOptions.mode) {
                        ProcessMode.PINYIN_ONLY -> FileStatus.PINYIN_DONE
                        ProcessMode.AUX_STRIP -> FileStatus.AUX_STRIPPED
                        ProcessMode.PINYIN_AND_AUX -> FileStatus.PINYIN_AUX_DONE
                        ProcessMode.AUX_ONLY -> FileStatus.AUX_DONE
                    }
                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                        sessionMutationMutex.withLock {
                            if (!itemJob.isActive || cancelRequested || queuePaused || !isTrackedFile(item.fileId)) return@withLock
                            val prior = currentSessionSnapshot()
                            val finishedFile = requireNotNull(_state.value.files.firstOrNull { it.id == item.fileId }).copy(
                                status = status, hasOutput = true, specialFormat = itemOptions.specialFormat,
                                processedAt = System.currentTimeMillis(), meta = formatSize(file.sizeBytes) + " · 已处理")
                            val newResults = prior.resultsByFile + (item.fileId to result)
                            val newOutputs = prior.outputsByFile + (item.fileId to durableOutputs)
                            val newRunIds = processedIds + item.fileId
                            val next = prior.copy(files = prior.files.map { if (it.id == item.fileId) finishedFile else it },
                                resultsByFile = newResults, outputsByFile = newOutputs, lastRunFileIds = newRunIds,
                                readingOverrides = prior.readingOverrides.filterKeys { it != item.fileId && !it.startsWith(item.fileId + "/") },
                                processingQueue = prior.processingQueue.orEmpty().filterNot { it.fileId == item.fileId })
                            // If publication is uncertain, keep every file until a later valid recovery sweep.
                            preserveArtifacts = true
                            val snapshotStarted = System.nanoTime()
                            val snapshotSaved = writeSessionSnapshot(next)
                            val snapshotNanos = System.nanoTime() - snapshotStarted
                            if (!snapshotSaved) {
                                queuePaused = true
                                automaticExportId = null
                                _state.update { it.copy(message = "结果尚未保存，输入和候选结果已保留；请修复存储后继续处理") }
                                return@withLock
                            }
                            committedOutput = true
                            activeQueueItem = null
                            clearReadingOverrides(item.fileId)
                            outputsByFile[item.fileId] = durableOutputs
                            resultsByFile[item.fileId] = result
                            processedIds.add(item.fileId)
                            lastRunFileIds = newRunIds.toMutableList()
                            val partial = mergeResults(newRunIds.mapNotNull { newResults[it] }, newRunIds.flatMap { newOutputs[it].orEmpty() })
                            _state.update { current -> current.copy(files = current.files.map { if (it.id == item.fileId) finishedFile else it },
                                result = partial, hasResult = true,
                                processedLines = resultsByFile.values.sumOf { it.totalLines },
                                processedPinyin = resultsByFile.values.sumOf { it.pinyinAdded }) }
                            if (item.autoCandidate && durableOutputs.size == 1 && result.ambiguousCount == 0) automaticExportId = item.fileId
                            disposableInput = inputFiles.remove(item.fileId)?.file
                            // Observe only after all original commit/ownership state is stable.
                            Log.i("DictsBoxTiming", "stage=sessionSnapshot elapsedMs=" + snapshotNanos / 1_000_000.0 + " success=true")
                        }
                    }
                } catch (e: CancellationException) {
                    // Deleting the active item does not restart the queue with new options.
                    if (!coroutineContext.isActive || cancelRequested || (isTrackedFile(item.fileId) && pausedItemJob !== itemJob)) throw e
                } catch (e: Exception) {
                    if (!cancelRequested && isTrackedFile(item.fileId) && !committedOutput) {
                        if (e.message == CUSTOM_AUX_CHANGED_MESSAGE || e.message == MISSING_CUSTOM_AUX_TABLE_MESSAGE) {
                            queuePaused = true
                            _state.update { it.copy(message = e.message) }
                        } else withContext(NonCancellable + Dispatchers.Main.immediate) {
                            sessionMutationMutex.withLock {
                                if (!isTrackedFile(item.fileId) || cancelRequested) return@withLock
                                val failedFile = requireNotNull(_state.value.files.firstOrNull { it.id == item.fileId }).copy(
                                    status = FileStatus.FAILED, hasOutput = false,
                                    specialFormat = item.specialFormat?.takeIf { format -> _state.value.specialProfiles.any { it.id == format.id } },
                                    meta = formatSize(file.sizeBytes) + " · " + processingFailureDescription(e.message))
                                val prior = currentSessionSnapshot()
                                val next = prior.copy(files = prior.files.map { if (it.id == item.fileId) failedFile else it },
                                    outputsByFile = prior.outputsByFile - item.fileId, resultsByFile = prior.resultsByFile - item.fileId,
                                    lastRunFileIds = prior.lastRunFileIds - item.fileId,
                                    processingQueue = prior.processingQueue.orEmpty().filterNot { it.fileId == item.fileId })
                                if (writeSessionSnapshot(next)) {
                                    activeQueueItem = null
                                    failures[item.fileId] = file.name
                                    outputsByFile.remove(item.fileId); resultsByFile.remove(item.fileId); lastRunFileIds.remove(item.fileId)
                                    updateFile(item.fileId) { failedFile }
                                    disposableInput = inputFiles.remove(item.fileId)?.file
                                } else queuePaused = true
                            }
                        }
                    }
                } finally {
                    itemJob.complete()
                    // Ownership stays here until publication, including cancelled dispatcher returns.
                    processOutcome?.outputs?.forEach { output -> runCatching { output.file.delete() } }
                    if (!committedOutput && !preserveArtifacts) {
                        processOutcome?.result?.ambiguousFiles?.forEach { summary ->
                            runCatching { File(summary.dataPath).delete() }
                            runCatching { File(summary.indexPath).delete() }
                        }
                        outputsByFile.remove(item.fileId)
                        resultsByFile.remove(item.fileId)
                        lastRunFileIds.remove(item.fileId)
                        stagedDurableFiles.forEach { artifact -> runCatching { artifact.delete() } }
                    }
                    withContext(NonCancellable + Dispatchers.IO) {
                        disposableInput?.let { input ->
                            if (!AppTemporaryFiles.removeInput(sessionInputDirectory, input)) {
                                _state.update { it.copy(message = "部分词库输入缓存未能清理，将在下次启动重试") }
                            }
                        }
                    }
                    if (_state.value.files.any { it.id == item.fileId && it.status == FileStatus.PENDING } &&
                        item.fileId in inputFiles && processingQueue.none { it.fileId == item.fileId }) {
                        processingQueue.addFirst(item)
                        if (pausedItemJob !== itemJob && queuePauseSignal == null) queuePaused = true
                    }
                    activeQueueItem = null
                    activeItemJob = null
                    pausedItemJob = null
                    activeFileId = null
                    syncQueueState()
                }
                _state.update { it.copy(progress = 1f) }
            }
            if (cancelRequested || queuePaused) {
                return
            }

            if (fileNumber > 0 && !cancelRequested && !queuePaused) report(WorkProgress("汇总结果"))
            val liveProcessedIds = processedIds.filter { it in resultsByFile }
            val liveFailures = failures.filterKeys(::isTrackedFile)
            if (liveProcessedIds.isNotEmpty()) {
                val merged = mergeResults(
                    liveProcessedIds.mapNotNull { resultsByFile[it] },
                    liveProcessedIds.flatMap { outputsByFile[it].orEmpty() },
                )
                val exportId = automaticExportId?.takeIf { it == liveProcessedIds.singleOrNull() && liveFailures.isEmpty() }
                val exportOutput = exportId?.let { outputsByFile[it]?.singleOrNull() }
                if (exportOutput != null) {
                    val exportName = ExportNaming.safeName(exportOutput.name)
                    autoExportPayload = ExportPayload(
                        exportName,
                        listOf(ExportEntry(
                            exportName,
                            exportOutput.file,
                            _state.value.files.firstOrNull { it.id == exportId }?.sourceDirectory,
                            exportOutput.outputId,exportOutput.revision,exportOutput.receipt,
                        )),
                        fileId = exportId,
                    )
                }
                _state.update {
                    it.copy(
                        processing = false,
                        processingFile = null,
                        progress = 1f,
                        result = merged,
                        hasResult = true,
                        processedLines = resultsByFile.values.sumOf { r -> r.totalLines },
                        processedPinyin = resultsByFile.values.sumOf { r -> r.pinyinAdded },
                        autoExportPending = exportOutput != null,
                    )
                }
            } else {
                _state.update {
                    it.copy(
                        processing = false,
                        processingFile = null,
                        progress = 0f,
                        message = if (liveFailures.isNotEmpty()) "处理失败：" + liveFailures.values.joinToString("、") else it.message,
                    )
                }
            }
        } finally {
            queueRunning = false
            processingJob = null
            queuePauseSignal?.complete(Unit)
            queuePauseSignal = null
            pausedItemJob = null
            activeFileId = null
            activeQueueItem = null
            if (!coroutineContext.isActive && processingQueue.isNotEmpty()) queuePaused = true
            _state.update { if (it.processing) it.copy(processing = false, processingFile = null) else it }
            if (processingQueue.isEmpty()) queueDisplayEnabled = false
            syncQueueState()
            cancelRequested = false
            if (processingQueue.isNotEmpty() && !queuePaused) {
                queueRunning = true
                launchQueue()
            }
            scheduleArtifactCleanup()
        }
    }

    private fun updateFile(id: String, transform: (DictFile) -> DictFile) {
        _state.update { current ->
            current.copy(files = current.files.map { if (it.id == id) transform(it) else it })
        }
    }

    private fun processOptions(state: DictUiState) = ProcessOptions(
        mode = state.processMode,
        auxType = state.auxType,
        auxSeparator = state.auxSeparator,
        replaceAux = state.replaceAux,
        replacePinyin = state.replacePinyin,
        tone = state.tone,
        outputDelimiter = OutputDelimiter.TAB,
        inputEncoding = state.inputEncoding,
        wordColumn = state.wordColumn,
        pinyinColumn = state.pinyinColumn,
        weight = state.weight,
    )

    fun enterSelection(id: String) {
        if (!_state.value.files.any { it.id == id }) return
        _state.update { it.copy(selectionMode = true, selectedFileIds = setOf(id)) }
    }

    fun toggleSelection(id: String) {
        _state.update { current ->
            if (!current.selectionMode) current
            else {
                val selected = current.selectedFileIds.toMutableSet()
                if (!selected.add(id)) selected.remove(id)
                current.copy(selectedFileIds = selected)
            }
        }
    }

    fun selectAllFiles() = _state.update { current ->
        current.copy(selectedFileIds = current.files.mapNotNull { it.id }.toSet())
    }

    fun clearSelection() = _state.update { it.copy(selectionMode = false, selectedFileIds = emptySet()) }

    /** 取消多选中的全部文件，但保留多选状态。 */
    fun clearFileSelection() = _state.update { current ->
        if (!current.selectionMode) current else current.copy(selectedFileIds = emptySet())
    }

    private fun collectDetailArtifacts(result: ProcessResult?, target: MutableList<File>) {
        result?.ambiguousFiles?.forEach { summary ->
            target.add(File(summary.dataPath))
            target.add(File(summary.indexPath))
        }
    }

    private fun isTrackedFile(id: String): Boolean = _state.value.files.any { it.id == id }

    fun deleteSelected() {
        if (sessionRecoveryBlocked) return
        viewModelScope.launch { outputPatchMutex.withLock { sessionMutationMutex.withLock { deleteSelectedLocked() } } }
    }

    private fun deleteSelectedLocked() {
        val ids = _state.value.selectedFileIds
        if (ids.isEmpty()) return
        val deletedArtifacts = mutableListOf<File>()
        fun detailOwner(fileId: String): String = parseZipDetailTarget(fileId)?.ownerFileId ?: fileId
        queuedReadingEdits.removeAll { detailOwner(it.fileId) in ids }
        latestReadingEditTokens.keys.removeAll { key -> detailOwner(key.substringBefore('|')) in ids }
        val activeWasDeleted = activeFileId?.let { it in ids } == true
        processingQueue.removeAll { it.fileId in ids }
        ids.forEach { id ->
            clearReadingOverrides(id)
            inputFiles.remove(id)?.file?.let(deletedArtifacts::add)
            outputsByFile.remove(id)?.forEach { output ->
                deletedArtifacts.add(output.file)
                collectDetailArtifacts(output.result, deletedArtifacts)
            }
            collectDetailArtifacts(resultsByFile.remove(id), deletedArtifacts)
        }
        if (activeWasDeleted) activeItemJob?.cancel()
        val deletedPaths = deletedArtifacts.map { it.absolutePath }.toSet()
        if (pendingExport?.fileId in ids || pendingExport?.entries?.any { it.file.absolutePath in deletedPaths } == true) pendingExport = null
        if (autoExportPayload?.fileId in ids || autoExportPayload?.entries?.any { it.file.absolutePath in deletedPaths } == true) {
            autoExportPayload = null
            _state.update { it.copy(autoExportPending = false) }
        }
        lastRunFileIds.removeAll(ids)
        val remainingIds = lastRunFileIds.toList()
        val remainingResult = if (remainingIds.isEmpty()) {
            emptyProcessResult()
        } else {
            mergeResults(
                remainingIds.mapNotNull { resultsByFile[it] },
                remainingIds.flatMap { outputsByFile[it].orEmpty() },
            )
        }
        val hasResult = remainingIds.isNotEmpty()
        _state.update { current ->
            val previews = current.readingPreviews.filterKeys { detailOwner(it) !in ids }
            val remaining = current.files.filterNot { it.id in ids }
            current.copy(
                files = remaining,
                readingPreviews = previews,
                readingEditRevision = current.readingEditRevision + 1,
                currentFileId = current.currentFileId?.takeIf { it !in ids }
                    ?: remaining.firstOrNull { it.id != null }?.id,
                selectionMode = false,
                selectedFileIds = emptySet(),
                result = remainingResult,
                processedLines = resultsByFile.values.sumOf { r -> r.totalLines },
                processedPinyin = resultsByFile.values.sumOf { r -> r.pinyinAdded },
                hasResult = hasResult,
                message = "已删除 ${ids.size} 个词库",
            )
        }
        syncQueueState()
        viewModelScope.launch {
            if (persistSession()) {
                withContext(Dispatchers.IO) { deletedArtifacts.distinct().forEach { it.delete() } }
                scheduleArtifactCleanup()
            }
        }
    }

    fun requestExportFiles(ids: Set<String>): ExportPayload? {
        val current = _state.value
        val sourceDirectories = current.files.mapNotNull { file -> file.id?.let { it to file.sourceDirectory } }.toMap()
        val outputs = ids.flatMap { id -> outputsByFile[id].orEmpty().map { it to sourceDirectories[id] } }
        val selectionSnapshot = current.selectedFileIds.takeIf { current.selectionMode && it == ids }
        return prepareExport(outputs, fileId = ids.singleOrNull(), selectionSnapshot = selectionSnapshot)
    }

    private fun buildLineOverridesForOwner(ownerId: String): List<ReadingLineOverride> {
        val overrides = synchronized(ambiguousReadingOverrides) { ambiguousReadingOverrides[ownerId]?.toMap().orEmpty() }
        if (overrides.isEmpty()) return emptyList()
        val state = _state.value
        val ownerFile = state.files.firstOrNull { it.id == ownerId } ?: return emptyList()
        if (ownerFile.name.endsWith(".zip", ignoreCase = true)) return emptyList()
        val format = ownerFile.specialFormat
        val pinyinColumn = format?.codeColumn ?: state.pinyinColumn
        val wordColumn = format?.wordColumn ?: state.wordColumn
        val auxSeparator = format?.auxiliarySeparator ?: state.auxSeparator
        val tokenSeparator = format?.pinyinSeparator
        val alignFlypy = format?.alignFlypy == true
        val summary = resultsByFile[ownerId]?.ambiguousFiles?.firstOrNull { it.fileId == ownerId }
        val fallbackLines = resultsByFile[ownerId]?.ambiguousLines.orEmpty()
        val grouped = linkedMapOf<Int, LinkedHashMap<Int, String>>()
        for ((key, value) in overrides) {
            val separator = key.indexOf(':')
            if (separator <= 0) continue
            val line = key.substring(0, separator).toIntOrNull() ?: continue
            val syllableIndex = key.substring(separator + 1).toIntOrNull() ?: continue
            if (line < 1 || syllableIndex < 0 || value.isBlank()) continue
            val entry = if (summary != null) {
                runCatching { AmbiguousDetailReader.findEntryByLine(summary, line) }.getOrNull()
            } else {
                fallbackLines.firstOrNull { it.fileId == ownerId && it.line == line }
            }
            val reading = entry?.readings?.firstOrNull { it.index == syllableIndex }
            val actualReplacement = reading?.replacementValues?.get(value) ?: value
            grouped.getOrPut(line) { LinkedHashMap() }[syllableIndex] = actualReplacement
        }
        return grouped.entries.sortedBy { it.key }.map { (line, syllables) ->
            ReadingLineOverride(
                line = line,
                pinyinColumn = pinyinColumn,
                wordColumn = wordColumn,
                auxSeparator = auxSeparator,
                tokenSeparator = tokenSeparator,
                alignFlypy = alignFlypy,
                syllableOverrides = syllables,
            )
        }
    }

    private fun isDeferredLargeOutput(output: ProcessOutput): Boolean {
        val estimatedSize = maxOf(
            output.sizeBytes,
            if (output.file.exists()) output.file.length() else 0L,
            output.receipt?.sizeBytes ?: 0L,
        )
        return estimatedSize >= DEFERRED_PATCH_OUTPUT_THRESHOLD_BYTES
    }

    private fun prepareExport(
        outputs: List<Pair<ProcessOutput, SourceDirectoryLocation?>>,
        fileId: String?,
        selectionSnapshot: Set<String>?,
    ): ExportPayload? {
        if (outputs.isEmpty()) return null
        fun toEntry(name: String, output: ProcessOutput, sourceDirectory: SourceDirectoryLocation?): ExportEntry {
            val owner = parseOutputIdentity(output.outputId)?.ownerFileId
            val lineOverrides = if (owner != null && isDeferredLargeOutput(output)) {
                buildLineOverridesForOwner(owner)
            } else emptyList()
            return ExportEntry(name, output.file, sourceDirectory, output.outputId, output.revision, output.receipt, lineOverrides)
        }
        val payload = if (outputs.size == 1) {
            val (output, sourceDirectory) = outputs.first()
            val name = ExportNaming.safeName(output.name)
            ExportPayload(
                name, listOf(toEntry(name, output, sourceDirectory)),
                fileId = fileId, selectionSnapshot = selectionSnapshot,
            )
        } else {
            val used = mutableSetOf<String>()
            ExportPayload(
                "dict-batch.zip",
                outputs.map { (output, sourceDirectory) ->
                    toEntry(uniqueEntryName(ExportNaming.safeName(output.name), used), output, sourceDirectory)
                },
                selectionSnapshot = selectionSnapshot,
            )
        }
        pendingExport = payload
        return payload
    }

    private fun uniqueEntryName(name: String, used: MutableSet<String>): String {
        if (used.add(name)) return name
        var index = 2
        while (true) {
            val candidate = ExportNaming.numberedName(name, index)
            if (used.add(candidate)) return candidate
            index++
        }
    }

    fun takeAutoExport(): ExportPayload? {
        val payload = autoExportPayload ?: return null
        autoExportPayload = null
        pendingExport = payload
        _state.update { it.copy(autoExportPending = false) }
        return payload
    }

    private fun currentExportPayload(target: ExportPayload): ExportPayload? {
        val current = outputsByFile.values.flatten().associateBy { it.outputId }
        val entries = target.entries.map { entry ->
            val output = current[entry.outputId]?.takeIf { it.revision == entry.revision } ?: run {
                _state.update { it.copy(message = "处理结果已变化，请重新选择导出") }
                return null
            }
            val owner = parseOutputIdentity(output.outputId)?.ownerFileId
            val lineOverrides = if (owner != null && isDeferredLargeOutput(output)) {
                buildLineOverridesForOwner(owner)
            } else emptyList()
            entry.copy(file = output.file, receipt = output.receipt, lineOverrides = lineOverrides)
        }
        return target.copy(entries = entries)
    }

    fun exportPayloadToConfiguredPath(payload: ExportPayload? = null): Boolean {
        val target = payload ?: pendingExport ?: return false
        val snapshot = _state.value
        val sourceWriteback = snapshot.exportPathMode == ExportPathMode.SOURCE || snapshot.exportToSourceDirectory
        pendingExport = target
        if (!sourceWriteback && snapshot.exportDirectoryUri == null && !exportStore.canWriteDefaultDownload()) return false
        return launchBackground("导出词库") {
            withContext(Dispatchers.IO) {
                // Destination protection, writing and receipt publication use the same lock as editing.
                outputPatchMutex.withLock { saveConfiguredExport(target, snapshot, sourceWriteback) }
            }
        } != null
    }

    private suspend fun saveConfiguredExport(original: ExportPayload, snapshot: DictUiState, sourceWriteback: Boolean) {
        val activeContext = coroutineContext
        val (target, protectedReceipts, sourceCandidates) = withContext(Dispatchers.Main.immediate) {
            val refreshed = currentExportPayload(original) ?: return@withContext null
            val receipts = outputsByFile.values.flatten().mapNotNull { output ->
                output.receipt?.takeIf { it.matches(output.outputId, output.revision) }
            }.distinct()
            val sources = if (sourceWriteback) _state.value.files.flatMap { file ->
                file.id?.let { outputsByFile[it] }.orEmpty().map { it.file.absolutePath to file }
            }.toMap() else emptyMap()
            Triple(refreshed, receipts, sources)
        } ?: return
        val conflictMode = snapshot.exportConflictMode
        val recoveredSources = linkedMapOf<String, Pair<String, SourceDirectoryLocation>>()
        val recoveredTarget = if (sourceWriteback) target.copy(entries = target.entries.map { entry ->
            if (entry.sourceDirectory != null) return@map entry
            val sourceFile = sourceCandidates[entry.file.absolutePath] ?: return@map entry
            val id = sourceFile.id ?: return@map entry
            val uri = sourceFile.uri ?: return@map entry
            coroutineContext.ensureActive()
            val source = recoveredSources[id]?.second
                ?: cancellableLocalSourceDirectoryFor(appContext.contentResolver, Uri.parse(uri), snapshot) ?: return@map entry
            recoveredSources[id] = uri to source
            entry.copy(sourceDirectory = source)
        }) else target
        coroutineContext.ensureActive()
        if (recoveredSources.isNotEmpty()) withContext(Dispatchers.Main.immediate) {
            _state.update { current -> current.copy(files = current.files.map { file ->
                val recovered = recoveredSources[file.id]
                if (file.sourceDirectory == null && recovered != null && file.uri == recovered.first)
                    file.copy(sourceDirectory = recovered.second) else file
            }) }
            persistSession()
        }
        if (sourceWriteback && recoveredTarget.entries.any { entry ->
                val source = entry.sourceDirectory
                source == null || (source.localDirectoryPath.isNullOrBlank() &&
                    (source.treeUri.isBlank() || source.parentDocumentId.isBlank()))
            }) {
            _state.update {
                it.copy(message = "无法识别所选文件的原路径；请重新导入本地文件，或改用“指定目录”导出")
            }
            return
        }
        if (sourceWriteback && recoveredTarget.entries.any { !it.sourceDirectory?.localDirectoryPath.isNullOrBlank() } &&
            !exportStore.canWriteSourcePaths()) {
            _state.update { it.copy(message = "请在系统设置中允许 DictsBox 管理共享存储文件后再导出原路径") }
            return
        }
        val exportTarget = if (sourceWriteback && recoveredTarget.entries.size > 1)
            recoveredTarget.copy(asZip = false) else recoveredTarget
        coroutineContext.ensureActive()
        runCatching {
            if (!sourceWriteback) {
                exportStore.save(
                    payload = exportTarget,
                    directoryUri = snapshot.exportDirectoryUri,
                    directoryName = snapshot.exportDirectoryName,
                    conflictMode = conflictMode,
                    protectedReceipts = protectedReceipts,
                    checkActive = { activeContext.ensureActive() },
                )
            } else {
                val savedResults = mutableListOf<ExportWriteResult>()
                val destinationLabels = mutableListOf<String>()
                val failedNames = mutableListOf<String>()
                val receipts = mutableListOf<ExternalOutputReceipt>()
                val failureMessages = mutableListOf<String>()
                var unavailable: ExternalOutputUnavailable? = null
                for (entry in exportTarget.entries) {
                    val source = requireNotNull(entry.sourceDirectory)
                    val fallbackTreeName = when (source.treeUri) {
                        snapshot.exportDirectoryUri -> snapshot.exportDirectoryName
                        snapshot.sourceDirectoryUri -> snapshot.sourceDirectoryName
                        else -> snapshot.sourceDirectoryName.takeUnless { it == "未选择" }.orEmpty()
                    }
                    val rootName = runCatching { exportStore.directoryName(Uri.parse(source.treeUri)) }
                        .getOrNull()?.takeIf { it.isNotBlank() } ?: fallbackTreeName
                    val directoryName = listOf(rootName, source.relativePath)
                        .filter { it.isNotBlank() }.joinToString("/")
                    val single = exportTarget.copy(
                        name = entry.name,
                        entries = listOf(entry),
                        fileId = if (exportTarget.entries.size == 1) exportTarget.fileId else null,
                        asZip = true,
                        selectionSnapshot = null,
                    )
                    try {
                        val localDirectoryPath = source.localDirectoryPath
                        val savedFile = if (!localDirectoryPath.isNullOrBlank()) {
                            exportStore.saveToSourceDirectory(
                                payload = single,
                                directoryPath = localDirectoryPath,
                                conflictMode = conflictMode,
                                protectedReceipts = protectedReceipts,
                                checkActive = { activeContext.ensureActive() },
                            )
                        } else {
                            exportStore.save(
                                payload = single,
                                directoryUri = source.treeUri,
                                directoryName = directoryName,
                                conflictMode = conflictMode,
                                destinationDocumentId = source.parentDocumentId,
                                protectedReceipts = protectedReceipts,
                                checkActive = { activeContext.ensureActive() },
                            )
                        }
                        savedResults += savedFile
                        receipts += savedFile.receipts
                        val destinationDirectory = if (!localDirectoryPath.isNullOrBlank())
                            source.relativePath else directoryName
                        destinationLabels += listOf(destinationDirectory, savedFile.fileName)
                            .filter { it.isNotBlank() }
                            .joinToString("/")
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        if (unavailable == null && error is ExternalOutputUnavailable) unavailable = error
                        failedNames += entry.name
                        failureMessages += entry.name + ": " + (error.message ?: "导出失败")
                    }
                }
                if (savedResults.isEmpty()) {
                    unavailable?.let { throw it }
                    throw IllegalStateException(failureMessages.joinToString("；").ifBlank { "导出失败" })
                }
                val warnings = savedResults.mapNotNull { it.cleanupWarning }.toMutableList()
                if (failureMessages.isNotEmpty()) warnings += "部分导出失败：" + failureMessages.joinToString("；")
                ExportWriteResult(
                    fileName = if (exportTarget.entries.size == 1) savedResults.first().fileName
                        else savedResults.size.toString() + "/" + exportTarget.entries.size + " 个文件",
                    locationLabel = destinationLabels.joinToString("、"),
                    cleanupWarning = warnings.takeIf { it.isNotEmpty() }?.joinToString("；"),
                    failedFiles = failedNames,
                    receipts = receipts, unavailableOutput = unavailable?.receipt,
                )
            }
        }.onSuccess { saved ->
            val cleanup = commitExportResult(exportTarget, saved)
            withContext(Dispatchers.Main.immediate) {
                if (pendingExport === original) pendingExport = null
                saved.unavailableOutput?.let { _outputRelinkRequest.value = it }
                val message = if (sourceWriteback && exportTarget.entries.size > 1) "已导出"
                    else if (sourceWriteback) "已导出：" + saved.locationLabel
                    else "已导出：" + saved.locationLabel + "/" + saved.fileName
                _state.update { it.copy(message = exportMessage(saved, cleanup, message)) }
            }
        }.onFailure { error ->
            if (error is CancellationException) throw error
            if (error is ExternalOutputUnavailable) _outputRelinkRequest.value = error.receipt
            _state.update { state ->
                state.copy(
                    message = when {
                        error !is SecurityException -> error.message ?: "导出失败"
                        sourceWriteback && exportTarget.entries.any { !it.sourceDirectory?.localDirectoryPath.isNullOrBlank() } ->
                            "无法访问原文件夹，请检查所有文件访问权限及系统目录限制"
                        sourceWriteback -> "原文件夹授权已失效，请重新选择来源文件夹"
                        snapshot.exportDirectoryUri != null -> "导出目录权限已失效，请重新选择导出路径"
                        else -> "无法写入 Download，请在设置中选择导出路径"
                    },
                )
            }
        }
    }

    fun exportTo(uri: Uri) {
        val original = pendingExport ?: return
        launchBackground("导出词库") {
            outputPatchMutex.withLock {
                val target = currentExportPayload(original) ?: return@withLock
                val protected = outputsByFile.values.flatten().mapNotNull { it.receipt }.distinct()
                try {
                    val activeContext = coroutineContext
                    val saved = withContext(Dispatchers.IO) {
                        exportStore.writeToUri(target, uri, protected) { activeContext.ensureActive() }
                    }
                    val cleanup = commitExportResult(target, saved)
                    if (pendingExport === original) pendingExport = null
                    _state.update { it.copy(message = exportMessage(saved, cleanup, "已导出：" + saved.fileName)) }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (error is ExternalOutputUnavailable) _outputRelinkRequest.value = error.receipt
                    _state.update { it.copy(message = error.message ?: "导出失败") }
                }
            }
        }
    }

    private fun exportMessage(saved: ExportWriteResult, cleanup: String?, success: String): String =
        listOfNotNull(saved.cleanupWarning, cleanup).joinToString("；").ifBlank { success }

    private fun releaseDuplicate(output: ProcessOutput): Boolean =
        OutputReceiptAccess.removeVerifiedDuplicate(sessionOutputDirectory, output) { receipt ->
            OutputReceiptAccess.hasStableReadAccess(appContext, receipt) &&
                runCatching { OutputReceiptAccess.copyVerified(appContext, receipt, null) }.isSuccess
        }

    /** Requires outputPatchMutex; only the current revision may be released. */
    private suspend fun commitExportResult(payload: ExportPayload, saved: ExportWriteResult): String? {
        val versions = payload.entries.associate { it.outputId to it.revision }
        val receipts = saved.receipts.filter { it.revision == versions[it.outputId] }.associateBy { it.outputId }
        val release = withContext(NonCancellable + Dispatchers.Main.immediate) {
            val changes = linkedMapOf<String, Pair<List<ProcessOutput>, List<ProcessOutput>>>()
            val attached = mutableListOf<ProcessOutput>()
            for ((owner, prior) in outputsByFile) {
                val next = prior.map { output ->
                    val receipt = receipts[output.outputId]
                    if (receipt != null && receipt.matches(output.outputId, output.revision)) {
                        output.copy(receipt = receipt).also { attached += it }
                    } else output
                }
                if (prior != next) changes[owner] = prior to next
            }
            changes.forEach { (owner, outputs) -> outputsByFile[owner] = outputs.second }
            val exported = attached.mapNotNull { parseOutputIdentity(it.outputId)?.ownerFileId }.toSet()
            val priorFiles = _state.value.files.filter { it.id in exported }.associateBy { it.id }
            val latestFiles = priorFiles.mapValues { (_, file) -> file.copy(meta = formatSize(file.sizeBytes) + " · 已导出") }
            _state.update { state -> state.copy(files = state.files.map { latestFiles[it.id] ?: it }) }
            if (attached.isNotEmpty() && !persistSession()) {
                changes.forEach { (owner, outputs) -> if (outputsByFile[owner] === outputs.second) outputsByFile[owner] = outputs.first }
                _state.update { state -> state.copy(files = state.files.map { file ->
                    if (file === latestFiles[file.id]) requireNotNull(priorFiles[file.id]) else file
                }) }
                return@withContext null
            }
            val selection = payload.selectionSnapshot
            if (saved.failedFiles.isEmpty() && selection != null) _state.update { state ->
                if (state.selectionMode && state.selectedFileIds === selection) state.copy(selectionMode = false, selectedFileIds = emptySet())
                else state
            }
            attached.filter { output ->
                val owner = parseOutputIdentity(output.outputId)?.ownerFileId
                owner?.let { outputsByFile[it] }.orEmpty().any { it == output }
            }
        } ?: return "导出已完成，但导出引用保存失败，内部结果已保留"
        val cleaned = withContext(Dispatchers.IO) { release.map(::releaseDuplicate).all { it } }
        return if (cleaned) null else "部分内部结果未能确认可安全清理，已保留"
    }

    fun dismissOutputRelink() { _outputRelinkRequest.value = null }

    fun beginOutputRelink(): Boolean {
        val request = _outputRelinkRequest.value ?: return false
        pendingOutputRelink = request
        dismissOutputRelink()
        return true
    }

    fun finishOutputRelink(uri: Uri?) {
        val prior = pendingOutputRelink ?: return
        pendingOutputRelink = null
        if (uri == null) return
        viewModelScope.launch {
            outputPatchMutex.withLock {
                val owner = parseOutputIdentity(prior.outputId)?.ownerFileId ?: return@withLock
                val outputs = outputsByFile[owner] ?: return@withLock
                val index = outputs.indexOfFirst { it.receipt == prior && prior.matches(it.outputId, it.revision) }
                if (index < 0) return@withLock
                try {
                    val replacement = withContext(Dispatchers.IO) {
                        val name = runCatching { queryName(appContext.contentResolver, uri) }.getOrDefault(prior.displayName)
                        val candidate = prior.copy(uri = uri.toString(), localPath = null, grantUri = null, displayName = name)
                        val scope = coroutineContext
                        OutputReceiptAccess.copyVerified(appContext, candidate, null) { scope.ensureActive() }
                        val grant = OutputReceiptAccess.persistReadGrant(appContext, uri)
                            ?: throw IOException("无法保留所选文件的读取权限")
                        candidate.copy(grantUri = grant)
                    }
                    if (outputsByFile[owner] !== outputs) return@withLock
                    withContext(NonCancellable) {
                        val updated = outputs.toMutableList().also { it[index] = it[index].copy(receipt = replacement) }
                        outputsByFile[owner] = updated
                        if (persistSession()) {
                            _state.update { it.copy(message = "已重新定位成品，请重试导出或读音替换") }
                        } else if (outputsByFile[owner] === updated) outputsByFile[owner] = outputs
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    _state.update { state -> state.copy(message = if (error is ExternalOutputUnavailable)
                        "所选文件与原导出成品内容不一致或不可读" else error.message ?: "重新定位失败") }
                    _outputRelinkRequest.value = prior
                }
            }
        }
    }

    private fun mergeResults(results: List<ProcessResult>, outputs: List<ProcessOutput>): ProcessResult {
        if (results.isEmpty()) return emptyProcessResult()
        val counts = linkedMapOf<String, Int>()
        val samples = mutableListOf<String>()
        val summaries = mutableListOf<AmbiguousFileSummary>()
        var total = 0
        var pinyin = 0
        var aux = 0
        var ambiguousCount = 0
        var elapsed = 0.0
        val missing = StringBuilder()
        for (r in results) {
            total += r.totalLines
            pinyin += r.pinyinAdded
            aux += r.auxReplaced
            ambiguousCount += r.ambiguousCount
            elapsed += r.elapsedSeconds
            r.counts.forEach { (k, v) -> counts[k] = (counts[k] ?: 0) + v }
            samples.addAll(r.samples.take(60 - samples.size))
            summaries.addAll(r.ambiguousFiles)
            missing.append(r.missingChars)
        }
        val name = if (outputs.size == 1) outputs.first().name else outputs.size.toString() + " 个文件"
        return ProcessResult(
            totalLines = total,
            pinyinAdded = pinyin,
            auxReplaced = aux,
            ambiguousCount = ambiguousCount,
            elapsedSeconds = elapsed,
            ambiguousFiles = summaries,
            outputName = name,
            counts = counts,
            samples = samples,
            missingChars = missing.toString(),
        )
    }

    /**
     * 多音字详情页替换拼音：只改写已处理的输出，不碰原始导入文件。
     * 替换成功后把文件标记为已处理多音字并持久化会话。
     */
    private fun createEditCandidate(owner: String, index: Int, output: ProcessOutput): Pair<File, Long> {
        val nextRevision = Math.addExact(output.revision, 1L)
        if (!sessionOutputDirectory.isDirectory && !sessionOutputDirectory.mkdirs()) throw ProcessingException("无法创建结果目录")
        val candidate = File(sessionOutputDirectory, owner + "-" + index + "-v" + nextRevision + "-" + UUID.randomUUID() + ".bin")
        if (candidate.exists() || File(candidate.path + ".bak").exists() || File(candidate.path + ".new").exists()) {
            throw ProcessingException("新结果文件路径已占用")
        }
        return candidate to nextRevision
    }

    private fun materializeForEdit(owner: String, index: Int, output: ProcessOutput, checkActive: () -> Unit): Pair<File, Long> {
        val (candidate, nextRevision) = createEditCandidate(owner, index, output)
        val temporary = File.createTempFile(owner + "-" + index + "-edit-", ".tmp", sessionOutputDirectory)
        try {
            FileOutputStream(temporary).use { sink ->
                val guarded = SpaceCheckingOutputStream(sink, sessionOutputDirectory)
                if (OutputReceiptAccess.isManagedOutput(sessionOutputDirectory, output)) {
                    OutputReceiptAccess.copyFile(output.file, guarded, checkActive)
                } else {
                    val receipt = output.receipt?.takeIf { it.matches(output.outputId, output.revision) }
                        ?: throw ProcessingException("处理结果不可读")
                    OutputReceiptAccess.copyVerified(appContext, receipt, guarded, checkActive)
                }
                sink.fd.sync()
            }
            checkActive()
            java.nio.file.Files.move(temporary.toPath(), candidate.toPath())
            return candidate to nextRevision
        } finally { runCatching { temporary.delete() } }
    }
    private suspend fun publishOutputEdit(
        owner: String, detailId: String, line: Int, syllableIndex: Int, reading: String,
        previous: ProcessOutput, outputIndex: Int, candidate: File, revision: Long,
    ): Boolean = withContext(Dispatchers.Main.immediate) {
        sessionMutationMutex.withLock {
            val priorOutputs = outputsByFile[owner] ?: return@withLock false
            if (!isTrackedFile(owner) || priorOutputs.getOrNull(outputIndex) !== previous) return@withLock false
            val oldFile = _state.value.files.firstOrNull { it.id == owner } ?: return@withLock false
            val newFile = oldFile.copy(polyphonicHandled = true, hasOutput = true,
                processedAt = if (oldFile.processedAt > 0L) oldFile.processedAt else System.currentTimeMillis(),
                meta = formatSize(oldFile.sizeBytes) + " · 已处理")
            val edited = priorOutputs.toMutableList().also { it[outputIndex] =
                previous.copy(file = candidate, sizeBytes = candidate.length(), revision = revision, receipt = null) }
            val prior = currentSessionSnapshot()
            val overrides = prior.readingOverrides[detailId].orEmpty() + ("$line:$syllableIndex" to reading)
            val next = prior.copy(files = prior.files.map { if (it.id == owner) newFile else it },
                outputsByFile = prior.outputsByFile + (owner to edited),
                readingOverrides = prior.readingOverrides + (detailId to overrides))
            if (!writeSessionSnapshot(next)) return@withLock false
            outputsByFile[owner] = edited
            synchronized(ambiguousReadingOverrides) { ambiguousReadingOverrides[detailId] = LinkedHashMap(overrides) }
            _state.update { state -> state.copy(files = state.files.map { if (it.id == owner) newFile else it },
                readingEditRevision = state.readingEditRevision + 1) }
            withContext(Dispatchers.IO) {
                if (previous.file != candidate && OutputReceiptAccess.isManagedOutput(sessionOutputDirectory, previous)) {
                    runCatching { previous.file.delete() }
                }
            }
            true
        }
    }

    /** Row/page lifetimes do not own writes; each tap enters this ViewModel FIFO immediately. */
    fun enqueueAmbiguousReading(
        fileId: String, line: Int, syllableIndex: Int, reading: String,
        replacementValue: String? = null, expectedValue: String? = null, expectedWord: String? = null,
        toneChange: Boolean = false,
    ) {
        @Suppress("UNUSED_VARIABLE") val capturedExpected = expectedValue
        val owner = parseZipDetailTarget(fileId)?.ownerFileId ?: fileId
        if (sessionRecoveryBlocked || _state.value.processing || line < 1 || syllableIndex < 0 || reading.isBlank() ||
            !isTrackedFile(owner) || outputsByFile[owner].isNullOrEmpty()) {
            _state.update { it.copy(message = if (sessionRecoveryBlocked) "本地记录恢复失败，读音替换已暂停" else "当前状态无法替换读音") }
            return
        }
        readingEditSequence = Math.addExact(readingEditSequence, 1L)
        val token = "$readingEditSequence-${UUID.randomUUID()}"
        val edit = QueuedReadingEdit(token, fileId, line, syllableIndex, reading, toneChange, expectedWord, replacementValue)
        val identity = "${edit.fileId}|${edit.line}:${edit.index}"
        latestReadingEditTokens[identity] = token
        queuedReadingEdits.addLast(edit)
        _state.update { current ->
            val previews = current.readingPreviews.toMutableMap()
            previews[fileId] = previews[fileId].orEmpty() + ("$line:$syllableIndex" to reading)
            current.copy(readingPreviews = previews)
        }
        if (!readingEditQueueRunning) {
            readingEditQueueRunning = true
            viewModelScope.launch { drainReadingEditQueue() }
        }
    }

    private suspend fun drainReadingEditQueue() {
        try {
            while (queuedReadingEdits.isNotEmpty()) {
                val edit = queuedReadingEdits.removeFirst()
                val identity = "${edit.fileId}|${edit.line}:${edit.index}"
                if (latestReadingEditTokens[identity] != edit.token) continue
                try {
                    if (_state.value.processing) throw ProcessingException("词库正在处理中，读音替换尚未执行")
                    val (entry, format) = currentAmbiguousEntry(edit)
                        ?: throw ProcessingException("多音字明细已变化，请重新打开详情后重试")
                    val reading = entry.readings.firstOrNull { it.index == edit.index }
                        ?: throw ProcessingException("原行已没有可替换读音")
                    val selected = edit.reading
                    val expected = expectedReadingValue(entry, reading, format)
                    if (edit.toneChange) {
                        val value = edit.replacementValue?.takeIf { it.isNotBlank() }
                            ?: throw ProcessingException("声调替换目标无效")
                        if (format?.alignFlypy == true || value != neutralTonePinyin(value) || value == expected) {
                            throw ProcessingException("声调替换目标与当前读音不匹配")
                        }
                    } else if (selected != reading.used && selected !in reading.others) {
                        throw ProcessingException("该读音不再是当前明细的有效选项")
                    }
                    val replacement = if (edit.toneChange) requireNotNull(edit.replacementValue)
                        else reading.replacementValues[selected] ?: selected
                    val ok = replaceAmbiguousReading(
                        fileId = edit.fileId, line = edit.line, syllableIndex = edit.index,
                        reading = if (edit.toneChange) replacement else selected,
                        replacementValue = replacement, expectedValue = expected,
                        expectedWord = entry.word, toneChange = edit.toneChange,
                    )
                    if (!ok) _state.update { it.copy(message = "读音替换未保存，已恢复实际读音") }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    _state.update { it.copy(message = error.message ?: "读音替换失败，已恢复实际读音") }
                } finally {
                    _state.update { current ->
                        val previews = current.readingPreviews.toMutableMap()
                        if (latestReadingEditTokens[identity] == edit.token) {
                            latestReadingEditTokens.remove(identity)
                            val entries = previews[edit.fileId].orEmpty() - "${edit.line}:${edit.index}"
                            if (entries.isEmpty()) previews.remove(edit.fileId) else previews[edit.fileId] = entries
                        }
                        current.copy(readingPreviews = previews, readingEditRevision = current.readingEditRevision + 1)
                    }
                }
            }
        } finally {
            readingEditQueueRunning = false
            if (queuedReadingEdits.isNotEmpty() && !sessionRecoveryBlocked) {
                readingEditQueueRunning = true
                viewModelScope.launch { drainReadingEditQueue() }
            }
            scheduleArtifactCleanup()
        }
    }

    private suspend fun currentAmbiguousEntry(edit: QueuedReadingEdit): Pair<AmbiguousEntry, SpecialDictionaryFormat?>? {
        val source = withContext(Dispatchers.Main.immediate) {
            val owner = parseZipDetailTarget(edit.fileId)?.ownerFileId ?: edit.fileId
            val result = resultsByFile[owner] ?: return@withContext null
            val summary = result.ambiguousFiles.firstOrNull { it.fileId == edit.fileId }
            val fallback = if (summary == null) result.ambiguousLines.firstOrNull { it.fileId == edit.fileId && it.line == edit.line } else null
            val overrides = synchronized(ambiguousReadingOverrides) { ambiguousReadingOverrides[edit.fileId]?.toMap().orEmpty() }
            val format = _state.value.files.firstOrNull { it.id == owner }?.specialFormat
            Triple(summary, fallback, overrides to format)
        } ?: return null
        val raw = withContext(Dispatchers.IO) {
            val summary = source.first ?: return@withContext source.second
            val active = coroutineContext
            val word = edit.expectedWord ?: return@withContext null
            AmbiguousDetailReader.findEntry(summary, edit.line, word) { active.ensureActive() }
        } ?: return null
        if (edit.expectedWord != null && raw.word != edit.expectedWord) return null
        val format = source.third.second
        return listOf(raw).withReadingOverrides(source.third.first, alignFlypy = format?.alignFlypy == true).single() to format
    }

    private fun expectedReadingValue(entry: AmbiguousEntry, reading: AmbiguousReading, format: SpecialDictionaryFormat?): String {
        if (format?.alignFlypy == true) return reading.replacementValues[reading.used] ?: reading.used
        reading.replacementValues[reading.used]?.let { return it }
        val token = Regex("""[^\s'’]+""").findAll(entry.pinyin).map { it.value }.elementAtOrNull(reading.index)
            ?: return reading.used
        val separator = format?.auxiliarySeparator ?: _state.value.auxSeparator
        return if (separator.isEmpty()) token else token.substringBefore(separator)
    }

    suspend fun replaceAmbiguousReading(
        fileId: String, line: Int, syllableIndex: Int, reading: String,
        replacementValue: String? = null, expectedValue: String? = null, expectedWord: String? = null,
        toneChange: Boolean = false,
    ): Boolean = withContext(Dispatchers.IO) {
        outputPatchMutex.withLock {
            if (_state.value.processing) return@withLock false
            val zipDetail = parseZipDetailTarget(fileId)
            val owner = zipDetail?.ownerFileId ?: fileId
            val outputs = outputsByFile[owner].orEmpty()
            val prefix = "$owner:0"
            val outputIndex = outputs.indexOfFirst { it.outputId == prefix || it.outputId.startsWith("$prefix-") }
                .takeIf { it >= 0 } ?: 0
            val output = outputs.getOrNull(outputIndex) ?: return@withLock false
            val current = _state.value
            val ownerFile = current.files.firstOrNull { it.id == owner } ?: return@withLock false
            val format = ownerFile.specialFormat
            val summary = zipDetail?.let { resultsByFile[owner]?.ambiguousFiles?.firstOrNull { it.fileId == fileId } }
            if (zipDetail != null && (!ownerFile.name.endsWith(".zip", ignoreCase = true) || outputs.size != 1 || summary == null)) return@withLock false
            if (format != null && (replacementValue == null || expectedValue == null || expectedWord.isNullOrBlank())) return@withLock false
            if (toneChange && (format?.alignFlypy == true || replacementValue.isNullOrBlank() || expectedValue.isNullOrBlank() || expectedWord.isNullOrBlank() ||
                    reading != replacementValue || replacementValue != neutralTonePinyin(replacementValue) || replacementValue == expectedValue)) return@withLock false
            val activeContext = coroutineContext
            fun outputIsCurrent() = isTrackedFile(owner) && outputsByFile[owner]?.getOrNull(outputIndex) === output &&
                (summary == null || resultsByFile[owner]?.ambiguousFiles?.any { it === summary } == true)
            val checkActive: () -> Unit = {
                activeContext.ensureActive()
                if (zipDetail != null && (_state.value.processing || !outputIsCurrent())) throw CancellationException("ZIP 输出已变化")
            }
            val zipPatch: Triple<ZipEntryPatchTarget, String, String>? = if (zipDetail != null) {
                val word = expectedWord?.takeIf { it.isNotBlank() } ?: return@withLock false
                val entry = AmbiguousDetailReader.findEntry(requireNotNull(summary), line, word, checkActive) ?: return@withLock false
                val target = entry.zipTarget ?: run {
                    _state.update { it.copy(message = "该 ZIP 记录缺少安全定位信息，请重新导入处理后再替换") }
                    return@withLock false
                }
                val overrides = synchronized(ambiguousReadingOverrides) { ambiguousReadingOverrides[fileId]?.toMap().orEmpty() }
                val projected = listOf(entry).withReadingOverrides(overrides).single()
                val projectedPinyin = stripAuxiliaryCodesFromPinyin(projected.pinyin, target.auxSeparator)
                val pinyinTokens = Regex("""[^\s'’]+""").findAll(projectedPinyin).map { it.value }.toList()
                val expected = pinyinTokens.getOrNull(syllableIndex)?.takeIf { it.isNotBlank() }
                    ?: return@withLock false
                if (expectedValue != null && expectedValue != expected) return@withLock false
                val replacement = if (toneChange) {
                    val toneEligible = syllableIndex in projected.pinyinTokenIndicesForHanCharacters(projectedPinyin)
                    val neutralCurrent = neutralTonePinyin(expected)
                    val isCurrentToneChange = replacementValue == neutralCurrent && neutralCurrent != expected
                    val isNeutralAlternative = projected.readings.firstOrNull { it.index == syllableIndex }
                        ?.neutralToneAlternatives(expected)
                        ?.any { it.second == reading && it.second == replacementValue } == true
                    if (!toneEligible || (!isCurrentToneChange && !isNeutralAlternative)) return@withLock false
                    requireNotNull(replacementValue)
                } else {
                    val detail = projected.readings.firstOrNull { it.index == syllableIndex } ?: return@withLock false
                    if (reading != detail.used && reading !in detail.others) return@withLock false
                    detail.replacementValues[reading] ?: return@withLock false
                }
                if (replacementValue != null && replacementValue != replacement) return@withLock false
                Triple(target, replacement, expected)
            } else null
            if (zipDetail == null && isDeferredLargeOutput(output)) {
                // For >50 MiB dictionaries, persist readingOverrides without cloning the 50 MiB+ output file.
                val summaryForFile = resultsByFile[owner]?.ambiguousFiles?.firstOrNull { it.fileId == fileId }
                val word = expectedWord?.takeIf { it.isNotBlank() } ?: return@withLock false
                val entry = if (summaryForFile != null) {
                    AmbiguousDetailReader.findEntry(summaryForFile, line, word, checkActive)
                } else {
                    resultsByFile[owner]?.ambiguousLines?.firstOrNull { it.fileId == fileId && it.line == line && it.word == word }
                } ?: return@withLock false
                val overrides = synchronized(ambiguousReadingOverrides) { ambiguousReadingOverrides[fileId]?.toMap().orEmpty() }
                val projected = listOf(entry).withReadingOverrides(overrides, alignFlypy = format?.alignFlypy == true).single()
                if (projected.readings.none { it.index == syllableIndex }) return@withLock false
                val targetValue = replacementValue ?: reading
                if (targetValue.isBlank()) return@withLock false
                return@withLock withContext(NonCancellable + Dispatchers.Main.immediate) {
                    activeContext.ensureActive()
                    if (_state.value.processing || !outputIsCurrent()) false else {
                        sessionMutationMutex.withLock {
                            val priorOutputs = outputsByFile[owner] ?: return@withLock false
                            if (!isTrackedFile(owner) || priorOutputs.getOrNull(outputIndex) !== output) return@withLock false
                            val oldFile = _state.value.files.firstOrNull { it.id == owner } ?: return@withLock false
                            val newFile = oldFile.copy(
                                polyphonicHandled = true,
                                hasOutput = true,
                                processedAt = if (oldFile.processedAt > 0L) oldFile.processedAt else System.currentTimeMillis(),
                                meta = formatSize(oldFile.sizeBytes) + " · 已处理",
                            )
                            val prior = currentSessionSnapshot()
                            val nextOverrides = prior.readingOverrides[fileId].orEmpty() + ("$line:$syllableIndex" to reading)
                            val next = prior.copy(
                                files = prior.files.map { if (it.id == owner) newFile else it },
                                readingOverrides = prior.readingOverrides + (fileId to nextOverrides),
                            )
                            if (!writeSessionSnapshot(next)) return@withLock false
                            synchronized(ambiguousReadingOverrides) { ambiguousReadingOverrides[fileId] = LinkedHashMap(nextOverrides) }
                            _state.update { state ->
                                state.copy(
                                    files = state.files.map { if (it.id == owner) newFile else it },
                                    readingEditRevision = state.readingEditRevision + 1,
                                )
                            }
                            true
                        }
                    }
                }
            }
            val patchManagedOutput = zipDetail == null && OutputReceiptAccess.isManagedOutput(sessionOutputDirectory, output)
            val (candidate, revision) = try {
                if (patchManagedOutput) createEditCandidate(owner, outputIndex, output)
                else materializeForEdit(owner, outputIndex, output, checkActive)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (error is ExternalOutputUnavailable) _outputRelinkRequest.value = error.receipt
                _state.update { it.copy(message = error.message ?: "无法读取处理结果") }
                return@withLock false
            }
            var keepCandidate = false
            val publish: suspend (() -> Unit) -> Boolean = { finish ->
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    activeContext.ensureActive()
                    if (_state.value.processing || !outputIsCurrent()) false else {
                        finish()
                        // Retain the new file before writing the session, not on the cancellable return.
                        // If persistence is uncertain, keep both versions rather than delete either.
                        keepCandidate = true
                        publishOutputEdit(owner, fileId, line, syllableIndex, reading, output, outputIndex, candidate, revision)
                    }
                }
            }
            try {
                if (zipDetail != null) {
                    val spec = requireNotNull(zipPatch)
                    OutputLinePatcher.replaceZipReading(
                        output = candidate, entryNumber = zipDetail.entryNumber, target = spec.first,
                        syllableIndex = syllableIndex, reading = reading, replacementValue = spec.second,
                        expectedValue = spec.third, expectedWord = requireNotNull(expectedWord), toneChange = toneChange, checkActive = checkActive,
                        commitIfCurrent = publish,
                    )
                } else {
                    val patched = OutputLinePatcher.replaceReading(
                        output = candidate, source = output.file.takeIf { patchManagedOutput },
                        line = line, pinyinColumn = format?.codeColumn ?: current.pinyinColumn,
                        wordColumn = format?.wordColumn ?: current.wordColumn, syllableIndex = syllableIndex, reading = reading,
                        auxSeparator = format?.auxiliarySeparator ?: current.auxSeparator, tokenSeparator = format?.pinyinSeparator,
                        alignFlypy = format?.alignFlypy == true, replacementValue = replacementValue, expectedValue = expectedValue,
                        expectedWord = expectedWord, toneChange = toneChange, checkActive = checkActive,
                    )
                    patched && publish { }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _state.update { it.copy(message = error.message ?: "读音替换失败") }
                false
            } finally {
                if (!keepCandidate) runCatching { candidate.delete() }
            }
        }
    }

    suspend fun readAmbiguousPage(fileId: String, offset: Int, limit: Int, query: String): AmbiguousDetailPage {
        val summary = resultsByFile.values.asSequence()
            .flatMap { it.ambiguousFiles.asSequence() }
            .firstOrNull { it.fileId == fileId }
            ?: return AmbiguousDetailPage(emptyList(), null)
        return withContext(Dispatchers.IO) {
            val activeContext = coroutineContext
            val page = AmbiguousDetailReader.readPage(summary, offset, limit, query) { activeContext.ensureActive() }
            val overrides = synchronized(ambiguousReadingOverrides) { ambiguousReadingOverrides[fileId]?.toMap().orEmpty() }
            if (overrides.isEmpty()) return@withContext page
            val format = _state.value.files.firstOrNull { it.id == fileId }?.specialFormat
            page.copy(entries = page.entries.withReadingOverrides(overrides, alignFlypy = format?.alignFlypy == true))
        }
    }

    fun openLibraryFile(id: String) {
        if (_state.value.files.none { it.id == id }) return
        _state.update {
            it.copy(
                selectedTab = 1,
                currentFileId = id,
                selectionMode = false,
                selectedFileIds = emptySet(),
                libraryFocusId = id,
                libraryFocusRequest = it.libraryFocusRequest + 1,
            )
        }
    }

    fun clearLibraryFocus() = _state.update { it.copy(libraryFocusId = null) }

    private fun detectSpecialFormat(
        fileName: String,
        file: File,
        formats: List<SpecialDictionaryFormat>,
        encoding: InputEncoding,
    ): SpecialDictionaryFormat? {
        if (fileName.endsWith(".zip", ignoreCase = true) || formats.isEmpty()) return null
        val headerName = readRimeHeaderName(file, encoding) ?: return null
        val matches = formats.filter { format ->
            fileName.contains(format.fileNameMatch.trim(), ignoreCase = true) &&
                headerName.equals(format.headerName.trim(), ignoreCase = true)
        }
        if (matches.size > 1) throw IllegalArgumentException("多个特殊格式同时匹配，请调整文件名关键字或头部名")
        return matches.singleOrNull()
    }

    private fun readRimeHeaderName(file: File, encoding: InputEncoding): String? {
        var consumed = 0
        var inHeader = false
        file.bufferedReader(Charset.forName(encoding.engineValue)).use { reader ->
            while (consumed < MAX_RIME_HEADER_SCAN_CHARS) {
                val remaining = MAX_RIME_HEADER_SCAN_CHARS - consumed
                if (remaining <= 1) break
                val line = readBoundedLine(reader, minOf(MAX_RIME_HEADER_LINE_CHARS, remaining - 1)) ?: break
                consumed += line.length + 1
                val normalized = line.removePrefix("\uFEFF").trim()
                if (!inHeader) { if (normalized == "---") inHeader = true; continue }
                if (normalized == "..." || normalized.startsWith("... #")) break
                val match = RIME_HEADER_NAME_REGEX.find(line) ?: continue
                return match.groupValues[1].trim().removeSurrounding("\"").removeSurrounding("'")
            }
        }
        return null
    }

    /** Read no more than maxChars from one line; an overlong header is not used for format detection. */
    private fun readBoundedLine(reader: BufferedReader, maxChars: Int): String? {
        val line = StringBuilder(minOf(128, maxChars))
        while (true) {
            val next = reader.read()
            if (next < 0) return if (line.isEmpty()) null else line.toString()
            if (next == '\n'.code) return line.toString()
            if (next == '\r'.code) {
                reader.mark(1)
                if (reader.read() != '\n'.code) reader.reset()
                return line.toString()
            }
            if (line.length >= maxChars) return null
            line.append(next.toChar())
        }
    }

    private fun queryModified(resolver: ContentResolver, uri: Uri): Long {
        val projection = arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        return runCatching {
            resolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
            }
        }.getOrNull() ?: System.currentTimeMillis()
    }

    private fun queryName(resolver: ContentResolver, uri: Uri): String {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) cursor.getString(index)?.let { return it }
            }
        }
        return uri.lastPathSegment ?: "未命名词库"
    }

    private fun formatSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0)
        return String.format("%.1f MB", bytes / (1024.0 * 1024.0))
    }
}
