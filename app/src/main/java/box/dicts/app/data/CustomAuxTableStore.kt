package box.dicts.app.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.zip.GZIPInputStream

internal const val MISSING_CUSTOM_AUX_TABLE_MESSAGE = "请导入其他辅助码表"
internal const val CUSTOM_AUX_CHANGED_MESSAGE = "辅助码表已变化，请恢复原表，或取消队列后重新导入词库"

internal fun processingFailureDescription(message: String?): String {
    val failure = message ?: "处理失败"
    return if (failure == MISSING_CUSTOM_AUX_TABLE_MESSAGE) failure else "$failure · 请重新导入后重试"
}

/** One durable USER table, outside cache, processing inputs, and session cleanup. */
internal class CustomAuxTableStore(context: Context) {
    internal val directory = File(context.filesDir, "custom-auxiliary")
    internal val dataFile = File(directory, "other.csv")

    fun replaceCsv(name: String, input: InputStream, checkActive: () -> Unit = {}): Int = synchronized(lock) {
        requireAuxiliaryCsvName(name)
        // Parse/validate the whole candidate before opening the atomic publication file.
        val table = parseCustomAuxiliaryCsv(input, checkActive)
        val bytes = encodeCustomAuxiliaryCsv(table, checkActive)
        checkActive()
        if (!directory.isDirectory && !directory.mkdirs()) error("无法创建辅助码表用户数据目录")
        val atomic = AtomicFile(dataFile)
        var stream: FileOutputStream? = null
        try {
            val output = atomic.startWrite()
            stream = output
            SpaceCheckingOutputStream(output, directory).write(bytes)
            output.fd.sync()
            checkActive()
            atomic.finishWrite(output)
            stream = null
            check(atomic.openRead().use { it.readBytes().contentEquals(bytes) }) { "无法确认辅助码表已保存" }
        } catch (error: Throwable) {
            stream?.let { atomic.failWrite(it) }
            throw error
        }
        table.size
    }

    fun fingerprint(checkActive: () -> Unit = {}): String = synchronized(lock) {
        checkActive()
        if (!dataFile.isFile && !File(dataFile.path + ".bak").isFile) return@synchronized "missing"
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        AtomicFile(dataFile).openRead().use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) { checkActive(); val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    fun load(checkActive: () -> Unit = {}): Map<String, String> = snapshotLoad(null, checkActive)

    fun snapshotLoad(expectedFingerprint: String?, checkActive: () -> Unit = {}): Map<String, String> = synchronized(lock) {
        if (expectedFingerprint != null && fingerprint(checkActive) != expectedFingerprint) {
            throw ProcessingException(CUSTOM_AUX_CHANGED_MESSAGE)
        }
        checkActive()
        if (!dataFile.isFile && !File(dataFile.path + ".bak").isFile) {
            throw ProcessingException(MISSING_CUSTOM_AUX_TABLE_MESSAGE)
        }
        AtomicFile(dataFile).openRead().use { parseCustomAuxiliaryCsv(it, checkActive) }
    }

    companion object { private val lock = Any() }
}

/** Parse a user-entered HTTP(S) URL; GitHub file pages resolve to their raw CSV payload. */
internal fun normalizeAuxiliaryCsvUrl(value: String): URL {
    val input = value.trim()
    require(input.isNotEmpty() && input.length <= 8192) { "请填写有效的CSV链接" }
    val uri = try { URI(input) } catch (_: Exception) { throw IllegalArgumentException("CSV链接格式无效") }
    val scheme = uri.scheme?.lowercase(java.util.Locale.ROOT)
    require(scheme == "http" || scheme == "https") { "仅支持HTTP或HTTPS链接" }
    require(!uri.host.isNullOrBlank() && uri.userInfo == null &&
        (uri.port == -1 || uri.port in 1..65535)) { "CSV链接无效或包含不支持的凭据" }
    var normalized = input.substringBefore('#')
    val host = uri.host.lowercase(java.util.Locale.ROOT)
    val path = uri.rawPath.orEmpty().split('/')
    if (host in setOf("github.com", "www.github.com") && path.size >= 6 && path[3] == "blob") {
        normalized = "https://raw.githubusercontent.com/" + path.drop(1).filterIndexed { index, _ -> index != 2 }.joinToString("/")
    }
    return try { URL(normalized) } catch (_: Exception) { throw IllegalArgumentException("CSV链接格式无效") }
}

/** No credentials or shared cloud-download state. Bounded bytes are fetched before locking the user store. */
internal fun downloadCustomAuxiliaryCsvBytes(
    value: String,
    checkActive: () -> Unit = {},
    openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
): ByteArray {
    var current = normalizeAuxiliaryCsvUrl(value)
    val visited = hashSetOf<String>()
    val initialUrl = current
    try {
        repeat(6) { hop ->
            checkActive()
            require(visited.add(current.toExternalForm())) { "CSV链接重定向循环" }
            val connection = openConnection(current)
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 15_000
                connection.readTimeout = 15_000
                connection.setRequestProperty("Accept", "text/csv, text/plain, application/octet-stream, */*")
                val status = connection.responseCode
                checkActive()
                if (status in setOf(301, 302, 303, 307, 308)) {
                    require(hop < 5) { "CSV链接重定向次数过多" }
                    val location = connection.getHeaderField("Location")?.takeIf { it.isNotBlank() }
                        ?: throw IllegalArgumentException("CSV链接缺少重定向地址")
                    val resolved = try { URL(current, location).toExternalForm() }
                        catch (_: Exception) { throw IllegalArgumentException("CSV重定向地址无效") }
                    val next = normalizeAuxiliaryCsvUrl(resolved)
                    require(!initialUrl.protocol.equals("https", true) || next.protocol.equals("https", true)) {
                        "拒绝从HTTPS降级到HTTP"
                    }
                    current = next
                } else {
                    require(status == HttpURLConnection.HTTP_OK) { "网络读取失败（HTTP $status）" }
                    require(connection.contentLengthLong <= MAX_CUSTOM_AUX_BYTES) { "辅助码表超过 8 MiB" }
                    val encoding = connection.contentEncoding.orEmpty()
                    require(encoding.isBlank() || encoding.equals("identity", true) || encoding.equals("gzip", true)) {
                        "CSV响应的压缩格式不受支持"
                    }
                    connection.inputStream.use { source ->
                        val input = if (encoding.equals("gzip", true)) GZIPInputStream(source) else source
                        input.use {
                            val bytes = ByteArrayOutputStream()
                            val buffer = ByteArray(16 * 1024)
                            while (true) {
                                checkActive()
                                val count = it.read(buffer)
                                if (count < 0) break
                                require(bytes.size().toLong() + count <= MAX_CUSTOM_AUX_BYTES) { "辅助码表超过 8 MiB" }
                                bytes.write(buffer, 0, count)
                            }
                            checkActive()
                            return bytes.toByteArray()
                        }
                    }
                }
            } finally { connection.disconnect() }
        }
    } catch (error: IOException) {
        // A signed URL may be included in transport exceptions; do not echo it into a Toast.
        throw IOException("辅助码表网络读取失败，请检查链接或网络", error)
    }
    throw IllegalArgumentException("CSV链接重定向次数过多")
}

/** Actual payload, not MIME or a .csv URL suffix, decides whether a remote table can replace user data. */
internal fun importCustomAuxiliaryCsvFromUrl(context: Context, value: String, checkActive: () -> Unit = {}): Int {
    val bytes = downloadCustomAuxiliaryCsvBytes(value, checkActive)
    checkActive()
    return bytes.inputStream().use { CustomAuxTableStore(context).replaceCsv("network.csv", it, checkActive) }
}

/** Import consumes the current SAF read grant; the external document is never changed or retained. */
internal fun importCustomAuxiliaryCsv(context: Context, uri: Uri, checkActive: () -> Unit = {}): Int {
    val resolver = context.contentResolver
    checkActive()
    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    } ?: throw IllegalArgumentException("无法识别 CSV 文件名")
    requireAuxiliaryCsvName(name)
    checkActive()
    return resolver.openInputStream(uri)?.use { CustomAuxTableStore(context).replaceCsv(name, it, checkActive) }
        ?: throw IllegalArgumentException("无法读取辅助码表")
}
