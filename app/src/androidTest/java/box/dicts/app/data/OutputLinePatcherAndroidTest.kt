package box.dicts.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OutputLinePatcherAndroidTest {
    @Test
    fun patchedRevisionPreservesLineEndingsAndLeavesManagedSourceUntouched() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = File(context.cacheDir, "line-patch-test-" + System.nanoTime()).apply { mkdirs() }
        val source = File(directory, "source.bin")
        val destination = File(directory, "candidate.bin")
        val original = "\uFEFFheader\r\n\r\n你好\tni hao;aux\t5\r\n末行\tzi\t1"
        val expected = "\uFEFFheader\r\n\r\n你好\tni hou;aux\t5\r\n末行\tzi\t1"
        try {
            source.writeText(original, Charsets.UTF_8)
            assertTrue(OutputLinePatcher.replaceReading(
                output = destination, source = source, line = 3, pinyinColumn = 2,
                wordColumn = 1, syllableIndex = 1, reading = "hou", auxSeparator = ";",
                replacementValue = "hou", expectedValue = "hao", expectedWord = "你好",
            ))
            assertEquals(expected, destination.readText(Charsets.UTF_8))
            assertEquals(original, source.readText(Charsets.UTF_8))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun staleExpectedWordDoesNotPublishCandidate() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = File(context.cacheDir, "line-patch-test-" + System.nanoTime()).apply { mkdirs() }
        val source = File(directory, "source.bin")
        val destination = File(directory, "candidate.bin")
        val original = "你好\tni hao\t5\n"
        try {
            source.writeText(original, Charsets.UTF_8)
            assertFalse(OutputLinePatcher.replaceReading(
                output = destination, source = source, line = 1, pinyinColumn = 2,
                wordColumn = 1, syllableIndex = 1, reading = "hou", auxSeparator = ";",
                replacementValue = "hou", expectedValue = "hao", expectedWord = "错字",
            ))
            assertFalse(destination.exists())
            assertEquals(original, source.readText(Charsets.UTF_8))
        } finally {
            directory.deleteRecursively()
        }
    }
    @Test
    fun cancellationRollsBackAtomicCandidateAndPreservesSource() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = File(context.cacheDir, "line-patch-test-" + System.nanoTime()).apply { mkdirs() }
        val source = File(directory, "source.bin")
        val destination = File(directory, "candidate.bin")
        val original = "你好\tni hao\t5\n"
        try {
            source.writeText(original, Charsets.UTF_8)
            var cancelled = false
            var activeChecks = 0
            try {
                OutputLinePatcher.replaceReading(
                    output = destination, source = source, line = 1, pinyinColumn = 2,
                    wordColumn = 1, syllableIndex = 1, reading = "hou", auxSeparator = ";",
                    replacementValue = "hou", expectedValue = "hao", expectedWord = "你好",
                    checkActive = {
                        if (++activeChecks >= 2) throw java.util.concurrent.CancellationException("test cancellation")
                    },
                )
            } catch (_: java.util.concurrent.CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
            assertTrue(activeChecks >= 2)
            assertFalse(destination.exists())
            assertFalse(File(destination.path + ".new").exists())
            assertEquals(original, source.readText(Charsets.UTF_8))
        } finally {
            directory.deleteRecursively()
        }
    }

}
