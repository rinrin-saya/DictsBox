package box.dicts.app.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.Reader
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import java.util.ArrayDeque
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext

class ProcessingException(message: String, cause: Throwable? = null) : Exception(message, cause)

private class SerializedSpaceCheckingOutputStream(
    delegate: OutputStream,
    directory: File,
    private val lock: Any,
) : OutputStream() {
    private val checked = SpaceCheckingOutputStream(delegate, directory)
    override fun write(value: Int) = synchronized(lock) { checked.write(value) }
    override fun write(buffer: ByteArray, offset: Int, length: Int) = synchronized(lock) {
        checked.write(buffer, offset, length)
    }
    override fun flush() = synchronized(lock) { checked.flush() }
    override fun close() = synchronized(lock) { checked.close() }
}

private const val MAX_LINE_BYTES = 256 * 1024
private const val MAX_ZIP_ENTRY_BYTES = 256L * 1024L * 1024L
private const val MAX_ZIP_TOTAL_BYTES = 512L * 1024L * 1024L
private const val MAX_ZIP_ENTRIES = 10_000
private const val POLYPHONIC_BATCH = 256
private const val MAX_DETAIL_BATCH_UTF16_BYTES = 512L * 1024L
private const val READ_BUFFER_CHARS = 64 * 1024
private const val PROGRESS_INTERVAL_NS = 80_000_000L
private const val MAX_ROW_WORKERS = 4
private const val ROW_CHUNK_MAX_LINES = 1024
private const val ROW_CHUNK_MAX_UTF16_BYTES = 512L * 1024L
private const val ADAPTIVE_WINDOW_CHUNKS = 4
// Bound JNI result/detail retention separately from the larger scheduling chunk.
private const val NATIVE_BATCH_MAX_LINES = 32
private const val NATIVE_BATCH_MAX_UTF16_BYTES = 32L * 1024L

private class CountingInputStream(input: InputStream) : FilterInputStream(input) {
    var count: Long = 0L
        private set

    override fun read(): Int {
        val value = super.read()
        if (value >= 0) count++
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = super.read(buffer, offset, length)
        if (read > 0) count += read
        return read
    }
}

private class LineBudgetInputStream(input: InputStream, private val checkActive: () -> Unit) : FilterInputStream(input) {
    private var lineBytes = 0
    private var bytesSinceCheck = 0
    override fun read(): Int = super.read().also { if (it >= 0) account(byteArrayOf(it.toByte())) }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = super.read(buffer, offset, length).also { if (it > 0) account(buffer, offset, it) }
    private fun account(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size) {
        for (i in offset until offset + count) {
            val value = bytes[i].toInt() and 0xff
            if (value == 10 || value == 13) lineBytes = 0 else {
                lineBytes++
                if (lineBytes > MAX_LINE_BYTES) throw ProcessingException("单行超过 " + (MAX_LINE_BYTES / 1024) + " KiB 字节预算，未截断输入")
            }
            if (++bytesSinceCheck >= 4096) { checkActive(); bytesSinceCheck = 0 }
        }
    }
}

private class ZipBudgetInputStream(input: InputStream, private val entryName: String, private val budget: ZipDecompressionBudget, private val checkActive: () -> Unit) : FilterInputStream(input) {
    override fun read(): Int = super.read().also { if (it >= 0) account(1) }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = super.read(buffer, offset, length).also { if (it > 0) account(it) }
    private fun account(bytes: Int) { checkActive(); budget.add(bytes, entryName) }
}

private class ZipDecompressionBudget {
    var totalBytes: Long = 0L
        private set
    private var entryBytes: Long = 0L
    fun startEntry() { entryBytes = 0L }
    fun add(bytes: Int, entryName: String) {
        entryBytes += bytes
        totalBytes += bytes
        if (entryBytes > MAX_ZIP_ENTRY_BYTES) throw ProcessingException("ZIP 条目 " + entryName + " 解压超过 256 MiB 预算")
        if (totalBytes > MAX_ZIP_TOTAL_BYTES) throw ProcessingException("ZIP 总解压量超过 512 MiB 预算")
    }
}

internal class BufferedLineReader(
    private val reader: Reader,
    private val checkActive: () -> Unit,
    bufferSize: Int = READ_BUFFER_CHARS,
    private val maxLineChars: Int = MAX_LINE_BYTES,
) {
    private val buffer = CharArray(bufferSize)
    private var position = 0
    private var limit = 0

    fun forEachLine(onLine: (String, String) -> Unit) {
        val line = StringBuilder(128)
        var charsSinceCheck = 0
        var pendingCarriageReturn = false

        fun emit(delimiter: String) {
            onLine(line.toString(), delimiter)
            line.setLength(0)
        }

        while (true) {
            if (position >= limit) {
                checkActive()
                limit = reader.read(buffer)
                position = 0
                if (limit <= 0) {
                    if (pendingCarriageReturn) emit("\r")
                    else if (line.isNotEmpty()) emit("")
                    return
                }
            }

            if (pendingCarriageReturn) {
                pendingCarriageReturn = false
                if (buffer[position] == '\n') {
                    position++
                    if (++charsSinceCheck >= 4096) { checkActive(); charsSinceCheck = 0 }
                    emit("\r\n")
                } else {
                    emit("\r")
                }
                continue
            }

            val start = position
            while (position < limit && buffer[position] != '\r' && buffer[position] != '\n') {
                position++
                if (++charsSinceCheck >= 4096) { checkActive(); charsSinceCheck = 0 }
            }
            val segmentLength = position - start
            if (segmentLength > 0) {
                if (line.length + segmentLength > maxLineChars) {
                    throw ProcessingException("单行超过 " + (MAX_LINE_BYTES / 1024) + " KiB 字符预算，未截断输入")
                }
                line.append(buffer, start, segmentLength)
            }
            if (position >= limit) continue

            val delimiter = buffer[position++]
            if (++charsSinceCheck >= 4096) { checkActive(); charsSinceCheck = 0 }
            if (delimiter == '\n') {
                emit("\n")
            } else if (position < limit) {
                if (buffer[position] == '\n') {
                    position++
                    if (++charsSinceCheck >= 4096) { checkActive(); charsSinceCheck = 0 }
                    emit("\r\n")
                } else {
                    emit("\r")
                }
            } else {
                pendingCarriageReturn = true
            }
        }
    }

    fun close() = reader.close()
}

/**
 * Android lifecycle/I/O facade for the C++ body engine. Files remain serialized; bounded
 * native worker sessions convert rows. Kotlin handles only the one-time header prelude,
 * ordered reduction, streaming I/O and publication/cleanup, never a body fallback.
 */
class KotlinProcessingEngine(context: Context) : ProcessingEngine {
    private val appContext = context.applicationContext
    private val auxTables by lazy { AuxTables(appContext) }
    private val mutex = Mutex()
    private val dispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dict-kotlin").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val closed = AtomicBoolean(false)
    private val workerThreadNumber = AtomicInteger()
    private val rowWorkerPool = Executors.newFixedThreadPool(MAX_ROW_WORKERS) { runnable ->
        Thread(runnable, "dict-kotlin-row-" + workerThreadNumber.incrementAndGet()).apply { isDaemon = true }
    }
    /** Serializes free-space checks and writes across bounded intermediate block files/output. */
    private val rowOutputLock = Any()
    private var pinyin: KotlinPinyin? = null

    override suspend fun process(file: InputFile, options: ProcessOptions, onProgress: (Float) -> Unit): ProcessOutcome {
        if (file.name.endsWith(".tsv", ignoreCase = true)) throw ProcessingException("暂不支持 TSV 文件")
        validateOptions(options)
        var completedOutcome: ProcessOutcome? = null
        try {
            return withContext(dispatcher) {
                mutex.withLock {
                    if (closed.get()) throw ProcessingException("处理引擎已关闭")
                    val started = System.nanoTime()
                    val activeContext = coroutineContext
                    val checkActive: () -> Unit = {
                        activeContext.ensureActive()
                        if (closed.get()) throw CancellationException("处理引擎已关闭")
                    }
                    try {
                        checkActive()
                        // Native checks observe thread interruption, not coroutine state.
                        // Record ownership inside this boundary: cancellation while returning
                        // must still clean up files from a just-completed native operation.
                        runInterruptible {
                            val preparationStarted = System.nanoTime()
                            val activePinyin = ensureLoaded(checkActive)
                            checkActive()
                            // One immutable table snapshot for the whole input, including every ZIP entry.
                            val auxiliaryTable = if (options.mode == ProcessMode.PINYIN_ONLY || options.mode == ProcessMode.AUX_STRIP) {
                                emptyMap()
                            } else auxTables.snapshotMap(options.auxType, options.customAuxFingerprint, checkActive)
                            val preparationMillis = (System.nanoTime() - preparationStarted) / 1_000_000.0
                            Log.i("DictsBoxTiming", "stage=initializationAndAuxSnapshot elapsedMs=" + preparationMillis)
                            val outcome = if (file.name.endsWith(".zip", ignoreCase = true)) {
                                processZip(activePinyin, file, options, auxiliaryTable, started, onProgress, checkActive)
                            } else processText(activePinyin, file, options, auxiliaryTable, started, onProgress, checkActive)
                            completedOutcome = outcome
                            outcome
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: ProcessingException) {
                        throw e
                    } catch (e: OutOfMemoryError) {
                        throw ProcessingException("处理该词库时内存不足，请尝试关闭其他应用后重试", e)
                    } catch (e: LinkageError) {
                        throw ProcessingException("C++ 词库引擎不可用，未回退到 Kotlin，请重新安装完整应用", e)
                    } catch (e: Exception) {
                        throw ProcessingException(e.message ?: "处理失败", e)
                    }
                }
            }
        } catch (error: Throwable) {
            // A cancelled dispatcher return must not leak a result produced just before cancellation.
            completedOutcome?.let { outcome ->
                outcome.outputs.forEach { output -> runCatching { output.file.delete() } }
                outcome.result.ambiguousFiles.forEach { summary ->
                    runCatching { File(summary.dataPath).delete() }
                    runCatching { File(summary.indexPath).delete() }
                }
            }
            throw error
        }
    }

    suspend fun detectSpecialFormatColumns(example: String, pinyinSeparator: String, auxiliarySeparator: String,
        alignFlypy: Boolean): Pair<Int, Int>? = withContext(dispatcher) {
        mutex.withLock {
            coroutineContext.ensureActive()
            if (closed.get()) throw ProcessingException("处理引擎已关闭")
            val activeContext = coroutineContext
            val result = KotlinDictionarySession.detectColumns(example, pinyinSeparator, auxiliarySeparator, alignFlypy, ensureLoaded { activeContext.ensureActive() })
            coroutineContext.ensureActive()
            result
        }
    }

    suspend fun prewarm() = withContext(dispatcher) {
        mutex.withLock {
            coroutineContext.ensureActive()
            val activeContext = coroutineContext
            if (!closed.get()) runInterruptible {
                NativePinyinBridge(appContext.assets).prewarm()
                activeContext.ensureActive()
            }
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Graceful shutdown keeps queued wrappers runnable so every cancellation latch is released.
        rowWorkerPool.shutdown()
        dispatcher.dispatch(EmptyCoroutineContext) {
            try { pinyin = null } finally { dispatcher.close() }
        }
    }

    private fun ensureLoaded(checkActive: () -> Unit = {}): KotlinPinyin {
        checkActive()
        pinyin?.let { return it }
        // The header/column-detection oracle stays lazy: normal body processing must
        // not build a second Kotlin phrase trie alongside the native shared tables.
        return KotlinPinyin(appContext).also { candidate ->
            checkActive()
            pinyin = candidate
        }
    }

    private fun validateOptions(options: ProcessOptions) {
        if (options.wordColumn !in 1..128 || options.pinyinColumn !in 1..128 || options.wordColumn == options.pinyinColumn) {
            throw ProcessingException("列号必须是不同的 1–128 正整数")
        }
        if (options.specialFormat?.isValid() == false) throw ProcessingException("特殊词库格式配置无效")
        if (options.auxSeparator.isEmpty() || options.auxSeparator.length > 16 ||
            options.auxSeparator.any { it.isWhitespace() || it in "'’‘" || it.isLetterOrDigit() || it in '\u0300'..'\u036f' }) {
            throw ProcessingException("辅助码分隔符请使用非字母数字、非空白、非撇号符号")
        }
        if (options.weight < 0) throw ProcessingException("补充权重不能为负数")
    }

    private fun processText(
        pinyin: KotlinPinyin,
        file: InputFile,
        options: ProcessOptions,
        auxiliaryTable: Map<String, String>,
        started: Long,
        onProgress: (Float) -> Unit,
        checkActive: () -> Unit,
    ): ProcessOutcome {
        checkActive()
        val outputFile = newOutputFile(".txt")
        var source: CountingInputStream? = null
        var detailWriter: AmbiguousDetailWriter? = null
        var success = false
        try {
            val writer = AmbiguousDetailWriter(ProcessingArtifactCache(appContext).details)
            detailWriter = writer
            val timings = ProcessingTimings()
            val totalBytes = file.file.length().coerceAtLeast(1L)
            val activeSource = CountingInputStream(FileInputStream(file.file).buffered(READ_BUFFER_CHARS))
            source = activeSource
            val lineInput = activeSource
            var lastProgressAt = 0L
            var lineProgressFraction = 0f
            fun reportProgress(fraction: Float = lineProgressFraction, force: Boolean = false) {
                lineProgressFraction = fraction.coerceIn(lineProgressFraction, 0.99f)
                val now = System.nanoTime()
                if (!force && now - lastProgressAt < PROGRESS_INTERVAL_NS) return
                lastProgressAt = now
                onProgress(lineProgressFraction)
            }
            onProgress(0f)
            val out = BufferedOutputStream(
                SpaceCheckingOutputStream(FileOutputStream(outputFile), outputFile.parentFile!!),
                READ_BUFFER_CHARS,
            )
            try {
                val report = processLines(
                    pinyin, lineInput, options, out, checkActive, closeInput = true,
                    fileName = file.name, fileId = file.id,
                    fileModifiedAt = file.file.lastModified(), detailWriter = writer, timings = timings, auxiliaryTable = auxiliaryTable,
                    sourceByteTotal = totalBytes,
                    sourceBytesRead = { activeSource.count },
                ) { fraction -> reportProgress(fraction) }
                val flushStarted = System.nanoTime()
                out.flush()
                out.close()
                writer.close()
                timings.finalFlush += System.nanoTime() - flushStarted
                reportProgress(force = true)
                val elapsed = (System.nanoTime() - started) / 1_000_000_000.0
                timings.log("text", elapsed * 1000.0)
                val result = buildResult(file.name, report, elapsed, writer.summaries())
                checkActive()
                val outcome = ProcessOutcome(result, listOf(ProcessOutput(file.name, outputFile, outputFile.length(), result)))
                onProgress(1f)
                success = true
                return outcome
            } finally {
                runCatching { out.close() }
            }
        } finally {
            runCatching { source?.close() }
            runCatching { detailWriter?.close() }
            if (!success) {
                runCatching { outputFile.delete() }
                runCatching { detailWriter?.deleteFiles() }
            }
        }
    }

    private fun processZip(
        pinyin: KotlinPinyin,
        file: InputFile,
        options: ProcessOptions,
        auxiliaryTable: Map<String, String>,
        started: Long,
        onProgress: (Float) -> Unit,
        checkActive: () -> Unit,
    ): ProcessOutcome {
        checkActive()
        val outputFile = newOutputFile(".zip")
        var detailWriter: AmbiguousDetailWriter? = null
        var source: CountingInputStream? = null
        var success = false
        try {
            val writer = AmbiguousDetailWriter(ProcessingArtifactCache(appContext).details)
            detailWriter = writer
            val timings = ProcessingTimings()
            val totalBytes = file.file.length().coerceAtLeast(1L)
            val activeSource = CountingInputStream(FileInputStream(file.file).buffered(READ_BUFFER_CHARS))
            source = activeSource
            var zipIn: ZipInputStream? = null
            var out: BufferedOutputStream? = null
            var zipOut: ZipOutputStream? = null
            var entries = 0
            val zipBudget = ZipDecompressionBudget()
            var lastProgressAt = 0L
            fun reportProgress(force: Boolean = false) {
                val now = System.nanoTime()
                if (!force && now - lastProgressAt < PROGRESS_INTERVAL_NS) return
                lastProgressAt = now
                onProgress((activeSource.count.toFloat() / totalBytes).coerceIn(0f, 0.99f))
            }
            onProgress(0f)
            var totalLines = 0
            var pinyinAdded = 0
            var auxReplaced = 0
            var ambiguous = 0
            val counts = linkedMapOf<String, Int>()
            val missing = StringBuilder()
            try {
                val activeZipIn = ZipInputStream(activeSource, Charsets.UTF_8).also { zipIn = it }
                val activeOut = BufferedOutputStream(
                    SpaceCheckingOutputStream(FileOutputStream(outputFile), outputFile.parentFile!!),
                    READ_BUFFER_CHARS,
                ).also { out = it }
                val activeZipOut = ZipOutputStream(activeOut, Charsets.UTF_8).also { zipOut = it }
                while (true) {
                    checkActive()
                    val entry = activeZipIn.nextEntry ?: break
                    entries++
                    if (entries > MAX_ZIP_ENTRIES) throw ProcessingException("ZIP 条目数超过 10000 预算")
                    val name = entry.name
                    if (name.isBlank() || name.startsWith('/') || name.contains('\\') ||
                        name.split('/').any { it == ".." } || Regex("^[A-Za-z]:").containsMatchIn(name)) {
                        throw ProcessingException("ZIP 条目路径不安全，已停止处理")
                    }
                    if (entry.size > MAX_ZIP_ENTRY_BYTES) throw ProcessingException("ZIP 条目 $name 解压超过 256 MiB 预算")
                    zipBudget.startEntry()
                    val boundedEntry = ZipBudgetInputStream(activeZipIn, name, zipBudget, checkActive)
                    if (entry.isDirectory) {
                        val discard = ByteArray(READ_BUFFER_CHARS)
                        while (true) { checkActive(); val read = boundedEntry.read(discard); if (read < 0) break }
                        activeZipIn.closeEntry()
                        activeZipOut.putNextEntry(ZipEntry(name))
                        activeZipOut.closeEntry()
                        continue
                    }
                    val isDictionary = name.endsWith(".yaml", true) || name.endsWith(".yml", true) ||
                        name.endsWith(".txt", true)
                    if (!isDictionary) {
                        activeZipOut.putNextEntry(ZipEntry(name))
                        copyStream(boundedEntry, activeZipOut, checkActive)
                        activeZipOut.closeEntry()
                        activeZipIn.closeEntry()
                        reportProgress(force = true)
                        continue
                    }
                    // Decompress one dictionary entry under the existing ZIP budget before parallel row reads.
                    val entryStartBytes = activeSource.count
                    val stagedEntry = newOutputFile(".txt")
                    var stagingFailure: Throwable? = null
                    try {
                        BufferedOutputStream(
                            SpaceCheckingOutputStream(FileOutputStream(stagedEntry), stagedEntry.parentFile!!),
                            READ_BUFFER_CHARS,
                        ).use { stagedOutput ->
                            copyStream(boundedEntry, stagedOutput, checkActive) {
                                val now = System.nanoTime()
                                if (now - lastProgressAt >= PROGRESS_INTERVAL_NS) {
                                    lastProgressAt = now
                                    val stagedCompressed = (activeSource.count - entryStartBytes).coerceAtLeast(0L)
                                    val effectiveBytes = entryStartBytes + (stagedCompressed * 0.12f).toLong()
                                    onProgress((effectiveBytes.toFloat() / totalBytes).coerceIn(0f, 0.99f))
                                }
                            }
                        }
                        activeZipIn.closeEntry()
                        val entrySpanBytes = (activeSource.count - entryStartBytes).coerceAtLeast(0L)
                        val stagedTotalBytes = stagedEntry.length().coerceAtLeast(1L)
                        activeZipOut.putNextEntry(ZipEntry(name))
                        val report = FileInputStream(stagedEntry).use { stagedInput ->
                            val countedStaged = CountingInputStream(stagedInput.buffered(READ_BUFFER_CHARS))
                            processLines(
                                pinyin, countedStaged, options, activeZipOut, checkActive, closeInput = true,
                                fileName = file.name + " / " + name, fileId = file.id + "/" + entries,
                                fileModifiedAt = file.file.lastModified(), detailWriter = writer, timings = timings, auxiliaryTable = auxiliaryTable, zipEntryName = name,
                                sourceByteTotal = stagedTotalBytes,
                                sourceBytesRead = { countedStaged.count },
                            ) { entryFraction ->
                                val now = System.nanoTime()
                                if (now - lastProgressAt >= PROGRESS_INTERVAL_NS) {
                                    lastProgressAt = now
                                    val weightedEntry = (0.12f + 0.88f * entryFraction.coerceIn(0f, 1f)).coerceIn(0f, 1f)
                                    val effectiveBytes = entryStartBytes + (entrySpanBytes.toDouble() * weightedEntry).toLong()
                                    onProgress((effectiveBytes.toFloat() / totalBytes).coerceIn(0f, 0.99f))
                                }
                            }
                        }
                        activeZipOut.closeEntry()
                        totalLines = Math.addExact(totalLines, report.optInt("no", 0))
                        pinyinAdded = Math.addExact(pinyinAdded, report.optInt("pyAdded", 0))
                        auxReplaced = Math.addExact(auxReplaced, report.optInt("auxAdded", 0))
                        ambiguous = Math.addExact(ambiguous, countPolyphonic(report))
                        mergeCounts(report, counts)
                        val miss = report.optJSONArray("missing")
                        if (miss != null) for (i in 0 until miss.length()) missing.append(miss.optString(i))
                    } catch (error: Throwable) {
                        stagingFailure = error
                        throw error
                    } finally {
                        val cleanupFailure: Throwable? = try {
                            if (stagedEntry.exists() && !stagedEntry.delete()) java.io.IOException("无法清理 ZIP 条目暂存文件") else null
                        } catch (error: Throwable) {
                            error
                        }
                        cleanupFailure?.let { cleanupError ->
                            val priorFailure = stagingFailure
                            if (priorFailure != null) priorFailure.addSuppressed(cleanupError) else throw cleanupError
                        }
                    }
                }
                if (entries == 0) throw ProcessingException("ZIP 中没有可读取的条目")
                val flushStarted = System.nanoTime()
                activeZipOut.finish()
                activeOut.flush()
                activeZipOut.close()
                writer.close()
                timings.finalFlush += System.nanoTime() - flushStarted
            } finally {
                runCatching { zipOut?.close() }
                runCatching { out?.close() }
                runCatching { zipIn?.close() }
            }
            checkActive()
            val elapsed = (System.nanoTime() - started) / 1_000_000_000.0
            timings.log("zip", elapsed * 1000.0)
            val summaries = writer.summaries()
            val result = ProcessResult(
                totalLines = totalLines,
                pinyinAdded = pinyinAdded,
                auxReplaced = auxReplaced,
                ambiguousCount = ambiguous,

                elapsedSeconds = elapsed,
                outputName = file.name,
                counts = counts,
                samples = emptyList(),
                missingChars = missing.toString(),
                ambiguousFiles = summaries,
            )
            val outcome = ProcessOutcome(result, listOf(ProcessOutput(file.name, outputFile, outputFile.length(), result)))
            onProgress(1f)
            success = true
            return outcome
        } finally {
            runCatching { source?.close() }
            runCatching { detailWriter?.close() }
            if (!success) {
                runCatching { outputFile.delete() }
                runCatching { detailWriter?.deleteFiles() }
            }
        }
    }

    private data class ChunkLine(val raw: String, val delimiter: String, val sourceLine: Int, val inputUnits: Long)

    private data class ChunkTimings(
        val nativeConvert: Long,
        val bodyWrite: Long,
        val detailBridge: Long,
        val detailWrite: Long,
        val reportEvents: Long,
    )

    /** Worker stage sums overlap; coordinator timers and total wall time are separate. */
    private class ProcessingTimings {
        var chunks = 0
        var nativePlanInit = 0L
        var nativeConvert = 0L
        var bodyWrite = 0L
        var detailBridge = 0L
        var detailWrite = 0L
        var reportEvents = 0L
        var await = 0L
        var outputCopy = 0L
        var detailPersist = 0L
        var reportReduction = 0L
        var finalFlush = 0L

        fun add(chunk: ChunkTimings) {
            chunks++
            nativeConvert += chunk.nativeConvert
            bodyWrite += chunk.bodyWrite
            detailBridge += chunk.detailBridge
            detailWrite += chunk.detailWrite
            reportEvents += chunk.reportEvents
        }

        fun log(kind: String, totalMs: Double) {
            fun ms(nanos: Long) = nanos / 1_000_000.0
            // Do not write dictionary filenames or contents into performance logs.
            val message = buildString {
                append("kind=").append(kind)
                append(" totalMs=").append(totalMs)
                append(" chunks=").append(chunks)
                append(" workerStagesAreSummed=true")
                append(" nativePlanInitMs=").append(ms(nativePlanInit))
                append(" nativeConvertMs=").append(ms(nativeConvert))
                append(" bodyWriteAndCloseMs=").append(ms(bodyWrite))
                append(" detailBridgeMs=").append(ms(detailBridge))
                append(" detailWriteAndCloseMs=").append(ms(detailWrite))
                append(" reportEventsMs=").append(ms(reportEvents))
                append(" awaitMs=").append(ms(await))
                append(" orderedOutputCopyMs=").append(ms(outputCopy))
                append(" orderedDetailPersistMs=").append(ms(detailPersist))
                append(" reportReductionMs=").append(ms(reportReduction))
                append(" finalFlushMs=").append(ms(finalFlush))
            }
            Log.i("DictsBoxTiming", message)
        }
    }

    private data class ProcessedChunk(
        val outputFile: File,
        val report: JSONObject,
        val detailFile: File,
        val events: List<KotlinSessionEvent>,
        val outputLineCount: Int,
        val inputUnits: Long,
        val submittedAtNanos: Long,
        val completedAtNanos: Long,
        val timings: ChunkTimings,
    )

    private class ChunkTask(
        val slot: Int,
        val future: FutureTask<ProcessedChunk>,
        val exited: CountDownLatch,
        val cancelled: AtomicBoolean,
        val outputFile: AtomicReference<File?>,
        val detailFile: AtomicReference<File?>,
    )

    /** Slow, hysteretic 1..4 controller; promotion requires two consecutive gain windows. */
    private class AdaptiveWorkerLimit {
        var limit: Int = 2
            private set
        private var chunks = 0
        private var units = 0L
        private var windowStart = Long.MAX_VALUE
        private var windowEnd = 0L
        private var candidate: Int? = null
        private var candidateWindows = 0
        private var candidateWins = 0
        private var candidateRateTotal = 0.0
        private var baselineRate = 0.0
        private var cooldownWindows = 0

        fun observe(chunk: ProcessedChunk): Int {
            chunks++
            units += chunk.inputUnits
            windowStart = minOf(windowStart, chunk.submittedAtNanos)
            windowEnd = maxOf(windowEnd, chunk.completedAtNanos)
            if (chunks < ADAPTIVE_WINDOW_CHUNKS) return limit
            val elapsed = (windowEnd - windowStart).coerceAtLeast(1L)
            val rate = units.toDouble() / elapsed.toDouble()
            chunks = 0; units = 0L; windowStart = Long.MAX_VALUE; windowEnd = 0L
            val trying = candidate
            if (trying != null) {
                candidateWindows++
                candidateRateTotal += rate
                if (rate >= baselineRate * 1.05) candidateWins++
                if (candidateWindows >= 2) {
                    if (candidateWins == 2) {
                        baselineRate = candidateRateTotal / candidateWindows
                    } else {
                        limit = trying - 1
                        baselineRate = rate
                        cooldownWindows = 2
                    }
                    candidate = null
                    candidateWindows = 0
                    candidateWins = 0
                    candidateRateTotal = 0.0
                }
            } else if (cooldownWindows > 0) {
                cooldownWindows--
                baselineRate = rate
            } else {
                baselineRate = rate
                if (limit < MAX_ROW_WORKERS) {
                    candidate = limit + 1
                    limit++
                    candidateWindows = 0
                    candidateWins = 0
                    candidateRateTotal = 0.0
                }
            }
            return limit
        }
    }

    /** Ordered reducer keeps samples/missing characters and deferred special diagnostics source-stable. */
    private class OrderedReportAccumulator {
        private var no = 0
        private var coded = 0
        private var pyAdded = 0
        private var pyReplaced = 0
        private var auxAdded = 0
        private var auxStripped = 0
        private var polyphonic = 0
        private var phase = "start"
        private var autoPhase: String? = null
        private var specialPhase: String? = null
        private val counts = linkedMapOf<String, Int>()
        private val samples = ArrayList<String>(60)
        private val missing = linkedSetOf<String>()
        private val polyphonicSamples = ArrayList<String>()
        private val polyphonicDetails = JSONArray()

        private fun addCount(reason: String) { counts[reason] = (counts[reason] ?: 0) + 1 }
        private fun addSample(value: String) { if (samples.size < 60) samples.add(value) }

        fun add(report: JSONObject, events: List<KotlinSessionEvent>, deferredSpecial: Boolean) {
            no = maxOf(no, report.optInt("no", 0))
            coded += report.optInt("coded", 0)
            pyAdded += report.optInt("pyAdded", 0)
            pyReplaced += report.optInt("pyReplaced", 0)
            auxAdded += report.optInt("auxAdded", 0)
            auxStripped += report.optInt("auxStripped", 0)
            polyphonic += report.optInt("polyphonic", 0)
            if (report.optString("phase", phase) == "body") phase = "body"
            if (report.has("autoPhase")) autoPhase = report.optString("autoPhase")
            if (report.has("specialPhase")) specialPhase = report.optString("specialPhase")

            if (deferredSpecial) {
                for (event in events) when (event) {
                    is KotlinSessionCountEvent -> addCount(event.reason)
                    is KotlinSessionSampleEvent -> addSample(event.sample)
                    is KotlinSessionMissingEvent -> missing.add(event.character)
                    is KotlinSessionSpecialFailureEvent -> {
                        val reason = if (event.missingSensitive && missing.isNotEmpty()) "缺辅助码" else "未识别读音"
                        addCount(reason)
                        addSample("第 " + event.line + " 行 " + reason + "：" + event.raw.take(180))
                    }
                }
            } else {
                val sourceCounts = report.optJSONObject("counts")
                if (sourceCounts != null) {
                    val keys = sourceCounts.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        counts[key] = (counts[key] ?: 0) + sourceCounts.optInt(key, 0)
                    }
                }
                val sourceSamples = report.optJSONArray("samples")
                if (sourceSamples != null) for (index in 0 until sourceSamples.length()) addSample(sourceSamples.optString(index))
                val sourceMissing = report.optJSONArray("missing")
                if (sourceMissing != null) for (index in 0 until sourceMissing.length()) missing.add(sourceMissing.optString(index))
            }
            val sourcePolyphonicSamples = report.optJSONArray("polyphonicSamples")
            if (sourcePolyphonicSamples != null) for (index in 0 until sourcePolyphonicSamples.length()) {
                polyphonicSamples.add(sourcePolyphonicSamples.optString(index))
            }
            val sourceDetails = report.optJSONArray("polyphonicDetails")
            if (sourceDetails != null) for (index in 0 until sourceDetails.length()) {
                polyphonicDetails.put(sourceDetails.opt(index))
            }
        }

        fun toJson(): JSONObject = JSONObject()
            .put("no", no).put("coded", coded).put("counts", JSONObject(counts))
            .put("samples", JSONArray(samples)).put("missing", JSONArray(missing.toList()))
            .put("pyAdded", pyAdded).put("auxAdded", auxAdded).put("auxStripped", auxStripped)
            .put("polyphonic", polyphonic).put("polyphonicSamples", JSONArray(polyphonicSamples))
            .put("polyphonicDetails", polyphonicDetails).put("phase", phase).also {
                autoPhase?.let { value -> it.put("autoPhase", value) }
                specialPhase?.let { value -> it.put("specialPhase", value) }
                if (pyReplaced != 0) it.put("pyReplaced", pyReplaced)
            }
    }

    private fun processLines(
        pinyin: KotlinPinyin,
        input: InputStream,
        options: ProcessOptions,
        output: OutputStream,
        checkActive: () -> Unit,
        closeInput: Boolean,
        fileName: String,
        fileId: String,
        fileModifiedAt: Long,
        detailWriter: AmbiguousDetailWriter,
        timings: ProcessingTimings,
        auxiliaryTable: Map<String, String>,
        zipEntryName: String? = null,
        sourceByteTotal: Long = 1L,
        sourceBytesRead: () -> Long = { 0L },
        onProgress: (Float) -> Unit,
    ): JSONObject {
        val session = NativeDictionarySession(appContext.assets, options, pinyin, checkActive, auxiliaryTable)
        session.zipOutputCoordinates = zipEntryName != null
        val decoder = Charset.forName(options.inputEncoding.engineValue).newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val reader = BufferedLineReader(InputStreamReader(LineBudgetInputStream(input, checkActive), decoder), checkActive)
        val writer = OutputStreamWriter(output, Charsets.UTF_8)
        val report = OrderedReportAccumulator()
        val pending = ArrayDeque<ChunkTask>()
        val inUse = BooleanArray(MAX_ROW_WORKERS)
        val adaptive = AdaptiveWorkerLimit()
        var sourceLine = 0
        var bodyStarted = false
        var prefixReportAdded = false
        var currentLines = ArrayList<ChunkLine>()
        var currentInputUnits = 0L
        var totalSubmittedUnits = 0L
        var completedUnits = 0L
        var readerFinished = false
        var linesSinceProgress = 0
        var outputLineOffset = 0
        var successful = false

        fun emitLineProgress() {
            if (totalSubmittedUnits <= 0L || completedUnits <= 0L) return
            val safeTotalBytes = sourceByteTotal.coerceAtLeast(1L)
            val bytesRead = sourceBytesRead().coerceIn(0L, safeTotalBytes)
            val readFraction = if (readerFinished) 1f else (bytesRead.toFloat() / safeTotalBytes.toFloat()).coerceIn(0f, 1f)
            val completedRatio = (completedUnits.toDouble() / totalSubmittedUnits.toDouble()).toFloat().coerceIn(0f, 1f)
            onProgress((readFraction * completedRatio).coerceIn(0f, 0.99f))
        }

        fun writePrefix(converted: String?, delimiter: String) {
            if (converted == null) return
            if (converted.length > 2 * 1024 * 1024) throw ProcessingException("单行输出超过 2 MiB 字符预算，未截断输出")
            synchronized(rowOutputLock) {
                writer.write(converted)
                writer.write(delimiter)
            }
        }

        fun drainPrefixDetails() {
            while (session.pendingDetailCount > 0) {
                checkActive()
                val details = session.takeDetails(POLYPHONIC_BATCH)
                if (details.length() == 0) break
                if (zipEntryName != null) repeat(details.length()) { index ->
                    details.optJSONObject(index)?.optJSONObject("zipTarget")?.put("entryName", zipEntryName)
                }
                synchronized(rowOutputLock) { detailWriter.append(details, fileName, fileId, fileModifiedAt) }
            }
        }

        fun appendChunkDetails(detailFile: File, precedingOutputLines: Int) {
            var batch = JSONArray()
            var batchBytes = 0L
            fun flushBatch() {
                if (batch.length() == 0) return
                synchronized(rowOutputLock) { detailWriter.append(batch, fileName, fileId, fileModifiedAt) }
                batch = JSONArray()
                batchBytes = 0L
            }
            detailFile.bufferedReader(Charsets.UTF_8).use { detailReader ->
                while (true) {
                    checkActive()
                    val encoded = detailReader.readLine() ?: break
                    val recordBytes = encoded.length.toLong() * 2L
                    if (batch.length() >= POLYPHONIC_BATCH ||
                        (batch.length() > 0 && batchBytes + recordBytes > MAX_DETAIL_BATCH_UTF16_BYTES)
                    ) flushBatch()
                    val detail = JSONObject(encoded)
                    if (zipEntryName != null) {
                        detail.optJSONObject("zipTarget")?.let { target ->
                            target.put("outputLine", target.optInt("outputLine") + precedingOutputLines)
                        }
                    }
                    batch.put(detail)
                    batchBytes += recordBytes
                    if (batch.length() >= POLYPHONIC_BATCH || batchBytes >= MAX_DETAIL_BATCH_UTF16_BYTES) flushBatch()
                }
            }
            flushBatch()
        }

        fun completeOldest() {
            val task = pending.peekFirst() ?: return
            val waitStarted = System.nanoTime()
            val completed = awaitChunk(task, checkActive)
            timings.await += System.nanoTime() - waitStarted
            checkActive()
            timings.add(completed.timings)
            synchronized(rowOutputLock) { writer.flush() }
            val copyStarted = System.nanoTime()
            FileInputStream(completed.outputFile).use { copyStream(it, output, checkActive) }
            timings.outputCopy += System.nanoTime() - copyStarted
            val detailStarted = System.nanoTime()
            appendChunkDetails(completed.detailFile, outputLineOffset)
            timings.detailPersist += System.nanoTime() - detailStarted
            outputLineOffset += completed.outputLineCount
            val reductionStarted = System.nanoTime()
            report.add(completed.report, completed.events, deferredSpecial = options.specialFormat != null)
            timings.reportReduction += System.nanoTime() - reductionStarted
            if (completed.outputFile.exists() && !completed.outputFile.delete()) {
                throw java.io.IOException("无法清理有序输出块临时文件")
            }
            if (completed.detailFile.exists() && !completed.detailFile.delete()) {
                throw java.io.IOException("无法清理有序详情块临时文件")
            }
            pending.removeFirst()
            inUse[task.slot] = false
            completedUnits += completed.inputUnits
            adaptive.observe(completed)
            emitLineProgress()
        }

        fun submitCurrentChunk() {
            if (currentLines.isEmpty()) return
            while (pending.size >= adaptive.limit) completeOldest()
            var slot = (0 until MAX_ROW_WORKERS).firstOrNull { !inUse[it] }
            while (slot == null) {
                completeOldest()
                slot = (0 until MAX_ROW_WORKERS).firstOrNull { !inUse[it] }
            }
            val workerSlot = requireNotNull(slot)
            val lines = currentLines // Transfer ownership; the coordinator replaces this buffer below.
            val chunkInputUnits = currentInputUnits
            val submittedAt = System.nanoTime()
            val cancelled = AtomicBoolean(false)
            val outputFileRef = AtomicReference<File?>(null)
            val detailFileRef = AtomicReference<File?>(null)
            val exited = CountDownLatch(1)
            val future = FutureTask(Callable<ProcessedChunk> {
                processChunk(lines, session, options, fileName, fileId, fileModifiedAt,
                    zipEntryName, chunkInputUnits, submittedAt, cancelled, outputFileRef, detailFileRef, checkActive)
            })
            val task = ChunkTask(workerSlot, future, exited, cancelled, outputFileRef, detailFileRef)
            rowWorkerPool.execute {
                try {
                    if (!future.isCancelled) future.run()
                } finally {
                    exited.countDown()
                }
            }
            pending.addLast(task)
            inUse[workerSlot] = true
            currentLines = ArrayList()
            currentInputUnits = 0L
        }

        try {
            try {
                reader.forEachLine { raw, delimiter ->
                    checkActive()
                    val lineNumber = ++sourceLine
                    val units = (raw.length.toLong() + delimiter.length).coerceAtLeast(1L) * 2L
                    if (!bodyStarted && !session.isBodyCandidate(raw)) {
                        writePrefix(session.convertLine(raw, delimiter), delimiter)
                        drainPrefixDetails()
                        totalSubmittedUnits += units
                        completedUnits += units
                        if (++linesSinceProgress >= 64) {
                            linesSinceProgress = 0
                            emitLineProgress()
                        }
                    } else {
                        if (!bodyStarted) {
                            val planStarted = System.nanoTime()
                            session.prepareForChunks()
                            timings.nativePlanInit += System.nanoTime() - planStarted
                            outputLineOffset = session.outputLineCount
                            report.add(session.report(), emptyList(), deferredSpecial = false)
                            prefixReportAdded = true
                            bodyStarted = true
                            // Reset active rate baseline right after one-time C++ plan initialization.
                            if (completedUnits == 0L) onProgress(0f)
                        }
                        if (currentLines.isNotEmpty() &&
                            (currentLines.size >= ROW_CHUNK_MAX_LINES || currentInputUnits + units > ROW_CHUNK_MAX_UTF16_BYTES)
                        ) {
                            submitCurrentChunk()
                        }
                        currentLines.add(ChunkLine(raw, delimiter, lineNumber, units))
                        currentInputUnits += units
                        totalSubmittedUnits += units
                        if (currentLines.size >= ROW_CHUNK_MAX_LINES || currentInputUnits >= ROW_CHUNK_MAX_UTF16_BYTES) {
                            submitCurrentChunk()
                        }
                    }
                }
                readerFinished = true
            } finally {
                if (closeInput) reader.close()
            }
            if (currentLines.isNotEmpty()) submitCurrentChunk()
            while (pending.isNotEmpty()) completeOldest()
            if (!prefixReportAdded) report.add(session.report(), emptyList(), deferredSpecial = false)
            checkActive()
            synchronized(rowOutputLock) { writer.flush() }
            onProgress(0.99f)
            successful = true
            return report.toJson()
        } finally {
            if (!successful) {
                val outstanding = pending.toList()
                outstanding.forEach { task ->
                    task.cancelled.set(true)
                    task.future.cancel(true)
                }
                outstanding.forEach { task ->
                    awaitChunkExit(task)
                    runCatching { task.outputFile.get()?.let { if (it.exists()) it.delete() } }
                    runCatching { task.detailFile.get()?.let { if (it.exists()) it.delete() } }
                    inUse[task.slot] = false
                }
            }
            // Workers have exited before their shared source plan is released.
            session.close()
        }
    }

    private fun processChunk(
        lines: List<ChunkLine>,
        planSource: NativeDictionarySession,
        options: ProcessOptions,
        fileName: String,
        fileId: String,
        fileModifiedAt: Long,
        zipEntryName: String?,
        chunkInputUnits: Long,
        submittedAtNanos: Long,
        cancelled: AtomicBoolean,
        outputFileRef: AtomicReference<File?>,
        detailFileRef: AtomicReference<File?>,
        checkActive: () -> Unit,
    ): ProcessedChunk {
        val workerCheckActive: () -> Unit = {
            checkActive()
            if (Thread.currentThread().isInterrupted) throw kotlinx.coroutines.CancellationException("词库行块已取消")
        }
        workerCheckActive()
        return planSource.newWorkerSession(lines.first().sourceLine, workerCheckActive,
            deferSpecialFailureClassification = options.specialFormat != null).use { session ->
            session.zipOutputCoordinates = zipEntryName != null
            val outputFile = newOutputFile(".txt")
            outputFileRef.set(outputFile)
            var detailFile: File? = null
            var successful = false
            try {
                val activeDetailFile = newOutputFile(".txt")
                detailFile = activeDetailFile
                detailFileRef.set(activeDetailFile)
                var nativeConvertNanos = 0L
                var bodyWriteNanos = 0L
                var detailBridgeNanos = 0L
                var detailWriteNanos = 0L
                var detailCloseStarted = 0L
                var bodyCloseStarted = 0L
                val rawOutput = BufferedOutputStream(
                    SerializedSpaceCheckingOutputStream(FileOutputStream(outputFile), outputFile.parentFile!!, rowOutputLock),
                    READ_BUFFER_CHARS,
                )
                OutputStreamWriter(rawOutput, Charsets.UTF_8).use { writer ->
                    val rawDetailOutput = BufferedOutputStream(
                        SerializedSpaceCheckingOutputStream(FileOutputStream(activeDetailFile), activeDetailFile.parentFile!!, rowOutputLock),
                        READ_BUFFER_CHARS,
                    )
                    OutputStreamWriter(rawDetailOutput, Charsets.UTF_8).use { detailWriter ->
                        var first = 0
                        while (first < lines.size) {
                            workerCheckActive()
                            var end = first
                            var inputBytes = 0L
                            while (end < lines.size && end - first < NATIVE_BATCH_MAX_LINES) {
                                val next = lines[end].inputUnits
                                if (end > first && inputBytes + next > NATIVE_BATCH_MAX_UTF16_BYTES) break
                                inputBytes += next
                                end++
                            }
                            // A large legal line is processed alone, never truncated.
                            val convertStarted = System.nanoTime()
                            val converted = session.convertLines(Array(end - first) { lines[first + it].raw })
                            nativeConvertNanos += System.nanoTime() - convertStarted
                            val bodyWriteStarted = System.nanoTime()
                            for (index in converted.indices) {
                                workerCheckActive()
                                val value = converted[index]
                                if (value.length > 2 * 1024 * 1024) throw ProcessingException("单行输出超过 2 MiB 字符预算，未截断输出")
                                writer.write(value)
                                writer.write(lines[first + index].delimiter)
                            }
                            bodyWriteNanos += System.nanoTime() - bodyWriteStarted
                            while (session.pendingDetailCount > 0) {
                                workerCheckActive()
                                val bridgeStarted = System.nanoTime()
                                if (zipEntryName == null) {
                                    val jsonl = session.takeBodyDetailsJsonl(POLYPHONIC_BATCH, MAX_DETAIL_BATCH_UTF16_BYTES)
                                    detailBridgeNanos += System.nanoTime() - bridgeStarted
                                    check(jsonl.isNotEmpty()) { "原生详情排空未取得进展" }
                                    val writeStarted = System.nanoTime()
                                    detailWriter.write(jsonl)
                                    detailWriteNanos += System.nanoTime() - writeStarted
                                } else {
                                    val batch = session.takeDetails(POLYPHONIC_BATCH)
                                    detailBridgeNanos += System.nanoTime() - bridgeStarted
                                    if (batch.length() == 0) break
                                    repeat(batch.length()) { index ->
                                        batch.optJSONObject(index)?.optJSONObject("zipTarget")?.put("entryName", zipEntryName)
                                    }
                                    val writeStarted = System.nanoTime()
                                    for (index in 0 until batch.length()) {
                                        val detail = batch.optJSONObject(index) ?: continue
                                        detailWriter.write(detail.toString())
                                        detailWriter.write("\n")
                                    }
                                    detailWriteNanos += System.nanoTime() - writeStarted
                                }
                            }
                            first = end
                        }
                        detailCloseStarted = System.nanoTime()
                    }
                    detailWriteNanos += System.nanoTime() - detailCloseStarted
                    bodyCloseStarted = System.nanoTime()
                }
                bodyWriteNanos += System.nanoTime() - bodyCloseStarted
                workerCheckActive()
                val reportStarted = System.nanoTime()
                val rowReport = session.report()
                val events = session.takeDeferredEvents()
                val reportNanos = System.nanoTime() - reportStarted
                val result = ProcessedChunk(
                    outputFile = outputFile,
                    report = rowReport,
                    detailFile = activeDetailFile,
                    events = events,
                    outputLineCount = session.outputLineCount,
                    inputUnits = chunkInputUnits,
                    submittedAtNanos = submittedAtNanos,
                    completedAtNanos = System.nanoTime(),
                    timings = ChunkTimings(nativeConvertNanos, bodyWriteNanos, detailBridgeNanos, detailWriteNanos, reportNanos),
                )
                successful = true
                result
            } finally {
                if (!successful || cancelled.get() || Thread.currentThread().isInterrupted) {
                    runCatching { if (outputFile.exists()) outputFile.delete() }
                    runCatching { detailFile?.let { if (it.exists()) it.delete() } }
                }
            }
        }
    }

    private fun awaitChunk(task: ChunkTask, checkActive: () -> Unit): ProcessedChunk {
        while (true) {
            checkActive()
            try {
                return task.future.get(50, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                // Poll at a bounded interval so coroutine cancellation reaches workers promptly.
            } catch (error: ExecutionException) {
                throw error.cause ?: error
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw kotlinx.coroutines.CancellationException("协调线程被中断").also { it.initCause(error) }
            }
        }
    }

    private fun awaitChunkExit(task: ChunkTask) {
        var interrupted = false
        while (true) {
            try {
                task.exited.await()
                break
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private fun copyStream(input: InputStream, output: OutputStream, checkActive: () -> Unit, onProgress: () -> Unit = {}) {
        val buffer = ByteArray(READ_BUFFER_CHARS)
        while (true) {
            checkActive()
            val read = input.read(buffer)
            if (read < 0) break
            synchronized(rowOutputLock) { output.write(buffer, 0, read) }
            onProgress()
        }
    }

    private fun newOutputFile(extension: String): File =
        ProcessingArtifactCache(appContext).createOutput(extension)

    private fun buildResult(
        name: String,
        report: JSONObject,
        elapsed: Double,
        ambiguousFiles: List<AmbiguousFileSummary>,
    ): ProcessResult {
        val counts = linkedMapOf<String, Int>()
        mergeCounts(report, counts)
        val rawSamples = report.optJSONArray("samples")
        val missing = report.optJSONArray("missing")?.let { arr ->
            buildString { for (i in 0 until arr.length()) append(arr.optString(i)) }
        } ?: ""
        return ProcessResult(
            totalLines = report.optInt("no", 0),
            pinyinAdded = report.optInt("pyAdded", 0),
            auxReplaced = report.optInt("auxAdded", 0),
            ambiguousCount = countPolyphonic(report),

            elapsedSeconds = elapsed,
            outputName = name,
            counts = counts,
            samples = (0 until (rawSamples?.length() ?: 0)).map { rawSamples!!.optString(it) },
            missingChars = missing,
            ambiguousFiles = ambiguousFiles,
        )
    }

    private fun countPolyphonic(report: JSONObject): Int = report.optInt("polyphonic", 0)

    private fun mergeCounts(report: JSONObject, target: MutableMap<String, Int>) {
        val counts = report.optJSONObject("counts") ?: return
        val keys = counts.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            target[key] = (target[key] ?: 0) + counts.optInt(key, 0)
        }
    }

}
