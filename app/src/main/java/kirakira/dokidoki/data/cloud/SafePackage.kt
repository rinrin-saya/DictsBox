package kirakira.dokidoki.data.cloud

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipInputStream

/** No recursive ZIP expansion; every output is a regular file inside a fresh owner-only staging directory. */
object SafePackage {
    internal const val MAX_ENTRY_BYTES = 256L * 1024 * 1024
    internal const val MAX_TOTAL_BYTES = 512L * 1024 * 1024
    internal const val MAX_ENTRIES = 10_000
    internal const val MAX_DEPTH = 32
    private val ownerPermissions = setOf(
        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
    )

    fun safeRelativePath(path: String): String {
        require(path.isNotEmpty() && path.length <= 1024 && !path.startsWith('/') &&
            '\\' !in path && ':' !in path && Charsets.UTF_8.newEncoder().canEncode(path) &&
            path.none { Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() }) {
            "路径必须是安全的相对路径"
        }
        val parts = path.split('/')
        require(parts.size <= MAX_DEPTH && parts.all {
            it.isNotEmpty() && it != "." && it != ".." && it == it.trim() &&
                !it.endsWith('.') && it.toByteArray(Charsets.UTF_8).size <= 255
        }) { "路径包含逃逸、空段或过深的目录" }
        return path
    }

    fun isZip(file: File): Boolean = try {
        if (Files.isSymbolicLink(file.toPath()) || !file.isFile) false else FileInputStream(file).use { input ->
            val header = ByteArray(4)
            input.read(header) == 4 && header[0] == 0x50.toByte() && header[1] == 0x4b.toByte() &&
                ((header[2] == 3.toByte() && header[3] == 4.toByte()) ||
                    (header[2] == 5.toByte() && header[3] == 6.toByte()))
        }
    } catch (_: IOException) {
        false
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        return CloudChecks.hex(digest.digest())
    }

    internal fun checkExpandedLimits(entryBytes: Long, totalBytes: Long) {
        if (entryBytes !in 0..MAX_ENTRY_BYTES || totalBytes !in 0..MAX_TOTAL_BYTES) {
            throw IOException("ZIP解压大小超限：单项256MiB、总计512MiB")
        }
    }

    /** [destination] MUST NOT exist. Its parent must exist and support a private (0700) directory. */
    fun extractZip(file: File, destination: File, checkCancelled: () -> Unit = {}): List<String> {
        checkCancelled()
        if (!isZip(file)) throw IOException("不是支持的ZIP文件")
        val source = file.toPath().toRealPath()
        val before = Files.readAttributes(source, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!before.isRegularFile || before.size() > MAX_TOTAL_BYTES) throw IOException("ZIP文件超过512MiB或不是普通文件")
        val metadata = inspectCentralDirectory(source.toFile(), checkCancelled)
        val absolute = destination.toPath().toAbsolutePath().normalize()
        val parent = absolute.parent?.toRealPath() ?: throw IOException("暂存父目录不存在")
        val root = parent.resolve(absolute.fileName)
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) throw IOException("解压目标必须是尚不存在的新暂存目录")
        var owned = false
        try {
            Files.createDirectory(root, PosixFilePermissions.asFileAttribute(ownerPermissions))
            owned = true
            if (Files.getPosixFilePermissions(root, LinkOption.NOFOLLOW_LINKS).any { it !in ownerPermissions }) {
                throw IOException("目标不支持私有暂存目录，请使用应用内部缓存目录")
            }
            val seen = hashSetOf<String>()
            val written = mutableListOf<String>()
            var totalBytes = 0L
            ZipInputStream(BufferedInputStream(FileInputStream(source.toFile())), Charset.forName("CP437")).use { zip ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    checkCancelled()
                    val entry = zip.nextEntry ?: break
                    val path = archivePath(entry.name)
                    val expected = metadata[path] ?: throw IOException("ZIP本地条目与中心目录不一致")
                    if (!seen.add(path) || entry.name != expected.rawName || entry.isDirectory != expected.directory ||
                        entry.method != expected.method || (entry.size >= 0 && entry.size != expected.size)) {
                        throw IOException("ZIP条目重复或元数据不一致")
                    }
                    val target = root.resolve(path).normalize()
                    if (!target.startsWith(root)) throw IOException("ZIP路径逃逸")
                    if (expected.directory) Files.createDirectories(target) else Files.createDirectories(target.parent)
                    var entryBytes = 0L
                    val crc = CRC32()
                    val output = if (expected.directory) null else Files.newOutputStream(
                        target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                    ).buffered()
                    try {
                        while (true) {
                            checkCancelled()
                            val count = zip.read(buffer)
                            if (count < 0) break
                            if (count == 0) continue
                            entryBytes += count
                            totalBytes += count
                            checkExpandedLimits(entryBytes, totalBytes)
                            if (expected.directory) throw IOException("ZIP目录条目不能携带文件内容")
                            if (entryBytes > expected.size) throw IOException("ZIP实际大小与中心目录不一致")
                            crc.update(buffer, 0, count)
                            output!!.write(buffer, 0, count)
                        }
                    } finally {
                        output?.close()
                    }
                    if (entryBytes != expected.size || crc.value != expected.crc) throw IOException("ZIP条目大小或CRC校验失败")
                    zip.closeEntry()
                    if (!expected.directory) written += path
                }
            }
            if (seen.size != metadata.size) throw IOException("ZIP缺少中心目录声明的条目")
            val after = Files.readAttributes(source, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (before.size() != after.size() || before.lastModifiedTime() != after.lastModifiedTime() ||
                before.fileKey() != after.fileKey()) throw IOException("ZIP在解压期间发生变化")
            checkCancelled()
            return written
        } catch (error: Throwable) {
            if (owned) cleanOwnedStage(root)
            throw error
        }
    }

    private data class Metadata(
        val rawName: String, val directory: Boolean, val method: Int, val size: Long, val crc: Long,
    )

    private fun archivePath(rawName: String): String = try {
        safeRelativePath(if (rawName.endsWith('/')) rawName.dropLast(1) else rawName)
    } catch (_: IllegalArgumentException) {
        throw IOException("ZIP含不安全路径")
    }

    /** java.util.zip does not expose Unix external attributes, so inspect every central-directory record. */
    private fun inspectCentralDirectory(file: File, checkCancelled: () -> Unit): Map<String, Metadata> {
        RandomAccessFile(file, "r").use { zip ->
            val length = zip.length()
            if (length < 22 || length > MAX_TOTAL_BYTES) throw IOException("ZIP大小不合法")
            val tail = ByteArray(minOf(length, 65_557L).toInt())
            zip.seek(length - tail.size)
            zip.readFully(tail)
            val end = (tail.size - 22 downTo 0).firstOrNull {
                u32(tail, it) == 0x06054b50L && it + 22 + u16(tail, it + 20) == tail.size
            } ?: throw IOException("ZIP缺少完整的中心目录")
            val count = u16(tail, end + 10)
            val centralSize = u32(tail, end + 12)
            val centralOffset = u32(tail, end + 16)
            val endOffset = length - tail.size + end
            if (u16(tail, end + 4) != 0 || u16(tail, end + 6) != 0 ||
                u16(tail, end + 8) != count || count == 0xffff || count > MAX_ENTRIES ||
                centralSize == 0xffffffffL || centralOffset == 0xffffffffL ||
                centralOffset + centralSize != endOffset) throw IOException("不支持分卷、ZIP64、过多条目或不完整ZIP")
            val result = linkedMapOf<String, Metadata>()
            val files = hashSetOf<String>()
            val directories = hashSetOf<String>()
            val spelling = hashMapOf<String, String>()
            val localOffsets = hashSetOf<Long>()
            var total = 0L
            fun registerSpelling(path: String) {
                val old = spelling.putIfAbsent(path.lowercase(Locale.ROOT), path)
                if (old != null && old != path) throw IOException("ZIP含大小写冲突的路径")
            }
            zip.seek(centralOffset)
            repeat(count) {
                checkCancelled()
                val header = ByteArray(46)
                if (zip.filePointer + header.size > endOffset) throw IOException("ZIP中心目录被截断")
                zip.readFully(header)
                if (u32(header, 0) != 0x02014b50L) throw IOException("ZIP中心目录格式错误")
                val flags = u16(header, 8)
                val method = u16(header, 10)
                val compressed = u32(header, 20)
                val size = u32(header, 24)
                val nameLength = u16(header, 28)
                val extraLength = u16(header, 30)
                val commentLength = u16(header, 32)
                val attributes = u32(header, 38)
                val localOffset = u32(header, 42)
                if ((flags and 65) != 0 || method !in listOf(0, 8) || u16(header, 34) != 0 ||
                    compressed == 0xffffffffL || size == 0xffffffffL || localOffset == 0xffffffffL ||
                    localOffset + 30 > centralOffset || !localOffsets.add(localOffset) ||
                    nameLength !in 1..4096 || zip.filePointer + nameLength + extraLength + commentLength > endOffset) {
                    throw IOException("ZIP含加密、重复偏移或不支持的条目")
                }
                val nameBytes = ByteArray(nameLength)
                zip.readFully(nameBytes)
                val charset = if ((flags and 0x800) != 0) Charsets.UTF_8 else Charset.forName("CP437")
                val rawName = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(nameBytes)).toString()
                val directory = rawName.endsWith('/')
                val unixType = ((attributes ushr 16).toInt() and 0xf000)
                if (unixType == 0xa000) throw IOException("拒绝ZIP中的符号链接")
                if (unixType !in listOf(0, 0x8000, 0x4000) ||
                    (unixType == 0x4000 && !directory) || (unixType == 0x8000 && directory) ||
                    ((attributes and 0x10) != 0L && !directory) || (directory && size != 0L)) {
                    throw IOException("ZIP含特殊文件或文件/目录类型冲突")
                }
                val path = archivePath(rawName)
                if (path in result) throw IOException("ZIP含重复条目")
                registerSpelling(path)
                val parts = path.split('/')
                for (depth in 1 until parts.size) {
                    val ancestor = parts.take(depth).joinToString("/")
                    registerSpelling(ancestor)
                    if (ancestor in files) throw IOException("ZIP文件与目录冲突")
                    directories += ancestor
                }
                if (directory) {
                    if (path in files) throw IOException("ZIP文件与目录冲突")
                    directories += path
                } else {
                    if (path in directories) throw IOException("ZIP文件与目录冲突")
                    files += path
                }
                total += size
                checkExpandedLimits(size, total)
                result[path] = Metadata(rawName, directory, method, size, u32(header, 16))
                zip.seek(zip.filePointer + extraLength + commentLength)
            }
            if (zip.filePointer != endOffset) throw IOException("ZIP中心目录长度不一致")
            return result
        }
    }

    private fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 255) or ((bytes[offset + 1].toInt() and 255) shl 8)

    private fun u32(bytes: ByteArray, offset: Int): Long =
        u16(bytes, offset).toLong() or (u16(bytes, offset + 2).toLong() shl 16)

    /** Only the exact newly-created root is passed here. walkFileTree never follows links. */
    private fun cleanOwnedStage(root: Path) {
        runCatching {
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(root)) return@runCatching
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }
}
