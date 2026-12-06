package box.dicts.app.data.cloud

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Actual client methods, fake connections: no network, token, repository mutation, or Android runtime. */
class GitHubProtocolTest {
    @get:Rule val temporary = TemporaryFolder()
    private val seed = "1".repeat(40)
    private val tree = "2".repeat(40)
    private val commit = "3".repeat(40)

    private class Reply(url: URL, private val code: Int, private val bytes: ByteArray,
        private val mime: String = "application/json", private val headers: Map<String, String> = emptyMap(),
        private val response: () -> Unit = {}, private val advertisedLength: Long = bytes.size.toLong()) : HttpURLConnection(url) {
        val sent = ByteArrayOutputStream()
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun setRequestMethod(value: String) { method = value }
        override fun getResponseCode(): Int { response(); return code }
        override fun getInputStream(): InputStream {
            if (code >= 400) throw java.io.FileNotFoundException("fixture HTTP error")
            return ByteArrayInputStream(bytes)
        }
        override fun getErrorStream(): InputStream = ByteArrayInputStream(bytes)
        override fun getOutputStream(): OutputStream = sent
        override fun getContentType(): String = mime
        override fun getContentLengthLong(): Long = advertisedLength
        override fun getHeaderField(name: String): String? = headers[name]
    }

    @Test fun actualByteProgressIsMonotonicWithKnownAndUnknownTotals() {
        val body = ByteArray(256 * 1024 + 23) { 7 }
        for (known in listOf(true, false)) {
            val events = mutableListOf<Pair<Long, Long?>>()
            val client = GitHubCloudClient(onDownloadProgress = { bytes, total -> events += bytes to total }).apply {
                connectionFactory = { Reply(it, 200, body, "application/octet-stream",
                    advertisedLength = if (known) body.size.toLong() else -1L) }
            }
            val target = File(temporary.root, "progress-$known")
            assertArrayEquals(body, client.downloadUrl("https://example.com/data", target).readBytes())
            val total = if (known) body.size.toLong() else null
            assertEquals(0L to total, events.first())
            assertEquals(body.size.toLong() to total, events.last())
            assertTrue("Must expose transfer progress, not just start and finish", events.size > 2)
            assertTrue(events.zipWithNext().all { (a, b) -> a.first <= b.first })
            assertTrue(events.all { it.second == total })
        }
    }

    @Test fun shortStreamRetriesTwoTimesButCancellationNeverReplaysOrPublishesTheDownload() {
        val body = ByteArray(256 * 1024) { 3 }
        for (cancel in listOf(false, true)) {
            var cancelled = false
            var requests = 0
            val events = mutableListOf<Pair<Long, Long?>>()
            val client = GitHubCloudClient(checkCancelled = { if (cancelled) throw CancellationException() },
                onDownloadProgress = { bytes, total ->
                    events += bytes to total
                    if (cancel && bytes > 0) cancelled = true
                }).apply {
                downloadRetryWait = { _, active -> active() }
                connectionFactory = {
                    requests++
                    Reply(it, 200, body, "application/octet-stream",
                        advertisedLength = if (cancel) body.size.toLong() else body.size.toLong() + 1)
                }
            }
            val target = File(temporary.root, "unpublished-$cancel")
            val failure = runCatching { client.downloadUrl("https://example.com/data", target) }.exceptionOrNull()
            assertTrue(if (cancel) failure is CancellationException else failure is CloudException)
            assertFalse(target.exists())
            assertEquals(if (cancel) 1 else DownloadRetry.SINGLE_RETRIES + 1, requests)
            if (!cancel) assertTrue(failure!!.message.orEmpty().contains("重试2次"))
            assertTrue(events.last().first < requireNotNull(events.last().second))
            assertFalse(temporary.root.listFiles().orEmpty().any { it.name.endsWith(".part") })
        }
    }

    @Test fun unknownLengthWithKnownAssetSizeRejectsExcessBytesWithoutNetworkRetries() {
        var requests = 0
        val client = GitHubCloudClient().apply {
            connectionFactory = { url ->
                requests++
                Reply(url, 200, byteArrayOf(1, 2, 3, 4), "application/octet-stream", advertisedLength = -1)
            }
        }
        val target = File(temporary.root, "overlong")
        val failure = assertThrows(CloudException::class.java) {
            client.download(RemoteAsset("a", "https://example.com/data", 3), target)
        }
        assertEquals(1, requests)
        assertFalse(target.exists())
        assertFalse(failure.message.orEmpty().contains("重试2次"))
    }

    @Test fun movingRefIsResolvedOnceAndMetadataAndBytesUseFullCommit() {
        val file = temporary.newFile().apply { writeText("old") }
        val blob = CloudChecks.gitBlobSha(file)
        val requests = mutableListOf<String>()
        val client = GitHubCloudClient("sample-token").apply {
            connectionFactory = { url ->
                requests += url.file
                val body = when {
                    "/commits/main" in url.path -> "{\"sha\":\"$seed\"}"
                    url.query == "ref=$seed" && requests.size == 2 -> "{\"type\":\"file\",\"size\":3,\"sha\":\"$blob\"}"
                    url.query == "ref=$seed" -> "old"
                    else -> error("Unpinned or unexpected request: ${url.file}")
                }
                Reply(url, 200, body.toByteArray(), if (requests.size == 3) "application/octet-stream" else "application/json")
            }
        }
        val asset = client.repositoryFile("owner/repo", "main", "a.yaml")
        assertTrue(asset.url.endsWith("?ref=$seed"))
        val downloaded = client.download(asset, File(temporary.root, "downloaded"))
        assertEquals("old", downloaded.readText())
        assertEquals(3, requests.size)
    }

    @Test fun matchingLengthWithWrongBlobIsNotAccepted() {
        val source = temporary.newFile().apply { writeText("old") }
        val asset = RemoteAsset("a.yaml", "https://api.github.com/repos/a/b/contents/a?ref=$seed", 3, gitBlob = CloudChecks.gitBlobSha(source))
        val client = GitHubCloudClient().apply { connectionFactory = { Reply(it, 200, "new".toByteArray(), "application/octet-stream") } }
        val target = File(temporary.root, "rejected")
        assertThrows(CloudException::class.java) { client.download(asset, target) }
        assertFalse(target.exists())
    }

    @Test fun customLinksNeverSendTokenAndCrossHostRedirectDropsIt() {
        val observed = mutableListOf<Reply>()
        val client = GitHubCloudClient("sample-token").apply {
            connectionFactory = { url ->
                Reply(url, if (url.host == "api.github.com") 302 else 200, "x".toByteArray(),
                    "application/octet-stream", mapOf("Location" to "https://example.com/asset")).also { observed += it }
            }
        }
        client.downloadUrl("https://api.github.com/repos/a/b/releases/assets/1", File(temporary.root, "anonymous"))
        assertTrue(observed.all { it.getRequestProperty("Authorization") == null })
        observed.clear()
        client.download(RemoteAsset("asset", "https://api.github.com/repos/a/b/releases/assets/1"), File(temporary.root, "private"))
        assertEquals("Bearer sample-token", observed.first().getRequestProperty("Authorization"))
        assertNull(observed.last().getRequestProperty("Authorization"))
    }

    @Test fun slashRefResolutionHandlesRealGitHub422AndPinsMetadataAndBytes() {
        val source = temporary.newFile().apply { writeText("old") }
        val blob = CloudChecks.gitBlobSha(source)
        val replies = mutableListOf<Reply>()
        val client = GitHubCloudClient("sample-token").apply {
            connectionFactory = { url ->
                val reply = when {
                    url.path.endsWith("/commits/feature%2Fsync%2Flua") -> Reply(url, 422, "{}".toByteArray())
                    url.path.endsWith("/commits/feature%2Fsync") -> Reply(url, 200, "{\"sha\":\"$seed\"}".toByteArray())
                    url.path.endsWith("/contents/lua/a.yaml") && url.query == "ref=$seed" && replies.size == 2 ->
                        Reply(url, 200, "{\"type\":\"file\",\"size\":3,\"sha\":\"$blob\"}".toByteArray())
                    url.path.endsWith("/contents/lua/a.yaml") && url.query == "ref=$seed" ->
                        Reply(url, 200, "old".toByteArray(), "application/octet-stream")
                    else -> error("Unpinned or unexpected request: ${url.file}")
                }
                reply.also { replies += it }
            }
        }
        val link = DownloadLinks.parse("https://github.com/owner/repo/blob/feature/sync/lua/a.yaml") as DownloadLink.Repository
        val resolved = client.resolveRepositoryLink(link)
        assertEquals(GitHubLocation("owner/repo", seed, "lua/a.yaml"), resolved)
        val asset = client.repositoryFile(resolved.repository, resolved.branch, resolved.directory)
        assertEquals("old", client.download(asset, File(temporary.root, "slash-ref-download")).readText())
        assertEquals(4, replies.size)
        assertTrue(replies.all { it.requestMethod == "GET" })
        assertTrue(replies.all { it.getRequestProperty("Authorization") == "Bearer sample-token" })
    }

    @Test fun directoryRefResolutionHandles404ButDoesNotRetryAuthorizationFailures() {
        val paths = mutableListOf<String>()
        val client = GitHubCloudClient().apply {
            connectionFactory = { url ->
                paths += url.path
                if (url.path.endsWith("/commits/main%2Fscheme")) Reply(url, 404, "{}".toByteArray())
                else if (url.path.endsWith("/commits/main")) Reply(url, 200, "{\"sha\":\"$seed\"}".toByteArray())
                else error("Unexpected resolution")
            }
        }
        val link = DownloadLinks.parse("https://github.com/owner/repo/tree/main/scheme") as DownloadLink.Repository
        assertEquals(GitHubLocation("owner/repo", seed, "scheme"), client.resolveRepositoryLink(link))
        assertEquals(2, paths.size)
        paths.clear()
        client.connectionFactory = { url -> paths += url.path; Reply(url, 403, "{}".toByteArray()) }
        assertThrows(CloudException::class.java) { client.resolveRepositoryLink(link) }
        assertEquals(1, paths.size)
    }

    @Test fun releaseLinkNamedLatestUsesTheTagEndpointAndPrivateAssetApi() {
        val replies = mutableListOf<Reply>()
        val client = GitHubCloudClient("sample-token").apply {
            connectionFactory = { url ->
                assertEquals("/repos/owner/repo/releases/tags/latest", url.path)
                Reply(url, 200, "{\"assets\":[{\"id\":17,\"name\":\"scheme.zip\",\"size\":10}]}".toByteArray())
                    .also { replies += it }
            }
        }
        val link = DownloadLinks.parse("https://github.com/owner/repo/releases/download/latest/scheme.zip") as DownloadLink.Release
        val asset = client.releaseAssets(link.repository, link.tag, link.latest).single()
        assertEquals(link.assetName, asset.name)
        assertEquals("https://api.github.com/repos/owner/repo/releases/assets/17", asset.url)
        assertEquals("Bearer sample-token", replies.single().getRequestProperty("Authorization"))
    }

    @Test fun renamedReleaseMetadataAndAssetRedirectsKeepCredentialsOnlyOnTheApi() {
        val body = "grammar".toByteArray()
        val digest = CloudChecks.hex(java.security.MessageDigest.getInstance("SHA-256").digest(body))
        for (credential in listOf("", "sample-token")) {
            val replies = mutableListOf<Reply>()
            val client = GitHubCloudClient(credential).apply {
                connectionFactory = { url ->
                    val reply = when (url.path) {
                        "/repos/amzxyz/rime-lmdg/releases/tags/LTS" -> Reply(url, 301, byteArrayOf(), headers =
                            mapOf("Location" to "https://api.github.com/repositories/42/releases/tags/LTS"))
                        "/repositories/42/releases/tags/LTS" -> Reply(url, 200,
                            """{"assets":[{"id":17,"name":"wanxiang-lts-zh-hans.gram","size":${body.size},"digest":"sha256:$digest"}]}""".toByteArray())
                        "/repos/amzxyz/rime-lmdg/releases/assets/17" -> Reply(url, 301, byteArrayOf(), headers =
                            mapOf("Location" to "/repositories/42/releases/assets/17"))
                        "/repositories/42/releases/assets/17" -> Reply(url, 302, byteArrayOf(), headers =
                            mapOf("Location" to "https://release-assets.githubusercontent.com/fixture.gram"))
                        "/fixture.gram" -> Reply(url, 200, body, "application/octet-stream")
                        else -> error("Unexpected release request: ${url.path}")
                    }
                    reply.also { replies += it }
                }
            }
            val link = DownloadLinks.parse("https://github.com/amzxyz/RIME-LMDG/releases/download/LTS/wanxiang-lts-zh-hans.gram") as DownloadLink.Release
            val asset = client.releaseAssets(link.repository, link.tag, link.latest).single()
            assertEquals(link.assetName, asset.name)
            assertArrayEquals(body, client.download(asset, temporary.newFolder().resolve(asset.name)).readBytes())
            assertEquals(5, replies.size)
            assertTrue(replies.all { it.requestMethod == "GET" && !it.instanceFollowRedirects })
            replies.forEach { reply ->
                assertEquals(if (credential.isNotEmpty() && reply.url.host == "api.github.com") "Bearer $credential" else null,
                    reply.getRequestProperty("Authorization"))
            }
        }
    }

    @Test fun releaseMetadataRedirectsPreserveEncodedSlashTagsAndLatestSelection() {
        for ((tag, latest, endpoint) in listOf(Triple("feature/LTS", false, "tags/feature%2FLTS"), Triple("latest", true, "latest"))) {
            val replies = mutableListOf<Reply>()
            val client = GitHubCloudClient("sample-token").apply {
                connectionFactory = { url ->
                    assertTrue(url.path.endsWith("/releases/$endpoint"))
                    val target = if (latest) "/repos/new-owner/new-repo/releases/$endpoint" else "/repositories/42/releases/$endpoint"
                    if (replies.isEmpty()) Reply(url, 308, byteArrayOf(), headers = mapOf("Location" to target)).also { replies += it }
                    else Reply(url, 200, "{\"assets\":[]}".toByteArray()).also { replies += it }
                }
            }
            assertTrue(client.releaseAssets("owner/repo", tag, latest).isEmpty())
            assertEquals(2, replies.size)
            assertTrue(replies.all { it.getRequestProperty("Authorization") == "Bearer sample-token" })
        }
    }

    @Test fun releaseMetadataRejectsUnsafeOrChangedRedirectTargetsBeforeConnecting() {
        val endpoint = "/repositories/42/releases/tags/LTS"
        for (location in listOf(
            "https://example.com$endpoint", "https://api.github.com.evil.test$endpoint", "http://api.github.com$endpoint",
            "https://api.github.com:8443$endpoint", "https://user@api.github.com$endpoint", "https://api.github.com$endpoint#fragment",
            "https://api.github.com/user", "https://api.github.com/repositories/42/releases/tags/other",
            "https://api.github.com$endpoint?query=changed", "https://api.github.com/repositories/0/releases/tags/LTS",
            "https://api.github.com/repos/owner/../releases/tags/LTS", "https://api.github.com/repos/owner/%2E%2E/releases/tags/LTS",
            "https://api.github.com/repos/owner/repo%2Fother/releases/tags/LTS",
        )) {
            val replies = mutableListOf<Reply>()
            val client = GitHubCloudClient("sample-token").apply {
                connectionFactory = { url -> Reply(url, 301, byteArrayOf(), headers = mapOf("Location" to location)).also { replies += it } }
            }
            val failure = assertThrows(CloudException::class.java) { client.releaseAssets("owner/repo", "LTS", false) }
            assertEquals(location, 1, replies.size)
            assertFalse(failure.message.orEmpty().contains("sample-token"))
            assertFalse(failure.message.orEmpty().contains(location))
        }
    }

    @Test fun releaseMetadataStopsOnMissingLocationLoopsAndRedirectLimit() {
        for (mode in listOf("missing", "loop", "limit")) {
            val replies = mutableListOf<Reply>()
            val client = GitHubCloudClient().apply {
                connectionFactory = { url ->
                    val headers = when (mode) {
                        "missing" -> emptyMap()
                        "loop" -> mapOf("Location" to if (replies.isEmpty()) "/repositories/42/releases/tags/LTS" else "/repos/owner/repo/releases/tags/LTS")
                        else -> mapOf("Location" to "/repositories/${replies.size + 1}/releases/tags/LTS")
                    }
                    Reply(url, 301, byteArrayOf(), headers = headers).also { replies += it }
                }
            }
            assertThrows(CloudException::class.java) { client.releaseAssets("owner/repo", "LTS", false) }
            assertEquals(when (mode) { "missing" -> 1; "loop" -> 2; else -> 6 }, replies.size)
        }
    }

    @Test fun releaseMetadataErrorsDoNotRetryOrFallbackToAnAnonymousRequest() {
        for (status in listOf(401, 403, 404, 429, 500)) {
            val replies = mutableListOf<Reply>()
            val client = GitHubCloudClient("sample-token").apply {
                connectionFactory = { url -> Reply(url, status, "{}".toByteArray()).also { replies += it } }
            }
            assertThrows(CloudException::class.java) { client.releaseAssets("owner/repo", "LTS", false) }
            assertEquals(1, replies.size)
            assertEquals("Bearer sample-token", replies.single().getRequestProperty("Authorization"))
        }
    }

    @Test fun downloadRedirectChainCannotRestoreAuthorizationAfterLeavingTheApi() {
        val replies = mutableListOf<Reply>()
        val client = GitHubCloudClient("sample-token").apply {
            connectionFactory = { url ->
                val next = when (url.path) {
                    "/repos/a/b/releases/assets/1" -> "https://cdn.example.com/hop"
                    "/hop" -> "https://api.github.com/repos/a/b/releases/assets/2"
                    "/repos/a/b/releases/assets/2" -> "https://cdn.example.com/final"
                    else -> null
                }
                Reply(url, if (next == null) 200 else 302, "x".toByteArray(), "application/octet-stream",
                    if (next == null) emptyMap() else mapOf("Location" to next)).also { replies += it }
            }
        }
        assertEquals("x", client.download(RemoteAsset("a", "https://api.github.com/repos/a/b/releases/assets/1", 1),
            temporary.newFolder().resolve("asset")).readText())
        assertEquals(4, replies.size)
        assertEquals("Bearer sample-token", replies.first().getRequestProperty("Authorization"))
        assertTrue(replies.drop(1).all { it.getRequestProperty("Authorization") == null })
    }

    @Test fun uploadMetadataStillRejectsRepositoryRedirectsWithoutFollowingThem() {
        val replies = mutableListOf<Reply>()
        val client = GitHubCloudClient("sample-token").apply {
            connectionFactory = { url -> Reply(url, 301, byteArrayOf(), headers =
                mapOf("Location" to "https://api.github.com/repositories/42")).also { replies += it } }
        }
        assertThrows(CloudException::class.java) { client.previewUpload(GitHubLocation("owner/repo"), emptyMap(), null) }
        assertEquals(1, replies.size)
        assertEquals("GET", replies.single().requestMethod)
    }

    @Test fun uploadWriteRedirectsAreNotFollowedOrReplayed() {
        for (suffix in listOf("/git/blobs", "/git/refs/heads/main")) {
            val file = temporary.newFile().apply { writeText("a") }
            val (client, replies) = emptyClient(file)
            val location = GitHubLocation("owner/repo")
            val files = mapOf("a.yaml" to file)
            val preview = client.previewUpload(location, files, null)
            val original = client.connectionFactory
            client.connectionFactory = { url ->
                if (url.path.endsWith(suffix)) Reply(url, 307, byteArrayOf(), headers =
                    mapOf("Location" to "https://api.github.com/repositories/42$suffix")).also { replies += it }
                else original(url)
            }
            assertThrows(CloudException::class.java) { client.upload(location, files, preview) }
            assertEquals(1, replies.count { it.url.path.endsWith(suffix) })
            assertFalse(replies.any { it.url.path.startsWith("/repositories/") })
            val count = replies.size
            assertThrows(CloudException::class.java) { client.upload(location, files, preview) }
            assertEquals(count, replies.size)
        }
    }

    @Test fun uploadOnlyCommitsFilesAndNeverCallsWorkflowOrReleaseEndpoints() {
        val file = temporary.newFile().apply { writeText("a") }
        val (client, requests) = emptyClient(file)
        val location = GitHubLocation("owner/repo")
        val files = mapOf("a.yaml" to file)
        client.upload(location, files, client.previewUpload(location, files, null))
        assertFalse(requests.any { "/actions/" in it.url.path || "/releases" in it.url.path })
        val update = JSONObject(requests.single { it.requestMethod == "PATCH" }.sent.toString("UTF-8"))
        assertFalse(update.getBoolean("force"))
    }

    @Test fun qualifiedArchiveAndRawLinksDoNotMixSameNamedBranchesAndTags() {
        val refs = mutableListOf<String>()
        val client = GitHubCloudClient().apply {
            connectionFactory = { url ->
                refs += url.path
                if (url.path.endsWith("/commits/refs%2Fheads%2Fsame") || url.path.endsWith("/commits/refs%2Ftags%2Fsame"))
                    Reply(url, 200, "{\"sha\":\"$seed\"}".toByteArray())
                else error("Reference namespace was lost")
            }
        }
        for (kind in listOf("heads", "tags")) {
            val archive = DownloadLinks.parse("https://github.com/owner/repo/archive/refs/$kind/same.zip") as DownloadLink.Repository
            assertEquals(seed, client.resolveRepositoryLink(archive).branch)
            val raw = DownloadLinks.parse("https://raw.githubusercontent.com/owner/repo/refs/$kind/same/a.lua") as DownloadLink.Repository
            assertEquals("a.lua", client.resolveRepositoryLink(raw).directory)
        }
        assertEquals(4, refs.size)
        assertTrue(refs[0].endsWith("refs%2Fheads%2Fsame"))
        assertTrue(refs[2].endsWith("refs%2Ftags%2Fsame"))
    }

    @Test fun publicAndPrivateRepositoriesUseTheSameNonForceUploadProtocol() {
        for (privateRepo in listOf(false, true)) {
            val file = temporary.newFile().apply { writeText("a") }
            val (client, requests) = emptyClient(file, privateRepository = privateRepo)
            val location = GitHubLocation("owner/repo")
            val files = mapOf("a.yaml" to file)
            val preview = client.previewUpload(location, files, null)
            assertEquals(privateRepo, preview.privateRepository)
            assertEquals(commit, client.upload(location, files, preview).commit)
            val update = JSONObject(requests.single { it.requestMethod == "PATCH" }.sent.toString("UTF-8"))
            assertFalse(update.getBoolean("force"))
            assertFalse(requests.any { "/actions/" in it.url.path || "/releases" in it.url.path })
        }
    }

    @Test fun repositoryVisibilityChangingAfterConfirmationRequiresANewPlan() {
        val file = temporary.newFile().apply { writeText("a") }
        val (client, requests) = emptyClient(file)
        val files = mapOf("a.yaml" to file)
        val location = GitHubLocation("owner/repo")
        val preview = client.previewUpload(location, files, null)
        val original = client.connectionFactory
        client.connectionFactory = { url ->
            if (url.path == "/repos/owner/repo") Reply(url, 200, "{\"private\":false,\"default_branch\":\"main\"}".toByteArray())
            else original(url)
        }
        val failure = assertThrows(CloudException::class.java) { client.upload(location, files, preview) }
        assertTrue(failure.message.orEmpty().contains("可见性"))
        assertFalse(requests.any { it.requestMethod != "GET" })
    }

    @Test fun publicUploadsStillNeedATokenAndForbiddenRepositoriesNeverWrite() {
        val file = temporary.newFile().apply { writeText("a") }
        val location = GitHubLocation("owner/repo")
        val files = mapOf("a.yaml" to file)
        val anonymous = GitHubCloudClient().apply { connectionFactory = { error("Anonymous upload must stop before network") } }
        assertThrows(CloudException::class.java) { anonymous.previewUpload(location, files, null) }
        val requests = mutableListOf<Reply>()
        val forbidden = GitHubCloudClient("sample-token").apply {
            connectionFactory = { url -> Reply(url, 403, "{}".toByteArray()).also { requests += it } }
        }
        assertThrows(CloudException::class.java) { forbidden.previewUpload(location, files, null) }
        assertTrue(requests.all { it.requestMethod == "GET" })
    }

    private fun emptyClient(file: File, cancellationAfterWrite: Boolean = false, branch: String = "main", privateRepository: Boolean = true): Pair<GitHubCloudClient, MutableList<Reply>> {
        var initialized = false
        var published = false
        var cancelled = false
        val replies = mutableListOf<Reply>()
        val client = GitHubCloudClient("sample-token", checkCancelled = { if (cancelled) throw CancellationException() })
        val blob = CloudChecks.gitBlobSha(file)
        client.connectionFactory = { url ->
            val path = url.path
            val code: Int
            val body: String
            when {
                path.endsWith("/git/ref/heads/$branch") -> {
                    code = if (initialized) 200 else 409
                    body = if (initialized) "{\"object\":{\"type\":\"commit\",\"sha\":\"${if (published) commit else seed}\"}}" else "{\"message\":\"Git Repository is empty.\"}"
                }
                path == "/repos/owner/repo/commits" -> { code = 409; body = "{\"message\":\"Git Repository is empty.\"}" }
                path.endsWith("/contents/README.md") -> {
                    initialized = true; code = 201
                    // Contents API is allowed to omit commit.parents; the client must read the Git commit.
                    body = "{\"commit\":{\"sha\":\"$seed\"}}"
                }
                path.endsWith("/git/commits/$seed") -> { code = 200; body = "{\"sha\":\"$seed\",\"parents\":[],\"tree\":{\"sha\":\"$tree\"}}" }
                path.endsWith("/git/blobs") -> { code = 201; body = "{\"sha\":\"$blob\"}" }
                path.endsWith("/git/trees") -> { code = 201; body = "{\"sha\":\"$tree\"}" }
                path.endsWith("/git/commits") -> { code = 201; body = "{\"sha\":\"$commit\"}" }
                path.endsWith("/git/refs/heads/$branch") -> { published = true; code = 200; body = "{\"object\":{\"sha\":\"$commit\"}}" }
                path.endsWith("/repos/owner/repo") -> { code = 200; body = "{\"private\":$privateRepository,\"default_branch\":\"main\"}" }
                else -> error("Unexpected protocol path: $path")
            }
            Reply(url, code, body.toByteArray(), response = {
                if (path.endsWith("/git/refs/heads/$branch") && cancellationAfterWrite) cancelled = true
            }).also { replies += it }
        }
        return client to replies
    }

    @Test fun uploadIdentityIsAppliedToBothInitializationAndSnapshotCommits() {
        for (identity in listOf(CommitIdentity(), CommitIdentity(" Fixture Author ", " fixture@example.com "), CommitIdentity("", ""))) {
            val file = temporary.newFile().apply { writeText("local") }
            val (client, requests) = emptyClient(file)
            val files = mapOf("a.yaml" to file); val location = GitHubLocation("owner/repo")
            client.upload(location, files, client.previewUpload(location, files, null), identity)
            val writes = requests.filter { it.requestMethod == "PUT" || (it.requestMethod == "POST" && it.url.path.endsWith("/git/commits")) }
            assertEquals(2, writes.size)
            for (write in writes) {
                val body = JSONObject(write.sent.toString("UTF-8"))
                for (role in listOf("author", "committer")) {
                    val metadata = body.getJSONObject(role)
                    assertEquals(identity.normalized().name, metadata.getString("name"))
                    assertEquals(identity.normalized().email, metadata.getString("email"))
                    assertFalse(metadata.has("date"))
                }
            }
            assertTrue(requests.all { it.getRequestProperty("Authorization") == "Bearer sample-token" })
            assertFalse(requests.any { it.url.path == "/user" })
        }
    }

    @Test fun nonemptyUploadUsesTheSelectedIdentityWithoutChangingAuthorizationOrForce() {
        for (identity in listOf(CommitIdentity(), CommitIdentity(" Fixture Author ", " fixture@example.com "))) {
            val file = temporary.newFile().apply { writeText("local") }
            val (client, requests) = existingClient(file)
            val files = mapOf("a.yaml" to file); val location = GitHubLocation("owner/repo")
            client.upload(location, files, client.previewUpload(location, files, null), identity)
            val body = JSONObject(requests.single { it.requestMethod == "POST" && it.url.path.endsWith("/git/commits") }.sent.toString("UTF-8"))
            for (role in listOf("author", "committer")) {
                assertEquals(identity.normalized().name, body.getJSONObject(role).getString("name"))
                assertEquals(identity.normalized().email, body.getJSONObject(role).getString("email"))
            }
            assertFalse(requests.any { it.url.path.endsWith("/contents/README.md") })
            assertTrue(requests.all { it.getRequestProperty("Authorization") == "Bearer sample-token" })
            assertFalse(JSONObject(requests.single { it.requestMethod == "PATCH" }.sent.toString("UTF-8")).getBoolean("force"))
        }
    }

    @Test fun invalidCommitIdentityCannotStartRequestsOrConsumeTheUploadPlan() {
        val file = temporary.newFile().apply { writeText("local") }
        val (client, requests) = existingClient(file)
        val files = mapOf("a.yaml" to file); val location = GitHubLocation("owner/repo")
        val preview = client.previewUpload(location, files, null)
        val count = requests.size
        for (identity in listOf(CommitIdentity("", "fixture@example.com"), CommitIdentity("Fixture", "bad"),
            CommitIdentity("bad\nname", "fixture@example.com"), CommitIdentity("Fixture", "@example.com"))) {
            val failure = assertThrows(CloudException::class.java) { client.upload(location, files, preview, identity) }
            assertTrue(failure.message.orEmpty().contains("提交身份"))
            assertEquals(count, requests.size)
        }
        assertEquals(commit, client.upload(location, files, preview, CommitIdentity()).commit)
    }

    @Test fun emptyUploadDirectoryPublishesRootFilesWithoutChangingExplicitDirectories() {
        for (directory in listOf("", "scheme", "backup/rime")) {
            val file = temporary.newFile().apply { writeText("patch: {}\n") }
            val (client, requests) = emptyClient(file)
            val location = GitHubLocation("owner/repo", directory = directory)
            val files = mapOf("default.custom.yaml" to file, "lua/main.lua" to file)
            val preview = client.previewUpload(location, files, null)
            assertNull(preview.head)
            assertEquals(files.keys.sorted(), preview.added)
            val result = client.upload(location, files, preview)
            assertEquals(commit, result.commit)
            assertEquals(2, result.changedFiles)
            val payload = JSONObject(requests.single { it.url.path.endsWith("/git/trees") }.sent.toString("UTF-8"))
            assertEquals(tree, payload.getString("base_tree"))
            val entries = payload.getJSONArray("tree")
            val expected = files.keys.sorted().map { if (directory.isEmpty()) it else "$directory/$it" }
            assertEquals(expected, List(entries.length()) { entries.getJSONObject(it).getString("path") })
            assertTrue((0 until entries.length()).all { !entries.getJSONObject(it).isNull("sha") })
            assertEquals(1, requests.count { it.requestMethod == "PATCH" })
            assertFalse(JSONObject(requests.single { it.requestMethod == "PATCH" }.sent.toString("UTF-8")).getBoolean("force"))
        }
    }

    private fun rootClient(file: File, remoteBlob: String = "9".repeat(40)): Pair<GitHubCloudClient, MutableList<Reply>> {
        val (client, requests) = existingClient(file, remoteBlob)
        val original = client.connectionFactory
        client.connectionFactory = { url ->
            if (url.path.endsWith("/git/trees/$tree")) {
                assertEquals("recursive=1", url.query)
                Reply(url, 200, """{"truncated":false,"tree":[{"path":"a.yaml","type":"blob","mode":"100644","sha":"$remoteBlob"},{"path":"remote-only.yaml","type":"blob","mode":"100644","sha":"${"8".repeat(40)}"}]}""".toByteArray())
                    .also { requests += it }
            } else original(url)
        }
        return client to requests
    }

    @Test fun rootUploadComparesExistingFilesAndKeepsRemoteOnlyFiles() {
        val file = temporary.newFile().apply { writeText("local") }
        val (client, requests) = rootClient(file)
        val files = mapOf("a.yaml" to file)
        val location = GitHubLocation("owner/repo", directory = "")
        val preview = client.previewUpload(location, files, null)
        assertTrue(preview.added.isEmpty())
        assertEquals(listOf("a.yaml"), preview.changed)
        assertEquals(listOf("a.yaml"), preview.conflicts)
        assertEquals(listOf("remote-only.yaml"), preview.remoteOnly)
        client.upload(location, files, preview)
        val payload = JSONObject(requests.single { it.url.path.endsWith("/git/trees") }.sent.toString("UTF-8"))
        assertEquals(tree, payload.getString("base_tree"))
        assertEquals(1, payload.getJSONArray("tree").length())
        assertEquals("a.yaml", payload.getJSONArray("tree").getJSONObject(0).getString("path"))
        assertFalse(requests.any { it.url.path.endsWith("/contents/README.md") })
        assertFalse(JSONObject(requests.single { it.requestMethod == "PATCH" }.sent.toString("UTF-8")).getBoolean("force"))
    }

    @Test fun matchingRootUploadDoesNotWrite() {
        val file = temporary.newFile().apply { writeText("local") }
        val (client, requests) = rootClient(file, remoteBlob = CloudChecks.gitBlobSha(file))
        val files = mapOf("a.yaml" to file)
        val location = GitHubLocation("owner/repo", directory = "")
        val preview = client.previewUpload(location, files, null)
        assertEquals(1, preview.unchanged)
        assertFalse(preview.hasChanges)
        val result = client.upload(location, files, preview)
        assertEquals(seed, result.commit)
        assertEquals(0, result.changedFiles)
        assertTrue(requests.all { it.requestMethod == "GET" })
    }

    @Test fun rootUploadDetectsRemoteOnlyChangesAgainstThePreviousCommit() {
        val file = temporary.newFile().apply { writeText("local") }
        val (client, requests) = rootClient(file)
        val baseline = "5".repeat(40)
        val baselineTree = "6".repeat(40)
        val localBlob = CloudChecks.gitBlobSha(file)
        val original = client.connectionFactory
        client.connectionFactory = { url ->
            when {
                url.path.endsWith("/git/commits/$baseline") ->
                    Reply(url, 200, """{"tree":{"sha":"$baselineTree"}}""".toByteArray()).also { requests += it }
                url.path.endsWith("/git/trees/$baselineTree") -> {
                    assertEquals("recursive=1", url.query)
                    Reply(url, 200, """{"truncated":false,"tree":[{"path":"a.yaml","type":"blob","mode":"100644","sha":"$localBlob"}]}""".toByteArray())
                        .also { requests += it }
                }
                else -> original(url)
            }
        }
        val files = mapOf("a.yaml" to file)
        val location = GitHubLocation("owner/repo", directory = "")
        val preview = client.previewUpload(location, files, baseline)
        assertEquals(listOf("a.yaml"), preview.remoteAhead)
        assertTrue(preview.added.isEmpty())
        assertTrue(preview.changed.isEmpty())
        assertTrue(preview.conflicts.isEmpty())
        assertThrows(CloudException::class.java) { client.upload(location, files, preview) }
        assertTrue(requests.all { it.requestMethod == "GET" })
    }

    @Test fun optionalUploadDirectoryStillRejectsUnsafeAndExcludedPaths() {
        val file = temporary.newFile().apply { writeText("local") }
        for (directory in listOf("/", ".", "..", "../scheme", "scheme/", "scheme//nested", ".git", ".github", "build", "sync")) {
            val (client, requests) = existingClient(file)
            assertThrows(directory, CloudException::class.java) {
                client.previewUpload(GitHubLocation("owner/repo", directory = directory), mapOf("a.yaml" to file), null)
            }
            assertEquals(1, requests.size)
            assertTrue(requests.all { it.requestMethod == "GET" })
        }
    }

    @Test fun rootUploadsStillRejectRuntimeFilesBeforeAnyWrite() {
        val file = temporary.newFile().apply { writeText("local") }
        for (path in listOf("build/a.yaml", "data.userdb/CURRENT", "installation.yaml", ".github/workflows/build.yml")) {
            val (client, requests) = rootClient(file)
            assertThrows(path, CloudException::class.java) {
                client.previewUpload(GitHubLocation("owner/repo", directory = ""), mapOf(path to file), null)
            }
            assertTrue(requests.all { it.requestMethod == "GET" })
        }
    }

    @Test fun emptyRepositoryReadsSeedCommitBeforePublishingOneCompleteSchemeCommit() {
        val file = temporary.newFile().apply { writeText("patch: {}\n") }
        val (client, requests) = emptyClient(file)
        val files = mapOf("default.custom.yaml" to file)
        val location = GitHubLocation("owner/repo")
        val preview = client.previewUpload(location, files, null)
        assertNull(preview.head)
        val result = client.upload(location, files, preview)
        assertEquals(commit, result.commit)
        assertTrue(requests.any { it.url.path.endsWith("/git/commits/$seed") })
        assertEquals(1, requests.count { it.requestMethod == "PATCH" })
        val payload = JSONObject(requests.single { it.url.path.endsWith("/git/trees") }.sent.toString("UTF-8"))
        assertEquals(tree, payload.getString("base_tree"))
        assertEquals("scheme/default.custom.yaml", payload.getJSONArray("tree").getJSONObject(0).getString("path"))
    }

    @Test fun finalWriteCancellationReportsUnknownAndCannotReplayOldPlan() {
        val file = temporary.newFile().apply { writeText("a") }
        val (client, requests) = emptyClient(file, cancellationAfterWrite = true)
        val files = mapOf("a.yaml" to file)
        val location = GitHubLocation("owner/repo")
        val preview = client.previewUpload(location, files, null)
        val error = assertThrows(CloudException::class.java) { client.upload(location, files, preview) }
        assertTrue(error.message.orEmpty().contains("结果未知"))
        assertThrows(CloudException::class.java) { client.upload(location, files, preview) }
        assertEquals(1, requests.count { it.requestMethod == "PATCH" })
    }

    @Test fun missingBranchOfNonemptyRepositoryCannotInitializeReadme() {
        val file = temporary.newFile().apply { writeText("a") }
        val requests = mutableListOf<Reply>()
        val client = GitHubCloudClient("sample-token").apply {
            connectionFactory = { url ->
                val pair = when {
                    "/git/ref/" in url.path -> 404 to "{}"
                    url.path.endsWith("/commits") -> 200 to "[{\"sha\":\"$seed\"}]"
                    else -> 200 to "{\"private\":true,\"default_branch\":\"main\"}"
                }
                Reply(url, pair.first, pair.second.toByteArray()).also { requests += it }
            }
        }
        assertThrows(CloudException::class.java) { client.previewUpload(GitHubLocation("owner/repo", "missing"), mapOf("a" to file), null) }
        assertTrue(requests.all { it.requestMethod == "GET" })
    }

    /** Nonempty destination: tests the actual client, not only the comparison helper. */
    private fun existingClient(file: File, remoteBlob: String = "9".repeat(40),
        headAtRead: (Int) -> String = { seed }, visibilityAtRead: (Int) -> Boolean = { false },
        afterCommit: () -> Unit = {}, patchStatus: Int = 200,
    ): Pair<GitHubCloudClient, MutableList<Reply>> {
        var headReads = 0
        var visibilityReads = 0
        val requests = mutableListOf<Reply>()
        val blob = CloudChecks.gitBlobSha(file)
        val subtree = "4".repeat(40)
        val client = GitHubCloudClient("sample-token").apply {
            connectionFactory = { url ->
                val (code, body) = when {
                    url.path == "/repos/owner/repo" -> 200 to """{"private":${visibilityAtRead(++visibilityReads)},"default_branch":"main"}"""
                    url.path.endsWith("/git/ref/heads/main") -> 200 to """{"object":{"type":"commit","sha":"${headAtRead(++headReads)}"}}"""
                    url.path.endsWith("/git/commits/$seed") -> 200 to """{"tree":{"sha":"$tree"}}"""
                    url.path.endsWith("/git/trees/$tree") -> 200 to """{"truncated":false,"tree":[{"path":"scheme","type":"tree","sha":"$subtree"}]}"""
                    url.path.endsWith("/git/trees/$subtree") -> 200 to """{"truncated":false,"tree":[{"path":"a.yaml","type":"blob","mode":"100644","sha":"$remoteBlob"},{"path":"remote-only.yaml","type":"blob","mode":"100644","sha":"${"8".repeat(40)}"}]}"""
                    url.path.endsWith("/git/blobs") -> 201 to """{"sha":"$blob"}"""
                    url.path.endsWith("/git/trees") -> 201 to """{"sha":"$tree"}"""
                    url.path.endsWith("/git/commits") -> 201 to """{"sha":"$commit"}"""
                    url.path.endsWith("/git/refs/heads/main") -> patchStatus to """{"object":{"sha":"$commit"}}"""
                    else -> error("Unexpected existing-repository request: ${url.path}")
                }
                Reply(url, code, body.toByteArray(), response = {
                    if (url.path.endsWith("/git/commits") && requests.last().requestMethod == "POST") afterCommit()
                }).also { requests += it }
            }
        }
        return client to requests
    }

    @Test fun nonemptyUploadKeepsRemoteOnlyFilesThroughTheCompleteBaseTree() {
        val file = temporary.newFile().apply { writeText("local") }
        val (client, requests) = existingClient(file)
        val files = mapOf("a.yaml" to file); val location = GitHubLocation("owner/repo")
        val preview = client.previewUpload(location, files, null)
        assertEquals(listOf("remote-only.yaml"), preview.remoteOnly)
        assertEquals(listOf("a.yaml"), preview.conflicts)
        client.upload(location, files, preview)
        val payload = JSONObject(requests.single { it.url.path.endsWith("/git/trees") }.sent.toString("UTF-8"))
        assertEquals(tree, payload.getString("base_tree"))
        assertEquals(1, payload.getJSONArray("tree").length())
        assertEquals("scheme/a.yaml", payload.getJSONArray("tree").getJSONObject(0).getString("path"))
        assertFalse(JSONObject(requests.single { it.requestMethod == "PATCH" }.sent.toString("UTF-8")).getBoolean("force"))
    }

    @Test fun localSnapshotChangingAfterConfirmationStopsBeforeAnyWrite() {
        val file = temporary.newFile().apply { writeText("local") }
        val (client, requests) = existingClient(file)
        val files = mapOf("a.yaml" to file); val location = GitHubLocation("owner/repo")
        val preview = client.previewUpload(location, files, null)
        file.writeText("changed")
        assertThrows(CloudException::class.java) { client.upload(location, files, preview) }
        assertTrue(requests.all { it.requestMethod == "GET" })
    }

    @Test fun remoteHeadChangingBeforeUploadStopsBeforeAnyWrite() {
        val file = temporary.newFile().apply { writeText("local") }
        val (client, requests) = existingClient(file, headAtRead = { if (it >= 3) commit else seed })
        val files = mapOf("a.yaml" to file); val location = GitHubLocation("owner/repo")
        val preview = client.previewUpload(location, files, null)
        assertThrows(CloudException::class.java) { client.upload(location, files, preview) }
        assertTrue(requests.all { it.requestMethod == "GET" })
    }

    @Test fun remoteHeadChangingImmediatelyBeforePublicationDoesNotPatchTheRefOrReplay() {
        val file = temporary.newFile().apply { writeText("local") }
        val (client, requests) = existingClient(file, headAtRead = { if (it >= 4) commit else seed })
        val files = mapOf("a.yaml" to file); val location = GitHubLocation("owner/repo")
        val preview = client.previewUpload(location, files, null)
        assertThrows(CloudException::class.java) { client.upload(location, files, preview) }
        assertTrue(requests.any { it.requestMethod == "POST" })
        assertFalse(requests.any { it.requestMethod == "PATCH" })
        val count = requests.size
        assertThrows(CloudException::class.java) { client.upload(location, files, preview) }
        assertEquals(count, requests.size)
    }

    @Test fun localSnapshotChangingDuringTheWriteCannotPublishTheOldPlan() {
        val file = temporary.newFile().apply { writeText("local") }
        val (client, requests) = existingClient(file, afterCommit = { file.writeText("changed after blob upload") })
        val files = mapOf("a.yaml" to file); val location = GitHubLocation("owner/repo")
        val preview = client.previewUpload(location, files, null)
        assertThrows(CloudException::class.java) { client.upload(location, files, preview) }
        assertFalse(requests.any { it.requestMethod == "PATCH" })
        val count = requests.size
        assertThrows(CloudException::class.java) { client.upload(location, files, preview) }
        assertEquals(count, requests.size)
    }

    @Test fun lateVisibilityChangeRequiresANewConfirmationWithoutPublication() {
        val file = temporary.newFile().apply { writeText("local") }
        val (client, requests) = existingClient(file, visibilityAtRead = { it >= 4 })
        val files = mapOf("a.yaml" to file); val location = GitHubLocation("owner/repo")
        val preview = client.previewUpload(location, files, null)
        val failure = assertThrows(CloudException::class.java) { client.upload(location, files, preview) }
        assertTrue(failure.message.orEmpty().contains("可见性"))
        assertFalse(requests.any { it.requestMethod == "PATCH" })
    }

    @Test fun branchProtectionRejectionCannotReplayTheConsumedNonforcePlan() {
        val file = temporary.newFile().apply { writeText("local") }
        val (client, requests) = existingClient(file, patchStatus = 403)
        val files = mapOf("a.yaml" to file); val location = GitHubLocation("owner/repo")
        val preview = client.previewUpload(location, files, null)
        val failure = assertThrows(CloudException::class.java) { client.upload(location, files, preview) }
        assertTrue(failure.message.orEmpty().contains("分支保护"))
        assertThrows(CloudException::class.java) { client.upload(location, files, preview) }
        val patch = requests.single { it.requestMethod == "PATCH" }
        assertFalse(JSONObject(patch.sent.toString("UTF-8")).getBoolean("force"))
    }
    @Test fun nestedFileAndDirectoryTasksReachBytesInSingleAndBatchMode() {
        val source = temporary.newFile().apply { writeText("old") }
        val blob = CloudChecks.gitBlobSha(source)
        val tasks = listOf(DownloadTask("file", url = "https://github.com/owner/repo/blob/main/scheme/a.yaml"),
            DownloadTask("directory", url = "https://github.com/owner/repo/tree/main/scheme"))
        for (mode in listOf("file", "directory", "batch")) {
            var metadataPending = mode != "directory"
            val client = GitHubCloudClient().apply {
                connectionFactory = { url ->
                    when {
                        url.path.endsWith("/commits/main%2Fscheme") -> Reply(url, 404, "{}".toByteArray())
                        url.path.endsWith("/commits/main") -> Reply(url, 200, JSONObject().put("sha", seed).toString().toByteArray())
                        url.path.endsWith("/git/commits/"+seed) -> Reply(url, 200,
                            JSONObject().put("tree", JSONObject().put("sha", tree)).toString().toByteArray())
                        url.path.endsWith("/git/trees/"+tree) -> Reply(url, 200,
                            JSONObject().put("truncated", false).put("tree", JSONArray().put(JSONObject()
                                .put("path", "scheme/a.yaml").put("type", "blob").put("mode", "100644")
                                .put("size", 3).put("sha", blob))).toString().toByteArray())
                        url.path.endsWith("/contents/scheme/a.yaml") && url.query == "ref="+seed -> {
                            if (metadataPending) {
                                metadataPending = false
                                Reply(url, 200, JSONObject().put("type", "file").put("size", 3).put("sha", blob).toString().toByteArray())
                            } else Reply(url, 200, "old".toByteArray(), "application/octet-stream")
                        }
                        else -> error("Unexpected task request: "+url.path)
                    }
                }
            }
            val selected = if (mode == "batch") linkedSetOf("directory", "file") else setOf(mode)
            val completed = mutableListOf<String>()
            DownloadBatch.run(DownloadBatch.selected(tasks, selected), {}, { _, _ -> }) { task ->
                val link = DownloadLinks.parse(task.url) as DownloadLink.Repository
                val resolved = client.resolveRepositoryLink(link)
                val assets = if (link.directory) client.repositoryFiles(resolved.repository, resolved.branch, resolved.directory)
                    else mapOf("a.yaml" to client.repositoryFile(resolved.repository, resolved.branch, resolved.directory))
                for ((path, asset) in assets) {
                    assertEquals("old", client.download(asset, File(temporary.newFolder(), path)).readText())
                }
                completed += task.id
                true
            }
            assertEquals(if (mode == "batch") listOf("file", "directory") else listOf(mode), completed)
        }
    }

}
