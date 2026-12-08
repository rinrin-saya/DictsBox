package box.dicts.app.data

import java.io.File
import java.util.Locale
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KotlinPinyinTest {
    private fun characters() = linkedMapOf(
        "一" to listOf("yī"), "不" to listOf("bù", "fǒu"),
        "看" to listOf("kàn", "kān"), "了" to listOf("le", "liǎo"),
        "你" to listOf("nǐ"), "好" to listOf("hǎo", "hào"),
        "妈" to listOf("mā"), "孩" to listOf("hái"), "子" to listOf("zǐ"),
        "银" to listOf("yín"), "行" to listOf("xíng", "háng"),
        "重" to listOf("zhòng", "chóng"), "庆" to listOf("qìng"),
        "女" to listOf("nǚ"), "绿" to listOf("lǜ"), "𩾃" to listOf("miǎn"),
    )

    @Test fun fixtureNeedsNoAndroidAndPreservesSupplementaryCodePoints() {
        val engine = KotlinPinyin(characters())
        assertEquals(listOf("miǎn", "nǐ"), engine.generate("𩾃你", ToneMode.TONED))
        assertEquals(listOf("mian", "ni"), engine.generate("𩾃你", ToneMode.TONELESS))
        assertEquals(listOf("miǎn"), engine.readings("𩾃"))
        assertEquals(emptyList<String>(), engine.readings("𩾃你"))
        assertEquals(emptyList<String>(), engine.generate("", ToneMode.TONED))
        assertNull(engine.generate("😀", ToneMode.TONED))
        assertNull(engine.generate("𠀀", ToneMode.TONED))
    }

    @Test fun ziPreservesInsertionOrderAndFirstMaximumWins() {
        val engine = KotlinPinyin(characters(), linkedMapOf(
            "行" to linkedMapOf("háng" to 5.0, "xíng" to 5.0),
            "好" to linkedMapOf("hào" to 100.0),
        ))
        assertEquals(listOf("háng", "xíng"), engine.weightedReadings("行"))
        assertEquals(listOf("háng", "xíng"), engine.readings("行"))
        assertEquals("háng", engine.best("行"))
        assertTrue(engine.isPolyphonic("行"))
        assertFalse(engine.isPolyphonic("重")) // bundle polyphony is not zi polyphony
        assertEquals("hào", engine.best("好"))
        assertEquals(listOf("hǎo"), engine.generate("好", ToneMode.TONED)) // one zi entry does not override
        assertNull(engine.best("你"))
        assertEquals(emptyList<String>(), engine.weightedReadings("你"))
    }

    @Test fun ziOverridesPhraseOnlyAfterOriginalCoverageValidation() {
        val engine = KotlinPinyin(
            characters(),
            ziWeights = mapOf(
                "行" to linkedMapOf("xíng" to 10.0, "háng" to 2.0),
                "𠀀" to linkedMapOf("hē" to 10.0, "hè" to 2.0),
            ),
            phraseReadings = mapOf("银行" to listOf("yín", "háng")),
        )
        assertEquals(listOf("yín", "xíng"), engine.generate("银行", ToneMode.TONED))
        assertNull(engine.generate("𠀀", ToneMode.TONED))
    }

    @Test fun phraseNeutralTonesAndContextualRulesRemainDistinct() {
        val engine = KotlinPinyin(characters(), phraseReadings = mapOf(
            "妈妈" to listOf("mā", "ma"), "孩子" to listOf("hái", "zi"),
            "重庆" to listOf("chóng", "qìng"),
        ))
        assertEquals(listOf("mā", "ma"), engine.generate("妈妈", ToneMode.TONED))
        assertEquals(listOf("hái", "zi"), engine.generate("孩子", ToneMode.TONED))
        assertEquals(listOf("chóng", "qìng"), engine.generate("重庆", ToneMode.TONED))
        assertEquals(listOf("kàn", "yi", "kàn"), engine.generate("看一看", ToneMode.TONED))
        assertEquals(listOf("kàn", "bu", "kàn"), engine.generate("看不看", ToneMode.TONED))
        assertEquals(listOf("yí", "kàn"), engine.generate("一看", ToneMode.TONED))
        assertEquals(listOf("bú", "kàn"), engine.generate("不看", ToneMode.TONED))
        assertEquals(listOf("yì", "hǎo"), engine.generate("一好", ToneMode.TONED))
        assertEquals(listOf("liǎo"), engine.generate("了", ToneMode.TONED))
        assertEquals(listOf("nǐ", "le"), engine.generate("你了", ToneMode.TONED))
        assertEquals(listOf("tóng"), engine.generate("々", ToneMode.TONED))
        assertEquals(listOf("nǐ", "nǐ"), engine.generate("你々", ToneMode.TONED))
    }

    @Test fun tokenizationUsesWholePathProbabilityRatherThanGreedyLongestPhrase() {
        val engine = KotlinPinyin(
            readingTable = mapOf("甲" to listOf("jiǎ"), "乙" to listOf("yǐ"), "丙" to listOf("bǐng"), "丁" to listOf("dīng")),
            phraseReadings = linkedMapOf(
                "甲乙丙" to listOf("jià", "yì", "bìng"),
                "甲乙" to listOf("jiá", "yí"),
                "丙丁" to listOf("bīng", "dīng"),
            ),
        )
        assertEquals(listOf("jiá", "yí", "bīng", "dīng"), engine.generate("甲乙丙丁", ToneMode.TONED))
    }

    @Test fun toneFormattingHandlesNfdUmlautsNeutralAndSyllabicConsonants() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertEquals("nǐ", KotlinPinyin.canonical("NI3"))
            assertEquals("lǜ", KotlinPinyin.canonical("LV4"))
            assertEquals("lǚ", KotlinPinyin.canonical("lu:3"))
            assertEquals("nǚ", KotlinPinyin.canonical("nu\u0308\u030c"))
            assertEquals("lü5", KotlinPinyin.canonical("lü5"))
            assertEquals("lv5", KotlinPinyin.format("lü5", ToneMode.TONELESS))
            assertEquals("ma", KotlinPinyin.canonical("ma0"))
            assertEquals("mǎ", KotlinPinyin.canonical("ma3"))
            assertEquals("guī", KotlinPinyin.canonical("gui1"))
            assertEquals("liú", KotlinPinyin.canonical("liu2"))
            assertEquals("ḿ", KotlinPinyin.canonical("m2"))
            assertEquals("ňg", KotlinPinyin.canonical("ng3"))
            assertEquals("ế", KotlinPinyin.canonical("ê2"))
            assertEquals("nv", KotlinPinyin.format("nǚ", ToneMode.TONELESS))
            assertEquals("lve", KotlinPinyin.format("lüe4", ToneMode.TONELESS))
            assertEquals("ê", KotlinPinyin.format("ê2", ToneMode.TONELESS))
        } finally { Locale.setDefault(before) }
    }

    @Test fun negativeLookupCachesAreBounded() {
        val engine = KotlinPinyin(characters())
        repeat(1400) { engine.generate("你$it", ToneMode.TONED) }
        repeat(5000) { engine.readings(String(Character.toChars(0x20000 + it))) }
        fun size(name: String): Int {
            val field = KotlinPinyin::class.java.getDeclaredField(name)
            field.isAccessible = true
            return (field.get(engine) as Map<*, *>).size
        }
        assertTrue(size("words") <= 1024)
        assertTrue(size("candidates") <= 4096)
    }

    @Test fun longWordGenerationAndFirstLoadAreCooperativelyCancellable() {
        val cancelled = java.util.concurrent.CancellationException("test cancellation")
        val engine = KotlinPinyin(characters())
        var checks = 0
        try {
            engine.generate("你好".repeat(10_000), ToneMode.TONED) {
                if (++checks == 8) throw cancelled
            }
            org.junit.Assert.fail("Long-word generation ignored cancellation")
        } catch (error: java.util.concurrent.CancellationException) {
            assertTrue(error === cancelled)
        }
        assertEquals(listOf("nǐ", "hǎo"), engine.generate("你好", ToneMode.TONED))
        val data = "# KotlinPinyinData\t1\nC\t你\tnǐ\nC\t好\thǎo\n".toByteArray(Charsets.UTF_8)
        val loading = KotlinPinyin { data.inputStream() }
        checks = 0
        try {
            loading.prewarm { if (++checks == 3) throw cancelled }
            org.junit.Assert.fail("Asset loading ignored cancellation")
        } catch (error: java.util.concurrent.CancellationException) {
            assertTrue(error === cancelled)
        }
        // A cancelled partial load must never poison the next invocation's cached tables.
        assertEquals(listOf("nǐ", "hǎo"), loading.generate("你好", ToneMode.TONED))
    }

    @Test fun oversizedWordsFailExplicitlyWithoutPoisoningNextRun() {
        val engine = KotlinPinyin(characters())
        try {
            engine.generate("你".repeat(16_385), ToneMode.TONED)
            org.junit.Assert.fail("Word-length safety limit was ignored")
        } catch (_: ProcessingException) { }
        assertEquals(listOf("nǐ", "hǎo"), engine.generate("你好", ToneMode.TONED))
    }

    @Test fun generatedDictionaryMatchesPinnedBundleOracleWithZiOverrides() {
        val configured = System.getProperty("dictsbox.pinyin.golden")
        val golden = if (configured != null) File(configured) else listOf(
            File("build/generated/pinyin-golden.tsv"), File("app/build/generated/pinyin-golden.tsv"),
        ).firstOrNull { it.isFile } ?: error("Run node tools/pinyin-data.mjs --golden app/build/generated/pinyin-golden.tsv before this test")
        val asset = File(golden.parentFile, "pinyin-assets/kotlin_pinyin.tsv")
        assertTrue("Generated Kotlin pinyin asset is missing", asset.isFile)
        val engine = KotlinPinyin { asset.inputStream() }
        var cases = 0
        golden.useLines { lines -> lines.forEach { line ->
            if (line.startsWith('#')) return@forEach
            val fields = line.split('\t', limit = 3)
            assertEquals(3, fields.size)
            fun expected(value: String): List<String>? {
                if (value == "null") return null
                val array = JSONArray(value)
                return List(array.length()) { array.getString(it) }
            }
            assertEquals("symbol: ${fields[0]}", expected(fields[1]), engine.generate(fields[0], ToneMode.TONED))
            assertEquals("none: ${fields[0]}", expected(fields[2]), engine.generate(fields[0], ToneMode.TONELESS))
            cases++
        } }
        assertTrue("Oracle corpus was unexpectedly truncated: $cases", cases >= 30000)
    }
}
