package box.dicts.app.data.cloud

import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

/** Repeatable sources, not copied files. Every scan re-enumerates the current accepted source set. */
internal fun interface UploadSources {
    fun scan(check: () -> Unit): Map<String, UploadSource>

    companion object {
        fun files(files: Map<String, File>): UploadSources = UploadSources { check ->
            check()
            files.mapValues { UploadSource.file(it.value) }
        }
    }
}

/** The opaque identity is a document URI or a verified canonical file path; never show it in errors. */
internal data class UploadFingerprint(val identity: String, val size: Long, val blob: String, val sha256: String)

internal interface UploadSource {
    fun fingerprint(check: () -> Unit): UploadFingerprint
    fun open(expected: UploadFingerprint): InputStream

    companion object {
        /** Preserve the original File API and its regular-file/metadata/symlink checks. */
        fun file(file: File): UploadSource = object : UploadSource {
            override fun fingerprint(check: () -> Unit): UploadFingerprint = CloudChecks.fingerprint(file, check).let {
                UploadFingerprint(it.canonicalPath, it.size, it.blob, it.sha256)
            }

            override fun open(expected: UploadFingerprint): InputStream {
                val requested = file.toPath().toAbsolutePath().normalize()
                if (Files.isSymbolicLink(requested)) throw CloudException("不能上传符号链接")
                val real = requested.toRealPath()
                if (real.toString() != expected.identity || !Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS) ||
                    Files.isSymbolicLink(real)) throw CloudException("本地文件已变化，请重新预览")
                return FileInputStream(real.toFile())
            }
        }

        /** Unknown-length SAF streams are read twice, bounded and closed, without a disk/memory snapshot. */
        fun stream(identity: String, opener: () -> InputStream): UploadSource = object : UploadSource {
            override fun fingerprint(check: () -> Unit): UploadFingerprint {
                val first = readUploadStream(opener, check)
                val second = readUploadStream(opener, check, first.size)
                if (first.sha256 != second.sha256) throw CloudException("方案源文件在读取时变化，请重新预览")
                return UploadFingerprint(identity, second.size, requireNotNull(second.blob), second.sha256)
            }

            override fun open(expected: UploadFingerprint): InputStream {
                if (expected.identity != identity) throw CloudException("方案源文件已变化，请重新预览")
                return opener()
            }
        }
    }
}

private data class UploadStreamStamp(val size: Long, val sha256: String, val blob: String?)

/** A Git blob needs the measured byte length in its header; provider metadata is not trusted. */
private fun readUploadStream(opener: () -> InputStream, check: () -> Unit, expectedSize: Long? = null): UploadStreamStamp {
    check()
    val sha256 = MessageDigest.getInstance("SHA-256")
    val blob = expectedSize?.let(CloudChecks::gitDigest)
    var size = 0L
    opener().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            check()
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            if (count.toLong() > CloudChecks.MAX_UPLOAD_FILE_BYTES - size) throw CloudException("上传单文件上限96MiB")
            if (expectedSize != null && count.toLong() > expectedSize - size)
                throw CloudException("方案源文件在读取时变化，请重新预览")
            size += count
            sha256.update(buffer, 0, count)
            blob?.update(buffer, 0, count)
        }
    }
    check()
    if (expectedSize != null && size != expectedSize) throw CloudException("方案源文件在读取时变化，请重新预览")
    return UploadStreamStamp(size, CloudChecks.hex(sha256.digest()), blob?.let { CloudChecks.hex(it.digest()) })
}
