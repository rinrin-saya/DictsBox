package kirakira.dokidoki.data.cloud

import org.json.JSONObject

/** Older previews never saved the source selector. Preserve all candidates instead of guessing. */
internal object DownloadProfileMigration {
    data class Settings(val url: String, val fileName: String, val legacy: String)
    private val oldKeys = listOf("downloadRepository", "downloadRef", "downloadPath", "releaseTag", "customUrl")

    fun read(json: JSONObject): Settings {
        if (json.has("downloadUrl")) return Settings(json.optString("downloadUrl"), json.optString("fileName"), json.optString("legacyDownload"))
        val repo = json.optString("downloadRepository")
        val direct = json.optString("customUrl")
        val legacy = if (repo.isBlank() && direct.isBlank()) "" else JSONObject().apply {
            oldKeys.filter { json.has(it) }.forEach { put(it, json.get(it)) }
        }.toString()
        return Settings(if (repo.isBlank()) direct else "", json.optString("fileName").takeUnless { it == "download.zip" }.orEmpty(), legacy)
    }

    /** Only an explicitly saved, valid new link replaces ambiguous old download settings. */
    fun afterEditing(legacy: String, url: String): String =
        if (url.isNotBlank() && runCatching { DownloadLinks.parse(url) }.isSuccess) "" else legacy

    fun description(legacy: String): String = runCatching {
        val json = JSONObject(legacy)
        listOf("downloadRepository" to "仓库", "downloadRef" to "引用", "downloadPath" to "路径",
            "releaseTag" to "Release标签", "customUrl" to "直链")
            .mapNotNull { (key, label) -> json.optString(key).takeIf { it.isNotEmpty() }?.let { "$label：$it" } }
            .joinToString("；")
    }.getOrDefault("原下载参数已保留")
}
