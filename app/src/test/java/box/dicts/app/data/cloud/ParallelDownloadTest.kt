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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real client/file IO and concurrent workers; deterministic HTTPS replies, no live service. */
class ParallelDownloadTest {
    @get:Rule val temporary = TemporaryFolder()
    private val body = ByteArray(8 * 8 * 1024 * 1024 + 127) { (it * 31).toByte() }
    private fun digest() = CloudChecks.hex(MessageDigest.getInstance("SHA-256").digest(body))
    private fun target() = File(temporary.newFolder(), "payload")

    private class Fixture(val body: ByteArray, val mode: String = "ok", val etag: String? = "\"version-1\"",
        val barrier: Boolean = false, val redirects: Boolean = false) {
        val requests = CopyOnWriteArrayList<Reply>()
        val workers = ConcurrentHashMap.newKeySet<Thread>()
        val streams = AtomicInteger()
        val maximumStreams = AtomicInteger()
        val releasedByDisconnect = AtomicInteger()
        val workerCount = ParallelDownload.workerCountFor(body.size.toLong())
        val waits = CopyOnWriteArrayList<Long>()
        private val fullRequests = AtomicInteger()
        private val failures = AtomicInteger(2)
        val retryStarted = CountDownLatch(1)
        val messages = CopyOnWriteArrayList<String>()
        private val fallback = AtomicBoolean()
        private val secondGapReady = CountDownLatch(1)
        private val gate = CountDownLatch(workerCount)
        private val blockedReaders = CountDownLatch(workerCount - 1)
        private data class Response(val code: Int, var bytes: ByteArray, val headers: Map<String, String>,
            val length: Long = bytes.size.toLong(), val type: String = "application/octet-stream")
        fun range(connection: HttpURLConnection): LongRange? = connection.getRequestProperty("Range")?.let {
            val match = requireNotNull(Regex("bytes=([0-9]+)-([0-9]+)").matchEntire(it))
            match.groupValues[1].toLong()..match.groupValues[2].toLong()
        }
        fun open(url: URL): HttpURLConnection = Reply(url).also { request ->
            if (request.serial) {
                assertTrue("Old workers must exit before serial IO", workers.all { !it.isAlive || it === request.owner })
                assertEquals(0, streams.get())
            }
            requests += request
        }
        private fun respond(connection: Reply): Response {
            val range = range(connection)
            if (redirects) {
                val location = when {
                    connection.url.path.endsWith("/assets/17") -> "https://cdn.example.com/plain"
                    connection.url.path == "/plain" && range != null -> "https://api.github.com/repos/a/b/releases/assets/18"
                    connection.url.path.endsWith("/assets/18") -> "https://cdn.example.com/ranged"
                    else -> null
                }
                if (location != null) return Response(302, byteArrayOf(), mapOf("Location" to location))
            }
            val headers = mutableMapOf("Accept-Ranges" to "bytes")
            etag?.let { headers["ETag"] = it }
            if (mode == "no-range" || mode == "single-flaky") headers.remove("Accept-Ranges")
            if (range == null && mode == "range-and-single-fail" && fullRequests.incrementAndGet() > 1)
                return Response(503, byteArrayOf(), headers)
            if (range == null || mode == "ignore") {
                return Response(200, body, headers, if (mode == "unknown") -1L else body.size.toLong())
            }
            headers["Content-Range"] = "bytes ${range.first}-${range.last}/${body.size}"
            val bytes = body.copyOfRange(range.first.toInt(), range.last.toInt() + 1)
            if (range == (0L..0L)) return Response(if (mode == "probe-status") 503 else 206, bytes, headers)
            if (mode == "resume-changed" && range.first > 0L) headers["ETag"] = "\"version-2\""
            if (mode.startsWith("gaps")) {
                if (!connection.serial && range.first in 1L until ParallelDownload.CHUNK_BYTES) return Response(503, byteArrayOf(), headers)
                if (mode == "gaps-budget" && connection.serial && range.first >= 2 * ParallelDownload.CHUNK_BYTES)
                    return Response(503, byteArrayOf(), headers)
            }
            if (range.first >= ParallelDownload.CHUNK_BYTES) {
                if (mode == "range-and-single-fail" || (!connection.serial && (mode == "later-status" || mode.startsWith("refuse-"))))
                    return Response(503, byteArrayOf(), headers)
                if (connection.serial) when (mode) {
                    "refuse-full" -> return Response(200, body, headers)
                    "refuse-etag" -> return Response(206, bytes, headers + ("ETag" to "\"changed\""))
                    "refuse-range" -> return Response(206, bytes, headers + ("Content-Range" to "bytes 0-1/${body.size}"))
                    "refuse-416" -> return Response(416, byteArrayOf(), headers)
                }
            }
            return when (mode) {
                "range" -> Response(206, bytes, headers + ("Content-Range" to "bytes ${range.first + 1}-${range.last}/${body.size}"))
                "total" -> Response(206, bytes, headers + ("Content-Range" to "bytes ${range.first}-${range.last}/${body.size + 1}"))
                "length" -> Response(206, bytes, headers, bytes.size.toLong() + 1)
                "etag" -> Response(206, bytes, headers + ("ETag" to "\"changed\""))
                "short" -> Response(206, bytes.copyOf(bytes.size - 1), headers, bytes.size.toLong())
                "long", "long-close" -> Response(206, bytes.copyOf(bytes.size + 1), headers, bytes.size.toLong())
                "changed" -> Response(200, bytes, headers)
                "status" -> Response(416, byteArrayOf(), headers)
                "encoding" -> Response(206, bytes, headers + ("Content-Encoding" to "gzip"))
                "html" -> Response(206, bytes, headers, type = "text/html")
                "json" -> Response(206, bytes, headers, type = "application/json")
                else -> Response(206, bytes, headers)
            }
        }
        inner class Reply(url: URL) : HttpURLConnection(url) {
            val serial = fallback.get()
            val owner = Thread.currentThread()
            val disconnected = AtomicBoolean()
            val requested = AtomicBoolean()
            private val disconnectSignal = CountDownLatch(1)
            private val responseDelegate = lazy { respond(this) }
            private val response by responseDelegate
            override fun connect() {}
            override fun usingProxy() = false
            override fun disconnect() {
                disconnected.set(true); disconnectSignal.countDown()
                if (responseDelegate.isInitialized()) response.bytes = byteArrayOf() // Keep large retry fixtures bounded.
            }
            override fun getResponseCode(): Int { requested.set(true); return response.code }
            override fun getContentLengthLong() = response.length
            override fun getContentType() = response.type
            override fun getContentEncoding(): String? = getHeaderField("Content-Encoding")
            override fun getHeaderField(name: String): String? = response.headers.entries.firstOrNull { it.key.equals(name, true) }?.value
            override fun getInputStream(): InputStream {
                val range = range(this)
                val worker = range != null && range != (0L..0L)
                if (range == null) assertTrue("Fallback must wait for all old range workers", workers.all { !it.isAlive })
                if (worker) workers += Thread.currentThread()
                val active = streams.incrementAndGet()
                maximumStreams.updateAndGet { maxOf(it, active) }
                return object : ByteArrayInputStream(response.bytes) {
                    private var started = false
                    private var closed = false
                    private var delivered = 0
                    private val failAfterBuffer = worker && mode in listOf("flaky", "resume-changed") &&
                        range!!.first < ParallelDownload.CHUNK_BYTES && failures.getAndDecrement() > 0
                    private var zeroReturned = false
                    private fun beforeRead() {
                        if (started) return
                        started = true
                        if (mode == "single-flaky" && failures.getAndDecrement() > 0) throw IOException("fixture transient read")
                        if (!worker) return
                        if (mode == "tail-timeout" && range!!.first == ParallelDownload.CHUNK_BYTES) {
                            assertTrue("Second block must run during the first block's retry wait", retryStarted.await(10, TimeUnit.SECONDS))
                        }
                        if (barrier) {
                            gate.countDown()
                            assertTrue("All selected workers must enter their streams concurrently", gate.await(5, TimeUnit.SECONDS))
                        }
                        if (mode == "blocked") {
                            if (range!!.first == 0L) {
                                assertTrue("Other readers must be waiting before the failure", blockedReaders.await(5, TimeUnit.SECONDS))
                                throw IOException("fixture worker failure")
                            }
                            blockedReaders.countDown()
                            // Deliberately ignore interruption. Only disconnect may release these readers.
                            while (!disconnected.get()) {
                                try {
                                    if (!disconnectSignal.await(5, TimeUnit.SECONDS)) throw IOException("fixture abort timed out")
                                } catch (_: InterruptedException) { }
                            }
                            releasedByDisconnect.incrementAndGet()
                            throw IOException("fixture disconnected")
                        }
                        if (mode == "io") throw IOException("https://example.com/private?signature=must-not-leak")
                    }
                    override fun read(): Int { beforeRead(); return super.read() }
                    override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                        beforeRead()
                        if (worker && mode.startsWith("gaps")) {
                            val start = requireNotNull(range).first
                            if (!serial && start == 0L && delivered == 65_536) {
                                assertTrue(secondGapReady.await(10, TimeUnit.SECONDS))
                                throw SocketTimeoutException("fixture first gap")
                            }
                            if (!serial && start == 2 * ParallelDownload.CHUNK_BYTES && delivered == 131_072) {
                                secondGapReady.countDown()
                                try { assertTrue(disconnectSignal.await(10, TimeUnit.SECONDS)) }
                                catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                                throw IOException("fixture second reader stopped")
                            }
                            if (serial && start == 65_536L && delivered > 0) throw IOException("fixture serial interruption")
                        }
                        if (failAfterBuffer && delivered > 0) throw IOException("fixture interrupted block")
                        if (worker && mode == "tail-timeout" && range!!.first == 0L &&
                            delivered.toLong() == ParallelDownload.CHUNK_BYTES - 256 * 1024) {
                            throw SocketTimeoutException("fixture stalled near end of block")
                        }
                        if (worker && mode == "zero") {
                            assertFalse("A zero-byte read must not spin", zeroReturned)
                            zeroReturned = true
                            return 0
                        }
                        return super.read(bytes, offset, count).also { if (it > 0) delivered += it }
                    }
                    override fun close() {
                        if (!closed) { closed = true; streams.decrementAndGet() }
                        super.close()
                        if (worker && mode == "long-close") throw IOException("fixture close failure")
                    }
                }
            }
        }
        fun client(check: () -> Unit = {}, progress: (Long, Long?) -> Unit = { _, _ -> }) =
            GitHubCloudClient("sample-token", onProgress = { message ->
                messages += message
                if (message.startsWith("已回退单线程")) fallback.set(true)
            }, checkCancelled = check, onDownloadProgress = progress).apply {
                connectionFactory = ::open
                downloadRetryWait = { milliseconds, active -> waits += milliseconds; active() }
            }
        fun assertClosed() {
            assertEquals(0, streams.get())
            assertTrue(requests.all { it.disconnected.get() })
            assertTrue("Workers must terminate before the client returns", workers.all { !it.isAlive })
        }
    }

    private fun assertUnpublished(target: File, server: Fixture) {
        assertFalse(target.exists())
        assertFalse(target.parentFile!!.listFiles().orEmpty().any { it.name.endsWith(".part") })
        server.assertClosed()
    }

    @Test fun adaptiveConcurrentRangesProduceExactBytesAndMonotonicAggregatedProgress() {
        val server = Fixture(body, barrier = true)
        val events = CopyOnWriteArrayList<Pair<Long, Long?>>()
        val target = target()
        val asset = RemoteAsset("large.gram", "https://example.com/data", body.size.toLong(), digest())
        assertArrayEquals(body, server.client(progress = { bytes, total -> events += bytes to total }).download(asset, target).readBytes())
        assertEquals(server.workerCount, server.maximumStreams.get())
        val ranges = server.requests.mapNotNull { server.range(it) }.drop(1)
        assertTrue(ranges.size > server.workerCount)
        assertTrue(ranges.all { it.last - it.first + 1 <= ParallelDownload.CHUNK_BYTES })
        assertTrue(ranges.map { it.last - it.first + 1 }.distinct().size > 1)
        assertEquals(0L to body.size.toLong(), events.first())
        assertEquals(body.size.toLong() to body.size.toLong(), events.last())
        assertTrue(events.size > 4)
        assertTrue(events.zipWithNext().all { (a, b) -> a.first <= b.first })
        assertTrue(events.all { it.second == body.size.toLong() && it.first <= body.size })
        assertTrue(server.requests.filter { server.range(it) != null }.all { it.getRequestProperty("If-Range") == "\"version-1\"" })
        server.requests.forEach { request ->
            assertEquals(30_000, request.connectTimeout)
            assertEquals(if (server.range(request) == null) 120_000 else 20_000, request.readTimeout)
        }
        server.assertClosed()
    }

    @Test fun trustedDigestAllowsParallelTransferWithoutAnEtag() {
        val server = Fixture(body, etag = null, barrier = true)
        val result = server.client().download(RemoteAsset("a", "https://example.com/data", body.size.toLong(), digest()), target())
        assertArrayEquals(body, result.readBytes())
        assertEquals(server.workerCount, server.maximumStreams.get())
        assertTrue(server.requests.all { it.getRequestProperty("If-Range") == null })
        server.assertClosed()
    }

    @Test fun workerPolicyUsesEightMiBBlocksWithDefaultEightAndMaximumSixteen() {
        assertEquals(1, ParallelDownload.workerCountFor(256L * 1024))
        assertEquals(1, ParallelDownload.workerCountFor(4L * 1024 * 1024))
        assertEquals(2, ParallelDownload.workerCountFor(16L * 1024 * 1024))
        assertEquals(8, ParallelDownload.workerCountFor(512L * 1024 * 1024))
        assertEquals(16, ParallelDownload.workerCountFor(512L * 1024 * 1024, 16))
        assertEquals(ParallelDownload.CHUNK_BYTES, ParallelDownload.chunkBytesFor(64L * 1024 * 1024, 16))
        assertEquals(127L, ParallelDownload.chunkBytesFor(127, 8))
    }

    @Test fun weakOrMalformedValidatorsAndMissingRangeAdvertisementStaySingleStream() {
        for ((mode, etag) in listOf("ok" to "W/\"weak\"", "ok" to "invalid", "ok" to "\"bad\"quote\"", "no-range" to "\"valid\"")) {
            val server = Fixture(body, mode, etag)
            assertArrayEquals(body, server.client().downloadUrl("https://example.com/data", target()).readBytes())
            assertEquals(1, server.requests.size)
            server.assertClosed()
        }
    }

    @Test fun ignoredRangeUsesTheOriginalUnconsumedResponseWithoutAReplay() {
        val server = Fixture(body, "ignore")
        assertArrayEquals(body, server.client().downloadUrl("https://example.com/data", target()).readBytes())
        assertEquals(2, server.requests.size)
        assertNull(server.range(server.requests.first()))
        assertEquals(0L..0L, server.range(server.requests.last()))
        server.assertClosed()
    }

    @Test fun unknownTotalStaysSingleStreamAndKeepsProgressTotalUnknown() {
        val server = Fixture(body, "unknown")
        val totals = mutableListOf<Long?>()
        assertArrayEquals(body, server.client(progress = { _, total -> totals += total }).downloadUrl("https://example.com/data", target()).readBytes())
        assertEquals(1, server.requests.size)
        assertTrue(totals.isNotEmpty() && totals.all { it == null })
        server.assertClosed()
    }

    @Test fun invalidSegmentsStopWithoutFallbackPublicationOrLeakedHandles() {
        for (mode in listOf("range", "total", "length", "etag", "long", "changed", "status", "encoding", "html", "json")) {
            val server = Fixture(body, mode)
            val target = target()
            val failure = assertThrows(CloudException::class.java) {
                server.client().download(RemoteAsset("large.gram", "https://api.github.com/repos/a/b/releases/assets/17", body.size.toLong(), digest()), target)
            }
            assertFalse(failure.message.orEmpty().contains("must-not-leak"))
            assertFalse(failure.message.orEmpty().contains("sample-token"))
            // A connection cancelled before Range is configured has not dispatched any request.
            assertEquals("No full-stream retry after workers start", 1, server.requests.count { it.requested.get() && server.range(it) == null })
            assertUnpublished(target, server)
        }
    }

    @Test fun wrongFinalShaNeverPublishesTheAssembledFile() {
        val server = Fixture(body)
        val target = target()
        val error = assertThrows(CloudException::class.java) {
            server.client().download(RemoteAsset("a", "https://example.com/data", body.size.toLong(), "0".repeat(64)), target)
        }
        assertTrue(error.message.orEmpty().contains("SHA-256"))
        assertUnpublished(target, server)
    }

    @Test fun cancellationAbortsAllWorkersAndCleansOnlyAfterTheirStreamsClose() {
        val server = Fixture(body, barrier = true)
        val cancelled = AtomicBoolean()
        val target = target()
        val client = server.client(check = { if (cancelled.get()) throw CancellationException() },
            progress = { bytes, _ -> if (bytes > 0) cancelled.set(true) })
        assertThrows(CancellationException::class.java) { client.downloadUrl("https://example.com/data", target) }
        assertEquals(server.workerCount, server.maximumStreams.get())
        assertUnpublished(target, server)
    }

    @Test fun workerFailureDisconnectsAndJoinsReadersThatIgnoreInterruption() {
        val server = Fixture(body, "blocked", barrier = true)
        val target = target()
        assertArrayEquals(body, server.client().downloadUrl("https://example.com/data", target).readBytes())
        assertEquals(server.workerCount - 1, server.releasedByDisconnect.get())
        server.assertClosed()
    }

    @Test fun cancellationDuringConnectionRegistrationClosesTheNewProbe() {
        val server = Fixture(body)
        val cancelled = AtomicBoolean()
        val target = target()
        val client = server.client(check = { if (cancelled.get()) throw CancellationException() }).apply {
            connectionFactory = { url -> server.open(url).also { if (server.requests.size == 2) cancelled.set(true) } }
        }
        assertThrows(CancellationException::class.java) { client.downloadUrl("https://example.com/data", target) }
        assertEquals(2, server.requests.size)
        assertUnpublished(target, server)
    }

    @Test fun cancellationAfterWorkersJoinStillPreventsHashAndPublication() {
        val server = Fixture(body, barrier = true)
        val target = target()
        val client = server.client(check = {
            if (server.workers.size == server.workerCount && server.workers.all { !it.isAlive }) throw CancellationException()
        })
        assertThrows(CancellationException::class.java) { client.downloadUrl("https://example.com/data", target) }
        assertUnpublished(target, server)
    }

    @Test fun rangeRedirectsNeverRestoreAuthorizationAfterLeavingTheApi() {
        val server = Fixture(body, redirects = true)
        val result = server.client().download(RemoteAsset("a", "https://api.github.com/repos/a/b/releases/assets/17", body.size.toLong(), digest()), target())
        assertArrayEquals(body, result.readBytes())
        assertEquals("Bearer sample-token", server.requests.first().getRequestProperty("Authorization"))
        assertTrue(server.requests.drop(1).all { it.getRequestProperty("Authorization") == null })
        assertTrue(server.requests.any { it.url.path.endsWith("/assets/18") })
        assertTrue(server.requests.all { !it.instanceFollowRedirects && it.getRequestProperty("Accept-Encoding") == "identity" })
        server.assertClosed()
    }

    @Test fun downloadFailuresHaveSpecificSanitizedMessagesInsteadOfUploadAdvice() {
        for (failure in listOf(SocketTimeoutException("must-not-leak"), UnknownHostException("must-not-leak"),
            SSLException("must-not-leak"), IOException("must-not-leak"))) {
            val client = GitHubCloudClient().apply {
                connectionFactory = { throw failure }
                downloadRetryWait = { _, active -> active() }
            }
            val target = target()
            val error = assertThrows(CloudException::class.java) { client.downloadUrl("https://example.com/data", target) }
            assertTrue(error.message.orEmpty().contains("下载"))
            assertFalse(error.message.orEmpty().contains("上传"))
            assertFalse(error.message.orEmpty().contains("must-not-leak"))
            assertFalse(target.exists())
            assertTrue(target.parentFile!!.listFiles().orEmpty().isEmpty())
        }
    }
    @Test fun transportRetriesExactlyThreeTimesWithoutRetryingProtocolOrDiskFailures() {
        var attempts = 0
        val retries = mutableListOf<Int>()
        assertThrows(DownloadRetry.Exhausted::class.java) {
            DownloadRetry.run({}, { retries += it }, wait = { _, active -> active() }) { attempts++; throw DownloadRetry.NetworkFailure("下载中断") }
        }
        assertEquals(4, attempts)
        assertEquals(listOf(1, 2, 3), retries)
        for (error in listOf(IOException("disk"), CloudException("invalid range"))) {
            attempts = 0
            assertThrows(IOException::class.java) { DownloadRetry.run({}) { attempts++; throw error } }
            assertEquals(1, attempts)
        }
        attempts = 0
        assertThrows(DownloadRetry.Exhausted::class.java) {
            DownloadRetry.run({}, wait = { _, active -> active() }) {
                DownloadRetry.run({}, wait = { _, active -> active() }) { attempts++; throw DownloadRetry.NetworkFailure("下载中断") }
            }
        }
        assertEquals("An exhausted block must not receive another outer retry budget", 4, attempts)
    }

    @Test fun cancellationDuringRetryDoesNotOpenAnotherConnection() {
        var attempts = 0
        var cancelled = false
        assertThrows(CancellationException::class.java) {
            DownloadRetry.run({ if (cancelled) throw CancellationException() }, { cancelled = true }) {
                attempts++; throw DownloadRetry.NetworkFailure("下载中断")
            }
        }
        assertEquals(1, attempts)
    }

    @Test fun failedBlockRetriesOnlyThatBlockAndDoesNotDoubleCountPartialBytes() {
        val server = Fixture(body, "flaky")
        val events = CopyOnWriteArrayList<Long>()
        val file = server.client(progress = { bytes, _ -> events += bytes })
            .download(RemoteAsset("a", "https://example.com/data", body.size.toLong(), digest()), target())
        assertArrayEquals(body, file.readBytes())
        val chunks = server.requests.mapNotNull { server.range(it) }.filter { it.first != it.last }
        assertEquals(listOf(0L, 65_536L, 131_072L), chunks.filter { it.last == ParallelDownload.CHUNK_BYTES - 1 }.map { it.first })
        assertEquals(listOf(3_000L, 3_000L), server.waits)
        assertTrue(chunks.filter { it.first != 0L }.groupingBy { it }.eachCount().values.all { it == 1 })
        assertTrue(events.zipWithNext().all { (a, b) -> a <= b })
        assertTrue(events.all { it <= body.size })
        assertEquals(body.size.toLong(), events.last())
        server.assertClosed()
    }

    @Test fun interruptedBlockResumesOnlyTheMissingTailWhenOtherWorkersReach98Percent() {
        val block = ParallelDownload.CHUNK_BYTES
        val data = body.copyOf((2 * block).toInt())
        val missing = 256L * 1024
        val server = Fixture(data, "tail-timeout")
        val messages = CopyOnWriteArrayList<String>()
        val events = CopyOnWriteArrayList<Long>()
        val reachedTail = CountDownLatch(1)
        val client = GitHubCloudClient(onProgress = { messages += it }, onDownloadProgress = { bytes, _ ->
            events += bytes
            if (bytes == data.size - missing) reachedTail.countDown()
        }).apply {
            connectionFactory = server::open
            resumeDirectory = temporary.newFolder()
            downloadRetryWait = { milliseconds, active ->
                server.waits += milliseconds
                active()
                server.retryStarted.countDown()
                assertTrue(reachedTail.await(10, TimeUnit.SECONDS))
                assertEquals(98L, events.last() * 100 / data.size)
                active()
            }
        }
        val expected = CloudChecks.hex(MessageDigest.getInstance("SHA-256").digest(data))
        val file = client.download(RemoteAsset("data", "https://example.com/data", data.size.toLong(), expected), target())
        assertArrayEquals(data, file.readBytes())
        assertEquals(listOf(3_000L), server.waits)
        val ranges = server.requests.mapNotNull { server.range(it) }.drop(1)
        assertEquals(3, ranges.size)
        assertEquals((block - missing)..(block - 1), ranges.last())
        assertEquals(1, server.requests.count { server.range(it) == null })
        assertTrue(messages.any { "已下载 8 MiB" in it && "3秒后重试该分块" in it })
        assertTrue(messages.any { it == "正在重试中断的分块" })
        assertEquals("下载完成", messages.last())
        assertTrue(events.zipWithNext().all { (a, b) -> a <= b })
        assertEquals(data.size.toLong(), events.last())
        server.assertClosed()
    }

    @Test fun partialBlockRetryStillRejectsChangedVersionBeforeWritingTheSuffix() {
        val server = Fixture(body, "resume-changed")
        val file = target()
        val client = server.client().apply { downloadWorkers = 1 }
        val error = assertThrows(CloudException::class.java) { client.downloadUrl("https://example.com/data", file) }
        assertTrue(error.message.orEmpty().contains("资源在传输时变化"))
        assertEquals(65_536L..(ParallelDownload.CHUNK_BYTES - 1), server.range(server.requests.last()))
        assertEquals(1, server.waits.size)
        assertUnpublished(file, server)
    }

    @Test fun singleStreamRetriesStartFromZeroAndPublishOnlyTheCompleteResponse() {
        val server = Fixture(body, "single-flaky")
        assertArrayEquals(body, server.client().downloadUrl("https://example.com/data", target()).readBytes())
        assertEquals(3, server.requests.size)
        assertTrue(server.requests.all { server.range(it) == null })
        server.assertClosed()
    }

    private fun pauseWithOneCompletedBlock(root: File) {
        val server = Fixture(body)
        val cancelled = AtomicBoolean()
        val client = server.client(check = { if (cancelled.get()) throw CancellationException() },
            progress = { bytes, _ -> if (bytes > ParallelDownload.CHUNK_BYTES) cancelled.set(true) }).apply {
            downloadWorkers = 1; resumeDirectory = root; resumeNamespace = "stable-task"
        }
        val file = target()
        assertThrows(CancellationException::class.java) { client.downloadUrl("https://example.com/data", file) }
        assertFalse(file.exists())
        assertEquals(1, root.listFiles().orEmpty().count { it.name.endsWith(".part") })
        val record = root.listFiles().orEmpty().single { it.name.endsWith(".json") }.readText()
        assertFalse(record.contains("https://"))
        assertFalse(record.contains("sample-token"))
        server.assertClosed()
    }

    @Test fun newClientResumesVerifiedBlocksAcrossDifferentStagingDirectories() {
        val root = temporary.newFolder()
        pauseWithOneCompletedBlock(root)
        val server = Fixture(body)
        val client = server.client().apply { resumeDirectory = root; resumeNamespace = "stable-task" }
        assertArrayEquals(body, client.downloadUrl("https://example.com/data", target()).readBytes())
        val chunks = server.requests.mapNotNull { server.range(it) }.filter { it.first != it.last }
        assertTrue(chunks.isNotEmpty())
        assertTrue("The synced first block must not be downloaded again", chunks.all { it.first >= ParallelDownload.CHUNK_BYTES })
        assertFalse(root.listFiles().orEmpty().any { it.name.endsWith(".part") || it.name.endsWith(".json") })
        server.assertClosed()
    }

    @Test fun changedRemoteVersionRestartsInsteadOfMixingSameSizeResources() {
        val root = temporary.newFolder()
        pauseWithOneCompletedBlock(root)
        val changed = body.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() }
        val server = Fixture(changed, etag = "\"version-2\"")
        val client = server.client().apply { resumeDirectory = root; resumeNamespace = "stable-task" }
        assertArrayEquals(changed, client.downloadUrl("https://example.com/data", target()).readBytes())
        assertTrue(server.requests.mapNotNull { server.range(it) }.any { it.first == 0L && it.last > 0L })
        server.assertClosed()
    }

    @Test fun damagedSavedBlockIsFetchedAgainBeforePublication() {
        val root = temporary.newFolder()
        pauseWithOneCompletedBlock(root)
        val partial = root.listFiles().orEmpty().single { it.name.endsWith(".part") }
        java.io.RandomAccessFile(partial, "rw").use { it.write(123) }
        val server = Fixture(body)
        val client = server.client().apply { resumeDirectory = root; resumeNamespace = "stable-task" }
        assertArrayEquals(body, client.downloadUrl("https://example.com/data", target()).readBytes())
        assertTrue(server.requests.mapNotNull { server.range(it) }.any { it.first == 0L && it.last > 0L })
        server.assertClosed()
    }

    @Test fun malformedManifestIsSafelyRebuilt() {
        val root = temporary.newFolder()
        pauseWithOneCompletedBlock(root)
        root.listFiles().orEmpty().single { it.name.endsWith(".json") }.writeText("{broken")
        val server = Fixture(body)
        val client = server.client().apply { resumeDirectory = root; resumeNamespace = "stable-task" }
        assertArrayEquals(body, client.downloadUrl("https://example.com/data", target()).readBytes())
        assertTrue(server.requests.mapNotNull { server.range(it) }.any { it.first == 0L && it.last > 0L })
        server.assertClosed()
    }

    @Test fun checkpointRejectsConcurrentWritersWithoutDeletingTheLockInode() {
        val root = temporary.newFolder()
        val key = DownloadCheckpoint.hash("task")
        DownloadCheckpoint.open(root, key, "identity", 4L * 1024 * 1024, "\"v1\"", {}).use { checkpoint ->
            assertThrows(CloudException::class.java) { DownloadCheckpoint.open(root, key, "identity", 4L * 1024 * 1024, "\"v1\"", {}) }
            checkpoint.discard()
            assertTrue(File(root, "$key.lock").isFile)
            assertThrows(CloudException::class.java) { DownloadCheckpoint.open(root, key, "identity", 4L * 1024 * 1024, "\"v1\"", {}) }
        }
    }

    @Test fun socketCloseFailureCannotMaskProtocolCancellationOrDiskErrors() {
        for (primary in listOf(CloudException("bad range"), IOException("disk full"), CancellationException())) {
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

    @Test fun invalidRangeWithFailingCloseIsNotRetried() {
        val server = Fixture(body, "long-close")
        val file = target()
        val client = server.client().apply { downloadWorkers = 1 }
        val failure = assertThrows(CloudException::class.java) { client.downloadUrl("https://example.com/data", file) }
        assertFalse(failure.message.orEmpty().contains("重试3次"))
        assertEquals(3, server.requests.size) // Initial response, probe, one invalid block only.
        assertUnpublished(file, server)
    }

    // Failed downloads now discard payloads; explicit user cancellation still resumes verified blocks above.
    @Test fun exhaustedRangesKeepTheCompletedBlockAndFailedSerialRetriesCleanAllPayloads() {
        for (failSingle in listOf(false, true)) {
            val root = temporary.newFolder()
            val server = Fixture(body, if (failSingle) "range-and-single-fail" else "later-status")
            val client = server.client().apply { downloadWorkers = 1; resumeDirectory = root; resumeNamespace = "stable-task" }
            val file = target()
            if (failSingle) {
                val failure = assertThrows(CloudException::class.java) { client.downloadUrl("https://example.com/data", file) }
                assertTrue(failure.message.orEmpty().contains("重试2次"))
                assertUnpublished(file, server)
            } else assertArrayEquals(body, client.downloadUrl("https://example.com/data", file).readBytes())
            val block = ParallelDownload.CHUNK_BYTES
            assertEquals(4, server.requests.filterNot { it.serial }.count { server.range(it)?.first == block })
            val serial = server.requests.filter { it.serial }.map { server.range(it) }
            val expected = if (failSingle) List(3) { block..(2 * block - 1) } else
                (block until body.size.toLong() step block).map { it..minOf(it + block - 1, body.lastIndex.toLong()) }
            assertEquals(expected, serial)
            assertEquals(1, server.requests.count { it.requested.get() && server.range(it) == null })
            assertEquals(if (failSingle) 6 else 4, server.waits.size) // Three range waits + switch wait + two serial retries.
            assertTrue(server.waits.all { it == 3_000L })
            assertFalse(root.listFiles().orEmpty().any { it.name.endsWith(".part") || it.name.endsWith(".json") || it.name.endsWith(".tmp") })
            assertTrue(root.listFiles().orEmpty().all { it.name.endsWith(".lock") })
            server.assertClosed()
        }
    }

    @Test fun serialHandoffFillsDisjointSuffixesAndKeepsProgressAcrossAnotherDrop() {
        val block = ParallelDownload.CHUNK_BYTES
        val data = ByteArray((2 * block + 196_625).toInt()) { (it * 31 + (it ushr 16)).toByte() }
        val expected = CloudChecks.hex(MessageDigest.getInstance("SHA-256").digest(data))
        for (persistent in listOf(false, true)) {
            val server = Fixture(data, "gaps", etag = if (persistent) "\"v1\"" else null)
            val events = CopyOnWriteArrayList<Long>()
            val client = server.client(progress = { bytes, total ->
                assertEquals(data.size.toLong(), total)
                events += bytes
            }).apply {
                downloadWorkers = 2
                if (persistent) resumeDirectory = temporary.newFolder()
            }
            val result = client.download(RemoteAsset("data", "https://example.com/data", data.size.toLong(), expected), target())
            assertArrayEquals(data, result.readBytes())
            val serial = server.requests.filter { it.serial }
            assertEquals(1, serial.map { it.owner }.distinct().size)
            assertEquals(listOf(65_536L..(block - 1), 131_072L..(block - 1),
                (2 * block + 131_072)..data.lastIndex.toLong()), serial.map { server.range(it) })
            assertTrue(serial.all { it.getRequestProperty("If-Range") == server.etag })
            assertEquals(1, server.requests.count { server.range(it) == null })
            assertEquals(List(5) { 3_000L }, server.waits)
            assertTrue(server.messages.any { "单线程续传中断" in it })
            assertTrue(events.contains(block + 196_608))
            assertTrue(events.zipWithNext().all { (a, b) -> a <= b })
            assertEquals(data.size.toLong(), events.last())
            server.assertClosed()
        }
    }

    @Test fun serialRetriesShareOneBudgetAcrossGaps() {
        val block = ParallelDownload.CHUNK_BYTES
        val data = body.copyOf((2 * block + 196_625).toInt())
        val server = Fixture(data, "gaps-budget")
        val client = server.client().apply { downloadWorkers = 2 }
        val file = target()
        val error = assertThrows(CloudException::class.java) { client.downloadUrl("https://example.com/data", file) }
        assertTrue(error.message.orEmpty().contains("重试2次"))
        val tail = (2 * block + 131_072)..data.lastIndex.toLong()
        assertEquals(listOf(65_536L..(block - 1), 131_072L..(block - 1), tail, tail),
            server.requests.filter { it.serial }.map { server.range(it) })
        assertEquals(1, server.requests.count { server.range(it) == null })
        assertEquals(List(6) { 3_000L }, server.waits)
        assertUnpublished(file, server)
    }

    @Test fun serialHandoffRejectsFullResponsesChangedVersionsAndInvalidRanges() {
        val block = ParallelDownload.CHUNK_BYTES
        val data = body.copyOf(block.toInt() + 127)
        for (mode in listOf("refuse-full", "refuse-etag", "refuse-range", "refuse-416")) {
            val server = Fixture(data, mode)
            val file = target()
            val client = server.client().apply { downloadWorkers = 1 }
            assertThrows(CloudException::class.java) { client.downloadUrl("https://example.com/data", file) }
            assertEquals(listOf(block..data.lastIndex.toLong()), server.requests.filter { it.serial }.map { server.range(it) })
            assertEquals(1, server.requests.count { server.range(it) == null })
            assertEquals(List(4) { 3_000L }, server.waits)
            assertUnpublished(file, server)
        }
    }

    @Test fun fullyCompletedCheckpointStillChecksRemoteAndFileWithoutStartingWorkers() {
        val root = temporary.newFolder()
        val key = DownloadCheckpoint.hash("stable-task\nhttps://example.com/data")
        val identity = DownloadCheckpoint.hash("$key\n0\nnull\nnull\n")
        DownloadCheckpoint.open(root, key, identity, body.size.toLong(), "\"version-1\"", {}).use { checkpoint ->
            java.io.RandomAccessFile(checkpoint.file, "rw").use { output -> output.write(body); output.fd.sync() }
            val chunks = (body.size - 1) / ParallelDownload.CHUNK_BYTES.toInt() + 1
            repeat(chunks) { index ->
                val start = index * ParallelDownload.CHUNK_BYTES.toInt()
                val length = minOf(ParallelDownload.CHUNK_BYTES.toInt(), body.size - start)
                val digest = MessageDigest.getInstance("SHA-256").apply { update(body, start, length) }
                checkpoint.complete(index, CloudChecks.hex(digest.digest()))
            }
        }
        val server = Fixture(body)
        val client = server.client().apply { resumeDirectory = root; resumeNamespace = "stable-task" }
        assertArrayEquals(body, client.downloadUrl("https://example.com/data", target()).readBytes())
        assertEquals(2, server.requests.size)
        assertTrue(server.workers.isEmpty())
        server.assertClosed()
    }

    @Test fun checkpointQuotaNeverEvictsAnActiveFileAndEvictsUnusedPayloadOnly() {
        val root = temporary.newFolder()
        val first = DownloadCheckpoint.hash("first")
        val second = DownloadCheckpoint.hash("second")
        val size = 300L * 1024 * 1024
        DownloadCheckpoint.open(root, first, "one", size, "\"v1\"", {}).use { active ->
            assertThrows(CloudException::class.java) { DownloadCheckpoint.open(root, second, "two", size, "\"v1\"", {}) }
            assertEquals(size, active.file.length())
        }
        DownloadCheckpoint.open(root, second, "two", size, "\"v1\"", {}).use {
            assertFalse(File(root, "$first.part").exists())
            assertFalse(File(root, "$first.json").exists())
            assertTrue(File(root, "$first.lock").isFile)
            assertTrue(root.listFiles().orEmpty().filter { file -> file.name.endsWith(".part") }.sumOf { file -> file.length() } <= CloudChecks.MAX_DOWNLOAD_BYTES)
        }
    }

    @Test fun persistentlyShortRangeRetriesTheLastByteWithoutReplayingTheFile() {
        val server = Fixture(body, "short")
        val file = target()
        val client = server.client().apply { downloadWorkers = 1 }
        val error = assertThrows(CloudException::class.java) { client.downloadUrl("https://example.com/data", file) }
        assertTrue(error.message.orEmpty().contains("重试2次"))
        val end = ParallelDownload.CHUNK_BYTES - 1
        assertEquals(listOf(0L..0L, 0L..end) + List(6) { end..end }, server.requests.mapNotNull { server.range(it) })
        assertEquals(1, server.requests.count { server.range(it) == null })
        assertEquals(List(6) { 3_000L }, server.waits)
        assertUnpublished(file, server)
    }

    @Test fun zeroProgressRangesRetryThreeTimesThenUseOneFreshSingleStream() {
        for (mode in listOf("io", "zero")) {
            val server = Fixture(body, mode)
            val result = server.client().apply { downloadWorkers = 1 }
                .download(RemoteAsset("a", "https://example.com/data", body.size.toLong(), digest()), target())
            assertArrayEquals(body, result.readBytes())
            val end = ParallelDownload.CHUNK_BYTES - 1
            assertEquals(listOf(0L..0L) + List(4) { 0L..end }, server.requests.mapNotNull { server.range(it) })
            assertEquals(2, server.requests.count { it.requested.get() && server.range(it) == null })
            assertEquals(List(4) { 3_000L }, server.waits)
            server.assertClosed()
        }
    }

    @Test fun exhaustedRangeProbeFallsBackOnceWithoutStartingAnyRangeWorker() {
        val server = Fixture(body, "probe-status")
        val file = server.client().downloadUrl("https://example.com/data", target())
        assertArrayEquals(body, file.readBytes())
        assertEquals(4, server.requests.mapNotNull { server.range(it) }.count { it == (0L..0L) })
        assertEquals(2, server.requests.count { it.requested.get() && server.range(it) == null })
        assertTrue(server.workers.isEmpty())
        assertEquals(List(4) { 3_000L }, server.waits)
        server.assertClosed()
    }

    @Test fun singleStreamHasTwoRetriesAndEveryRetryWaitsThreeSeconds() {
        var attempts = 0
        val waits = mutableListOf<Long>()
        val failure = assertThrows(DownloadRetry.Exhausted::class.java) {
            DownloadRetry.run({}, maxRetries = DownloadRetry.SINGLE_RETRIES, wait = { milliseconds, active ->
                waits += milliseconds; active()
            }) { attempts++; throw DownloadRetry.NetworkFailure("下载中断") }
        }
        assertEquals(3, attempts)
        assertEquals(2, failure.retries)
        assertEquals(listOf(3_000L, 3_000L), waits)
    }

    @Test fun retryCountdownReportsEachSecondAndClearsWhenTheWaitEnds() {
        val countdown = mutableListOf<Int?>()
        var nanos = 0L
        DownloadRetry.waitForRetry({}, { milliseconds, active ->
            assertEquals(3_000L, milliseconds)
            for (elapsed in 0L..milliseconds step 100L) {
                nanos = elapsed * 1_000_000L
                active()
            }
        }, nanoTime = { nanos }) { countdown += it }
        assertEquals(listOf(3, 2, 1, null), countdown)
    }

    @Test fun cancellationInsideRetryWaitNeverStartsTheNextAttempt() {
        var attempts = 0
        var cancelled = false
        val countdown = mutableListOf<Pair<Int, Int?>>()
        assertThrows(CancellationException::class.java) {
            DownloadRetry.run({ if (cancelled) throw CancellationException() }, wait = { milliseconds, active ->
                assertEquals(3_000L, milliseconds)
                cancelled = true
                active()
            }, onRetryCountdown = { attempt, seconds ->
                countdown += attempt to seconds
            }) { attempts++; throw DownloadRetry.NetworkFailure("下载中断") }
        }
        assertEquals(1, attempts)
        assertEquals(listOf(1 to 3, 1 to null), countdown)
    }

    @Test fun cancellationDuringFallbackWaitPreservesTheVerifiedBlockWithoutStartingSerialIO() {
        val server = Fixture(body, "later-status")
        val root = temporary.newFolder()
        val client = server.client().apply {
            downloadWorkers = 1; resumeDirectory = root
            downloadRetryWait = { milliseconds, active ->
                server.waits += milliseconds
                active()
                if (server.waits.size == 4) throw CancellationException()
            }
        }
        val file = target()
        assertThrows(CancellationException::class.java) { client.downloadUrl("https://example.com/data", file) }
        assertEquals(1, server.requests.count { it.requested.get() && server.range(it) == null })
        assertEquals(4, server.waits.size)
        assertFalse(server.requests.any { it.serial })
        assertEquals(1, root.listFiles().orEmpty().count { it.name.endsWith(".part") })
        assertEquals(1, root.listFiles().orEmpty().count { it.name.endsWith(".json") })
        assertUnpublished(file, server)
        val resumed = Fixture(body)
        val next = resumed.client().apply { resumeDirectory = root }
        assertArrayEquals(body, next.downloadUrl("https://example.com/data", target()).readBytes())
        val ranges = resumed.requests.mapNotNull { resumed.range(it) }.drop(1)
        assertTrue(ranges.isNotEmpty() && ranges.all { it.first >= ParallelDownload.CHUNK_BYTES })
        assertTrue(root.listFiles().orEmpty().all { it.name.endsWith(".lock") })
        resumed.assertClosed()
    }

    @Test fun aNewFailureBeforeCheckpointOpenClearsAnOlderCancelledPayload() {
        for (mode in listOf("io", "401", "404", "503", "html")) {
            val root = temporary.newFolder()
            pauseWithOneCompletedBlock(root)
            var requests = 0
            val client = GitHubCloudClient().apply {
                resumeDirectory = root; resumeNamespace = "stable-task"
                downloadRetryWait = { _, active -> active() }
                connectionFactory = { url ->
                    requests++
                    object : HttpURLConnection(url) {
                        override fun connect() {}
                        override fun disconnect() {}
                        override fun usingProxy() = false
                        override fun getResponseCode(): Int {
                            if (mode == "io") throw IOException("fixture connection failure")
                            return mode.toIntOrNull() ?: 200
                        }
                        override fun getContentLengthLong() = -1L
                        override fun getContentType() = if (mode == "html") "text/html" else "application/octet-stream"
                        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
                    }
                }
            }
            val file = target()
            assertThrows(CloudException::class.java) { client.downloadUrl("https://example.com/data", file) }
            assertEquals(if (mode == "io" || mode == "503") 3 else 1, requests)
            assertFalse(file.exists())
            assertFalse(root.listFiles().orEmpty().any { it.name.endsWith(".part") || it.name.endsWith(".json") || it.name.endsWith(".tmp") })
            assertTrue(root.listFiles().orEmpty().all { it.name.endsWith(".lock") })
        }
    }

    @Test fun singleStreamSuccessClearsAnOlderCancelledRangeCheckpointOnlyForItsKey() {
        val root = temporary.newFolder()
        pauseWithOneCompletedBlock(root)
        val otherKey = DownloadCheckpoint.hash("other-task")
        val unrelated = File(root, "$otherKey.part").apply { writeText("keep paused other task") }
        val bytes = "complete single-stream body".toByteArray()
        val client = GitHubCloudClient().apply {
            resumeDirectory = root; resumeNamespace = "stable-task"
            connectionFactory = { url -> object : HttpURLConnection(url) {
                override fun connect() {}
                override fun disconnect() {}
                override fun usingProxy() = false
                override fun getResponseCode() = 200
                override fun getContentLengthLong() = bytes.size.toLong()
                override fun getContentType() = "application/octet-stream"
                override fun getInputStream(): InputStream = ByteArrayInputStream(bytes)
            } }
        }
        assertArrayEquals(bytes, client.downloadUrl("https://example.com/data", target()).readBytes())
        val key = DownloadCheckpoint.hash("stable-task\nhttps://example.com/data")
        assertFalse(File(root, "$key.part").exists()); assertFalse(File(root, "$key.json").exists())
        assertEquals("keep paused other task", unrelated.readText())
    }

    @Test fun stalePayloadCleanupNeverDeletesAnActiveCheckpointOrAnotherKey() {
        val root = temporary.newFolder()
        val key = DownloadCheckpoint.hash("active")
        val other = DownloadCheckpoint.hash("other")
        val unrelated = File(root, "$other.part").apply { writeText("keep unrelated data") }
        DownloadCheckpoint.open(root, key, "active", 4L * 1024 * 1024, "\"v1\"", {}).use { active ->
            val record = File(root, "$key.json").readText()
            assertThrows(CloudException::class.java) { DownloadCheckpoint.discardExisting(root, key) }
            assertEquals(4L * 1024 * 1024, active.file.length())
            assertEquals(record, File(root, "$key.json").readText())
        }
        DownloadCheckpoint.discardExisting(root, key)
        assertFalse(File(root, "$key.part").exists())
        assertFalse(File(root, "$key.json").exists())
        assertTrue(File(root, "$key.lock").isFile)
        assertEquals("keep unrelated data", unrelated.readText())
        val missing = File(root, "missing")
        DownloadCheckpoint.discardExisting(missing, key)
        assertFalse(missing.exists())
        val fakeRoot = File(root, "not-a-directory").apply { writeText("keep root file") }
        assertThrows(CloudException::class.java) { DownloadCheckpoint.discardExisting(fakeRoot, key) }
        assertEquals("keep root file", fakeRoot.readText())
        java.nio.file.Files.createSymbolicLink(File(root, "$key.part").toPath(), unrelated.toPath())
        assertThrows(CloudException::class.java) { DownloadCheckpoint.discardExisting(root, key) }
        assertEquals("keep unrelated data", unrelated.readText())
    }

}
