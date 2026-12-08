package box.dicts.app.data.cloud

import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import org.json.JSONObject

/** Only app-owned checkpoints; never SAF targets, profile data or recovery backups. */
internal object DownloadCacheMaintenance {
    private val payloadName = Regex("([0-9a-f]{64})\\.(part|json|tmp)")

    private fun root(directory: File, create: Boolean = false): Path? {
        val path = directory.toPath().toAbsolutePath().normalize()
        if (Files.isSymbolicLink(path)) throw IOException("断点根目录不能是链接")
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (!create) return null
            Files.createDirectories(path)
        }
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw IOException("断点根目录无效")
        return path.toRealPath()
    }

    private fun owned(root: Path, name: String): Path {
        val path = root.resolve(name).normalize()
        if (path.parent != root || Files.isSymbolicLink(path) ||
            (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))) {
            throw IOException("断点成员不是应用私有普通文件")
        }
        return path
    }

    private fun <T> locked(root: Path, name: String, block: () -> T): T? =
        FileChannel.open(owned(root, name), StandardOpenOption.CREATE, StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS).use { channel ->
            val lock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                ?: return@use null
            lock.use { block() }
        }

    private fun payloads(root: Path, key: String) = listOf("part", "json", "tmp").map { owned(root, "$key.$it") }
    private fun discard(root: Path, key: String) { payloads(root, key).forEach { Files.deleteIfExists(it) } }

    /** Stable lock inodes are retained. A conflicting cache record wins; no new bytes go into noBackup. */
    fun migrateLegacy(legacy: File, cache: File): Boolean = runCatching {
        val source = root(legacy) ?: return@runCatching true
        val target = requireNotNull(root(cache, create = true))
        require(source != target)
        val keys = Files.newDirectoryStream(source).use { entries ->
            entries.mapNotNull { payloadName.matchEntire(it.fileName.toString())?.groupValues?.get(1) }.toSet()
        }
        var complete = true
        for (key in keys) {
            val migrated = runCatching {
                locked(source, "$key.lock") {
                    locked(target, "$key.lock") {
                        locked(target, "quota.lock") {
                            val from = payloads(source, key)
                            val to = payloads(target, key)
                            val used = Files.newDirectoryStream(target, "*.part").use { entries ->
                                entries.filter { payloadName.matches(it.fileName.toString()) &&
                                    Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.sumOf { Files.size(it) }
                            }
                            val size = if (Files.exists(from[0], LinkOption.NOFOLLOW_LINKS)) Files.size(from[0]) else 0L
                            if (to.any { Files.exists(it, LinkOption.NOFOLLOW_LINKS) } || size > CloudChecks.MAX_DOWNLOAD_BYTES - used) {
                                // Only the exact, locked, disposable old checkpoint is dropped.
                                discard(source, key)
                            } else {
                                // An interrupted pair is rejected/revalidated by normal checkpoint loading.
                                for (index in 0..1) if (Files.exists(from[index], LinkOption.NOFOLLOW_LINKS)) Files.move(from[index], to[index])
                                Files.deleteIfExists(from[2])
                            }
                            true
                        } ?: false
                    } ?: false
                } ?: false
            }.getOrDefault(false)
            if (!migrated) complete = false
        }
        complete
    }.getOrDefault(false)

    /** Metadata failure must not clean a different paused task sharing the same 512MiB pool. */
    fun discardTask(directory: File, namespace: String): Boolean = runCatching {
        val root = root(directory) ?: return@runCatching true
        val expected = DownloadCheckpoint.hash(namespace)
        val keys = Files.newDirectoryStream(root, "*.json").use { entries ->
            entries.mapNotNull { payloadName.matchEntire(it.fileName.toString())?.groupValues?.get(1) }.toList()
        }
        var complete = true
        for (key in keys) {
            val removed = runCatching member@{
                val record = owned(root, "$key.json")
                if (Files.notExists(record, LinkOption.NOFOLLOW_LINKS) || Files.size(record) > 64 * 1024) return@member true
                if (JSONObject(String(Files.readAllBytes(record), Charsets.UTF_8)).optString("namespace") != expected) return@member true
                locked(root, "$key.lock") {
                    val checked = owned(root, "$key.json")
                    if (Files.exists(checked, LinkOption.NOFOLLOW_LINKS) &&
                        JSONObject(String(Files.readAllBytes(checked), Charsets.UTF_8)).optString("namespace") == expected) discard(root, key)
                    true
                } ?: false
            }.getOrDefault(false)
            if (!removed) complete = false
        }
        complete
    }.getOrDefault(false)
}
