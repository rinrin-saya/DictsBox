package box.dicts.app.data

import java.io.File
import java.text.Normalizer
import org.json.JSONObject

enum class ProcessMode(val title: String, val subtitle: String, val engineValue: String) {
    PINYIN_AND_AUX("刷拼音和辅助码", "补全缺编码行的拼音并写入辅助码", "autoAux"),
    PINYIN_ONLY("仅刷拼音", "只补拼音，不动辅助码", "autoOnly"),
    AUX_ONLY("仅刷辅助码", "保留已有拼音，只替换辅助码", "existing"),
    AUX_STRIP("仅删辅助码", "保留已有拼音，仅删除其中的辅助码", "strip"),
}

enum class SpecialFormatMatchMode(val label: String) {
    FILE_NAME("文件名包含"),
    HEADER("头部包含"),
}

data class SpecialDictionaryFormat(
    val id: String,
    val name: String,
    val fileNameMatch: String,
    val headerName: String,
    val wordColumn: Int,
    val codeColumn: Int,
    val pinyinSeparator: String,
    val auxiliarySeparator: String,
    val weight: String = "",
    val alignFlypy: Boolean = false,
) {
    fun isValid(): Boolean {
        val separatorFieldsValid = listOf(pinyinSeparator, auxiliarySeparator)
            .all { it.length <= 16 }
        return id.isNotBlank() && name.isNotBlank() && fileNameMatch.isNotBlank() && headerName.isNotBlank() &&
            (alignFlypy || pinyinSeparator.isNotEmpty()) &&
            wordColumn in 1..128 && codeColumn in 1..128 && wordColumn != codeColumn &&
            listOf(name, fileNameMatch, headerName, pinyinSeparator, auxiliarySeparator, weight)
                .all { it.length <= 256 && '\n' !in it && '\r' !in it } &&
            separatorFieldsValid &&
            (weight.isBlank() || weight.toIntOrNull()?.let { it >= 0 } == true)
    }

    fun toJsonObject(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("fileNameMatch", fileNameMatch)
        .put("headerName", headerName).put("wordColumn", wordColumn).put("codeColumn", codeColumn)
        .put("pinyinSeparator", pinyinSeparator).put("auxiliarySeparator", auxiliarySeparator).put("weight", weight)
        .put("alignFlypy", alignFlypy)

    companion object {
        fun fromJsonObject(json: JSONObject): SpecialDictionaryFormat? {
            val id = json.optString("id").takeIf { it.isNotBlank() } ?: return null
            return SpecialDictionaryFormat(
                id, json.optString("name"), json.optString("fileNameMatch"), json.optString("headerName"),
                json.optInt("wordColumn", 1), json.optInt("codeColumn", 2),
                json.optString("pinyinSeparator"), json.optString("auxiliarySeparator", ""),
                json.optString("weight", ""),
                // 旧正则只用于迁移开启状态，不再保存或执行；显式关闭优先。
                if (json.has("alignFlypy")) json.optBoolean("alignFlypy", false)
                else json.optString("codePatterns", "").isNotBlank(),
            ).takeIf { it.isValid() }
        }
    }
}

enum class AuxType(val label: String, val key: String) {
    ZIRAN("自然码", "ziranma"),
    XIAOHE("小鹤", "xiaohe"),
    MOQI("墨奇", "moqi"),
    KIRAKIRA("kirakira", "kirakira"),
    OTHER("其他辅助", "other"),
}

internal fun persistedAuxType(name: String?): AuxType =
    AuxType.entries.firstOrNull { it.name == name } ?: AuxType.KIRAKIRA

enum class ThemeMode(val label: String) {
    SYSTEM("跟随系统"),
    LIGHT("浅色"),
    DARK("深色"),
}

enum class ToneMode(val label: String, val engineValue: String) {
    TONED("有声调", "symbol"),
    TONELESS("无声调", "none"),
}

enum class OutputDelimiter(val label: String, val engineValue: String) {
    TAB("Tab", "tab"),
    SPACE("空白", "space"),
}

enum class FileSortMode(val label: String) {
    // 修改时间与文件名互换位置：文件名、文件大小、修改时间。
    NAME("文件名"),
    SIZE("文件大小"),
    MODIFIED("修改时间"),
}

enum class InputEncoding(val label: String, val engineValue: String) {
    UTF8("UTF-8", "UTF-8"),
    GB18030("GB18030", "GB18030"),
}

enum class ExportPathMode(val label: String) {
    SOURCE("导出原路径"),
    CUSTOM("指定目录"),
}

enum class ExportConflictMode(val label: String) {
    OVERWRITE("覆盖原文件"),
    RENAME("不覆盖，自动加序号"),
}

internal fun exportConflictMode(requested: ExportConflictMode, hasReferencedOutputs: Boolean): ExportConflictMode =
    if (hasReferencedOutputs && requested == ExportConflictMode.OVERWRITE) ExportConflictMode.RENAME else requested

internal fun selectExportTargetName(
    requestedName: String,
    conflictMode: ExportConflictMode,
    existingNames: Collection<String>,
    directoryNames: Collection<String> = emptySet(),
    protectedNames: Collection<String> = emptySet(),
): String {
    val safeName = ExportNaming.safeName(requestedName)
    val occupied = existingNames + directoryNames + protectedNames
    return when (conflictMode) {
        ExportConflictMode.OVERWRITE ->
            if (safeName in directoryNames || safeName in protectedNames) {
                ExportNaming.uniqueName(safeName, occupied)
            } else {
                safeName
            }
        ExportConflictMode.RENAME -> ExportNaming.uniqueName(safeName, occupied)
    }
}

enum class MultiFileExportMode(val label: String) {
    ASK("每次询问"),
    FILE("文件"),
    ZIP("ZIP"),
}

data class QueueFile(
    val id: String,
    val name: String,
    val processing: Boolean = false,
)

data class ProcessOptions(
    val mode: ProcessMode = ProcessMode.PINYIN_AND_AUX,
    val auxType: AuxType = AuxType.KIRAKIRA,
    val auxSeparator: String = ";",
    val replaceAux: Boolean = true,
    val replacePinyin: Boolean = false,
    val tone: ToneMode = ToneMode.TONED,
    val outputDelimiter: OutputDelimiter = OutputDelimiter.TAB,
    val inputEncoding: InputEncoding = InputEncoding.UTF8,
    val wordColumn: Int = 1,
    val pinyinColumn: Int = 2,
    val weight: Int = 120,
    /** 非空时走独立特殊词库格式解析，不改变四种普通处理方式。 */
    val specialFormat: SpecialDictionaryFormat? = null,
    val customAuxFingerprint: String? = null,
)

data class SourceDirectoryLocation(
    val treeUri: String,
    val parentDocumentId: String,
    val relativePath: String = "",
    /** Canonical shared-storage parent for local document URIs; null for legacy SAF-only entries. */
    val localDirectoryPath: String? = null,
)

internal data class OutputIdentity(val ownerFileId: String, val outputIndex: Int)

internal fun parseOutputIdentity(value: String): OutputIdentity? {
    val match = Regex("^([A-Za-z0-9-]+):([0-9]{1,4})(?:-[A-Za-z0-9-]+)?$").matchEntire(value) ?: return null
    return OutputIdentity(match.groupValues[1], match.groupValues[2].toInt())
}

data class ExternalOutputReceipt(
    val outputId: String,
    val revision: Long,
    val uri: String? = null,
    val localPath: String? = null,
    val archiveEntry: String? = null,
    val grantUri: String? = null,
    val displayName: String,
    val sizeBytes: Long,
    val sha256: String,
) {
    fun isValid(): Boolean = parseOutputIdentity(outputId) != null && revision >= 0L &&
        ((uri != null) xor (localPath != null)) && (uri == null || uri.startsWith("content://")) &&
        (grantUri == null || grantUri.startsWith("content://")) && (localPath == null || File(localPath).isAbsolute) &&
        (archiveEntry == null || (archiveEntry.isNotBlank() && !archiveEntry.startsWith('/') && archiveEntry.indexOf(92.toChar()) < 0 &&
            archiveEntry.split('/').none { it == ".." || it.isBlank() })) &&
        displayName.isNotBlank() && sizeBytes >= 0L && sha256.matches(Regex("[0-9a-f]{64}"))

    fun toJsonObject(): JSONObject = JSONObject()
        .put("outputId", outputId).put("revision", revision)
        .put("uri", uri ?: JSONObject.NULL).put("localPath", localPath ?: JSONObject.NULL)
        .put("archiveEntry", archiveEntry ?: JSONObject.NULL).put("grantUri", grantUri ?: JSONObject.NULL)
        .put("displayName", displayName).put("sizeBytes", sizeBytes).put("sha256", sha256)

    companion object {
        fun fromJsonObject(json: JSONObject?): ExternalOutputReceipt? {
            if (json == null) return null
            fun optional(key: String): String? = if (json.isNull(key)) null else
                json.optString(key).takeUnless { it.isBlank() || it == "null" }
            return ExternalOutputReceipt(
                outputId = json.optString("outputId"), revision = json.optLong("revision", -1L),
                uri = optional("uri"), localPath = optional("localPath"), archiveEntry = optional("archiveEntry"),
                grantUri = optional("grantUri"), displayName = json.optString("displayName"),
                sizeBytes = json.optLong("sizeBytes", -1L), sha256 = json.optString("sha256"),
            ).takeIf { it.isValid() }
        }
    }
}

internal fun ExternalOutputReceipt.matches(id: String, revision: Long): Boolean =
    isValid() && outputId == id && this.revision == revision

data class ReadingLineOverride(
    val line: Int,
    val pinyinColumn: Int,
    val wordColumn: Int = 1,
    val auxSeparator: String = ";",
    val tokenSeparator: String? = null,
    val alignFlypy: Boolean = false,
    val expectedWord: String? = null,
    val syllableOverrides: Map<Int, String> = emptyMap(),
)

data class ExportEntry(
    val name: String,
    val file: File,
    val sourceDirectory: SourceDirectoryLocation? = null,
    val outputId: String? = null,
    val revision: Long = 0L,
    val receipt: ExternalOutputReceipt? = null,
    val lineOverrides: List<ReadingLineOverride> = emptyList(),
)

data class ExportPayload(
    val name: String,
    val entries: List<ExportEntry>,
    val fileId: String? = null,
    /** 为 false 时把 entries 逐个写入导出目录，不生成批量 zip。 */
    val asZip: Boolean = true,
    /** 本次手动导出的选择集合引用；仅内存使用，成功时不清除后来重选的集合。 */
    val selectionSnapshot: Set<String>? = null,
)

data class AmbiguousReading(
    val character: String,
    val used: String,
    val others: List<String>,
    val toneUnspecified: Boolean = false,
    /** 该字在本行词语里的音节下标（引擎输出，用于替换拼音时定位）。 */
    val index: Int = -1,
    /** Exact value to write for each displayed alternative; Flypy entries store two-key codes. */
    val replacementValues: Map<String, String> = emptyMap(),
    /** Alternatives the configured encoding cannot distinguish or emit. */
    val unavailableOthers: List<String> = emptyList(),
    /** 与原始明细相比的有效替换读音；由成功写回的 override 派生，不写入明细文件。 */
    val replacedWith: String? = null,
    /** 原始刷写读音，用于显示“原音→最新替换音”；仅由成功替换记录投影。 */
    val replacedFrom: String? = null,
)

internal data class ZipDetailTarget(val ownerFileId: String, val entryNumber: Int)

internal fun parseZipDetailTarget(fileId: String): ZipDetailTarget? {
    val separator = fileId.indexOf('/')
    if (separator <= 0 || separator != fileId.lastIndexOf('/')) return null
    val owner = fileId.substring(0, separator)
    if (owner.any { !it.isLetterOrDigit() && it != '-' }) return null
    val suffix = fileId.substring(separator + 1)
    val number = suffix.toIntOrNull() ?: return null
    if (number !in 1..10_000 || suffix != number.toString()) return null
    return ZipDetailTarget(owner, number)
}

data class ZipEntryPatchTarget(
    val entryName: String,
    val outputLine: Int,
    val wordColumn: Int,
    val pinyinColumn: Int,
    val auxSeparator: String,
) {
    companion object {
        fun fromJsonObject(json: JSONObject): ZipEntryPatchTarget? {
            val target = ZipEntryPatchTarget(
                entryName = json.optString("entryName"),
                outputLine = json.optInt("outputLine"),
                wordColumn = json.optInt("wordColumn"),
                pinyinColumn = json.optInt("pinyinColumn"),
                auxSeparator = json.optString("auxSeparator"),
            )
            return target.takeIf {
                it.entryName.isNotBlank() && it.outputLine > 0 &&
                    it.wordColumn in 1..128 && it.pinyinColumn in 1..128 &&
                    it.wordColumn != it.pinyinColumn && it.auxSeparator.length <= 16 &&
                    it.auxSeparator.none { ch -> ch.code == 10 || ch.code == 13 }
            }
        }
    }
}

data class AmbiguousEntry(
    val fileName: String,
    val line: Int,
    val message: String,
    val fileId: String = fileName,
    val pinyin: String = "",
    val readings: List<AmbiguousReading> = emptyList(),
    /** Original word from the processed output; used to reject stale detail edits. */
    val word: String = "",
    val zipTarget: ZipEntryPatchTarget? = null,
)

private val PINYIN_TONE_DIGITS = Regex("(?i)([a-züvê]+)[0-5](?=$|[^a-züvê0-9])")

/** Remove pinyin tone marks and numeric tone suffixes for neutral-tone detail display. */
internal fun neutralTonePinyin(value: String): String {
    val decomposed = Normalizer.normalize(value, Normalizer.Form.NFD)
    val unmarked = buildString(decomposed.length) {
        decomposed.forEach { if (it.code !in PINYIN_TONE_MARKS) append(it) }
    }
    val normalized = Normalizer.normalize(unmarked, Normalizer.Form.NFC)
    return PINYIN_TONE_DIGITS.replace(normalized, "$1")
}

private val PINYIN_TONE_MARKS = setOf(0x0304, 0x0301, 0x030C, 0x0300)

/** Return unique neutral-tone outputs for available alternatives, excluding the current reading. */
internal fun AmbiguousReading.neutralToneAlternatives(currentPinyin: String): List<Pair<String, String>> =
    others.mapNotNull { reading ->
        if (reading == currentPinyin) return@mapNotNull null
        val neutral = neutralTonePinyin(replacementValues[reading] ?: reading)
        neutral.takeIf { it.isNotBlank() && it != currentPinyin }?.let { reading to it }
    }.distinctBy { it.second }

/** Map token indexes to Han; uncertain mixed-word alignments fail closed. */
internal fun AmbiguousEntry.pinyinTokenIndicesForHanCharacters(pinyinText: String = pinyin): Set<Int> =
    pinyinTokenIndicesForHanCharacters(word, pinyinText)

/** Returns indexes only when the encoded word can be aligned without guessing. */
internal fun pinyinTokenIndicesForHanCharacters(word: String, pinyinText: String): Set<Int> {
    val tokens = Regex("""[^\s'’]+""").findAll(pinyinText).map { it.value }.toList()
    if (word.isEmpty() || tokens.isEmpty()) return emptySet()
    val units = mutableListOf<Pair<Boolean, String>>()
    val literal = StringBuilder()
    fun flushLiteral() {
        if (literal.isNotEmpty()) {
            units.add(false to literal.toString())
            literal.setLength(0)
        }
    }
    var offset = 0
    while (offset < word.length) {
        val cp = word.codePointAt(offset)
        offset += Character.charCount(cp)
        if (isDetailHanCodePoint(cp)) {
            flushLiteral()
            units.add(true to String(Character.toChars(cp)))
        } else if (isDetailPinyinLiteralCodePoint(cp)) {
            literal.append(String(Character.toChars(cp)))
        }
    }
    flushLiteral()
    if (units.none { it.first }) return emptySet()
    if (units.all { it.first }) return if (tokens.size == units.size) tokens.indices.toSet() else emptySet()
    val mapped = linkedSetOf<Int>()
    var tokenIndex = 0
    for ((isHan, text) in units) {
        if (isHan) {
            if (tokenIndex >= tokens.size) return emptySet()
            mapped.add(tokenIndex++)
            continue
        }
        val expected = normalizeDetailLiteral(text)
        if (expected.isEmpty()) continue
        val joined = StringBuilder()
        val matches = mutableListOf<Int>()
        for (index in tokenIndex until tokens.size) {
            joined.append(normalizeDetailLiteral(tokens[index]))
            val current = joined.toString()
            if (current == expected) matches.add(index + 1)
            if (!expected.startsWith(current)) break
        }
        if (matches.size != 1) return emptySet()
        tokenIndex = matches.single()
    }
    return if (tokenIndex == tokens.size) mapped else emptySet()
}

private fun isDetailHanCodePoint(cp: Int): Boolean =
    cp == 0x3007 || cp in 0x3400..0x4DBF || cp in 0x4E00..0x9FFF ||
        cp in 0x20000..0x2EBEF || cp in 0x30000..0x3134F

private fun isDetailPinyinLiteralCodePoint(cp: Int): Boolean =
    cp in 'A'.code..'Z'.code || cp in 'a'.code..'z'.code || cp in '0'.code..'9'.code || cp in 0xFF10..0xFF19

private fun normalizeDetailLiteral(value: String): String {
    val decomposed = Normalizer.normalize(value, Normalizer.Form.NFD)
    return buildString(decomposed.length) {
        decomposed.forEach { char ->
            when {
                char in 'A'..'Z' -> append(char.lowercaseChar())
                char in 'a'..'z' || char in '0'..'9' -> append(char)
                char in '０'..'９' -> append((char.code - 0xFEE0).toChar())
            }
        }
    }
}

/** Remove only valid auxiliary-code suffixes from whitespace-separated detail pinyin tokens. */
internal fun stripAuxiliaryCodesFromPinyin(pinyin: String, auxiliarySeparator: String): String {
    if (pinyin.isEmpty() || auxiliarySeparator.isEmpty()) return pinyin
    val suffix = Regex(
        Regex.escape(auxiliarySeparator) + "[a-z]{2}(?:,[a-z]{2})*(?=\\s|\\z)",
        RegexOption.IGNORE_CASE,
    )
    return suffix.replace(pinyin, "")
}

/** Apply confirmed overrides and pending previews without losing the original reading identity. */
internal fun List<AmbiguousEntry>.withReadingOverrides(
    overrides: Map<String, String>,
    alignFlypy: Boolean = false,
): List<AmbiguousEntry> {
    if (overrides.isEmpty()) return this
    return map { entry ->
        val pinyinParts = entry.pinyin.split(' ').toMutableList()
        var pinyinChanged = false
        pinyinParts.indices.forEach { index ->
            val selected = overrides["${entry.line}:$index"] ?: return@forEach
            val reading = entry.readings.firstOrNull { it.index == index }
            if (reading?.used == selected) return@forEach
            val actual = if (alignFlypy) selected else reading?.replacementValues?.get(selected) ?: selected
            if (pinyinParts[index] != actual) {
                pinyinParts[index] = actual
                pinyinChanged = true
            }
        }
        val readings = entry.readings.map readingLoop@{ reading ->
            val selected = overrides["${entry.line}:${reading.index}"] ?: return@readingLoop reading
            if (selected == reading.used) return@readingLoop reading
            val originalUsed = reading.replacedFrom ?: reading.used
            val alternatives = (reading.others + reading.used)
                .filter { it.isNotBlank() && it != selected }
                .distinct()
            val actual = reading.replacementValues[selected] ?: selected
            val remainsReplaced = selected != originalUsed
            reading.copy(
                used = selected,
                others = alternatives,
                replacementValues = reading.replacementValues + (selected to actual),
                replacedWith = selected.takeIf { remainsReplaced },
                replacedFrom = originalUsed.takeIf { remainsReplaced },
            )
        }
        entry.copy(readings = readings, pinyin = if (pinyinChanged) pinyinParts.joinToString(" ") else entry.pinyin)
    }
}
internal val AmbiguousReading.replacementLabel: String?
    get() = replacedFrom?.let { before -> replacedWith?.let { after -> "$before→$after" } }

data class AmbiguousFileSummary(
    val fileId: String,
    val fileName: String,
    val count: Int,
    val dataPath: String,
    val indexPath: String,
    val startIndex: Int,
    /** 源词库文件的修改时间（毫秒时间戳，0 表示未知）。 */
    val modifiedAt: Long = 0L,
)

data class AmbiguousFileGroup(
    val fileId: String,
    val fileName: String,
    val entries: List<AmbiguousEntry> = emptyList(),
    val summary: AmbiguousFileSummary? = null,
    /** 源词库文件的修改时间（毫秒时间戳，0 表示未知）。 */
    val modifiedAt: Long = 0L,
) {
    val entryCount: Int get() = summary?.count ?: entries.size
}

fun ProcessResult.ambiguityGroups(): List<AmbiguousFileGroup> = if (ambiguousFiles.isNotEmpty()) {
    ambiguousFiles.map { AmbiguousFileGroup(it.fileId, it.fileName, summary = it, modifiedAt = it.modifiedAt) }
} else {
    // Preview/sample results have a small in-memory list; production results use the sidecars.
    ambiguousLines.groupBy { it.fileId }.map { (id, rows) -> AmbiguousFileGroup(id, rows.first().fileName, rows) }
}

data class ProcessResult(
    val totalLines: Int,
    val pinyinAdded: Int,
    val auxReplaced: Int,
    val ambiguousCount: Int,
    val ambiguousLines: List<AmbiguousEntry> = emptyList(),
    val elapsedSeconds: Double,
    val ambiguousFiles: List<AmbiguousFileSummary> = emptyList(),
    val outputName: String,
    val counts: Map<String, Int> = emptyMap(),
    val samples: List<String> = emptyList(),
    val missingChars: String = "",
)

data class InputFile(
    val id: String,
    val name: String,
    val file: File,
    val sizeBytes: Long = file.length(),
)

data class ProcessOutput(
    val name: String,
    val file: File,
    val sizeBytes: Long = file.length(),
    val result: ProcessResult,
    val outputId: String = "",
    val revision: Long = 0L,
    val receipt: ExternalOutputReceipt? = null,
)

data class ProcessOutcome(
    val result: ProcessResult,
    val outputs: List<ProcessOutput>,
)

interface ProcessingEngine {
    suspend fun process(
        file: InputFile,
        options: ProcessOptions,
        onProgress: (Float) -> Unit,
    ): ProcessOutcome
}

class MockProcessingEngine : ProcessingEngine {
    override suspend fun process(
        file: InputFile,
        options: ProcessOptions,
        onProgress: (Float) -> Unit,
    ): ProcessOutcome {
        onProgress(0.35f)
        kotlinx.coroutines.delay(250)
        onProgress(0.7f)
        kotlinx.coroutines.delay(250)
        onProgress(1f)
        val result = demoProcessResult(file.name)
        val output = File.createTempFile("dict-mock-", ".txt")
        file.file.copyTo(output, overwrite = true)
        return ProcessOutcome(result, listOf(ProcessOutput(file.name, output, output.length(), result)))
    }
}

fun demoProcessResult(outputName: String = "万象.dict.yaml"): ProcessResult = ProcessResult(
    totalLines = 12842,
    pinyinAdded = 9630,
    auxReplaced = 12830,
    ambiguousCount = 12,
    ambiguousLines = listOf(
        AmbiguousEntry("万象.dict.yaml", 214, "多音字：重要（重、要）"),
        AmbiguousEntry("万象.dict.yaml", 1021, "多音字：银行（行）"),
        AmbiguousEntry("万象.dict.yaml", 2873, "多音字：长大（长、大）"),
        AmbiguousEntry("万象.dict.yaml", 3390, "多音字：降落（落）"),
        AmbiguousEntry("万象.dict.yaml", 4102, "多音字：根据地（地）"),
        AmbiguousEntry("八股文.dict.yaml", 88, "多音字：成长（长）"),
        AmbiguousEntry("八股文.dict.yaml", 612, "多音字：鲜血（血）"),
        AmbiguousEntry("八股文.dict.yaml", 3721, "多音字：教课（教）"),
        AmbiguousEntry("八股文.dict.yaml", 4556, "多音字：重创（重）"),
        AmbiguousEntry("术语库.tsv", 204, "多音字：强迫（强）"),
        AmbiguousEntry("术语库.tsv", 1204, "多音字：得劲（得）"),
        AmbiguousEntry("术语库.tsv", 3300, "多音字：相似（似）"),
    ),
    elapsedSeconds = 3.2,
    outputName = outputName,
    counts = mapOf("多音字行" to 12),
)

data class DictUiState(
    val selectedTab: Int = 0,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    /** 是否启用玻璃材质（顶栏、分类轨道与批量操作条）。默认开启。 */
    val blurBars: Boolean = true,
    val processMode: ProcessMode = ProcessMode.PINYIN_AND_AUX,
    val specialProfiles: List<SpecialDictionaryFormat> = emptyList(),
    val auxType: AuxType = AuxType.KIRAKIRA,
    val auxSeparator: String = ";",
    val replaceAux: Boolean = true,
    val replacePinyin: Boolean = false,
    val tone: ToneMode = ToneMode.TONED,
    val outputDelimiter: OutputDelimiter = OutputDelimiter.TAB,
    val inputEncoding: InputEncoding = InputEncoding.UTF8,
    val wordColumn: Int = 1,
    val pinyinColumn: Int = 2,
    val weight: Int = 120,
    val processedLines: Int = 0,
    val processedPinyin: Int = 0,
    val sortMode: FileSortMode = FileSortMode.NAME,
    val sortDescending: Boolean = false,
    /** 报告页多音字卡片的排序方式，与词库页相互独立。 */
    val reportSortMode: FileSortMode = FileSortMode.NAME,
    val reportSortDescending: Boolean = false,
    val sourceDirectoryUri: String? = null,
    val sourceDirectoryName: String = "未选择",
    val exportPathMode: ExportPathMode = ExportPathMode.CUSTOM,
    val exportToSourceDirectory: Boolean = false,
    val exportDirectoryUri: String? = null,
    val exportDirectoryName: String = "Download",
    val exportConflictMode: ExportConflictMode = ExportConflictMode.RENAME,
    val multiFileExportMode: MultiFileExportMode = MultiFileExportMode.ASK,
    val files: List<DictFile> = emptyList(),
    val currentFileId: String? = null,
    val processing: Boolean = false,
    val estimatedSeconds: Int = 0,
    /** 剩余时间估算的单调时钟锚点；0 表示尚无估算。 */
    val estimateUpdatedAt: Long = 0L,
    val processingFile: String? = null,
    val progress: Float = 0f,
    val hasResult: Boolean = false,
    val result: ProcessResult = emptyProcessResult(),
    val selectionMode: Boolean = false,
    val selectedFileIds: Set<String> = emptySet(),
    val autoExportPending: Boolean = false,
    val queueFiles: List<QueueFile> = emptyList(),
    val showQueue: Boolean = false,
    val queuePaused: Boolean = false,
    val canContinueQueue: Boolean = false,
    val recoveryBlocked: Boolean = false,
    val readingPreviews: Map<String, Map<String, String>> = emptyMap(),
    val readingEditRevision: Long = 0L,
    val libraryFocusId: String? = null,
    val libraryFocusRequest: Int = 0,
    val message: String? = null,
)

data class DictFile(
    val name: String,
    val meta: String,
    val status: FileStatus,
    val id: String? = null,
    val sizeBytes: Long = 0,
    val uri: String? = null,
    val hasOutput: Boolean = false,
    val modifiedAt: Long = 0L,
    /** 是否在详情页手动替换过多音字拼音；词库页据此显示标记。 */
    val polyphonicHandled: Boolean = false,
    /** 处理完成时间（毫秒时间戳，0 表示尚未处理）；列表优先显示它，而非源文件修改时间。 */
    val processedAt: Long = 0L,
    /** 绑定的特殊格式快照；成功处理后记录实际输出列，供重启及详情回写使用。 */
    val specialFormat: SpecialDictionaryFormat? = null,
    /** 导入时间（毫秒时间戳）；0 表示旧记录或时间未知，不使用源文件修改时间代替。 */
    val importedAt: Long = 0L,
    /** SAF 目录授权与原文件父目录，供处理后回写到来源文件夹。 */
    val sourceDirectory: SourceDirectoryLocation? = null,
    /** 用户主动取消时刻；0 表示旧记录或未知，不用其他文件时间冒充。 */
    val cancelledAt: Long = 0L,
)

/** 修改时间排序以处理完成时间为主，未完成记录按导入时间回退。 */
internal val DictFile.libraryModifiedTimeMillis: Long
    get() = processedAt.takeIf { it > 0L } ?: importedAt.takeIf { it > 0L } ?: modifiedAt

/** 列表展示取消时刻或处理完成时刻；不改变原有文件排序依据。 */
internal val DictFile.displayTimeMillis: Long?
    get() = (if (status == FileStatus.CANCELLED) cancelledAt else processedAt).takeIf { it > 0L }

enum class FileStatus(val label: String, val highlighted: Boolean) {
    PINYIN_AUX_DONE("拼辅", true),
    AUX_DONE("辅助码", true),
    AUX_STRIPPED("删辅助码", true),
    PINYIN_DONE("拼音", true),
    /** 已导出不再作为状态展示：导出后保留原处理状态，此值仅用于兼容旧记录。 */
    EXPORTED("", true),
    CANCELLED("取消", false),
    PENDING("待处理", false),
    FAILED("失败", false),
}

fun emptyProcessResult(): ProcessResult = ProcessResult(
    totalLines = 0,
    pinyinAdded = 0,
    auxReplaced = 0,
    ambiguousCount = 0,
    ambiguousLines = emptyList(),
    elapsedSeconds = 0.0,
    outputName = "",
)

val SampleFiles = listOf(
    DictFile("万象.dict.yaml", "YAML · 1.2 MB · 昨天", FileStatus.AUX_DONE, id = "sample", sizeBytes = 1_258_291, hasOutput = true, modifiedAt = 6L),
    DictFile("八股文.dict.yaml", "YAML · 860 KB · 3 天前", FileStatus.PINYIN_DONE, sizeBytes = 880_640, hasOutput = true, modifiedAt = 5L),
    DictFile("user_words.txt", "TXT · 12 KB · 上周", FileStatus.PENDING, sizeBytes = 12_288, modifiedAt = 4L),
    DictFile("术语库.tsv", "TSV · 204 KB · 上周", FileStatus.AUX_DONE, sizeBytes = 208_896, hasOutput = true, modifiedAt = 3L),
    DictFile("moqi_backup.zip", "ZIP · 4.8 MB · 上月", FileStatus.PENDING, sizeBytes = 5_033_164, modifiedAt = 2L),
    DictFile("自定义词条.dict.yaml", "YAML · 96 KB · 上月", FileStatus.PINYIN_DONE, sizeBytes = 98_304, hasOutput = true, modifiedAt = 1L),
)
