package box.dicts.app.data

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** The baseline engine is test-only. Never rewrites a user dictionary or exports a result. */
@RunWith(AndroidJUnit4::class)
class KotlinEngineMigrationAndroidTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun remove(outcome: ProcessOutcome?) {
        outcome ?: return
        outcome.outputs.forEach { it.file.delete() }
        outcome.result.ambiguousFiles.forEach { File(it.dataPath).delete(); File(it.indexPath).delete() }
    }

    private fun details(result: ProcessResult): List<String> = result.ambiguousFiles.flatMap { group ->
        File(group.dataPath).readLines(Charsets.UTF_8).map { raw ->
            AmbiguousDetailReader.toCanonicalJsonObject(AmbiguousDetailReader.decodeEntry(raw, group)).toString()
        }
    }

    private suspend fun compare(
        source: File,
        options: ProcessOptions,
        native: KotlinProcessingEngine,
        legacy: LegacyJsProcessingEngine,
        expectedPinyinByWord: Map<String, String> = emptyMap(),
    ) {
        var expected: ProcessOutcome? = null
        var actual: ProcessOutcome? = null
        try {
            val input = InputFile("migration-test", source.name, source)
            expected = legacy.process(input, options) {}
            actual = native.process(input, options) {}
            val label = "$options / ${source.name}"
            assertArrayEquals(label, expected.outputs.single().file.readBytes(), actual.outputs.single().file.readBytes())
            assertEquals(label, expected.result.totalLines, actual.result.totalLines)
            assertEquals(label, expected.result.pinyinAdded, actual.result.pinyinAdded)
            assertEquals(label, expected.result.auxReplaced, actual.result.auxReplaced)
            assertEquals(label, expected.result.ambiguousCount, actual.result.ambiguousCount)
            assertEquals(label, expected.result.counts, actual.result.counts)
            assertEquals(label, expected.result.samples, actual.result.samples)
            assertEquals(label, expected.result.missingChars, actual.result.missingChars)
            // JSONObject key order is not semantic; normalize both records before comparing.
            val expectedDetails = details(expected.result)
            val actualDetails = details(actual.result)
            assertEquals(label, expectedDetails.size, actualDetails.size)
            val remainingPinyin = expectedPinyinByWord.toMutableMap()
            expectedDetails.zip(actualDetails).forEach { (a, b) ->
                val expectedDetail = org.json.JSONObject(a)
                remainingPinyin.remove(expectedDetail.getString("word"))?.let { expectedDetail.put("pinyin", it) }
                assertEquals(label, canonicalJson(expectedDetail), canonicalJson(org.json.JSONObject(b)))
            }
            assertTrue("$label: missing detail records for ${remainingPinyin.keys}", remainingPinyin.isEmpty())
        } finally {
            remove(actual)
            remove(expected)
        }
    }

    private fun canonicalJson(value: Any?): String = when (value) {
        is org.json.JSONObject -> value.keys().asSequence().toList().sorted().joinToString(prefix = "{", postfix = "}") {
            org.json.JSONObject.quote(it) + ":" + canonicalJson(value.get(it))
        }
        is org.json.JSONArray -> (0 until value.length()).joinToString(prefix = "[", postfix = "]") { canonicalJson(value.get(it)) }
        is String -> org.json.JSONObject.quote(value)
        else -> value.toString()
    }

    @Test fun fourModesBuiltInAndCustomTablesAndToneSettingsMatchBaseline() = runBlocking {
        val source = File.createTempFile("dict-migration-", ".yaml", context.cacheDir)
        val text = "\uFEFF---\r\nname: migration\ncolumns: [text, code, weight]\r...\n" +
            "# 保留注释\n你好\tni;old hao;old\t5\r\n银行\t\t9\r" +
            "A你好1\ta ni;old hao;old 1\t6\n1\tyi\t\n\n"
        source.writeText(text, Charsets.UTF_8)
        val customRoot = File(context.cacheDir, "migration-aux-" + java.util.UUID.randomUUID())
        check(customRoot.mkdir())
        val customContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = customRoot
        }
        val native = KotlinProcessingEngine(customContext)
        val legacy = LegacyJsProcessingEngine(customContext)
        try {
            CustomAuxTableStore(customContext).replaceCsv("test.csv", "字,辅码\n你,aa\n好,bb\n银,cc\n行,dd\n".byteInputStream())
            for (table in AuxType.entries) for (mode in ProcessMode.entries) for (tone in ToneMode.entries) {
                compare(source, ProcessOptions(mode = mode, auxType = table, tone = tone), native, legacy)
            }
            for (mode in ProcessMode.entries) for (replaceAux in listOf(false, true)) for (replacePinyin in listOf(false, true)) {
                // Rewritten mixed-word details now show token bases, unlike the legacy JS record.
                // Keep byte-for-byte output and all other details against the legacy baseline.
                val expectedPinyin = if (replacePinyin && (mode == ProcessMode.PINYIN_AND_AUX || mode == ProcessMode.PINYIN_ONLY)) {
                    mapOf("A你好1" to "a nǐ hǎo 1")
                } else {
                    emptyMap()
                }
                compare(source, ProcessOptions(mode = mode, replaceAux = replaceAux, replacePinyin = replacePinyin),
                    native, legacy, expectedPinyinByWord = expectedPinyin)
            }
        } finally { native.close(); legacy.close(); source.delete(); customRoot.deleteRecursively() }
    }

    @Test fun headerWeightAndSpecialFormatRegressionsMatchBaseline() = runBlocking {
        val source = File.createTempFile("dict-layout-", ".yaml", context.cacheDir)
        val native = KotlinProcessingEngine(context)
        val legacy = LegacyJsProcessingEngine(context)
        val cases = listOf(
            "---\nname: original\nsort: original\n...\n你好\tni;old hao;old\t5\n银行\t\t9\n" to ProcessOptions(),
            "---\nname: columns\ncolumns: [text, code, weight, stem]\n...\n你好\tni hao" to ProcessOptions(mode = ProcessMode.PINYIN_ONLY),
            "---\nname: reordered\ncolumns:\n  - weight\n  - text\n  - stem\n  - code\n...\n7\t你好\tstem\tni;old hao;old\n" to ProcessOptions(),
            "---\nname: omitted\ncolumns: [text, weight, stem]\n...\n你好\t7\tstem\n" to ProcessOptions(),
            "---\nname: default\n...\n你好\t5\n银行\n" to ProcessOptions(),
            "你好\tni;old hao;old\t5\r\n" to ProcessOptions(outputDelimiter = OutputDelimiter.SPACE),
        )
        try {
            for ((text, options) in cases) {
                source.writeText(text, Charsets.UTF_8)
                compare(source, options, native, legacy)
            }
            val format = SpecialDictionaryFormat("migration-format", "测试", "dict", "migration", 1, 2, "-", ";")
            source.writeText("---\nname: migration\n...\n你好\tni;old-hao;old\t5\n银行\t\t9\n", Charsets.UTF_8)
            for (mode in ProcessMode.entries) for (replace in listOf(false, true)) {
                compare(source, ProcessOptions(mode = mode, specialFormat = format, replacePinyin = replace), native, legacy)
            }
            source.writeText("你好\tn ihc\t5\n银行\t\t9\n", Charsets.UTF_8)
            compare(source, ProcessOptions(specialFormat = format.copy(alignFlypy = true, pinyinSeparator = "", auxiliarySeparator = "")), native, legacy)
        } finally { native.close(); legacy.close(); source.delete() }
    }

    @Test fun gb18030AndZipKeepPayloadsAndEntryCoordinates() = runBlocking {
        val native = KotlinProcessingEngine(context)
        val legacy = LegacyJsProcessingEngine(context)
        val source = File.createTempFile("dict-gb-", ".yaml", context.cacheDir)
        val archive = File.createTempFile("dict-zip-", ".zip", context.cacheDir)
        var output: ProcessOutcome? = null
        val payload = byteArrayOf(0, 1, -1, 10, 13, 42)
        try {
            source.writeBytes("你好\tni;old hao;old\t5\r\n银行\t\t9".toByteArray(Charset.forName("GB18030")))
            compare(source, ProcessOptions(inputEncoding = InputEncoding.GB18030), native, legacy)
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("nested/")); zip.closeEntry()
                zip.putNextEntry(ZipEntry("nested/words.yaml")); zip.write("银行\t\t5\n".toByteArray()); zip.closeEntry()
                zip.putNextEntry(ZipEntry("readme.bin")); zip.write(payload); zip.closeEntry()
            }
            output = native.process(InputFile("zip-migration", archive.name, archive), ProcessOptions()) {}
            ZipInputStream(output.outputs.single().file.inputStream()).use { zip ->
                assertEquals("nested/", zip.nextEntry.name); zip.closeEntry()
                assertEquals("nested/words.yaml", zip.nextEntry.name)
                assertTrue(zip.readBytes().toString(Charsets.UTF_8).contains("银行")); zip.closeEntry()
                assertEquals("readme.bin", zip.nextEntry.name); assertArrayEquals(payload, zip.readBytes()); zip.closeEntry()
                assertNull(zip.nextEntry)
            }
            assertTrue(output.result.ambiguousCount > 0)
            val record = org.json.JSONObject(details(output.result).first())
            assertEquals("nested/words.yaml", record.getJSONObject("zipTarget").getString("entryName"))
            assertEquals(1, record.getJSONObject("zipTarget").getInt("outputLine"))
        } finally { remove(output); native.close(); legacy.close(); source.delete(); archive.delete() }
    }

    private fun cacheOutputs(): Set<String> = listOf(context.cacheDir, ProcessingArtifactCache(context).directory)
        .flatMap { it.listFiles().orEmpty().toList() }
        .filter { it.name.startsWith("dict-out-") }.map { it.absolutePath }.toSet()

    @Test fun parallelChunksPreserveLegacyOutputReportsDetailsAndZipOrder() = runBlocking {
        val source = File.createTempFile("dict-parallel-", ".yaml", context.cacheDir)
        val specialSource = File.createTempFile("dict-parallel-special-", ".txt", context.cacheDir)
        val archive = File.createTempFile("dict-parallel-", ".zip", context.cacheDir)
        val native = KotlinProcessingEngine(context)
        val legacy = LegacyJsProcessingEngine(context)
        val ordinary = buildString {
            append("---\r\nname: parallel\nsort: original\ncolumns: [text, code, weight]\n...\n")
            repeat(6144) { index ->
                when (index % 4) {
                    0 -> append("银行\t\t5\r\n")
                    1 -> append("重庆\t\t7\r")
                    2 -> append("你好\tni;old hao;old\t3\n")
                    else -> append("A你好1\t\t9\r\n")
                }
            }
        }
        try {
            source.writeText(ordinary, Charsets.UTF_8)
            for (mode in ProcessMode.entries) {
                compare(source, ProcessOptions(mode = mode, replacePinyin = true), native, legacy)
            }

            val format = SpecialDictionaryFormat("parallel-special", "parallel", "parallel", "parallel",
                1, 2, "-", ";")
            specialSource.writeText(buildString {
                repeat(6144) { index ->
                    when (index % 3) {
                        0 -> append("龘\t\r\n")
                        1 -> append("𠀀\t\n")
                        else -> append("银行\t\r")
                    }
                }
            }, Charsets.UTF_8)
            compare(specialSource, ProcessOptions(specialFormat = format), native, legacy)

            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("before.bin")); zip.write(byteArrayOf(0, 1, -1)); zip.closeEntry()
                zip.putNextEntry(ZipEntry("nested/words.yaml")); zip.write(ordinary.toByteArray(Charsets.UTF_8)); zip.closeEntry()
                zip.putNextEntry(ZipEntry("after.bin")); zip.write(byteArrayOf(13, 10, 42)); zip.closeEntry()
            }
            val input = InputFile("parallel-zip", archive.name, archive)
            var expected: ProcessOutcome? = null
            var actual: ProcessOutcome? = null
            try {
                expected = legacy.process(input, ProcessOptions()) {}
                actual = native.process(input, ProcessOptions()) {}
                fun entries(file: File): List<Pair<String, ByteArray>> = buildList {
                    ZipInputStream(file.inputStream()).use { zip ->
                        while (true) {
                            val entry = zip.nextEntry ?: break
                            add(entry.name to zip.readBytes())
                            zip.closeEntry()
                        }
                    }
                }
                val expectedEntries = entries(expected.outputs.single().file)
                val actualEntries = entries(actual.outputs.single().file)
                assertEquals(expectedEntries.map { it.first }, actualEntries.map { it.first })
                expectedEntries.zip(actualEntries).forEach { (a, b) -> assertArrayEquals(a.second, b.second) }
                assertEquals(expected.result.totalLines, actual.result.totalLines)
                assertEquals(expected.result.counts, actual.result.counts)
                assertEquals(expected.result.samples, actual.result.samples)
                assertEquals(expected.result.missingChars, actual.result.missingChars)
                assertEquals(expected.result.ambiguousCount, actual.result.ambiguousCount)
                val expectedDetails = details(expected.result).map { canonicalJson(org.json.JSONObject(it)) }
                val actualDetails = details(actual.result).map { canonicalJson(org.json.JSONObject(it)) }
                assertEquals(expectedDetails, actualDetails)
            } finally {
                remove(actual); remove(expected)
            }
        } finally {
            native.close(); legacy.close()
            source.delete(); specialSource.delete(); archive.delete()
        }
    }

    @Test fun malformedInputUnclosedHeaderOversizedLineAndUnsafeZipFailWithoutOutput() = runBlocking {
        val native = KotlinProcessingEngine(context)
        val source = File.createTempFile("dict-reject-", ".yaml", context.cacheDir)
        val zip = File.createTempFile("dict-reject-", ".zip", context.cacheDir)
        try {
            for (bytes in listOf(byteArrayOf(0xc3.toByte(), 0x28), "---\nname: unclosed\n".toByteArray(), ByteArray(256 * 1024 + 1) { 120 })) {
                source.writeBytes(bytes)
                val before = cacheOutputs()
                try { native.process(InputFile("reject", source.name, source), ProcessOptions()) {}; fail("Input should be rejected") }
                catch (_: ProcessingException) { /* expected, not silently copied */ }
                assertEquals(before, cacheOutputs())
            }
            ZipOutputStream(zip.outputStream()).use { out ->
                out.putNextEntry(ZipEntry("../words.yaml")); out.write("你好\n".toByteArray()); out.closeEntry()
            }
            val before = cacheOutputs()
            try { native.process(InputFile("reject-zip", zip.name, zip), ProcessOptions()) {}; fail("Unsafe path accepted") }
            catch (_: ProcessingException) { }
            assertEquals(before, cacheOutputs())
        } finally { native.close(); source.delete(); zip.delete() }
    }

    @Test fun auxiliaryTableLoadCancellationIsRetryable() {
        val tables = AuxTables(context)
        var checks = 0
        try {
            tables.map(AuxType.KIRAKIRA) { if (++checks == 3) throw CancellationException("test cancellation") }
            fail("Aux table inflation ignored cancellation")
        } catch (_: CancellationException) { }
        val retried = tables.map(AuxType.KIRAKIRA)
        assertTrue(retried.isNotEmpty())
        assertTrue(retried.containsKey("你"))
    }

    @Test fun cancellationDoesNotPublishPartialOutputAndNextRunIsClean() = runBlocking {
        val native = KotlinProcessingEngine(context)
        val source = File.createTempFile("dict-cancel-", ".txt", context.cacheDir)
        try {
            source.bufferedWriter().use { writer -> repeat(50_000) { writer.write("你好\tni;old hao;old\t5\n") } }
            val before = cacheOutputs()
            try {
                native.process(InputFile("cancel-test", source.name, source), ProcessOptions()) { progress ->
                    // Reach the bounded chunk pipeline before cancellation, then verify workers join and clean up.
                    if (progress >= 0.2f) throw CancellationException("test cancellation")
                }
                fail("Expected cancellation")
            } catch (_: CancellationException) { }
            assertEquals(before, cacheOutputs())
            source.writeText("你好\tni;old hao;old\t5\n")
            val result = native.process(InputFile("next-test", source.name, source), ProcessOptions()) {}
            try { assertEquals(1, result.result.totalLines); assertEquals(1, result.result.auxReplaced) }
            finally { remove(result) }
        } finally { native.close(); source.delete() }
    }
    @Test fun nativePinyinMatchesKotlinReferenceForPhraseAndContextCorpus() {
        val native = NativePinyinBridge(context.assets)
        val reference = KotlinPinyin { context.assets.open("kotlin_pinyin.tsv") }
        val corpus = listOf(
            "银行", "重庆", "一模一样", "看一看", "看不看", "不对", "不是", "一段", "一的",
            "了", "了好", "々", "你々", "甲々", "妈妈", "孩子", "女儿", "绿叶", "嗯",
            "中华人民共和国", "重庆银行行长", "𠀀", "未知龘", "123", "A你好1",
        )
        for (word in corpus) {
            val actualCanonical = native.generateCanonical(word)
            val expectedToned = reference.generate(word, ToneMode.TONED)
            if (expectedToned == null) {
                assertNull("native should reject unsupported word: $word", actualCanonical)
            } else {
                assertNotNull("C++ native path is unavailable: $word", actualCanonical)
                assertEquals("C++ / TONED / $word", expectedToned, actualCanonical!!.map { KotlinPinyin.format(it, ToneMode.TONED) })
                for (tone in ToneMode.entries) {
                    assertEquals("C++ / $tone / $word", reference.generate(word, tone), actualCanonical.map { KotlinPinyin.format(it, tone) })
                }
            }
        }
    }
}
