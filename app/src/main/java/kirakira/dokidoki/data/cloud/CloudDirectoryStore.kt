package kirakira.dokidoki.data.cloud

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale
import org.json.JSONObject

/** Explicit SAF tree grants only. This layer never feeds files into the dictionary processor. */
internal class CloudDirectoryStore(private val resolver: ContentResolver) {
    private data class Document(val uri: Uri, val directory: Boolean)
    data class Stamp(val bytes: Long, val sha256: String)
    data class InstallPlan(
        val tree: Uri,
        val files: Map<String, File>,
        val expected: Map<String, Stamp?>,
        val added: List<String>,
        val overwritten: List<String>,
        val unchanged: Int,
        val protected: List<String>,
        val protectCustom: Boolean = true,
    )

    private fun root(tree: Uri): Uri {
        if (tree.scheme != "content" || !DocumentsContract.isTreeUri(tree)) throw CloudException("请选择系统授权的文件夹")
        return DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    }

    private fun children(tree: Uri, parent: Uri): Map<String, Document> {
        val result = linkedMapOf<String, Document>()
        val folded = hashSetOf<String>()
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent))
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE)
        val cursor = resolver.query(uri, columns, null, null, null) ?: throw CloudException("目录无法完整读取，已停止；不会当作文件被删除")
        cursor.use {
            while (it.moveToNext()) {
                if (result.size >= CloudChecks.MAX_FILES) throw CloudException("单个目录文件数超限")
                val name = it.getString(1) ?: throw CloudException("目录返回空文件名")
                SafePackage.safeRelativePath(name)
                if ('/' in name || !folded.add(name.lowercase(Locale.ROOT))) throw CloudException("目录有重复或大小写冲突文件名")
                result[name] = Document(DocumentsContract.buildDocumentUriUsingTree(tree, it.getString(0)),
                    it.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR)
            }
        }
        return result
    }

    private fun inventory(tree: Uri, sourcesOnly: Boolean, check: () -> Unit,
        blacklist: UploadBlacklist = UploadBlacklist.EMPTY): Map<String, Document> {
        val result = linkedMapOf<String, Document>()
        val visited = hashSetOf(DocumentsContract.getDocumentId(root(tree)))
        fun walk(parent: Uri, prefix: String) {
            check()
            for ((name, doc) in children(tree, parent)) {
                check()
                val path = SafePackage.safeRelativePath(prefix + name)
                if (sourcesOnly && (!SnapshotRules.accepts(if (doc.directory) "$path/_" else path) ||
                        blacklist.excludes(path, doc.directory))) continue
                if (result.size >= CloudChecks.MAX_FILES) throw CloudException("目录最多10000个条目，请缩小方案范围")
                if (!visited.add(DocumentsContract.getDocumentId(doc.uri))) throw CloudException("目录包含重复引用或循环")
                result[path] = doc
                if (doc.directory) walk(doc.uri, "$path/")
            }
        }
        walk(root(tree), "")
        return result
    }

    private fun transfer(input: InputStream, output: OutputStream?, limit: Long, check: () -> Unit): Stamp {
        val digest = MessageDigest.getInstance("SHA-256")
        var bytes = 0L
        val buffer = ByteArray(64 * 1024)
        while (true) {
            check()
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            bytes += count
            if (bytes > limit) throw CloudException("文件或快照大小超过限制")
            digest.update(buffer, 0, count)
            output?.write(buffer, 0, count)
        }
        return Stamp(bytes, CloudChecks.hex(digest.digest()))
    }

    private fun stamp(uri: Uri, check: () -> Unit): Stamp =
        (resolver.openInputStream(uri) ?: throw CloudException("文件读取失败")).use {
            transfer(it, null, CloudChecks.MAX_DOWNLOAD_BYTES, check)
        }

    fun snapshot(tree: Uri, stage: File, check: () -> Unit,
        blacklist: UploadBlacklist = UploadBlacklist.EMPTY): Map<String, File> {
        val documents = inventory(tree, true, check, blacklist).filterValues { !it.directory }
        val files = linkedMapOf<String, File>()
        var total = 0L
        for ((path, doc) in documents) {
            check()
            val file = File(stage, path)
            if (!file.parentFile!!.isDirectory && !file.parentFile!!.mkdirs()) throw CloudException("无法创建快照暂存目录")
            if (!file.createNewFile()) throw CloudException("快照暂存文件已存在")
            val copied = (resolver.openInputStream(doc.uri) ?: throw CloudException("方案文件读取失败")).use { input ->
                file.outputStream().use { output -> transfer(input, output, CloudChecks.MAX_UPLOAD_FILE_BYTES, check) }
            }
            total += copied.bytes
            if (total > CloudChecks.MAX_DOWNLOAD_BYTES) throw CloudException("快照总大小超过512MiB")
            files[path] = file
        }
        if (files.isEmpty()) throw CloudException("目录没有可同步的方案源文件；请核对授权和排除规则")
        verifySnapshot(tree, files, check, blacklist)
        return files
    }

    fun verifySnapshot(tree: Uri, expected: Map<String, File>, check: () -> Unit,
        blacklist: UploadBlacklist = UploadBlacklist.EMPTY) {
        val now = inventory(tree, true, check, blacklist).filterValues { !it.directory }
        if (now.keys != expected.keys) throw CloudException("方案目录在扫描后变化，请重新预览")
        for ((path, doc) in now) {
            val original = stamp(doc.uri, check)
            val file = expected.getValue(path)
            if (original.bytes != file.length() || original.sha256 != SafePackage.sha256(file)) {
                throw CloudException("方案文件在扫描后变化，请重新预览")
            }
        }
    }

    fun preview(tree: Uri, files: Map<String, File>, check: () -> Unit, protectCustom: Boolean = true): InstallPlan {
        if (files.isEmpty() || files.size > CloudChecks.MAX_FILES) throw CloudException("待写入文件为空或数量超限")
        val existing = inventory(tree, false, check)
        SyncDecisions.checkPaths(files.keys, existing.filterValues { !it.directory }.keys, existing.filterValues { it.directory }.keys)
        val caseNames = existing.keys.associateBy { it.lowercase(Locale.ROOT) }
        val expected = linkedMapOf<String, Stamp?>()
        val added = mutableListOf<String>()
        val overwritten = mutableListOf<String>()
        val protected = mutableListOf<String>()
        val accepted = linkedMapOf<String, File>()
        var unchanged = 0
        var total = 0L
        var originalTotal = 0L
        for ((path, file) in files.toSortedMap()) {
            check()
            SafePackage.safeRelativePath(path)
            if (!SnapshotRules.accepts(path) || (protectCustom && existing.containsKey(path) && path.endsWith(".custom.yaml", true))) {
                protected += path
                continue
            }
            val parts = path.split('/')
            for (depth in 1..parts.size) {
                val part = parts.take(depth).joinToString("/")
                val oldName = caseNames[part.lowercase(Locale.ROOT)]
                if (oldName != null && oldName != part) throw CloudException("目标目录有大小写路径冲突")
                val old = existing[part]
                if (old != null && old.directory != (depth < parts.size)) throw CloudException("文件与目标目录结构冲突")
            }
            val sha = SafePackage.sha256(file)
            total += file.length()
            if (!file.isFile || total > CloudChecks.MAX_DOWNLOAD_BYTES) throw CloudException("待安装文件不可读或总大小超过512MiB")
            val old = existing[path]?.let { stamp(it.uri, check) }
            originalTotal += old?.bytes ?: 0L
            if (originalTotal > CloudChecks.MAX_DOWNLOAD_BYTES) throw CloudException("本次原文件备份超过512MiB，请分批选择范围")
            if (old?.sha256 == sha && old.bytes == file.length()) { unchanged++; continue }
            expected[path] = old
            accepted[path] = file
            if (old == null) added += path else overwritten += path
        }
        return InstallPlan(tree, accepted, expected, added, overwritten, unchanged, protected, protectCustom)
    }

    data class OverwriteResult(
        val completedPaths: List<String> = emptyList(),
        val possiblyIncompletePaths: List<String> = emptyList(),
        val skippedPaths: List<String> = emptyList(),
        val createdDirectories: List<String> = emptyList(),
        val notStartedPaths: List<String> = emptyList(),
    )

    /** Explicit no-backup path. Never calls install(), deletes, restores, or retries a write. */
    fun overwrite(tree: Uri, files: Map<String, File>, check: () -> Unit,
        onProgress: (OverwriteResult) -> Unit = {}): OverwriteResult {
        if (files.isEmpty() || files.size > CloudChecks.MAX_FILES) throw CloudException("待写入文件为空或数量超限")
        val accepted = files.filterKeys { SnapshotRules.accepts(it) }.toSortedMap()
        val completed = mutableListOf<String>()
        val uncertain = linkedSetOf<String>()
        val madeDirectories = mutableListOf<String>()
        val skipped = (files.keys - accepted.keys).sorted()
        fun report() = OverwriteResult(completed.toList(), uncertain.toList(), skipped, madeDirectories.toList(),
            accepted.keys.filter { it !in completed && it !in uncertain })
        fun publish() { onProgress(report()) }
        publish()
        val before = inventory(tree, false, check)
        SyncDecisions.checkPaths(accepted.keys, before.filterValues { !it.directory }.keys,
            before.filterValues { it.directory }.keys)
        val expected = linkedMapOf<String, Stamp>()
        var total = 0L
        for ((path, file) in accepted) {
            check()
            val source = CloudChecks.fingerprint(file, check, CloudChecks.MAX_DOWNLOAD_BYTES)
            total += source.size
            if (total > CloudChecks.MAX_DOWNLOAD_BYTES) throw CloudException("待写入文件总大小超过512MiB")
            expected[path] = Stamp(source.size, source.sha256)
        }
        val directories = before.filterValues { it.directory }.mapValues { it.value.uri }.toMutableMap()
        directories[""] = root(tree)
        for ((path, file) in accepted) {
            check()
            var prefix = ""
            val parts = path.split('/')
            for (name in parts.dropLast(1)) {
                check()
                val next = if (prefix.isEmpty()) name else "$prefix/$name"
                val parent = directories.getValue(prefix)
                val siblings = children(tree, parent)
                if (siblings.keys.any { it.equals(name, true) && it != name }) throw CloudException("写入时出现大小写目录冲突")
                if (next !in directories) {
                    if (siblings.containsKey(name)) throw CloudException("写入时目录结构已变化")
                    uncertain += "$next/"; publish() // Creation may have effects even if the provider throws.
                    val made = DocumentsContract.createDocument(resolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, name)
                        ?: throw CloudException("目标目录创建失败")
                    madeDirectories += next
                    publish()
                    val actual = children(tree, parent)[name]
                    if (actual?.uri != made || !actual.directory) throw CloudException("目录提供方更改了目录名，请人工核对")
                    directories[next] = made
                    uncertain -= "$next/"; publish()
                } else {
                    val actual = siblings[name]
                    if (actual == null || actual.uri != directories.getValue(next) || !actual.directory) throw CloudException("写入时目录结构已变化")
                }
                prefix = next
            }
            val parent = directories.getValue(prefix)
            val name = parts.last()
            val siblings = children(tree, parent)
            if (siblings.keys.any { it.equals(name, true) && it != name }) throw CloudException("写入时出现大小写文件冲突")
            val current = siblings[name]
            if (current?.directory == true || current?.uri != before[path]?.uri) throw CloudException("目标文件结构在检查后变化，已停止")
            // BEFORE create/open: a provider may truncate and then throw before returning a stream.
            uncertain += path; publish()
            val target = current?.uri ?: DocumentsContract.createDocument(resolver, parent, "application/octet-stream", name)
                ?.also { made ->
                    if (children(tree, parent)[name]?.uri != made) throw CloudException("目录提供方更改了文件名，请人工核对")
                } ?: throw CloudException("目标文件创建失败")
            (resolver.openOutputStream(target, "wt") ?: throw CloudException("目标文件不可写")).use { output ->
                file.inputStream().use { input ->
                    if (transfer(input, output, CloudChecks.MAX_DOWNLOAD_BYTES, check) != expected.getValue(path))
                        throw CloudException("暂存文件在写入时变化，请人工核对")
                }
            }
            if (stamp(target, check) != expected.getValue(path)) throw CloudException("写入回读校验失败，请人工核对")
            uncertain -= path
            completed += path
            publish()
        }
        return report()
    }

    /** All overwrite backups finish and are verified BEFORE any target content is changed. */
    fun install(plan: InstallPlan, backup: File, check: () -> Unit): Int {
        val fresh = preview(plan.tree, plan.files, check, plan.protectCustom)
        if (fresh.expected != plan.expected || fresh.files.keys != plan.files.keys) throw CloudException("目标文件在预览后变化，请重新预览")
        val before = inventory(plan.tree, false, check)
        if (!backup.mkdir()) throw CloudException("无法创建恢复备份，未写入任何目标文件")
        val backups = linkedMapOf<String, File>()
        val manifest = JSONObject().put("targetTree", plan.tree.toString())
        val originals = JSONObject()
        try {
        for (path in plan.overwritten) {
            check()
            val file = File(File(backup, "files"), path)
            if (!file.parentFile!!.isDirectory && !file.parentFile!!.mkdirs()) throw CloudException("备份目录创建失败，未写入目标")
            val saved = (resolver.openInputStream(before.getValue(path).uri) ?: throw CloudException("备份读取失败，未写入目标")).use { input ->
                file.outputStream().use { output -> transfer(input, output, CloudChecks.MAX_DOWNLOAD_BYTES, check) }
            }
            if (saved != plan.expected[path] || SafePackage.sha256(file) != saved.sha256) throw CloudException("备份校验失败，未写入目标")
            backups[path] = file
            originals.put(path, saved.sha256)
        }
        // A recovery record remains even when a provider cannot finish rollback.
        File(backup, "restore.json").writeText(manifest.put("originalFiles", originals).toString(), Charsets.UTF_8)
        if (!File(backup, "READY").createNewFile()) throw CloudException("恢复集完整标记创建失败，未写入目标")
        } catch (error: Exception) {
            // No target has been opened. Mark incomplete evidence, never advertise it as a restorable set.
            runCatching { File(backup, "INCOMPLETE").writeText("Backup preparation failed before target writes") }
            throw CloudException("备份准备失败，未写入任何目标文件；不完整备份不计入可导出的恢复集")
        }
        val directories = before.filterValues { it.directory }.mapValues { it.value.uri }.toMutableMap()
        directories[""] = root(plan.tree)
        val createdFiles = linkedMapOf<Uri, String>()
        val createdDirectories = mutableListOf<Uri>()
        val written = linkedMapOf<String, Stamp>()
        val touched = mutableListOf<Pair<String, Uri>>()
        try {
            for ((path, file) in plan.files) {
                check()
                var prefix = ""
                val parts = path.split('/')
                for (name in parts.dropLast(1)) {
                    val next = if (prefix.isEmpty()) name else "$prefix/$name"
                    if (next !in directories) {
                        val parent = directories.getValue(prefix)
                        if (children(plan.tree, parent).keys.any { it.equals(name, true) }) throw CloudException("写入时目录结构已变化")
                        val made = DocumentsContract.createDocument(resolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, name)
                            ?: throw CloudException("目标目录创建失败")
                        createdDirectories += made
                        val actual = children(plan.tree, parent)[name]
                        if (actual?.uri != made || !actual.directory) throw CloudException("目录提供方更改了目录名")
                        directories[next] = made
                    }
                    prefix = next
                }
                val parent = directories.getValue(prefix)
                val name = parts.last()
                val siblings = children(plan.tree, parent)
                if (siblings.keys.any { it.equals(name, true) && it != name }) throw CloudException("写入时出现大小写冲突")
                val current = siblings[name]
                if (current?.directory == true || current?.let { stamp(it.uri, check) } != plan.expected[path]) {
                    throw CloudException("目标文件在写入前变化，已停止并尝试恢复")
                }
                val target = current?.uri ?: DocumentsContract.createDocument(resolver, parent, "application/octet-stream", name)
                    ?.also { made ->
                        createdFiles[made] = path
                        if (children(plan.tree, parent)[name]?.uri != made) throw CloudException("目录提供方更改了文件名")
                    } ?: throw CloudException("目标文件创建失败")
                written[path] = Stamp(file.length(), SafePackage.sha256(file))
                touched += path to target // Record BEFORE opening a stream that may truncate the file.
                (resolver.openOutputStream(target, "wt") ?: throw CloudException("目标文件不可写")).use { output ->
                    file.inputStream().use { input -> transfer(input, output, CloudChecks.MAX_DOWNLOAD_BYTES, check) }
                }
                if (stamp(target, check) != Stamp(file.length(), SafePackage.sha256(file))) throw CloudException("写入校验失败")
            }
            check()
            return touched.size
        } catch (error: Exception) {
            val failed = mutableListOf<String>()
            // Deliberately non-cancellable rollback: cancelling a job cannot interrupt restoration.
            for ((path, uri) in touched.asReversed()) {
                val saved = backups[path] ?: continue
                try {
                    val current = stamp(uri) {}
                    if (current == plan.expected[path]) continue // Original content is already intact.
                    if (current != written[path]) { failed += path; continue } // Never overwrite another app's new edit.
                    (resolver.openOutputStream(uri, "wt") ?: throw CloudException("恢复不可写")).use { output -> saved.inputStream().use { it.copyTo(output) } }
                    if (stamp(uri) {} != plan.expected[path]) failed += path
                } catch (_: Exception) { failed += path }
            }
            for ((uri, path) in createdFiles.entries.toList().asReversed()) {
                try {
                    if (written[path] == null || stamp(uri) {} != written[path] || !DocumentsContract.deleteDocument(resolver, uri)) failed += path
                } catch (_: Exception) { failed += path }
            }
            for (uri in createdDirectories.asReversed()) {
                try {
                    if (children(plan.tree, uri).isNotEmpty() || !DocumentsContract.deleteDocument(resolver, uri)) failed += "新增目录"
                } catch (_: Exception) { failed += "新增目录" }
            }
            val outcomeSaved = runCatching {
                File(backup, "outcome.json").writeText(JSONObject().put("status", if (failed.isEmpty()) "rolled_back" else "partial")
                    .put("unrestored", org.json.JSONArray(failed.distinct())).put("touched", org.json.JSONArray(touched.map { it.first })).toString())
            }.isSuccess
            throw CloudException(if (failed.isEmpty()) "写入未完成，已恢复原文件并撤销新增项；恢复备份仍保留" else
                "写入部分失败，共${failed.distinct().size}项未恢复（先列最多20项）：" + failed.distinct().take(20).joinToString("、") +
                    (if (outcomeSaved) "；完整清单在恢复备份outcome.json中。" else "；完整清单写入失败，请导出恢复备份并人工核对整个目标目录。") + "请勿直接重试")
        }
    }
}
