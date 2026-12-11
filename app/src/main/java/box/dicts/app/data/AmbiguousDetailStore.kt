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
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal const val MIN_FREE_SPACE_BYTES = 4L * 1024L * 1024L
private const val MAX_DETAIL_RECORD_BYTES = 16 * 1024 * 1024
private const val JSONL_INDEX_RECORD_BYTES = 8L
private const val PAGE_BYTES = 2 * 1024 * 1024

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
    private var dataLength = 0L
    private var recordCount = 0
    private var closed = false

    fun append(details: JSONArray, fileName: String, fileId: String, modifiedAt: Long) {
        if (details.length() == 0) return
        repeat(details.length()) { row ->
            val detail = details.optJSONObject(row) ?: return@repeat
            val readings = detail.optJSONArray("readings") ?: JSONArray()
            val characters = LinkedHashSet<String>()
            repeat(readings.length()) { readingIndex ->
                readings.optJSONObject(readingIndex)?.optString("character")?.takeIf { it.isNotEmpty() }?.let(characters::add)
            }
            val word = detail.optString("word")
            writeRecord(JSONObject().apply {
                put("fileName", fileName)
                put("fileId", fileId)
                put("line", detail.optInt("line"))
                put("word", word)
                put("message", "多音字：$word（" + characters.joinToString("、") + "）")
                put("pinyin", detail.optString("pinyin"))
                put("readings", readings)
                detail.optJSONObject("zipTarget")?.let { put("zipTarget", it) }
            }, fileName, fileId, modifiedAt)
        }
    }

    fun appendEncodedEntry(item: JSONObject) {
        val fileName = item.optString("fileName")
        val fileId = item.optString("fileId", fileName)
        if (!item.has("fileId")) item.put("fileId", fileId)
        writeRecord(item, fileName, fileId, 0L)
    }

    private fun writeRecord(item: JSONObject, fileName: String, fileId: String, modifiedAt: Long) {
        check(!closed) { "多音字明细写入器已关闭" }
        ensureOpen()
        val out = requireNotNull(dataOutput)
        val idx = requireNotNull(indexOutput)
        val group = groups.getOrPut(fileId) { MutableGroup(fileId, fileName, recordCount, 0, modifiedAt) }
        val bytes = item.toString().toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > MAX_DETAIL_RECORD_BYTES) throw ProcessingException("多音字明细记录超过 16 MiB，已停止并清除临时文件")
        val offset = dataLength
        out.write(bytes)
        out.write(10)
        dataLength += bytes.size + 1L
        idx.writeLong(offset)
        group.count++
        recordCount++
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
            val writer = BufferedWriter(
                OutputStreamWriter(
                    BufferedOutputStream(SpaceCheckingOutputStream(sink, parent), 64 * 1024),
                    StandardCharsets.UTF_8,
                ),
                64 * 1024,
            )
            fun patchLines(destination: BufferedWriter) {
                FileInputStream(inputFile).use { input ->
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
        val dataOffset = RandomAccessFile(summary.indexPath, "r").use { index ->
            index.seek((summary.startIndex.toLong() + firstRecord) * JSONL_INDEX_RECORD_BYTES)
            index.readLong()
        }
        val found = ArrayList<AmbiguousEntry>(limit)
        var matched = firstRecord
        var pageBytes = 0
        FileInputStream(summary.dataPath).use { file ->
            file.channel.position(dataOffset)
            val input = BufferedInputStream(file, 64 * 1024)
            for (local in firstRecord until summary.count) {
                checkActive()
                val bytes = readRecord(input)
                // Unfiltered pages start directly at their index offset. Search scans the group
                // with a bounded buffer, without materializing prior matches or a whole-file index.
                val entry = decodeEntry(String(bytes, StandardCharsets.UTF_8))
                if (!matches(entry, q, numeric, exact)) continue
                if (matched++ < offset) continue
                if (found.size == limit || (found.isNotEmpty() && pageBytes + bytes.size > PAGE_BYTES)) {
                    return AmbiguousDetailPage(found, offset + found.size)
                }
                found.add(entry)
                pageBytes += bytes.size
            }
        }
        return AmbiguousDetailPage(found, null)
    }

    fun findEntry(
        summary: AmbiguousFileSummary,
        line: Int,
        word: String,
        checkActive: () -> Unit = {},
    ): AmbiguousEntry? {
        if (line < 1 || summary.count <= 0) return null
        val dataOffset = RandomAccessFile(summary.indexPath, "r").use { index ->
            index.seek(summary.startIndex.toLong() * JSONL_INDEX_RECORD_BYTES)
            index.readLong()
        }
        var found: AmbiguousEntry? = null
        FileInputStream(summary.dataPath).use { file ->
            file.channel.position(dataOffset)
            val input = BufferedInputStream(file, 64 * 1024)
            repeat(summary.count) {
                checkActive()
                val entry = decodeEntry(String(readRecord(input), StandardCharsets.UTF_8))
                if (entry.fileId != summary.fileId) throw java.io.IOException("多音字详情与词库不匹配")
                if (entry.line == line) {
                    if (found != null || entry.word != word) return null
                    found = entry
                }
            }
        }
        return found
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

    private fun decodeEntry(raw: String): AmbiguousEntry {
        val item = JSONObject(raw)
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
        return AmbiguousEntry(
            fileName = item.optString("fileName"), line = item.optInt("line"), message = item.optString("message"),
            fileId = item.optString("fileId"), pinyin = item.optString("pinyin"), readings = readings,
            word = item.optString("word"),
            zipTarget = item.optJSONObject("zipTarget")?.let { ZipEntryPatchTarget.fromJsonObject(it) },
        )
    }

    private fun matches(entry: AmbiguousEntry, q: String, numeric: Boolean, lineQuery: String?): Boolean =
        q.isEmpty() || entry.message.contains(q, true) || entry.pinyin.contains(q, true) ||
            entry.readings.any { reading -> reading.character.contains(q) || reading.used.contains(q, true) || reading.others.any { it.contains(q, true) } } ||
            (numeric && entry.line.toString().contains(q)) || (lineQuery != null && entry.line.toString() == lineQuery)
}
