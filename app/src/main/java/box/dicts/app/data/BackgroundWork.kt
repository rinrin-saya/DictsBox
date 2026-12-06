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

internal fun CoroutineScope.launchWithBackgroundWork(
    work: BackgroundWork,
    label: String,
    onStop: () -> Unit = {},
    block: suspend CoroutineScope.() -> Unit,
): Job {
    val task = launch(start = CoroutineStart.LAZY, block = block)
    val lease = try {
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
    private data class Entry(val label: String, val onStop: () -> Unit)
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
    fun stopAll() {
        val callbacks = synchronized(this) {
            stopping = entries.isNotEmpty()
            entries.values.map { it.onStop }
        }
        callbacks.forEach { runCatching { it() } }
    }
}
