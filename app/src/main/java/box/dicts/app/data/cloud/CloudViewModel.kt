package box.dicts.app.data.cloud

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import box.dicts.app.data.BackgroundWork
import box.dicts.app.data.DownloadTransfer
import box.dicts.app.data.ReportProgress
import box.dicts.app.data.WorkProgress
import box.dicts.app.data.TASK_ACTION_UPLOAD_OPTIONS
import box.dicts.app.data.launchWithBackgroundWork
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Upload/download state is intentionally separate from the offline dictionary-processing queue. */
data class CloudUiState(
    val profile: CloudProfile = CloudProfile(),
    val loading: Boolean = true,
    val configurationReady: Boolean = false,
    val configurationLoaded: Boolean = false,
    val saving: Boolean = false,
    val notice: String? = null,
    val assetTaskId: String? = null,
    val packageTaskId: String? = null,
    val busy: Boolean = false,
    val uploading: Boolean = false,
    val uploadPageRequest: Int = 0,
    val uploadedFiles: Int = 0,
    val uploadTotalFiles: Int = 0,
    val cancellable: Boolean = true,
    val progress: String = "",
    val error: String? = null,
    val errorTitle: String = "操作失败",
    val tokenSaved: Boolean = false,
    val downloadTokenSaved: Boolean = false,
    val downloadConfigurationReady: Boolean = false,
    val selectedDownloadIds: Set<String> = emptySet(),
    val downloadProgress: Map<String, DownloadTaskProgress> = emptyMap(),
    val assets: List<RemoteAsset> = emptyList(),
    val upload: UploadPreview? = null,
    val packagePaths: List<String> = emptyList(),
    val installAdded: List<String> = emptyList(),
    val installOverwritten: List<String> = emptyList(),
    val installProtected: List<String> = emptyList(),
    val installReady: Boolean = false,
    val protectCustom: Boolean = true,
    val backups: Int = 0,
)

class CloudViewModel(context: Context, private val backgroundWork: BackgroundWork = BackgroundWork.None) : ViewModel() {
    private val context = context.applicationContext
    private val resolver = context.contentResolver
    private val preferences = CloudPreferences(context)
    private val directories = CloudDirectoryStore(resolver)
    private val _state = MutableStateFlow(CloudUiState())
    val state = _state.asStateFlow()
    private data class Configuration(val profile: CloudProfile, val token: String?, val downloadToken: String?) {
        override fun toString(): String = "CloudConfiguration(redacted)"
    }
    private val configuration = LatestConfigurationWriter(Configuration(CloudProfile(), null, null)) { value ->
        preferences.save(value.profile, value.token, value.downloadToken)
    }
    // Independent IO owner: the final drain must survive viewModelScope cancellation.
    private val autoSave = ConfigurationAutosaver(::persistConfiguration, { error ->
        _state.update { it.copy(error = error.message ?: "自动保存失败") }
    })
    private var confirmationLease: java.io.Closeable? = null
    private var uploadProfile: CloudProfile? = null
    private var job: Job? = null
    @Volatile private var worker: Job? = null
    @Volatile private var activeDownloadClient: GitHubCloudClient? = null
    @Volatile private var cleared = false
    private var uploadClient: GitHubCloudClient? = null
    private var uploadSources: UploadSources? = null
    private var downloaded = emptyMap<String, File>()
    private var install: CloudDirectoryStore.InstallPlan? = null
    private val stages = File(context.cacheDir, "cloud-staging")
    // Retired block caches are only opened for safe cleanup; new downloads use stages.
    private val downloadResumes = File(context.cacheDir, "cloud-downloads")
    private val legacyDownloadResumes = File(context.noBackupFilesDir, "cloud-downloads")
    private val backups = File(context.noBackupFilesDir, "cloud-recovery").apply { mkdirs() }

    init { reloadConfiguration() }

    fun reloadConfiguration() {
        launchOperation("读取配置", requiresConfiguration = false, foreground = false) {
            try {
                val oldCachesCleaned = listOf(legacyDownloadResumes, downloadResumes)
                    .map(DownloadCacheMaintenance::discardLegacy).all { it }
                if (!oldCachesCleaned) notice("部分旧下载缓存未能清理，将在下次读取配置时重试")
                val saved = preferences.load()
                configuration.replaceLoaded(Configuration(saved.profile, saved.token.takeIf { saved.error == null },
                    saved.downloadToken.takeIf { saved.downloadError == null }))
                _state.update { it.copy(profile = saved.profile, tokenSaved = saved.token.isNotEmpty(),
                    downloadTokenSaved = saved.downloadToken.isNotEmpty(),
                    error = listOfNotNull(saved.error, saved.downloadError).takeIf { errors -> errors.isNotEmpty() }?.joinToString("\n"),
                    configurationLoaded = true, configurationReady = saved.error == null,
                    downloadConfigurationReady = saved.downloadError == null,
                    selectedDownloadIds = saved.profile.selectedDownloadIds, downloadProgress = emptyMap()) }
            } finally { _state.update { it.copy(loading = false) } }
        }
    }

    private fun persistConfiguration() {
        try { configuration.flush() }
        catch (error: CloudException) { throw error }
        catch (_: Exception) { throw CloudException("自动保存失败，请检查应用存储后重试") }
        finally { _state.update { it.copy(saving = configuration.hasPending()) } }
    }

    private fun scheduleSave() {
        _state.update { it.copy(saving = configuration.hasPending()) }
        autoSave.request()
    }

    fun flushConfigurationNow() { autoSave.flush() }

    private fun changeProfile(schedule: Boolean = true, change: (CloudProfile) -> CloudProfile) {
        val next = configuration.update { configuration ->
            val profile = change(configuration.profile)
            configuration.copy(profile = profile.copy(selectedDownloadIds = profile.selectedDownloadIds.intersect(profile.downloadTasks.map { it.id }.toSet())))
        }
        _state.update { it.copy(profile = next.profile, selectedDownloadIds = next.profile.selectedDownloadIds, saving = configuration.hasPending()) }
        if (schedule) scheduleSave()
    }

    fun tokenInputValue(): String = if (_state.value.configurationLoaded) configuration.current().token.orEmpty() else ""

    fun updateToken(value: String) {
        if (!_state.value.configurationLoaded || _state.value.busy) return
        val next = value.trim()
        try { GitHubCloudClient(next) }
        catch (_: IllegalArgumentException) { _state.update { it.copy(error = "Token格式无效", configurationReady = false) }; return }
        configuration.update { it.copy(token = next) }
        dismissUpload()
        _state.update { it.copy(tokenSaved = next.isNotEmpty(), configurationReady = true) }
        scheduleSave()
    }

    fun downloadTokenInputValue(): String = if (_state.value.configurationLoaded) configuration.current().downloadToken.orEmpty() else ""

    fun updateDownloadToken(value: String) {
        if (!_state.value.configurationLoaded || _state.value.busy) return
        val next = value.trim()
        try { GitHubCloudClient(next) }
        catch (_: IllegalArgumentException) { _state.update { it.copy(error = "下载Token格式无效", errorTitle = "下载失败", downloadConfigurationReady = false) }; return }
        configuration.update { it.copy(downloadToken = next) }
        _state.update { it.copy(downloadTokenSaved = next.isNotEmpty(), downloadConfigurationReady = true,
            assets = emptyList(), assetTaskId = null) }
        scheduleSave()
    }

    private fun notice(value: String) { _state.update { it.copy(progress = value, notice = value) } }
    fun dismissNotice() { _state.update { it.copy(notice = null) } }

    private fun check() { worker?.ensureActive() }
    private fun status(value: String) { _state.update { it.copy(progress = value) } }
    private fun client() = GitHubCloudClient(configuration.current().token.orEmpty(), ::status, ::check).apply {
        uploadConnectionFactory?.let { connectionFactory = it }
    }
    private fun stage(): File {
        if (!stages.isDirectory && !stages.mkdirs()) throw CloudException("无法创建下载暂存目录")
        return Files.createTempDirectory(stages.toPath(), "task-").toFile()
    }

    private fun launchOperation(label: String, cancellable: Boolean = true, requiresConfiguration: Boolean = true, download: Boolean = false, upload: Boolean = false, foreground: Boolean = true, action: suspend (ReportProgress) -> Unit) {
        if (_state.value.busy) return
        if (requiresConfiguration && !(if (download) _state.value.downloadConfigurationReady else _state.value.configurationReady)) {
            _state.update { it.copy(error = "请先完成配置读取或重新输入Token", errorTitle = if (download) "下载失败" else "操作失败") }; return
        }
        _state.update { it.copy(busy = true, uploading = upload, uploadedFiles = 0,
            uploadTotalFiles = 0, // Only upload callbacks establish a total; preflight must not reuse an old preview.
            cancellable = cancellable, progress = label, error = null, errorTitle = if (download) "下载失败" else "操作失败") }
        try {
            job = viewModelScope.launchWithBackgroundWork(
                if (foreground) backgroundWork else BackgroundWork.None, label,
                onCancel = if (upload && cancellable) ({ cancel() }) else null,
                secondaryAction = if (upload) TASK_ACTION_UPLOAD_OPTIONS else null,
                category = if (download) box.dicts.app.data.TaskCategory.DOWNLOAD else box.dicts.app.data.TaskCategory.UPLOAD,
            ) { report ->
            try {
                withContext(Dispatchers.IO) {
                    worker = currentCoroutineContext()[Job]
                    if (requiresConfiguration) persistConfiguration()
                    action(report)
                }
            } catch (_: CancellationException) {
                notice(if (download) "已取消下载；已写入项不会撤销，请核对卡片结果" else "已取消；上传中断时请检查远端后重新操作")
            } catch (error: Exception) {
                val message = if (error is CloudException || error is IllegalArgumentException) error.message else null
                _state.update { it.copy(error = message ?: "云端操作失败，请检查网络、目录授权和剩余空间", errorTitle = if (download) "下载失败" else "操作失败") }
            } finally {
                // A dispatcher-changing cleanup must not resume into the cancelled job
                // before terminal state is published. Keep cleanup and publication together.
                withContext(NonCancellable) {
                    withContext(Dispatchers.IO) { pruneStages() }
                    worker = null
                    _state.update { it.copy(busy = false, uploading = false, cancellable = true, backups = backups.listFiles()?.count { file -> File(file, "READY").isFile && File(file, "restore.json").isFile } ?: 0) }
                    withContext(Dispatchers.Main.immediate) {
                        val preview = _state.value.upload
                        if (upload && preview != null && confirmationLease == null && !cleared) {
                            confirmationLease = backgroundWork.beginUploadConfirmation("确认上传",
                                if (preview.conflicts.isNotEmpty()) "覆盖" else "上传",
                                onCancel = { if (!_state.value.busy && _state.value.upload === preview) dismissUpload() },
                                onConfirm = { if (!_state.value.busy && _state.value.upload === preview) confirmUpload(preview.conflicts.isNotEmpty()) },
                                summary = "新增 ${preview.added.size} 个，修改 ${preview.changed.size} 个")
                        }
                    }
                }
            }
            }
        } catch (_: Exception) {
            _state.update { it.copy(busy = false, uploading = false, cancellable = true,
                error = "无法启动后台任务，请返回前台后重试") }
        }
    }

    /** Only unreferenced task-* directories directly inside this app-owned cache root are removed. */
    private fun pruneStages(): Boolean {
        if (!stages.exists()) return true
        return runCatching {
            if (java.nio.file.Files.isSymbolicLink(stages.toPath())) throw java.io.IOException("不清理链接目录")
            val root = stages.toPath().toRealPath()
            val keep = if (cleared) emptyList() else downloaded.values.map { it.toPath().toAbsolutePath().normalize() }
            java.nio.file.Files.newDirectoryStream(root).use { entries ->
                for (entry in entries) {
                    val checked = entry.toAbsolutePath().normalize()
                    if (checked.parent != root || !checked.fileName.toString().startsWith("task-") ||
                        java.nio.file.Files.isSymbolicLink(checked) || keep.any { it.startsWith(checked) }) continue
                    java.nio.file.Files.walkFileTree(checked, object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                        override fun visitFile(file: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                            java.nio.file.Files.deleteIfExists(file)
                            return java.nio.file.FileVisitResult.CONTINUE
                        }
                        override fun postVisitDirectory(dir: java.nio.file.Path, error: java.io.IOException?): java.nio.file.FileVisitResult {
                            if (error != null) throw error
                            java.nio.file.Files.deleteIfExists(dir)
                            return java.nio.file.FileVisitResult.CONTINUE
                        }
                    })
                }
            }
        }.isSuccess
    }

    override fun onCleared() {
        confirmationLease?.close()
        confirmationLease = null
        cleared = true
        job?.cancel()
        activeDownloadClient?.cancelActiveDownload()
        autoSave.close()
        // An active operation cleans after its streams close; otherwise there is no IO to race.
        if (!_state.value.busy) pruneStages()
        super.onCleared()
    }

    fun cancel() {
        if (_state.value.cancellable) {
            job?.cancel()
            activeDownloadClient?.cancelActiveDownload()
        }
    }

    fun openUploadOptions() { _state.update { it.copy(uploadPageRequest = it.uploadPageRequest + 1) } }

    fun consumeUploadOptionsRequest(request: Int) {
        _state.update { if (it.uploadPageRequest == request) it.copy(uploadPageRequest = 0) else it }
    }
    fun dismissError() { _state.update { it.copy(error = null, errorTitle = "操作失败") } }

    /** Keep raw, possibly incomplete edits; validation still runs before upload. */
    fun updateUploadProfile(change: (CloudProfile) -> CloudProfile) {
        if (!_state.value.configurationReady || _state.value.busy) return
        dismissUpload()
        changeProfile { current ->
            val edited = change(current)
            current.copy(repository = edited.repository, branch = edited.branch,
                directory = edited.directory, uploadBlacklist = edited.uploadBlacklist,
                commitName = edited.commitName, commitEmail = edited.commitEmail)
        }
    }

    fun saveProfile(profile: CloudProfile) {
        if (!_state.value.configurationReady || _state.value.busy) return
        val identity = try { UploadBlacklist.compile(profile.uploadBlacklist); profile.commitIdentity() }
        catch (error: IllegalArgumentException) { _state.update { it.copy(error = error.message) }; return }
        dismissUpload()
        changeProfile { it.copy(repository = profile.repository, branch = profile.branch,
            directory = profile.directory, uploadBlacklist = profile.uploadBlacklist,
            commitName = identity.name, commitEmail = identity.email) }
    }

    fun addDownloadTask(): String? {
        if (!_state.value.configurationLoaded || _state.value.busy) return null
        return try {
            val task = DownloadTasks.blank(_state.value.profile.downloadTasks)
            changeProfile { it.copy(downloadTasks = it.downloadTasks + task, selectedDownloadIds = it.selectedDownloadIds + task.id) }
            task.id
        } catch (error: Exception) { _state.update { it.copy(error = error.message ?: "无法新增任务") }; null }
    }

    fun addDownloadTasks(text: String): Boolean {
        if (!_state.value.configurationLoaded || _state.value.busy) return false
        return try {
            changeProfile { profile ->
                val previousIds = profile.downloadTasks.map { it.id }.toSet()
                val tasks = DownloadTasks.addBatch(profile.downloadTasks, text)
                profile.copy(downloadTasks = tasks, selectedDownloadIds = profile.selectedDownloadIds + tasks.filter { it.id !in previousIds }.map { it.id })
            }
            true
        } catch (error: Exception) { _state.update { it.copy(error = error.message ?: "无法添加任务") }; false }
    }

    fun toggleDownloadTaskSelection(id: String) {
        if (!_state.value.configurationLoaded || _state.value.busy || _state.value.profile.downloadTasks.none { it.id == id }) return
        changeProfile { it.copy(selectedDownloadIds = if (id in it.selectedDownloadIds) it.selectedDownloadIds - id else it.selectedDownloadIds + id) }
    }

    fun setAllDownloadsSelected(selected: Boolean) {
        if (!_state.value.configurationLoaded || _state.value.busy) return
        changeProfile { it.copy(selectedDownloadIds = if (selected) it.downloadTasks.map { task -> task.id }.toSet() else emptySet()) }
    }

    fun updateDownloadTask(task: DownloadTask) = updateDownloadTask(task.id) { task }

    /** Resolve each field edit against current state, not a task captured before recomposition. */
    fun updateDownloadTask(id: String, change: (DownloadTask) -> DownloadTask) {
        if (!_state.value.configurationLoaded || _state.value.busy) return
        try {
            val old = configuration.current().profile.downloadTasks.singleOrNull { it.id == id } ?: return
            val task = change(old)
            require(task.id == id) { "任务标识不能修改" }
            DownloadTasks.checked(task)
            if (old.url != task.url || old.fileName != task.fileName) {
                _state.update { it.copy(downloadProgress = it.downloadProgress - task.id) }
                if (_state.value.assetTaskId == task.id) _state.update { it.copy(assets = emptyList(), assetTaskId = null) }
                if (_state.value.packageTaskId == task.id) clearDownload()
            }
            changeProfile { profile -> profile.copy(
                downloadTasks = profile.downloadTasks.map { if (it.id == task.id) task else it },
                legacyDownload = DownloadProfileMigration.afterEditing(profile.legacyDownload, task.url),
            ) }
        } catch (error: Exception) { _state.update { it.copy(error = error.message ?: "任务修改失败") } }
    }

    fun moveDownloadTask(id: String, toIndex: Int) {
        if (!_state.value.configurationLoaded || _state.value.busy) return
        val tasks = configuration.current().profile.downloadTasks
        val from = tasks.indexOfFirst { it.id == id }
        if (from < 0 || toIndex !in tasks.indices || from == toIndex) return
        changeProfile { it.copy(downloadTasks = DownloadTasks.move(it.downloadTasks, id, toIndex)) }
    }

    fun deleteDownloadTask(id: String) {
        if (!_state.value.configurationLoaded || _state.value.busy) return
        if (_state.value.assetTaskId == id) _state.update { it.copy(assets = emptyList(), assetTaskId = null) }
        if (_state.value.packageTaskId == id) clearDownload()
        changeProfile { it.copy(downloadTasks = it.downloadTasks.filterNot { task -> task.id == id }) }
        _state.update { it.copy(downloadProgress = it.downloadProgress - id) }
    }

    fun setDirectory(uri: Uri, source: Boolean) {
        launchOperation("保存文件夹授权", requiresConfiguration = false, download = !source, foreground = false) {
            if (!_state.value.configurationLoaded) throw CloudException("请先读取配置")
            resolver.takePersistableUriPermission(uri, if (source) Intent.FLAG_GRANT_READ_URI_PERMISSION else
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            dismissUpload()
            install = null
            changeProfile(schedule = false) { old ->
                if (source) old.copy(sourceTree = uri.toString(), lastCommit = "", lastTarget = "")
                else old.copy(targetTree = uri.toString())
            }
            persistConfiguration()
            _state.update { it.copy(installReady = false) }
            notice("文件夹已选择")
        }
    }

    fun dismissUpload() {
        confirmationLease?.close()
        confirmationLease = null
        uploadClient = null; uploadSources = null; uploadProfile = null
        _state.update { it.copy(upload = null) }
    }

    /** The Upload button performs its scan internally; no separate preview action is exposed. */
    fun prepareUpload() = launchOperation("检查文件", upload = true) { report ->
        report(WorkProgress("检查文件"))
        dismissUpload()
        val profile = _state.value.profile
        profile.commitIdentity() // Validate restored metadata before reading files or contacting GitHub.
        if (profile.sourceTree.isEmpty()) throw CloudException("请先选择本地文件夹")
        val blacklist = UploadBlacklist.compile(profile.uploadBlacklist)
        val sources = uploadStore.uploadSources(Uri.parse(profile.sourceTree), blacklist)
        val connection = client()
        val last = profile.lastCommit.takeIf { profile.lastTarget == profile.targetKey() && it.isNotEmpty() }
        connection.onCheckProgress = { completed, total ->
            report(WorkProgress("检查文件 · $completed/$total", if (total > 0) (completed * 100L / total).toInt() else null))
        }
        val preview = connection.previewUploadSources(profile.location(), sources, last)
        if (preview.remoteAhead.isNotEmpty()) throw CloudException("远端已有更新，请先下载对齐：\n" + preview.remoteAhead.take(10).joinToString("\n"))
        if (!preview.hasChanges) { notice("没有需要上传的更改"); return@launchOperation }
        uploadSources = sources; uploadClient = connection; uploadProfile = profile
        withContext(Dispatchers.Main.immediate) {
            _state.update { it.copy(upload = preview) }
        }
    }

    fun confirmUpload(allowConflicts: Boolean) = launchOperation("上传中", upload = true) { report ->
        val profile = uploadProfile ?: throw CloudException("请重新点击上传")
        val preview = _state.value.upload ?: throw CloudException("请重新点击上传")
        if (profile.targetKey() != _state.value.profile.targetKey() ||
            profile.uploadBlacklist != _state.value.profile.uploadBlacklist ||
            profile.commitIdentity() != _state.value.profile.commitIdentity()) throw CloudException("上传目标、黑名单或提交身份已变化，请重新操作")
        if (preview.conflicts.isNotEmpty() && !allowConflicts) throw CloudException("请确认覆盖差异")
        val connection = uploadClient ?: throw CloudException("上传检查已失效")
        val sources = uploadSources ?: throw CloudException("请重新点击上传")
        dismissUpload() // Consume the plan even when a later verification/write fails.
        // The client outlives the preview job. Bind progress to the confirmation lease only.
        report(WorkProgress("核对文件"))
        connection.onCheckProgress = { completed, total ->
            report(WorkProgress("核对文件 · $completed/$total", if (total > 0) (completed * 100L / total).toInt() else null))
        }
        connection.onUploadProgress = { completed, total ->
            _state.update { it.copy(uploadedFiles = completed, uploadTotalFiles = total) }
            report(WorkProgress.upload(completed, total))
        }
        val result = connection.uploadSources(profile.location(), sources, preview, profile.commitIdentity())
        report(WorkProgress("保存上传记录"))
        changeProfile(schedule = false) { latest ->
            if (latest.targetKey() == profile.targetKey()) latest.copy(lastTarget = profile.targetKey(), lastCommit = result.commit)
            else latest
        }
        try { persistConfiguration() }
        catch (_: Exception) { throw CloudException("提交 ${result.commit.take(12)} 已上传，但本地记录保存失败；请检查远端，勿盲目重传") }
        notice("已上传 ${result.changedFiles} 个文件")
    }

    private fun clearDownload() {
        downloaded = emptyMap(); install = null
        _state.update { it.copy(packagePaths = emptyList(), packageTaskId = null, installReady = false, protectCustom = true, installAdded = emptyList(), installOverwritten = emptyList(), installProtected = emptyList()) }
    }

    private fun taskProgress(id: String, change: (DownloadTaskProgress) -> DownloadTaskProgress) {
        _state.update { state -> state.copy(downloadProgress = state.downloadProgress +
            (id to change(state.downloadProgress[id] ?: DownloadTaskProgress()))) }
    }

    private fun stagePackage(file: File, name: String, id: String, report: ReportProgress) {
        val files = if (SafePackage.isZip(file)) {
            report(WorkProgress("解压中"))
            taskProgress(id) { it.copy(phase = DownloadPhase.EXTRACTING, message = "") }
            val target = File(file.parentFile, "extracted")
            SafePackage.extractZip(file, target, ::check).associateWith { File(target, it) }
        } else {
            if (name.endsWith(".zip", true)) throw CloudException("返回内容不是ZIP，已拒绝写入")
            mapOf(SafePackage.safeRelativePath(name) to file)
        }
        if (files.isEmpty()) throw CloudException("下载包没有文件")
        downloaded = files
        _state.update { it.copy(packagePaths = files.keys.sorted()) }
    }

    // Narrow test seams: CI injects fake HTTPS and an isolated Android provider, never a public service.
    internal var uploadConnectionFactory: ((java.net.URL) -> java.net.HttpURLConnection)? = null
    internal var uploadStore: CloudDirectoryStore = directories
    internal var downloadConnectionFactory: ((java.net.URL) -> java.net.HttpURLConnection)? = null
    internal var downloadStore: CloudDirectoryStore = directories

    fun downloadTask(id: String) = startDownloads(setOf(id), allowAssetPicker = true)
    fun downloadSelectedTasks() = startDownloads(_state.value.selectedDownloadIds, allowAssetPicker = false)

    fun downloadAsset(asset: RemoteAsset) {
        val id = _state.value.assetTaskId ?: return
        if (asset !in _state.value.assets) { _state.update { it.copy(error = "附件列表已变化，请重新下载", errorTitle = "下载失败") }; return }
        startDownloads(setOf(id), allowAssetPicker = false, selectedAsset = asset)
    }

    private fun startDownloads(ids: Set<String>, allowAssetPicker: Boolean, selectedAsset: RemoteAsset? = null) =
        launchOperation("下载中", download = true) { report ->
            val target = _state.value.profile.targetTree
            if (target.isEmpty()) throw CloudException("请先选择统一解压路径；同名文件会直接覆盖且不备份")
            val tasks = DownloadBatch.selected(_state.value.profile.downloadTasks, ids)
            if (tasks.isEmpty()) throw CloudException("请先勾选下载任务")
            if (selectedAsset != null && (selectedAsset !in _state.value.assets || _state.value.assetTaskId !in ids))
                throw CloudException("附件列表已变化，请重新下载")
            _state.update { state -> state.copy(downloadProgress = state.downloadProgress + tasks.associate {
                it.id to DownloadTaskProgress(targetTree = target)
            }) }
            var position = 0
            DownloadBatch.run(tasks, ::check, { id, phase -> taskProgress(id) { it.copy(phase = phase) } }) { task ->
                val order = "任务 ${++position}/${tasks.size}"
                val reportTask: ReportProgress = { progress ->
                    report(progress.copy(stage = "${progress.stage} · $order"))
                }
                reportTask(WorkProgress("解析中"))
                var terminalCleanup = false
                var downloadedReady = false
                try {
                    clearDownload()
                    pruneStages() // Release the preceding task only after all its streams have closed.
                    _state.update { it.copy(assets = emptyList(), assetTaskId = null, packageTaskId = task.id) }
                    if (!fetchTask(task, allowAssetPicker && tasks.size == 1, selectedAsset, reportTask)) false
                    else {
                        downloadedReady = true
                        check()
                        val files = downloaded.mapKeys { (path, _) -> DownloadTasks.targetPath(task, path) }
                        reportTask(WorkProgress("写入中"))
                        taskProgress(task.id) { it.copy(phase = DownloadPhase.WRITING, message = "") }
                        downloadStore.overwrite(Uri.parse(target), files, ::check) { report ->
                            taskProgress(task.id) { it.copy(completedPaths = report.completedPaths,
                                possiblyIncompletePaths = report.possiblyIncompletePaths, skippedPaths = report.skippedPaths,
                                createdDirectories = report.createdDirectories, notStartedPaths = report.notStartedPaths) }
                        }
                        // Keep the completed phase, transfer totals, and verified write evidence visible.
                        taskProgress(task.id) { it.copy(message = "") }
                        terminalCleanup = true
                        true
                    }
                } catch (error: Exception) {
                    terminalCleanup = error !is CancellationException || downloadedReady
                    val message = when (error) {
                        is CancellationException -> "已取消；已写入项不会撤销，请核对结果清单"
                        is CloudException, is IllegalArgumentException -> error.message ?: "下载或写入失败"
                        else -> "下载或写入失败，请检查目录授权、网络及剩余空间"
                    }
                    // Keep write evidence, but release only failed app-owned staged payloads.
                    if (error !is CancellationException) clearDownload()
                    taskProgress(task.id) { it.copy(message = message + "；目标写入未自动重试或回滚") }
                    throw error
                } finally {
                    if (terminalCleanup) {
                        // Writers have returned: release the final task as well as its predecessors.
                        clearDownload()
                        if (!pruneStages()) taskProgress(task.id) { progress ->
                            progress.copy(message = listOf(progress.message, "部分下载缓存未能清理，将在下次任务或启动时重试")
                                .filter { it.isNotBlank() }.joinToString("；"))
                        }
                    }
                }
            }
        }

    /** Returns false only for a single Release-page task waiting for explicit attachment selection. */
    private fun fetchTask(task: DownloadTask, allowAssetPicker: Boolean, selectedAsset: RemoteAsset?,
        report: ReportProgress): Boolean {
        var offset = 0L
        var repositoryTotal: Long? = null
        val speed = DownloadSpeedMeter()
        val connection = GitHubCloudClient(configuration.current().downloadToken.orEmpty(), { message ->
            status(message)
            taskProgress(task.id) { it.copy(message = message) }
        }, ::check, { bytes, total ->
            val transfer = DownloadTransfer(offset + bytes, repositoryTotal ?: total,
                speed.sample(bytes, SystemClock.elapsedRealtime()))
            taskProgress(task.id) { it.copy(phase = DownloadPhase.DOWNLOADING,
                downloadedBytes = transfer.downloadedBytes, totalBytes = transfer.totalBytes) }
            val fraction = _state.value.downloadProgress[task.id]?.indicatorProgress
            report(WorkProgress("下载中", fraction?.let { (it * 100).toInt() }, download = transfer))
        }).apply {
            downloadConnectionFactory?.let { connectionFactory = it }
        }
        activeDownloadClient = connection
        try {
        if (selectedAsset != null) {
            stagePackage(connection.download(selectedAsset, File(stage(), "payload")), selectedAsset.name, task.id, report)
            return true
        }
        when (val link = DownloadLinks.parse(task.url)) {
            is DownloadLink.Release -> {
                val assets = connection.releaseAssets(link.repository, link.tag, link.latest)
                if (link.assetName == null) {
                    if (!allowAssetPicker) throw CloudException("批量下载请使用指定具体附件的链接；未写入此任务")
                    if (assets.isEmpty()) throw CloudException("该发行版没有附件")
                    _state.update { it.copy(assets = assets, assetTaskId = task.id) }
                    taskProgress(task.id) { it.copy(message = "请选择具体附件后下载；尚未写入") }
                    notice("请选择下载附件")
                    return false
                }
                val asset = assets.singleOrNull { it.name == link.assetName }
                    ?: throw CloudException("该Release没有链接指定的附件，请核对链接")
                stagePackage(connection.download(asset, File(stage(), "payload")), asset.name, task.id, report)
            }
            is DownloadLink.Repository -> {
                val location = connection.resolveRepositoryLink(link)
                val root = stage()
                if (!link.directory) {
                    val asset = connection.repositoryFile(location.repository, location.branch, location.directory)
                    stagePackage(connection.download(asset, File(root, "payload")), asset.name, task.id, report)
                } else {
                    val assets = connection.repositoryFiles(location.repository, location.branch, location.directory)
                    repositoryTotal = assets.values.sumOf { it.size }
                    val files = linkedMapOf<String, File>()
                    for ((path, asset) in assets) {
                        check()
                        val file = File(root, path)
                        if (!file.parentFile!!.isDirectory && !file.parentFile!!.mkdirs()) throw CloudException("无法创建下载目录")
                        files[path] = connection.download(asset, file)
                        offset += file.length()
                    }
                    downloaded = files
                    _state.update { it.copy(packagePaths = files.keys.sorted()) }
                }
            }
            is DownloadLink.Direct -> {
                val name = SafePackage.safeRelativePath(task.fileName.trim().ifEmpty { link.fileName })
                if ('/' in name) throw CloudException("保存文件名不能含目录")
                stagePackage(connection.downloadUrl(link.url, File(stage(), "payload")), name, task.id, report)
            }
        }
        return true
        } finally {
            if (activeDownloadClient === connection) activeDownloadClient = null
        }
    }

    fun stripOuterDirectory() {
        if (_state.value.busy || downloaded.isEmpty()) return
        val prefixes = downloaded.keys.map { it.substringBefore('/', "") }.toSet()
        if (prefixes.size != 1 || prefixes.single().isEmpty()) {
            _state.update { it.copy(error = "不是统一的单层外目录，不能移除") }; return
        }
        downloaded = downloaded.mapKeys { it.key.substringAfter('/') }
        install = null
        _state.update { it.copy(packagePaths = downloaded.keys.sorted(), installReady = false) }
    }

    fun setProtectCustom(value: Boolean) {
        if (_state.value.busy) return
        install = null
        _state.update { it.copy(protectCustom = value, installReady = false) }
    }

    fun previewInstall() = launchOperation("检查目标新增、覆盖及保护文件", download = true) {
        install = null
        _state.update { it.copy(installReady = false) }
        val target = _state.value.profile.targetTree
        if (target.isEmpty()) throw CloudException("请先选择下载目标目录")
        val plan = directories.preview(Uri.parse(target), downloaded, ::check, _state.value.protectCustom)
        install = plan
        _state.update { it.copy(installReady = true, installAdded = plan.added, installOverwritten = plan.overwritten, installProtected = plan.protected) }
        status("写入预览就绪：不删除额外文件，覆盖前先备份；请核对个人补丁保护设置")
    }

    fun confirmInstall() = launchOperation("备份并写入文件", cancellable = false, download = true) {
        val plan = install ?: throw CloudException("请先重新预览目标目录")
        install = null
        _state.update { it.copy(installReady = false) }
        val count = directories.install(plan, File(backups, UUID.randomUUID().toString()), ::check)
        notice("已写入 $count 个文件")
    }

    /** User-triggered SAF export only; credentials are never part of this archive. */
    fun exportTo(uri: Uri, recovery: Boolean = false) = launchOperation("导出ZIP", download = true) {
        val files = if (recovery) backups.listFiles().orEmpty().filter { File(it, "restore.json").isFile }
            .flatMap { root -> root.walkTopDown().filter { it.isFile }.toList() }
            .associateBy { it.relativeTo(backups).invariantSeparatorsPath } else downloaded
        if (files.isEmpty()) throw CloudException("没有可导出的暂存文件或恢复备份")
        val output = resolver.openOutputStream(uri, "wt") ?: throw CloudException("导出目标不可写")
        ZipOutputStream(output.buffered()).use { zip ->
            for ((path, file) in files) {
                check()
                zip.putNextEntry(ZipEntry(SafePackage.safeRelativePath(path)))
                file.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) { check(); val count = input.read(buffer); if (count < 0) break; if (count > 0) zip.write(buffer, 0, count) }
                }
                zip.closeEntry()
            }
        }
        notice("ZIP已导出")
    }


}
