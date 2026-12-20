package box.dicts.app.data

import java.io.Closeable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Production injects foreground support; isolated ViewModel tests need no Android service. */
fun interface BackgroundWork {
    fun begin(label: String, onStop: () -> Unit): Closeable

    fun begin(
        label: String,
        onStop: () -> Unit,
        onCancel: (() -> Unit)?,
        onPause: (() -> Unit)?,
        onResume: (() -> Unit)?,
        secondaryAction: String?,
        onConfirm: (() -> Unit)? = null,
    ): Closeable = begin(label, onStop)

    fun beginCategorized(
        category: TaskCategory, label: String, onStop: () -> Unit,
        onCancel: (() -> Unit)?, onPause: (() -> Unit)?, onResume: (() -> Unit)?, secondaryAction: String?,
        onConfirm: (() -> Unit)? = null,
    ): Closeable = begin(label, onStop, onCancel, onPause, onResume, secondaryAction, onConfirm)

    fun beginUploadConfirmation(label: String, confirmTitle: String, onCancel: () -> Unit, onConfirm: () -> Unit,
        summary: String? = null): Closeable =
        beginCategorized(
            category = TaskCategory.UPLOAD, label = label, onStop = onCancel, onCancel = onCancel,
            onPause = null, onResume = null, secondaryAction = null, onConfirm = onConfirm,
        ).also { lease ->
            (lease as? ProgressLease)?.update(WorkProgress(summary ?: "等待确认上传", confirmationTitle = confirmTitle))
        }

    /** Synchronize an app-initiated resume without invoking the notification callback again. */
    fun clearPaused(label: String): Boolean = false

    companion object { val None = BackgroundWork { _, _ -> Closeable { } } }
}

internal data class DownloadTransfer(val downloadedBytes: Long, val totalBytes: Long?, val bytesPerSecond: Long?)

/** A percentage describes the current stage only. Never put paths or remote names here. */
internal data class WorkProgress(
    val stage: String,
    val percent: Int? = null,
    val confirmationTitle: String? = null,
    val download: DownloadTransfer? = null,
    val detail: String? = null,
) {
    companion object {
        fun upload(completed: Int, total: Int): WorkProgress = when {
            total <= 0 -> WorkProgress("核对文件")
            completed >= total -> WorkProgress("提交中 · 已上传 $total 个文件")
            else -> WorkProgress("上传文件 · $completed/$total", (completed * 100L / total).toInt())
        }
    }
}

internal typealias ReportProgress = (WorkProgress) -> Unit

internal interface ProgressLease : Closeable {
    fun update(progress: WorkProgress)
}

internal const val TASK_ACTION_UPLOAD_OPTIONS = "upload_options"

enum class TaskCategory(val channelId: String, val title: String, val notificationId: Int) {
    DICTIONARY("dictionary-processing", "词库处理", 1001),
    DOWNLOAD("downloads", "下载", 1002),
    UPLOAD("uploads", "上传", 1003),
}

internal data class TaskNotification(
    val title: String,
    val text: String,
    val progress: WorkProgress? = null,
    val taskId: Long? = null,
    val supportsCancel: Boolean = false,
    val supportsPauseResume: Boolean = false,
    val paused: Boolean = false,
    val secondaryAction: String? = null,
    val category: TaskCategory = TaskCategory.DICTIONARY,
    val confirmationTitle: String? = null,
)

internal fun CoroutineScope.launchWithBackgroundWork(
    work: BackgroundWork,
    label: String,
    onStop: () -> Unit = {},
    onCancel: (() -> Unit)? = null,
    onPause: (() -> Unit)? = null,
    onResume: (() -> Unit)? = null,
    secondaryAction: String? = null,
    category: TaskCategory = TaskCategory.DICTIONARY,
    block: suspend CoroutineScope.(ReportProgress) -> Unit,
): Job {
    // The lazy job cannot read the lease until begin succeeds and task.start() runs.
    lateinit var lease: Closeable
    val task = launch(start = CoroutineStart.LAZY) {
        val progressLease = lease as? ProgressLease
        block { progressLease?.update(it) }
    }
    val stopTask = {
        try { onStop() } finally { task.cancel(CancellationException("后台任务已停止")) }
    }
    val cancelTask: (() -> Unit)? = onCancel?.let { cancel ->
        { try { cancel() } finally { task.cancel(CancellationException("后台任务已取消")) } }
    }
    lease = try {
        work.beginCategorized(category, label, stopTask, cancelTask, onPause, onResume, secondaryAction)
    } catch (error: Throwable) {
        task.cancel()
        throw error
    }
    task.invokeOnCompletion { lease.close() }
    task.start()
    return task
}

/** Stable lease IDs prevent one finishing task from releasing another task's foreground owner. */
internal class BackgroundTaskRegistry {
    private data class Entry(
        val label: String,
        val onStop: () -> Unit,
        val onCancel: (() -> Unit)?,
        val onPause: (() -> Unit)?,
        val onResume: (() -> Unit)?,
        val secondaryAction: String?,
        val category: TaskCategory,
        val onConfirm: (() -> Unit)?,
        var progress: WorkProgress? = null,
        var paused: Boolean = false,
        var cancelling: Boolean = false,
    )
    private val entries = linkedMapOf<Long, Entry>()
    private var sequence = 0L
    private var stopping = false

    fun add(label: String, onStop: () -> Unit): Long =
        add(label, onStop, null, null, null, null)

    @Synchronized fun add(
        label: String,
        onStop: () -> Unit,
        onCancel: (() -> Unit)?,
        onPause: (() -> Unit)?,
        onResume: (() -> Unit)?,
        secondaryAction: String?,
        category: TaskCategory = TaskCategory.DICTIONARY,
        onConfirm: (() -> Unit)? = null,
    ): Long {
        check(!stopping) { "后台任务正在停止，请稍后重试" }
        val id = ++sequence
        entries[id] = Entry(label, onStop, onCancel, onPause, onResume, secondaryAction, category, onConfirm)
        return id
    }
    @Synchronized fun remove(id: Long) {
        entries.remove(id)
        if (entries.isEmpty()) stopping = false
    }
    @Synchronized fun labels(): List<String> = entries.values.map { it.label }

    private fun progressText(progress: WorkProgress): String =
        listOf(progress.stage, progress.detail, progress.percent?.let { "$it%" })
            .filter { !it.isNullOrBlank() }.joinToString(" · ")
    @Synchronized fun update(id: Long, progress: WorkProgress): Boolean {
        val entry = entries[id] ?: return false
        if (stopping || entry.cancelling || entry.progress == progress) return false
        entry.progress = progress
        return true
    }
    @Synchronized fun snapshots(): List<TaskNotification> = TaskCategory.entries.mapNotNull { category ->
        if (entries.values.any { it.category == category }) snapshot(category) else null
    }
    @Synchronized fun snapshot(category: TaskCategory? = null): TaskNotification {
        val eligible = entries.filterValues { category == null || it.category == category }
        // Keep the oldest progress-bearing lease in front, independent of callback rate.
        val current = eligible.entries.firstOrNull { it.value.progress != null } ?: eligible.entries.firstOrNull()
            ?: return TaskNotification("词库处理", "任务已结束")
        val id = current.key
        val entry = current.value
        val progress = entry.progress
        val title = if (progress != null) entry.label + if (eligible.size > 1) " · 另有 " + (eligible.size - 1) + " 项" else ""
            else entry.category.title
        val text = if (progress != null) progressText(progress)
            else eligible.values.map { it.label }.distinct().joinToString(" · ").ifEmpty { "任务进行中" }
        return TaskNotification(
            title = title,
            text = if (entry.paused) "$text · 已暂停" else text,
            progress = progress,
            taskId = id,
            supportsCancel = entry.onCancel != null && !entry.cancelling,
            supportsPauseResume = entry.category != TaskCategory.DICTIONARY && !entry.cancelling && entry.onPause != null && entry.onResume != null,
            paused = entry.paused,
            secondaryAction = entry.secondaryAction,
            category = entry.category,
            confirmationTitle = progress?.confirmationTitle,
        )
    }
    fun cancel(id: Long) {
        val callback = synchronized(this) {
            val entry = entries[id] ?: return
            if (stopping || entry.cancelling || entry.onCancel == null) return
            entry.cancelling = true
            entry.onCancel
        }
        callback?.invoke()
    }
    fun pause(id: Long) {
        val callback = synchronized(this) {
            val entry = entries[id] ?: return
            if (stopping || entry.cancelling || entry.paused || entry.onPause == null || entry.onResume == null) return
            entry.paused = true
            entry.onPause
        }
        callback?.invoke()
    }
    fun clearPaused(label: String): Boolean {
        synchronized(this) {
            val entry = entries.values.firstOrNull { it.label == label && it.paused } ?: return false
            entry.paused = false
            return true
        }
    }
    fun confirm(id: Long) {
        val callback = synchronized(this) {
            val entry = entries[id] ?: return
            if (stopping || entry.cancelling || entry.progress?.confirmationTitle == null) return
            entry.cancelling = true
            entry.onConfirm
        }
        callback?.invoke()
    }
    fun resume(id: Long) {
        val callback = synchronized(this) {
            val entry = entries[id] ?: return
            if (stopping || entry.cancelling || !entry.paused || entry.onResume == null) return
            entry.paused = false
            entry.onResume
        }
        callback?.invoke()
    }
    fun stopAll() {
        val callbacks = synchronized(this) {
            stopping = entries.isNotEmpty()
            entries.values.map { it.onStop }
        }
        callbacks.forEach { runCatching { it() } }
    }
}
