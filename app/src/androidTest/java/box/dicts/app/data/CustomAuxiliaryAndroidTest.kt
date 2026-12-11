package box.dicts.app.data

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CustomAuxiliaryAndroidTest {
    private class Fixture : AutoCloseable {
        private val base = ApplicationProvider.getApplicationContext<Context>()
        val root = File(base.filesDir, "custom-aux-test-" + UUID.randomUUID()).apply { check(mkdir()) }
        val context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
            override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
            override fun getNoBackupFilesDir(): File = File(root, "no-backup").apply { mkdirs() }
        }
        val store = CustomAuxTableStore(context)
        fun import(csv: String, name: String = "table.csv", checkActive: () -> Unit = {}) =
            csv.byteInputStream().use { store.replaceCsv(name, it, checkActive) }
        override fun close() { check(root.name.startsWith("custom-aux-test-")); root.deleteRecursively() }
    }

    @Test fun replacementIsOneUserTableAndFreshLoadersSeeTheSameData() {
        Fixture().use { fixture ->
            val tables = AuxTables(fixture.context)
            fixture.import("字,辅码\n你,aa\n好,bb\n")
            assertEquals(mapOf("你" to "aa", "好" to "bb"), tables.map(AuxType.OTHER))
            assertEquals("aa", org.json.JSONObject(tables.json(AuxType.OTHER)).getString("你"))
            fixture.import("字,辅码\n丰,\"sl,af,al\"\n𱉼,gn\n")
            val expected = mapOf("丰" to "sl,af,al", "𱉼" to "gn")
            assertEquals(expected, tables.map(AuxType.OTHER))
            assertEquals(expected, CustomAuxTableStore(fixture.context).load())
            assertFalse(tables.json(AuxType.OTHER).contains("你"))
            assertEquals(listOf("other.csv"), fixture.store.directory.list().orEmpty().sorted())
        }
    }

    @Test fun invalidAndCancelledImportsKeepThePreviousUserTable() {
        Fixture().use { fixture ->
            fixture.import("字,辅码\n你,aa\n")
            val prior = fixture.store.dataFile.readBytes()
            assertThrows(IllegalArgumentException::class.java) { fixture.import("字,辅码\n你,bad\n") }
            assertThrows(IllegalArgumentException::class.java) { fixture.import("字,辅码\n你,bb\n", "table.txt") }
            assertThrows(CancellationException::class.java) {
                fixture.import("字,辅码\n你,bb\n") { throw CancellationException("cancel candidate") }
            }
            assertArrayEquals(prior, fixture.store.dataFile.readBytes())
            assertEquals(mapOf("你" to "aa"), fixture.store.load())
        }
    }

    @Test fun cancellationBeforeAtomicCommitRestoresThePreviousTable() {
        Fixture().use { fixture ->
            fixture.import("字,辅码\n你,aa\n")
            val prior = fixture.store.dataFile.readBytes()
            val pending = File(fixture.store.dataFile.path + ".new")
            assertThrows(CancellationException::class.java) {
                fixture.import("字,辅码\n好,bb\n") {
                    if (pending.exists()) throw CancellationException("cancel publication")
                }
            }
            assertArrayEquals(prior, fixture.store.dataFile.readBytes())
            assertFalse(pending.exists())
        }
    }

    @Test fun clearingCacheAndSessionTemporaryFilesDoesNotRemoveUserTable() {
        Fixture().use { fixture ->
            fixture.import("字,辅码\n你,aa\n")
            assertTrue(fixture.store.dataFile.canonicalPath.startsWith(fixture.context.filesDir.canonicalPath + File.separator))
            File(fixture.context.cacheDir, "cache.bin").writeText("discard")
            assertTrue(fixture.context.cacheDir.deleteRecursively())
            assertTrue(AppTemporaryFiles.pruneProcessingOutputs(fixture.context.cacheDir))
            assertEquals(mapOf("你" to "aa"), CustomAuxTableStore(fixture.context).load())
        }
    }

    @Test fun missingTableFailsAuxiliaryWorkButNotPinyinOrStripModes() = runBlocking {
        Fixture().use { fixture ->
            assertThrows(ProcessingException::class.java) { AuxTables(fixture.context).map(AuxType.OTHER) }
            val source = File(fixture.context.cacheDir, "source.txt").apply { writeText("你好\tni;aa hao;bb\t5\n") }
            val engine = KotlinProcessingEngine(fixture.context)
            try {
                try {
                    engine.process(InputFile("missing", source.name, source), ProcessOptions(mode = ProcessMode.AUX_ONLY, auxType = AuxType.OTHER)) {}
                    fail("Auxiliary work must not silently use an empty or built-in table")
                } catch (_: ProcessingException) { }
                for (mode in listOf(ProcessMode.PINYIN_ONLY, ProcessMode.AUX_STRIP)) {
                    val outcome = engine.process(InputFile("no-aux", source.name, source), ProcessOptions(mode = mode, auxType = AuxType.OTHER)) {}
                    try { assertEquals(1, outcome.result.totalLines) } finally { remove(outcome) }
                }
            } finally { engine.close() }
        }
    }

    @Test fun nativeProcessingUsesOneSnapshotThenReloadsTheReplacementOnNextRun() = runBlocking {
        Fixture().use { fixture ->
            fixture.import("字,辅码\n你,aa\n好,bb\n")
            val source = File(fixture.context.cacheDir, "source.txt").apply { writeText("你好\tni;old hao;old\t5\n".repeat(2048)) }
            val engine = KotlinProcessingEngine(fixture.context)
            var replaced = false
            val options = ProcessOptions(mode = ProcessMode.AUX_ONLY, auxType = AuxType.OTHER)
            try {
                val first = engine.process(InputFile("first", source.name, source), options) { progress ->
                    if (!replaced && progress == 0f) {
                        fixture.import("字,辅码\n你,cc\n好,dd\n")
                        replaced = true
                    }
                }
                try {
                    assertTrue(replaced)
                    assertEquals("你好\tni;aa hao;bb\t5\n".repeat(2048), first.outputs.single().file.readText())
                } finally { remove(first) }
                val second = engine.process(InputFile("second", source.name, source), options) {}
                try { assertEquals("你好\tni;cc hao;dd\t5\n".repeat(2048), second.outputs.single().file.readText()) }
                finally { remove(second) }
            } finally { engine.close() }
        }
    }

    private fun remove(outcome: ProcessOutcome) {
        outcome.outputs.forEach { it.file.delete() }
        outcome.result.ambiguousFiles.forEach { File(it.dataPath).delete(); File(it.indexPath).delete() }
    }
}
