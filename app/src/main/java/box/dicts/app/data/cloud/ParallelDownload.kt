package box.dicts.app.data.cloud

import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** A single staged file, with exclusive ownership of each range until its worker exits. */
internal object ParallelDownload {
    internal const val MAX_WORKERS = 16
    internal const val DEFAULT_WORKERS = 8
    internal const val CHUNK_BYTES = 8L * 1024 * 1024
    internal const val MIN_TRANSFER_BYTES = 4L * 1024 * 1024
    // Only resumable ranges use this shorter per-read idle limit. Slow, active transfers can continue.
    private const val RANGE_IDLE_TIMEOUT_MS = 20_000
    private const val MAX_REDIRECTS = 5
    private val contentRange = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)

    /** Only a transfer without usable bytes can switch to a fresh, un-ranged response. */
    class NoRangeProgress : RuntimeException()

    private class Block(val index: Int, size: Long) {
        val start = index * CHUNK_BYTES
        val length = minOf(CHUNK_BYTES, size - start)
        val end = start + length - 1
        val digest = MessageDigest.getInstance("SHA-256")
        var received = 0L
    }

    internal fun workerCountFor(size: Long, requested: Int = DEFAULT_WORKERS): Int {
        require(requested in 1..MAX_WORKERS)
        return if (size <= 0L) 1 else ((size - 1) / CHUNK_BYTES + 1).coerceAtMost(requested.toLong()).toInt()
    }

    internal fun chunkBytesFor(remaining: Long, workers: Int): Long {
        require(remaining > 0L && workers in 1..MAX_WORKERS)
        return minOf(CHUNK_BYTES, remaining)
    }

    internal fun canTransfer(size: Long, etag: String?, hasDigest: Boolean) =
        size in MIN_TRANSFER_BYTES..CloudChecks.MAX_DOWNLOAD_BYTES && (strongEtag(etag) != null || hasDigest)

    fun transfer(
        original: URL, authorize: Boolean, destination: File, size: Long, initialEtag: String?, hasDigest: Boolean,
        connect: (URL, Boolean) -> HttpURLConnection, checkCancelled: () -> Unit,
        onSupported: (Int) -> Unit, onBytes: (Long) -> Unit,
        requestedWorkers: Int = DEFAULT_WORKERS, checkpoint: DownloadCheckpoint? = null, onRetry: (Int) -> Unit = {},
        retryWait: (Long, () -> Unit) -> Unit = DownloadRetry::pause,
        onRetryCountdown: ((Int, Int?) -> Unit)? = null,
        onFallbackCountdown: ((Int?) -> Unit)? = null,
        onSerialRetryCountdown: ((Int, Int?) -> Unit)? = null,
    ): Boolean {
        val etag = strongEtag(initialEtag)
        if (!canTransfer(size, etag, hasDigest)) return false
        val stopped = AtomicBoolean(false)
        val connections = ConcurrentHashMap.newKeySet<HttpURLConnection>()
        fun checkActive() {
            checkCancelled()
            if (stopped.get() || Thread.currentThread().isInterrupted) throw CancellationException()
        }
        fun close(connection: HttpURLConnection) {
            connections.remove(connection)
            runCatching { connection.disconnect() }
        }
        fun open(start: Long, end: Long): HttpURLConnection {
            var url = original
            var sendAuthorization = authorize
            val visited = hashSetOf<String>()
            for (redirects in 0..MAX_REDIRECTS) {
                checkActive()
                if (!visited.add(url.toExternalForm())) throw CloudException("分段下载重定向循环")
                val connection = connect(url, sendAuthorization)
                var retained = false
                try {
                    connections.add(connection)
                    checkActive()
                    connection.readTimeout = RANGE_IDLE_TIMEOUT_MS
                    connection.setRequestProperty("Range", "bytes=$start-$end")
                    if (etag != null) connection.setRequestProperty("If-Range", etag)
                    val status = DownloadRetry.network { connection.responseCode }
                    if (status in listOf(301, 302, 303, 307, 308)) {
                        if (redirects == MAX_REDIRECTS) throw CloudException("分段下载重定向次数过多")
                        val location = connection.getHeaderField("Location") ?: throw CloudException("分段下载重定向缺少目标")
                        val next = CloudChecks.httpsUrl(URL(url, location).toExternalForm())
                        sendAuthorization = sendAuthorization && CloudChecks.retainAuthorization(url, next)
                        url = next
                    } else {
                        retained = true
                        return connection
                    }
                } finally {
                    if (!retained) close(connection)
                }
            }
            throw CloudException("分段下载重定向次数过多")
        }
        fun validate(connection: HttpURLConnection, start: Long, end: Long) {
            checkActive()
            val status = DownloadRetry.network { connection.responseCode }
            if (DownloadRetry.transientStatus(status)) throw DownloadRetry.NetworkFailure("分段下载服务暂时不可用（HTTP $status）")
            if (status != 206) throw CloudException("分段下载失败（HTTP $status），已停止以避免混合不同版本")
            val range = contentRange.matchEntire(connection.getHeaderField("Content-Range").orEmpty().trim())
            if (range == null || range.groupValues[1].toLongOrNull() != start ||
                range.groupValues[2].toLongOrNull() != end || range.groupValues[3].toLongOrNull() != size) {
                throw CloudException("分段下载范围或资源总大小不一致，已拒绝保存")
            }
            val length = connection.contentLengthLong
            if (length >= 0 && length != end - start + 1) throw CloudException("分段下载长度不一致，已拒绝保存")
            if (etag != null && connection.getHeaderField("ETag")?.trim() != etag) {
                throw CloudException("下载资源在传输时变化，请重新发起下载")
            }
            val encoding = connection.contentEncoding
            if (!encoding.isNullOrBlank() && !encoding.equals("identity", true)) throw CloudException("分段下载返回不支持的内容编码")
            val type = connection.contentType.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
            if (type == "text/html" || type == "application/xhtml+xml" || type.startsWith("multipart/")) {
                throw CloudException("分段下载返回网页或无效的多段响应，已拒绝保存")
            }
            if (CloudChecks.isApi(connection.url) && "/releases/assets/" in connection.url.path && type.contains("json")) {
                throw CloudException("GitHub未返回资源文件，请刷新发行资源后重试")
            }
        }

        fun probe(): Boolean = DownloadRetry.run(::checkActive, onRetry, wait = retryWait, onRetryCountdown = onRetryCountdown) {
            val probe = open(0, 0)
            try {
                if (DownloadRetry.network { probe.responseCode } == 200) false else {
                    validate(probe, 0, 0)
                    val input = DownloadRetry.network { probe.inputStream }
                    DownloadRetry.useInput(input) {
                        checkActive()
                        if (DownloadRetry.network { input.read() } < 0) throw DownloadRetry.NetworkFailure("分段下载探测不完整")
                        if (DownloadRetry.network { input.read() } != -1) throw CloudException("分段下载探测超出请求范围")
                    }
                    checkActive()
                    true
                }
            } finally { close(probe) }
        }

        val blockCount = ((size - 1) / CHUNK_BYTES + 1).toInt()
        val pending = (0 until blockCount).filter { checkpoint?.isComplete(it) != true }.map { Block(it, size) }
        val progressLock = Any()
        var total = checkpoint?.completedBytes() ?: 0L
        val startParallel = try {
            if (!probe()) {
                if (total > 0L) throw CloudException("服务器不再支持分段请求，无法接续下载")
                return false
            }
            true
        } catch (failure: DownloadRetry.Exhausted) {
            if (total == 0L) throw NoRangeProgress()
            if (pending.isEmpty()) throw failure
            false // The saved blocks are valid. Try the missing ranges serially.
        }
        val workerCount = minOf(workerCountFor(size, requestedWorkers), pending.size)
        onSupported(if (startParallel) workerCount else 1)
        checkActive()
        if (checkpoint == null) RandomAccessFile(destination, "rw").use { it.setLength(size) }
        onBytes(total)
        if (pending.isEmpty()) return true

        // A block's prefix and running hash live through retries and the pool handoff.
        // Only a fully received, synced block can be reused by a later download.
        fun readBlock(block: Block) {
            val resumeAt = block.start + block.received
            val connection = open(resumeAt, block.end)
            try {
                validate(connection, resumeAt, block.end)
                RandomAccessFile(destination, "rw").use { output ->
                    output.seek(resumeAt)
                    val buffer = ByteArray(64 * 1024)
                    fun append(count: Int) {
                        checkActive()
                        output.write(buffer, 0, count)
                        val complete = block.received + count == block.length
                        if (complete && checkpoint != null) {
                            output.fd.sync()
                            checkActive()
                        }
                        block.digest.update(buffer, 0, count)
                        if (complete && checkpoint != null) checkpoint.complete(block.index, CloudChecks.hex(block.digest.digest()))
                        synchronized(progressLock) {
                            block.received += count
                            total += count
                            checkActive()
                            onBytes(total)
                        }
                    }
                    // Hold the final buffer until EOF and close succeed, so a failed close always
                    // leaves a nonempty suffix to request and never labels an unchecked block complete.
                    var tail = 0
                    val input = DownloadRetry.network { connection.inputStream.buffered() }
                    DownloadRetry.useInput(input) {
                        while (tail == 0) {
                            checkActive()
                            val count = DownloadRetry.network { input.read(buffer) }
                            if (count < 0) throw DownloadRetry.NetworkFailure("分段下载响应提前结束")
                            if (count == 0) throw DownloadRetry.NetworkFailure("分段下载未读到数据")
                            val remaining = block.length - block.received
                            if (count.toLong() > remaining) throw CloudException("分段下载超出请求范围，已拒绝保存")
                            if (count.toLong() == remaining) {
                                if (DownloadRetry.network { input.read() } != -1) throw CloudException("分段下载超出请求范围，已拒绝保存")
                                tail = count
                            } else append(count)
                        }
                    }
                    append(tail)
                }
            } finally { close(connection) }
        }

        fun runWorkers(count: Int, work: () -> Unit) {
            val threads = CopyOnWriteArrayList<Thread>()
            val pool = Executors.newFixedThreadPool(count) { task ->
                Thread(task, "cloud-range-download").also { threads += it }
            }
            val completed = ExecutorCompletionService<Unit>(pool)
            val futures = mutableListOf<Future<Unit>>()
            // A simultaneous protocol or storage failure must veto reuse even if the network error won the race.
            val terminal = AtomicReference<Throwable?>(null)
            val failure = try {
                repeat(count) {
                    futures += completed.submit(Callable {
                        try { work() } catch (error: Throwable) {
                            if (error !is DownloadRetry.Exhausted && !(error is CancellationException && stopped.get())) {
                                terminal.compareAndSet(null, error)
                            }
                            throw error
                        }
                    })
                }
                repeat(count) {
                    while (true) {
                        checkActive()
                        val result = completed.poll(100, TimeUnit.MILLISECONDS) ?: continue
                        result.get()
                        break
                    }
                }
                null
            } catch (error: ExecutionException) {
                error.cause ?: error
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException()
            } finally {
                stopped.set(true)
                futures.forEach { it.cancel(true) }
                connections.forEach { close(it) }
                pool.shutdownNow()
                // Cancellation is not a closed socket/file handle. Join before checkpoint cleanup/publication.
                var interrupted = Thread.interrupted()
                while (!pool.isTerminated) {
                    try { pool.awaitTermination(100, TimeUnit.MILLISECONDS) }
                    catch (_: InterruptedException) { interrupted = true }
                }
                threads.forEach { thread ->
                    while (thread.isAlive) {
                        try { thread.join() }
                        catch (_: InterruptedException) { interrupted = true }
                    }
                }
                if (interrupted) Thread.currentThread().interrupt()
                stopped.set(false) // All previous writers have exited before another pool can start.
            }
            checkActive()
            terminal.get()?.let { throw it }
            failure?.let { throw it }
        }

        if (startParallel) {
            val queue = pending.iterator()
            try {
                runWorkers(workerCount) {
                    while (true) {
                        checkActive()
                        val block = synchronized(queue) { if (queue.hasNext()) queue.next() else null } ?: break
                        DownloadRetry.run(::checkActive, onRetry, wait = retryWait, onRetryCountdown = onRetryCountdown) {
                            readBlock(block)
                        }
                    }
                }
                return true
            } catch (_: DownloadRetry.Exhausted) {
                if (total == 0L) throw NoRangeProgress()
            }
        }

        // The sum of all received bytes is progress, not a file offset. Fill each gap in order.
        checkActive()
        onBytes(total)
        DownloadRetry.waitForRetry(::checkActive, retryWait, onCountdown = onFallbackCountdown)
        runWorkers(1) {
            // One budget for the entire serial phase, including interruptions in different gaps.
            DownloadRetry.run(::checkActive, maxRetries = DownloadRetry.SINGLE_RETRIES, wait = retryWait,
                onRetryCountdown = onSerialRetryCountdown) {
                for (block in pending) if (block.received < block.length) readBlock(block)
            }
        }
        return true
    }

    internal fun strongEtag(value: String?): String? = value?.trim()?.takeIf { tag ->
        tag.length in 2..1024 && tag.first() == '"' && tag.last() == '"' &&
            tag.substring(1, tag.lastIndex).all { it.code == 0x21 || it.code in 0x23..0x7e || it.code in 0x80..0xff }
    }
}
