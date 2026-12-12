package box.dicts.app.data

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProcessingPipelineAndroidTest {
    @Test
    fun auxiliaryRewritePreservesWeightsAndMixedLineEndings() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val table = AuxTables(context).map(AuxType.KIRAKIRA)
        val niCode = table["你"]
        val haoCode = table["好"]
        assertNotNull(niCode)
        assertNotNull(haoCode)
        val row = "你好\tni;old hao;old\t5"
        val delimiters = listOf("\r\n", "\r", "\n", "")
        val inputText = buildString { delimiters.forEach { append(row).append(it) } }
        val expectedRow = "你好\tni;" + niCode + " hao;" + haoCode + "\t5"
        val expected = buildString { delimiters.forEach { append(expectedRow).append(it) } }
        val source = File.createTempFile("dict-pipeline-", ".txt", context.cacheDir)
        source.writeText(inputText, Charsets.UTF_8)
        val engine = KotlinProcessingEngine(context)
        val outputs = mutableListOf<File>()
        try {
            val outcome = engine.process(InputFile("pipeline-test", source.name, source), ProcessOptions(
                mode = ProcessMode.AUX_ONLY, auxType = AuxType.KIRAKIRA, auxSeparator = ";",
                replaceAux = true, replacePinyin = false,
            )) {}
            outputs += outcome.outputs.map { it.file }
            assertEquals(4, outcome.result.totalLines)
            assertEquals(4, outcome.result.auxReplaced)
            assertEquals(expected, outcome.outputs.single().file.readText(Charsets.UTF_8))
        } finally {
            outputs.forEach { it.delete() }
            source.delete()
            engine.close()
        }
    }

    @Test
    fun generatedPolyphonicRowsAreStillReportedAndPersisted() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val table = AuxTables(context).map(AuxType.KIRAKIRA)
        assertNotNull(table["银"])
        assertNotNull(table["行"])
        val source = File.createTempFile("dict-pipeline-", ".txt", context.cacheDir)
        source.writeText("银行\t\t5\n", Charsets.UTF_8)
        val engine = KotlinProcessingEngine(context)
        val outputs = mutableListOf<File>()
        val detailFiles = mutableListOf<File>()
        try {
            val outcome = engine.process(InputFile("polyphonic-test", source.name, source), ProcessOptions(
                mode = ProcessMode.PINYIN_AND_AUX, auxType = AuxType.KIRAKIRA, auxSeparator = ";",
                replaceAux = true, replacePinyin = false,
            )) {}
            outputs += outcome.outputs.map { it.file }
            outcome.result.ambiguousFiles.forEach { detailFiles += File(it.dataPath); detailFiles += File(it.indexPath) }
            assertTrue(outcome.result.ambiguousCount > 0)
            assertTrue(outcome.result.ambiguousFiles.sumOf { it.count } > 0)
            val summary = outcome.result.ambiguousFiles.single()
            val indexFile = File(summary.indexPath)
            val dataFile = File(summary.dataPath)
            assertEquals("one 8-byte index offset per detail", summary.count.toLong() * 8L, indexFile.length())
            val indexOffsets = java.io.RandomAccessFile(indexFile, "r").use { index ->
                index.seek(summary.startIndex.toLong() * 8L)
                List(summary.count) { index.readLong() }
            }
            val data = dataFile.readBytes()
            val page = AmbiguousDetailReader.readPage(summary, 0, summary.count.coerceAtMost(500), "")
            assertEquals(summary.count.coerceAtMost(500), page.entries.size)
            var expectedOffset = 0
            page.entries.forEachIndexed { index, entry ->
                assertEquals("index points at the next UTF-8 record byte", expectedOffset.toLong(), indexOffsets[index])
                var end = expectedOffset
                while (end < data.size && data[end] != 10.toByte()) end++
                assertTrue("record has a terminating newline", end < data.size)
                val encoded = String(data, expectedOffset, end - expectedOffset, Charsets.UTF_8)
                val decoded = AmbiguousDetailReader.decodeEntry(encoded, summary)
                assertEquals(entry.fileId, decoded.fileId)
                assertEquals(entry.line, decoded.line)
                assertEquals(entry.word, decoded.word)
                expectedOffset = end + 1
            }
            val cacheRoot = context.cacheDir.canonicalPath + File.separator
            outcome.outputs.forEach { assertTrue("Generated output must count as Android cache", it.file.canonicalPath.startsWith(cacheRoot)) }
            outcome.result.ambiguousFiles.forEach {
                assertTrue("Generated detail must count as Android cache", File(it.dataPath).canonicalPath.startsWith(cacheRoot))
                assertTrue("Detail index must count as Android cache", File(it.indexPath).canonicalPath.startsWith(cacheRoot))
            }
        } finally {
            outputs.forEach { it.delete() }
            detailFiles.forEach { it.delete() }
            source.delete()
            engine.close()
        }
    }
    @Test
    fun declaredWeightColumnIsNotShiftedByPaddedFields() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val input = "---\nname: regression\ncolumns: [text, code, weight, stem]\n...\n你好\tni hao"
        val source = File.createTempFile("dict-weight-columns-", ".yaml", context.cacheDir)
        source.writeText(input, Charsets.UTF_8)
        val engine = KotlinProcessingEngine(context)
        val outputs = mutableListOf<File>()
        try {
            val outcome = engine.process(
                InputFile("weight-columns-test", source.name, source),
                ProcessOptions(mode = ProcessMode.PINYIN_ONLY, replacePinyin = false),
            ) {}
            outputs += outcome.outputs.map { it.file }
            assertEquals(input + "\t120", outcome.outputs.single().file.readText(Charsets.UTF_8))
        } finally {
            outputs.forEach { it.delete() }
            source.delete()
            engine.close()
        }
    }

    @Test
    fun digitWordAcceptedForParsingDoesNotGainWeight() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val input = "---\nname: digit-regression\ncolumns: [text, code, weight]\n...\n1\tyi\t"
        val source = File.createTempFile("dict-digit-weight-", ".yaml", context.cacheDir)
        source.writeText(input, Charsets.UTF_8)
        val engine = KotlinProcessingEngine(context)
        val outputs = mutableListOf<File>()
        try {
            val outcome = engine.process(
                InputFile("digit-weight-test", source.name, source),
                ProcessOptions(mode = ProcessMode.PINYIN_ONLY, replacePinyin = false),
            ) {}
            outputs += outcome.outputs.map { it.file }
            assertEquals(input, outcome.outputs.single().file.readText(Charsets.UTF_8))
        } finally {
            outputs.forEach { it.delete() }
            source.delete()
            engine.close()
        }
    }
}
