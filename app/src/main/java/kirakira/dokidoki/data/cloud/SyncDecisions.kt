package kirakira.dokidoki.data.cloud

import java.util.Locale

/** Pure three-way comparison: remote-only edits are never silently uploaded back as old local data. */
internal object SyncDecisions {
    data class Difference(
        val added: List<String>, val changed: List<String>, val unchanged: Int,
        val remoteAhead: List<String>, val conflicts: List<String>,
    )

    fun compare(local: Map<String, String>, remote: Map<String, String>, base: Map<String, String>?): Difference {
        val different = local.keys.filter { local[it] != remote[it] }
        val remoteAhead = if (base == null) emptyList() else different.filter {
            local[it] == base[it] && remote[it] != base[it]
        }.sorted()
        val candidates = different - remoteAhead.toSet()
        val added = candidates.filter { it !in remote }.sorted()
        val changed = candidates.filter { it in remote }.sorted()
        val conflicts = if (base == null) changed else candidates.filter {
            local[it] != base[it] && remote[it] != base[it]
        }.sorted()
        return Difference(added, changed, local.count { (path, sha) -> sha == remote[path] }, remoteAhead, conflicts)
    }

    fun checkPaths(local: Set<String>, remoteFiles: Set<String>, remoteDirectories: Set<String>) {
        val names = hashMapOf<String, String>()
        for (path in local + remoteFiles + remoteDirectories) {
            SafePackage.safeRelativePath(path)
            val parts = path.split('/')
            for (depth in 1..parts.size) {
                val prefix = parts.take(depth).joinToString("/")
                val old = names.putIfAbsent(prefix.lowercase(Locale.ROOT), prefix)
                if (old != null && old != prefix) throw CloudException("快照存在大小写父目录或文件冲突")
            }
        }
        for (path in local) {
            if (path in remoteDirectories) throw CloudException("本地文件与远端目录冲突")
            val parts = path.split('/')
            for (depth in 1 until parts.size) {
                val ancestor = parts.take(depth).joinToString("/")
                if (ancestor in local || ancestor in remoteFiles) throw CloudException("快照存在文件/目录结构冲突")
            }
        }
    }
}
