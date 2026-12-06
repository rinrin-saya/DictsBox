package box.dicts.app.data.cloud

import org.junit.Assert.*
import org.junit.Test

/** Pure routing: no Android, network, local scheme directories, or remote mutation. */
class DownloadLinksTest {
    @Test fun releasePagesAndAttachmentsAreInferredWithoutATypeSelector() {
        assertEquals(DownloadLink.Release("owner/repo"), DownloadLinks.parse("https://github.com/owner/repo/releases"))
        assertEquals(DownloadLink.Release("owner/repo"), DownloadLinks.parse("https://github.com/owner/repo/releases/latest#notes"))
        assertEquals(DownloadLink.Release("owner/repo", "v1/preview", false),
            DownloadLinks.parse("https://github.com/owner/repo/releases/tag/v1%2Fpreview"))
        assertEquals(DownloadLink.Release("owner/repo", "v1", false, "scheme+1.zip"),
            DownloadLinks.parse("https://github.com/owner/repo/releases/download/v1/scheme+1.zip"))
        assertEquals(DownloadLink.Release("owner/repo", assetName = "scheme.zip"),
            DownloadLinks.parse("https://github.com/owner/repo/releases/latest/download/scheme.zip"))
    }

    @Test fun coreDictionaryAttachmentKeepsItsExplicitTagAndAssetName() {
        assertEquals(DownloadLink.Release("rinrin-saya/kirakira", "core-latest", false, "core-dicts.zip"),
            DownloadLinks.parse("https://github.com/rinrin-saya/kirakira/releases/download/core-latest/core-dicts.zip"))
    }

    @Test fun aTagNamedLatestIsNotTheLatestReleaseEndpoint() {
        assertEquals(DownloadLink.Release("owner/repo", "latest", false),
            DownloadLinks.parse("https://github.com/owner/repo/releases/tag/latest"))
    }

    @Test fun rootAndArchiveLinksKeepDefaultBranchOrTheirExactRef() {
        assertEquals(DownloadLink.Repository("owner/repo", emptyList(), true, "HEAD"),
            DownloadLinks.parse(" https://github.com/Owner/Repo.git/ "))
        assertEquals(DownloadLink.Repository("owner/repo", emptyList(), true, "refs/heads/feature/sync"),
            DownloadLinks.parse("https://github.com/owner/repo/archive/refs/heads/feature/sync.zip"))
        assertEquals(DownloadLink.Repository("owner/repo", emptyList(), true, "refs/tags/v1"),
            DownloadLinks.parse("https://github.com/owner/repo/archive/refs/tags/v1.zip"))
    }

    @Test fun blobTreeAndRawLinksKeepSlashRefsForApiResolution() {
        val expected = DownloadLink.Repository("owner/repo", listOf("feature", "sync", "lua", "测试+one.lua"), false)
        for (prefix in listOf("https://github.com/owner/repo/blob/", "https://github.com/owner/repo/raw/",
            "https://raw.githubusercontent.com/owner/repo/", "https://raw.githubusercontent.com/owner/repo/refs/heads/")) {
            val routed = if (prefix.endsWith("/refs/heads/")) expected.copy(refNamespace = "refs/heads/") else expected
            assertEquals(routed, DownloadLinks.parse(prefix + "feature/sync/lua/%E6%B5%8B%E8%AF%95+one.lua#L2"))
        }
        assertEquals(DownloadLink.Repository("owner/repo", listOf("main", "scheme"), true),
            DownloadLinks.parse("https://github.com/owner/repo/tree/main/scheme"))
        assertEquals(DownloadLink.Repository("owner/repo", listOf("feature", "sync", "a.yaml"), false),
            DownloadLinks.parse("https://github.com/owner/repo/blob/feature%2Fsync/a.yaml"))
    }

    @Test fun directLinksInferNonZipNamesAndRemainAnonymousEvenOnTheApiHost() {
        assertEquals(DownloadLink.Direct("https://example.com/dict+1.yaml?signature=private", "dict+1.yaml"),
            DownloadLinks.parse("https://example.com/dict+1.yaml?signature=private"))
        assertEquals(DownloadLink.Direct("https://example.com/", "download"), DownloadLinks.parse("https://example.com/"))
        assertTrue(DownloadLinks.parse("https://api.github.com/repos/a/b/releases/assets/1") is DownloadLink.Direct)
        assertTrue(DownloadLinks.parse("https://github.com.evil.example/a.zip") is DownloadLink.Direct)
    }

    @Test fun malformedUnsafeOrUnsupportedLinksAreRejectedWithoutEchoingInput() {
        for (url in listOf("", "http://github.com/owner/repo", "https://u:p@github.com/owner/repo",
            "https://github.com:444/owner/repo", "https://github.com/owner/repo/issues/1",
            "https://example.com/a b?secret=private", "https://github.com/owner/repo/blob/main/a%GG.yaml",
            "https://github.com/owner/repo/blob/main", "https://github.com/owner/repo/tree/main/../a",
            "https://github.com/owner/repo/blob/main/%2e%2e/a", "https://github.com/owner/repo/blob/main/a%00.yaml",
            "https://github.com/owner/repo/releases/download/v1/a%2Fb.zip", "https://example.com/a#anchor",
            "https://github.com/owner/repo/archive/main.tar.gz", "https://github.com/owner/repo//tree/main")) {
            val failure = assertThrows(url, CloudException::class.java) { DownloadLinks.parse(url) }
            if (url.isNotEmpty()) assertFalse(failure.message.orEmpty().contains(url))
        }
    }
}
