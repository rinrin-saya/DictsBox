package kirakira.dokidoki.data.cloud

import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/** Pure URL routing. Only official GitHub web/raw hosts opt into API authentication. */
internal sealed interface DownloadLink {
    data class Release(val repository: String, val tag: String = "latest", val latest: Boolean = true,
        val assetName: String? = null) : DownloadLink
    data class Repository(val repository: String, val refAndPath: List<String>, val directory: Boolean,
        val explicitRef: String? = null, val refNamespace: String = "") : DownloadLink
    data class Direct(val url: String, val fileName: String) : DownloadLink
}

internal object DownloadLinks {
    fun parse(value: String): DownloadLink {
        try {
            val input = value.trim()
            require(input.isNotEmpty() && input.length <= 8192)
            val uri = try { URI(input) } catch (_: java.net.URISyntaxException) { throw IllegalArgumentException() }
            val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
            val github = host in setOf("github.com", "www.github.com", "raw.githubusercontent.com")
            // GitHub line anchors are navigation only. Other links retain the no-fragment rule.
            val url = CloudChecks.httpsUrl(if (github) input.substringBefore('#') else input)
            if (!github) return DownloadLink.Direct(url.toExternalForm(), suggestedName(uri.rawPath.orEmpty()))
            val raw = uri.rawPath.orEmpty().removePrefix("/").removeSuffix("/")
            val parts = raw.split('/').map(::decode)
            require(parts.size >= 2 && parts.none { it.isEmpty() || it == "." || it == ".." })
            val repo = CloudChecks.repository(parts.take(2).joinToString("/").removeSuffix(".git"))
            if (host == "raw.githubusercontent.com") return repository(repo, parts.drop(2), false)
            if (parts.size == 2) return DownloadLink.Repository(repo, emptyList(), true, "HEAD")
            val tail = parts.drop(3)
            return when (parts[2]) {
                "blob", "raw" -> repository(repo, tail, false)
                "tree" -> repository(repo, tail, true)
                "archive" -> {
                    val archive = if (tail.take(2) in listOf(listOf("refs", "heads"), listOf("refs", "tags"))) tail.drop(2) else tail
                    require(archive.isNotEmpty() && archive.last().endsWith(".zip", true))
                    DownloadLink.Repository(repo, emptyList(), true, CloudChecks.ref(tail.joinToString("/").dropLast(4)))
                }
                "releases" -> release(repo, tail)
                else -> throw CloudException("该GitHub链接不是仓库、文件／目录、ZIP或Release下载链接")
            }
        } catch (_: IllegalArgumentException) {
            // URI/decoder errors can include a signed URL; never expose their messages.
            throw CloudException("请填写有效的HTTPS文件链接或GitHub仓库、文件／目录、Release链接")
        }
    }

    private fun repository(repo: String, raw: List<String>, directory: Boolean): DownloadLink.Repository {
        val qualified = raw.take(2) in listOf(listOf("refs", "heads"), listOf("refs", "tags"))
        val namespace = if (qualified) raw.take(2).joinToString("/", postfix = "/") else ""
        val tail = if (qualified) raw.drop(2) else raw
        val parts = tail.flatMap { it.split('/') }
        require(parts.size in (if (directory) 1 else 2)..32)
        SafePackage.safeRelativePath(parts.joinToString("/"))
        return DownloadLink.Repository(repo, parts, directory, refNamespace = namespace)
    }

    private fun release(repo: String, tail: List<String>): DownloadLink.Release = when {
        tail.isEmpty() || tail == listOf("latest") -> DownloadLink.Release(repo)
        tail.first() in listOf("tag", "expanded_assets") && tail.size >= 2 ->
            DownloadLink.Release(repo, CloudChecks.ref(tail.drop(1).joinToString("/")), latest = false)
        tail.take(2) == listOf("latest", "download") && tail.size == 3 ->
            DownloadLink.Release(repo, assetName = assetName(tail.last()))
        tail.first() == "download" && tail.size >= 3 ->
            DownloadLink.Release(repo, CloudChecks.ref(tail.drop(1).dropLast(1).joinToString("/")),
                latest = false, assetName = assetName(tail.last()))
        else -> throw CloudException("无法识别该Release链接，请使用发行页或附件下载链接")
    }

    private fun assetName(value: String): String = SafePackage.safeRelativePath(value).also { require('/' !in it) }
    private fun decode(value: String): String = URLDecoder.decode(value.replace("+", "%2B"), "UTF-8").also {
        require('\uFFFD' !in it && it.none { char -> Character.isISOControl(char) })
    }
    private fun suggestedName(path: String): String = try {
        assetName(decode(path.substringAfterLast('/')).ifBlank { "download" })
    } catch (_: IllegalArgumentException) { "download" }
}
