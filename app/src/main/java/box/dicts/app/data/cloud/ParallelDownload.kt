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

/** Single-file transfer only. The caller retains the original, unread 200 response for fallback. */
internal object ParallelDownload {
    internal const val MAX_WORKERS = 16
    internal const val DEFAULT_WORKERS = 8
    internal const val CHUNK_BYTES = 8L * 1024 * 1024
    internal const val MIN_TRANSFER_BYTES = 4L * 1024 * 1024
    // Only resumable ranges use this shorter per-read idle limit. Slow, active transfers can continue.
    private const val RANGE_IDLE_TIMEOUT_MS = 20_000
    private const val MAX_REDIRECTS = 5
    private val contentRange = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)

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

        val supported = DownloadRetry.run(::checkActive, onRetry, wait = retryWait, onRetryCountdown = onRetryCountdown) {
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
        if (!supported) return false
        val blockCount = ((size - 1) / CHUNK_BYTES + 1).toInt()
        val pending = (0 until blockCount).filter { checkpoint?.isComplete(it) != true }
        val workerCount = minOf(workerCountFor(size, requestedWorkers), pending.size)
        onSupported(workerCount)
        checkActive()
        if (checkpoint == null) RandomAccessFile(destination, "rw").use { it.setLength(size) }
        val progressLock = Any()
        val highWater = LongArray(blockCount) { index ->
            if (checkpoint?.isComplete(index) == true) minOf(CHUNK_BYTES, size - index * CHUNK_BYTES) else 0L
        }
        var total = highWater.sum()
        onBytes(total)
        if (pending.isEmpty()) return true // Still probed the remote version; caller must verify the whole file.
        val threads = CopyOnWriteArrayList<Thread>()
        val pool = Executors.newFixedThreadPool(workerCount) { task ->
            Thread(task, "cloud-range-download").also { threads += it }
        }
        val completed = ExecutorCompletionService<Unit>(pool)
        val futures = mutableListOf<Future<Unit>>()
        val rangeLock = Any()
        var next = 0
        fun claimBlock(): Int? = synchronized(rangeLock) { if (next == pending.size) null else pending[next++] }
        try {
            repeat(workerCount) {
                futures += completed.submit(Callable {
                    while (true) {
                        checkActive()
                        val index = claimBlock() ?: break
                        val start = index * CHUNK_BYTES
                        val end = minOf(start + CHUNK_BYTES, size) - 1
                        val length = end - start + 1
                        // One worker owns this block. Retain its written prefix and digest across network retries
                        // only within this transfer. Only a complete, synced block becomes a checkpoint.
                        var received = 0L
                        val digest = MessageDigest.getInstance("SHA-256")
                        DownloadRetry.run(::checkActive, onRetry, wait = retryWait, onRetryCountdown = onRetryCountdown) {
                            if (received == length) {
                                // EOF/close failed after the last byte. Revalidate the block, never send an empty range.
                                received = 0L
                                digest.reset()
                            }
                            val resumeAt = start + received
                            val connection = open(resumeAt, end)
                            try {
                                validate(connection, resumeAt, end)
                                RandomAccessFile(destination, "rw").use { output ->
                                    output.seek(resumeAt)
                                    val input = DownloadRetry.network { connection.inputStream.buffered() }
                                    DownloadRetry.useInput(input) {
                                        val buffer = ByteArray(64 * 1024)
                                        while (true) {
                                            checkActive()
                                            val count = DownloadRetry.network { input.read(buffer) }
                                            if (count < 0) break
                                            if (count == 0) throw DownloadRetry.NetworkFailure("分段下载未读到数据")
                                            if (count.toLong() > length - received) throw CloudException("分段下载超出请求范围，已拒绝保存")
                                            output.write(buffer, 0, count)
                                            digest.update(buffer, 0, count)
                                            received += count
                                            synchronized(progressLock) {
                                                checkActive()
                                                if (received > highWater[index]) {
                                                    total += received - highWater[index]
                                                    highWater[index] = received
                                                    onBytes(total)
                                                }
                                            }
                                        }
                                        if (received != length) throw DownloadRetry.NetworkFailure("分段下载响应提前结束")
                                    }
                                    checkActive()
                                    if (checkpoint != null) {
                                        output.fd.sync()
                                        checkActive()
                                        checkpoint.complete(index, CloudChecks.hex(digest.digest()))
                                    }
                                }
                            } finally { close(connection) }
                        }
                    }
                    Unit
                })
            }
            repeat(workerCount) {
                while (true) {
                    checkActive()
                    val result = completed.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    result.get()
                    break
                }
            }
            checkActive()
            return true
        } catch (error: ExecutionException) {
            throw (error.cause ?: error)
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
        }
    }

    internal fun strongEtag(value: String?): String? = value?.trim()?.takeIf { tag ->
        tag.length in 2..1024 && tag.first() == '"' && tag.last() == '"' &&
            tag.substring(1, tag.lastIndex).all { it.code == 0x21 || it.code in 0x23..0x7e || it.code in 0x80..0xff }
    }
}
