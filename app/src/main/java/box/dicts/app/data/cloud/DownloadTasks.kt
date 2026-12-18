package box.dicts.app.data.cloud

import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Saved download definitions, not resumable network jobs. Incomplete edits are persisted too. */
data class DownloadTask(val id: String, val name: String = "", val url: String = "", val fileName: String = "") {
    val displayName: String get() = name.ifBlank { "未命名任务" }
}

internal object DownloadTasks {
    const val MAX_TASKS = 200

    /** New profiles only; never merge presets into a saved task list or restore deleted tasks. */
    fun initialTasks(): List<DownloadTask> = listOf(
        DownloadTask("builtin-model", "模型",
            "https://github.com/amzxyz/rime-wanxiang-data/releases/download/LTS/wanxiang-lts-zh-hans.gram"),
    )

    /** Route by the original task URL, not a temporary or redirected download address. */
    fun targetPath(task: DownloadTask, path: String): String =
        SafePackage.safeRelativePath(if (task.url.contains("dicts", ignoreCase = true)) "dicts/$path" else path)

    fun read(json: JSONObject, previousUrl: String = "", previousFileName: String = ""): List<DownloadTask> {
        if (!json.has("downloadTasks")) return if (previousUrl.isBlank()) emptyList()
            else listOf(DownloadTask("imported-download", "下载任务", previousUrl, previousFileName))
        val array = json.getJSONArray("downloadTasks")
        require(array.length() <= MAX_TASKS) { "下载任务最多200项" }
        val result = List(array.length()) { index ->
            val item = array.getJSONObject(index)
            checked(DownloadTask(item.getString("id"), item.optString("name"), item.optString("url"), item.optString("fileName")))
        }
        require(result.map { it.id }.toSet().size == result.size) { "下载任务标识重复" }
        return result
    }

    fun json(tasks: List<DownloadTask>): JSONArray {
        require(tasks.size <= MAX_TASKS && tasks.map { it.id }.toSet().size == tasks.size) { "下载任务数量或标识无效" }
        return JSONArray().apply {
            tasks.forEach { task ->
                checked(task)
                put(JSONObject().put("id", task.id).put("name", task.name).put("url", task.url).put("fileName", task.fileName))
            }
        }
    }

    /** Missing in older profiles means no saved selection, not select-all. Ignore deleted IDs. */
    fun readSelection(json: JSONObject, tasks: List<DownloadTask>): Set<String> {
        val array = json.optJSONArray("selectedDownloadIds") ?: return emptySet()
        require(array.length() <= MAX_TASKS) { "下载任务勾选数量无效" }
        val alive = tasks.map { it.id }.toSet()
        return (0 until array.length()).map { array.optString(it) }.filter { it in alive }.toSet()
    }

    fun selectionJson(tasks: List<DownloadTask>, selected: Set<String>): JSONArray =
        JSONArray(tasks.filter { it.id in selected }.map { it.id })

    fun blank(existing: List<DownloadTask>, id: String = UUID.randomUUID().toString()): DownloadTask {
        require(existing.size < MAX_TASKS) { "下载任务最多200项" }
        require(existing.none { it.id == id }) { "下载任务标识重复" }
        return checked(DownloadTask(id, "下载任务 ${existing.size + 1}"))
    }

    /** Move definitions only; stable IDs keep selection, edits and progress attached to their task. */
    fun move(tasks: List<DownloadTask>, id: String, toIndex: Int): List<DownloadTask> {
        val from = tasks.indexOfFirst { it.id == id }
        if (from < 0 || toIndex !in tasks.indices || from == toIndex) return tasks
        return tasks.toMutableList().apply { add(toIndex, removeAt(from)) }
    }

    /** One HTTPS URL per line; validate the whole batch before creating any task. */
    fun addBatch(existing: List<DownloadTask>, text: String, id: () -> String = { UUID.randomUUID().toString() }): List<DownloadTask> {
        require(text.length <= 262144) { "批量链接过长" }
        val urls = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
        require(urls.isNotEmpty()) { "请填写下载链接，一行一条" }
        urls.forEach { DownloadLinks.parse(it) }
        val fresh = urls.filter { url -> existing.none { it.url.trim() == url } }
        require(existing.size + fresh.size <= MAX_TASKS) { "下载任务最多200项" }
        val additions = fresh.mapIndexed { index, url -> DownloadTask(id(), "下载任务 ${existing.size + index + 1}", url) }
        val result = existing + additions
        json(result)
        return result
    }

    fun checked(task: DownloadTask): DownloadTask {
        require(task.id.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { "下载任务标识无效" }
        require(task.name.length <= 120 && task.url.length <= 8192 && task.fileName.length <= 255) { "任务名称、链接或文件名过长" }
        return task
    }
}

/** Transient execution evidence; task definitions alone are persisted, not resumable IO jobs. */
enum class DownloadPhase { QUEUED, RESOLVING, DOWNLOADING, EXTRACTING, WRITING, COMPLETE, FAILED, CANCELLED, NOT_STARTED }

data class DownloadTaskProgress(
    val phase: DownloadPhase = DownloadPhase.QUEUED,
    val downloadedBytes: Long = 0,
    val totalBytes: Long? = null,
    val message: String = "",
    val targetTree: String = "",
    val completedPaths: List<String> = emptyList(),
    val possiblyIncompletePaths: List<String> = emptyList(),
    val skippedPaths: List<String> = emptyList(),
    val createdDirectories: List<String> = emptyList(),
    val notStartedPaths: List<String> = emptyList(),
) {
    // Retain the transfer fraction through extraction/writing; completion is always a full bar.
    val indicatorProgress: Float? get() = if (phase == DownloadPhase.COMPLETE) 1f else
        totalBytes?.takeIf { it > 0L }?.let { (downloadedBytes.toDouble() / it).coerceIn(0.0, 1.0).toFloat() }
    val showIndicator: Boolean get() = phase in setOf(DownloadPhase.RESOLVING, DownloadPhase.DOWNLOADING,
        DownloadPhase.EXTRACTING, DownloadPhase.WRITING, DownloadPhase.COMPLETE) || downloadedBytes > 0L
}

/** File-local counters restart on retries. The first positive count may include restored blocks. */
internal class DownloadSpeedMeter {
    private var lastBytes = 0L
    private var sampleBytes = 0L
    private var sampleTimeMs = 0L
    private var bytesPerSecond: Long? = null

    fun sample(bytes: Long, nowMs: Long): Long? {
        val reset = lastBytes == 0L || bytes < lastBytes
        lastBytes = bytes
        val elapsed = nowMs - sampleTimeMs
        if (reset || elapsed >= 500L) {
            bytesPerSecond = if (reset) null else (bytes - sampleBytes) * 1000L / elapsed
            sampleBytes = bytes
            sampleTimeMs = nowMs
        }
        return bytesPerSecond
    }
}

/** Execute in saved list order. Stop once; never replay an uncertain or completed operation. */
internal object DownloadBatch {
    fun selected(tasks: List<DownloadTask>, ids: Set<String>): List<DownloadTask> = tasks.filter { it.id in ids }

    fun run(tasks: List<DownloadTask>, check: () -> Unit,
        phase: (String, DownloadPhase) -> Unit, execute: (DownloadTask) -> Boolean) {
        for ((index, task) in tasks.withIndex()) {
            try {
                check()
                phase(task.id, DownloadPhase.RESOLVING)
                if (!execute(task)) {
                    phase(task.id, DownloadPhase.NOT_STARTED)
                    tasks.drop(index + 1).forEach { phase(it.id, DownloadPhase.NOT_STARTED) }
                    return
                }
                phase(task.id, DownloadPhase.COMPLETE)
            } catch (error: Exception) {
                phase(task.id, if (error is java.util.concurrent.CancellationException) DownloadPhase.CANCELLED else DownloadPhase.FAILED)
                tasks.drop(index + 1).forEach { phase(it.id, DownloadPhase.NOT_STARTED) }
                throw error
            }
        }
    }
}
