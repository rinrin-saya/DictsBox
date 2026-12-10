package box.dicts.app.data

import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.ArrayDeque
import java.util.Locale

internal sealed interface KotlinSessionEvent
internal data class KotlinSessionCountEvent(val line: Int, val reason: String) : KotlinSessionEvent
internal data class KotlinSessionSampleEvent(val line: Int, val sample: String) : KotlinSessionEvent
internal data class KotlinSessionMissingEvent(val line: Int, val character: String) : KotlinSessionEvent
internal data class KotlinSessionSpecialFailureEvent(val line: Int, val raw: String, val missingSensitive: Boolean) : KotlinSessionEvent

/**
 * Stateful, streaming port of dict_engine.js at d882a137 (including bc4afcb's weight fixes).
 * Input/output ownership, byte/ZIP budgets and decoding belong to KotlinProcessingEngine.
 * A null result buffers a Rime header; the caller must not emit that line's delimiter.
 * This class deliberately keeps raw column spans instead of reserializing unchanged rows.
 */
internal class KotlinDictionarySession(
    private val options: ProcessOptions,
    private val table: Map<String, String>,
    private val pinyin: KotlinPinyin,
    private val checkActive: () -> Unit = {},
) {
    private data class Span(val start: Int, val end: Int)
    private data class Row(val spans: List<Span>, val fields: MutableList<String>)
    private data class HeaderLine(val raw: String, val delimiter: String)
    private data class Layout(
        val input: List<String> = emptyList(),
        val output: List<String>? = null,
        val standard: Boolean = false,
        val w: Int = 0,
        val p: Int? = null,
        val has: Boolean = false,
        val insertAt: Boolean = false,
        val rimeDefault: Boolean = false,
    )
    private data class UnitPart(val text: String, val han: Boolean, val digit: Boolean = false)
    private data class Token(val text: String, val base: String, val start: Int, val end: Int)
    private data class Mixed(
        val units: List<UnitPart>, val tokens: List<Token>,
        val tokenToUnit: IntArray, val digitPinyin: Boolean,
    )
    private data class Step(val unit: Int? = null, val token: Int? = null, val digit: Boolean = false)
    private data class Path(val score: Int, val steps: List<Step>)
    private data class FlypyData(val code: String, val units: List<UnitPart>, val codesByUnit: List<String>)
    private data class ProcessingPlan(
        val layout: Layout?, val sortOriginal: Boolean, val phase: String,
        val autoPhase: String?, val specialPhase: String?,
    )

    private val wordColumn = options.wordColumn - 1
    private val pinyinColumn = options.pinyinColumn - 1
    private var no = 0
    private var coded = 0
    private var pyAdded = 0
    private var pyReplaced = 0
    private var auxAdded = 0
    private var auxStripped = 0
    private var weights = 0
    private var polyphonic = 0
    private var phase = "start"
    private var autoPhase: String? = null
    private var specialPhase: String? = null
    private var sortOriginal = false
    private var headerBytes = 0L
    private var headerLines = mutableListOf<HeaderLine>()
    private var layout: Layout? = null
    private val counts = linkedMapOf<String, Int>()
    private val samples = ArrayList<String>(60)
    private val missing = linkedSetOf<String>()
    private val polyphonicSamples = ArrayDeque<String>()
    private val details = ArrayDeque<JSONObject>()
    private val validCache = HashMap<String, Boolean>()
    private val strictCache = HashMap<String, Boolean>()
    private val flypyCodeCache = HashMap<String, List<String>>()
    private val canonicalCache = HashMap<String, String>()
    private val deferredEvents = ArrayList<KotlinSessionEvent>()
    private var frozenPlan: ProcessingPlan? = null
    private var deferSpecialDiagnostics = false
    var zipOutputCoordinates: Boolean = false
    private var zipOutputLines = 0
    /** Avoid allocating an empty JSONArray on every ordinary line; callers drain only when non-zero. */
    val pendingDetailCount: Int get() = details.size

    init {
        if (wordColumn !in 0..127 || pinyinColumn !in 0..127 || wordColumn == pinyinColumn) {
            throw ProcessingException("列号必须是不同的 1–128 正整数")
        }
    }

    private constructor(
        options: ProcessOptions,
        table: Map<String, String>,
        pinyin: KotlinPinyin,
        checkActive: () -> Unit,
        plan: ProcessingPlan,
        firstLineNumber: Int,
        deferSpecialDiagnostics: Boolean,
    ) : this(options, table, pinyin, checkActive) {
        if (firstLineNumber < 1) throw IllegalArgumentException("行号必须从 1 开始")
        layout = plan.layout
        sortOriginal = plan.sortOriginal
        phase = plan.phase
        autoPhase = plan.autoPhase
        specialPhase = plan.specialPhase
        no = firstLineNumber - 1
        this.deferSpecialDiagnostics = deferSpecialDiagnostics
    }

    /** True when this physical line is the first data line after any one-time header prelude. */
    internal fun isBodyCandidate(raw: String): Boolean {
        checkActive()
        val trimmed = jsTrim(withoutBom(raw))
        val currentPhase = if (options.specialFormat != null) specialPhase else autoPhase
        if (currentPhase == "body") return true
        if (currentPhase == "header") return false
        if (trimmed.isEmpty() || trimmed.startsWith('#')) return false
        return trimmed != "---" && !YAML_DIRECTIVE.containsMatchIn(trimmed)
    }

    /** Freeze only header-derived state. Plain/default layouts remain inferred independently per row. */
    internal fun prepareForChunks() {
        checkActive()
        if (frozenPlan != null) return
        if (options.specialFormat != null) {
            if (specialPhase == null) specialPhase = "body"
        } else if (autoPhase == null) {
            autoPhase = "body"
        }
        frozenPlan = ProcessingPlan(layout, sortOriginal, phase, autoPhase, specialPhase)
    }

    internal fun newWorkerSession(
        firstLineNumber: Int,
        workerPinyin: KotlinPinyin,
        workerCheckActive: () -> Unit,
        deferSpecialFailureClassification: Boolean,
    ): KotlinDictionarySession {
        checkActive()
        val plan = frozenPlan ?: throw IllegalStateException("并行处理计划尚未冻结")
        return KotlinDictionarySession(options, table, workerPinyin, workerCheckActive, plan,
            firstLineNumber, deferSpecialFailureClassification)
    }

    /** One-time header boundary for the native body engine; no row computation crosses JNI. */
    internal fun nativeBodyConfig(firstLine: Int, deferred: Boolean): Array<String> {
        prepareForChunks()
        val plan = requireNotNull(frozenPlan)
        val format = options.specialFormat
        val active = plan.layout
        return arrayOf(
            options.mode.engineValue, options.auxSeparator, options.replaceAux.toString(),
            options.replacePinyin.toString(), options.tone.engineValue, options.outputDelimiter.engineValue,
            wordColumn.toString(), pinyinColumn.toString(), options.weight.toString(),
            (format != null).toString(), format?.pinyinSeparator.orEmpty(), format?.auxiliarySeparator.orEmpty(),
            format?.weight.orEmpty(), (format?.alignFlypy == true).toString(),
            ((format?.wordColumn ?: 1) - 1).toString(), ((format?.codeColumn ?: 2) - 1).toString(),
            (active != null).toString(), (active?.standard == true).toString(), (active?.w ?: 0).toString(),
            (active?.p ?: -1).toString(), (active?.has == true).toString(), (active?.insertAt == true).toString(),
            (active?.rimeDefault == true).toString(), plan.sortOriginal.toString(), plan.phase,
            plan.autoPhase.orEmpty(), plan.specialPhase.orEmpty(), firstLine.toString(),
            deferred.toString(), zipOutputCoordinates.toString(),
        )
    }

    internal fun nativeInputColumns(): Array<String> = frozenPlan?.layout?.input.orEmpty().toTypedArray()
    internal fun nativeOutputColumns(): Array<String>? = frozenPlan?.layout?.output?.toTypedArray()

    internal val outputLineCount: Int get() = zipOutputLines

    internal fun takeDeferredEvents(): List<KotlinSessionEvent> =
        deferredEvents.toList().also { deferredEvents.clear() }

    fun convertLine(raw: String, delimiter: String = ""): String? {
        checkActive()
        if (raw.length > 256 * 1024) throw ProcessingException("单行超过 256 KiB 字符预算，未截断输入")
        // The JS special-format branch returns before ordinary output/ZIP-coordinate conversion.
        options.specialFormat?.let { return specialConvertLine(raw, it) }
        var out = autoConvert(raw, delimiter)
        if (options.outputDelimiter == OutputDelimiter.SPACE && out != null && layout == null &&
            '\t' !in raw && '\n' !in out && '\r' !in out
        ) {
            val fields = splitFields(out)
            if (fields.all { it.isNotEmpty() && jsTrim(it) == it && ' ' !in it }) out = fields.joinToString(" ")
        }
        if (zipOutputCoordinates && out != null) zipOutputLines += LINE_END.findAll(out).count() + 1
        return out
    }

    fun takeDetails(limit: Int = 256): JSONArray {
        checkActive()
        val out = JSONArray()
        repeat(minOf(limit.coerceAtLeast(0), details.size)) {
            checkActive()
            out.put(details.removeFirst())
            if (polyphonicSamples.isNotEmpty()) polyphonicSamples.removeFirst()
        }
        return out
    }

    fun report(): JSONObject {
        checkActive()
        if (phase == "header" || autoPhase == "header") throw ProcessingException("Rime 头部缺少结束标记 ...")
        if (options.specialFormat != null && specialPhase == "header") throw ProcessingException("特殊词库头部缺少结束标记 ...")
        return JSONObject().put("no", no).put("coded", coded).put("counts", JSONObject(counts))
            .put("samples", JSONArray(samples)).put("missing", JSONArray(missing.toList()))
            .put("pyAdded", pyAdded).put("auxAdded", auxAdded).put("auxStripped", auxStripped)
            .put("polyphonic", polyphonic).put("polyphonicSamples", JSONArray(polyphonicSamples.toList()))
            .put("polyphonicDetails", JSONArray(details.toList())).put("phase", phase).also {
                autoPhase?.let { value -> it.put("autoPhase", value) }
                specialPhase?.let { value -> it.put("specialPhase", value) }
                if (pyReplaced != 0) it.put("pyReplaced", pyReplaced)
            }
    }

    private fun note(reason: String, raw: String): String {
        counts[reason] = (counts[reason] ?: 0) + 1
        if (deferSpecialDiagnostics) deferredEvents.add(KotlinSessionCountEvent(no, reason))
        if (samples.size < 60) {
            val sample = "第 $no 行 $reason：" + raw.take(180)
            samples.add(sample)
            if (deferSpecialDiagnostics) deferredEvents.add(KotlinSessionSampleEvent(no, sample))
        }
        return raw
    }

    private fun autoConvert(raw: String, delimiter: String): String? {
        no++
        val trimmed = jsTrim(withoutBom(raw))
        if (autoPhase == "header" || (autoPhase == null && (trimmed == "---" || trimmed.startsWith("%YAML")))) {
            headerBytes += (raw.length.toLong() + delimiter.length) * 2L
            if (headerBytes > 2L * 1024 * 1024) throw ProcessingException("Rime header 超过 2 MiB UTF-16 预算")
        }
        if (autoPhase == null) {
            if (trimmed.isEmpty() || trimmed.startsWith('#')) return raw
            if (trimmed == "---" || YAML_DIRECTIVE.containsMatchIn(trimmed)) {
                autoPhase = "header"
                headerLines.add(HeaderLine(raw, delimiter))
                return null
            }
            autoPhase = "body"
        }
        if (autoPhase == "header") {
            headerLines.add(HeaderLine(raw, delimiter))
            if (headerLines.size > 100_000) throw ProcessingException("header 过长")
            if (!HEADER_END.matches(trimmed)) return null
            autoHeader()
            autoPhase = "body"
            return buildString {
                headerLines.forEachIndexed { index, line ->
                    checkActive()
                    append(line.raw)
                    if (index < headerLines.lastIndex) append(line.delimiter)
                }
            }
        }
        if (trimmed.isEmpty() || trimmed.startsWith('#')) return raw

        var currentLayout = layout
        val canReuseInitialRow = currentLayout != null && !currentLayout.standard && currentLayout.has
        val row = parseRow(raw)
        val fields = row.fields
        if (currentLayout?.standard == true) currentLayout = defaultRimeLayout(fields)
        else if (currentLayout == null) currentLayout = plainLayout(fields)
        currentLayout?.let { activeLayout ->
            if (activeLayout.output != null) while (fields.size < activeLayout.input.size) fields.add("")
        }
        val w = currentLayout?.w ?: wordColumn
        val word = withoutBom(fields.getOrElse(w) { "" })
        if (word.isEmpty()) return note("缺少词语列", raw)
        // bc4afcb: numeric words may be parseable without becoming weight-eligible words.
        val wordValidForWeight = isValidWord(word)
        var wordOK = wordValidForWeight
        if (!wordOK && currentLayout?.has == true) {
            val hint = jsTrim(fields.getOrElse(currentLayout.p ?: -1) { "" })
            if (hint.isNotEmpty() && isDigitWord(word, hint, options.auxSeparator)) wordOK = true
        }
        if (!wordOK) return note("混合非汉字", raw)
        val target = currentLayout ?: Layout(w = w, p = wordColumn + 1)
        val effectiveMode = if (options.mode == ProcessMode.PINYIN_AND_AUX && sortOriginal) ProcessMode.PINYIN_ONLY else options.mode
        // Fail closed when inserting before the word would shift existing column meanings.
        val requestedPinyinColumn = currentLayout?.p
        if (currentLayout?.insertAt == true && requestedPinyinColumn != null && requestedPinyinColumn < currentLayout.w &&
            effectiveMode in setOf(ProcessMode.PINYIN_ONLY, ProcessMode.PINYIN_AND_AUX)
        ) {
            return note("拼音列位于词语列之前且占用非拼音值，已保留原行", raw)
        }
        val replacedBefore = pyReplaced
        fun weighted(text: String, added: Boolean = false): String {
            // bc4afcb: padding fields invalidates raw spans; never reuse that logical row.
            val knownRow = row.takeIf { text == raw && canReuseInitialRow && it.fields.size == it.spans.size }
            val out = fillRowWeight(text, target.copy(rimeDefault = currentLayout?.standard == true), added,
                word.takeIf { wordValidForWeight }, knownRow)
            notePolyphonic(word, out, target, added || pyReplaced > replacedBefore)
            return out
        }
        if (currentLayout?.has == true && !currentLayout.insertAt && jsTrim(fields.getOrElse(currentLayout.p ?: -1) { "" }).isNotEmpty()) {
            val p = requireNotNull(currentLayout.p)
            if (effectiveMode == ProcessMode.PINYIN_ONLY) {
                return weighted(if (options.replacePinyin) replacePinyinInRow(raw, row, currentLayout.w, p, false, false)
                    else note("已有拼音保留", raw))
            }
            if (options.mode == ProcessMode.AUX_STRIP) return weighted(stripAuxFromRow(raw, row, p))
            if (effectiveMode == ProcessMode.PINYIN_AND_AUX && options.replacePinyin) {
                return weighted(replacePinyinInRow(raw, row, currentLayout.w, p, true, options.replaceAux))
            }
            phase = "body"
            return weighted(rewriteAuxiliary(raw, row, currentLayout.w, p))
        }
        if (options.mode == ProcessMode.AUX_ONLY || options.mode == ProcessMode.AUX_STRIP) return weighted(note("无 code", raw))
        val addAux = effectiveMode == ProcessMode.PINYIN_AND_AUX
        val py: String
        if (isAllHan(word)) {
            val chars = characters(word)
            val syllables = generateSyllables(word, chars) ?: return weighted(note("未识别读音", raw))
            if (addAux && !requireAux(chars)) return weighted(note("缺辅助码", raw))
            py = syllables.mapIndexed { index, reading -> if (addAux) reading + options.auxSeparator + table.getValue(chars[index]) else reading }.joinToString(" ")
        } else {
            py = generateMixedCode(word, addAux, " ", options.auxSeparator) ?: return weighted(note("未识别读音", raw))
        }
        val out: MutableList<String>
        if (currentLayout?.standard == true) {
            val rest = fields.drop(1).toMutableList()
            out = if (rest.size == 1 && NUMBER.matches(jsTrim(rest[0]))) mutableListOf(word, py, rest[0])
                else if (rest.isNotEmpty()) { rest[0] = py; (listOf(word) + rest).toMutableList() }
                else mutableListOf(word, py)
        } else {
            out = fields.toMutableList()
            if (currentLayout?.has == true) {
                val p = requireNotNull(currentLayout.p)
                while (out.size <= p) out.add("")
                if (currentLayout.insertAt) out.add(p, py) else out[p] = py
            } else {
                val insertAt = currentLayout?.p ?: (w + 1)
                while (out.size < insertAt) out.add("")
                out.add(insertAt, py)
            }
        }
        if (out.isNotEmpty()) out[0] = withoutBom(out[0])
        coded++; pyAdded++; if (addAux) auxAdded++
        return weighted(bomPrefix(raw) + out.joinToString("\t"), true)
    }

    private fun autoHeader() {
        val original = headerLines.toList()
        val header = original.map { it.raw }.toMutableList()
        sortOriginal = header.firstNotNullOfOrNull { line ->
            SORT_DECLARATION.matchEntire(line)?.let { match ->
                unquote(stripComment(match.groupValues[1]).let(::jsTrim)).lowercase(Locale.ROOT) == "original"
            }
        } ?: false
        if (header.any { NESTED_COLUMNS.containsMatchIn(it) }) throw ProcessingException("不支持嵌套 columns 声明")
        val hits = header.indices.filter { COLUMNS_PREFIX.containsMatchIn(header[it]) }
        if (hits.size > 1) throw ProcessingException("重复 columns 声明")
        if (hits.isEmpty()) layout = Layout(standard = true)
        else {
            val at = hits.single()
            val value = jsTrim(stripComment(header[at].replaceFirst(COLUMNS_PREFIX, "")))
            val names = mutableListOf<String>()
            var end = at + 1
            var block = false
            if (value.startsWith('[') && value.endsWith(']')) names.addAll(value.substring(1, value.lastIndex).split(',').map(::jsTrim))
            else if (value.isEmpty()) {
                block = true
                while (end < header.size) {
                    checkActive()
                    if (BLANK_OR_COMMENT.matches(header[end])) { end++; continue }
                    val item = COLUMN_ITEM.matchEntire(header[end]) ?: break
                    names.add(jsTrim(item.groupValues[1])); end++
                }
            } else throw ProcessingException("复杂 columns 声明不支持")
            for (index in names.indices) names[index] = unquote(names[index])
            if (names.isEmpty() || names.any { !COLUMN_NAME.matches(it) } || names.distinct().size != names.size || "text" !in names) {
                throw ProcessingException("columns 含无效、重复列或缺少 text")
            }
            val input = names.toList()
            val has = "code" in names
            if (!has) names.add("code")
            if ("weight" !in names && !sortOriginal) names.add("weight")
            layout = Layout(input = input, output = names.toList(), w = input.indexOf("text"), p = if (has) input.indexOf("code") else input.size, has = has)
            val added = names.drop(input.size)
            if (added.isNotEmpty()) {
                if (block) {
                    val indent = header.subList(at + 1, end).firstOrNull { LIST_ITEM_PREFIX.containsMatchIn(it) }
                        ?.takeWhile(::isJsWhitespace).orEmpty()
                    header.addAll(end, added.map { indent + "- " + it })
                } else header[at] = "columns: [" + names.joinToString(", ") + "]"
            }
        }
        val fallback = original.firstOrNull { it.delimiter.isNotEmpty() }?.delimiter ?: "\n"
        val delimiters = linkedMapOf<String, ArrayDeque<String>>()
        for (line in original) delimiters.getOrPut(line.raw) { ArrayDeque() }.addLast(line.delimiter.ifEmpty { fallback })
        headerLines = header.map { line ->
            checkActive()
            HeaderLine(line, delimiters[line]?.let { if (it.isEmpty()) null else it.removeFirst() } ?: fallback)
        }.toMutableList()
    }

    private fun plainLayout(fields: List<String>): Layout? {
        val word = withoutBom(fields.getOrElse(wordColumn) { "" })
        if (word.isEmpty() || wordColumn !in fields.indices) return null
        val existing = fields.getOrElse(pinyinColumn) { "" }
        return Layout(input = fields.toList(), w = wordColumn, p = pinyinColumn, has = true,
            insertAt = jsTrim(existing).isNotEmpty() && !matchesCode(existing, word, options.auxSeparator, options.mode == ProcessMode.AUX_STRIP))
    }

    private fun defaultRimeLayout(fields: List<String>): Layout {
        if (wordColumn != 0 || pinyinColumn != 1) {
            if (wordColumn in fields.indices && withoutBom(fields[wordColumn]).isNotEmpty()) {
                val existing = fields.getOrElse(pinyinColumn) { "" }
                return Layout(input = fields.toList(), w = wordColumn, p = pinyinColumn, has = true,
                    insertAt = jsTrim(existing).isNotEmpty() && !matchesCode(existing, withoutBom(fields[wordColumn]), options.auxSeparator))
            }
        }
        if (fields.size > 3) {
            val word = withoutBom(fields[0])
            val code = fields[1]
            if (jsTrim(code).isEmpty() || matchesCode(code, word, options.auxSeparator, options.mode == ProcessMode.AUX_STRIP)) {
                return Layout(standard = true, w = 0, p = 1, has = true)
            }
            return Layout(input = fields.toList(), w = 0, p = 1, has = true)
        }
        if (fields.size == 1 || (fields.size == 2 && NUMBER.matches(fields[1]))) return Layout(standard = true)
        return Layout(input = fields.toList(), w = 0, p = 1, has = true)
    }

    private fun fillRowWeight(original: String, target: Layout, codeAdded: Boolean, validatedWord: String?, knownRow: Row?): String {
        if (sortOriginal) return original
        if (target.has && target.output == null && !target.rimeDefault && target.w == 0 && target.p == 1) {
            val first = original.indexOf('\t')
            val second = if (first < 0) -1 else original.indexOf('\t', first + 1)
            if (second >= 0 && original.indexOf('\t', second + 1) < 0 && NUMBER_COMMENT.matches(original.substring(second + 1))) return original
        }
        var raw = original
        var row = knownRow ?: parseRow(raw)
        val word = withoutBom(row.fields.getOrElse(target.w) { "" })
        if (word != validatedWord && !isValidWord(word)) return raw
        val weight: Int
        var insert = false
        if (target.output != null) {
            if (!target.has && !codeAdded) {
                val fields = row.fields.toMutableList()
                while (fields.size < target.input.size) fields.add("")
                fields.add(target.p ?: 0, "")
                if (fields.isNotEmpty()) fields[0] = withoutBom(fields[0])
                raw = bomPrefix(raw) + fields.joinToString("\t")
                row = parseRow(raw)
            }
            weight = target.output.indexOf("weight")
        } else if (target.rimeDefault) {
            if (target.standard && !codeAdded) {
                val out = row.fields.toMutableList()
                if (out.isNotEmpty()) out[0] = word
                if (out.size < 2) out.add("")
                if (out.size == 2 && NUMBER.matches(jsTrim(out[1]))) out.add(1, "")
                raw = bomPrefix(raw) + out.joinToString("\t")
                row = parseRow(raw)
            }
            weight = 2
        } else {
            if (!target.has && !codeAdded) {
                val out = row.fields.toMutableList()
                out.add((target.p ?: 0).coerceAtMost(out.size), "")
                if (out.isNotEmpty()) out[0] = withoutBom(out[0])
                raw = bomPrefix(raw) + out.joinToString("\t")
                row = parseRow(raw)
            }
            val code = row.fields.getOrElse(target.p ?: -1) { "" }
            if (jsTrim(code).isNotEmpty() && !matchesCode(code, word, options.auxSeparator, options.mode == ProcessMode.AUX_STRIP)) return raw
            if (row.fields.withIndex().any { (index, value) -> index != target.w && index != target.p && NUMBER_COMMENT.matches(value) }) return raw
            weight = maxOf(target.w, target.p ?: 0) + 1
            insert = weight in row.spans.indices && jsTrim(row.fields[weight]).isNotEmpty()
        }
        val current = row.spans.getOrNull(weight)
        val fillWeight = options.weight.toString().ifEmpty { "120" }
        if (current != null) {
            if (insert) { weights++; return raw.substring(0, current.start) + fillWeight + "\t" + raw.substring(current.start) }
            if (jsTrim(row.fields[weight]).isNotEmpty()) return raw
            weights++
            return raw.substring(0, current.start) + fillWeight + raw.substring(current.end)
        }
        weights++
        if (weight == row.fields.size) {
            val end = row.spans.lastOrNull()?.end ?: raw.length
            return raw.substring(0, end) + "\t" + fillWeight + raw.substring(end)
        }
        val out = row.fields.toMutableList()
        while (out.size < weight) out.add("")
        out.add(fillWeight)
        if (out.isNotEmpty()) out[0] = withoutBom(out[0])
        return bomPrefix(raw) + out.joinToString("\t")
    }

    private fun rewriteAuxiliary(raw: String, row: Row, w: Int, p: Int): String {
        val word = withoutBom(row.fields.getOrElse(w) { "" })
        if (word.isEmpty()) return note("缺少词语列", raw)
        val py = row.fields.getOrElse(p) { "" }
        if (jsTrim(py).isEmpty()) return note("无 code", raw)
        val allHan = isAllHan(word)
        val chars = if (allHan) characters(word) else emptyList()
        val out: String
        if (!allHan) {
            if (!isValidWord(word) && !isDigitWord(word, py, options.auxSeparator)) return note("混合非汉字", raw)
            val mixed = analyzeMixedCode(word, py, options.auxSeparator) ?: return note("混合非汉字", raw)
            val cells = mixed.tokenToUnit.filter { it >= 0 }.map { mixed.units[it].text }
            if (!requireAux(cells)) return note("缺辅助码", raw)
            if (!options.replaceAux && mixed.tokens.indices.any { mixed.tokenToUnit[it] >= 0 && mixed.tokens[it].text.contains(options.auxSeparator) }) return note("已有辅助码", raw)
            var index = 0
            out = NOT_SPACE.replace(py) { match ->
                checkActive()
                val unit = mixed.tokenToUnit[index++]
                if (unit < 0) match.value.lowercase(Locale.ROOT) else auxBase(match.value, options.auxSeparator) + options.auxSeparator + table.getValue(mixed.units[unit].text)
            }
        } else {
            val tokens = NOT_SPACE.findAll(py).map { it.value }.toList()
            val bases = tokens.map { auxBase(it, options.auxSeparator) }
            if (tokens.isEmpty() || bases.any { !validSyllable(it) }) return note("拼音列不合法", raw)
            if (chars.size != tokens.size) return note("字音数量不匹配", raw)
            if (!requireAux(chars)) return note("缺辅助码", raw)
            if (!options.replaceAux && tokens.any { it.contains(options.auxSeparator) }) return note("已有辅助码", raw)
            var index = 0
            out = NOT_SPACE.replace(py) {
                checkActive()
                val at = index++
                bases[at] + options.auxSeparator + table.getValue(chars[at])
            }
        }
        coded++; auxAdded++
        return replaceField(raw, row, p, out)
    }

    private fun stripAuxFromRow(raw: String, row: Row, p: Int): String {
        val span = row.spans.getOrNull(p) ?: return raw
        val py = raw.substring(span.start, span.end)
        if (jsTrim(py).isEmpty()) return raw
        val out = STRIP_TOKEN.replace(py) { auxBase(it.value, options.auxSeparator) }
        if (out == py) return raw
        auxStripped++
        return replaceField(raw, row, p, out)
    }

    private fun replacePinyinInRow(raw: String, row: Row, w: Int, p: Int, addAux: Boolean, replaceAux: Boolean): String {
        val span = row.spans.getOrNull(p) ?: return raw
        val word = withoutBom(row.fields.getOrElse(w) { "" })
        val allHan = isAllHan(word)
        val chars = if (allHan) characters(word) else emptyList()
        val py = raw.substring(span.start, span.end)
        val mixed = if (!allHan) analyzeMixedCode(word, py, options.auxSeparator) ?: return note("字音数量不匹配", raw) else null
        val syllables: List<String>
        if (mixed == null) {
            syllables = generateSyllables(word) ?: return note("未识别读音", raw)
            if (addAux && !requireAux(chars)) return note("缺辅助码", raw)
            val tokens = NOT_SPACE.findAll(py).map { it.value }.toList()
            if (tokens.size != chars.size) return note("字音数量不匹配", raw)
            if (tokens.any { !validSyllable(auxBase(it, options.auxSeparator)) }) return note("拼音列不合法", raw)
        } else {
            val readings = MutableList(mixed.units.size) { "" }
            for (ui in mixed.units.indices) if (mixed.units[ui].han) {
                readings[ui] = generateSyllables(mixed.units[ui].text)?.firstOrNull() ?: return note("未识别读音", raw)
            }
            syllables = readings
            if (addAux && !requireAux(mixed.units.filter { it.han }.map { it.text })) return note("缺辅助码", raw)
        }
        var index = 0
        var changed = false
        val out = NOT_SPACE.replace(py) { match ->
            checkActive()
            val tokenIndex = index++
            val unitIndex = mixed?.tokenToUnit?.get(tokenIndex) ?: tokenIndex
            if (unitIndex < 0) match.value.lowercase(Locale.ROOT)
            else {
                val base = auxBase(match.value, options.auxSeparator)
                val suffix = match.value.substring(base.length)
                val reading = syllables[unitIndex]
                val character = mixed?.units?.get(unitIndex)?.text ?: chars[unitIndex]
                val tail = if (suffix.isNotEmpty() && replaceAux || suffix.isEmpty() && addAux) options.auxSeparator + table[character] else suffix
                if (reading != base) changed = true
                reading + tail
            }
        }
        if (out == py) return raw
        coded++
        if (changed) { pyReplaced++; pyAdded++ }
        if (addAux) auxAdded++
        return replaceField(raw, row, p, out)
    }

    private fun generateSyllables(word: String, charUnits: List<String>? = null): List<String>? {
        checkActive()
        val generated = pinyin.generate(word, options.tone, checkActive) ?: return null
        val chars = charUnits ?: characters(word)
        if (generated.size != chars.size || generated.any { !validSyllable(it) }) return null
        return generated.mapIndexed { index, reading ->
            checkActive()
            val best = if (pinyin.isPolyphonic(chars[index])) pinyin.best(chars[index]) else null
            val out = best?.let { KotlinPinyin.format(it, options.tone) } ?: reading
            if (options.specialFormat != null) out.lowercase(Locale.ROOT) else out
        }
    }

    private fun generateMixedCode(word: String, addAux: Boolean, separator: String, aux: String): String? {
        val parts = ArrayList<String>()
        for (unit in segment(word, pinyinOnly = true)) {
            checkActive()
            if (unit.han) {
                var reading = generateSyllables(unit.text)?.firstOrNull() ?: return null
                if (addAux) {
                    if (!requireAux(listOf(unit.text))) return null
                    reading += aux + table.getValue(unit.text)
                }
                parts.add(reading)
            } else {
                val literal = asciiDigits(unit.text).replace(ASCII_UPPER) { it.value.lowercase(Locale.ROOT) }
                if (literal.isNotEmpty()) parts.add(literal)
            }
        }
        return parts.joinToString(separator)
    }

    private fun requireAux(chars: List<String>): Boolean {
        var complete = true
        for (char in chars) {
            checkActive()
            if (!validAux(table[char])) {
                if (missing.add(char) && deferSpecialDiagnostics) deferredEvents.add(KotlinSessionMissingEvent(no, char))
                complete = false
            }
        }
        return complete
    }

    private fun specialConvertLine(raw: String, format: SpecialDictionaryFormat): String {
        no++
        val trimmed = jsTrim(withoutBom(raw))
        if (specialPhase == "header") {
            if (HEADER_END.matches(trimmed)) specialPhase = "body"
            return raw
        }
        if (specialPhase == null) {
            if (trimmed.isEmpty() || trimmed.startsWith('#')) return raw
            if (trimmed == "---" || YAML_DIRECTIVE.containsMatchIn(trimmed)) { specialPhase = "header"; return raw }
            specialPhase = "body"
        }
        if (trimmed.isEmpty() || trimmed.startsWith('#')) return raw
        val flypy = format.alignFlypy
        val separator = if (flypy) "" else format.pinyinSeparator
        val aux = if (flypy) "" else format.auxiliarySeparator
        if (!flypy && separator.isEmpty()) throw ProcessingException("特殊词库列分隔符和音节分隔符不能为空")
        val fields = splitFields(raw).toMutableList()
        val word = withoutBom(fields.getOrElse(wordColumn) { "" })
        if (word.isEmpty()) return note("缺少词语列", raw)
        if (!isValidWord(word)) return note("无汉字可刷拼音", raw)
        val current = fields.getOrElse(pinyinColumn) { "" }
        val mode = if (aux.isNotEmpty()) options.mode else ProcessMode.PINYIN_ONLY
        val addAux = mode == ProcessMode.PINYIN_AND_AUX || mode == ProcessMode.AUX_ONLY
        val replacePinyin = mode != ProcessMode.AUX_ONLY && mode != ProcessMode.AUX_STRIP && options.replacePinyin
        val alignment = if (jsTrim(current).isNotEmpty() && options.replacePinyin && flypy) alignFlypy(word, current) else "mismatch"
        val reason = when {
            alignment == "ambiguous" -> "逐段对齐有歧义，保留原编码"
            alignment == "unsupported" -> "逐段对齐缺读音或超限，保留原编码"
            alignment == "mismatch" && flypy -> "小鹤对齐不匹配，保留原编码"
            else -> "已有拼音保留"
        }
        if (jsTrim(current).isNotEmpty() && (flypy || mode == ProcessMode.PINYIN_ONLY) && (!replacePinyin || alignment != "mismatch")) {
            val before = fields.joinToString("\t")
            val after = finishSpecialFields(fields, format)
            if (before != after) { weights++; if (alignment == "ambiguous" || alignment == "unsupported") note(reason, raw); return after }
            return note(reason, raw)
        }
        if (flypy && jsTrim(current).isNotEmpty()) return note(reason, raw)
        if (jsTrim(current).isEmpty()) {
            if (mode == ProcessMode.AUX_ONLY || mode == ProcessMode.AUX_STRIP) return note("无 code", finishSpecialFields(fields, format))
            val data = if (flypy) generateFlypy(word) else null
            val generated = if (flypy) data?.code else generateMixedCode(word, addAux, separator, aux)
            if (generated == null) {
                if (deferSpecialDiagnostics && addAux) {
                    deferredEvents.add(KotlinSessionSpecialFailureEvent(no, raw, missingSensitive = true))
                    return raw
                }
                return note(if (addAux && missing.isNotEmpty()) "缺辅助码" else "未识别读音", raw)
            }
            while (fields.size <= pinyinColumn) fields.add("")
            fields[pinyinColumn] = generated
            coded++; pyAdded++; if (addAux) auxAdded++
            if (flypy) noteSpecialFlypy(word, data) else noteSpecialPolyphonic(word, generated, format)
            return finishSpecialFields(fields, format, true)
        }
        if (mode == ProcessMode.AUX_STRIP) {
            val output = if (WHITESPACE.matches(separator)) NOT_WHITESPACE.replace(current) { auxBase(it.value, aux) }
                else splitLiteral(current, separator).joinToString(separator) { auxBase(it, aux) }
            if (output != current) { fields[pinyinColumn] = output; auxStripped++ }
            return finishSpecialFields(fields, format)
        }
        val mixed = analyzeMixedCode(word, current, aux, separator) ?: return note("字音数量不匹配", raw)
        if (addAux) {
            if (!requireAux(mixed.units.filter { it.han }.map { it.text })) return note("缺辅助码", raw)
            if (!replacePinyin && !options.replaceAux && mixed.tokens.indices.any { mixed.tokenToUnit[it] >= 0 && mixed.tokens[it].text.contains(aux) }) {
                return note("已有辅助码", finishSpecialFields(fields, format))
            }
        }
        val readings = MutableList(mixed.units.size) { "" }
        if (replacePinyin) for (ui in mixed.units.indices) if (mixed.units[ui].han) {
            readings[ui] = generateSyllables(mixed.units[ui].text)?.firstOrNull() ?: return note("未识别读音", raw)
        }
        var output = current
        var pinyinChanged = false
        var auxChanged = false
        for (ti in mixed.tokens.indices.reversed()) {
            checkActive()
            val ui = mixed.tokenToUnit[ti]
            if (ui < 0) continue
            val token = mixed.tokens[ti]
            val base = if (aux.isNotEmpty()) auxBase(token.text, aux) else token.text
            val suffix = token.text.substring(base.length)
            val reading = if (replacePinyin) readings[ui] else base
            val tail = if (addAux && (suffix.isEmpty() || options.replaceAux)) aux + table[mixed.units[ui].text] else suffix
            if (reading != base) pinyinChanged = true
            if (tail != suffix) auxChanged = true
            output = output.substring(0, token.start) + reading + tail + output.substring(token.end)
        }
        if (output == current) {
            val before = fields.joinToString("\t")
            val after = finishSpecialFields(fields, format)
            if (before != after) { weights++; return after }
            return note("拼音无需变更", raw)
        }
        fields[pinyinColumn] = output; coded++
        if (auxChanged) auxAdded++
        if (pinyinChanged) { pyReplaced++; pyAdded++; noteSpecialPolyphonic(word, output, format) }
        return finishSpecialFields(fields, format)
    }

    private fun finishSpecialFields(fields: MutableList<String>, format: SpecialDictionaryFormat, codeAdded: Boolean = false): String {
        val weight = jsTrim(format.weight)
        if (codeAdded && POSITIVE_INTEGER.matches(weight)) {
            var at = 2
            while (at == format.wordColumn - 1 || at == format.codeColumn - 1) at++
            while (fields.size <= at) fields.add("")
            val existing = jsTrim(fields[at])
            if (existing.isEmpty()) fields[at] = weight
            else if (!NUMBER_COMMENT.matches(existing)) fields.add(weight)
        }
        return fields.joinToString("\t")
    }

    private fun notePolyphonic(word: String, output: String, target: Layout, generated: Boolean) {
        if (!generated) return
        val chars = characters(word)
        if (chars.size < 2) return
        val unique = chars.filter { pinyin.isPolyphonic(it) }.distinct()
        if (unique.isEmpty()) return
        val p = target.p ?: (target.w + 1)
        val code = parseRow(output).fields.getOrElse(p) { "" }
        val allHan = chars.all(::isHan)
        val mixed = if (allHan) null else analyzeMixedCode(word, code, options.auxSeparator) ?: return
        val readings = JSONArray()
        val display: String
        if (mixed != null) {
            val unitToken = mixed.tokenToUnit.withIndex().filter { it.value >= 0 }.associate { it.value to it.index }
            for (ui in mixed.units.indices) {
                checkActive()
                val unit = mixed.units[ui]
                if (!unit.han || !pinyin.isPolyphonic(unit.text)) continue
                val ti = unitToken[ui] ?: -1
                val used = mixed.tokens.getOrNull(ti)?.base.orEmpty()
                readings.put(ordinaryReading(unit.text, ti, used, generated))
            }
            display = mixed.tokens.joinToString(" ") { it.base }
        } else {
            val tokens = SPACE_RUN.split(jsTrim(code)).filter { it.isNotEmpty() }.map { auxBase(it, options.auxSeparator) }
            val valid = tokens.size == chars.size && tokens.all(::validSyllable)
            for (index in chars.indices) if (pinyin.isPolyphonic(chars[index])) {
                checkActive()
                readings.put(ordinaryReading(chars[index], index, if (valid) tokens[index] else "", generated))
            }
            display = if (valid) tokens.joinToString(" ") else ""
        }
        val detail = JSONObject().put("line", no).put("word", word).put("characters", JSONArray(unique)).put("pinyin", display).put("readings", readings)
        if (zipOutputCoordinates) {
            val w = target.w + if ((!target.has || target.insertAt) && p <= target.w) 1 else 0
            val fields = splitFields(output)
            if (w in 0..127 && p in 0..127 && w != p && p < fields.size && withoutBom(fields.getOrElse(w) { "" }) == word) {
                for (index in 0 until readings.length()) {
                    val reading = readings.getJSONObject(index)
                    val replacements = JSONObject()
                    val values = listOf(reading.optString("used")) + jsonStrings(reading.getJSONArray("others"))
                    for (value in values) if (value.isNotEmpty()) replacements.put(value, KotlinPinyin.format(value, options.tone))
                    reading.put("replacementValues", replacements)
                }
                detail.put("zipTarget", JSONObject().put("outputLine", zipOutputLines + 1).put("wordColumn", w + 1)
                    .put("pinyinColumn", p + 1).put("auxSeparator", options.auxSeparator))
            }
        }
        addDetail(word, unique, detail, false)
    }

    private fun canonical(reading: String): String {
        val key = reading.lowercase(Locale.ROOT).replace('v', 'ü')
        canonicalCache[key]?.let { return it }
        val value = KotlinPinyin.canonical(key)
        if (key.length <= 32 && canonicalCache.size < 1024) canonicalCache[key] = value
        return value
    }

    private fun excludedReading(character: String, used: String, generated: Boolean): String {
        var excluded = canonical(used)
        if (generated && used.isNotEmpty()) {
            val best = pinyin.best(character)
            if (best != null && KotlinPinyin.format(best, ToneMode.TONELESS) == used.lowercase(Locale.ROOT).replace('ü', 'v')) excluded = KotlinPinyin.canonical(best)
        }
        return excluded
    }

    private fun ordinaryReading(character: String, index: Int, used: String, generated: Boolean): JSONObject {
        val all = pinyin.weightedReadings(character)
        val excluded = excludedReading(character, used, generated)
        val others = all.filter { KotlinPinyin.canonical(it) != excluded }
        return JSONObject().put("character", character).put("index", index).put("used", used).put("others", JSONArray(others))
            .put("toneUnspecified", used.isNotEmpty() && !generated && all.none { KotlinPinyin.canonical(it) == KotlinPinyin.canonical(used) })
    }

    private fun noteSpecialPolyphonic(word: String, code: String, format: SpecialDictionaryFormat) {
        val units = segment(word, pinyinOnly = true)
        if (units.size < 2 || units.none { it.han && pinyin.isPolyphonic(it.text) }) return
        val mixed = analyzeMixedCode(word, code, format.auxiliarySeparator, format.pinyinSeparator) ?: return
        val unique = units.filter { it.han && pinyin.isPolyphonic(it.text) }.map { it.text }.distinct()
        val readings = JSONArray()
        for (ui in mixed.units.indices) {
            checkActive()
            val unit = mixed.units[ui]
            if (!unit.han || !pinyin.isPolyphonic(unit.text)) continue
            val ti = mixed.tokenToUnit.indexOf(ui)
            if (ti < 0) continue
            val used = mixed.tokens[ti].base
            val excluded = excludedReading(unit.text, used, true)
            val others = ArrayList<String>()
            val unavailable = ArrayList<String>()
            val replacements = JSONObject()
            if (used.isNotEmpty()) replacements.put(used, used)
            for (candidate in pinyin.weightedReadings(unit.text)) {
                if (KotlinPinyin.canonical(candidate) == excluded) continue
                val written = KotlinPinyin.format(candidate, options.tone)
                if (written.isEmpty() || written == used) unavailable.add(candidate)
                else { others.add(candidate); replacements.put(candidate, written) }
            }
            readings.put(JSONObject().put("character", unit.text).put("index", ti).put("used", used).put("others", JSONArray(others))
                .put("toneUnspecified", false).put("replacementValues", replacements).put("unavailableOthers", JSONArray(unavailable)))
        }
        if (readings.length() == 0) return
        val detail = JSONObject().put("line", no).put("word", word).put("characters", JSONArray(unique))
            .put("pinyin", mixed.tokens.joinToString(" ") { it.base }).put("readings", readings)
        addDetail(word, unique, detail, false)
    }

    private fun noteSpecialFlypy(word: String, data: FlypyData?) {
        if (data == null) return
        val hits = ArrayList<String>()
        val display = ArrayList<String>()
        val readings = JSONArray()
        var hanIndex = 0
        for (ui in data.units.indices) {
            checkActive()
            val unit = data.units[ui]
            if (!unit.han) continue
            val usedCode = data.codesByUnit[ui]
            val others = flypyCodes(unit.text).filter { it != usedCode }
            if (usedCode.isNotEmpty() && others.isNotEmpty()) {
                val replacements = JSONObject()
                for (code in listOf(usedCode) + others) replacements.put(code, code)
                hits.add(unit.text)
                readings.put(JSONObject().put("character", unit.text).put("index", hanIndex).put("used", usedCode).put("others", JSONArray(others))
                    .put("toneUnspecified", false).put("replacementValues", replacements).put("unavailableOthers", JSONArray()))
            }
            display.add(usedCode); hanIndex++
        }
        if (readings.length() == 0) return
        val unique = hits.distinct()
        val detail = JSONObject().put("line", no).put("word", word).put("characters", JSONArray(unique))
            .put("pinyin", display.joinToString(" ")).put("readings", readings)
        addDetail(word, unique, detail, true)
    }

    private fun addDetail(word: String, unique: List<String>, detail: JSONObject, flypy: Boolean) {
        polyphonic++
        polyphonicSamples.addLast("第 $no 行 " + (if (flypy) "小鹤双拼：" else "多音字：") + word + "（" + unique.joinToString("、") + "）")
        details.addLast(detail)
    }

    private fun flypyCodes(character: String): List<String> {
        flypyCodeCache[character]?.let { return it }
        checkActive()
        val codes = pinyin.readings(character).flatMap(::flypySyllable).distinct()
        if (flypyCodeCache.size < 4096) flypyCodeCache[character] = codes
        return codes
    }

    private fun alignFlypy(word: String, code: String): String {
        val units = segment(word, pinyinOnly = false)
        if (units.isEmpty() || units.none { it.han } || code.isEmpty()) return "mismatch"
        if (units.size > 256 || word.length > 16384 || code.length > 16384) return "unsupported"
        var work = 0
        fun matchLayout(compact: Boolean): String {
            var positions = linkedMapOf(0 to 1)
            for (unit in units) {
                checkActive()
                val candidates = if (unit.han) flypyCodes(unit.text) else listOf(if (compact) flypyLiteral(unit.text) else unit.text)
                if (candidates.isEmpty()) return "unsupported"
                val next = linkedMapOf<Int, Int>()
                for ((offset, ways) in positions) {
                    val ends = linkedSetOf<Int>()
                    for (candidate in candidates) {
                        if (++work > 65536) return "unsupported"
                        if (work % 256 == 0) checkActive()
                        if (candidate.isEmpty() && !unit.han) ends.add(offset)
                        else if (code.startsWith(candidate, offset)) ends.add(offset + candidate.length)
                    }
                    for (end in ends) next[end] = minOf(2, (next[end] ?: 0) + ways)
                }
                if (next.isEmpty()) return "mismatch"
                positions = next
            }
            return when (positions[code.length] ?: 0) { 0 -> "mismatch"; 1 -> "match"; else -> "ambiguous" }
        }
        val results = mutableListOf(matchLayout(false))
        if (units.any { !it.han && flypyLiteral(it.text) != it.text }) results.add(matchLayout(true))
        return when { "unsupported" in results -> "unsupported"; "ambiguous" in results -> "ambiguous"; "match" in results -> "match"; else -> "mismatch" }
    }

    private fun generateFlypy(word: String): FlypyData? {
        val units = segment(word, pinyinOnly = false)
        if (units.isEmpty() || units.none { it.han } || units.size > 256 || word.length > 16384) return null
        val output = StringBuilder()
        val codes = MutableList(units.size) { "" }
        for (index in units.indices) {
            checkActive()
            val unit = units[index]
            if (unit.han) {
                val code = flypyCodes(unit.text).firstOrNull() ?: return null
                output.append(code); codes[index] = code
            } else output.append(flypyLiteral(unit.text))
        }
        return output.toString().takeIf { it.isNotEmpty() }?.let { FlypyData(it, units, codes) }
    }

    private fun matchesCode(code: String, word: String, aux: String, allowApostrophe: Boolean = false): Boolean {
        if (word.isEmpty()) return false
        val text = jsTrim(code)
        if (isAllHan(word)) {
            val chars = characters(word)
            val tokens = (if (allowApostrophe) STRIP_DELIMITER else SPACE_RUN).split(text).filter { it.isNotEmpty() }
            return tokens.size == chars.size && tokens.all { strictSyllable(auxBase(it, aux)) }
        }
        if (!isValidWord(word)) return false
        return analyzeMixedCode(word, text, aux) != null
    }

    private fun analyzeMixedCode(word: String, code: String, aux: String, tokenDelimiter: String? = null): Mixed? {
        val units = segment(word, pinyinOnly = true)
        val tokens = ArrayList<Token>()
        fun addToken(start: Int, end: Int) {
            val text = code.substring(start, end)
            tokens.add(Token(text, if (aux.isNotEmpty()) auxBase(text, aux) else text, start, end))
        }
        if (!tokenDelimiter.isNullOrEmpty()) {
            if (WHITESPACE.matches(tokenDelimiter)) NOT_WHITESPACE.findAll(code).forEach { addToken(it.range.first, it.range.last + 1) }
            else {
                var at = 0
                while (at <= code.length) {
                    checkActive()
                    val end = code.indexOf(tokenDelimiter, at).let { if (it < 0) code.length else it }
                    if (end > at) addToken(at, end)
                    if (end == code.length) break
                    at = end + tokenDelimiter.length
                }
            }
        } else NOT_SPACE.findAll(code).forEach { addToken(it.range.first, it.range.last + 1) }
        if (tokens.isEmpty() || units.size > 256 || tokens.size > 256) return null
        val memo = HashMap<Int, Path?>()
        fun dfs(ui: Int, ti: Int): Path? {
            checkActive()
            val key = ui * 258 + ti
            if (memo.containsKey(key)) return memo[key]
            var best: Path? = null
            fun consider(candidate: Path?, step: Step, score: Int) {
                if (candidate == null) return
                val total = candidate.score + score
                if (best == null || total > best!!.score) best = Path(total, listOf(step) + candidate.steps)
            }
            if (ui == units.size && ti == tokens.size) { best = Path(0, emptyList()); memo[key] = best; return best }
            if (ui >= units.size || ti > tokens.size) { memo[key] = null; return null }
            val unit = units[ui]
            if (unit.han) {
                if (ti < tokens.size && strictSyllable(tokens[ti].base)) consider(dfs(ui + 1, ti + 1), Step(ui, ti), 10)
            } else {
                val normalized = normalizeLiteral(unit.text)
                if (normalized.isEmpty()) consider(dfs(ui + 1, ti), Step(), 1)
                if (ti < tokens.size) {
                    if (normalized.isNotEmpty() && normalized == normalizeLiteral(tokens[ti].base)) consider(dfs(ui + 1, ti + 1), Step(), 20)
                    if (unit.digit && strictSyllable(tokens[ti].base)) consider(dfs(ui + 1, ti + 1), Step(digit = true), 5)
                }
                if (normalized.isNotEmpty()) {
                    var uj = ui
                    var unitText = ""
                    while (uj < units.size && !units[uj].han) {
                        unitText += normalizeLiteral(units[uj].text); uj++
                        if (unitText.length > 64) break
                        var tokenText = ""
                        for (tk in ti until tokens.size) {
                            checkActive()
                            tokenText += normalizeLiteral(tokens[tk].base)
                            if (tokenText.length > 64) break
                            if (tokenText == unitText && (uj > ui + 1 || tk > ti)) consider(dfs(uj, tk + 1), Step(), 15)
                        }
                    }
                }
            }
            memo[key] = best
            return best
        }
        val result = dfs(0, 0) ?: return null
        val tokenToUnit = IntArray(tokens.size) { -1 }
        var digitPinyin = false
        for (step in result.steps) {
            if (step.unit != null && step.token != null) tokenToUnit[step.token] = step.unit
            if (step.digit) digitPinyin = true
        }
        return Mixed(units, tokens, tokenToUnit, digitPinyin)
    }

    private fun isDigitWord(word: String, code: String, aux: String): Boolean =
        !isValidWord(word) && analyzeMixedCode(word, code, aux)?.digitPinyin == true

    private fun validSyllable(value: String): Boolean {
        validCache[value]?.let { return it }
        var base = removeTone(value).lowercase(Locale.ROOT)
        val result = if (BASIC_SYLLABLE.matches(base)) {
            base = base.replace(TRAILING_TONE, "")
            VOWEL.containsMatchIn(base) || SYLLABIC.matches(base)
        } else false
        if (value.length <= 64 && validCache.size < 4096) validCache[value] = result
        return result
    }

    private fun strictSyllable(value: String): Boolean {
        strictCache[value]?.let { return it }
        val base = removeTone(value).lowercase(Locale.ROOT).replace(TRAILING_TONE, "").replace('ü', 'v')
        val result = validSyllable(value) && STANDARD_SYLLABLE.matches(base)
        if (value.length <= 64 && strictCache.size < 4096) strictCache[value] = result
        return result
    }

    private fun parseRow(raw: String): Row {
        // Android __start never set inputSep: the original JS always takes its Tab branch.
        val spans = ArrayList<Span>()
        var start = 0
        for (index in 0..raw.length) {
            if (index % 4096 == 0) checkActive()
            if (index == raw.length || raw[index] == '\t') { spans.add(Span(start, index)); start = index + 1 }
        }
        return Row(spans, spans.map { raw.substring(it.start, it.end) }.toMutableList())
    }

    private fun replaceField(raw: String, row: Row, p: Int, value: String): String {
        val span = row.spans.getOrNull(p) ?: return raw
        return raw.substring(0, span.start) + value + raw.substring(span.end)
    }

    private fun segment(word: String, pinyinOnly: Boolean): List<UnitPart> {
        val units = ArrayList<UnitPart>()
        val buffer = StringBuilder()
        var bufferDigit = false
        fun flush() {
            if (buffer.isNotEmpty()) {
                val text = buffer.toString()
                units.add(UnitPart(text, false, if (pinyinOnly) DIGITS.matches(text) else bufferDigit))
                buffer.setLength(0); bufferDigit = false
            }
        }
        var index = 0
        while (index < word.length) {
            if (index % 4096 == 0) checkActive()
            val cp = word.codePointAt(index)
            val char = String(Character.toChars(cp))
            index += Character.charCount(cp)
            if (isHan(char)) { flush(); units.add(UnitPart(char, true)) }
            else if (pinyinOnly) { if (PINYIN_LITERAL.matches(char)) buffer.append(char) }
            else {
                val digit = DIGIT.matches(char)
                if (buffer.isNotEmpty() && digit != bufferDigit) flush()
                buffer.append(char); bufferDigit = digit
            }
        }
        flush()
        return units
    }

    companion object {
        private const val JS_WS = "\\s\\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff"
        private val WHITESPACE = Regex("^[${JS_WS}]+$")
        private val NOT_WHITESPACE = Regex("[^${JS_WS}]+")
        private val STRIP_TOKEN = Regex("[^${JS_WS}'’‘]+")
        private val STRIP_DELIMITER = Regex("[${JS_WS}'’‘]+")
        private val NUMBER = Regex("^\\d+(?:\\.\\d+)?$")
        private val NUMBER_COMMENT = Regex("^\\d+(?:\\.\\d+)?(?:[${JS_WS}]+#.*)?$")
        private val POSITIVE_INTEGER = Regex("^[1-9]\\d*$")
        private val NOT_SPACE = Regex("[^ ]+")
        private val SPACE_RUN = Regex(" +")
        private val LINE_END = Regex("\\r\\n|\\r|\\n")
        private val YAML_DIRECTIVE = Regex("^%YAML\\b")
        private val HEADER_END = Regex("^\\.\\.\\.(?:[${JS_WS}]+#.*)?$")
        private val SORT_DECLARATION = Regex("^sort[${JS_WS}]*:[${JS_WS}]*(.*?)[${JS_WS}]*$")
        private val COLUMNS_PREFIX = Regex("^columns[${JS_WS}]*:[${JS_WS}]*")
        private val NESTED_COLUMNS = Regex("^[${JS_WS}]+columns[${JS_WS}]*:")
        private val BLANK_OR_COMMENT = Regex("^[${JS_WS}]*(#.*)?$")
        private val COLUMN_ITEM = Regex("^[${JS_WS}]*-[${JS_WS}]+([^#]*?)(?:[${JS_WS}]+#.*)?$")
        private val LIST_ITEM_PREFIX = Regex("^[${JS_WS}]*-")
        private val COLUMN_NAME = Regex("^[A-Za-z_][A-Za-z0-9_.-]*$")
        private val COMMENT = Regex("[${JS_WS}]+#.*$")
        private val TONES = Regex("[\\u0304\\u0301\\u030c\\u0300]")
        private val TRAILING_TONE = Regex("[0-5]$")
        private val BASIC_SYLLABLE = Regex("^[a-züvê]+[0-5]?$")
        private val VOWEL = Regex("[aeiouüvê]")
        private val SYLLABIC = Regex("^(m|n|ng|hm|hng)$")
        private val STANDARD_SYLLABLE = Regex("^(?:(?:zh|ch|sh|[bpmfdtnlgkhjqxzcsrwy])?(?:a|o|e|ê|ai|ei|ao|ou|an|en|ang|eng|ong|i|ia|ie|iao|iu|ian|in|iang|ing|iong|u|ua|uo|ue|uai|ui|uan|un|uang|ueng|v|ve|van|vn|er)|m|n|ng|hm|hng)$")
        private val DIGITS = Regex("^[0-9０-９]+$")
        private val DIGIT = Regex("^[0-9０-９]$")
        private val PINYIN_LITERAL = Regex("^[A-Za-z0-9０-９]$")
        private val ASCII_UPPER = Regex("[A-Z]")
        private val FULLWIDTH_DIGIT = Regex("[０-９]")
        private val ALL_MARKS = Regex("[\\u0300-\\u036f]")
        private val NOT_ASCII_ALNUM = Regex("[^A-Za-z0-9]")
        private val NOT_NORMALIZED_LITERAL = Regex("[^a-z0-9]")
        private val FLYPY_INITIAL = Regex("^(zh|ch|sh|[bpmfdtnlgkhjqxzcsrwy])")
        private val AUX = Regex("^[a-z]{2}(?:,[a-z]{2})*$", RegexOption.IGNORE_CASE)
        private val ZERO_FLYPY = mapOf("a" to listOf("aa"), "o" to listOf("oo"), "e" to listOf("ee"),
            "ai" to listOf("ai", "ad"), "ei" to listOf("ei", "ew"), "ao" to listOf("ao", "ac"),
            "ou" to listOf("ou", "oz"), "an" to listOf("an", "aj"), "en" to listOf("en", "ef"),
            "ang" to listOf("ah"), "eng" to listOf("eg"), "er" to listOf("er"), "ong" to listOf("os"), "hm" to listOf("hm"), "ng" to listOf("ng"))
        private val FLYPY_FINALS = mapOf("a" to "a", "o" to "o", "e" to "e", "i" to "i", "u" to "u", "v" to "v",
            "ai" to "d", "ei" to "w", "ao" to "c", "ou" to "z", "an" to "j", "en" to "f", "ang" to "h", "eng" to "g", "ong" to "s",
            "ia" to "x", "ie" to "p", "iao" to "n", "iu" to "q", "ian" to "m", "in" to "b", "iang" to "l", "ing" to "k", "iong" to "s",
            "ua" to "x", "uo" to "o", "uai" to "k", "ui" to "v", "uan" to "r", "un" to "y", "uang" to "l", "ue" to "t", "ve" to "t")

        fun detectColumns(example: String, pinyinSeparator: String, auxiliarySeparator: String, alignFlypy: Boolean, pinyin: KotlinPinyin): Pair<Int, Int>? {
            if (example.length > 4096 || (!alignFlypy && (pinyinSeparator.isEmpty() || pinyinSeparator.length > 16 ||
                    pinyinSeparator.any { it == '\t' || it == '\r' || it == '\n' } || auxiliarySeparator.length > 16 ||
                    auxiliarySeparator.any { it == '\t' || it == '\r' || it == '\n' }))) return null
            val lines = example.replace("\r\n", "\n").replace('\r', '\n').split('\n').filter { jsTrim(it).isNotEmpty() }
            if (lines.size != 1 || jsTrim(withoutBom(lines[0])).startsWith('#')) return null
            val fields = splitFields(lines[0].replace("\\t", "\t"))
            if (fields.size !in 2..128) return null
            val words = fields.withIndex().map { it.index to withoutBom(it.value) }.filter { isValidWord(it.second) }
            val helper = KotlinDictionarySession(ProcessOptions(), emptyMap(), pinyin)
            val matches = ArrayList<Pair<Int, Int>>()
            for ((w, word) in words) for (p in fields.indices) {
                if (p == w || jsTrim(fields[p]).isEmpty()) continue
                val match = if (alignFlypy) helper.alignFlypy(word, fields[p]) == "match" else helper.analyzeMixedCode(word, fields[p], auxiliarySeparator, pinyinSeparator) != null
                if (match) { matches.add((w + 1) to (p + 1)); if (matches.size > 1) return null }
            }
            if (matches.size == 1) return matches.single()
            if (words.size != 1) return null
            val empty = ArrayList<Int>()
            for (p in fields.indices) {
                if (p == words[0].first) continue
                if (jsTrim(fields[p]).isEmpty()) empty.add(p)
                else if (!NUMBER.matches(jsTrim(fields[p]))) return null
            }
            return if (empty.size == 1) (words[0].first + 1) to (empty.single() + 1) else null
        }

        private fun characters(value: String): List<String> {
            val out = ArrayList<String>()
            var index = 0
            while (index < value.length) { val cp = value.codePointAt(index); out.add(String(Character.toChars(cp))); index += Character.charCount(cp) }
            return out
        }
        private fun isHan(value: String): Boolean = value.isNotEmpty() && isHanCodePoint(value.codePointAt(0))
        private fun isHanCodePoint(cp: Int): Boolean =
            cp == 0x3007 || cp in 0x3400..0x4dbf || cp in 0x4e00..0x9fff || cp in 0x20000..0x2ebef || cp in 0x30000..0x3134f
        private fun isAllHan(value: String): Boolean {
            var index = 0
            while (index < value.length) {
                val cp = value.codePointAt(index)
                if (!isHanCodePoint(cp)) return false
                index += Character.charCount(cp)
            }
            return true
        }
        // This intentionally mirrors the JS's permissive any-Han predicate, not a new whitelist.
        private fun isValidWord(word: String): Boolean {
            var index = 0
            while (index < word.length) {
                val cp = word.codePointAt(index)
                if (isHanCodePoint(cp)) return true
                index += Character.charCount(cp)
            }
            return false
        }
        private fun isJsWhitespace(char: Char): Boolean = char in "\t\n\u000b\u000c\r \u00a0\u1680\u2028\u2029\u202f\u205f\u3000\ufeff" || char in '\u2000'..'\u200a'
        private fun jsTrim(value: String): String = value.trim(::isJsWhitespace)
        private fun withoutBom(value: String): String = value.removePrefix("\uFEFF")
        private fun bomPrefix(value: String): String = if (value.startsWith('\uFEFF')) "\uFEFF" else ""
        private fun stripComment(value: String): String = value.replace(COMMENT, "")
        private fun unquote(value: String): String = if (value.length >= 2 && value.first() in "'\"" && value.last() == value.first()) value.substring(1, value.lastIndex) else value
        private fun removeTone(value: String): String = Normalizer.normalize(Normalizer.normalize(value, Normalizer.Form.NFD).replace(TONES, ""), Normalizer.Form.NFC)
        private fun asciiDigits(value: String): String = FULLWIDTH_DIGIT.replace(value) { (it.value[0].code - 0xfee0).toChar().toString() }
        private fun normalizeLiteral(value: String): String = asciiDigits(Normalizer.normalize(value, Normalizer.Form.NFD).replace(ALL_MARKS, ""))
            .lowercase(Locale.ROOT).replace('ü', 'v').replace(NOT_NORMALIZED_LITERAL, "")
        private fun flypyLiteral(value: String): String = asciiDigits(value.filterNot(::isJsWhitespace)).replace(NOT_ASCII_ALNUM, "").replace(ASCII_UPPER) { it.value.lowercase(Locale.ROOT) }
        private fun flypySyllable(reading: String): List<String> {
            val base = removeTone(reading).lowercase(Locale.ROOT).replace(TRAILING_TONE, "").replace('ü', 'v')
            ZERO_FLYPY[base]?.let { return it }
            val initial = FLYPY_INITIAL.find(base)?.value ?: return emptyList()
            val final = base.substring(initial.length)
            val finalKey = FLYPY_FINALS[final] ?: return emptyList()
            val first = when (initial) { "zh" -> "v"; "ch" -> "i"; "sh" -> "u"; else -> initial }
            return if (initial in listOf("j", "q", "x", "y") && final == "u") listOf(first + finalKey, first + "v") else listOf(first + finalKey)
        }
        private fun validAux(value: String?): Boolean = value != null && AUX.matches(value)
        private fun auxBase(value: String, aux: String): String = if (aux.isEmpty()) value else value.substringBefore(aux)
        private fun splitFields(value: String): List<String> = splitLiteral(value, "\t")
        private fun splitLiteral(value: String, delimiter: String): List<String> {
            if (delimiter.isEmpty()) return value.map { it.toString() }
            val out = ArrayList<String>()
            var at = 0
            while (true) { val end = value.indexOf(delimiter, at); if (end < 0) { out.add(value.substring(at)); return out }; out.add(value.substring(at, end)); at = end + delimiter.length }
        }
        private fun jsonStrings(array: JSONArray): List<String> = (0 until array.length()).map { array.optString(it) }
    }
}
