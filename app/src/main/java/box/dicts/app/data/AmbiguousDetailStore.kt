package box.dicts.app.data

import android.os.StatFs
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.FileInputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.BufferedWriter
import java.io.InputStream
import java.io.DataOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.LinkedHashMap
import java.io.DataInputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal const val MIN_FREE_SPACE_BYTES = 4L * 1024L * 1024L
private const val MAX_DETAIL_RECORD_BYTES = 16 * 1024 * 1024
private const val JSONL_INDEX_RECORD_BYTES = 8L
private const val PAGE_BYTES = 2 * 1024 * 1024
internal const val DEFERRED_PATCH_OUTPUT_THRESHOLD_BYTES = 50L * 1024L * 1024L

internal fun defaultAmbiguousMessage(word: String, readings: JSONArray): String {
    val characters = LinkedHashSet<String>()
    repeat(readings.length()) { index ->
        when (val item = readings.opt(index)) {
            is JSONObject -> item.optString("character")
            is JSONArray -> item.optString(0)
            else -> ""
        }.takeIf { it.isNotEmpty() }?.let(characters::add)
    }
    return "多音字：$word（" + characters.joinToString("、") + "）"
}

internal class SpaceCheckingOutputStream(
    private val delegate: OutputStream,
    private val directory: File,
) : OutputStream() {
    override fun write(value: Int) {
        ensureSpace(1)
        delegate.write(value)
    }

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        ensureSpace(length)
        delegate.write(buffer, offset, length)
    }

    override fun flush() = delegate.flush()
    override fun close() = delegate.close()

    private fun ensureSpace(nextBytes: Int) {
        val available = StatFs(directory.absolutePath).availableBytes
        if (available < MIN_FREE_SPACE_BYTES + nextBytes) {
            throw java.io.IOException("磁盘空间不足：临时写入至少保留 4 MiB 可用空间")
        }
    }
}

/** Writes full-detail records incrementally; memory retains only one detail batch and group offsets. */
private const val DETAIL_BLOCK_INDEX_TAG = 1L shl 62
private const val DETAIL_BLOCK_OFFSET_SHIFT = 16
private const val DETAIL_BLOCK_OFFSET_MASK = (1L shl 46) - 1L
private const val DETAIL_IN_BLOCK_MASK = 0xFFFFL
private const val DETAIL_BLOCK_FLUSH_THRESHOLD_BYTES = 32 * 1024
private const val DETAIL_BLOCK_MAX_UNCOMPRESSED_BYTES = 63 * 1024

internal object ManagedOutputStreamCodec {
    fun isGzip(file: File): Boolean {
        if (!file.isFile || file.length() < 2L) return false
        return runCatching {
            FileInputStream(file).use { input ->
                val b0 = input.read()
                val b1 = input.read()
                b0 == 0x1f && b1 == 0x8b
            }
        }.getOrDefault(false)
    }

    fun openInput(file: File): InputStream {
        val raw = FileInputStream(file)
        return try {
            val buffered = BufferedInputStream(raw, 64 * 1024)
            buffered.mark(2)
            val b0 = buffered.read()
            val b1 = buffered.read()
            buffered.reset()
            if (b0 == 0x1f && b1 == 0x8b) GZIPInputStream(buffered, 64 * 1024) else buffered
        } catch (error: Throwable) {
            runCatching { raw.close() }
            throw error
        }
    }

    fun openGzipOutput(sink: OutputStream): GZIPOutputStream =
        object : GZIPOutputStream(sink, 64 * 1024) {
            init {
                def.setLevel(Deflater.BEST_SPEED)
            }
        }
}

internal class AmbiguousDetailWriter(private val directory: File) : AutoCloseable {
    private data class MutableGroup(
        val fileId: String,
        val fileName: String,
        val startIndex: Int,
        var count: Int,
        var modifiedAt: Long,
    )

    private var dataFile: File? = null
    private var indexFile: File? = null
    private var dataOutput: OutputStream? = null
    private var indexOutput: DataOutputStream? = null
    private val groups = LinkedHashMap<String, MutableGroup>()
    private val blockBuffer = ByteArrayOutputStream(36 * 1024)
    private val pendingInBlockOffsets = IntArray(4096)
    private var pendingInBlockCount = 0
    private var activeGroupId: String? = null
    private var dataLength = 0L
    private var recordCount = 0
    private var closed = false

    fun append(details: JSONArray, fileName: String, fileId: String, modifiedAt: Long) {
        if (details.length() == 0) return
        repeat(details.length()) { row ->
            val detail = details.optJSONObject(row) ?: return@repeat
            val readings = detail.optJSONArray("readings") ?: JSONArray()
            writeRecord(
                encodeCompactRecord(
                    line = detail.optInt("line"),
                    word = detail.optString("word"),
                    pinyin = detail.optString("pinyin"),
                    readings = readings,
                    zipTarget = detail.optJSONObject("zipTarget"),
                ),
                fileName = fileName,
                fileId = fileId,
                modifiedAt = modifiedAt,
            )
        }
    }

    fun appendEncodedEntry(item: JSONObject) {
        val fileName = item.optString("fileName")
        val fileId = item.optString("fileId", fileName)
        if (item.has("l") && item.has("w") && item.has("r")) {
            writeRecord(item, fileName, fileId, 0L)
            return
        }
        val readings = item.optJSONArray("readings") ?: JSONArray()
        val message = item.optString("message")
        val word = item.optString("word")
        val defaultMsg = defaultAmbiguousMessage(word, readings)
        val record = encodeCompactRecord(
            line = item.optInt("line"),
            word = word,
            pinyin = item.optString("pinyin"),
            readings = readings,
            zipTarget = item.optJSONObject("zipTarget"),
            customMessage = message.takeIf { it.isNotBlank() && it != defaultMsg },
        )
        writeRecord(record, fileName, fileId, 0L)
    }

    private fun encodeCompactRecord(
        line: Int,
        word: String,
        pinyin: String,
        readings: JSONArray,
        zipTarget: JSONObject?,
        customMessage: String? = null,
    ): JSONObject {
        val singleCharWord = word.isNotEmpty() && word.codePointCount(0, word.length) == 1 && readings.length() == 1
        val compactReadings = JSONArray()
        var singleReadingUsed = ""
        repeat(readings.length()) { index ->
            val reading = readings.optJSONObject(index) ?: return@repeat
            val character = reading.optString("character")
            val readingIndex = reading.optInt("index", -1)
            val used = reading.optString("used")
            if (index == 0) singleReadingUsed = used
            val others = reading.optJSONArray("others") ?: JSONArray()
            val toneUnspecified = reading.optBoolean("toneUnspecified")
            val replacementJson = reading.optJSONObject("replacementValues")
            val compactReplacementJson = JSONObject()
            if (replacementJson != null) {
                val keys = replacementJson.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = replacementJson.optString(key)
                    if (value.isNotBlank() && value != "null" && value != key) {
                        compactReplacementJson.put(key, value)
                    }
                }
            }
            val hasEffectiveReplacements = compactReplacementJson.length() > 0
            val identityReplacements = replacementJson != null && replacementJson.length() > 0 && !hasEffectiveReplacements
            val unavailable = reading.optJSONArray("unavailableOthers")
            val hasUnavailable = unavailable != null && unavailable.length() > 0
            val omitCharacter = singleCharWord && character == word && readingIndex == 0
            compactReadings.put(JSONArray().apply {
                put(if (omitCharacter) "" else character)
                put(readingIndex)
                put(used)
                put(others)
                val flags = (if (toneUnspecified) 1 else 0) or (if (identityReplacements) 2 else 0)
                if (flags != 0 || hasEffectiveReplacements || hasUnavailable) {
                    put(flags)
                }
                if (hasEffectiveReplacements || hasUnavailable) {
                    put(if (hasEffectiveReplacements) compactReplacementJson else JSONObject.NULL)
                }
                if (hasUnavailable) {
                    put(unavailable)
                }
            })
        }
        val omitPinyin = singleCharWord && pinyin == singleReadingUsed
        return JSONObject().apply {
            put("l", line)
            put("w", word)
            if (pinyin.isNotEmpty() && !omitPinyin) put("p", pinyin)
            put("r", compactReadings)
            if (zipTarget != null) put("z", zipTarget)
            if (!customMessage.isNullOrBlank()) put("m", customMessage)
        }
    }

    private fun writeRecord(item: JSONObject, fileName: String, fileId: String, modifiedAt: Long) {
        check(!closed) { "多音字明细写入器已关闭" }
        ensureOpen()
        if (activeGroupId != null && activeGroupId != fileId) {
            flushBlock()
        }
        activeGroupId = fileId
        val group = groups.getOrPut(fileId) { MutableGroup(fileId, fileName, recordCount, 0, modifiedAt) }
        val bytes = item.toString().toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > MAX_DETAIL_RECORD_BYTES) throw ProcessingException("多音字明细记录超过 16 MiB，已停止并清除临时文件")
        val recordTotal = bytes.size + 1
        if (recordTotal > DETAIL_BLOCK_MAX_UNCOMPRESSED_BYTES) {
            flushBlock()
            val out = requireNotNull(dataOutput)
            val idx = requireNotNull(indexOutput)
            val offset = dataLength
            out.write(bytes)
            out.write(10)
            dataLength += recordTotal.toLong()
            idx.writeLong(offset)
            group.count++
            recordCount++
            return
        }
        if (blockBuffer.size() + recordTotal > DETAIL_BLOCK_MAX_UNCOMPRESSED_BYTES ||
            pendingInBlockCount >= pendingInBlockOffsets.size
        ) {
            flushBlock()
        }
        pendingInBlockOffsets[pendingInBlockCount++] = blockBuffer.size()
        blockBuffer.write(bytes)
        blockBuffer.write(10)
        group.count++
        recordCount++
        if (blockBuffer.size() >= DETAIL_BLOCK_FLUSH_THRESHOLD_BYTES) {
            flushBlock()
        }
    }

    private fun flushBlock() {
        if (pendingInBlockCount == 0) return
        val out = requireNotNull(dataOutput)
        val idx = requireNotNull(indexOutput)
        val rawBytes = blockBuffer.toByteArray()
        val compressedBuffer = ByteArrayOutputStream(rawBytes.size / 2 + 64)
        val deflater = Deflater(Deflater.BEST_SPEED, true)
        try {
            DeflaterOutputStream(compressedBuffer, deflater, 8 * 1024).use { defOut ->
                defOut.write(rawBytes)
            }
        } finally {
            deflater.end()
        }
        val compressed = compressedBuffer.toByteArray()
        val blockStart = dataLength
        val header = byteArrayOf(
            ((compressed.size ushr 24) and 0xFF).toByte(),
            ((compressed.size ushr 16) and 0xFF).toByte(),
            ((compressed.size ushr 8) and 0xFF).toByte(),
            (compressed.size and 0xFF).toByte(),
        )
        out.write(header)
        out.write(compressed)
        dataLength += 4L + compressed.size.toLong()
        for (i in 0 until pendingInBlockCount) {
            val inBlock = pendingInBlockOffsets[i].toLong() and DETAIL_IN_BLOCK_MASK
            val encodedOffset = DETAIL_BLOCK_INDEX_TAG or
                ((blockStart and DETAIL_BLOCK_OFFSET_MASK) shl DETAIL_BLOCK_OFFSET_SHIFT) or
                inBlock
            idx.writeLong(encodedOffset)
        }
        blockBuffer.reset()
        pendingInBlockCount = 0
    }

    fun summaries(): List<AmbiguousFileSummary> = groups.values.map { group ->
        AmbiguousFileSummary(
            fileId = group.fileId,
            fileName = group.fileName,
            count = group.count,
            dataPath = requireNotNull(dataFile).absolutePath,
            indexPath = requireNotNull(indexFile).absolutePath,
            startIndex = group.startIndex,
            modifiedAt = group.modifiedAt,
        )
    }

    private fun ensureOpen() {
        if (dataOutput != null) return
        if (!directory.exists() && !directory.mkdirs()) throw java.io.IOException("无法创建多音字临时目录")
        dataFile = File.createTempFile("dict-details-", ".jsonl", directory)
        indexFile = File.createTempFile("dict-details-", ".idx", directory)
        dataOutput = BufferedOutputStream(SpaceCheckingOutputStream(FileOutputStream(dataFile!!), directory), 64 * 1024)
        indexOutput = DataOutputStream(BufferedOutputStream(SpaceCheckingOutputStream(FileOutputStream(indexFile!!), directory), 32 * 1024))
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            if (dataOutput != null) flushBlock()
            dataOutput?.flush()
            indexOutput?.flush()
        } finally {
            runCatching { dataOutput?.close() }
            runCatching { indexOutput?.close() }
            dataOutput = null
            indexOutput = null
        }
    }

    fun deleteFiles() {
        try {
            close()
        } finally {
            dataFile?.delete()
            indexFile?.delete()
        }
    }
}

/**
 * 把输出文件里某一行的第 [syllableIndex] 个音节替换成 [reading]。
 *
 * 输出文件与源文件行号一一对应（引擎逐行输出，含头部与空行），列以 Tab 分隔，
 * 拼音列由 [pinyinColumn]（1 起）指定。只替换目标音节，保留其辅助码后缀、
 * 其余音节与权重等其它列。
 */
internal object OutputLinePatcher {
    private data class Span(val start: Int, val end: Int)
    private const val MAX_PATCH_LINE_CHARS = 256 * 1024

    fun replaceReading(
        output: File,
        line: Int,
        pinyinColumn: Int,
        syllableIndex: Int,
        reading: String,
        auxSeparator: String,
        wordColumn: Int = 1,
        tokenSeparator: String? = null,
        alignFlypy: Boolean = false,
        replacementValue: String? = null,
        expectedValue: String? = null,
        expectedWord: String? = null,
        toneChange: Boolean = false,
        checkActive: () -> Unit = {},
        source: File? = null,
    ): Boolean {
        if (line < 1 || pinyinColumn < 1 || wordColumn < 1 || syllableIndex < 0 || reading.isEmpty()) return false
        val inputFile = source ?: output
        if (!inputFile.isFile) return false
        val parent = output.parentFile ?: return false
        // Only a fresh revision can use the direct path; the old output remains immutable.
        val directAtomicWrite = source != null
        if (directAtomicWrite && inputFile.canonicalFile == output.canonicalFile) return false
        if (directAtomicWrite && (output.exists() || File(output.path + ".bak").exists() || File(output.path + ".new").exists())) {
            throw java.io.IOException("新结果文件路径已占用")
        }
        checkActive()
        val temp = if (directAtomicWrite) null else File.createTempFile("dict-patch-", ".tmp", parent)
        val atomic = if (directAtomicWrite) AtomicFile(output) else null
        var atomicStream: FileOutputStream? = null
        var temporaryStream: FileOutputStream? = null
        var changed = false
        try {
            val sink = if (directAtomicWrite) {
                requireNotNull(atomic).startWrite().also { atomicStream = it }
            } else FileOutputStream(requireNotNull(temp)).also { temporaryStream = it }
            val compressOutput = directAtomicWrite && ManagedOutputStreamCodec.isGzip(inputFile)
            val checkedSink = SpaceCheckingOutputStream(sink, parent)
            val encodedSink: OutputStream = if (compressOutput) {
                ManagedOutputStreamCodec.openGzipOutput(checkedSink)
            } else {
                BufferedOutputStream(checkedSink, 64 * 1024)
            }
            val writer = BufferedWriter(
                OutputStreamWriter(encodedSink, StandardCharsets.UTF_8),
                64 * 1024,
            )
            fun patchLines(destination: BufferedWriter) {
                ManagedOutputStreamCodec.openInput(inputFile).use { input ->
                    var lineNumber = 0
                    // Reuse the engine's bounded block reader, including its mixed-newline and cancellation handling.
                    BufferedLineReader(
                        InputStreamReader(input, StandardCharsets.UTF_8), checkActive, maxLineChars = MAX_PATCH_LINE_CHARS,
                    ).forEachLine { original, delimiter ->
                        lineNumber++
                        val replacement = if (lineNumber == line) {
                            replaceLine(original, pinyinColumn, wordColumn, syllableIndex, reading,
                                auxSeparator, tokenSeparator, alignFlypy, replacementValue, expectedValue, expectedWord, toneChange)
                        } else null
                        if (replacement != null && replacement != original) {
                            destination.write(replacement)
                            changed = true
                        } else destination.write(original)
                        destination.write(delimiter)
                    }
                }
            }
            if (directAtomicWrite) {
                patchLines(writer)
                writer.flush()
                if (encodedSink is GZIPOutputStream) encodedSink.finish()
                encodedSink.flush()
            } else {
                writer.use { patchLines(it) }
                temporaryStream = null
            }
            if (!changed) {
                atomicStream?.let { requireNotNull(atomic).failWrite(it); atomicStream = null }
                return false
            }
            if (directAtomicWrite) {
                val writeStream = requireNotNull(atomicStream)
                val expectedBytes = writeStream.channel.position()
                checkActive()
                writeStream.fd.sync()
                checkActive()
                requireNotNull(atomic).finishWrite(writeStream)
                atomicStream = null
                // AtomicFile can log a failed rename without throwing; never publish a missing revision.
                if (!output.isFile || output.length() != expectedBytes) {
                    throw java.io.IOException("无法确认读音替换结果已保存")
                }
            } else {
                commitAtomically(output, requireNotNull(temp), parent, checkActive)
            }
            return true
        } catch (error: Throwable) {
            atomicStream?.let { failed -> runCatching { requireNotNull(atomic).failWrite(failed) } }
            throw error
        } finally {
            temporaryStream?.let { runCatching { it.close() } }
            temp?.let { if (it.exists()) it.delete() }
        }
    }

    suspend fun replaceZipReading(
        output: File,
        entryNumber: Int,
        target: ZipEntryPatchTarget,
        syllableIndex: Int,
        reading: String,
        replacementValue: String,
        expectedValue: String,
        expectedWord: String,
        commitIfCurrent: suspend (() -> Unit) -> Boolean,
        toneChange: Boolean = false,
        checkActive: () -> Unit = {},
    ): Boolean {
        if (!output.isFile || entryNumber !in 1..10_000 || expectedValue.isBlank() || expectedWord.isBlank()) return false
        val parent = output.parentFile ?: return false
        val extracted = File.createTempFile("dict-zip-entry-", ".tmp", parent)
        var rebuilt: File? = null
        try {
            var totalBytes = 0L
            fun copyChecked(input: InputStream, destination: OutputStream, size: Long = -1L, crc: Long = -1L) {
                var entryBytes = 0L
                val checksum = CRC32()
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    checkActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    entryBytes += count
                    totalBytes += count
                    if (entryBytes > 512L * 1024L * 1024L || totalBytes > 1024L * 1024L * 1024L) {
                        throw java.io.IOException("ZIP 替换超过安全解压预算，原文件未修改")
                    }
                    checksum.update(buffer, 0, count)
                    destination.write(buffer, 0, count)
                }
                if ((size >= 0L && entryBytes != size) || (crc >= 0L && checksum.value != crc)) {
                    throw java.io.IOException("ZIP 条目长度或 CRC 校验失败，原文件未修改")
                }
            }
            ZipFile(output, StandardCharsets.UTF_8).use { source ->
                val entries = source.entries().asSequence().take(10_001).toList()
                if (entries.size > 10_000) throw java.io.IOException("ZIP 条目数超过安全预算")
                val selected = entries.getOrNull(entryNumber - 1) ?: return false
                if (selected.isDirectory || selected.name != target.entryName) return false
                BufferedOutputStream(SpaceCheckingOutputStream(FileOutputStream(extracted), parent), 64 * 1024).use { sink ->
                    source.getInputStream(selected).use { input -> copyChecked(input, sink, selected.size, selected.crc) }
                }
                if (!replaceReading(
                        output = extracted, line = target.outputLine,
                        pinyinColumn = target.pinyinColumn, wordColumn = target.wordColumn,
                        syllableIndex = syllableIndex, reading = reading,
                        auxSeparator = target.auxSeparator,
                        replacementValue = replacementValue, expectedValue = expectedValue,
                        expectedWord = expectedWord, toneChange = toneChange, checkActive = checkActive,
                    )) return false
                checkActive()
                val archive = File.createTempFile("dict-zip-patch-", ".tmp", parent)
                rebuilt = archive
                totalBytes = 0L
                ZipOutputStream(BufferedOutputStream(SpaceCheckingOutputStream(FileOutputStream(archive), parent), 64 * 1024), StandardCharsets.UTF_8).use { destination ->
                    source.comment?.let { destination.setComment(it) }
                    entries.forEachIndexed { index, entry ->
                        checkActive()
                        val copied = ZipEntry(entry.name).apply {
                            if (entry.time >= 0L) time = entry.time
                            comment = entry.comment
                            extra = entry.extra
                        }
                        destination.putNextEntry(copied)
                        if (index == entryNumber - 1) {
                            FileInputStream(extracted).use { input -> copyChecked(input, destination) }
                        } else {
                            source.getInputStream(entry).use { input -> copyChecked(input, destination, entry.size, entry.crc) }
                        }
                        destination.closeEntry()
                    }
                }
            }
            checkActive()
            return commitZipAtomically(output, requireNotNull(rebuilt), parent, checkActive, commitIfCurrent)
        } finally {
            extracted.delete()
            rebuilt?.delete()
        }
    }

    private suspend fun commitZipAtomically(
        output: File,
        temp: File,
        parent: File,
        checkActive: () -> Unit,
        commitIfCurrent: suspend (() -> Unit) -> Boolean,
    ): Boolean {
        val atomic = AtomicFile(output)
        var stream: FileOutputStream? = null
        try {
            val writeStream = atomic.startWrite()
            stream = writeStream
            val guarded = SpaceCheckingOutputStream(writeStream, parent)
            FileInputStream(temp).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    checkActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    guarded.write(buffer, 0, count)
                }
                guarded.flush()
            }
            writeStream.fd.sync()
            checkActive()
            val committed = commitIfCurrent {
                atomic.finishWrite(writeStream)
                stream = null
            }
            if (!committed) {
                atomic.failWrite(writeStream)
                stream = null
            }
            return committed
        } catch (error: Throwable) {
            stream?.let { failed -> runCatching { atomic.failWrite(failed) } }
            throw error
        }
    }

    fun streamWithOverrides(
        input: InputStream,
        output: OutputStream?,
        overrides: List<ReadingLineOverride>,
        checkActive: () -> Unit = {},
    ): OutputDigest {
        if (overrides.isEmpty()) throw IllegalArgumentException("读音替换列表为空")
        val sorted = overrides.sortedBy { it.line }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        var size = 0L
        val sink = object : OutputStream() {
            override fun write(b: Int) {
                size += 1L
                digest.update(b.toByte())
                output?.write(b)
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (len <= 0) return
                size += len.toLong()
                digest.update(b, off, len)
                output?.write(b, off, len)
            }
            override fun flush() {
                output?.flush()
            }
        }
        val writer = BufferedWriter(
            OutputStreamWriter(BufferedOutputStream(sink, 64 * 1024), StandardCharsets.UTF_8),
            64 * 1024,
        )
        var overrideCursor = 0
        var lineNumber = 0
        BufferedLineReader(
            InputStreamReader(input, StandardCharsets.UTF_8),
            checkActive,
            maxLineChars = MAX_PATCH_LINE_CHARS,
        ).forEachLine { original, delimiter ->
            lineNumber++
            var current = original
            while (overrideCursor < sorted.size && sorted[overrideCursor].line < lineNumber) {
                overrideCursor++
            }
            if (overrideCursor < sorted.size && sorted[overrideCursor].line == lineNumber) {
                val spec = sorted[overrideCursor]
                overrideCursor++
                for ((syllableIndex, replacement) in spec.syllableOverrides.entries.sortedBy { it.key }) {
                    val patched = replaceLine(
                        raw = current,
                        pinyinColumn = spec.pinyinColumn,
                        wordColumn = spec.wordColumn,
                        syllableIndex = syllableIndex,
                        reading = replacement,
                        auxSeparator = spec.auxSeparator,
                        tokenSeparator = spec.tokenSeparator,
                        alignFlypy = spec.alignFlypy,
                        replacementValue = replacement,
                        expectedValue = null,
                        expectedWord = spec.expectedWord,
                        toneChange = false,
                    )
                    if (patched != null) current = patched
                }
            }
            writer.write(current)
            writer.write(delimiter)
        }
        writer.flush()
        val hex = buildString(64) {
            for (byte in digest.digest()) {
                append("0123456789abcdef"[(byte.toInt() ushr 4) and 15])
                append("0123456789abcdef"[byte.toInt() and 15])
            }
        }
        return OutputDigest(size, hex)
    }

    private fun replaceLine(
        raw: String, pinyinColumn: Int, wordColumn: Int, syllableIndex: Int, reading: String,
        auxSeparator: String, tokenSeparator: String?, alignFlypy: Boolean,
        replacementValue: String?, expectedValue: String?, expectedWord: String?, toneChange: Boolean,
    ): String? {
        val wordSpan = fieldSpan(raw, wordColumn - 1) ?: return null
        val codeSpan = fieldSpan(raw, pinyinColumn - 1) ?: return null
        val word = raw.substring(wordSpan.start, wordSpan.end).removePrefix("\uFEFF")
        if (expectedWord != null && word != expectedWord) return null
        val code = raw.substring(codeSpan.start, codeSpan.end)
        if (toneChange) {
            val neutralValue = replacementValue ?: reading
            if (alignFlypy || expectedWord.isNullOrBlank() || expectedValue.isNullOrBlank() ||
                neutralValue.isBlank() || neutralValue != neutralTonePinyin(neutralValue) || neutralValue == expectedValue) return null
            val pinyinTokens = tokenSpans(code, tokenSeparator).map { span ->
                val token = code.substring(span.start, span.end)
                val auxAt = if (auxSeparator.isEmpty()) -1 else token.indexOf(auxSeparator)
                if (auxAt >= 0) token.substring(0, auxAt) else token
            }
            if (syllableIndex !in pinyinTokenIndicesForHanCharacters(word, pinyinTokens.joinToString(" "))) return null
        }
        val updated = if (alignFlypy) {
            val targetCode = replacementValue?.takeIf { it.matches(Regex("[a-z]{2}")) } ?: return null
            val expectedCode = expectedValue?.takeIf { it.matches(Regex("[a-z]{2}")) } ?: return null
            val offset = flypyOffset(word, code, syllableIndex) ?: return null
            if (offset + 2 > code.length || code.substring(offset, offset + 2) != expectedCode) return null
            if (targetCode == expectedCode) return null
            code.substring(0, offset) + targetCode + code.substring(offset + 2)
        } else {
            val span = tokenSpans(code, tokenSeparator).getOrNull(syllableIndex) ?: return null
            val token = code.substring(span.start, span.end)
            val auxAt = if (auxSeparator.isEmpty()) -1 else token.indexOf(auxSeparator)
            val base = if (auxAt >= 0) token.substring(0, auxAt) else token
            if (expectedValue != null && base != expectedValue) return null
            val value = replacementValue ?: reading
            if (value.isEmpty() || value == base) return null
            val suffix = if (auxAt >= 0) token.substring(auxAt) else ""
            code.substring(0, span.start) + value + suffix + code.substring(span.end)
        }
        if (updated == code) return null
        return raw.substring(0, codeSpan.start) + updated + raw.substring(codeSpan.end)
    }

    private fun fieldSpan(raw: String, column: Int): Span? {
        if (column < 0) return null
        var field = 0
        var start = 0
        for (index in 0..raw.length) {
            if (index == raw.length || raw[index] == '\t') {
                if (field == column) return Span(start, index)
                field++
                start = index + 1
            }
        }
        return null
    }

    private fun tokenSpans(code: String, delimiter: String?): List<Span> {
        val pattern = when {
            delimiter == null -> Regex("[^\\s'’]+")
            delimiter.all(Char::isWhitespace) -> Regex("\\S+")
            else -> null
        }
        if (pattern != null) return pattern.findAll(code).map { Span(it.range.first, it.range.last + 1) }.toList()
        if (delimiter.isNullOrEmpty()) return emptyList()
        val spans = mutableListOf<Span>()
        var start = 0
        while (start <= code.length) {
            val found = code.indexOf(delimiter, start)
            val end = if (found < 0) code.length else found
            if (end > start) spans.add(Span(start, end))
            if (found < 0) break
            start = found + delimiter.length
        }
        return spans
    }

    private fun normalizeFlypyLiteral(text: String): String = text
        // 与引擎 __flypyLiteral 使用同一空白集合，且只转换 ASCII 大写字母。
        .replace(Regex("[\\t-\\r \\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff]"), "")
        .map { if (it in '０'..'９') (it.code - 0xFEE0).toChar() else it }.joinToString("")
        .replace(Regex("[^A-Za-z0-9]"), "")
        .map { if (it in 'A'..'Z') it.lowercaseChar() else it }.joinToString("")

    private fun flypyOffset(word: String, code: String, hanIndex: Int): Int? {
        if (hanIndex < 0) return null
        // 兼容旧输出的原字面段与新输出的紧凑小写段；必须整列结构吻合且偏移唯一。
        val offsets = listOf(false, true).mapNotNull { compact ->
            var offset = 0
            var currentHan = 0
            var target: Int? = null
            var index = 0
            while (index < word.length) {
                val codePoint = Character.codePointAt(word, index)
                if (isHan(codePoint)) {
                    if (offset + 2 > code.length || !code.substring(offset, offset + 2).all { it in 'a'..'z' }) return@mapNotNull null
                    if (currentHan == hanIndex) target = offset
                    currentHan++
                    offset += 2
                    index += Character.charCount(codePoint)
                } else {
                    val start = index
                    while (index < word.length && !isHan(Character.codePointAt(word, index))) {
                        index += Character.charCount(Character.codePointAt(word, index))
                    }
                    val original = word.substring(start, index)
                    val literal = if (compact) normalizeFlypyLiteral(original) else original
                    if (!code.startsWith(literal, offset)) return@mapNotNull null
                    offset += literal.length
                }
            }
            target?.takeIf { offset == code.length }
        }.distinct()
        return offsets.singleOrNull()
    }

    private fun isHan(codePoint: Int): Boolean =
        codePoint == 0x3007 || codePoint in 0x3400..0x4DBF || codePoint in 0x4E00..0x9FFF ||
            codePoint in 0x20000..0x2EBEF || codePoint in 0x30000..0x3134F

    private fun commitAtomically(output: File, temp: File, parent: File, checkActive: () -> Unit) {
        val atomic = AtomicFile(output)
        var stream: FileOutputStream? = null
        try {
            val writeStream = atomic.startWrite()
            stream = writeStream
            val guarded = SpaceCheckingOutputStream(writeStream, parent)
            FileInputStream(temp).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    checkActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    guarded.write(buffer, 0, count)
                }
                guarded.flush()
            }
            writeStream.fd.sync()
            atomic.finishWrite(writeStream)
            stream = null
        } catch (error: Throwable) {
            stream?.let { failed -> runCatching { atomic.failWrite(failed) } }
            throw error
        }
    }
}

data class AmbiguousDetailPage(val entries: List<AmbiguousEntry>, val nextOffset: Int?)

internal object AmbiguousDetailReader {
    private class BlockDecodeCache {
        var blockOffset: Long = -1L
        var decompressed: ByteArray = ByteArray(0)
    }

    private fun readBlockAt(file: FileInputStream, blockOffset: Long, cache: BlockDecodeCache): ByteArray {
        if (cache.blockOffset == blockOffset) return cache.decompressed
        file.channel.position(blockOffset)
        val header = ByteArray(4)
        var readHeader = 0
        while (readHeader < 4) {
            val r = file.read(header, readHeader, 4 - readHeader)
            if (r < 0) throw java.io.EOFException("多音字明细压缩块头不完整")
            readHeader += r
        }
        val compressedLength = ((header[0].toInt() and 0xFF) shl 24) or
            ((header[1].toInt() and 0xFF) shl 16) or
            ((header[2].toInt() and 0xFF) shl 8) or
            (header[3].toInt() and 0xFF)
        if (compressedLength <= 0 || compressedLength > MAX_DETAIL_RECORD_BYTES) {
            throw java.io.IOException("多音字明细压缩块长度无效")
        }
        val compressed = ByteArray(compressedLength)
        var totalRead = 0
        while (totalRead < compressedLength) {
            val r = file.read(compressed, totalRead, compressedLength - totalRead)
            if (r < 0) throw java.io.EOFException("多音字明细压缩块不完整")
            totalRead += r
        }
        val out = ByteArrayOutputStream(compressedLength * 3)
        val inflater = Inflater(true)
        try {
            InflaterInputStream( compressed.inputStream(), inflater, 8 * 1024).use { infIn ->
                val buf = ByteArray(8 * 1024)
                while (true) {
                    val n = infIn.read(buf)
                    if (n < 0) break
                    if (out.size() + n > MAX_DETAIL_RECORD_BYTES) error("多音字明细解压超过 16 MiB")
                    out.write(buf, 0, n)
                }
            }
        } finally {
            inflater.end()
        }
        val bytes = out.toByteArray()
        cache.blockOffset = blockOffset
        cache.decompressed = bytes
        return bytes
    }

    private fun readRecordAtPointer(file: FileInputStream, pointer: Long, cache: BlockDecodeCache): ByteArray {
        if ((pointer and DETAIL_BLOCK_INDEX_TAG) != 0L) {
            val blockOffset = (pointer ushr DETAIL_BLOCK_OFFSET_SHIFT) and DETAIL_BLOCK_OFFSET_MASK
            val inBlockOffset = (pointer and DETAIL_IN_BLOCK_MASK).toInt()
            val block = readBlockAt(file, blockOffset, cache)
            if (inBlockOffset < 0 || inBlockOffset >= block.size) throw java.io.EOFException("多音字明细块内偏移越界")
            var end = inBlockOffset
            while (end < block.size && block[end] != 10.toByte()) end++
            if (end >= block.size) throw java.io.EOFException("多音字明细块内记录缺少换行")
            return block.copyOfRange(inBlockOffset, end)
        }
        file.channel.position(pointer)
        return readRecord(BufferedInputStream(file, 4096))
    }

    fun readAllEntries(summary: AmbiguousFileSummary, checkActive: () -> Unit = {}): List<AmbiguousEntry> {
        if (summary.count <= 0) return emptyList()
        val result = ArrayList<AmbiguousEntry>(summary.count)
        RandomAccessFile(summary.indexPath, "r").use { index ->
            index.seek(summary.startIndex.toLong() * JSONL_INDEX_RECORD_BYTES)
            val indexInput = DataInputStream(BufferedInputStream(FileInputStream(index.fd), 32 * 1024))
            FileInputStream(summary.dataPath).use { file ->
                val cache = BlockDecodeCache()
                repeat(summary.count) {
                    checkActive()
                    val pointer = indexInput.readLong()
                    val bytes = readRecordAtPointer(file, pointer, cache)
                    result.add(decodeEntry(String(bytes, StandardCharsets.UTF_8), summary))
                }
            }
        }
        return result
    }

    fun readPage(
        summary: AmbiguousFileSummary,
        offset: Int,
        limit: Int,
        query: String,
        checkActive: () -> Unit = {},
    ): AmbiguousDetailPage {
        require(offset >= 0 && limit in 1..500)
        val q = query.trim()
        val numeric = q.isNotEmpty() && q.all(Char::isDigit)
        val exact = q.drop(1).takeIf { q.startsWith("l", true) && it.isNotEmpty() && it.all(Char::isDigit) }
        val firstRecord = if (q.isEmpty()) offset else 0
        if (firstRecord >= summary.count) return AmbiguousDetailPage(emptyList(), null)
        val found = ArrayList<AmbiguousEntry>(limit)
        var matched = firstRecord
        var pageBytes = 0
        RandomAccessFile(summary.indexPath, "r").use { index ->
            index.seek((summary.startIndex.toLong() + firstRecord) * JSONL_INDEX_RECORD_BYTES)
            val indexInput = DataInputStream(BufferedInputStream(FileInputStream(index.fd), 32 * 1024))
            FileInputStream(summary.dataPath).use { file ->
                val cache = BlockDecodeCache()
                var plainStream: BufferedInputStream? = null
                var plainExpectedOffset = -1L
                for (local in firstRecord until summary.count) {
                    checkActive()
                    val pointer = indexInput.readLong()
                    val bytes = if ((pointer and DETAIL_BLOCK_INDEX_TAG) != 0L) {
                        readRecordAtPointer(file, pointer, cache)
                    } else {
                        if (plainStream == null || plainExpectedOffset != pointer) {
                            file.channel.position(pointer)
                            plainStream = BufferedInputStream(file, 64 * 1024)
                            plainExpectedOffset = pointer
                        }
                        readRecord(requireNotNull(plainStream)).also {
                            plainExpectedOffset += it.size + 1L
                        }
                    }
                    // Unfiltered pages start directly at their index offset. Search scans the group
                    // with a bounded buffer, without materializing prior matches or a whole-file index.
                    val entry = decodeEntry(String(bytes, StandardCharsets.UTF_8), summary)
                    if (!matches(entry, q, numeric, exact)) continue
                    if (matched++ < offset) continue
                    if (found.size == limit || (found.isNotEmpty() && pageBytes + bytes.size > PAGE_BYTES)) {
                        return AmbiguousDetailPage(found, offset + found.size)
                    }
                    found.add(entry)
                    pageBytes += bytes.size
                }
            }
        }
        return AmbiguousDetailPage(found, null)
    }

    fun findEntryByLine(
        summary: AmbiguousFileSummary,
        line: Int,
        checkActive: () -> Unit = {},
    ): AmbiguousEntry? = findEntryInternal(summary, line, expectedWord = null, checkActive = checkActive)

    fun findEntry(
        summary: AmbiguousFileSummary,
        line: Int,
        word: String,
        checkActive: () -> Unit = {},
    ): AmbiguousEntry? = findEntryInternal(summary, line, expectedWord = word, checkActive = checkActive)

    private fun findEntryInternal(
        summary: AmbiguousFileSummary,
        line: Int,
        expectedWord: String?,
        checkActive: () -> Unit = {},
    ): AmbiguousEntry? {
        if (line < 1 || summary.count <= 0) return null
        RandomAccessFile(summary.indexPath, "r").use { index ->
            FileInputStream(summary.dataPath).use { file ->
                val cache = BlockDecodeCache()
                fun readAt(localIndex: Int): AmbiguousEntry {
                    checkActive()
                    index.seek((summary.startIndex.toLong() + localIndex) * JSONL_INDEX_RECORD_BYTES)
                    val pointer = index.readLong()
                    val bytes = readRecordAtPointer(file, pointer, cache)
                    val entry = decodeEntry(String(bytes, StandardCharsets.UTF_8), summary)
                    if (entry.fileId != summary.fileId) throw java.io.IOException("多音字详情与词库不匹配")
                    return entry
                }

                // Binary search when records are ordered by line number; fall back to linear scan if unsorted.
                var low = 0
                var high = summary.count - 1
                var firstMatch = -1
                var monotonic = true
                while (low <= high) {
                    val mid = (low + high) ushr 1
                    val entry = readAt(mid)
                    when {
                        entry.line < line -> low = mid + 1
                        entry.line > line -> high = mid - 1
                        else -> {
                            firstMatch = mid
                            high = mid - 1
                        }
                    }
                }
                if (firstMatch >= 0) {
                    var found: AmbiguousEntry? = null
                    var cursor = firstMatch
                    while (cursor < summary.count) {
                        val candidate = readAt(cursor)
                        if (candidate.line < line) {
                            monotonic = false
                            break
                        }
                        if (candidate.line > line) break
                        if (found != null || (expectedWord != null && candidate.word != expectedWord)) return null
                        found = candidate
                        cursor++
                    }
                    if (monotonic && found != null) return found
                }
                if (summary.count <= 64 || !monotonic) {
                    index.seek(summary.startIndex.toLong() * JSONL_INDEX_RECORD_BYTES)
                    val indexInput = DataInputStream(BufferedInputStream(FileInputStream(index.fd), 32 * 1024))
                    var found: AmbiguousEntry? = null
                    repeat(summary.count) {
                        checkActive()
                        val pointer = indexInput.readLong()
                        val bytes = readRecordAtPointer(file, pointer, cache)
                        val entry = decodeEntry(String(bytes, StandardCharsets.UTF_8), summary)
                        if (entry.fileId != summary.fileId) throw java.io.IOException("多音字详情与词库不匹配")
                        if (entry.line == line) {
                            if (found != null || (expectedWord != null && entry.word != expectedWord)) return null
                            found = entry
                        }
                    }
                    return found
                }
                return null
            }
        }
    }

    private fun readRecord(input: InputStream): ByteArray {
        val bytes = ByteArrayOutputStream(512)
        while (true) {
            val b = input.read()
            if (b == 10) return bytes.toByteArray()
            if (b < 0) throw java.io.EOFException("多音字明细记录不完整")
            if (bytes.size() >= MAX_DETAIL_RECORD_BYTES) error("多音字明细记录超过 16 MiB")
            bytes.write(b)
        }
    }

    internal fun decodeEntry(raw: String, summary: AmbiguousFileSummary? = null): AmbiguousEntry {
        val item = JSONObject(raw)
        if (item.has("l") && item.has("w") && item.has("r")) {
            val line = item.optInt("l")
            val word = item.optString("w")
            val readingsArray = item.optJSONArray("r") ?: JSONArray()
            val characters = LinkedHashSet<String>()
            val readings = List(readingsArray.length()) { i ->
                val tuple = readingsArray.optJSONArray(i) ?: JSONArray()
                val character = tuple.optString(0).ifEmpty { if (readingsArray.length() == 1) word else "" }
                if (character.isNotEmpty()) characters.add(character)
                val index = tuple.optInt(1, -1)
                val used = tuple.optString(2)
                val othersArray = tuple.optJSONArray(3) ?: JSONArray()
                val others = List(othersArray.length()) { othersArray.optString(it) }
                val flags = tuple.optInt(4, 0)
                val toneUnspecified = (flags and 1) != 0
                val identityReplacements = (flags and 2) != 0
                val replacementValues = linkedMapOf<String, String>()
                val replacementJson = if (tuple.length() > 5 && !tuple.isNull(5)) tuple.optJSONObject(5) else null
                if (identityReplacements || replacementJson != null) {
                    if (used.isNotBlank()) replacementValues[used] = used
                    for (other in others) {
                        if (other.isNotBlank()) replacementValues[other] = other
                    }
                }
                if (replacementJson != null) {
                    val keys = replacementJson.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        replacementJson.optString(key).takeIf { it.isNotBlank() && it != "null" }?.let { replacementValues[key] = it }
                    }
                }
                val unavailableArray = if (tuple.length() > 6 && !tuple.isNull(6)) tuple.optJSONArray(6) else null
                val unavailable = if (unavailableArray != null) {
                    List(unavailableArray.length()) { unavailableArray.optString(it) }
                } else emptyList()
                AmbiguousReading(
                    character = character,
                    used = used,
                    others = others,
                    toneUnspecified = toneUnspecified,
                    index = index,
                    replacementValues = replacementValues,
                    unavailableOthers = unavailable,
                )
            }
            val pinyin = if (item.has("p")) item.optString("p") else {
                if (readings.size == 1 && word.isNotEmpty() && word.codePointCount(0, word.length) == 1) {
                    readings.first().used
                } else ""
            }
            val fileName = item.optString("fileName").ifEmpty { summary?.fileName.orEmpty() }
            val fileId = item.optString("fileId").ifEmpty { summary?.fileId ?: fileName }
            val message = item.optString("m").takeIf { it.isNotBlank() }
                ?: ("多音字：$word（" + characters.joinToString("、") + "）")
            return AmbiguousEntry(
                fileName = fileName,
                line = line,
                message = message,
                fileId = fileId,
                pinyin = pinyin,
                readings = readings,
                word = word,
                zipTarget = item.optJSONObject("z")?.let { ZipEntryPatchTarget.fromJsonObject(it) },
            )
        }
        val readingsJson = item.optJSONArray("readings") ?: JSONArray()
        val readings = List(readingsJson.length()) { i ->
            val reading = readingsJson.getJSONObject(i)
            val others = reading.optJSONArray("others") ?: JSONArray()
            val replacementJson = reading.optJSONObject("replacementValues") ?: JSONObject()
            val replacementValues = linkedMapOf<String, String>()
            val replacementKeys = replacementJson.keys()
            while (replacementKeys.hasNext()) {
                val key = replacementKeys.next()
                replacementJson.optString(key).takeIf { it.isNotBlank() && it != "null" }?.let { replacementValues[key] = it }
            }
            val unavailable = reading.optJSONArray("unavailableOthers") ?: JSONArray()
            AmbiguousReading(
                character = reading.optString("character"),
                used = reading.optString("used"),
                others = List(others.length()) { others.optString(it) },
                toneUnspecified = reading.optBoolean("toneUnspecified"),
                index = reading.optInt("index", -1),
                replacementValues = replacementValues,
                unavailableOthers = List(unavailable.length()) { unavailable.optString(it) },
            )
        }
        val fileName = item.optString("fileName").ifEmpty { summary?.fileName.orEmpty() }
        val fileId = item.optString("fileId").ifEmpty { summary?.fileId ?: fileName }
        return AmbiguousEntry(
            fileName = fileName, line = item.optInt("line"), message = item.optString("message"),
            fileId = item.optString("fileId"), pinyin = item.optString("pinyin"), readings = readings,
            word = item.optString("word"),
            zipTarget = item.optJSONObject("zipTarget")?.let { ZipEntryPatchTarget.fromJsonObject(it) },
        )
    }

    internal fun toCanonicalJsonObject(entry: AmbiguousEntry): JSONObject = JSONObject().apply {
        put("fileName", entry.fileName)
        put("fileId", entry.fileId)
        put("line", entry.line)
        put("word", entry.word)
        put("message", entry.message)
        put("pinyin", entry.pinyin)
        put("readings", JSONArray().apply {
            entry.readings.forEach { reading ->
                put(JSONObject().apply {
                    put("character", reading.character)
                    put("index", reading.index)
                    put("used", reading.used)
                    put("others", JSONArray(reading.others))
                    put("toneUnspecified", reading.toneUnspecified)
                    if (reading.replacementValues.isNotEmpty()) {
                        put("replacementValues", JSONObject().apply {
                            reading.replacementValues.forEach { (k, v) -> put(k, v) }
                        })
                    }
                    if (reading.unavailableOthers.isNotEmpty() || reading.replacementValues.isNotEmpty()) {
                        put("unavailableOthers", JSONArray(reading.unavailableOthers))
                    }
                })
            }
        })
        entry.zipTarget?.let { target ->
            put("zipTarget", JSONObject().apply {
                put("entryName", target.entryName)
                put("outputLine", target.outputLine)
                put("wordColumn", target.wordColumn)
                put("pinyinColumn", target.pinyinColumn)
                put("auxSeparator", target.auxSeparator)
            })
        }
    }

    private fun matches(entry: AmbiguousEntry, q: String, numeric: Boolean, lineQuery: String?): Boolean =
        q.isEmpty() || entry.message.contains(q, true) || entry.pinyin.contains(q, true) ||
            entry.readings.any { reading -> reading.character.contains(q) || reading.used.contains(q, true) || reading.others.any { it.contains(q, true) } } ||
            (numeric && entry.line.toString().contains(q)) || (lineQuery != null && entry.line.toString() == lineQuery)
}
