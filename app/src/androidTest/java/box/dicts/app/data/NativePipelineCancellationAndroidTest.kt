package box.dicts.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Uses only this test's temporary input/outputs. Never removes pre-existing session data. */
@RunWith(AndroidJUnit4::class)
class NativePipelineCancellationAndroidTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun outputArtifacts(): Set<String> = listOf(context.cacheDir, ProcessingArtifactCache(context).directory)
        .flatMap { it.listFiles().orEmpty().toList() }
        .filter { it.isFile && it.name.startsWith("dict-out-") }.map { it.absolutePath }.toSet()

    private fun detailArtifacts(): Set<String> = ProcessingArtifactCache(context).details
        .listFiles().orEmpty().filter { it.isFile && it.name.startsWith("dict-details-") }
        .map { it.absolutePath }.toSet()

    private fun removeOutcome(outcome: ProcessOutcome?) {
        outcome ?: return
        val files = outcome.outputs.map { it.file } + outcome.result.ambiguousFiles.flatMap {
            listOf(File(it.dataPath), File(it.indexPath))
        }
        files.distinctBy { it.absolutePath }.forEach {
            assertTrue("Could not remove test-owned output ${it.name}", !it.exists() || it.delete())
        }
    }

    @Test(timeout = 120_000)
    fun externalCancelAndJoinLeavesNoOutputsOrDetailsAndSameEngineCanRunAgain() = runBlocking {
        val source = File.createTempFile("native-external-cancel-", ".txt", context.cacheDir)
        val beforeOutputs = outputArtifacts()
        val beforeDetails = detailArtifacts()
        val engine = KotlinProcessingEngine(context)
        val reachedWork = CompletableDeferred<Unit>()
        val releaseCoordinator = CountDownLatch(1)
        val gated = AtomicBoolean(false)
        val observedCancellation = AtomicBoolean(false)
        val published = AtomicReference<ProcessOutcome?>(null)
        val options = ProcessOptions(mode = ProcessMode.PINYIN_ONLY)
        var job: Job? = null
        var rerun: ProcessOutcome? = null
        try {
            source.bufferedWriter(Charsets.UTF_8).use { writer ->
                repeat(50_000) { writer.write("银行\t\t5\n") }
            }
            val work = launch(Dispatchers.Default) {
                try {
                    val outcome = engine.process(InputFile("native-cancel", source.name, source), options) { progress ->
                        // Wait until real chunks have produced detail sidecars, not just prewarm or
                        // the final publication callback. The parent coroutine initiates cancellation;
                        // this callback never manufactures a CancellationException.
                        if (progress >= 0.2f && progress < 0.95f && detailArtifacts() != beforeDetails &&
                            gated.compareAndSet(false, true)
                        ) {
                            reachedWork.complete(Unit)
                            check(releaseCoordinator.await(15, TimeUnit.SECONDS)) { "Cancellation handshake timed out" }
                        }
                    }
                    published.set(outcome)
                } catch (error: CancellationException) {
                    observedCancellation.set(true)
                    throw error
                }
            }
            job = work
            work.invokeOnCompletion { error ->
                if (!reachedWork.isCompleted) {
                    reachedWork.completeExceptionally(error ?: AssertionError("Processing ended before the cancellation handshake"))
                }
            }
            withTimeout(60_000) { reachedWork.await() }
            assertTrue("Cancellation must target active processing", work.isActive)
            assertTrue("The fixture must exercise real detail-file cleanup", detailArtifacts() != beforeDetails)
            work.cancel(CancellationException("external native pipeline test"))
            releaseCoordinator.countDown()
            withTimeout(20_000) { work.cancelAndJoin() }
            assertTrue(work.isCancelled)
            assertTrue("Processing swallowed the cancellation", observedCancellation.get())
            assertNull("Cancelled work published an outcome", published.get())
            assertEquals("Cancelled output/chunk files leaked", beforeOutputs, outputArtifacts())
            assertEquals("Cancelled JSONL/index sidecars leaked", beforeDetails, detailArtifacts())

            // Reuse the same coordinator/worker pool: interrupted workers must not poison the next run.
            source.writeText("银行\t\t5\n", Charsets.UTF_8)
            val outcome = withTimeout(30_000) {
                engine.process(InputFile("native-after-cancel", source.name, source), options) {}
            }
            rerun = outcome
            val oracle = KotlinDictionarySession(options, emptyMap(),
                KotlinPinyin { context.assets.open("kotlin_pinyin.tsv") })
            oracle.prepareForChunks()
            assertEquals(oracle.convertLine("银行\t\t5") + "\n", outcome.outputs.single().file.readText(Charsets.UTF_8))
            assertEquals(1, outcome.result.totalLines)
            assertEquals(1, outcome.result.pinyinAdded)
            assertEquals(1, outcome.result.ambiguousCount)
            assertEquals(1, outcome.result.ambiguousFiles.sumOf { it.count })
        } finally {
            releaseCoordinator.countDown()
            try {
                withContext(NonCancellable) { withTimeout(20_000) { job?.cancelAndJoin() } }
            } finally {
                engine.close()
                removeOutcome(published.get())
                removeOutcome(rerun)
                assertTrue("Could not remove temporary input", !source.exists() || source.delete())
            }
        }
        assertEquals("Rerun output cleanup leaked", beforeOutputs, outputArtifacts())
        assertEquals("Rerun detail cleanup leaked", beforeDetails, detailArtifacts())
    }
}
