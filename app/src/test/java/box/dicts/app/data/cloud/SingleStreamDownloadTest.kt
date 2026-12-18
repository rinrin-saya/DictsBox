package box.dicts.app.data.cloud

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real client and file IO with deterministic HTTPS replies; no live service or retry delays. */
class SingleStreamDownloadTest {
    @get:Rule val temporary = TemporaryFolder()
    private val body = ByteArray(8 * 1024 * 1024 + 127) { (it * 31).toByte() }
    private fun digest() = CloudChecks.hex(MessageDigest.getInstance("SHA-256").digest(body))
    private fun target() = File(temporary.newFolder(), "payload")

    private class Fixture(val body: ByteArray, val mode: String = "ok") {
        val requests = mutableListOf<Reply>()
        val waits = mutableListOf<Long>()
        val messages = mutableListOf<String>()
        val readStarted = CountDownLatch(1)
        private val releaseRead = CountDownLatch(1)
        var streams = 0
        var maximumStreams = 0
        fun open(url: URL): HttpURLConnection = Reply(url, requests.size + 1).also { requests += it }
        inner class Reply(url: URL, val attempt: Int) : HttpURLConnection(url) {
            @Volatile var disconnected = false
            private val data = when (mode) {
                "short" -> body.copyOf(body.size - 1)
                "long", "long-close" -> body.copyOf(body.size + 1)
                "html-body" -> " <!doctype html><html>error</html>".toByteArray()
                else -> body
            }
            override fun connect() {}
            override fun usingProxy() = false
            override fun disconnect() { disconnected = true; releaseRead.countDown() }
            override fun getResponseCode() = mode.toIntOrNull() ?: 200
            override fun getContentLengthLong() = when (mode) {
                "unknown" -> -1L
                "oversize" -> CloudChecks.MAX_DOWNLOAD_BYTES + 1
                "html-body" -> data.size.toLong()
                else -> body.size.toLong()
            }
            override fun getContentType() = when (mode) {
                "html" -> "text/html"
                "multipart" -> "multipart/byteranges"
                "json" -> "application/json"
                else -> "application/octet-stream"
            }
            override fun getContentEncoding(): String? = if (mode == "encoding") "gzip" else null
            override fun getHeaderField(name: String): String? = when {
                name.equals("Accept-Ranges", true) -> "bytes"
                name.equals("ETag", true) -> "\"version-1\""
                else -> null
            }
            override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
            override fun getInputStream(): InputStream {
                streams++
                maximumStreams = maxOf(maximumStreams, streams)
                return object : ByteArrayInputStream(data) {
                    private var closed = false
                    override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                        if (mode == "blocked" && pos == 0) {
                            readStarted.countDown()
                            try {
                                if (!releaseRead.await(5, TimeUnit.SECONDS) || disconnected) throw IOException("disconnected")
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                throw IOException("interrupted")
                            }
                        }
                        if (mode == "io" || (mode == "flaky" && attempt <= 2 && pos >= 65_536)) {
                            throw SocketTimeoutException("https://example.com/private?signature=must-not-leak")
                        }
                        return super.read(bytes, offset, count)
                    }
                    override fun close() {
                        if (!closed) { closed = true; streams-- }
                        super.close()
                        if (mode == "close" || mode == "long-close") throw IOException("must-not-leak")
                    }
                }
            }
        }
        fun client(check: () -> Unit = {}, progress: (Long, Long?) -> Unit = { _, _ -> }) =
            GitHubCloudClient("sample-token", onProgress = { messages += it }, checkCancelled = check,
                onDownloadProgress = progress).apply {
                connectionFactory = ::open
                downloadRetryWait = { milliseconds, active -> waits += milliseconds; active() }
            }
        fun assertClosed() {
            assertEquals(0, streams)
            assertTrue(requests.all { it.disconnected })
            assertTrue(requests.all { it.getRequestProperty("Range") == null && it.getRequestProperty("If-Range") == null })
        }
    }

    private fun assertUnpublished(file: File, server: Fixture) {
        assertFalse(file.exists())
        assertTrue(file.parentFile!!.listFiles().orEmpty().isEmpty())
        server.assertClosed()
    }

    @Test fun largeFileUsesOneFullResponseEvenWhenRangesAreAdvertised() {
        val server = Fixture(body)
        val events = mutableListOf<Pair<Long, Long?>>()
        val result = server.client(progress = { bytes, total -> events += bytes to total })
            .download(RemoteAsset("large.gram", "https://example.com/data", body.size.toLong(), digest()), target())
        assertArrayEquals(body, result.readBytes())
        assertEquals(1, server.requests.size)
        assertEquals(1, server.maximumStreams)
        assertEquals(0L to body.size.toLong(), events.first())
        assertEquals(body.size.toLong() to body.size.toLong(), events.last())
        assertTrue(events.zipWithNext().all { (a, b) -> a.first <= b.first })
        assertTrue(events.all { it.second == body.size.toLong() && it.first <= body.size })
        assertEquals("下载完成", server.messages.last())
        val request = server.requests.single()
        assertEquals(30_000, request.connectTimeout)
        assertEquals(120_000, request.readTimeout)
        assertFalse(request.instanceFollowRedirects)
        assertEquals("identity", request.getRequestProperty("Accept-Encoding"))
        server.assertClosed()
    }

    @Test fun unknownTotalStaysUnknownThroughoutTheSingleStream() {
        val server = Fixture(body, "unknown")
        val totals = mutableListOf<Long?>()
        assertArrayEquals(body, server.client(progress = { _, total -> totals += total })
            .downloadUrl("https://example.com/data", target()).readBytes())
        assertEquals(1, server.requests.size)
        assertTrue(totals.isNotEmpty() && totals.all { it == null })
        server.assertClosed()
    }

    @Test fun interruptionsRestartFromZeroAndOnlyTheCompleteResponseIsPublished() {
        val server = Fixture(body, "flaky")
        val progress = mutableListOf<Long>()
        assertArrayEquals(body, server.client(progress = { bytes, _ -> progress += bytes })
            .download(RemoteAsset("data", "https://example.com/data", body.size.toLong(), digest()), target()).readBytes())
        assertEquals(3, server.requests.size)
        assertEquals(1, server.maximumStreams)
        assertEquals(3, progress.count { it == 0L })
        assertEquals(body.size.toLong(), progress.last())
        assertEquals(listOf(3_000L, 3_000L), server.waits)
        assertTrue(server.messages.any { "3秒后重新下载 1/2" in it })
        assertTrue(server.messages.any { "3秒后重新下载 2/2" in it })
        assertFalse(server.messages.any { "分块" in it || "回退" in it })
        server.assertClosed()
    }

    @Test fun transportShortBodiesTransientStatusesAndCloseFailuresHaveOneSharedRetryBudget() {
        for (mode in listOf("io", "short", "503", "429", "close")) {
            val server = Fixture(body, mode)
            val file = target()
            val error = assertThrows(CloudException::class.java) { server.client().downloadUrl("https://example.com/data", file) }
            assertTrue(error.message.orEmpty().contains("重试2次"))
            assertFalse(error.message.orEmpty().contains("must-not-leak"))
            assertEquals(3, server.requests.size)
            assertEquals(listOf(3_000L, 3_000L), server.waits)
            assertUnpublished(file, server)
        }
    }

    @Test fun invalidResponsesDoNotRetryOrPublishAndNeverLeakHandles() {
        for (mode in listOf("401", "404", "206", "416", "html", "html-body", "multipart", "encoding", "oversize", "long", "long-close", "json")) {
            val server = Fixture(body, mode)
            val file = target()
            val error = assertThrows(CloudException::class.java) {
                server.client().downloadUrl("https://api.github.com/repos/a/b/releases/assets/17", file)
            }
            assertFalse(error.message.orEmpty().contains("must-not-leak"))
            assertEquals(mode, 1, server.requests.size)
            assertTrue(server.waits.isEmpty())
            assertUnpublished(file, server)
        }
    }

    @Test fun sizeAndDigestChecksRejectTheStagedFileBeforePublication() {
        val assets = listOf(
            RemoteAsset("a", "https://example.com/data", body.size.toLong() + 1),
            RemoteAsset("a", "https://example.com/data", body.size.toLong(), "0".repeat(64)),
            RemoteAsset("a", "https://example.com/data", body.size.toLong(), gitBlob = "0".repeat(40)),
        )
        for (asset in assets) {
            val server = Fixture(body)
            val file = target()
            assertThrows(CloudException::class.java) { server.client().download(asset, file) }
            assertEquals(1, server.requests.size)
            assertTrue(server.waits.isEmpty())
            assertUnpublished(file, server)
        }
    }

    @Test fun cancellationClosesTheStreamAndLeavesNoResumablePayload() {
        val server = Fixture(body)
        val file = target()
        var cancelled = false
        val client = server.client(check = { if (cancelled) throw CancellationException() },
            progress = { bytes, _ -> if (bytes > 0L) cancelled = true })
        assertThrows(CancellationException::class.java) { client.downloadUrl("https://example.com/data", file) }
        assertEquals(1, server.requests.size)
        assertTrue(server.waits.isEmpty())
        assertUnpublished(file, server)
        val next = Fixture(body)
        assertArrayEquals(body, next.client().downloadUrl("https://example.com/data", file).readBytes())
        assertEquals(1, next.requests.size)
        next.assertClosed()
    }

    @Test fun cancellationAfterOpeningTheConnectionStillDisconnectsIt() {
        val server = Fixture(body)
        val file = target()
        var cancelled = false
        val client = server.client(check = { if (cancelled) throw CancellationException() }).apply {
            connectionFactory = { url -> server.open(url).also { cancelled = true } }
        }
        assertThrows(CancellationException::class.java) { client.downloadUrl("https://example.com/data", file) }
        assertEquals(1, server.requests.size)
        assertUnpublished(file, server)
    }

    @Test fun activeDownloadCancellationDisconnectsABlockedReadImmediately() {
        val server = Fixture(body, "blocked")
        val file = target()
        val cancelled = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>()
        val client = server.client(check = { if (cancelled.get()) throw CancellationException() })
        val worker = Thread {
            try { client.downloadUrl("https://example.com/data", file) }
            catch (error: Throwable) { failure.set(error) }
        }
        worker.start()
        assertTrue("download should enter its blocking read", server.readStarted.await(5, TimeUnit.SECONDS))
        cancelled.set(true)
        client.cancelActiveDownload()
        worker.join(5_000)
        assertFalse("cancellation should not wait for the read timeout", worker.isAlive)
        assertTrue(failure.get() is CancellationException)
        assertUnpublished(file, server)
    }

    @Test fun cancellationDuringTheRetryWaitDoesNotOpenAnotherConnection() {
        val server = Fixture(body, "io")
        val file = target()
        val client = server.client().apply {
            downloadRetryWait = { _, _ -> throw CancellationException() }
        }
        assertThrows(CancellationException::class.java) { client.downloadUrl("https://example.com/data", file) }
        assertEquals(1, server.requests.size)
        assertUnpublished(file, server)
    }

    @Test fun anExistingTargetIsNeverOverwrittenOrDownloaded() {
        val server = Fixture(body)
        val file = target().apply { writeText("keep") }
        assertThrows(CloudException::class.java) { server.client().downloadUrl("https://example.com/data", file) }
        assertEquals("keep", file.readText())
        assertTrue(server.requests.isEmpty())
    }

    @Test fun redirectsNeverRestoreAuthorizationAfterLeavingTheApi() {
        val requests = mutableListOf<HttpURLConnection>()
        val client = GitHubCloudClient("sample-token").apply {
            connectionFactory = { url -> object : HttpURLConnection(url) {
                override fun connect() {}
                override fun disconnect() {}
                override fun usingProxy() = false
                override fun getResponseCode() = if (url.path.endsWith("/18")) 200 else 302
                override fun getHeaderField(name: String): String? = if (name != "Location") null else
                    if (url.host == "api.github.com") "https://cdn.example.com/data" else "https://api.github.com/repos/a/b/releases/assets/18"
                override fun getContentLengthLong() = body.size.toLong()
                override fun getContentType() = "application/octet-stream"
                override fun getInputStream(): InputStream = ByteArrayInputStream(body)
            }.also { requests += it } }
        }
        assertArrayEquals(body, client.download(RemoteAsset("a", "https://api.github.com/repos/a/b/releases/assets/17",
            body.size.toLong(), digest()), target()).readBytes())
        assertEquals(3, requests.size)
        assertEquals("Bearer sample-token", requests.first().getRequestProperty("Authorization"))
        assertTrue(requests.drop(1).all { it.getRequestProperty("Authorization") == null })
        assertTrue(requests.all { it.getRequestProperty("Range") == null })
    }

    @Test fun downloadFailuresStaySpecificAndSanitized() {
        for (failure in listOf(SocketTimeoutException("must-not-leak"), UnknownHostException("must-not-leak"),
            SSLException("must-not-leak"), IOException("must-not-leak"))) {
            var requests = 0
            val client = GitHubCloudClient().apply {
                connectionFactory = { requests++; throw failure }
                downloadRetryWait = { _, active -> active() }
            }
            val file = target()
            val error = assertThrows(CloudException::class.java) { client.downloadUrl("https://example.com/data", file) }
            assertEquals(3, requests)
            assertTrue(error.message.orEmpty().contains("下载"))
            assertFalse(error.message.orEmpty().contains("上传"))
            assertFalse(error.message.orEmpty().contains("must-not-leak"))
            assertFalse(file.exists())
            assertTrue(file.parentFile!!.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun onlyTransportFailuresRetryTwiceWithoutAnAdditionalOuterBudget() {
        var attempts = 0
        val retries = mutableListOf<Int>()
        assertThrows(DownloadRetry.Exhausted::class.java) {
            DownloadRetry.run({}, { retries += it }, wait = { _, active -> active() }) {
                attempts++; throw DownloadRetry.NetworkFailure("下载中断")
            }
        }
        assertEquals(3, attempts)
        assertEquals(listOf(1, 2), retries)
        for (error in listOf(IOException("disk"), CloudException("protocol"))) {
            attempts = 0
            assertThrows(IOException::class.java) { DownloadRetry.run({}) { attempts++; throw error } }
            assertEquals(1, attempts)
        }
        attempts = 0
        assertThrows(DownloadRetry.Exhausted::class.java) {
            DownloadRetry.run({}, wait = { _, active -> active() }) {
                DownloadRetry.run({}, wait = { _, active -> active() }) {
                    attempts++; throw DownloadRetry.NetworkFailure("下载中断")
                }
            }
        }
        assertEquals(3, attempts)
    }

    @Test fun socketCloseFailureCannotMaskProtocolCancellationOrDiskErrors() {
        for (primary in listOf(CloudException("protocol"), IOException("disk full"), CancellationException())) {
            var attempts = 0
            val input = object : ByteArrayInputStream(byteArrayOf()) {
                override fun close() { throw IOException("https://example.com/private?secret=hidden") }
            }
            val actual = assertThrows(primary.javaClass) {
                DownloadRetry.run({}) {
                    attempts++
                    DownloadRetry.useInput(input) { throw primary }
                }
            }
            assertSame(primary, actual)
            assertEquals(1, attempts)
        }
    }

    @Test fun retryCountdownReportsEverySecondAndClearsWhenTheWaitEnds() {
        val countdown = mutableListOf<Int?>()
        var nanos = 0L
        DownloadRetry.waitForRetry({}, { milliseconds, active ->
            assertEquals(3_000L, milliseconds)
            for (elapsed in 0L..milliseconds step 100L) { nanos = elapsed * 1_000_000L; active() }
        }, nanoTime = { nanos }) { countdown += it }
        assertEquals(listOf(3, 2, 1, null), countdown)
    }

    @Test fun cancellationInsideTheWaitClearsCountdownAndPreventsAnotherAttempt() {
        var attempts = 0
        var cancelled = false
        val countdown = mutableListOf<Pair<Int, Int?>>()
        assertThrows(CancellationException::class.java) {
            DownloadRetry.run({ if (cancelled) throw CancellationException() }, wait = { milliseconds, active ->
                assertEquals(3_000L, milliseconds)
                cancelled = true
                active()
            }, onRetryCountdown = { attempt, seconds -> countdown += attempt to seconds }) {
                attempts++; throw DownloadRetry.NetworkFailure("下载中断")
            }
        }
        assertEquals(1, attempts)
        assertEquals(listOf(1 to 3, 1 to null), countdown)
    }
}
