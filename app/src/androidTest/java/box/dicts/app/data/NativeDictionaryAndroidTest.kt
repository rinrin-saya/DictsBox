package box.dicts.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Direct JNI row-engine tests, not KotlinProcessingEngine-vs-itself tests.
 * The oracle deliberately uses the asset-only KotlinPinyin constructor: no NativePinyinBridge,
 * no artificial JVM readings, no catch-and-fallback, and no assumption/skip when JNI is absent.
 * Only object keys are canonicalized; array order, optional fields and raw output are significant.
 */
@RunWith(AndroidJUnit4::class)
class NativeDictionaryAndroidTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val referencePinyin by lazy { KotlinPinyin { context.assets.open("kotlin_pinyin.tsv") } }
    private val aux = linkedMapOf(
        "你" to "ab", "好" to "cd", "银" to "ef", "行" to "gh", "重" to "ij",
        "庆" to "kl", "中" to "mn", "国" to "op", "女" to "qr", "儿" to "st",
        "丰" to "sl,af,al", "𠀀" to "uv", "呢" to "wx", "嗯" to "yz", "绿" to "AB",
    )

    private class Sessions(
        val expected: KotlinDictionarySession,
        val actual: NativeDictionarySession,
    ) : AutoCloseable {
        override fun close() = actual.close()
    }

    private data class Line(val raw: String, val delimiter: String)
    private data class Snapshot(val output: String, val report: String, val details: List<String>, val outputLines: Int)

    private fun sessions(
        options: ProcessOptions = ProcessOptions(),
        table: Map<String, String> = aux,
        zip: Boolean = false,
        checkActive: () -> Unit = {},
    ): Sessions {
        val expected = KotlinDictionarySession(options, table, referencePinyin.newWorkerCopy(), checkActive)
        val actual = NativeDictionarySession(context.assets, options, referencePinyin.newWorkerCopy(), checkActive, table)
        expected.zipOutputCoordinates = zip
        actual.zipOutputCoordinates = zip
        return Sessions(expected, actual)
    }

    private fun worker(parent: Sessions, firstLine: Int, deferred: Boolean = false): Sessions {
        val expected = parent.expected.newWorkerSession(firstLine, referencePinyin.newWorkerCopy(), {}, deferred)
        // Worker coordinates are local to its chunk; the ordered writer adds preceding output lines.
        expected.zipOutputCoordinates = parent.expected.zipOutputCoordinates
        return Sessions(expected, parent.actual.newWorkerSession(firstLine, {}, deferred))
    }

    private fun canonicalJson(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(prefix = "{", postfix = "}") {
            JSONObject.quote(it) + ":" + canonicalJson(value.get(it))
        }
        is JSONArray -> (0 until value.length()).joinToString(prefix = "[", postfix = "]") { canonicalJson(value.get(it)) }
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }

    private fun lines(text: String): List<Line> = buildList {
        var start = 0
        for (end in Regex("\\r\\n|\\r|\\n").findAll(text)) {
            add(Line(text.substring(start, end.range.first), end.value))
            start = end.range.last + 1
        }
        if (start < text.length) add(Line(text.substring(start), ""))
    }

    private fun assertState(label: String, pair: Sessions) {
        assertEquals("$label / pending", pair.expected.pendingDetailCount, pair.actual.pendingDetailCount)
        assertEquals("$label / output lines", pair.expected.outputLineCount, pair.actual.outputLineCount)
        assertEquals("$label / complete report", canonicalJson(pair.expected.report()), canonicalJson(pair.actual.report()))
    }

    private fun freeze(pair: Sessions) {
        pair.expected.prepareForChunks()
        pair.actual.prepareForChunks()
    }

    private fun prelude(pair: Sessions, text: String) {
        for (line in lines(text)) {
            assertFalse(pair.expected.isBodyCandidate(line.raw))
            assertFalse(pair.actual.isBodyCandidate(line.raw))
            assertEquals(pair.expected.convertLine(line.raw, line.delimiter), pair.actual.convertLine(line.raw, line.delimiter))
        }
    }

    private fun compareBatch(label: String, pair: Sessions, rows: List<String>): List<String> {
        val expected = rows.map { checkNotNull(pair.expected.convertLine(it)) { "Frozen body returned a buffered header" } }
        // An absent JNI implementation is a test failure, not a reason to use the oracle's output.
        val actual = pair.actual.convertLines(rows.toTypedArray())
        assertEquals("$label / one non-null output per body line", rows.size, actual.size)
        for (index in rows.indices) {
            assertNotNull("$label / null body output $index", actual[index])
            assertEquals("$label / body row $index", expected[index], actual[index])
        }
        assertState(label, pair)
        return actual.toList()
    }

    private fun drain(label: String, pair: Sessions, limit: Int, into: MutableList<String>) {
        require(limit > 0)
        while (pair.expected.pendingDetailCount > 0) {
            val expected = pair.expected.takeDetails(limit)
            val actual = pair.actual.takeDetails(limit)
            assertTrue("$label / drain makes bounded progress", actual.length() in 1..limit)
            assertEquals("$label / detail batch", canonicalJson(expected), canonicalJson(actual))
            repeat(actual.length()) { into.add(canonicalJson(actual.getJSONObject(it))) }
            assertState("$label / drained", pair)
        }
        assertEquals(0, pair.actual.pendingDetailCount)
        assertEquals("$label / empty drain", canonicalJson(pair.expected.takeDetails(limit)), canonicalJson(pair.actual.takeDetails(limit)))
    }

    private fun compareDocument(
        label: String,
        text: String,
        options: ProcessOptions = ProcessOptions(),
        table: Map<String, String> = aux,
        batchSize: Int = 32,
        drainLimit: Int = 256,
        zip: Boolean = true,
        maxBatchUtf16Bytes: Int = Int.MAX_VALUE,
    ): Snapshot = sessions(options, table, zip).use { pair ->
        require(batchSize in 1..1024)
        val input = lines(text)
        val output = StringBuilder()
        val details = ArrayList<String>()
        var at = 0
        while (at < input.size) {
            val line = input[at]
            val candidate = pair.expected.isBodyCandidate(line.raw)
            assertEquals("$label / prelude boundary $at", candidate, pair.actual.isBodyCandidate(line.raw))
            if (candidate) break
            val expected = pair.expected.convertLine(line.raw, line.delimiter)
            val actual = pair.actual.convertLine(line.raw, line.delimiter)
            assertEquals("$label / prelude $at", expected, actual)
            if (actual != null) output.append(actual).append(line.delimiter)
            at++
        }
        if (at < input.size) {
            // Production freezes once, before body chunks. Later ---/columns:/... lines must not
            // be reinterpreted as a new header, even when they start a subsequent native batch.
            freeze(pair)
            while (at < input.size) {
                val start = at
                var bytes = 0L
                while (at < input.size && at - start < batchSize) {
                    val next = (input[at].raw.length.toLong() + input[at].delimiter.length) * 2L
                    if (at > start && bytes + next > maxBatchUtf16Bytes) break
                    bytes += next
                    at++ // One long legal line is allowed to occupy a batch on its own.
                }
                val chunk = input.subList(start, at)
                val converted = compareBatch("$label / $start..${at - 1}", pair, chunk.map { it.raw })
                converted.forEachIndexed { index, value -> output.append(value).append(chunk[index].delimiter) }
                drain(label, pair, drainLimit, details)
            }
        }
        assertState(label, pair)
        drain(label, pair, drainLimit, details)
        assertEquals(pair.expected.takeDeferredEvents(), pair.actual.takeDeferredEvents())
        Snapshot(output.toString(), canonicalJson(pair.actual.report()), details, pair.actual.outputLineCount)
    }

    private fun special(separator: String = "-", auxiliary: String = ";", flypy: Boolean = false,
        wordColumn: Int = 1, codeColumn: Int = 2) = SpecialDictionaryFormat(
        "native-test", "native-test", "native-test", "native-test", wordColumn, codeColumn,
        separator, auxiliary, weight = "77", alignFlypy = flypy,
    )

    @Test fun fourModesBothTonesReplaceFlagsAndOutputDelimitersMatchPureKotlin() {
        val text = "\uFEFF# prelude\r\n\n" +
            "\uFEFF你好\tni;old  hao;old\t5 # kept\textra\r\n" +
            "银行\t\t9\r重庆\tzhong;zz qing;yy\t\n女儿\tnu er\t3\n" +
            "A你好1\ta ni;old hao;old 1\t6\n你好ABC１２\t\n你ABC１２好\tni ABC12 hao\t5\n" +
            "𠀀好\t\n丰\tfeng\t5\n龘\t\n1\tyi\t\n１\tyi\t\n١\tyi\t\n" +
            "plain\tinvalid\n\tni\n# body comment\n你\n你好\n"
        for (mode in ProcessMode.entries) for (tone in ToneMode.entries) {
            for (replaceAux in listOf(false, true)) for (replacePinyin in listOf(false, true)) {
                for (delimiter in OutputDelimiter.entries) {
                    val options = ProcessOptions(mode = mode, tone = tone, replaceAux = replaceAux,
                        replacePinyin = replacePinyin, outputDelimiter = delimiter)
                    compareDocument("matrix $options", text, options)
                }
            }
        }
    }

    @Test fun rimeLayoutsWeightsColumnsAndRawSpansMatchWithoutReserializingUntouchedFields() {
        val cases = listOf(
            "default" to ("---\r\nname: default\n...\r你好\t5\n银行\n你好\t6N\n你好\t１２\n你好\t١٢\n你好\t١٢.٥\n" to ProcessOptions()),
            "inline padded" to ("---\ncolumns: [text, code, weight, stem]\n...\n你好\tni hao\n银行\t\t\tstem\t# tail\n" to ProcessOptions()),
            "block reordered" to ("%YAML 1.2\r\n---\ncolumns:\r  - weight\n  - text\r\n  - stem\n  - code\n... # end\n7\t你好\tstem\tni;old  hao;old\t# tail\n\t银行\tstem\t\n" to ProcessOptions()),
            "missing code" to ("---\ncolumns: [text, weight, stem]\n...\n你好\t5\tstem\t# kept\n银行\t9\tstem\n" to ProcessOptions()),
            "block appended code" to ("---\r\ncolumns:\n  - text\r\n  # kept\n  - weight\r...\n银行\t5\n" to ProcessOptions()),
            "original" to ("---\nsort: 'original' # keep\n...\n你好\n你好\tni;old hao;old\t\n银行\n" to ProcessOptions()),
            "custom third code" to ("你好\t5\n你好\t5\tni;old hao;old\t# tail\n" to ProcessOptions(pinyinColumn = 3)),
            "code before word" to ("5\t你好\nni;old hao;old\t你好\t7 # kept\n\t银行\t\n" to ProcessOptions(wordColumn = 2, pinyinColumn = 1)),
            "numeric boundaries" to ("---\ncolumns: [text, code, weight]\n...\n1\tyi\t\n１\tyi\t\n١\tyi\t\n你好\tni hao\t１２ # kept\n你好\tni hao\t١٢ # kept\n你好\tni hao\t١٢.٥\n" to ProcessOptions()),
        )
        for ((name, fixture) in cases) for (mode in ProcessMode.entries) for (tone in ToneMode.entries) {
            compareDocument(name, fixture.first, fixture.second.copy(mode = mode, tone = tone, weight = 73), batchSize = 2)
        }
        // The 1..128 option/ZIP-edit limit is NOT a limit on a declared Rime schema.
        val wideColumns = (0 until 128).map { "f$it" } + listOf("text", "code", "weight")
        val wideRow = (List(128) { "metadata-$it" } + listOf("银行", "", "9 # kept")).joinToString("\t")
        val wideText = "---\ncolumns: [" + wideColumns.joinToString(", ") + "]\n...\n" + wideRow + "\n"
        for (mode in ProcessMode.entries) for (tone in ToneMode.entries) {
            val wide = compareDocument("131 declared columns $mode $tone", wideText,
                ProcessOptions(mode = mode, tone = tone), batchSize = 1)
            if (mode == ProcessMode.PINYIN_ONLY || mode == ProcessMode.PINYIN_AND_AUX) {
                assertEquals(1, wide.details.size)
                assertFalse("Out-of-range columns cannot be exposed as editable ZIP coordinates",
                    JSONObject(wide.details.single()).has("zipTarget"))
            }
        }
        val raw = "\uFEFF你好\tni;old  hao;old\t5 # kept\textra"
        val result = compareDocument("span anchor", raw + "\r\n" + raw + "\r" + raw + "\n" + raw,
            ProcessOptions(mode = ProcessMode.AUX_ONLY))
        val rewritten = "\uFEFF你好\tni;ab  hao;cd\t5 # kept\textra"
        assertEquals(rewritten + "\r\n" + rewritten + "\r" + rewritten + "\n" + rewritten, result.output)
        assertEquals(4, JSONObject(result.report).getInt("auxAdded"))
    }

    @Test fun androidUnicodeDigitsAndNumberCommentsMatchPlainAndRimeWeightPaths() {
        val nel = "\u0085"
        val numbers = listOf("12", "１２", "١٢", "１２.５", "١٢.٥", "１٢.３٤")
        val weights = numbers.flatMap { number ->
            listOf(number, "$number # kept", "$number$nel# kept", "$number\u00a0# kept",
                "$nel$number", "$number$nel", "$number$nel# first${nel}tail")
        } + listOf("１２．５", "١٢٫٥") // Non-ASCII decimal separators are not the regex's literal dot.
        val body = buildString {
            for (weight in weights) {
                append("你好\t$weight\n") // Default Rime NUMBER chooses the two-column weight layout.
                append("你好\tni hao\t$weight\n") // Three-column NUMBER_COMMENT fast path.
                append("你好\tni hao\t$weight\tstem\n") // Non-fast-path scan must agree.
                append("你好\t\t$weight\n") // Newly generated code must not displace an existing weight.
            }
            append("１\tyi\t\n١\tyi\t\n") // Unicode weight digits do not expand the word grammar.
        }
        val headers = listOf(
            "plain" to "",
            "default Rime" to "---\nname: unicode-number-regression\n...\n",
            "declared Rime" to "---\ncolumns: [text, code, weight]\n...\n",
        )
        for ((name, header) in headers) for (mode in ProcessMode.entries) for (tone in ToneMode.entries) {
            compareDocument("Nd/NUMBER_COMMENT $name $mode $tone", header + body,
                ProcessOptions(mode = mode, tone = tone), batchSize = 32)
        }
        // ICU \s includes NEL before '#', but its default dot does not cross a NEL inside the comment.
        // The latter negative case above must use Android Kotlin's exact regex result, not a new parser.
        val kept = "你好\tni hao\t１２.５${nel}# kept\n"
        assertEquals(kept, compareDocument("NEL weight comment anchor", kept,
            ProcessOptions(mode = ProcessMode.PINYIN_ONLY)).output)
    }

    @Test fun supplementaryDecimalDigitsKeepWeightParsingIndependentOfUtf16Parity() {
        val zero = String(Character.toChars(0x1D7CE)) // Mathematical bold zero: Nd, two UTF-16 units.
        val one = String(Character.toChars(0x1D7CF))
        val osmanyaZero = String(Character.toChars(0x104A0))
        val longTail = zero.repeat(257)
        val weights = listOf(
            zero, zero + one, osmanyaZero + one, "1" + zero + one,
            zero + "." + one, "1" + zero + "." + one + zero,
            "1" + longTail, "1" + longTail + "." + zero,
            "1" + longTail + "\u0085# kept", zero + "\u00a0# kept",
            "1" + zero + ".", "." + zero, zero + "．" + one,
        )
        val body = buildString {
            for (weight in weights) {
                append("你好\t$weight\n")
                append("你好\tni hao\t$weight\n")
                append("你好\tni hao\t$weight\tstem\n")
                append("银行\t\t$weight\n")
            }
        }
        val headers = listOf(
            "plain" to "",
            "default Rime" to "---\n...\n",
            "declared Rime" to "---\ncolumns: [text, code, weight]\n...\n",
        )
        for ((name, header) in headers) for (mode in ProcessMode.entries) for (tone in ToneMode.entries) {
            compareDocument("supplementary Nd $name $mode $tone", header + body,
                ProcessOptions(mode = mode, tone = tone), batchSize = 7)
        }
        // Supplementary digits after one ASCII unit visit only odd UTF-16 offsets. This is an
        // output/report parity check for that scan, not proof of interrupt timing inside a regex.
        val existing = "你好\tni hao\t1$longTail\n"
        assertEquals(existing, compareDocument("odd UTF-16 weight anchor", existing,
            ProcessOptions(mode = ProcessMode.PINYIN_ONLY)).output)
    }

    @Test fun specialWeightPositiveIntegerUsesAsciiFirstDigitAndSupplementaryNdTail() {
        val zero = String(Character.toChars(0x1D7CE))
        val one = String(Character.toChars(0x1D7CF))
        val longTail = zero.repeat(257)
        val weights = listOf(
            "1" + zero, "9" + zero + one, "1" + longTail, " 1" + zero + " ",
            zero, one + zero, "0" + zero, "1" + zero + "." + one, "1" + zero + "\u0085",
        )
        val body = "银行\t\n你好\t\t\n你好\t\t5\n你好\t\t１２\n" +
            "你好\t\t$zero\n你好\t\t1$zero\u0085# kept\n你好\t\tstem\n你好\tni-hao\t\n"
        // Direct session protocol only: UI/ProcessingEngine validation may reject these weight
        // strings via toIntOrNull. Do not normalize them or replace Android's [1-9]\\d* oracle.
        for ((index, weight) in weights.withIndex()) for (mode in ProcessMode.entries) for (tone in ToneMode.entries) {
            compareDocument("special supplementary weight[$index] $mode $tone", body,
                ProcessOptions(mode = mode, tone = tone, specialFormat = special().copy(weight = weight)), batchSize = 3)
        }
        val generatedWeight = "1" + zero
        val accepted = compareDocument("supplementary positive weight anchor", "你\t\n",
            ProcessOptions(mode = ProcessMode.PINYIN_ONLY, specialFormat = special().copy(weight = generatedWeight)))
        assertEquals(generatedWeight, accepted.output.removeSuffix("\n").split('\t')[2])
        val rejected = compareDocument("non-ASCII first weight digit", "你\t\n",
            ProcessOptions(mode = ProcessMode.PINYIN_ONLY, specialFormat = special().copy(weight = one + zero)))
        assertEquals(2, rejected.output.removeSuffix("\n").split('\t').size)
    }

    @Test fun nelRegexWhitespaceDoesNotExpandExplicitJsTrimOrCommentDetection() {
        val nel = "\u0085"
        // Unlike ICU regex \s, KotlinDictionarySession.isJsWhitespace deliberately excludes NEL.
        val notBlankOrComment = "$nel\n${nel}# not-a-comment\n"
        val classified = compareDocument("NEL is not jsTrim whitespace", notBlankOrComment,
            ProcessOptions(mode = ProcessMode.PINYIN_ONLY))
        assertEquals(notBlankOrComment, classified.output)
        assertEquals(2, JSONObject(classified.report).getJSONObject("counts").getInt("混合非汉字"))
        val body = listOf(
            "你好\t$nel\t5", "你好\tni hao\t$nel", "你好\t${nel}ni hao$nel\t5",
            "${nel}你好\tni hao\t5", "你好$nel\tni hao\t5",
            "你好\tni hao\t${nel}１２", "你好\tni hao\t１２$nel", "你好\tni hao\t${nel}# kept",
        ).joinToString("\n")
        for (header in listOf("", "---\n...\n", "---\ncolumns: [text, code, weight]\n...\n")) {
            for (mode in ProcessMode.entries) {
                compareDocument("NEL raw fields $mode", header + body, ProcessOptions(mode = mode), batchSize = 3)
            }
        }
    }

    @Test fun auxiliaryStripUsesIcuWhitespaceTokensWithoutLosingNelOrOtherSeparators() {
        val nel = "\u0085"
        val whitespace = listOf(nel, "\u00a0", "\u000b", "\u000c", "\u2003")
        val body = buildString {
            for (separator in whitespace) {
                append("你好\tni;aa${separator}hao;bb\t１２${nel}# kept\n")
                append("你好\t${separator}ni;aa${separator}${separator}hao;bb$separator\t١٢.٥\n")
                append("你好\tni;aa${separator}'${separator}hao;bb\t5\n")
                append("你好\t???;aa${separator}invalid;bb\t5\n")
            }
            append("你好\t$nel\t5\n")
        }
        val strip = ProcessOptions(mode = ProcessMode.AUX_STRIP)
        for (header in listOf("", "---\n...\n", "---\ncolumns: [text, code, weight]\n...\n")) {
            compareDocument("AUX_STRIP ICU token whitespace", header + body, strip, batchSize = 7)
        }
        // Both separators select the special-format WHITESPACE / NOT_WHITESPACE branch on Android.
        for (separator in listOf(" ", nel)) {
            compareDocument("special AUX_STRIP ICU token whitespace", body,
                strip.copy(specialFormat = special(separator, ";")), batchSize = 7)
        }
        val result = compareDocument("NEL strip anchor", "你好\tni;aa${nel}hao;bb\t１２${nel}# kept\n", strip)
        assertEquals("你好\tni${nel}hao\t１２${nel}# kept\n", result.output)
        assertEquals(1, JSONObject(result.report).getInt("auxStripped"))
    }

    @Test fun unicodeNormalizationRootLowercaseAndSupplementaryHanUseAndroidOracle() {
        val rows = listOf(
            "女儿\tnǚ ér\t5", "女儿\tnu\u0308\u030c e\u0301r\t5", "女儿\tNÜ3 ER2\t5",
            "呢好\tê̄ hao3\t5", "呢好\te\u0302\u0304 hao3\t5", "呢好\tÊ2 HAO3\t5",
            "你\tń\t5", "你\tn\u0301\t5", "你\tḿ\t5", "你\tm\u0301\t5",
            "女儿\tnu\u0308\u030c;old e\u0301r;old\t5", "你好\tni\u030c  ha\u030co\t5",
            // The literal matcher normalizes these to ASCII, but the rewritten token retains
            // Locale.ROOT lowercase expansion/context (İ -> i + dot, AΣ -> aς).
            "你I好\tni İ hao\t5", "你A好\tni AΣ hao\t5", "你AS好\tni AΣS hao\t5",
            "你好\tİ ΟΣ\t5", "你好\t???;aa'invalid;bb’xxx;cc\t5",
            "你ABC１２好\tni ABC12 hao\t5", "你12好\tni yi er hao\t5",
            "你１２好\tni 12 hao\t5", "𠀀好\t\t5", "𠀀好\thē hao\t5",
            "你𠀀ABC１２好\t\t5", "plainİΟΣ\tinvalid\t5",
        )
        val text = "---\ncolumns: [text, code, weight]\n...\n" + rows.joinToString("\n")
        for (mode in ProcessMode.entries) for (tone in ToneMode.entries) for (replace in listOf(false, true)) {
            compareDocument("Unicode $mode $tone replace=$replace", text,
                ProcessOptions(mode = mode, tone = tone, replacePinyin = replace), batchSize = 7)
        }
    }

    @Test fun specialSeparatorsFlypyAndCustomColumnsMatchReportsAndDetails() {
        val formats = listOf(special(), special("|", ":"), special(" ", ";"), special("", "", flypy = true))
        for (format in formats) {
            val sep = format.pinyinSeparator
            val suffix = format.auxiliarySeparator
            val current = if (format.alignFlypy) "ybxk" else "yin${suffix}old${sep}hang${suffix}old"
            val text = "---\r\nname: native-test\n...\n" +
                "银行\t$current\t5\n银行\t\n重庆\t\n你好ABC１２!\t\n" +
                "女儿\t\n𠀀好\t\n龘\t\n你好\tunknown\t\n" +
                "你好\tni${suffix}old${sep}${sep}hao${suffix}old\t3\n" +
                "你I好\tni${sep}İ${sep}hao\t5\nplain\tinvalid\n"
            for (mode in ProcessMode.entries) for (tone in ToneMode.entries) {
                for (replaceAux in listOf(false, true)) for (replacePinyin in listOf(false, true)) {
                    val options = ProcessOptions(mode = mode, tone = tone, replaceAux = replaceAux,
                        replacePinyin = replacePinyin, specialFormat = format)
                    compareDocument("special $options", text, options, batchSize = 3)
                }
            }
        }
        val reordered = special("||", "::", wordColumn = 2, codeColumn = 1)
        for (mode in ProcessMode.entries) {
            compareDocument("special reordered $mode", "\t银行\t\nni::old||hao::old\t你好\t5\n",
                ProcessOptions(mode = mode, wordColumn = 2, pinyinColumn = 1, specialFormat = reordered, replacePinyin = true))
        }
        // Existing Flypy codes are preserved, including unsupported/ambiguous alignment paths.
        val longWord = "你".repeat(257)
        compareDocument("flypy alignment limits", "银行\tybxk\n银行\tybhh\n银行\tYBXK\n银行\tunknown\n$longWord\tunknown\n",
            ProcessOptions(mode = ProcessMode.PINYIN_ONLY, specialFormat = special("", "", true), replacePinyin = true))
    }

    @Test fun differentNativeBatchSizesAndDrainSchedulesAreEquivalentIncludingLongLineAndBodyHeaders() {
        val text = buildString {
            append("# prelude\r\n---\ncolumns:\r\n  - text\n  - weight\r...\n")
            repeat(321) { index ->
                if (index == 33) append("---\ncolumns: [weight, text]\n...\n")
                if (index == 64) append("你\t5\t" + "x".repeat(40 * 1024) + "𠀀\n")
                append("银行\t$index")
                append(when (index % 3) { 0 -> "\r\n"; 1 -> "\r"; else -> "\n" })
            }
        }
        val options = ProcessOptions(mode = ProcessMode.PINYIN_ONLY, tone = ToneMode.TONELESS)
        val baseline = compareDocument("single rows", text, options, batchSize = 1, drainLimit = 1)
        assertEquals(321, baseline.details.size)
        for ((batch, limit) in listOf(7 to 7, 32 to 256, 64 to 13, 1024 to 256)) {
            val actual = compareDocument("batch=$batch drain=$limit", text, options, batchSize = batch, drainLimit = limit,
                maxBatchUtf16Bytes = if (batch == 32) 32 * 1024 else Int.MAX_VALUE)
            assertEquals(baseline, actual)
        }
    }

    @Test fun singleLineEntryPointFreezesAutomaticallyAndMatchesNativeBatches() {
        val text = "---\ncolumns: [text, weight]\n...\n银行\t5\n---\ncolumns: [text, code]\n...\n重庆\t7\n"
        val options = ProcessOptions(mode = ProcessMode.PINYIN_ONLY)
        val batched = compareDocument("batched entry point", text, options, batchSize = 2)
        sessions(options, zip = true).use { pair ->
            val output = StringBuilder()
            var body = false
            for (line in lines(text)) {
                if (!body && pair.expected.isBodyCandidate(line.raw)) {
                    body = true
                    pair.expected.prepareForChunks()
                    // Native convertLine, unlike the batch oracle, must freeze its own prelude.
                }
                val expected = pair.expected.convertLine(line.raw, line.delimiter)
                val actual = pair.actual.convertLine(line.raw, line.delimiter)
                assertEquals(expected, actual)
                if (actual != null) output.append(actual).append(line.delimiter)
            }
            assertTrue(body)
            assertState("single entry point", pair)
            val details = ArrayList<String>()
            drain("single entry point", pair, 1, details)
            assertEquals(batched, Snapshot(output.toString(), canonicalJson(pair.actual.report()), details, pair.actual.outputLineCount))
        }
    }

    @Test fun defaultAndZeroDetailDrainsKeepAllCountsAndOrderedRecords() {
        sessions(ProcessOptions(mode = ProcessMode.PINYIN_ONLY, tone = ToneMode.TONELESS), zip = true).use { pair ->
            freeze(pair)
            compareBatch("300 details", pair, List(300) { "银行" })
            assertEquals(300, pair.actual.pendingDetailCount)
            assertEquals(300, pair.actual.report().getInt("polyphonic"))
            for (limit in listOf(-1, 0)) {
                assertEquals(canonicalJson(pair.expected.takeDetails(limit)), canonicalJson(pair.actual.takeDetails(limit)))
                assertEquals(300, pair.actual.pendingDetailCount)
            }
            val firstExpected = pair.expected.takeDetails()
            val firstActual = pair.actual.takeDetails()
            assertEquals(256, firstActual.length())
            assertEquals(canonicalJson(firstExpected), canonicalJson(firstActual))
            assertState("first default drain", pair)
            assertEquals(44, pair.actual.pendingDetailCount)
            val tail = pair.actual.takeDetails()
            assertEquals(canonicalJson(pair.expected.takeDetails()), canonicalJson(tail))
            assertEquals(44, tail.length())
            assertEquals(300, tail.getJSONObject(43).getInt("line"))
            assertEquals(300, tail.getJSONObject(43).getJSONObject("zipTarget").getInt("outputLine"))
            assertState("fully drained", pair)
            assertEquals(0, pair.actual.takeDetails().length())
            assertEquals(0, pair.actual.report().getJSONArray("polyphonicSamples").length())
            assertEquals(300, pair.actual.report().getInt("polyphonic"))
        }
    }

    @Test fun rewrittenHeaderZipCoordinatesAndDiagnosticsHaveNonVacuousAnchors() {
        val result = compareDocument("ZIP coordinates", "---\ncolumns:\n  - text\n  - weight\n...\n银行\t5\n重庆\t9\n",
            ProcessOptions(mode = ProcessMode.PINYIN_ONLY, tone = ToneMode.TONELESS), batchSize = 1)
        assertEquals(2, result.details.size)
        val detail = JSONObject(result.details.first())
        assertEquals(6, detail.getInt("line"))
        val target = detail.getJSONObject("zipTarget")
        assertEquals(7, target.getInt("outputLine")) // One inserted '- code' header line.
        assertEquals(1, target.getInt("wordColumn"))
        assertEquals(3, target.getInt("pinyinColumn"))
        assertEquals(";", target.getString("auxSeparator"))
        assertTrue(detail.getJSONArray("readings").getJSONObject(0).getJSONObject("replacementValues").length() > 0)

        val rewritten = compareDocument("replacement counters", "你好\tni;old hao;old\t5\n银行\n",
            ProcessOptions(replacePinyin = true))
        assertTrue(JSONObject(rewritten.report).getInt("pyReplaced") > 0)
        assertTrue(JSONObject(rewritten.report).getInt("pyAdded") > 0)
        assertTrue(JSONObject(rewritten.report).getInt("auxAdded") > 0)
        assertTrue(JSONObject(rewritten.report).getInt("polyphonic") > 0)

        val missing = compareDocument("invalid/missing aux", "你好\tni hao\t5\n你好\tni hao\t5\n",
            ProcessOptions(mode = ProcessMode.AUX_ONLY), table = mapOf("你" to "a"))
        assertEquals("[\"你\", \"好\"]", canonicalJson(JSONObject(missing.report).getJSONArray("missing")))
        assertEquals(2, JSONObject(missing.report).getJSONObject("counts").getInt("缺辅助码"))
        val samples = compareDocument("sample cap", List(100) { "plain\tinvalid-$it" }.joinToString("\n"),
            ProcessOptions(mode = ProcessMode.AUX_ONLY), batchSize = 32)
        assertEquals(100, JSONObject(samples.report).getJSONObject("counts").getInt("混合非汉字"))
        assertEquals(60, JSONObject(samples.report).getJSONArray("samples").length())
    }

    @Test fun workerClonesKeepFirstLineIndependentStateAndLiveBeyondParentClose() {
        sessions(ProcessOptions(mode = ProcessMode.PINYIN_ONLY), zip = true).use { parent ->
            prelude(parent, "---\ncolumns: [text, weight]\n...\n")
            freeze(parent)
            val parentReport = canonicalJson(parent.actual.report())
            worker(parent, 37).use { first ->
                worker(parent, 401).use { second ->
                    compareBatch("second finishes first", second, listOf("重庆\t9", "---", "columns: [text, code]", "..."))
                    compareBatch("first independent", first, listOf("银行\t5"))
                    val record = first.actual.report().getJSONArray("polyphonicDetails").getJSONObject(0)
                    assertEquals(37, record.getInt("line"))
                    assertEquals(1, record.getJSONObject("zipTarget").getInt("outputLine"))
                    assertEquals(parentReport, canonicalJson(parent.actual.report()))
                    parent.actual.close()
                    parent.actual.close()
                }
                // Both parent and sibling have released their handles; shared immutable data must survive.
                compareBatch("surviving clone", first, listOf("银行\t7", "# kept", ""))
                assertEquals(40, first.actual.report().getInt("no"))
                val details = ArrayList<String>()
                drain("surviving clone", first, 1, details)
                assertEquals(listOf(37, 38), details.map { JSONObject(it).getInt("line") })
            }
        }
    }

    @Test fun deferredSpecialEventsPreserveOrderLineNumbersAndDrainExactlyOnce() {
        val options = ProcessOptions(specialFormat = special())
        sessions(options, table = mapOf("银" to "ef", "行" to "gh")).use { parent ->
            freeze(parent)
            worker(parent, 2049, deferred = true).use { child ->
                val unknownHan = String(Character.toChars(0x3134F))
                compareBatch("deferred special", child, listOf("你好\t", "$unknownHan\t", "plain\tinvalid", "银行\t", "你好\tni;old-hao;old"))
                val expected = child.expected.takeDeferredEvents()
                val actual = child.actual.takeDeferredEvents()
                assertEquals(expected, actual)
                assertTrue(actual.any { it is KotlinSessionMissingEvent })
                assertTrue(actual.any { it is KotlinSessionCountEvent })
                assertTrue(actual.any { it is KotlinSessionSampleEvent })
                assertTrue(actual.any { it is KotlinSessionSpecialFailureEvent && it.line == 2049 && it.missingSensitive })
                assertEquals(emptyList<KotlinSessionEvent>(), child.actual.takeDeferredEvents())
                assertEquals(emptyList<KotlinSessionEvent>(), child.expected.takeDeferredEvents())
                assertState("event drain does not consume details", child)
                drain("deferred special details", child, 1, ArrayList())
            }
        }
    }

    @Test fun workerCancellationCallbackIsIndependentOfItsParent() {
        sessions(ProcessOptions(mode = ProcessMode.PINYIN_ONLY)).use { parent ->
            freeze(parent)
            var cancelled = false
            val cancellation = CancellationException("worker-only cancellation")
            val checkWorker: () -> Unit = { if (cancelled) throw cancellation }
            val expected = parent.expected.newWorkerSession(91, referencePinyin.newWorkerCopy(), checkWorker, false)
            parent.actual.newWorkerSession(91, checkWorker, false).use { child ->
                cancelled = true
                assertSame(cancellation, expectFailure<CancellationException> { expected.convertLine("银行") })
                assertSame(cancellation, expectFailure<CancellationException> { child.convertLines(arrayOf("银行")) })
                assertSame(cancellation, expectFailure<CancellationException> { child.report() })
                assertSame(cancellation, expectFailure<CancellationException> { child.takeBodyDetailsJsonl() })
                compareBatch("parent still active", parent, listOf("银行"))
                child.close()
                child.close()
            }
        }
    }

    @Test fun nonZipWorkerJsonlDrainIsBoundedLosslessAndCanMixWithLegacyDrain() {
        val unusualWord = "银\"行\\" + 1.toChar() + "😀"
        sessions(ProcessOptions(mode = ProcessMode.PINYIN_ONLY), zip = false).use { parent ->
            expectFailure<IllegalArgumentException> { parent.actual.takeBodyDetailsJsonl() }
            freeze(parent)
            // A frozen coordinator still owns a prefix handle and cannot use the worker API.
            expectFailure<IllegalArgumentException> { parent.actual.takeBodyDetailsJsonl() }
            worker(parent, 1).use { child ->
                compareBatch("worker JSONL details", child, listOf("银行", unusualWord, "重庆", "银行"))
                assertEquals(4, child.actual.pendingDetailCount)
                val reportBeforeNoOpDrains = canonicalJson(child.actual.report())
                assertEquals("zero item limit consumes nothing", "", child.actual.takeBodyDetailsJsonl(0, 8))
                assertEquals("negative item limit consumes nothing", "", child.actual.takeBodyDetailsJsonl(-1, 8))
                assertEquals("zero byte budget consumes nothing", "", child.actual.takeBodyDetailsJsonl(1, 0))
                assertEquals("negative byte budget consumes nothing", "", child.actual.takeBodyDetailsJsonl(1, -1))
                assertEquals(4, child.actual.pendingDetailCount)
                assertEquals(reportBeforeNoOpDrains, canonicalJson(child.actual.report()))
                val firstExpected = child.expected.takeDetails(1)
                val firstActual = child.actual.takeDetails(1)
                assertEquals(canonicalJson(firstExpected), canonicalJson(firstActual))
                assertState("legacy drain before JSONL", child)

                // Even an 8-byte batch budget must return one whole first record.
                val encoded = child.actual.takeBodyDetailsJsonl(limit = 8, maxUtf16Bytes = 8)
                assertTrue("JSONL batch ends at a record boundary", encoded.endsWith("\n"))
                assertFalse("JSONL batch has no blank records", encoded.contains("\n\n"))
                assertEquals("one complete oversized record", 1, encoded.count { it == '\n' })
                val records = encoded.dropLast(1).split('\n')
                val expected = child.expected.takeDetails(records.size)
                assertEquals(records.size, expected.length())
                records.forEachIndexed { index, record ->
                    assertEquals(canonicalJson(expected.getJSONObject(index)), canonicalJson(JSONObject(record)))
                }
                val returnedWord = JSONObject(records.single()).getString("word")
                assertEquals(unusualWord, returnedWord)
                val slash = 92.toChar()
                assertTrue("quote is JSON escaped", encoded.contains(slash.toString() + "\""))
                assertTrue("backslash is JSON escaped", encoded.contains(slash.toString() + slash))
                assertTrue("control character is JSON escaped", encoded.contains(slash.toString() + "u0001"))
                assertTrue("supplementary characters keep escaped surrogate pairs", encoded.contains(slash.toString() + "ud83d" + slash + "ude00"))
                assertState("JSONL drain keeps readings and samples synchronized", child)

                val tailExpected = child.expected.takeDetails(1)
                val tailActual = child.actual.takeDetails(1)
                assertEquals(canonicalJson(tailExpected), canonicalJson(tailActual))
                assertState("legacy drain after JSONL", child)
                assertEquals(4, child.actual.report().getInt("polyphonic"))
                assertEquals(1, child.actual.pendingDetailCount)
                val finalJsonl = child.actual.takeBodyDetailsJsonl(limit = 1, maxUtf16Bytes = 8 * 1024)
                assertEquals(1, finalJsonl.count { it == '\n' })
                val finalExpected = child.expected.takeDetails(1)
                assertEquals(canonicalJson(finalExpected.getJSONObject(0)), canonicalJson(JSONObject(finalJsonl.dropLast(1))))
                assertEquals(0, child.actual.pendingDetailCount)
                assertEquals("empty queue returns empty JSONL", "", child.actual.takeBodyDetailsJsonl())
                assertState("fully drained JSONL worker", child)

                val longWord = "银行".repeat(1024)
                compareBatch("large complete detail record", child, listOf(longWord))
                assertEquals(1, child.actual.pendingDetailCount)
                val largeJsonl = child.actual.takeBodyDetailsJsonl(limit = 1, maxUtf16Bytes = 8L * 1024L)
                assertTrue("real detail record exceeds the configured batch budget", largeJsonl.length.toLong() * 2L > 8L * 1024L)
                assertEquals(1, largeJsonl.count { it == '\n' })
                val expectedLarge = child.expected.takeDetails(1).getJSONObject(0)
                val actualLarge = JSONObject(largeJsonl.dropLast(1))
                assertEquals(canonicalJson(expectedLarge), canonicalJson(actualLarge))
                assertEquals(longWord, actualLarge.getString("word"))
                assertState("large JSONL record remains complete", child)

                for ((limit, byteBudget) in listOf(7 to 512L * 1024L, 256 to 2048L)) {
                    compareBatch("multi-record JSONL batches", child, List(41) { "银行" })
                    var drained = 0
                    while (child.actual.pendingDetailCount > 0) {
                        val pending = child.actual.pendingDetailCount
                        val jsonl = child.actual.takeBodyDetailsJsonl(limit, byteBudget)
                        assertTrue(jsonl.endsWith("\n"))
                        val batchRows = jsonl.dropLast(1).split('\n')
                        assertTrue(batchRows.size in 1..limit)
                        if (limit == 7) assertEquals(minOf(7, pending), batchRows.size)
                        if (batchRows.size > 1) assertTrue(jsonl.length.toLong() * 2L <= byteBudget)
                        val expectedBatch = child.expected.takeDetails(batchRows.size)
                        assertEquals(batchRows.size, expectedBatch.length())
                        batchRows.forEachIndexed { index, row ->
                            assertEquals(canonicalJson(expectedBatch.getJSONObject(index)), canonicalJson(JSONObject(row)))
                        }
                        drained += batchRows.size
                        assertState("bounded JSONL batch keeps sample queue aligned", child)
                    }
                    assertEquals(41, drained)
                }
                expectFailure<IllegalArgumentException> { child.actual.takeBodyDetailsJsonl(1025) }
                expectFailure<IllegalArgumentException> { child.actual.takeBodyDetailsJsonl(1, 512L * 1024L + 1) }
                assertState("rejected oversized JSONL budgets do not consume state", child)
            }
        }

        sessions(ProcessOptions(mode = ProcessMode.PINYIN_ONLY), zip = true).use { parent ->
            freeze(parent)
            worker(parent, 1).use { child ->
                compareBatch("ZIP worker stays on object drain", child, listOf("银行"))
                val before = canonicalJson(child.actual.report())
                expectFailure<IllegalArgumentException> { child.actual.takeBodyDetailsJsonl() }
                assertEquals(before, canonicalJson(child.actual.report()))
                assertEquals(1, child.actual.pendingDetailCount)
            }
        }
    }

    @Test fun nativeBatchProtocolRejectsOversizeAndPreservesEmptyBatchState() {
        sessions(ProcessOptions(mode = ProcessMode.PINYIN_ONLY)).use { pair ->
            freeze(pair)
            val before = canonicalJson(pair.actual.report())
            assertTrue(pair.actual.convertLines(emptyArray()).isEmpty())
            assertEquals(before, canonicalJson(pair.actual.report()))
            compareBatch("maximum batch", pair, List(1024) { "# retained" })
            val after = canonicalJson(pair.actual.report())
            expectFailure<IllegalArgumentException> { pair.actual.convertLines(Array(1025) { "# rejected" }) }
            assertEquals(after, canonicalJson(pair.actual.report()))
            assertState("rejected batch", pair)
            expectFailure<IllegalArgumentException> { pair.actual.newWorkerSession(0, {}, false) }
        }
        sessions().use { pair ->
            expectFailure<IllegalStateException> { pair.actual.newWorkerSession(1, {}, false) }
        }
        val overlong = "#" + "x".repeat(256 * 1024)
        sessions().use { pair ->
            freeze(pair)
            expectFailure<ProcessingException> { pair.expected.convertLine(overlong) }
            expectFailure<ProcessingException> { pair.actual.convertLines(arrayOf(overlong)) }
        }
    }

    @Test fun emptyInputAndMalformedPreludeKeepKotlinFailureSemantics() {
        compareDocument("empty", "")
        compareDocument("comments only", "\uFEFF# only\r\n\r\n# last")
        for (header in listOf(
            "---\nname: unfinished\n",
            "---\ncolumns: [text, code]\ncolumns: [text, code]\n...\n",
            "---\n  columns: [text, code]\n...\n",
            "---\ncolumns: [text, text]\n...\n",
            "---\ncolumns: {text: code}\n...\n",
        )) {
            sessions().use { pair ->
                val expected = expectFailure<ProcessingException> {
                    lines(header).forEach { pair.expected.convertLine(it.raw, it.delimiter) }
                    pair.expected.report()
                }
                val actual = expectFailure<ProcessingException> {
                    lines(header).forEach { pair.actual.convertLine(it.raw, it.delimiter) }
                    pair.actual.report()
                }
                assertEquals(expected.message, actual.message)
            }
        }
        sessions(ProcessOptions(specialFormat = special())).use { pair ->
            prelude(pair, "---\nname: unfinished\n")
            val expected = expectFailure<ProcessingException> { pair.expected.report() }
            val actual = expectFailure<ProcessingException> { pair.actual.report() }
            assertEquals(expected.message, actual.message)
        }
    }

    @Test fun closeIsIdempotentAndEveryHandleOperationFailsAfterClose() {
        for (initialized in listOf(false, true)) {
            sessions().use { pair ->
                if (initialized) { freeze(pair); compareBatch("before close", pair, listOf("银行")) }
                pair.actual.close()
                pair.actual.close()
                val calls: List<() -> Unit> = listOf(
                    { pair.actual.convertLine("你好"); Unit },
                    { pair.actual.convertLines(arrayOf("你好")); Unit },
                    { pair.actual.report(); Unit },
                    { pair.actual.takeDetails(); Unit },
                    { pair.actual.takeBodyDetailsJsonl(); Unit },
                    { pair.actual.takeDeferredEvents(); Unit },
                    { pair.actual.pendingDetailCount; Unit },
                    { pair.actual.outputLineCount; Unit },
                    { pair.actual.isBodyCandidate("你好"); Unit },
                    { pair.actual.prepareForChunks() },
                    { pair.actual.newWorkerSession(1, {}, false); Unit },
                    { pair.actual.zipOutputCoordinates = true },
                )
                calls.forEach { call -> expectFailure<IllegalStateException>(call) }
            }
        }
    }

    @Test fun cancellationRaisedInsideBodyJniIsNotReclassifiedAsProcessingFailure() {
        val pinyin = referencePinyin.newWorkerCopy()
        val enteredNative = CountDownLatch(1)
        val release = CountDownLatch(1)
        val armed = AtomicBoolean(true)
        val retainedInterrupt = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>(null)
        val nativeClass = "box.dicts.app.data.NativeDictionaryNative"
        val worker = object : Thread("native-body-cancellation-test") {
            override fun isInterrupted(): Boolean {
                // Kotlin active() also calls isInterrupted, but has no native convert
                // frame. Gate only the JNI monitor's virtual call so the cancellation
                // necessarily crosses convertLines' exception translation boundary.
                if (Thread.currentThread() === this && armed.get() && stackTrace.any {
                        it.className == nativeClass && it.methodName == "convert" && it.isNativeMethod
                    } && armed.compareAndSet(true, false)
                ) {
                    enteredNative.countDown()
                    try {
                        check(release.await(10, TimeUnit.SECONDS)) { "Native cancellation handshake timed out" }
                    } catch (_: InterruptedException) {
                        // await clears the real interrupt; restore it for C++ to observe.
                        // The fixture never creates or throws a CancellationException.
                        super.interrupt()
                    }
                }
                return super.isInterrupted()
            }

            override fun run() {
                try {
                    NativeDictionarySession(context.assets, ProcessOptions(mode = ProcessMode.PINYIN_ONLY),
                        pinyin, auxTable = emptyMap()).use { session ->
                        session.prepareForChunks()
                        session.convertLines(arrayOf("银行\t\t5"))
                    }
                } catch (error: Throwable) {
                    failure.set(error)
                } finally {
                    // use closes the native handle while cancellation is still active.
                    retainedInterrupt.set(super.isInterrupted())
                    Thread.interrupted()
                }
            }
        }.apply { isDaemon = true }
        worker.start()
        try {
            assertTrue("Worker did not reach the body JNI monitor: ${failure.get()}",
                enteredNative.await(10, TimeUnit.SECONDS))
            worker.interrupt()
            worker.join(5000L)
            assertFalse("Body JNI did not finish after external interruption", worker.isAlive)
            val error = failure.get()
            assertTrue("JNI cancellation was reclassified: $error", error is CancellationException)
            assertNull("JNI cancellation must not be wrapped", error!!.cause)
            assertTrue("Cancellation must originate inside the body JNI call", error.stackTrace.any {
                it.className == nativeClass && it.methodName == "convert" && it.isNativeMethod
            })
            assertTrue("Native cancellation/close cleared the interrupt", retainedInterrupt.get())
        } finally {
            release.countDown()
            worker.interrupt()
            worker.join(5000L)
        }
    }

    @Test fun nonCancellationNativeFailuresStillUseTheProcessingExceptionContract() {
        val overlongWord = "你".repeat(16_385)
        sessions(ProcessOptions(mode = ProcessMode.PINYIN_ONLY)).use { pair ->
            freeze(pair)
            expectFailure<ProcessingException> { pair.expected.convertLine(overlongWord) }
            // Below the Kotlin line budget; this failure must come from the C++ word budget.
            val error = expectFailure<ProcessingException> { pair.actual.convertLines(arrayOf(overlongWord)) }
            assertTrue(error.cause is IllegalStateException)
            assertFalse(error.cause is CancellationException)
            assertTrue(error.cause!!.stackTrace.any {
                it.className == "box.dicts.app.data.NativeDictionaryNative" && it.methodName == "convert"
            })
        }
    }

    @Test fun cancellationCallbackAndThreadInterruptAreNeverSwallowedAndCloseRemainsLegal() {
        var cancelled = false
        val cancellation = CancellationException("native-test cancellation sentinel")
        sessions(checkActive = { if (cancelled) throw cancellation }).use { pair ->
            freeze(pair)
            compareBatch("before cancellation", pair, listOf("银行"))
            cancelled = true
            assertSame(cancellation, expectFailure<CancellationException> { pair.expected.convertLine("你好") })
            assertSame(cancellation, expectFailure<CancellationException> { pair.actual.convertLine("你好") })
            assertSame(cancellation, expectFailure<CancellationException> { pair.actual.convertLines(arrayOf("你好")) })
            assertSame(cancellation, expectFailure<CancellationException> { pair.actual.report() })
            assertSame(cancellation, expectFailure<CancellationException> { pair.actual.takeDetails() })
            assertSame(cancellation, expectFailure<CancellationException> { pair.actual.newWorkerSession(2, {}, false) })
            pair.actual.close()
            pair.actual.close()
        }
        sessions().use { pair ->
            freeze(pair)
            val wasInterrupted = Thread.interrupted()
            try {
                Thread.currentThread().interrupt()
                expectFailure<CancellationException> { pair.actual.convertLines(arrayOf("银行")) }
                assertTrue(Thread.currentThread().isInterrupted)
                expectFailure<CancellationException> { pair.actual.report() }
                pair.actual.close()
                pair.actual.close()
                assertTrue("close must not consume the interrupt", Thread.currentThread().isInterrupted)
            } finally {
                Thread.interrupted()
                if (wasInterrupted) Thread.currentThread().interrupt()
            }
        }
    }

    @Test fun mixedAlignmentUsesRowSizedMemoAcrossDifferentTokenCounts() {
        val counts = listOf(1, 2, 3, 7, 16, 31, 63, 127)
        val input = StringBuilder()
        val expected = StringBuilder()
        for (count in counts) {
            val word = buildString { repeat(count) { append("你ABC") }; append("好") }
            val code = buildString {
                repeat(count) { index ->
                    if (index > 0) append(' ')
                    append("ni abc")
                }
                if (count > 0) append(' ')
                append("hao")
            }
            val rewritten = buildString {
                repeat(count) { index ->
                    if (index > 0) append(' ')
                    append("ni;ab abc")
                }
                if (count > 0) append(' ')
                append("hao;cd")
            }
            input.append(word).append('\t').append(code).append('\n')
            expected.append(word).append('\t').append(rewritten).append('\t').append("120").append('\n')
        }
        val result = compareDocument("row-sized mixed alignment DP", input.toString(),
            ProcessOptions(mode = ProcessMode.AUX_ONLY), batchSize = 8)
        assertEquals(expected.toString(), result.output)
        assertEquals(counts.size, JSONObject(result.report).getInt("auxAdded"))
    }

    private inline fun <reified T : Throwable> expectFailure(block: () -> Unit): T {
        try { block() } catch (error: Throwable) {
            if (error is T) return error
            throw error
        }
        throw AssertionError("Expected ${T::class.java.simpleName}")
    }
}
