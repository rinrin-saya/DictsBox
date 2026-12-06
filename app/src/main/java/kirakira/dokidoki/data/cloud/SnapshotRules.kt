package kirakira.dokidoki.data.cloud

import java.util.Locale

/** Upload-only, additive exclusions. Never changes the built-in rules used by downloads. */
internal class UploadBlacklist private constructor(private val patterns: List<Regex>) {
    fun excludes(relativePath: String, directory: Boolean = false): Boolean {
        val path = SafePackage.safeRelativePath(relativePath)
        return patterns.any { it.containsMatchIn(path) || (directory && it.containsMatchIn("$path/")) }
    }

    companion object {
        val EMPTY = UploadBlacklist(emptyList())

        /** One regex per nonblank, non-comment line; case-sensitive unless opted in, e.g. (?i). */
        fun compile(value: String): UploadBlacklist {
            require(value.length <= 16_384) { "上传黑名单最多16384个字符" }
            val patterns = value.lineSequence().mapIndexedNotNull { index, line ->
                if (line.isBlank() || line.trimStart().startsWith("#")) null else {
                    require(line.length <= 1024) { "上传黑名单第 ${index + 1} 行过长（最多1024个字符）" }
                    try { Regex(line) }
                    catch (_: IllegalArgumentException) {
                        throw IllegalArgumentException("上传黑名单第 ${index + 1} 行正则表达式无效")
                    }
                }
            }.toList()
            require(patterns.size <= 100) { "上传黑名单最多100条正则表达式" }
            return UploadBlacklist(patterns)
        }
    }
}

/** Source/configuration snapshots, not live Rime databases or deployment output. */
object SnapshotRules {
    private val excludedDirectories = setOf(
        ".git", ".github", ".gradle", ".idea", "build", "sync", "log", "logs", "cache", ".cache", "tmp", "temp",
    )
    private val compiledSuffixes = listOf(".table.bin", ".prism.bin", ".reverse.bin")

    fun accepts(relativePath: String): Boolean {
        val path = try {
            SafePackage.safeRelativePath(relativePath)
        } catch (_: IllegalArgumentException) {
            return false
        }
        val parts = path.lowercase(Locale.ROOT).split('/')
        if (parts.any { it in excludedDirectories || it.endsWith(".userdb") }) return false
        val name = parts.last()
        if (name in setOf("installation.yaml", "user.yaml", ".ds_store", "thumbs.db")) return false
        if (name.endsWith(".log") || ".log." in name || name.endsWith(".lock") ||
            name.endsWith(".tmp") || name.endsWith(".swp") || name.endsWith(".bak") || compiledSuffixes.any(name::endsWith)) return false
        // Text exports (*.userdb.txt) are portable user dictionaries and MUST remain included.
        if (name.endsWith(".userdb.kct") || name.endsWith(".userdb.rdb") || name.endsWith(".userdb.kct.old")) return false
        return true
    }
}
