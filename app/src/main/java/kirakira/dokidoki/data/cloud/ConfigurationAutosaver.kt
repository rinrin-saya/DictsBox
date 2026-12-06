package kirakira.dokidoki.data.cloud

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Debounce is cancellable; an entered write and the final close drain are not. */
internal class ConfigurationAutosaver(
    private val persist: () -> Unit,
    private val onError: (Exception) -> Unit,
    private val delayMillis: Long = 350,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val owner = SupervisorJob()
    private val scope = CoroutineScope(owner + dispatcher)
    private val lock = Any()
    private var pending: Job? = null
    private var finalDrain: Job? = null

    fun request() { schedule(delayMillis) }
    fun flush(): Job? = schedule(0)

    private fun schedule(waitMillis: Long): Job? = synchronized(lock) {
        if (finalDrain != null) return@synchronized null
        pending?.cancel()
        scope.launch {
            if (waitMillis > 0) delay(waitMillis)
            save()
        }.also { pending = it }
    }

    /** Detached from the UI/ViewModel scope, bounded to one last flush, then releases its owner. */
    fun close(): Job = synchronized(lock) {
        finalDrain?.let { return@synchronized it }
        pending?.cancel()
        scope.launch {
            try { save() } finally { scope.cancel() }
        }.also { finalDrain = it }
    }

    private suspend fun save() = withContext(NonCancellable) {
        try { persist() }
        catch (error: Exception) { onError(error) }
    }
}
