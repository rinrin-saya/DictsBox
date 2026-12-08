package box.dicts.app.data.cloud

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Retry transport only, never CloudException (which also extends IOException), disk IO or writes to SAF. */
internal object DownloadRetry {
    // Retry counts exclude the initial attempt: four range attempts, then three single-stream attempts.
    const val MAX_RETRIES = 3
    const val SINGLE_RETRIES = 2
    const val RETRY_DELAY_MILLIS = 3_000L
    class NetworkFailure(message: String) : IOException(message)
    class Exhausted(val reason: String, val retries: Int) : IOException("下载网络重试耗尽")

    fun transientStatus(status: Int) = status == 408 || status == 429 || status in 500..599

    fun <T> network(block: () -> T): T = try { block() }
    catch (error: CloudException) { throw error }
    catch (error: NetworkFailure) { throw error }
    catch (error: Exhausted) { throw error }
    catch (error: IOException) {
        throw NetworkFailure(when (error) {
            is SocketTimeoutException -> "下载连接或读取超时"
            is UnknownHostException -> "下载域名解析失败"
            is SSLException -> "下载安全连接失败"
            else -> "下载连接中断"
        })
    }

    /** Preserve the primary protocol/cancellation/disk failure if closing the socket also fails. */
    fun <T> useInput(input: InputStream, remote: Boolean = true, block: () -> T): T {
        var completed = false
        try { return block().also { completed = true } }
        finally {
            if (completed) {
                if (remote) network { input.close() } else input.close()
            } else {
                // Do not attach raw socket exceptions/signed URLs to a safe primary exception.
                runCatching { input.close() }
            }
        }
    }

    private fun active(check: () -> Unit) {
        check()
        if (Thread.currentThread().isInterrupted) throw CancellationException()
    }

    /** Bounded blocking wait on the IO worker; cancellation is checked at least every 100 ms. */
    fun pause(milliseconds: Long, check: () -> Unit) {
        var remaining = milliseconds
        while (remaining > 0L) {
            active(check)
            val slice = minOf(100L, remaining)
            try { Thread.sleep(slice) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt(); throw CancellationException() }
            remaining -= slice
        }
        active(check)
    }

    /** Observe the existing cancellable wait. Null clears the display when waiting ends, including on cancellation. */
    fun waitForRetry(
        check: () -> Unit, wait: (Long, () -> Unit) -> Unit,
        nanoTime: () -> Long = System::nanoTime, onCountdown: ((Int?) -> Unit)? = null,
    ) {
        active(check)
        if (onCountdown == null) {
            wait(RETRY_DELAY_MILLIS, check)
        } else {
            var displayed = 0
            fun update(remainingMillis: Long) {
                val seconds = ((remainingMillis.coerceAtLeast(1L) + 999L) / 1_000L).toInt()
                if (seconds != displayed) {
                    displayed = seconds
                    onCountdown(seconds)
                }
            }
            try {
                update(RETRY_DELAY_MILLIS)
                val start = nanoTime()
                wait(RETRY_DELAY_MILLIS) {
                    active(check)
                    update(RETRY_DELAY_MILLIS - (nanoTime() - start) / 1_000_000L)
                }
            } finally {
                onCountdown(null)
            }
        }
        active(check) // Waiting or cancellation must never dispatch an extra request.
    }

    fun <T> run(check: () -> Unit, onRetry: (Int) -> Unit = {}, maxRetries: Int = MAX_RETRIES,
        wait: (Long, () -> Unit) -> Unit = ::pause, onRetryCountdown: ((Int, Int?) -> Unit)? = null,
        block: () -> T): T {
        require(maxRetries >= 0)
        for (attempt in 0..maxRetries) {
            active(check)
            try { return block() }
            catch (error: NetworkFailure) {
                active(check) // A disconnect caused by cancellation must not open another connection.
                if (attempt == maxRetries) throw Exhausted(error.message ?: "下载连接中断", maxRetries)
                val retry = attempt + 1
                onRetry(retry)
                waitForRetry(check, wait, onCountdown = onRetryCountdown?.let { publish ->
                    { seconds: Int? -> publish(retry, seconds) }
                })
            }
        }
        error("unreachable")
    }
}

/** App-owned, JDK-only checkpoint. Data is synced before atomically publishing a completed block hash. */
internal class DownloadCheckpoint private constructor(
    private val root: Path, private val key: String, private val identity: String,
    private val size: Long, private val etag: String?, private val namespace: String,
) : AutoCloseable {
    private val blockCount = ((size - 1) / ParallelDownload.CHUNK_BYTES + 1).toInt()
    private val blocks = Array(blockCount) { "" }
    val file: File = owned("$key.part").toFile()
    private val record = owned("$key.json")
    private val pending = owned("$key.tmp")
    private val channel = FileChannel.open(owned("$key.lock"), StandardOpenOption.CREATE,
        StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
    private val lock = try {
        channel.tryLock() ?: throw CloudException("同一下载正在运行，请等待后再试")
    } catch (error: Exception) {
        channel.close()
        if (error is OverlappingFileLockException) throw CloudException("同一下载正在运行，请等待后再试")
        throw error
    }

    private fun owned(name: String): Path {
        val path = root.resolve(name).normalize()
        if (path.parent != root || Files.isSymbolicLink(path) ||
            (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))) {
            throw CloudException("下载断点路径不是安全的应用私有文件")
        }
        return path
    }

    private fun blockLength(index: Int) = minOf(ParallelDownload.CHUNK_BYTES, size - index * ParallelDownload.CHUNK_BYTES)

    @Synchronized fun isComplete(index: Int) = blocks[index].isNotEmpty()

    @Synchronized fun completedBytes(): Long = blocks.indices.filter { blocks[it].isNotEmpty() }.sumOf(::blockLength)

    @Synchronized fun complete(index: Int, sha256: String) {
        val previous = blocks[index]
        blocks[index] = sha256
        try { save() } catch (error: Exception) { blocks[index] = previous; throw error }
    }

    private fun save() {
        val json = JSONObject().put("schema", 1).put("identity", identity).put("size", size)
            .put("chunkBytes", ParallelDownload.CHUNK_BYTES).put("etag", etag.orEmpty())
            .put("blocks", JSONArray().apply { blocks.forEach { put(it) } })
        if (namespace.isNotEmpty()) json.put("namespace", hash(namespace))
        FileOutputStream(owned("$key.tmp").toFile()).use { output ->
            output.write(json.toString().toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        // Both paths are checked direct children of the app-owned root; never replace the payload target.
        owned("$key.json")
        Files.move(pending, record, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun blockHash(index: Int, check: () -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        RandomAccessFile(owned("$key.part").toFile(), "r").use { input ->
            input.seek(index * ParallelDownload.CHUNK_BYTES)
            var remaining = blockLength(index)
            val buffer = ByteArray(64 * 1024)
            while (remaining > 0) {
                check()
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (count < 0) return ""
                if (count == 0) continue
                digest.update(buffer, 0, count)
                remaining -= count
            }
        }
        return CloudChecks.hex(digest.digest())
    }

    private fun load(check: () -> Unit) {
        check()
        val saved = if (file.isFile && file.length() == size && Files.isRegularFile(record) && Files.size(record) <= 64 * 1024) {
            try { JSONObject(record.toFile().readText(Charsets.UTF_8)) } catch (_: JSONException) { null }
        } else null
        val array = saved?.optJSONArray("blocks")
        val matches = saved != null && saved.optInt("schema") == 1 && saved.optString("identity") == identity &&
            saved.optLong("size", -1) == size && saved.optLong("chunkBytes", -1) == ParallelDownload.CHUNK_BYTES &&
            saved.optString("etag") == etag.orEmpty() && array?.length() == blockCount
        if (matches) {
            for (index in blocks.indices) {
                check()
                val hash = array!!.optString(index)
                if (Regex("[0-9a-f]{64}").matches(hash) && blockHash(index, check) == hash) blocks[index] = hash
            }
        } else {
            discard()
            reserve(check)
        }
        val remaining = size - completedBytes()
        val available = root.toFile().usableSpace
        if (remaining > 0 && available > 0 && available < remaining) throw CloudException("应用下载断点暂存空间不足，请先释放空间")
        save() // Also removes corrupt or uncommitted block marks; unfinished blocks are downloaded again.
    }

    /** Bound all retained payloads under this root to 512 MiB. Never evict a locked/active download. */
    private fun reserve(check: () -> Unit) {
        FileChannel.open(owned("quota.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS).use { quota ->
            val quotaLock = try { quota.tryLock() } catch (_: OverlappingFileLockException) { null }
                ?: throw CloudException("下载断点暂存区正在使用，请稍后重试")
            quotaLock.use {
                val candidates = Files.newDirectoryStream(root, "*.part").use { entries ->
                    entries.filter { it.fileName.toString().matches(Regex("[0-9a-f]{64}\\.part")) && it != file.toPath() }
                        .sortedBy { it.toFile().lastModified() }
                }
                var used = candidates.sumOf { it.toFile().length() }
                for (candidate in candidates) {
                    if (used + size <= CloudChecks.MAX_DOWNLOAD_BYTES) break
                    val otherKey = candidate.fileName.toString().removeSuffix(".part")
                    FileChannel.open(owned("$otherKey.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS).use { other ->
                        val otherLock = try { other.tryLock() } catch (_: OverlappingFileLockException) { null }
                        if (otherLock != null) otherLock.use {
                            val length = candidate.toFile().length()
                            listOf("json", "tmp", "part").forEach { suffix -> Files.deleteIfExists(owned("$otherKey.$suffix")) }
                            used -= length
                        }
                    }
                }
                if (used + size > CloudChecks.MAX_DOWNLOAD_BYTES) throw CloudException("下载断点暂存已达512MiB，其他下载仍在使用")
                check()
                val available = root.toFile().usableSpace
                if (available > 0 && available < size) throw CloudException("应用下载断点暂存空间不足，请先释放空间")
                // Reserve the actual logical length while holding quota.lock, not after releasing it.
                RandomAccessFile(owned("$key.part").toFile(), "rw").use { output -> output.setLength(size); output.fd.sync() }
            }
        }
    }

    @Synchronized fun discard() {
        listOf("json", "tmp", "part").forEach { suffix -> Files.deleteIfExists(owned("$key.$suffix")) }
        blocks.fill("")
        // Keep stable lock inodes: deleting a lock while held would allow a second writer.
    }

    override fun close() { try { lock.release() } finally { channel.close() } }

    companion object {
        fun hash(value: String): String = CloudChecks.hex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)))

        /** Clear even an older cancelled payload when a new request fails before opening a checkpoint. */
        fun discardExisting(directory: File, key: String) {
            require(key.matches(Regex("[0-9a-f]{64}")))
            val requested = directory.toPath().toAbsolutePath().normalize()
            if (Files.isSymbolicLink(requested)) throw CloudException("下载断点目录不能是符号链接")
            if (Files.notExists(requested, LinkOption.NOFOLLOW_LINKS)) return
            if (!Files.isDirectory(requested, LinkOption.NOFOLLOW_LINKS)) throw CloudException("下载断点目录不是安全目录")
            val root = requested.toRealPath()
            fun owned(name: String): Path {
                val path = root.resolve(name).normalize()
                if (path.parent != root || Files.isSymbolicLink(path) ||
                    (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))) {
                    throw CloudException("下载断点路径不是安全的应用私有文件")
                }
                return path
            }
            FileChannel.open(owned("$key.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS).use { channel ->
                val lock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                    ?: throw CloudException("同一下载正在运行，未清理活动断点")
                lock.use {
                    // Validate the complete exact-key set before deleting; stable lock inodes are retained.
                    val payloads = listOf("json", "tmp", "part").map { owned("$key.$it") }
                    payloads.forEach { Files.deleteIfExists(it) }
                }
            }
        }

        fun open(directory: File, key: String, identity: String, size: Long, etag: String?, check: () -> Unit, namespace: String = ""): DownloadCheckpoint {
            require(key.matches(Regex("[0-9a-f]{64}")) && size in 1..CloudChecks.MAX_DOWNLOAD_BYTES)
            val requested = directory.toPath().toAbsolutePath().normalize()
            if (Files.isSymbolicLink(requested)) throw CloudException("下载断点目录不能是符号链接")
            Files.createDirectories(requested)
            val checkpoint = DownloadCheckpoint(requested.toRealPath(), key, identity, size, etag, namespace)
            try { checkpoint.load(check); return checkpoint }
            catch (error: Exception) {
                if (error !is CancellationException) runCatching { checkpoint.discard() }
                runCatching { checkpoint.close() }
                throw error
            }
        }
    }
}
