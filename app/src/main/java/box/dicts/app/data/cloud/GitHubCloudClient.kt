package box.dicts.app.data.cloud

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.CancellationException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import javax.net.ssl.SSLException

/** Blocking IO; callers must use an IO dispatcher. No credentials or signed URLs enter progress/error text. */
class GitHubCloudClient(
    token: String = "",
    private val onProgress: (String) -> Unit = {},
    private val checkCancelled: () -> Unit = {},
    private val onDownloadProgress: (Long, Long?) -> Unit = { _, _ -> },
) {
    internal var connectionFactory: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }
    internal var resumeDirectory: File? = null
    internal var resumeNamespace: String = ""
    internal var downloadWorkers: Int = ParallelDownload.DEFAULT_WORKERS
    internal var downloadRetryWait: (Long, () -> Unit) -> Unit = DownloadRetry::pause
    internal var onCheckProgress: (Int, Int) -> Unit = { _, _ -> }
    internal var onUploadProgress: (Int, Int) -> Unit = { _, _ -> }
    private val accessToken = token.trim()
    private val plans = IdentityHashMap<UploadPreview, UploadPlan>()

    init {
        require(accessToken.length <= 4096 && accessToken.none { it.isWhitespace() || Character.isISOControl(it) }) {
            "Token格式无效"
        }
    }

    fun releaseAssets(repository: String, tag: String = "latest", latest: Boolean = tag == "latest"): List<RemoteAsset> = guardedDownload {
        val repo = CloudChecks.repository(repository)
        val endpoint = if (latest) "latest" else "tags/" + CloudChecks.segment(CloudChecks.ref(tag))
        val json = releaseMetadata("/repos/$repo/releases/$endpoint")
        val currentCommit = Regex("(?m)^Package-commit: ([0-9a-f]{40})$").find(json.optString("body"))?.groupValues?.get(1)
        val assets = json.getJSONArray("assets")
        List(assets.length()) { index ->
            val asset = assets.getJSONObject(index)
            val name = SafePackage.safeRelativePath(asset.getString("name"))
            if ('/' in name) throw CloudException("发行资源文件名不安全")
            val id = asset.getLong("id")
            val size = asset.optLong("size", 0)
            if (id <= 0 || size < 0) throw CloudException("GitHub资源元数据无效")
            val digest = asset.optString("digest", "")
            val sha = if (digest.startsWith("sha256:", true)) validSha256(digest.substringAfter(':')) else null
            RemoteAsset(name, "$API/repos/$repo/releases/assets/$id", size, sha,
                currentPackage = currentCommit != null && name == "scheme-$currentCommit.zip")
        }.sortedWith(compareByDescending<RemoteAsset> { it.currentPackage }.thenBy { it.name })
    }

    /** Resolve a moving branch/tag ONCE, then pin metadata and all downloaded bytes to its commit. */
    fun repositoryFile(repository: String, ref: String, path: String): RemoteAsset = guardedDownload {
        val repo = CloudChecks.repository(repository)
        val safePath = SafePackage.safeRelativePath(path)
        val revision = downloadRevision(repo, ref)
        val endpoint = "/repos/$repo/contents/${CloudChecks.path(safePath)}?ref=$revision"
        val json = apiObject("GET", endpoint)
        if (json.optString("type") != "file") throw CloudException("目标不是普通仓库文件")
        val size = json.getLong("size")
        if (size !in 0..CloudChecks.MAX_DOWNLOAD_BYTES) throw CloudException("仓库文件大小无效或超过512MiB")
        RemoteAsset(safePath.substringAfterLast('/'), API + endpoint, size, gitBlob = json.gitSha())
    }

    /** A directory is a commit-pinned collection, not a ZIP sent through the dictionary processor. */
    fun repositoryFiles(repository: String, ref: String, directory: String): Map<String, RemoteAsset> = guardedDownload {
        val repo = CloudChecks.repository(repository)
        val prefix = if (directory.isBlank()) "" else SafePackage.safeRelativePath(directory) + "/"
        val revision = downloadRevision(repo, ref)
        val root = apiObject("GET", "/repos/$repo/git/commits/$revision").getJSONObject("tree").gitSha()
        val tree = checkedTree(repo, root, true)
        val result = linkedMapOf<String, RemoteAsset>()
        var total = 0L
        for (index in 0 until tree.length()) {
            checkCancelled()
            val entry = tree.getJSONObject(index)
            val path = entry.getString("path")
            if (!path.startsWith(prefix) || path == prefix.removeSuffix("/") || entry.optString("type") == "tree") continue
            val relative = SafePackage.safeRelativePath(path.removePrefix(prefix))
            if (entry.optString("type") != "blob" || entry.optString("mode") !in listOf("100644", "100755")) {
                throw CloudException("所选目录包含符号链接、子模块或特殊文件，已拒绝下载")
            }
            val size = entry.getLong("size")
            total += size
            if (size < 0 || total > CloudChecks.MAX_DOWNLOAD_BYTES || result.size >= CloudChecks.MAX_FILES) throw CloudException("仓库目录超过文件数或512MiB限制")
            val endpoint = "/repos/$repo/contents/${CloudChecks.path(path)}?ref=$revision"
            if (result.put(relative, RemoteAsset(relative.substringAfterLast('/'), API + endpoint, size,
                    gitBlob = entry.gitSha())) != null) throw CloudException("仓库目录有重复路径")
        }
        if (result.isEmpty()) throw CloudException("目录为空或不存在；请核对分支和目录路径")
        result
    }

    /** Resolve the longest actual ref, never silently discard a slash in branch/tag names. */
    internal fun resolveRepositoryLink(link: DownloadLink.Repository): GitHubLocation = guardedDownload {
        val repo = CloudChecks.repository(link.repository)
        link.explicitRef?.let { return@guardedDownload GitHubLocation(repo, downloadRevision(repo, it), "") }
        val parts = link.refAndPath
        val maximum = if (link.directory) parts.size else parts.size - 1
        for (count in maximum downTo 1) {
            checkCancelled()
            val ref = try { CloudChecks.ref(link.refNamespace + parts.take(count).joinToString("/")) }
                catch (_: IllegalArgumentException) { continue }
            val path = parts.drop(count).joinToString("/")
            if (path.isNotEmpty()) SafePackage.safeRelativePath(path)
            val response = request("GET", "/repos/$repo/commits/" + CloudChecks.segment(ref), accepted = setOf(200, 404, 422))
            // GitHub uses 422 (No commit found) as well as 404 for a missing ref.
            if (response.status != 200) continue
            return@guardedDownload GitHubLocation(repo, JSONObject(response.text).gitSha(), path)
        }
        throw CloudException("链接中的分支／标签不存在，或没有私有仓库读取权限")
    }

    private fun downloadRevision(repo: String, ref: String): String =
        if (Regex("[0-9a-fA-F]{40}").matches(ref)) CloudChecks.commit(ref)
        else apiObject("GET", "/repos/$repo/commits/" + CloudChecks.segment(CloudChecks.ref(ref))).gitSha()

    fun verifyToken(): String = guarded {
        if (accessToken.isEmpty()) throw CloudException("尚未配置Token；公开下载可匿名使用")
        val json = apiObject("GET", "/user")
        json.getString("login")
    }

    /** Retain this exact preview and this client instance until the user confirms the preview. */
    fun previewUpload(location: GitHubLocation, files: Map<String, File>, lastCommit: String?): UploadPreview =
        previewUploadSources(location, UploadSources.files(files), lastCommit)

    @Synchronized
    internal fun previewUploadSources(location: GitHubLocation, sources: UploadSources, lastCommit: String?): UploadPreview = guarded {
        val info = uploadRepository(CloudChecks.repository(location.repository))
        val target = target(location, info)
        val previous = lastCommit?.let(CloudChecks::commit)
        onProgress("核对本地快照与目标仓库")
        val head = currentHead(target.repository, target.branch)
        val remote = remoteSnapshot(target, head)
        val local = localSnapshot(sources.scan(checkCancelled))
        checkStructure(local.keys, remote)
        val baseline = previous?.let { remoteSnapshot(target, it).files.mapValues { entry -> entry.value.sha } }
        val difference = SyncDecisions.compare(local.mapValues { it.value.blob }, remote.files.mapValues { it.value.sha }, baseline)
        val added = difference.added
        val changed = difference.changed
        val unchanged = difference.unchanged
        val remoteOnly = (remote.files.keys - local.keys).sorted()
        val conflicts = difference.conflicts
        if (currentHead(target.repository, target.branch) != head) throw staleRemote()
        val preview = UploadPreview(
            target.branch, head, frozen(added), frozen(changed), unchanged, frozen(remoteOnly), frozen(conflicts), frozen(difference.remoteAhead), info.isPrivate,
        )
        if (plans.size >= 8) plans.clear()
        plans[preview] = UploadPlan(target, head, remote.rootTree, local, added, changed, unchanged, remoteOnly, conflicts, info.isPrivate)
        preview
    }

    /** Calling this authorizes the current preview's conflict overwrites; remote-only files are NEVER deleted. */
    fun upload(location: GitHubLocation, files: Map<String, File>, preview: UploadPreview,
        identity: CommitIdentity = CommitIdentity()): UploadResult =
        uploadSources(location, UploadSources.files(files), preview, identity)

    @Synchronized
    internal fun uploadSources(location: GitHubLocation, sources: UploadSources, preview: UploadPreview,
        identity: CommitIdentity = CommitIdentity()): UploadResult = guarded {
        val commitIdentity = try { identity.normalized() }
        catch (error: IllegalArgumentException) { throw CloudException(error.message ?: "提交身份无效") }
        val plan = plans[preview] ?: throw CloudException("预览已失效，请使用同一客户端重新预览")
        if (preview.branch != plan.target.branch || preview.head != plan.head || preview.added != plan.added ||
            preview.changed != plan.changed || preview.unchanged != plan.unchanged ||
            preview.remoteOnly != plan.remoteOnly || preview.conflicts != plan.conflicts || preview.remoteAhead.isNotEmpty() ||
            preview.privateRepository != plan.isPrivate) throw CloudException("预览已变化，请重新预览")
        val info = uploadRepository(CloudChecks.repository(location.repository))
        if (info.isPrivate != plan.isPrivate) throw visibilityChanged()
        if (target(location, info) != plan.target) throw CloudException("上传目标已变化，请重新预览")
        onUploadProgress(0, plan.added.size + plan.changed.size)
        val readable = verifyLocal(sources, plan.local)
        if (currentHead(plan.target.repository, plan.target.branch) != plan.head) throw staleRemote()
        plans.remove(preview) // A failed/ambiguous write must not be replayed with the old plan.
        val paths = (plan.added + plan.changed).sorted()
        if (paths.isEmpty()) {
            return@guarded UploadResult(plan.head ?: throw CloudException("空仓库没有可上传文件"), plan.target.branch, 0)
        }
        if (uploadRepository(plan.target.repository).isPrivate != plan.isPrivate) throw visibilityChanged()
        var baseHead = plan.head
        var rootTree = plan.rootTree
        if (baseHead == null) {
            onProgress("初始化空仓库（只创建安全README，不上传半套方案）")
            baseHead = initializeEmpty(plan.target, info, commitIdentity)
            rootTree = apiObject("GET", "/repos/${plan.target.repository}/git/commits/$baseHead")
                .getJSONObject("tree").gitSha()
        }
        val treeEntries = JSONArray()
        for ((index, path) in paths.withIndex()) {
            checkCancelled()
            onProgress("上传文件 ${index + 1}/${paths.size}")
            val stamp = plan.local.getValue(path)
            val sha = uploadBlob(plan.target.repository, readable.getValue(path), stamp)
            onUploadProgress(index + 1, paths.size)
            val remotePath = if (plan.target.directory.isEmpty()) path else "${plan.target.directory}/$path"
            treeEntries.put(JSONObject().put("path", remotePath)
                .put("mode", "100644").put("type", "blob").put("sha", sha))
        }
        val newTree = apiObject("POST", "/repos/${plan.target.repository}/git/trees",
            JSONObject().put("base_tree", rootTree ?: throw CloudException("缺少完整的基础树"))
                .put("tree", treeEntries)).gitSha()
        checkCancelled()
        val commit = apiObject("POST", "/repos/${plan.target.repository}/git/commits",
            JSONObject().put("message", "Sync scheme snapshot")
                .put("author", JSONObject().put("name", commitIdentity.name).put("email", commitIdentity.email))
                .put("committer", JSONObject().put("name", commitIdentity.name).put("email", commitIdentity.email))
                .put("tree", newTree).put("parents", JSONArray().put(baseHead))).gitSha()
        // Check again immediately before publication. Blobs/trees/commits above are not visible snapshots yet.
        verifyLocal(sources, plan.local)
        if (uploadRepository(plan.target.repository).isPrivate != plan.isPrivate) throw visibilityChanged()
        if (currentHead(plan.target.repository, plan.target.branch) != baseHead) throw staleRemote()
        checkCancelled()
        onProgress("一次提交发布完整快照")
        val updated = apiObject("PATCH", "/repos/${plan.target.repository}/git/refs/heads/${CloudChecks.segment(plan.target.branch)}",
            JSONObject().put("sha", commit).put("force", false))
        if (updated.getJSONObject("object").gitSha() != commit) throw CloudException("提交结果不明确，请刷新远端后再操作")
        UploadResult(commit, plan.target.branch, paths.size)
    }

    fun download(asset: RemoteAsset, destination: File): File = guardedDownload {
        val url = CloudChecks.httpsUrl(asset.url)
        downloadTo(url, destination, asset.size, asset.sha256?.let(::validSha256), CloudChecks.isApi(url),
            expectedBlob = asset.gitBlob?.let(CloudChecks::commit))
    }

    /** Custom links are anonymous, HTTPS-only; they never receive the GitHub token, even on api.github.com. */
    fun downloadUrl(url: String, destination: File): File = guardedDownload {
        onProgress("自定义链接仅支持HTTPS公开下载，不发送GitHub Token")
        downloadTo(CloudChecks.httpsUrl(url), destination, 0, null, false)
    }

    private data class RepositoryInfo(val defaultBranch: String, val isPrivate: Boolean)
    private data class Target(val repository: String, val branch: String, val directory: String)
    private data class RemoteFile(val sha: String)
    private data class RemoteSnapshot(
        val rootTree: String?, val files: Map<String, RemoteFile>, val directories: Set<String>,
    )
    private data class UploadPlan(
        val target: Target, val head: String?, val rootTree: String?, val local: Map<String, UploadFingerprint>,
        val added: List<String>, val changed: List<String>, val unchanged: Int,
        val remoteOnly: List<String>, val conflicts: List<String>, val isPrivate: Boolean,
    )
    private data class ApiResponse(val status: Int, val text: String)

    private fun target(location: GitHubLocation, info: RepositoryInfo): Target {
        val directory = if (location.directory.isEmpty()) "" else SafePackage.safeRelativePath(location.directory)
        if (directory.isNotEmpty() && !SnapshotRules.accepts("$directory/_snapshot")) throw CloudException("不能把快照放到运行数据或隐藏管理目录中")
        val branch = CloudChecks.ref(if (location.branch.isEmpty()) info.defaultBranch else location.branch)
        return Target(CloudChecks.repository(location.repository), branch, directory)
    }

    private fun uploadRepository(repository: String): RepositoryInfo {
        if (accessToken.isEmpty()) throw CloudException("上传需要具有目标仓库写权限的GitHub Token")
        val json = apiObject("GET", "/repos/$repository")
        val isPrivate = json.opt("private") as? Boolean ?: throw CloudException("仓库可见性元数据不完整")
        // GitHub enforces token/branch write permissions for both public and private destinations.
        return RepositoryInfo(CloudChecks.ref(json.optString("default_branch", "").ifEmpty { "main" }), isPrivate)
    }

    private fun currentHead(repository: String, branch: String): String? {
        val response = request("GET", "/repos/$repository/git/ref/heads/${CloudChecks.segment(branch)}",
            accepted = setOf(200, 404, 409))
        if (response.status == 200) {
            val obj = JSONObject(response.text).getJSONObject("object")
            if (obj.optString("type") != "commit") throw CloudException("分支没有指向普通提交")
            return obj.gitSha()
        }
        // A missing branch in a nonempty repository must NOT be mistaken for an empty repository.
        val commits = request("GET", "/repos/$repository/commits?per_page=1", accepted = setOf(200, 409))
        if (commits.status == 409 && commits.text.contains("empty", true)) return null
        throw CloudException("分支不存在或仓库状态冲突，请核对分支并重新预览")
    }

    private fun checkedTree(repository: String, sha: String, recursive: Boolean = false): JSONArray {
        val tree = apiObject("GET", "/repos/$repository/git/trees/$sha" + if (recursive) "?recursive=1" else "")
        if (tree.opt("truncated") != false) throw CloudException("远端目录树不完整（truncated），已拒绝预览/上传")
        return tree.getJSONArray("tree")
    }

    private fun remoteSnapshot(target: Target, head: String?): RemoteSnapshot {
        if (head == null) return RemoteSnapshot(null, emptyMap(), emptySet())
        val root = apiObject("GET", "/repos/${target.repository}/git/commits/$head").getJSONObject("tree").gitSha()
        var subtree = root
        for (part in target.directory.split('/').filter { it.isNotEmpty() }) {
            val entries = checkedTree(target.repository, subtree)
            var found: JSONObject? = null
            for (index in 0 until entries.length()) {
                val candidate = entries.getJSONObject(index)
                if (candidate.getString("path") == part) {
                    if (found != null) throw CloudException("远端目录树存在重复路径")
                    found = candidate
                }
            }
            val entry = found ?: return RemoteSnapshot(root, emptyMap(), emptySet())
            if (entry.optString("type") != "tree") throw CloudException("目标目录与远端文件或子模块冲突")
            subtree = entry.gitSha()
        }
        val entries = checkedTree(target.repository, subtree, true)
        val files = linkedMapOf<String, RemoteFile>()
        val directories = hashSetOf<String>()
        val allPaths = hashSetOf<String>()
        for (index in 0 until entries.length()) {
            checkCancelled()
            val entry = entries.getJSONObject(index)
            val path = SafePackage.safeRelativePath(entry.getString("path"))
            if (!allPaths.add(path)) throw CloudException("远端目录树存在重复路径")
            when (entry.getString("type")) {
                "tree" -> directories += path
                "blob" -> {
                    if (entry.getString("mode") !in listOf("100644", "100755")) throw CloudException("快照目录不能包含符号链接或特殊文件")
                    files[path] = RemoteFile(entry.gitSha())
                }
                else -> throw CloudException("快照目录不能包含子模块或特殊文件")
            }
        }
        return RemoteSnapshot(root, files, directories)
    }

    private fun localSnapshot(files: Map<String, UploadSource>): Map<String, UploadFingerprint> {
        if (files.size > CloudChecks.MAX_FILES) throw CloudException("快照最多10000个文件")
        val result = linkedMapOf<String, UploadFingerprint>()
        val folded = hashSetOf<String>()
        var total = 0L
        onCheckProgress(0, files.size)
        for ((path, source) in files.toSortedMap()) {
            checkCancelled()
            SafePackage.safeRelativePath(path)
            if (!SnapshotRules.accepts(path)) throw CloudException("快照含运行数据或不允许的路径")
            if (!folded.add(path.lowercase(Locale.ROOT))) throw CloudException("快照含大小写冲突的路径")
            val stamp = source.fingerprint(checkCancelled)
            total += stamp.size
            if (total > CloudChecks.MAX_DOWNLOAD_BYTES) throw CloudException("快照总大小超过512MiB")
            result[path] = stamp
            onCheckProgress(result.size, files.size)
        }
        checkStructure(result.keys, RemoteSnapshot(null, emptyMap(), emptySet()))
        return result
    }

    private fun checkStructure(local: Set<String>, remote: RemoteSnapshot) {
        SyncDecisions.checkPaths(local, remote.files.keys, remote.directories)
    }

    private fun verifyLocal(sources: UploadSources, expected: Map<String, UploadFingerprint>): Map<String, UploadSource> {
        val current = sources.scan(checkCancelled)
        if (localSnapshot(current) != expected) throw CloudException("本地快照在预览后变化，请重新预览；未发布旧计划")
        return current
    }

    private fun initializeEmpty(target: Target, info: RepositoryInfo, identity: CommitIdentity): String {
        if (currentHead(target.repository, target.branch) != null) throw staleRemote()
        if (uploadRepository(target.repository).isPrivate != info.isPrivate) throw visibilityChanged()
        val content = "# Scheme snapshots\n\nInitialized safely before the first complete scheme snapshot.\n"
        val created = apiObject("PUT", "/repos/${target.repository}/contents/README.md",
            JSONObject().put("message", "Initialize snapshot repository")
                .put("author", JSONObject().put("name", identity.name).put("email", identity.email))
                .put("committer", JSONObject().put("name", identity.name).put("email", identity.email))
                .put("content", Base64.getEncoder().encodeToString(content.toByteArray(Charsets.UTF_8))))
        val seed = created.getJSONObject("commit").gitSha()
        val seedCommit = apiObject("GET", "/repos/${target.repository}/git/commits/$seed")
        if (seedCommit.getJSONArray("parents").length() != 0) {
            throw CloudException("初始化时远端发生变化，安全README可能已保留；请重新预览")
        }
        if (target.branch != info.defaultBranch) {
            if (currentHead(target.repository, info.defaultBranch) != seed) throw staleRemote()
            apiObject("POST", "/repos/${target.repository}/git/refs",
                JSONObject().put("ref", "refs/heads/${target.branch}").put("sha", seed))
        }
        if (currentHead(target.repository, target.branch) != seed) throw staleRemote()
        return seed
    }

    private fun uploadBlob(repository: String, source: UploadSource, expected: UploadFingerprint): String =
        source.open(expected).use { input ->
            val prefix = "{\"encoding\":\"base64\",\"content\":\"".toByteArray(Charsets.UTF_8)
            val suffix = "\"}".toByteArray(Charsets.UTF_8)
            val length = prefix.size + ((expected.size + 2) / 3) * 4 + suffix.size
            val response = exchange("POST", "/repos/$repository/git/blobs", setOf(201), length) { output ->
                output.write(prefix)
                val nonClosing = object : OutputStream() {
                    override fun write(value: Int) = output.write(value)
                    override fun write(bytes: ByteArray, offset: Int, count: Int) = output.write(bytes, offset, count)
                    override fun close() = output.flush()
                }
                val encoder = Base64.getEncoder().wrap(nonClosing)
                val blob = CloudChecks.gitDigest(expected.size)
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    checkCancelled()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    total += count
                    if (total > expected.size) throw CloudException("本地文件在上传时变化，请重新预览")
                    blob.update(buffer, 0, count)
                    digest.update(buffer, 0, count)
                    encoder.write(buffer, 0, count)
                }
                if (total != expected.size || CloudChecks.hex(blob.digest()) != expected.blob ||
                    CloudChecks.hex(digest.digest()) != expected.sha256) throw CloudException("本地文件在上传时变化，请重新预览")
                encoder.close()
                output.write(suffix)
            }
            val sha = JSONObject(response.text).gitSha()
            if (sha != expected.blob) throw CloudException("GitHub blob SHA不一致，已停止发布")
            sha
        }

    /** Only Release metadata reads may follow a repository rename. Upload exchange() never redirects. */
    private fun releaseMetadata(path: String): JSONObject {
        var url = CloudChecks.httpsUrl(API + path)
        val endpoint = url.path.substringAfter("/releases/")
        val visited = hashSetOf<String>()
        for (redirects in 0..MAX_REDIRECTS) {
            checkCancelled()
            if (!visited.add(url.toExternalForm())) throw CloudException("发行资源重定向循环")
            val connection = connection(url, true, "application/vnd.github+json")
            try {
                connection.requestMethod = "GET"
                val status = connection.responseCode
                if (status in listOf(301, 302, 303, 307, 308)) {
                    if (redirects == MAX_REDIRECTS) throw CloudException("发行资源重定向次数过多")
                    val location = connection.getHeaderField("Location") ?: throw CloudException("发行资源重定向缺少目标")
                    val next = CloudChecks.httpsUrl(URL(url, location).toExternalForm())
                    val repositoryPath = next.path.substringBefore("/releases/", "")
                    val repositoryTarget = if (repositoryPath.startsWith("/repos/")) {
                        try { CloudChecks.repository(repositoryPath.removePrefix("/repos/")); true }
                        catch (_: IllegalArgumentException) { false }
                    } else Regex("/repositories/[1-9][0-9]*").matches(repositoryPath)
                    if (!CloudChecks.isApi(next) || next.query != null || !repositoryTarget ||
                        next.path.substringAfter("/releases/", "") != endpoint) {
                        throw CloudException("发行资源重定向目标不安全，已停止；未转发凭据")
                    }
                    url = next
                    continue
                }
                if (status != 200) throw httpFailure(connection, readBounded(connection.errorStream, MAX_ERROR_BYTES), true)
                return JSONObject(readBounded(connection.inputStream, MAX_JSON_BYTES))
            } finally {
                connection.disconnect()
            }
        }
        throw CloudException("发行资源重定向次数过多")
    }

    private fun apiObject(method: String, path: String, body: JSONObject? = null): JSONObject =
        JSONObject(request(method, path, body).text)

    private fun request(
        method: String, path: String, body: JSONObject? = null, accepted: Set<Int> = setOf(200, 201),
    ): ApiResponse {
        val bytes = body?.toString()?.toByteArray(Charsets.UTF_8)
        return exchange(method, path, accepted, bytes?.size?.toLong()) { output -> bytes?.let { output.write(it) } }
    }

    private fun exchange(
        method: String, path: String, accepted: Set<Int>, length: Long? = null,
        write: (OutputStream) -> Unit = {},
    ): ApiResponse {
        checkCancelled()
        val url = CloudChecks.httpsUrl(API + path)
        if (!CloudChecks.isApi(url) || !(path.startsWith("/repos/") || path == "/user")) throw CloudException("无效的GitHub API目标")
        val connection = connection(url, true, "application/vnd.github+json")
        var writeStarted = false
        try {
            connection.requestMethod = method
            if (length != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.setFixedLengthStreamingMode(length)
                writeStarted = true
                val output = BufferedOutputStream(connection.outputStream)
                try { write(output); output.flush() } finally { runCatching { output.close() } }
            }
            checkCancelled()
            val status = connection.responseCode
            checkCancelled()
            // Accepted 404/409/422 are business outcomes, not successful HTTP input streams.
            val response = if (status < 400 && status in accepted) readBounded(connection.inputStream, MAX_JSON_BYTES)
                else readBounded(connection.errorStream, MAX_ERROR_BYTES)
            if (status !in accepted) throw httpFailure(connection, response, true)
            return ApiResponse(status, response)
        } catch (error: CancellationException) {
            if (writeStarted) throw CloudException("GitHub写请求已开始，取消不能撤销；结果未知，请刷新远端重新预览（空仓可能只保留README）")
            throw error
        } catch (error: CloudException) {
            throw error
        } catch (_: IOException) {
            throw CloudException(if (method == "GET") "GitHub网络请求失败或超时，请稍后重试" else
                "GitHub写入请求中断，状态可能未知；请先刷新远端并重新预览，不要直接重试")
        } finally {
            connection.disconnect()
        }
    }

    private fun connection(url: URL, authorize: Boolean, accept: String): HttpURLConnection {
        checkCancelled()
        return connectionFactory(url).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = false
            useCaches = false
            setRequestProperty("User-Agent", "DictsBox-scheme-sync")
            setRequestProperty("Accept", accept)
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("Cache-Control", "no-cache")
            if (CloudChecks.isApi(url)) {
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                if (authorize && accessToken.isNotEmpty()) setRequestProperty("Authorization", "Bearer $accessToken")
            }
        }
    }

    private fun readBounded(input: InputStream?, maximum: Int): String {
        if (input == null) return ""
        input.use {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                checkCancelled()
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                if (output.size() > maximum - count) throw CloudException("GitHub响应过大，无法保证完整预览，已拒绝继续")
                output.write(buffer, 0, count)
            }
            return output.toString("UTF-8")
        }
    }

    private fun httpFailure(connection: HttpURLConnection, body: String, api: Boolean): CloudException {
        val status = connection.responseCode
        val rateLimited = status == 429 || (status == 403 &&
            (connection.getHeaderField("X-RateLimit-Remaining") == "0" || body.contains("rate limit", true)))
        return CloudException(when {
            rateLimited -> "GitHub请求额度或频率受限（$status），请稍后重试或检查Token额度"
            status == 401 -> if (api) "GitHub认证失败（401），请检查Token是否有效" else "下载资源要求授权（401），公开链接不可用"
            status == 403 -> if (api) "GitHub拒绝访问（403），请检查仓库权限或分支保护" else "下载被拒绝（403），签名链接可能过期"
            status == 404 -> "未找到仓库、分支或资源（404），也可能缺少私有仓库读取权限"
            status == 409 || status == 422 -> "GitHub状态冲突或校验失败（$status），请重新预览并检查分支保护"
            status in 300..399 -> "GitHub API发生重定向，请核对仓库名称；未转发凭据"
            status in 500..599 -> "远端服务暂时不可用（$status），请稍后重试"
            else -> "远端请求失败（HTTP $status）"
        })
    }

    private fun downloadConnection(url: URL, authorize: Boolean): HttpURLConnection {
        val rawContents = CloudChecks.isApi(url) && url.path.startsWith("/repos/") && "/contents/" in url.path
        val accept = if (rawContents) "application/vnd.github.raw+json" else "application/octet-stream"
        return DownloadRetry.network { connection(url, authorize, accept).apply {
            connectTimeout = 30_000
            readTimeout = 120_000 // Per-read idle timeout, not a total transfer duration.
        } }
    }

    // Scoped to one file. Keep the first active wait visible even if another worker reports bytes.
    private class DownloadMessages(private val emit: (String) -> Unit) {
        private val waiting = linkedMapOf<Thread, String>()
        private var regularMessage = "下载中"
        private var downloaded: String? = null
        private var displayed: String? = null

        @Synchronized fun progress(message: String) {
            regularMessage = message
            downloaded = null
            publish()
        }

        @Synchronized fun bytes(count: Long) {
            downloaded = "已下载 ${count / (1024 * 1024)} MiB"
            publish()
        }

        @Synchronized fun countdown(message: String?, resumed: String? = null) {
            val worker = Thread.currentThread()
            if (message != null) waiting[worker] = message
            else if (waiting.remove(worker) != null && resumed != null) {
                regularMessage = resumed
                downloaded = null
            }
            publish()
        }

        private fun publish() {
            // Healthy workers keep making progress while another range waits for its retry.
            val message = listOfNotNull(downloaded, waiting.values.firstOrNull()).joinToString(" · ").ifEmpty { regularMessage }
            if (displayed == message) return
            displayed = message
            emit(message)
        }
    }

    private fun downloadTo(
        original: URL, destination: File, expectedSize: Long, expectedSha: String?, authorize: Boolean,
        expectedBlob: String? = null,
    ): File {
        if (expectedSize !in 0..CloudChecks.MAX_DOWNLOAD_BYTES) throw CloudException("下载文件超过512MiB或大小无效")
        val absolute = destination.toPath().toAbsolutePath().normalize()
        val parent = absolute.parent?.toRealPath() ?: throw CloudException("下载父目录不存在")
        val target = parent.resolve(absolute.fileName)
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw CloudException("下载目标已存在，请使用新的暂存文件")
        val temporary = Files.createTempFile(parent, ".github-", ".part")
        var checkpoint: DownloadCheckpoint? = null
        var staged = temporary
        var published = false
        var primaryFailure: Throwable? = null
        val key = DownloadCheckpoint.hash(resumeNamespace + "\n" + original.toExternalForm())
        // Stable original URL, never a short-lived redirect URL. No URL/token plaintext enters the manifest.
        val identity = DownloadCheckpoint.hash("$key\n$expectedSize\n$expectedSha\n$expectedBlob\n${if (authorize) accessToken else ""}")
        val messages = DownloadMessages(onProgress)
        fun fallbackCountdown(seconds: Int?, continuing: Boolean) {
            messages.countdown(seconds?.let { "多线程重试${DownloadRetry.MAX_RETRIES}次失败，${it}秒后回退单线程" },
                resumed = if (continuing) "已回退单线程，继续下载剩余部分" else "已回退单线程，正在下载")
        }
        try {
            var singleStreamOnly = false
            while (true) {
                try {
                    DownloadRetry.run(checkCancelled, maxRetries = DownloadRetry.SINGLE_RETRIES, wait = downloadRetryWait,
                        onRetryCountdown = { attempt, seconds ->
                            messages.countdown(seconds?.let {
                                "网络中断，${it}秒后重试 $attempt/${DownloadRetry.SINGLE_RETRIES}（单线程重新开始）"
                            }, resumed = "单线程重新下载中")
                        }) {
                        val previousCheckpoint = checkpoint
                        checkpoint = null
                        previousCheckpoint?.close()
                        staged = temporary
                        var url = original
                        var sendAuthorization = authorize
                        val visited = hashSetOf<String>()
                        var ready = false
                        for (redirects in 0..MAX_REDIRECTS) {
                            checkCancelled()
                            if (!visited.add(url.toExternalForm())) throw CloudException("下载重定向循环")
                            val connection = downloadConnection(url, sendAuthorization)
                            try {
                                val status = DownloadRetry.network { connection.responseCode }
                                if (status in listOf(301, 302, 303, 307, 308)) {
                                    if (redirects == MAX_REDIRECTS) throw CloudException("下载重定向次数过多")
                                    val location = connection.getHeaderField("Location") ?: throw CloudException("下载重定向缺少目标")
                                    val next = CloudChecks.httpsUrl(URL(url, location).toExternalForm())
                                    sendAuthorization = sendAuthorization && CloudChecks.retainAuthorization(url, next)
                                    url = next
                                    continue
                                }
                                if (DownloadRetry.transientStatus(status)) throw DownloadRetry.NetworkFailure("下载服务暂时不可用（HTTP $status）")
                                if (status != 200) throw httpFailure(connection, readBounded(connection.errorStream, MAX_ERROR_BYTES), CloudChecks.isApi(url))
                                val length = connection.contentLengthLong
                                if (length > CloudChecks.MAX_DOWNLOAD_BYTES) throw CloudException("下载超过512MiB")
                                if (expectedSize > 0 && length >= 0 && length != expectedSize) throw CloudException("下载资源大小已变化，请刷新后重试")
                                val type = connection.contentType.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
                                if (type == "text/html" || type == "application/xhtml+xml" || type.startsWith("multipart/")) throw CloudException("下载返回HTML或无效多段响应，已拒绝保存")
                                if (CloudChecks.isApi(url) && "/releases/assets/" in url.path && type.contains("json")) {
                                    throw CloudException("GitHub未返回资源文件，请刷新发行资源后重试")
                                }
                                val encoding = connection.contentEncoding
                                if (!encoding.isNullOrBlank() && !encoding.equals("identity", true)) throw CloudException("下载返回不支持的内容编码")
                                val etag = ParallelDownload.strongEtag(connection.getHeaderField("ETag"))
                                val rangeSupported = !singleStreamOnly && connection.getHeaderField("Accept-Ranges").orEmpty().trim().equals("bytes", true) &&
                                    ParallelDownload.canTransfer(length, etag, expectedSha != null || expectedBlob != null)
                                resumeDirectory?.takeIf { rangeSupported }?.let { directory ->
                                    checkpoint = DownloadCheckpoint.open(directory, key, identity, length, etag, checkCancelled, namespace = resumeNamespace)
                                    staged = checkpoint!!.file.toPath()
                                }
                                val required = expectedSize.takeIf { it > 0 } ?: length
                                val available = parent.toFile().usableSpace
                                if (checkpoint == null && required > 0 && available > 0 && available < required) throw CloudException("应用下载暂存空间不足，请先释放空间")
                                val progressSize = expectedSize.takeIf { it > 0 } ?: length.takeIf { it >= 0 }
                                onDownloadProgress(0L, progressSize)
                                var nextProgress = 1024L * 1024
                                val report: (Long) -> Unit = { bytes ->
                                    onDownloadProgress(bytes, progressSize)
                                    if (bytes >= nextProgress) {
                                        messages.bytes(bytes)
                                        nextProgress = bytes + 1024 * 1024
                                    }
                                }
                                val parallel = rangeSupported && ParallelDownload.transfer(url, sendAuthorization, staged.toFile(), length,
                                    etag, expectedSha != null || expectedBlob != null,
                                    connect = ::downloadConnection, checkCancelled = checkCancelled,
                                    onSupported = { workers -> connection.disconnect(); messages.progress(if (workers == 0) "校验已恢复的完整下载" else "动态分段下载（${workers}线程，8MiB分块）") },
                                    onBytes = report, requestedWorkers = downloadWorkers, checkpoint = checkpoint,
                                    retryWait = downloadRetryWait, onRetryCountdown = { attempt, seconds ->
                                        messages.countdown(seconds?.let { "分块中断，${it}秒后重试该分块 $attempt/${DownloadRetry.MAX_RETRIES}" },
                                            resumed = "正在重试中断的分块")
                                    }, onFallbackCountdown = { fallbackCountdown(it, continuing = true) },
                                    onSerialRetryCountdown = { attempt, seconds ->
                                        messages.countdown(seconds?.let { "单线程续传中断，${it}秒后重试 $attempt/${DownloadRetry.SINGLE_RETRIES}" },
                                            resumed = "单线程继续下载剩余部分")
                                    })
                                if (!parallel) {
                                    checkpoint?.discard() // A probe returning 200 must not retain old completed blocks.
                                    staged = temporary
                                }
                                val digest = MessageDigest.getInstance("SHA-256")
                                var total = 0L
                                val input = BufferedInputStream(if (parallel) Files.newInputStream(staged) else DownloadRetry.network { connection.inputStream })
                                DownloadRetry.useInput(input, remote = !parallel) {
                                    checkCancelled()
                                    if (parallel) rejectHtml(input) else DownloadRetry.network { rejectHtml(input) }
                                    val output = if (parallel) null else Files.newOutputStream(temporary).buffered() // Truncate every single-stream attempt.
                                    output.use {
                                        val buffer = ByteArray(64 * 1024)
                                        while (true) {
                                            checkCancelled()
                                            val read = if (parallel) input.read(buffer) else DownloadRetry.network { input.read(buffer) }
                                            if (read < 0) break
                                            if (read == 0) {
                                                if (parallel) throw IOException("读取已下载文件时未返回数据")
                                                throw DownloadRetry.NetworkFailure("下载未读到数据")
                                            }
                                            if (read.toLong() > CloudChecks.MAX_DOWNLOAD_BYTES - total) throw CloudException("下载实际大小超过512MiB")
                                            total += read
                                            if ((length >= 0 && total > length) || (expectedSize > 0 && total > expectedSize)) {
                                                throw CloudException("下载实际大小超过声明长度，已拒绝保存")
                                            }
                                            digest.update(buffer, 0, read)
                                            output?.write(buffer, 0, read)
                                            if (!parallel) report(total)
                                        }
                                    }
                                }
                                if ((length >= 0 && total != length) || (expectedSize > 0 && total != expectedSize)) {
                                    val expectedTotal = length.takeIf { it >= 0 } ?: expectedSize.takeIf { it > 0 }
                                    if (!parallel && expectedTotal != null && total < expectedTotal) throw DownloadRetry.NetworkFailure("下载响应提前结束")
                                    throw CloudException("下载不完整或资源大小已变化")
                                }
                                if (expectedSha != null && CloudChecks.hex(digest.digest()) != expectedSha) throw CloudException("SHA-256校验失败，已拒绝保存")
                                if (expectedBlob != null && CloudChecks.gitBlobSha(staged.toFile()) != expectedBlob) throw CloudException("Git blob校验失败，已拒绝保存")
                                checkCancelled()
                                ready = true
                                break
                            } finally { connection.disconnect() }
                        }
                        if (!ready) throw CloudException("下载重定向次数过多")
                    }
                    break
                } catch (_: ParallelDownload.NoRangeProgress) {
                    // No saved or newly downloaded bytes exist. Only this path may retry from zero.
                    checkCancelled()
                    val failedCheckpoint = checkpoint
                    checkpoint = null
                    staged = temporary
                    failedCheckpoint?.use { it.discard() }
                    singleStreamOnly = true
                    DownloadRetry.waitForRetry(checkCancelled, downloadRetryWait) { fallbackCountdown(it, continuing = false) }
                }
            }
            checkCancelled()
            // Publication is OUTSIDE all retries; never replace an existing target or replay an uncertain write.
            Files.move(staged, target)
            published = true
            try {
                val current = checkpoint
                if (current != null) current.discard()
                else resumeDirectory?.let { DownloadCheckpoint.discardExisting(it, key) }
            }
            catch (_: IOException) { throw CloudException("下载数据已完整暂存，但断点记录清理失败；未继续写入目标目录") }
            onProgress("下载完成")
            return target.toFile()
        } catch (error: Throwable) {
            primaryFailure = error
            // transfer() has joined every worker. A cleanup error must not change a primary failure into a retry.
            if (error !is CancellationException && !published) {
                try {
                    val current = checkpoint
                    if (current != null) current.discard()
                    else resumeDirectory?.let { DownloadCheckpoint.discardExisting(it, key) }
                } catch (_: IOException) { throw CloudException("${error.message}；断点清理失败，下次下载将重新核验") }
            }
            throw error
        } finally {
            try { checkpoint?.close() }
            catch (_: IOException) {
                if (primaryFailure == null) throw CloudException("下载数据已完整暂存，但断点句柄清理失败；未继续写入目标目录")
            } finally { runCatching { Files.deleteIfExists(temporary) } }
        }
    }

    private fun rejectHtml(input: BufferedInputStream) {
        input.mark(1024)
        val probe = ByteArray(512)
        val count = input.read(probe)
        input.reset()
        if (count > 0) {
            val start = String(probe, 0, count, Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n').lowercase(Locale.ROOT)
            if (start.startsWith("<!doctype html") || start.startsWith("<html") || start.startsWith("<head") || start.startsWith("<body")) {
                throw CloudException("下载内容是HTML错误页，已拒绝保存")
            }
        }
    }

    private fun validSha256(value: String): String {
        if (!Regex("[0-9a-fA-F]{64}").matches(value)) throw CloudException("资源SHA-256摘要格式无效")
        return value.lowercase(Locale.ROOT)
    }

    private fun JSONObject.gitSha(): String = CloudChecks.commit(getString("sha"))
    private fun visibilityChanged() = CloudException("仓库可见性已变化，请重新检查并确认上传")
    private fun staleRemote() = CloudException("远端HEAD在预览后变化，请重新预览；未强制覆盖远端")
    private fun frozen(values: List<String>): List<String> = Collections.unmodifiableList(values.toList())

    private inline fun <T> guardedDownload(block: () -> T): T = guarded {
        try {
            block()
        } catch (error: DownloadRetry.Exhausted) {
            checkCancelled()
            throw CloudException("${error.reason}；已重试${error.retries}次，已取消下载，请检查网络后重新发起")
        } catch (error: CloudException) {
            checkCancelled()
            throw error
        } catch (_: SocketTimeoutException) {
            checkCancelled()
            throw CloudException("下载连接或读取超时，请检查网络后重新发起下载")
        } catch (_: UnknownHostException) {
            checkCancelled()
            throw CloudException("下载域名解析失败，请检查网络或DNS")
        } catch (_: SSLException) {
            checkCancelled()
            throw CloudException("下载安全连接失败，请检查系统时间、证书或网络")
        } catch (_: IOException) {
            checkCancelled()
            throw CloudException("下载连接中断或暂存文件操作失败，请检查网络及应用可用空间")
        }
    }

    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (error: CloudException) {
        // Do not retain suppressed socket exceptions that might contain a signed request URL.
        throw CloudException(error.message ?: "云端操作失败")
    } catch (_: JSONException) {
        throw CloudException("GitHub返回无效或不完整的数据")
    } catch (_: IllegalArgumentException) {
        throw CloudException("参数无效，请核对仓库、分支、路径或HTTPS链接")
    } catch (_: IOException) {
        throw CloudException("网络或文件操作失败，临时下载已清理；上传请刷新远端并重新预览")
    } catch (_: SecurityException) {
        throw CloudException("没有访问网络或暂存文件的权限")
    }

    private companion object {
        const val API = "https://api.github.com"
        const val MAX_JSON_BYTES = 8 * 1024 * 1024
        const val MAX_ERROR_BYTES = 64 * 1024
        const val MAX_REDIRECTS = 5
    }
}
