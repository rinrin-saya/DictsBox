package box.dicts.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises JNI directly so Kotlin fallback cannot hide a native mismatch. */
@RunWith(AndroidJUnit4::class)
class NativePinyinAndroidTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun nativeMatchesKotlinAcrossContextsAndPinnedPhraseCorpus() {
        val bridge = NativePinyinBridge(context.assets)
        val reference = KotlinPinyin { context.assets.open("kotlin_pinyin.tsv") }
        // Cover every generated character, phrase and zi key, not a 256-phrase sample.
        val words = context.assets.open("kotlin_pinyin.tsv").bufferedReader().useLines { lines ->
            lines.filter { it.startsWith("C\t") || it.startsWith("P\t") || it.startsWith("Z\t") }
                .mapNotNull { it.split('\t').getOrNull(1) }.distinct().toList()
        }
        val phrases = words.filter { it.codePointCount(0, it.length) > 1 }
        val corpus = (listOf(
            "", "银行", "重庆", "一模一样", "看一看", "看不看", "不对", "不是", "一段", "一的",
            "了", "了好", "々", "你々", "甲々", "妈妈", "孩子", "女儿", "绿叶", "嗯",
            "一嗯", "不嗯", "中华人民共和国", "重庆银行行长", "𠀀", "未知龘", "123", "A你好1",
        ) + words + phrases.take(1024).map { "一${it}不" }).distinct()

        for (word in corpus) {
            val expected = reference.generate(word, ToneMode.TONED)
            val actual = bridge.generateCanonical(word)
            if (expected == null) {
                assertNull("unexpected native reading for $word", actual)
            } else {
                assertNotNull("native library/data unavailable for $word", actual)
                assertEquals("native mismatch for $word", expected, actual!!.map {
                    KotlinPinyin.format(it, ToneMode.TONED)
                })
                for (tone in ToneMode.entries) {
                    assertEquals("$tone mismatch for $word", reference.generate(word, tone), actual.map {
                        KotlinPinyin.format(it, tone)
                    })
                }
            }
        }
    }

    @Test fun nativePreInterruptedEntryRejectsEmptyKnownAndUnknownWords() {
        val bridge = NativePinyinBridge(context.assets)
        assertNotNull(bridge.generateCanonical("你"))
        val wasInterrupted = Thread.interrupted()
        try {
            // The bridge does not inspect interruption: even empty/unknown inputs must
            // reach the JNI entry check instead of returning an ordinary value/null.
            for (word in listOf("", "银行", "not-a-pinyin-word")) {
                Thread.currentThread().interrupt()
                val failure = runCatching { bridge.generateCanonical(word) }.exceptionOrNull()
                assertTrue("pre-interrupted JNI call returned normally for '$word': $failure",
                    failure is CancellationException)
                assertTrue("JNI must not consume the caller's interrupt", Thread.currentThread().isInterrupted)
            }
        } finally {
            Thread.interrupted()
            if (wasInterrupted) Thread.currentThread().interrupt()
        }
    }

    @Test fun nativeCancellationPropagatesThreadInterruption() {
        val bridge = NativePinyinBridge(context.assets)
        assertNotNull(bridge.generateCanonical("你"))
        val failure = AtomicReference<Throwable?>(null)
        val retainedInterrupt = AtomicBoolean(false)
        val stop = AtomicBoolean(false)
        val completedCalls = AtomicInteger()
        val started = CountDownLatch(1)
        val word = "银行重庆一嗯不嗯".repeat(2048)
        assertEquals(16_384, word.codePointCount(0, word.length))
        val worker = Thread({
            try {
                // One call may finish before the parent gets scheduled. Keep making
                // real JNI calls so cancellation cannot race an already-finished worker.
                // Only native code observes the interrupt or throws cancellation;
                // stop is reserved for finally-cleanup if an assertion fails.
                while (!stop.get()) {
                    val result = bridge.generateCanonical(word)
                    assertNotNull("long-word fixture did not execute native pinyin", result)
                    assertEquals(word.length, result!!.size)
                    completedCalls.incrementAndGet()
                    started.countDown()
                }
            } catch (error: Throwable) {
                failure.set(error)
                retainedInterrupt.set(Thread.currentThread().isInterrupted)
            } finally {
                started.countDown()
            }
        }, "native-pinyin-cancellation-test").apply { isDaemon = true }
        worker.start()
        try {
            assertTrue("native worker did not complete its first call", started.await(10, TimeUnit.SECONDS))
            assertTrue("native warm-up failed: ${failure.get()}", completedCalls.get() > 0)
            worker.interrupt()
            worker.join(5000L)
            assertFalse("native calls did not observe interruption", worker.isAlive)
            assertTrue("native cancellation was swallowed: ${failure.get()}", failure.get() is CancellationException)
            assertTrue("native cancellation cleared the interrupt", retainedInterrupt.get())
        } finally {
            stop.set(true)
            worker.interrupt()
            worker.join(5000L)
        }
    }
}
