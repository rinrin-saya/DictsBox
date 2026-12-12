package box.dicts.app.data

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

/** Large disposable processing artifacts, separate from resumable inputs and user settings. */
internal class ProcessingArtifactCache(context: Context) {
    val directory = File(context.cacheDir, "kirakira-session")
    val outputs = File(directory, "outputs")
    val details = File(directory, "details")
    val legacyDirectory = File(context.noBackupFilesDir, "kirakira-session")
    val legacyOutputs = File(legacyDirectory, "outputs")
    val legacyDetails = File(legacyDirectory, "details")


    /** Fresh native/temporary results are disposable cache artifacts, never durable session data. */
    fun createOutput(extension: String): File {
        require(extension.matches(Regex("\\.[A-Za-z0-9]+"))) { "处理缓存扩展名无效" }
        check(directory.isDirectory || directory.mkdirs()) { "无法创建处理缓存目录" }
        return File.createTempFile("dict-out-", extension, directory)
    }

    /** Creates engine-owned detail files in the clearable cache partition. */
    fun detailDirectory(): File {
        check(details.isDirectory || details.mkdirs()) { "无法创建多音字缓存目录" }
        return details
    }

    /** The source remains authoritative until the caller commits artifactStorage=cache-v1. */
    fun copyLegacy(source: File, detail: Boolean): File {
        val sourceRoot = if (detail) legacyDetails else legacyOutputs
        val targetRoot = if (detail) details else outputs
        val target = File(targetRoot, source.name)
        require(!Files.isSymbolicLink(legacyDirectory.toPath()) && !Files.isSymbolicLink(directory.toPath()))
        require(source.parentFile.absoluteFile == sourceRoot.absoluteFile) { "旧处理文件不在所属目录" }
        require(!Files.isSymbolicLink(sourceRoot.toPath()) && !Files.isSymbolicLink(targetRoot.toPath()))
        require(!Files.isSymbolicLink(source.toPath()) && !Files.isSymbolicLink(target.toPath()))
        if (!source.exists()) return target
        require(Files.isRegularFile(source.toPath(), NOFOLLOW_LINKS)) { "旧处理文件类型无效" }
        check(targetRoot.isDirectory || targetRoot.mkdirs()) { "无法创建处理缓存目录" }
        if (target.exists()) {
            require(Files.isRegularFile(target.toPath(), NOFOLLOW_LINKS))
            check(OutputReceiptAccess.digestFile(source) == OutputReceiptAccess.digestFile(target)) { "旧处理缓存迁移冲突，原文件已保留" }
            return target
        }
        val temporary = File(targetRoot, source.name + ".migrate-" + UUID.randomUUID() + ".tmp")
        try {
            FileOutputStream(temporary).use { out ->
                OutputReceiptAccess.copyFile(source, SpaceCheckingOutputStream(out, targetRoot))
                out.fd.sync()
            }
            check(OutputReceiptAccess.digestFile(source) == OutputReceiptAccess.digestFile(temporary)) { "处理缓存迁移校验失败" }
            Files.move(temporary.toPath(), target.toPath())
            return target
        } catch (error: Exception) {
            throw IOException("处理缓存迁移失败，旧记录与文件已保留：" + (error.message ?: "存储错误"), error)
        } finally {
            Files.deleteIfExists(temporary.toPath())
        }
    }
}
