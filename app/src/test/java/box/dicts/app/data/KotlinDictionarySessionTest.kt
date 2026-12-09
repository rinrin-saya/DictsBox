package box.dicts.app.data

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Pure JVM fixtures: these test row semantics without Android assets or a JS runtime. */
class KotlinDictionarySessionTest {
    private fun phonetics() = KotlinPinyin(
        readingTable = linkedMapOf(
            "你" to listOf("nǐ"), "好" to listOf("hǎo"), "银" to listOf("yín"),
            "行" to listOf("xíng", "háng"), "重" to listOf("zhòng", "chóng"),
            "庆" to listOf("qìng"), "中" to listOf("zhōng"), "国" to listOf("guó"),
            "女" to listOf("nǚ"), "儿" to listOf("ér"), "丰" to listOf("fēng"),
            "𠀀" to listOf("hē"),
        ),
        ziWeights = linkedMapOf(
            "行" to linkedMapOf("xíng" to 2.0, "háng" to 10.0),
            "重" to linkedMapOf("zhòng" to 9.0, "chóng" to 1.0),
        ),
    )
    private val table = mapOf("你" to "ab", "好" to "cd", "银" to "ef", "行" to "gh", "重" to "ij",
        "庆" to "kl", "中" to "mn", "国" to "op", "女" to "qr", "儿" to "st", "丰" to "sl,af,al", "𠀀" to "uv")

    private fun session(options: ProcessOptions = ProcessOptions(), aux: Map<String, String> = table,
        checkActive: () -> Unit = {}) = KotlinDictionarySession(options, aux, phonetics(), checkActive)

    private fun process(text: String, engine: KotlinDictionarySession): String = buildString {
        var at = 0
        val ends = Regex("\\r\\n|\\r|\\n")
        for (match in ends.findAll(text)) {
            val raw = text.substring(at, match.range.first)
            engine.convertLine(raw, match.value)?.let { append(it); append(match.value) }
            at = match.range.last + 1
        }
        if (at < text.length) engine.convertLine(text.substring(at))?.let { append(it) }
        engine.report()
    }

    private fun special(pinyinSeparator: String = " ", auxiliarySeparator: String = ";", weight: String = "",
        alignFlypy: Boolean = false, wordColumn: Int = 1, codeColumn: Int = 2) = SpecialDictionaryFormat(
        id = "fixture", name = "fixture", fileNameMatch = "fixture", headerName = "fixture",
        wordColumn = wordColumn, codeColumn = codeColumn, pinyinSeparator = pinyinSeparator,
        auxiliarySeparator = auxiliarySeparator, weight = weight, alignFlypy = alignFlypy,
    )

    @Test fun auxiliaryRewritePreservesRawSpansAndAllLineEndings() {
        val engine = session(ProcessOptions(mode = ProcessMode.AUX_ONLY))
        val row = "\uFEFF你好\tni;old  hao;old\t5 # kept\textra"
        val expected = "\uFEFF你好\tni;ab  hao;cd\t5 # kept\textra"
        val text = row + "\r\n" + row + "\r" + row + "\n" + row
        assertEquals(expected + "\r\n" + expected + "\r" + expected + "\n" + expected, process(text, engine))
        assertEquals(4, engine.report().getInt("auxAdded"))
        assertEquals(4, engine.report().getInt("no"))
    }

    @Test fun bc4afcbDeclaredWeightDoesNotMoveAfterPadding() {
        val text = "---\nname: regression\ncolumns: [text, code, weight, stem]\n...\n你好\tni hao"
        val engine = session(ProcessOptions(mode = ProcessMode.PINYIN_ONLY))
        assertEquals(text + "\t120", process(text, engine))
        assertEquals(0, engine.report().getInt("pyAdded"))
    }

    @Test fun bc4afcbDigitWordAcceptedForParsingNeverGainsWeight() {
        val text = "---\nname: digit-regression\ncolumns: [text, code, weight]\n...\n1\tyi\t"
        assertEquals(text, process(text, session(ProcessOptions(mode = ProcessMode.PINYIN_ONLY))))
    }

    @Test fun defaultRimeTwoColumnWeightIsNeverOverwrittenByGeneratedCode() {
        val text = "---\nname: fixture\n...\n你好\t5\n你好\t6N\n"
        val expected = "---\nname: fixture\n...\n你好\tnǐ hǎo\t5\n你好\t6N\n"
        assertEquals(expected, process(text, session(ProcessOptions(mode = ProcessMode.PINYIN_ONLY))))
    }

    @Test fun declaredColumnsWithoutCodeKeepWeightStemAndTrailingComment() {
        val text = "---\ncolumns: [text, weight, stem]\n...\n你好\t5\tstem\t# comment\n"
        val expected = "---\ncolumns: [text, weight, stem, code]\n...\n你好\t5\tstem\tnǐ hǎo\t# comment\n"
        // code is the newly declared fourth column, matching the original JS's explicit schema.
        assertEquals(expected, process(text, session(ProcessOptions(mode = ProcessMode.PINYIN_ONLY))))
    }

    @Test fun declaredColumnsWithoutCodeAuxOnlyInsertsEmptyCodeWithoutGenerating() {
        val text = "---\ncolumns: [text, weight]\n...\n你好\t9"
        val expected = "---\ncolumns: [text, weight, code]\n...\n你好\t9\t"
        val engine = session(ProcessOptions(mode = ProcessMode.AUX_ONLY))
        assertEquals(expected, process(text, engine))
        assertEquals(0, engine.report().getInt("pyAdded"))
    }

    @Test fun blockColumnsKeepMixedHeaderDelimitersAndAppendOnlyMissingDeclarations() {
        val text = "---\r\nname: fixture\rcolumns:\n  - text\r\n  - weight\r...\n你好\t5"
        val expected = "---\r\nname: fixture\rcolumns:\n  - text\r\n  - weight\r  - code\r\n...\n你好\t5\tnǐ hǎo"
        assertEquals(expected, process(text, session(ProcessOptions(mode = ProcessMode.PINYIN_ONLY))))
    }

    @Test fun customColumnsDoNotOverwriteNumericValuesAtTheCodePosition() {
        val engine = session(ProcessOptions(mode = ProcessMode.PINYIN_ONLY, wordColumn = 1, pinyinColumn = 3))
        assertEquals("你好\t5\tnǐ hǎo", engine.convertLine("你好\t5"))
    }

    @Test fun pinyinInsertionBeforeWordFailsClosedInsteadOfShiftingExistingColumns() {
        val engine = session(ProcessOptions(mode = ProcessMode.PINYIN_ONLY, wordColumn = 2, pinyinColumn = 1))
        assertEquals("5\t你好", engine.convertLine("5\t你好"))
        assertEquals(1, engine.report().getJSONObject("counts").getInt("拼音列位于词语列之前且占用非拼音值，已保留原行"))
        assertEquals(0, engine.report().getInt("pyAdded"))
        assertEquals(0, engine.report().getInt("auxAdded"))
    }

    @Test fun sortOriginalSuppressesAutomaticAuxiliaryAndWeightButNotExplicitAuxMode() {
        val header = "---\nsort: 'original' # keep order\n...\n"
        val engine = session()
        assertEquals(header + "你好\tnǐ hǎo", process(header + "你好", engine))
        assertEquals(0, engine.report().getInt("auxAdded"))
        val explicit = session(ProcessOptions(mode = ProcessMode.AUX_ONLY))
        assertEquals(header + "你好\tni;ab hao;cd\t", process(header + "你好\tni;old hao;old\t", explicit))
    }

    @Test fun replaceFlagsPreserveWholeRowOrExistingSuffixAsSpecified() {
        val keep = session(ProcessOptions(mode = ProcessMode.AUX_ONLY, replaceAux = false))
        assertEquals("你好\tni;old hao\t5", keep.convertLine("你好\tni;old hao\t5"))
        assertEquals(1, keep.report().getJSONObject("counts").getInt("已有辅助码"))
        val replacePy = session(ProcessOptions(mode = ProcessMode.PINYIN_AND_AUX, replacePinyin = true, replaceAux = false))
        assertEquals("你好\tnǐ;old hǎo;cd\t5", replacePy.convertLine("你好\tni;old hao\t5"))
        assertEquals(1, replacePy.report().getInt("pyReplaced"))
        val pinyinOnly = session(ProcessOptions(mode = ProcessMode.PINYIN_ONLY, replacePinyin = true))
        assertEquals("你好\tnǐ;old hǎo;old\t5", pinyinOnly.convertLine("你好\tni;old hao;old\t5"))
    }

    @Test fun stripDoesNotValidateOrGenerateSyllablesAndKeepsApostrophes() {
        val engine = session(ProcessOptions(mode = ProcessMode.AUX_STRIP), emptyMap())
        val header = "---\ncolumns: [text, code, weight]\n...\n"
        assertEquals(header + "你好\t???'invalid’xxx\t5", process(header + "你好\t???;aa'invalid;bb’xxx;cc\t5", engine))
        assertEquals(1, engine.report().getInt("auxStripped"))
        assertEquals(0, engine.report().getInt("pyAdded"))
    }

    @Test fun missingOrInvalidAuxiliaryLeavesOriginalCodeAndReportsAllCharacters() {
        val engine = session(ProcessOptions(mode = ProcessMode.AUX_ONLY), mapOf("你" to "a"))
        val raw = "你好\tni hao\t5"
        assertEquals(raw, engine.convertLine(raw))
        assertEquals("[\"你\",\"好\"]", engine.report().getJSONArray("missing").toString())
        assertEquals(1, engine.report().getJSONObject("counts").getInt("缺辅助码"))
        assertEquals(0, engine.report().getInt("auxAdded"))
    }

    @Test fun compatibleMultipleAuxiliaryCodesKeepSourceOrder() {
        assertEquals("丰\tfeng;sl,af,al\t5", session(ProcessOptions(mode = ProcessMode.AUX_ONLY)).convertLine("丰\tfeng\t5"))
    }

    @Test fun mixedLiteralGenerationNormalizesOnlyAsciiAndFullwidthDigits() {
        val engine = session(ProcessOptions(tone = ToneMode.TONELESS))
        assertEquals("你好ABC１２\tni;ab hao;cd abc12\t120", engine.convertLine("你好ABC１２"))
        val existing = session(ProcessOptions(mode = ProcessMode.AUX_ONLY))
        assertEquals("你ABC１２好\tni;ab abc12 hao;cd\t5", existing.convertLine("你ABC１２好\tni ABC12 hao\t5"))
    }

    @Test fun supplementaryHanUsesCodePointsNotUtf16Units() {
        assertEquals("𠀀好\thē;uv hǎo;cd\t120", session().convertLine("𠀀好"))
    }

    @Test fun tonelessOutputUsesVForUmlaut() {
        assertEquals("女儿\tnv er\t120", session(ProcessOptions(mode = ProcessMode.PINYIN_ONLY, tone = ToneMode.TONELESS)).convertLine("女儿"))
    }

    @Test fun generatedPolyphonicDetailsUseWeightedChoiceAndDrainWithoutTruncation() {
        val engine = session(ProcessOptions(mode = ProcessMode.PINYIN_ONLY, tone = ToneMode.TONELESS))
        repeat(300) { assertEquals("银行\tyin hang\t120", engine.convertLine("银行")) }
        assertEquals(300, engine.report().getInt("polyphonic"))
        assertEquals(300, engine.pendingDetailCount)
        val first = engine.takeDetails()
        assertEquals(44, engine.pendingDetailCount)
        assertEquals(256, first.length())
        val reading = first.getJSONObject(0).getJSONArray("readings").getJSONObject(0)
        assertEquals("行", reading.getString("character"))
        assertEquals(1, reading.getInt("index"))
        assertEquals("hang", reading.getString("used"))
        assertEquals("[\"xíng\"]", reading.getJSONArray("others").toString())
        assertFalse(reading.getBoolean("toneUnspecified"))
        assertEquals(44, engine.takeDetails().length())
        assertEquals(0, engine.pendingDetailCount)
        assertEquals(0, engine.takeDetails().length())
        assertEquals(300, engine.report().getInt("polyphonic"))
        assertEquals(0, engine.report().getJSONArray("polyphonicSamples").length())
    }

    @Test fun generatedMixedPolyphonicDetailsOmitAuxiliaryCodesFromPinyin() {
        val engine = session(ProcessOptions(mode = ProcessMode.PINYIN_AND_AUX))
        assertNotNull(engine.convertLine("银行·中国"))
        val detail = engine.takeDetails().getJSONObject(0)
        assertEquals("银行·中国", detail.getString("word"))
        assertEquals("yín háng zhōng guó", detail.getString("pinyin"))
        assertFalse(detail.getString("pinyin").contains(";"))
    }

    @Test fun zipCoordinatesReferToRewrittenOutputHeaderAndTokenColumns() {
        val engine = session(ProcessOptions(mode = ProcessMode.PINYIN_ONLY, tone = ToneMode.TONELESS))
        engine.zipOutputCoordinates = true
        assertNull(engine.convertLine("---", "\n"))
        assertNull(engine.convertLine("columns: [text, weight]", "\n"))
        assertEquals("---\ncolumns: [text, weight, code]\n...", engine.convertLine("...", "\n"))
        assertEquals("银行\t5\tyin hang", engine.convertLine("银行\t5", "\n"))
        val detail = engine.takeDetails().getJSONObject(0)
        val target = detail.getJSONObject("zipTarget")
        assertEquals(4, target.getInt("outputLine"))
        assertEquals(1, target.getInt("wordColumn"))
        assertEquals(3, target.getInt("pinyinColumn"))
        assertEquals(";", target.getString("auxSeparator"))
        val reading = detail.getJSONArray("readings").getJSONObject(0)
        assertEquals("xing", reading.getJSONObject("replacementValues").getString("xíng"))
    }

    @Test fun preservedPinyinDoesNotInventGeneratedAmbiguityDetails() {
        val engine = session(ProcessOptions(mode = ProcessMode.PINYIN_ONLY))
        assertEquals("银行\tyin hang\t5", engine.convertLine("银行\tyin hang\t5"))
        assertEquals(0, engine.report().getInt("polyphonic"))
        assertEquals(0, engine.takeDetails().length())
    }

    @Test fun specialFormatGeneratesDelimitedCodesAndWeightsOnlyForNewCode() {
        val format = special("|", ":", "77")
        val engine = session(ProcessOptions(specialFormat = format, tone = ToneMode.TONELESS))
        assertEquals("你好\tni:ab|hao:cd\t77", engine.convertLine("你好\t"))
        val preserved = session(ProcessOptions(mode = ProcessMode.PINYIN_ONLY, specialFormat = format))
        assertEquals("你好\tni:old|hao:old\t", preserved.convertLine("你好\tni:old|hao:old\t"))
        assertEquals(0, preserved.report().getInt("pyAdded"))
    }

    @Test fun specialAuxiliaryReplacementAndStripPreserveTokenDelimiters() {
        val format = special("|", ":")
        val auxiliary = session(ProcessOptions(mode = ProcessMode.AUX_ONLY, specialFormat = format))
        assertEquals("你好\tni:ab|hao:cd\t5", auxiliary.convertLine("你好\tni:old|hao:old\t5"))
        val strip = session(ProcessOptions(mode = ProcessMode.AUX_STRIP, specialFormat = format), emptyMap())
        assertEquals("你好\tunknown|???\t5", strip.convertLine("你好\tunknown:old|???:old\t5"))
        assertEquals(1, strip.report().getInt("auxStripped"))
    }

    @Test fun specialToneLessAlternativesRecordExactReplacementValues() {
        val format = special("|", ";")
        val engine = session(ProcessOptions(mode = ProcessMode.PINYIN_ONLY, tone = ToneMode.TONELESS, specialFormat = format))
        assertEquals("银行\tyin|hang", engine.convertLine("银行\t"))
        val detail = engine.takeDetails().getJSONObject(0)
        assertEquals("yin hang", detail.getString("pinyin"))
        val reading = detail.getJSONArray("readings").getJSONObject(0)
        assertEquals("xing", reading.getJSONObject("replacementValues").getString("xíng"))
        assertEquals("hang", reading.getJSONObject("replacementValues").getString("hang"))
    }

    @Test fun flypyGeneratesCompactLiteralCodesAndAlternativeCodes() {
        val format = special("", "", alignFlypy = true)
        val engine = session(ProcessOptions(mode = ProcessMode.PINYIN_ONLY, specialFormat = format))
        assertEquals("银行ABC１２!\tybxkabc12", engine.convertLine("银行ABC１２!\t"))
        val reading = engine.takeDetails().getJSONObject(0).getJSONArray("readings").getJSONObject(0)
        assertEquals("xk", reading.getString("used"))
        assertEquals("[\"hh\"]", reading.getJSONArray("others").toString())
        assertEquals("hh", reading.getJSONObject("replacementValues").getString("hh"))
    }

    @Test fun flypyNeverFallsBackAndRewritesExistingUnknownOrMatchedCode() {
        val format = special("", "", alignFlypy = true)
        for (code in listOf("ybxk", "ybhh", "unknown", "YBXK")) {
            val engine = session(ProcessOptions(mode = ProcessMode.PINYIN_ONLY, specialFormat = format, replacePinyin = true))
            assertEquals("银行\t$code", engine.convertLine("银行\t$code"))
            assertEquals(0, engine.report().getInt("pyAdded"))
        }
    }

    @Test fun exampleDetectionRejectsAmbiguityAndUnderstandsLiteralTabsAndEmptyCode() {
        val pinyin = phonetics()
        assertEquals(1 to 2, KotlinDictionarySession.detectColumns("你好\\tni;ab hao;cd\\t5", " ", ";", false, pinyin))
        assertEquals(1 to 2, KotlinDictionarySession.detectColumns("你好\t\t5", " ", ";", false, pinyin))
        assertEquals(1 to 2, KotlinDictionarySession.detectColumns("你好\tni hao", " ", "", false, pinyin))
        assertEquals(1 to 2, KotlinDictionarySession.detectColumns("银行\tybxk", "", "", true, pinyin))
        assertNull(KotlinDictionarySession.detectColumns("你好\tni hao\tni hao", " ", ";", false, pinyin))
        assertNull(KotlinDictionarySession.detectColumns("你好 ni hao 5", " ", ";", false, pinyin))
        assertNull(KotlinDictionarySession.detectColumns("你好\t\t", " ", ";", false, pinyin))
        assertNull(KotlinDictionarySession.detectColumns("你好\tni hao\n银行\tyin hang", " ", ";", false, pinyin))
        assertNull(KotlinDictionarySession.detectColumns("# 你好\tni hao", " ", ";", false, pinyin))
    }

    @Test fun tabInputAndConservativeSpaceOutputMatchAndroidBridgeContract() {
        val engine = session(ProcessOptions(mode = ProcessMode.PINYIN_ONLY, outputDelimiter = OutputDelimiter.SPACE))
        assertEquals("你 nǐ 120", engine.convertLine("你"))
        assertEquals("你好\tnǐ hǎo\t120", engine.convertLine("你好"))
        // inputSep was never set by Android __start: a space is not a column boundary.
        assertEquals("你好 ni hao 5\tnǐ hǎo nihao5\t120", engine.convertLine("你好 ni hao 5"))
    }

    @Test fun unterminatedDuplicateNestedAndInvalidHeadersFailRatherThanGuess() {
        val unclosed = session()
        assertNull(unclosed.convertLine("---", "\n"))
        try { unclosed.report(); fail("unclosed header was accepted") } catch (_: ProcessingException) { }
        for (header in listOf(
            "---\ncolumns: [text, code]\ncolumns: [text, code]\n...",
            "---\n  columns: [text, code]\n...",
            "---\ncolumns: [text, text]\n...",
            "---\ncolumns: {text: code}\n...",
        )) {
            try { process(header, session()); fail("invalid header was accepted: $header") } catch (_: ProcessingException) { }
        }
        val specialHeader = session(ProcessOptions(specialFormat = special()))
        assertEquals("---", specialHeader.convertLine("---"))
        try { specialHeader.report(); fail("unclosed special header was accepted") } catch (_: ProcessingException) { }
    }

    @Test fun sampleBoundDoesNotTruncateDiagnosticCounts() {
        val engine = session(ProcessOptions(mode = ProcessMode.AUX_ONLY))
        repeat(100) { assertEquals("plain\tinvalid", engine.convertLine("plain\tinvalid")) }
        assertEquals(100, engine.report().getJSONObject("counts").getInt("混合非汉字"))
        assertEquals(60, engine.report().getJSONArray("samples").length())
    }

    @Test fun cancelledCheckPropagatesWithoutPartialReport() {
        var cancelled = false
        val engine = session(checkActive = { if (cancelled) throw CancellationException("fixture cancelled") })
        cancelled = true
        try { engine.convertLine("你好"); fail("cancelled row was accepted") } catch (_: CancellationException) { }
        try { engine.report(); fail("cancelled report was accepted") } catch (_: CancellationException) { }
    }

    @Test fun lineAndHeaderBudgetsFailWithoutSilentTruncation() {
        try { session().convertLine("你".repeat(256 * 1024 + 1)); fail("oversize line accepted") } catch (_: ProcessingException) { }
        val engine = session()
        engine.convertLine("---", "\n")
        try {
            repeat(5) { engine.convertLine("#" + "x".repeat(256 * 1024 - 1), "\n") }
            fail("oversize header accepted")
        } catch (_: ProcessingException) { }
    }

    @Test fun workerCachesAreReusableAcrossSequentialChunkSessions() {
        val options = ProcessOptions()
        val pinyin = phonetics()
        val plan = KotlinDictionarySession(options, table, pinyin)
        plan.prepareForChunks()
        val caches = KotlinDictionaryCaches()

        val first = plan.newWorkerSession(1, pinyin, {}, false, caches)
        val firstOutput = first.convertLine("你好\tni hao")
        assertTrue(caches.validSyllables.isNotEmpty())
        assertTrue(caches.strictSyllables.isNotEmpty())

        val next = plan.newWorkerSession(2, pinyin, {}, false, caches)
        assertEquals(firstOutput, next.convertLine("你好\tni hao"))
        assertEquals(1, first.report().getInt("no"))
        assertEquals(2, next.report().getInt("no"))
    }

    @Test fun reportAndDrainsRemainUsableForEmptyInput() {
        val engine = session()
        assertEquals(0, engine.report().getInt("no"))
        assertEquals(0, engine.takeDetails(0).length())
        assertEquals(0, engine.takeDetails(-1).length())
        assertNotNull(engine.report().getJSONObject("counts"))
        assertTrue(engine.report().getJSONArray("missing").length() == 0)
    }
}
