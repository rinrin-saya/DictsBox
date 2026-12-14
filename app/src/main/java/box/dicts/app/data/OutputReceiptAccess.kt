package box.dicts.app.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.zip.ZipInputStream

internal data class OutputDigest(val sizeBytes: Long, val sha256: String)
internal class ExternalOutputUnavailable(val receipt: ExternalOutputReceipt, cause: Throwable) :
    IOException("导出成品不可读取或内容已变化：" + receipt.displayName, cause)

internal object OutputReceiptAccess {
    private const val BUFFER = 64 * 1024

    fun digestFile(file: File): OutputDigest = copyFile(file)

    fun copyFile(file: File, out: OutputStream? = null, checkActive: () -> Unit = {}): OutputDigest {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) throw IOException("内部结果不可读")
        return ManagedOutputStreamCodec.openInput(file).use { transfer(it, out, checkActive, null) }
    }

    fun persistReadGrant(context: Context, uri: Uri): String? = runCatching {
        val resolver = context.contentResolver
        fun persisted() = resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        if (!persisted()) resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (persisted()) uri.toString() else null
    }.getOrNull()

    fun hasStableReadAccess(context: Context, receipt: ExternalOutputReceipt): Boolean {
        if (!receipt.isValid()) return false
        receipt.localPath?.let {
            val file = File(it)
            return Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.canRead()
        }
        val uri = Uri.parse(requireNotNull(receipt.uri))
        // No grant is needed for the row this app inserted into MediaStore.Downloads.
        if (uri.authority == "media" && receipt.grantUri == null) return true
        val grant = receipt.grantUri?.let(Uri::parse) ?: return false
        return runCatching {
            val covers = grant == uri || (grant.authority == uri.authority &&
                DocumentsContract.isTreeUri(grant) && DocumentsContract.isTreeUri(uri) &&
                DocumentsContract.getTreeDocumentId(grant) == DocumentsContract.getTreeDocumentId(uri))
            covers && context.contentResolver.persistedUriPermissions.any { it.uri == grant && it.isReadPermission }
        }.getOrDefault(false)
    }

    fun sameDocument(left: Uri, right: Uri): Boolean = left == right ||
        (left.authority == right.authority && runCatching {
            DocumentsContract.getDocumentId(left) == DocumentsContract.getDocumentId(right)
        }.getOrDefault(false))

    fun copyVerified(
        context: Context, receipt: ExternalOutputReceipt, out: OutputStream?, checkActive: () -> Unit = {},
    ): OutputDigest = copyVerifiedStream(receipt, out, checkActive) {
        val path = receipt.localPath
        if (path == null) {
            context.contentResolver.openInputStream(Uri.parse(requireNotNull(receipt.uri)))
                ?: throw IOException("导出文件不可读")
        } else {
            val file = File(path)
            if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) throw IOException("导出文件不可读")
            file.inputStream()
        }
    }

    fun copyVerifiedStream(
        receipt: ExternalOutputReceipt, out: OutputStream?, checkActive: () -> Unit = {}, open: () -> InputStream,
    ): OutputDigest {
        if (!receipt.isValid()) throw IOException("导出引用无效")
        val input = readExternal(receipt) {
            val source = open()
            receipt.archiveEntry?.let { openEntry(source, it, checkActive) } ?: source
        }
        return input.use {
            val actual = transfer(it, out, checkActive, receipt)
            if (actual.sizeBytes != receipt.sizeBytes || actual.sha256 != receipt.sha256) {
                throw ExternalOutputUnavailable(receipt, IOException("导出文件内容已修改"))
            }
            actual
        }
    }

    private fun openEntry(source: InputStream, name: String, checkActive: () -> Unit): InputStream {
        val zip = ZipInputStream(source.buffered(BUFFER), Charsets.UTF_8)
        try {
            val buffer = ByteArray(BUFFER)
            while (true) {
                checkActive()
                val entry = zip.nextEntry ?: throw IOException("ZIP 条目缺失")
                if (!entry.isDirectory && entry.name == name) return zip
                while (zip.read(buffer) >= 0) checkActive()
                zip.closeEntry()
            }
        } catch (error: Throwable) {
            runCatching { zip.close() }
            throw error
        }
    }

    private inline fun <T> readExternal(receipt: ExternalOutputReceipt, read: () -> T): T = try {
        read()
    } catch (e: IOException) {
        throw ExternalOutputUnavailable(receipt, e)
    } catch (e: SecurityException) {
        throw ExternalOutputUnavailable(receipt, e)
    }

    private fun transfer(
        input: InputStream, out: OutputStream?, checkActive: () -> Unit, receipt: ExternalOutputReceipt?,
    ): OutputDigest {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER)
        var size = 0L
        while (true) {
            checkActive()
            val read = if (receipt == null) input.read(buffer) else readExternal(receipt) { input.read(buffer) }
            if (read < 0) break
            if (read == 0) continue
            if (receipt != null && read.toLong() > receipt.sizeBytes - size) {
                throw ExternalOutputUnavailable(receipt, IOException("导出文件大小已变化"))
            }
            size += read
            digest.update(buffer, 0, read)
            // Do not present a missing source dialog for a destination write error.
            out?.write(buffer, 0, read)
        }
        val hex = buildString(64) {
            for (byte in digest.digest()) {
                append("0123456789abcdef"[(byte.toInt() ushr 4) and 15])
                append("0123456789abcdef"[byte.toInt() and 15])
            }
        }
        return OutputDigest(size, hex)
    }

    fun fileMatches(file: File, receipt: ExternalOutputReceipt): Boolean = runCatching {
        if (!ManagedOutputStreamCodec.isGzip(file) && file.length() != receipt.sizeBytes) return@runCatching false
        val actual = digestFile(file)
        actual.sizeBytes == receipt.sizeBytes && actual.sha256 == receipt.sha256
    }.getOrDefault(false)

    fun isManagedOutput(directory: File, output: ProcessOutput): Boolean = runCatching {
        val identity = parseOutputIdentity(output.outputId) ?: return@runCatching false
        if (!Files.isRegularFile(output.file.toPath(), NOFOLLOW_LINKS) || Files.isSymbolicLink(directory.toPath()) ||
            output.file.canonicalFile.parentFile != directory.canonicalFile) return@runCatching false
        val base = "${identity.ownerFileId}-${identity.outputIndex}"
        val name = output.file.name
        if (output.revision == 0L) {
            name == "$base.bin" || (name.startsWith("$base-v0-") &&
                name.removePrefix("$base-v0-").matches(Regex("[A-Za-z0-9-]+\\.bin")))
        } else output.revision > 0L && name.startsWith("$base-v${output.revision}-") && name.endsWith(".bin")
    }.getOrDefault(false)

    /** Call only after the matching receipt has been persisted. */
    fun removeVerifiedDuplicate(directory: File, output: ProcessOutput, verifyExternal: (ExternalOutputReceipt) -> Boolean): Boolean = runCatching {
        if (Files.notExists(output.file.toPath(), NOFOLLOW_LINKS)) return@runCatching true
        val receipt = output.receipt?.takeIf { it.matches(output.outputId, output.revision) } ?: return@runCatching false
        if (receipt.localPath?.let { File(it).canonicalFile == output.file.canonicalFile } == true) return@runCatching false
        isManagedOutput(directory, output) && fileMatches(output.file, receipt) && verifyExternal(receipt) &&
            Files.deleteIfExists(output.file.toPath())
    }.getOrDefault(false)
}
