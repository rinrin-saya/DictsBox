package kirakira.dokidoki.data.cloud

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Locale

/** A repository is owner/name, not a URL. An empty branch uses the API default (main if absent). */
data class GitHubLocation(
    val repository: String,
    val branch: String = "",
    val directory: String = "scheme",
)

/** Commit metadata only: repository access still uses the configured upload token. */
data class CommitIdentity(
    val name: String = DEFAULT_NAME,
    val email: String = DEFAULT_EMAIL,
) {
    fun normalized(): CommitIdentity {
        require(listOf(name, email).all { value -> value.none {
            Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt()
        } }) { "提交身份不能包含换行或控制字符" }
        val cleanName = name.trim()
        val cleanEmail = email.trim()
        if (cleanName.isEmpty() && cleanEmail.isEmpty()) return CommitIdentity()
        require(cleanName.isNotEmpty() && cleanEmail.isNotEmpty()) { "提交身份的名称和邮箱需同时填写；均留空使用默认" }
        require(cleanName.length <= 256 && cleanName.none { it == '<' || it == '>' } &&
            Charsets.UTF_8.newEncoder().canEncode(cleanName)) { "提交身份名称无效或超过256字符" }
        require(cleanEmail.length <= 254 && cleanEmail.none { it.isWhitespace() || it in "<>" } &&
            cleanEmail.count { it == '@' } == 1 && cleanEmail.substringBefore('@').isNotEmpty() &&
            cleanEmail.substringAfter('@').split('.').let { it.size >= 2 && it.all { part -> part.isNotEmpty() } } &&
            Charsets.UTF_8.newEncoder().canEncode(cleanEmail)) { "提交身份邮箱格式无效或超过254字符" }
        return CommitIdentity(cleanName, cleanEmail)
    }

    companion object {
        const val DEFAULT_NAME = "github-actions[bot]"
        const val DEFAULT_EMAIL = "41898282+github-actions[bot]@users.noreply.github.com"
    }
}

data class RemoteAsset(
    val name: String,
    val url: String,
    val size: Long = 0,
    val sha256: String? = null,
    val gitBlob: String? = null,
    val currentPackage: Boolean = false,
)

data class UploadPreview(
    val branch: String,
    val head: String?,
    val added: List<String>,
    val changed: List<String>,
    val unchanged: Int,
    val remoteOnly: List<String>,
    val conflicts: List<String>,
    val remoteAhead: List<String> = emptyList(),
    val privateRepository: Boolean = true,
) {
    val hasChanges: Boolean get() = added.isNotEmpty() || changed.isNotEmpty()
}

data class UploadResult(val commit: String, val branch: String, val changedFiles: Int)

/** Messages are deliberately independent of server bodies, credentials and signed URLs. */
class CloudException(message: String) : IOException(message)

internal data class LocalFingerprint(
    val canonicalPath: String,
    val size: Long,
    val blob: String,
    val sha256: String,
)

/** Pure/JDK-only helpers: local unit tests never need the Android org.json implementation. */
internal object CloudChecks {
    const val MAX_DOWNLOAD_BYTES = 512L * 1024 * 1024
    const val MAX_UPLOAD_FILE_BYTES = 96L * 1024 * 1024
    const val MAX_FILES = 10_000
    private val ownerPattern = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?")
    private val repositoryPattern = Regex("[A-Za-z0-9_.-]{1,100}")
    private val shaPattern = Regex("[0-9a-fA-F]{40}")

    fun repository(value: String): String {
        val parts = value.split('/')
        require(parts.size == 2 && ownerPattern.matches(parts[0]) &&
            repositoryPattern.matches(parts[1]) && parts[1] != "." && parts[1] != "..") {
            "仓库必须是合法的 owner/name"
        }
        return value.lowercase(Locale.ROOT)
    }

    fun ref(value: String): String {
        require(value.isNotEmpty() && value.length <= 255 && value != "@" &&
            !value.startsWith('-') && !value.endsWith('.') && !value.contains("..") &&
            !value.contains("@{") && value.none {
                it.isWhitespace() || Character.isISOControl(it) ||
                    Character.getType(it) == Character.FORMAT.toInt() || it in "~^:?*[\\"
            } && Charsets.UTF_8.newEncoder().canEncode(value) &&
            value.split('/').all { it.isNotEmpty() && !it.startsWith('.') && !it.endsWith(".lock", true) }) {
            "分支或引用名称不合法"
        }
        return value
    }

    fun commit(value: String): String {
        require(shaPattern.matches(value)) { "提交必须是完整的40位Git SHA" }
        return value.lowercase(Locale.ROOT)
    }

    fun segment(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    fun path(value: String): String = SafePackage.safeRelativePath(value).split('/').joinToString("/") { segment(it) }

    fun httpsUrl(value: String): URL {
        try {
            require(value.none { Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() })
            val uri = URI(value)
            require(uri.scheme.equals("https", true) && !uri.host.isNullOrEmpty() &&
                uri.rawUserInfo == null && uri.rawFragment == null && (uri.port == -1 || uri.port == 443))
            return uri.toURL()
        } catch (_: Exception) {
            throw IllegalArgumentException("下载链接仅支持不含账号信息的HTTPS（443端口）地址")
        }
    }

    fun isApi(url: URL): Boolean = url.protocol.equals("https", true) &&
        url.host.equals("api.github.com", true) && url.userInfo == null && url.ref == null &&
        (url.port == -1 || url.port == 443)

    fun retainAuthorization(from: URL, to: URL): Boolean = isApi(from) && isApi(to)

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

    fun gitDigest(size: Long): MessageDigest = MessageDigest.getInstance("SHA-1").apply {
        update("blob $size\u0000".toByteArray(Charsets.UTF_8))
    }

    fun fingerprint(file: File, checkCancelled: () -> Unit = {}, maximum: Long = MAX_UPLOAD_FILE_BYTES): LocalFingerprint {
        checkCancelled()
        val requested = file.toPath().toAbsolutePath().normalize()
        if (Files.isSymbolicLink(requested)) throw CloudException("不能上传符号链接")
        val real = requested.toRealPath()
        val before = Files.readAttributes(real, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!before.isRegularFile || before.size() !in 0..maximum) {
            throw CloudException("上传只接受普通文件，单文件上限96MiB")
        }
        val blob = gitDigest(before.size())
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        FileInputStream(real.toFile()).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                checkCancelled()
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                size += read
                if (size > before.size()) throw CloudException("本地文件在读取时变化，请重新预览")
                blob.update(buffer, 0, read)
                digest.update(buffer, 0, read)
            }
        }
        val after = Files.readAttributes(real, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!after.isRegularFile || before.size() != size || before.size() != after.size() ||
            before.lastModifiedTime() != after.lastModifiedTime() || before.fileKey() != after.fileKey()) {
            throw CloudException("本地文件在读取时变化，请重新预览")
        }
        return LocalFingerprint(real.toString(), size, hex(blob.digest()), hex(digest.digest()))
    }

    fun gitBlobSha(file: File): String = fingerprint(file, maximum = MAX_DOWNLOAD_BYTES).blob
}
