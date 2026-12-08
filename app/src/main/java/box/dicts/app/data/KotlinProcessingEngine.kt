package box.dicts.app.data

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.EmptyCoroutineContext

class ProcessingException(message: String, cause: Throwable? = null) : Exception(message, cause)

private const val MAX_LINE_BYTES = 256 * 1024
private const val MAX_ZIP_ENTRY_BYTES = 256L * 1024L * 1024L
private const val MAX_ZIP_TOTAL_BYTES = 512L * 1024L * 1024L
private const val MAX_ZIP_ENTRIES = 10_000
private const val POLYPHONIC_BATCH = 256
private const val READ_BUFFER_CHARS = 64 * 1024
private const val PROGRESS_INTERVAL_NS = 80_000_000L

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
 * Kotlin-only processing: the streaming I/O and publication/cleanup boundaries are retained
 * from d882a137. No runtime JavaScript evaluation or dictionary-row JSON serialization.
 * Each process/detection call owns its session and shares a single serialized worker.
 */
class KotlinProcessingEngine(context: Context) : ProcessingEngine {
    private val appContext = context.applicationContext
    private val auxTables by lazy { AuxTables(appContext) }
    private val mutex = Mutex()
    private val dispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dict-kotlin").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val closed = AtomicBoolean(false)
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
                        val activePinyin = ensureLoaded(checkActive)
                        checkActive()
                        val outcome = if (file.name.endsWith(".zip", ignoreCase = true)) {
                            processZip(activePinyin, file, options, started, onProgress, checkActive)
                        } else processText(activePinyin, file, options, started, onProgress, checkActive)
                        completedOutcome = outcome
                        outcome
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: ProcessingException) {
                        throw e
                    } catch (e: OutOfMemoryError) {
                        throw ProcessingException("处理该词库时内存不足，请尝试关闭其他应用后重试", e)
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
            if (!closed.get()) ensureLoaded { activeContext.ensureActive() }
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        dispatcher.dispatch(EmptyCoroutineContext) {
            try { pinyin = null } finally { dispatcher.close() }
        }
    }

    private fun ensureLoaded(checkActive: () -> Unit = {}): KotlinPinyin {
        checkActive()
        pinyin?.let { return it }
        return KotlinPinyin(appContext).also { candidate ->
            candidate.prewarm(checkActive)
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
            val writer = AmbiguousDetailWriter(File(appContext.noBackupFilesDir, "kirakira-session/details"))
            detailWriter = writer
            val totalBytes = file.file.length().coerceAtLeast(1L)
            val activeSource = CountingInputStream(FileInputStream(file.file).buffered(READ_BUFFER_CHARS))
            source = activeSource
            val lineInput = activeSource
            var lastProgressAt = 0L
            fun reportProgress(force: Boolean = false) {
                val now = System.nanoTime()
                if (!force && now - lastProgressAt < PROGRESS_INTERVAL_NS) return
                lastProgressAt = now
                onProgress((activeSource.count.toFloat() / totalBytes).coerceIn(0f, 0.99f))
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
                    fileModifiedAt = file.file.lastModified(), detailWriter = writer,
                ) { reportProgress() }
                out.flush()
                out.close()
                writer.close()
                reportProgress(force = true)
                val elapsed = (System.nanoTime() - started) / 1_000_000_000.0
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
            val writer = AmbiguousDetailWriter(File(appContext.noBackupFilesDir, "kirakira-session/details"))
            detailWriter = writer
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
                    activeZipOut.putNextEntry(ZipEntry(name))
                    val report = processLines(
                        pinyin, boundedEntry, options, activeZipOut, checkActive, closeInput = false,
                        fileName = file.name + " / " + name, fileId = file.id + "/" + entries,
                        fileModifiedAt = file.file.lastModified(), detailWriter = writer, zipEntryName = name,
                    ) { reportProgress() }
                    activeZipIn.closeEntry()
                    activeZipOut.closeEntry()
                    totalLines = Math.addExact(totalLines, report.optInt("no", 0))
                    pinyinAdded = Math.addExact(pinyinAdded, report.optInt("pyAdded", 0))
                    auxReplaced = Math.addExact(auxReplaced, report.optInt("auxAdded", 0))
                    ambiguous = Math.addExact(ambiguous, countPolyphonic(report))
                    mergeCounts(report, counts)
                    val miss = report.optJSONArray("missing")
                    if (miss != null) for (i in 0 until miss.length()) missing.append(miss.optString(i))
                }
                if (entries == 0) throw ProcessingException("ZIP 中没有可读取的条目")
                activeZipOut.finish()
                activeOut.flush()
                activeZipOut.close()
                writer.close()
            } finally {
                runCatching { zipOut?.close() }
                runCatching { out?.close() }
                runCatching { zipIn?.close() }
            }
            checkActive()
            val elapsed = (System.nanoTime() - started) / 1_000_000_000.0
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
        zipEntryName: String? = null,
        onProgress: () -> Unit,
    ): JSONObject {
        val table = if (options.mode == ProcessMode.PINYIN_ONLY || options.mode == ProcessMode.AUX_STRIP) {
            emptyMap()
        } else auxTables.map(options.auxType, checkActive)
        val session = KotlinDictionarySession(options, table, pinyin, checkActive)
        session.zipOutputCoordinates = zipEntryName != null
        val decoder = Charset.forName(options.inputEncoding.engineValue).newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val reader = BufferedLineReader(InputStreamReader(LineBudgetInputStream(input, checkActive), decoder), checkActive)
        val writer = OutputStreamWriter(output, Charsets.UTF_8)
        var sinceProgress = 0
        try {
            reader.forEachLine { raw, delimiter ->
                checkActive()
                val converted = session.convertLine(raw, delimiter)
                if (converted != null) {
                    if (converted.length > 2 * 1024 * 1024) throw ProcessingException("单行输出超过 2 MiB 字符预算，未截断输出")
                    writer.write(converted)
                    writer.write(delimiter)
                }
                // Only actual ambiguity details use JSON; dictionary rows never cross a JS/JSON bridge.
                while (session.pendingDetailCount > 0) {
                    checkActive()
                    val details = session.takeDetails(POLYPHONIC_BATCH)
                    if (details.length() == 0) break
                    if (zipEntryName != null) repeat(details.length()) { index ->
                        details.optJSONObject(index)?.optJSONObject("zipTarget")?.put("entryName", zipEntryName)
                    }
                    detailWriter.append(details, fileName, fileId, fileModifiedAt)
                }
                if (++sinceProgress >= 64) {
                    sinceProgress = 0
                    onProgress()
                }
            }
            checkActive()
            val report = session.report() // Rejects an unclosed header before publication.
            writer.flush()
            onProgress()
            return report
        } finally {
            // Do not close writer here: a ZIP entry shares its output stream with later entries.
            if (closeInput) reader.close()
        }
    }

    private fun copyStream(input: InputStream, output: OutputStream, checkActive: () -> Unit) {
        val buffer = ByteArray(READ_BUFFER_CHARS)
        while (true) {
            checkActive()
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
        }
    }

    private fun newOutputFile(extension: String): File =
        File.createTempFile("dict-out-", extension, appContext.cacheDir)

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
