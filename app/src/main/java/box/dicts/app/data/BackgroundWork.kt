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

    companion object { val None = BackgroundWork { _, _ -> Closeable { } } }
}

/** A percentage describes the current stage only. Never put paths or remote names here. */
internal data class WorkProgress(val stage: String, val percent: Int? = null) {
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

internal data class TaskNotification(val title: String, val text: String, val progress: WorkProgress? = null)

internal fun CoroutineScope.launchWithBackgroundWork(
    work: BackgroundWork,
    label: String,
    onStop: () -> Unit = {},
    block: suspend CoroutineScope.(ReportProgress) -> Unit,
): Job {
    // The lazy job cannot read the lease until begin succeeds and task.start() runs.
    lateinit var lease: Closeable
    val task = launch(start = CoroutineStart.LAZY) {
        val progressLease = lease as? ProgressLease
        block { progressLease?.update(it) }
    }
    lease = try {
        work.begin(label) {
            try { onStop() } finally { task.cancel(CancellationException("后台任务已停止")) }
        }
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
    private data class Entry(val label: String, val onStop: () -> Unit, var progress: WorkProgress? = null)
    private val entries = linkedMapOf<Long, Entry>()
    private var sequence = 0L
    private var stopping = false

    @Synchronized fun add(label: String, onStop: () -> Unit): Long {
        check(!stopping) { "后台任务正在停止，请稍后重试" }
        val id = ++sequence
        entries[id] = Entry(label, onStop)
        return id
    }
    @Synchronized fun remove(id: Long) {
        entries.remove(id)
        if (entries.isEmpty()) stopping = false
    }
    @Synchronized fun labels(): List<String> = entries.values.map { it.label }
    @Synchronized fun update(id: Long, progress: WorkProgress): Boolean {
        val entry = entries[id] ?: return false
        if (stopping || entry.progress == progress) return false
        entry.progress = progress
        return true
    }
    @Synchronized fun snapshot(): TaskNotification {
        // Keep the oldest progress-bearing lease in front, independent of callback rate.
        val current = entries.values.firstOrNull { it.progress != null }
            ?: return TaskNotification("词库后台任务", labels().distinct().joinToString(" · ").ifEmpty { "任务已结束" })
        val progress = requireNotNull(current.progress)
        val others = if (entries.size > 1) " · 另有 ${entries.size - 1} 项" else ""
        val suffix = progress.percent?.let { " · $it%" }.orEmpty()
        return TaskNotification(current.label + others, progress.stage + suffix, progress)
    }
    fun stopAll() {
        val callbacks = synchronized(this) {
            stopping = entries.isNotEmpty()
            entries.values.map { it.onStop }
        }
        callbacks.forEach { runCatching { it() } }
    }
}
