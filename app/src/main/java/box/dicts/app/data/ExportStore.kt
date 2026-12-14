package box.dicts.app.data

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.annotation.RequiresApi
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class ExportWriteResult(
    val fileName: String,
    val locationLabel: String,
    val cleanupWarning: String? = null,
    val failedFiles: List<String> = emptyList(),
    val receipts: List<ExternalOutputReceipt> = emptyList(),
    val unavailableOutput: ExternalOutputReceipt? = null,
)

class ExportStore(private val context: Context) {
    private val resolver: ContentResolver
        get() = context.contentResolver

    fun canWriteDefaultDownload(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    fun canWriteSourcePaths(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
        Environment.isExternalStorageManager()

    fun directoryName(uri: Uri): String? {
        val displayName = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0 && !cursor.isNull(index)) cursor.getString(index) else null
                } else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
        val documentId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        if (!documentId.isNullOrBlank() && documentId.contains(':')) {
            val volume = documentId.substringBefore(':')
            val path = documentId.substringAfter(':')
            if (path.isNotBlank()) {
                return (if (volume == "primary") path else volume + "/" + path)
            }
        }
        return displayName
    }

    private fun activeProtectedReceipts(
        payload: ExportPayload,
        protectedReceipts: List<ExternalOutputReceipt>,
    ): List<ExternalOutputReceipt> {
        if (protectedReceipts.isEmpty()) return emptyList()
        return protectedReceipts.filter { receipt ->
            receipt.isValid() && payload.entries.none { entry ->
                if (entry.outputId != receipt.outputId) return@none false
                if (entry.lineOverrides.isEmpty()) return@none true

                // A patched export may replace its receipt only while the unpatched base is
                // independently available; otherwise that receipt is still the sole source.
                val localBase = entry.file.takeIf { it.isFile } ?: return@none false
                val sameFile = receipt.localPath?.let { path ->
                    runCatching { File(path).canonicalFile == localBase.canonicalFile }.getOrDefault(true)
                } ?: false
                // Under `none`, a separate local base removes this receipt from the protected set.
                !sameFile
            }
        }
    }

    fun save(
        payload: ExportPayload,
        directoryUri: String?,
        directoryName: String,
        conflictMode: ExportConflictMode,
        destinationDocumentId: String? = null,
        protectedReceipts: List<ExternalOutputReceipt> = emptyList(),
        checkActive: () -> Unit = {},
    ): ExportWriteResult {
        checkActive()
        val name = ExportNaming.safeName(payload.name)
        val safePayload = if (name == payload.name) payload else payload.copy(name = name)
        return if (!safePayload.asZip) {
            saveAsFiles(safePayload, directoryUri, directoryName, conflictMode, destinationDocumentId, protectedReceipts, checkActive)
        } else if (directoryUri != null) {
            saveToTree(Uri.parse(directoryUri), safePayload, directoryName, conflictMode, destinationDocumentId, protectedReceipts, checkActive)
        } else {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                error("当前系统需要选择保存位置")
            }
            saveToDownloads(safePayload, conflictMode, protectedReceipts, checkActive)
        }
    }

    fun saveToSourceDirectory(
        payload: ExportPayload,
        directoryPath: String,
        conflictMode: ExportConflictMode,
        protectedReceipts: List<ExternalOutputReceipt> = emptyList(),
        checkActive: () -> Unit = {},
    ): ExportWriteResult {
        checkActive()
        require(payload.entries.size == 1) { "原路径导出必须逐个写入文件" }
        if (!canWriteSourcePaths()) throw SecurityException("需要开启所有文件访问权限")
        val directory = resolveSharedStorageDirectory(directoryPath)
        val listed = directory.listFiles() ?: error("无法读取原文件夹")
        val existingNames = listed.map { it.name }.toMutableSet()
        val directories = listed.filter { it.isDirectory }.map { it.name }.toSet()
        val activeProtected = activeProtectedReceipts(payload, protectedReceipts)
        val protectedNames = activeProtected.mapNotNullTo(linkedSetOf()) { receipt ->
            val path = receipt.localPath ?: return@mapNotNullTo null
            val file = runCatching { File(path).canonicalFile }.getOrNull() ?: return@mapNotNullTo null
            if (file.parentFile == directory) file.name else null
        }
        val safeName = ExportNaming.safeName(payload.name)
        val finalName = selectExportTargetName(
            requestedName = safeName,
            conflictMode = conflictMode,
            existingNames = existingNames,
            directoryNames = directories,
            protectedNames = protectedNames.takeUnless { conflictMode == ExportConflictMode.OVERWRITE }.orEmpty(),
        )
        val temporary = createTemporaryFile(directory, safeName, existingNames + protectedNames)
        var backup: File? = null
        var newFileSaved = false
        try {
            FileOutputStream(temporary).use { output ->
                writePayload(payload.copy(name = safeName), output, checkActive)
                output.flush()
                output.fd.sync()
            }

            checkActive()
            val target = File(directory, finalName)
            if (conflictMode == ExportConflictMode.OVERWRITE && target.exists()) {
                backup = moveToUniqueBackup(target, directory, existingNames + protectedNames + temporary.name)
            }
            checkActive()
            java.nio.file.Files.move(temporary.toPath(), target.toPath())
            newFileSaved = true
            val backupWarning = backup?.let {
                if (it.delete()) null else "新文件已保存；旧同名文件清理失败，旧副本仍保留：" + it.name
            }
            val warning = backupWarning
            return attachReceipts(
                ExportWriteResult(finalName, directory.path, warning), payload,
                localPath = target.canonicalPath, checkActive = checkActive,
            )
        } catch (error: Throwable) {
            runCatching { java.nio.file.Files.deleteIfExists(temporary.toPath()) }
            val old = backup
            if (old != null && !newFileSaved) {
                val target = File(directory, finalName)
                if (!target.exists()) runCatching { java.nio.file.Files.move(old.toPath(), target.toPath()) }
            }
            throw error
        }
    }

    private fun resolveSharedStorageDirectory(path: String): File {
        val requested = File(path).canonicalFile
        val roots = sharedStorageRoots()
        val root = roots.firstOrNull { requested.path == it.path || requested.path.startsWith(it.path + File.separator) }
            ?: error("原路径不在可访问的共享存储中")
        val relative = requested.relativeTo(root).invariantSeparatorsPath
        if (relative == "Android" || relative.startsWith("Android/")) {
            throw SecurityException("Android 系统目录受系统限制，无法写入")
        }
        if (!requested.isDirectory) error("原文件夹已不存在或无法访问")
        if (!requested.canWrite()) throw SecurityException("无法写入原文件夹")
        return requested
    }

    private fun sharedStorageRoots(): List<File> {
        val roots = mutableListOf<File>()
        runCatching { Environment.getExternalStorageDirectory().canonicalFile }.getOrNull()?.let(roots::add)
        context.getExternalFilesDirs(null).filterNotNull().forEach { appFiles ->
            var root: File? = runCatching { appFiles.canonicalFile }.getOrNull()
            repeat(4) { root = root?.parentFile }
            root?.takeIf { it.isDirectory }?.let { candidate ->
                if (roots.none { it.path == candidate.path }) roots.add(candidate)
            }
        }
        return roots
    }

    private fun createTemporaryFile(directory: File, name: String, existing: Set<String>): File {
        while (true) {
            val candidate = File(directory, temporaryName(name, existing))
            if (candidate.createNewFile()) return candidate
        }
    }

    private fun moveToUniqueBackup(source: File, directory: File, occupied: Collection<String>): File {
        while (true) {
            val candidate = File(directory, temporaryName(source.name + ".backup", occupied))
            try {
                java.nio.file.Files.move(source.toPath(), candidate.toPath())
                return candidate
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                // Retry with a fresh random backup name if another writer collided.
            }
        }
    }

    fun writeToUri(
        payload: ExportPayload,
        uri: Uri,
        protectedReceipts: List<ExternalOutputReceipt>,
        checkActive: () -> Unit = {},
    ): ExportWriteResult {
        checkActive()
        require(payload.asZip)
        // ACTION_CREATE_DOCUMENT usually returns a new destination; providers may return an existing document.
        val referencedReceipts = (protectedReceipts + payload.entries.mapNotNull { it.receipt }).distinct()
        val referencedTarget = referencedReceipts.any { receipt ->
            receipt.uri?.let { OutputReceiptAccess.sameDocument(uri, Uri.parse(it)) } == true
        }
        val sourceAliasesTarget = payload.entries.any { entry ->
            !entry.file.isFile && entry.receipt?.uri?.let { OutputReceiptAccess.sameDocument(uri, Uri.parse(it)) } == true
        }
        var originalBackup: File? = null
        var stagedPayload: File? = null
        var destinationExisted = false
        var outputMayHaveChanged = false
        try {
            val originalInput = runCatching { resolver.openInputStream(uri) }.getOrNull()
            if (originalInput != null) {
                destinationExisted = true
                // Retain readable existing bytes so a failed explicit overwrite can roll back.
                originalInput.use { input ->
                    val backupFile = File.createTempFile("dict-export-", ".tmp", context.cacheDir)
                    originalBackup = backupFile
                    FileOutputStream(backupFile).use { fileOutput ->
                        val output = SpaceCheckingOutputStream(fileOutput, context.cacheDir)
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            checkActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                        output.flush()
                        fileOutput.fd.sync()
                    }
                }
            } else if (referencedTarget) {
                throw IOException("无法读取待覆盖文件，未开始覆盖")
            }
            if (sourceAliasesTarget) {
                // Read and verify the source fully before truncating the same provider document.
                val payloadFile = File.createTempFile("dict-export-", ".tmp", context.cacheDir)
                stagedPayload = payloadFile
                FileOutputStream(payloadFile).use { output ->
                    writePayload(payload, SpaceCheckingOutputStream(output, context.cacheDir), checkActive)
                    output.flush()
                    output.fd.sync()
                }
            }
            checkActive()
            outputMayHaveChanged = true
            resolver.openOutputStream(uri, "wt")?.use { out ->
                val staged = stagedPayload
                if (staged == null) {
                    writePayload(payload, out, checkActive)
                } else {
                    FileInputStream(staged).use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            checkActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            out.write(buffer, 0, count)
                        }
                    }
                }
                out.flush()
            } ?: error("无法打开保存位置")
            checkActive()
            return attachReceipts(
                ExportWriteResult(ExportNaming.safeName(payload.name), "已选文件"), payload,
                uri = uri, grantUri = OutputReceiptAccess.persistReadGrant(context, uri), checkActive = checkActive,
            )
        } catch (error: Throwable) {
            val backup = originalBackup
            if (backup != null && outputMayHaveChanged) {
                val restoreFailure = runCatching {
                    resolver.openOutputStream(uri, "wt")?.use { out ->
                        FileInputStream(backup).use { input ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                out.write(buffer, 0, count)
                            }
                        }
                        out.flush()
                    } ?: error("无法打开待恢复文件")
                }.exceptionOrNull()
                if (restoreFailure != null) {
                    throw IOException("覆盖失败，且原文件恢复失败", error).also { it.addSuppressed(restoreFailure) }
                }
            } else if (backup == null && !destinationExisted && !referencedTarget) {
                // CreateDocument produces a new destination; remove an incomplete file on failure.
                runCatching { DocumentsContract.deleteDocument(resolver, uri) }
            }
            throw error
        } finally {
            runCatching { stagedPayload?.delete() }
            runCatching { originalBackup?.delete() }
        }
    }

    private fun attachReceipts(
        base: ExportWriteResult, payload: ExportPayload, uri: Uri? = null, localPath: String? = null, grantUri: String? = null,
        checkActive: () -> Unit = {},
    ): ExportWriteResult {
        val receipts = mutableListOf<ExternalOutputReceipt>()
        val unverified = mutableListOf<String>()
        for (entry in payload.entries) {
            checkActive()
            val id = entry.outputId ?: continue
            if (entry.lineOverrides.isNotEmpty()) {
                // Keep the unpatched base output or base receipt intact so future reading edits
                // can continue overlaying on top of the original base without re-cloning 50 MiB+.
                continue
            }
            try {
                val expected = if (entry.file.exists()) OutputReceiptAccess.copyFile(entry.file, checkActive = checkActive) else {
                    val prior = entry.receipt?.takeIf { it.matches(id, entry.revision) } ?: throw IOException("处理结果不存在")
                    // The write already verified the referenced source against this digest.
                    OutputDigest(prior.sizeBytes, prior.sha256)
                }
                val receipt = ExternalOutputReceipt(
                    outputId = id, revision = entry.revision, uri = uri?.toString(), localPath = localPath,
                    archiveEntry = entry.name.takeIf { payload.asZip && payload.entries.size > 1 },
                    grantUri = grantUri, displayName = base.fileName, sizeBytes = expected.sizeBytes, sha256 = expected.sha256,
                )
                if (!OutputReceiptAccess.hasStableReadAccess(context, receipt)) throw IOException("无法保留读取权限")
                OutputReceiptAccess.copyVerified(context, receipt, null, checkActive)
                receipts += receipt
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                unverified += entry.name
            }
        }
        val warning = unverified.takeIf { it.isNotEmpty() }?.distinct()?.joinToString(
            prefix = "以下文件无法确认可长期读取，保留原结果来源：", separator = "、",
        )
        return base.copy(
            cleanupWarning = listOfNotNull(base.cleanupWarning, warning).joinToString("；").ifBlank { null }, receipts = receipts,
        )
    }

    /**
     * Streams the payload into [output]. Multiple outputs are packed as a ZIP on the fly so the
     * caller never has to build a potentially huge archive on the UI thread.
     */
    fun writePayload(payload: ExportPayload, output: OutputStream, checkActive: () -> Unit = {}) {
        checkActive()
        if (!payload.asZip) error("普通文件导出需要选择保存目录")
        if (payload.entries.size == 1) {
            writeEntry(payload.entries[0], output, checkActive)
            return
        }
        // ZipOutputStream 默认会关闭底层流；导出调用方还需要继续 flush/close，包装成不关闭底层流。
        val nonClosing = object : OutputStream() {
            override fun write(b: Int) = output.write(b)

            override fun write(b: ByteArray, off: Int, len: Int) = output.write(b, off, len)

            override fun flush() = output.flush()

            override fun close() {
                flush()
            }
        }
        val zip = ZipOutputStream(nonClosing, Charsets.UTF_8)
        try {
            for (entry in payload.entries) {
                checkActive()
                zip.putNextEntry(ZipEntry(entry.name))
                writeEntry(entry, zip, checkActive)
                zip.closeEntry()
            }
            zip.finish()
        } finally {
            runCatching { zip.close() }
        }
    }

    private fun writeEntry(entry: ExportEntry, output: OutputStream, checkActive: () -> Unit) {
        checkActive()
        if (entry.lineOverrides.isNotEmpty()) {
            if (entry.file.exists()) {
                ManagedOutputStreamCodec.openInput(entry.file).use { input ->
                    OutputLinePatcher.streamWithOverrides(input, output, entry.lineOverrides, checkActive)
                }
            } else {
                val receipt = entry.receipt?.takeIf { entry.outputId != null && it.matches(entry.outputId, entry.revision) }
                    ?: throw IOException("处理结果不存在，请重新选择要导出的词库")
                val stagedBase = File.createTempFile("dict-export-", ".tmp", context.cacheDir)
                try {
                    FileOutputStream(stagedBase).use { tempOut ->
                        OutputReceiptAccess.copyVerified(context, receipt, SpaceCheckingOutputStream(tempOut, context.cacheDir), checkActive)
                    }
                    FileInputStream(stagedBase).use { input ->
                        OutputLinePatcher.streamWithOverrides(input, output, entry.lineOverrides, checkActive)
                    }
                } finally {
                    runCatching { stagedBase.delete() }
                }
            }
            return
        }
        if (entry.file.exists()) {
            OutputReceiptAccess.copyFile(entry.file, output, checkActive)
        } else {
            val receipt = entry.receipt?.takeIf { entry.outputId != null && it.matches(entry.outputId, entry.revision) }
                ?: throw IOException("处理结果不存在，请重新选择要导出的词库")
            OutputReceiptAccess.copyVerified(context, receipt, output, checkActive)
        }
    }

    private fun saveAsFiles(
        payload: ExportPayload, directoryUri: String?, directoryName: String, conflictMode: ExportConflictMode,
        destinationDocumentId: String?,
        protectedReceipts: List<ExternalOutputReceipt>,
        checkActive: () -> Unit,
    ): ExportWriteResult {
        val results = mutableListOf<ExportWriteResult>()
        val failed = mutableListOf<String>()
        var unavailable: ExternalOutputUnavailable? = null
        val accumulatedReceipts = protectedReceipts.toMutableList()
        for (entry in payload.entries) {
            checkActive()
            try {
                val singleResult = save(
                    payload.copy(name = entry.name, entries = listOf(entry), fileId = null, asZip = true),
                    directoryUri, directoryName, conflictMode, destinationDocumentId, accumulatedReceipts, checkActive,
                )
                results += singleResult
                accumulatedReceipts += singleResult.receipts
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (unavailable == null && error is ExternalOutputUnavailable) unavailable = error
                failed += entry.name
            }
        }
        if (results.isEmpty()) throw (unavailable ?: IOException("没有词库成功导出：" + failed.joinToString("、")))
        val warnings = results.mapNotNull { it.cleanupWarning }.toMutableList()
        if (failed.isNotEmpty()) warnings += "部分文件未导出：" + failed.joinToString("、")
        return ExportWriteResult(
            fileName = if (failed.isEmpty()) "${results.size} 个文件" else "${results.size} 个文件已导出",
            locationLabel = results.first().locationLabel,
            cleanupWarning = warnings.takeIf { it.isNotEmpty() }?.joinToString("；"),
            failedFiles = failed, receipts = results.flatMap { it.receipts }, unavailableOutput = unavailable?.receipt,
        )
    }

    private fun saveToTree(
        treeUri: Uri,
        payload: ExportPayload,
        directoryName: String,
        conflictMode: ExportConflictMode,
        destinationDocumentId: String?,
        protectedReceipts: List<ExternalOutputReceipt>,
        checkActive: () -> Unit,
    ): ExportWriteResult {
        checkActive()
        val treeDocumentId = DocumentsContract.getTreeDocumentId(treeUri)
        val parentDocumentId = destinationDocumentId ?: treeDocumentId
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocumentId)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocumentId)
        val existing = linkedMapOf<String, String>()
        val directories = linkedSetOf<String>()
        resolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            ),
            null,
            null,
            null,
        )?.use { cursor ->
            val idIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext()) {
                if (idIndex < 0 || nameIndex < 0) continue
                val id = cursor.getString(idIndex)
                val name = cursor.getString(nameIndex)
                val mime = if (mimeIndex >= 0) cursor.getString(mimeIndex) else null
                // 目录不是覆盖对象；只在自动编号时避开同名目录，避免创建文件失败。
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    if (!name.isNullOrBlank()) directories.add(name)
                    continue
                }
                if (!id.isNullOrBlank() && !name.isNullOrBlank()) existing[name] = id
            }
        }

        val activeProtected = activeProtectedReceipts(payload, protectedReceipts)
        val protectedNames = existing.mapNotNullTo(linkedSetOf()) { (name, docId) ->
            val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            val isProtected = activeProtected.any { receipt ->
                receipt.uri?.let { old -> OutputReceiptAccess.sameDocument(childUri, Uri.parse(old)) } == true
            }
            if (isProtected) name else null
        }
        val finalName = selectExportTargetName(
            requestedName = payload.name,
            conflictMode = conflictMode,
            existingNames = existing.keys,
            directoryNames = directories,
            protectedNames = protectedNames.takeUnless { conflictMode == ExportConflictMode.OVERWRITE }.orEmpty(),
        )
        val tempName = temporaryName(payload.name, existing.keys + directories + protectedNames)
        val tempUri = DocumentsContract.createDocument(
            resolver,
            parentUri,
            ExportNaming.mimeFor(finalName),
            tempName,
        ) ?: error("无法在所选目录创建临时文件")
        var tempExists = true
        var backupUri: Uri? = null
        var finalCreated = false
        try {
            checkActive()
            resolver.openOutputStream(tempUri, "w")?.use { out ->
                writePayload(payload, out, checkActive)
                out.flush()
            } ?: error("无法写入所选目录")

            checkActive()
            val oldDocumentId = if (conflictMode == ExportConflictMode.OVERWRITE) existing[finalName] else null
            if (oldDocumentId != null) {
                val oldUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, oldDocumentId)
                val backupName = temporaryName(payload.name + ".backup", existing.keys + directories + protectedNames + tempName)
                backupUri = DocumentsContract.renameDocument(resolver, oldUri, backupName)
                    ?: error("当前文件提供方不支持安全覆盖，请改用“不覆盖，自动加序号”")
            }

            checkActive()
            val publishedUri = DocumentsContract.renameDocument(resolver, tempUri, finalName)
                ?: error("无法在所选目录创建文件")
            finalCreated = true
            tempExists = false
            val backupWarning = backupUri?.let { backup ->
                val removed = runCatching { DocumentsContract.deleteDocument(resolver, backup) }.getOrDefault(false)
                if (removed) null else "新文件已保存；旧同名文件清理失败，旧副本以备份名保留：" + (backup.lastPathSegment ?: backup.toString())
            }
            backupUri = null
            val cleanupWarning = backupWarning

            val receiptUri = runCatching {
                DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getDocumentId(publishedUri))
            }.getOrDefault(publishedUri)
            return attachReceipts(ExportWriteResult(finalName, directoryName.ifBlank { "已选目录" }, cleanupWarning),
                payload, uri = receiptUri, grantUri = treeUri.toString(), checkActive = checkActive)
        } catch (t: Throwable) {
            if (tempExists) runCatching { DocumentsContract.deleteDocument(resolver, tempUri) }
            val backup = backupUri
            if (backup != null && !finalCreated) {
                runCatching { DocumentsContract.renameDocument(resolver, backup, finalName) }
            }
            throw t
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun saveToDownloads(
        payload: ExportPayload,
        conflictMode: ExportConflictMode,
        protectedReceipts: List<ExternalOutputReceipt>,
        checkActive: () -> Unit,
    ): ExportWriteResult {
        checkActive()
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val exactPath = Environment.DIRECTORY_DOWNLOADS + "/"
        val existing = linkedMapOf<String, MutableList<Uri>>()
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
        )
        resolver.query(collection, projection, null, null, null)?.use { cursor ->
            val idIndex = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
            val nameIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val pathIndex = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            while (cursor.moveToNext()) {
                if (idIndex < 0 || nameIndex < 0) continue
                val path = if (pathIndex >= 0) cursor.getString(pathIndex).orEmpty() else ""
                // 只看 Download 根目录，子目录里的同名文件不参与覆盖/编号。
                if (!path.trimEnd('/').equals(Environment.DIRECTORY_DOWNLOADS, ignoreCase = true)) continue
                val name = cursor.getString(nameIndex) ?: continue
                val id = cursor.getLong(idIndex)
                existing.getOrPut(name) { mutableListOf() }.add(Uri.withAppendedPath(collection, id.toString()))
            }
        }

        val activeProtected = activeProtectedReceipts(payload, protectedReceipts)
        val protectedNames = existing.mapNotNullTo(linkedSetOf()) { (name, uris) ->
            val isProtected = uris.any { candidateUri ->
                activeProtected.any { receipt ->
                    receipt.uri?.let { old -> OutputReceiptAccess.sameDocument(candidateUri, Uri.parse(old)) } == true
                }
            }
            if (isProtected) name else null
        }
        val finalName = selectExportTargetName(
            requestedName = payload.name,
            conflictMode = conflictMode,
            existingNames = existing.keys,
            protectedNames = protectedNames.takeUnless { conflictMode == ExportConflictMode.OVERWRITE }.orEmpty(),
        )
        val tempName = temporaryName(payload.name, existing.keys + protectedNames)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, tempName)
            put(MediaStore.MediaColumns.MIME_TYPE, ExportNaming.mimeFor(finalName))
            put(MediaStore.MediaColumns.RELATIVE_PATH, exactPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: error("无法创建下载文件")
        var newFileSaved = false
        val backups = mutableListOf<DownloadBackup>()
        try {
            checkActive()
            resolver.openOutputStream(uri, "w")?.use { out ->
                writePayload(payload, out, checkActive)
                out.flush()
            } ?: error("无法写入下载目录")

            checkActive()
            val occupiedBackupNames = (existing.keys + protectedNames + tempName).toMutableSet()
            if (conflictMode == ExportConflictMode.OVERWRITE) {
                for (old in existing[finalName].orEmpty()) {
                    val backupName = temporaryName(payload.name, occupiedBackupNames)
                    occupiedBackupNames.add(backupName)
                    backups += DownloadBackup(old, finalName, backupName)
                    if (!setDownloadDisplayName(old, backupName)) error("无法确认旧同名文件已安全移开")
                }
            }
            checkActive()
            if (downloadNameExists(finalName)) error("Download 中仍有同名文件，未完成覆盖")
            if (!setDownloadDisplayName(uri, finalName)) error("无法确认新文件使用目标文件名：$finalName")
            if (queryDownloadEntry(uri)?.isPending != 1) error("无法确认新文件仍处于待发布状态")

            resolver.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null)
            val published = queryDownloadEntry(uri)
            if (published == null || published.displayName != finalName ||
                !isDownloadRoot(published.relativePath) || published.isPending != 0
            ) error("无法确认 Download 文件已用目标名称完成保存：$finalName")
            newFileSaved = true

            val failedBackups = backups.filterNot { runCatching { deleteDownloadEntry(it.uri) }.getOrDefault(false) }
            val backupWarning = failedBackups.takeIf { it.isNotEmpty() }?.joinToString(
                prefix = "新文件已保存；旧副本清理失败，备份仍保留：", separator = "、",
            ) { backup -> runCatching { queryDownloadEntry(backup.uri)?.displayName }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: backup.backupName }
            val warning = backupWarning
            return attachReceipts(
                ExportWriteResult(finalName, Environment.DIRECTORY_DOWNLOADS, warning), payload,
                uri = uri, checkActive = checkActive,
            )
        } catch (t: Throwable) {
            if (!newFileSaved) {
                val rollbackProblems = mutableListOf<String>()
                if (!runCatching { deleteDownloadEntry(uri) }.getOrDefault(false)) {
                    val actualName = runCatching { queryDownloadEntry(uri)?.displayName }.getOrNull()
                        ?.takeIf { it.isNotBlank() } ?: tempName
                    rollbackProblems += "新文件 $actualName 未能清理"
                    backups.forEach { rollbackProblems += "旧文件备份仍保留：${it.backupName}" }
                } else {
                    for (backup in backups.asReversed()) {
                        if (!runCatching { setDownloadDisplayName(backup.uri, backup.originalName) }.getOrDefault(false)) {
                            val actualName = runCatching { queryDownloadEntry(backup.uri)?.displayName }.getOrNull()
                                ?.takeIf { it.isNotBlank() } ?: backup.backupName
                            rollbackProblems += "旧文件还原失败，副本仍为：$actualName"
                        }
                    }
                }
                if (rollbackProblems.isNotEmpty()) throw IllegalStateException(
                    (t.message ?: "Download 覆盖失败") + "；回滚未完成：" + rollbackProblems.joinToString("；"), t,
                )
                throw t
            }
            if (t is CancellationException) throw t
            throw IllegalStateException("新文件已保存；后续旧文件清理失败：" + (t.message ?: "未知错误"), t)
        }
    }

    private data class DownloadBackup(val uri: Uri, val originalName: String, val backupName: String)
    private data class DownloadEntry(val displayName: String, val relativePath: String, val isPending: Int)

    private fun queryDownloadEntry(uri: Uri): DownloadEntry? {
        val cursor = resolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.IS_PENDING),
            null, null, null,
        ) ?: error("无法核对 Download 文件状态")
        return cursor.use {
            if (!it.moveToFirst()) return@use null
            val nameIndex = it.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val pathIndex = it.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            val pendingIndex = it.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
            if (nameIndex < 0 || pathIndex < 0 || pendingIndex < 0 || it.isNull(nameIndex)) {
                error("Download 文件状态缺少必要字段")
            }
            DownloadEntry(it.getString(nameIndex), it.getString(pathIndex).orEmpty(), it.getInt(pendingIndex))
        }
    }

    private fun isDownloadRoot(path: String): Boolean =
        path.trimEnd('/').equals(Environment.DIRECTORY_DOWNLOADS, ignoreCase = true)

    private fun setDownloadDisplayName(uri: Uri, name: String): Boolean {
        val before = queryDownloadEntry(uri) ?: return false
        if (!isDownloadRoot(before.relativePath)) return false
        if (before.displayName != name) resolver.update(uri, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        }, null, null)
        val after = queryDownloadEntry(uri) ?: return false
        return after.displayName == name && isDownloadRoot(after.relativePath)
    }

    private fun downloadNameExists(name: String): Boolean {
        val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH)
        return resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val pathIndex = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            if (nameIndex < 0 || pathIndex < 0) return@use true
            while (cursor.moveToNext()) {
                if (!cursor.isNull(nameIndex) && isDownloadRoot(cursor.getString(pathIndex).orEmpty()) &&
                    cursor.getString(nameIndex).equals(name, ignoreCase = true)) return@use true
            }
            false
        } ?: error("无法核对 Download 中的目标文件名")
    }

    private fun deleteDownloadEntry(uri: Uri): Boolean {
        runCatching { resolver.delete(uri, null, null) }
        return queryDownloadEntry(uri) == null
    }

    private fun temporaryName(name: String, existing: Collection<String>): String {
        val extension = name.substringAfterLast('.', "")
        val suffix = if (extension.isBlank()) "" else "." + extension
        while (true) {
            val candidate = "dict-tmp-" + UUID.randomUUID().toString().take(8) + suffix
            if (candidate !in existing) return candidate
        }
    }
}
