package box.dicts.app.data.cloud

import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** Retire old block payloads only; never touch SAF targets, profiles or recovery backups. */
internal object DownloadCacheMaintenance {
    private val payloadName = Regex("([0-9a-f]{64})\\.(part|json|tmp)")

    private fun owned(root: Path, name: String): Path {
        val path = root.resolve(name).normalize()
        if (path.parent != root || Files.isSymbolicLink(path) ||
            (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))) {
            throw IOException("旧下载缓存成员不是应用私有普通文件")
        }
        return path
    }

    /** Missing roots stay absent. Keep stable lock inodes and skip any still-active old writer. */
    fun discardLegacy(directory: File): Boolean = runCatching {
        val requested = directory.toPath().toAbsolutePath().normalize()
        if (Files.isSymbolicLink(requested)) throw IOException("旧下载缓存目录不能是链接")
        if (Files.notExists(requested, LinkOption.NOFOLLOW_LINKS)) return@runCatching true
        if (!Files.isDirectory(requested, LinkOption.NOFOLLOW_LINKS)) throw IOException("旧下载缓存目录无效")
        val root = requested.toRealPath()
        val keys = Files.newDirectoryStream(root).use { entries ->
            entries.mapNotNull { payloadName.matchEntire(it.fileName.toString())?.groupValues?.get(1) }.toSet()
        }
        var complete = true
        for (key in keys) {
            val removed = runCatching {
                FileChannel.open(owned(root, "$key.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS).use { channel ->
                    val lock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                        ?: return@use false
                    lock.use {
                        // Validate the complete set before deleting any member of this exact key.
                        val payloads = listOf("part", "json", "tmp").map { owned(root, "$key.$it") }
                        payloads.forEach { Files.deleteIfExists(it) }
                        true
                    }
                }
            }.getOrDefault(false)
            if (!removed) complete = false
        }
        complete
    }.getOrDefault(false)
}
