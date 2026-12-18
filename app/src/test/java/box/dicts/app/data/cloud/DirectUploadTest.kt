package box.dicts.app.data.cloud

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Non-File repeatable sources; all HTTP is fake and no filesystem/staging API is used. */
class DirectUploadTest {
    private val head = "1".repeat(40)
    private val tree = "2".repeat(40)
    private val commit = "3".repeat(40)
    private val location = GitHubLocation("owner/repo", directory = "")
    private fun blob(bytes: ByteArray) = CloudChecks.hex(CloudChecks.gitDigest(bytes.size.toLong()).apply { update(bytes) }.digest())
    private fun source(identity: String = "memory:a", bytes: () -> ByteArray) = UploadSource.stream(identity) { ByteArrayInputStream(bytes()) }
    private fun sources(current: () -> Map<String, UploadSource>) = UploadSources { check -> check(); current() }

    private class Reply(url: URL, private val code: Int, private val json: String) : HttpURLConnection(url) {
        val sent = ByteArrayOutputStream()
        override fun setRequestMethod(value: String) { method = value }
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = code
        override fun getInputStream(): InputStream = ByteArrayInputStream(json.toByteArray())
        override fun getOutputStream(): OutputStream = sent
    }

    private fun fake(expectedBlob: String, remoteA: String? = null, onBlob: () -> Unit = {}, onCommit: () -> Unit = {},
        progress: (Int, Int) -> Unit = { _, _ -> }, check: () -> Unit = {}):
        Pair<GitHubCloudClient, MutableList<Reply>> {
        val requests = mutableListOf<Reply>()
        val client = GitHubCloudClient("test-token", checkCancelled = check).apply { onUploadProgress = progress }
        client.connectionFactory = { url ->
            val (code, json) = when (url.path) {
                "/repos/owner/repo" -> 200 to "{\"default_branch\":\"main\",\"private\":true}"
                "/repos/owner/repo/git/ref/heads/main" -> 200 to "{\"object\":{\"type\":\"commit\",\"sha\":\"$head\"}}"
                "/repos/owner/repo/git/commits/" + head -> 200 to "{\"tree\":{\"sha\":\"$tree\"}}"
                "/repos/owner/repo/git/trees/" + tree -> {
                    val entries = org.json.JSONArray().put(JSONObject().put("path", "remote-only.yaml").put("type", "blob")
                        .put("mode", "100644").put("sha", "5".repeat(40)))
                    if (remoteA != null) entries.put(JSONObject().put("path", "a.yaml").put("type", "blob").put("mode", "100644").put("sha", remoteA))
                    200 to JSONObject().put("truncated", false).put("tree", entries).toString()
                }
                "/repos/owner/repo/git/blobs" -> { onBlob(); 201 to "{\"sha\":\"$expectedBlob\"}" }
                "/repos/owner/repo/git/trees" -> 201 to "{\"sha\":\"$tree\"}"
                "/repos/owner/repo/git/commits" -> { onCommit(); 201 to "{\"sha\":\"$commit\"}" }
                "/repos/owner/repo/git/refs/heads/main" -> 200 to "{\"object\":{\"sha\":\"$commit\"}}"
                else -> error("Unexpected fake request")
            }
            Reply(url, code, json).also { requests += it }
        }
        return client to requests
    }

    @Test fun unknownLengthStreamsProduceKnownGitHashesWithoutFileMetadata() {
        assertEquals("e69de29bb2d1d6434b8b29ae775ad8c2e48c5391", source { byteArrayOf() }.fingerprint {}.blob)
        val fingerprint = source { "hello\n".toByteArray() }.fingerprint {}
        assertEquals(6L, fingerprint.size)
        assertEquals("ce013625030ba8dba906f756967f9e9ca394464a", fingerprint.blob)
    }

    @Test fun stableNonFileSourceUploadsRootBytesOnceAndRetainsRemoteOnlyFiles() {
        val bytes = "hello\n".toByteArray()
        var opened = 0
        var closed = 0
        val file = UploadSource.stream("memory:a") {
            opened++
            object : ByteArrayInputStream(bytes) { override fun close() { closed++; super.close() } }
        }
        val files = sources { mapOf("a.yaml" to file) }
        val (client, requests) = fake(blob(bytes))
        val preview = client.previewUploadSources(location, files, null)
        assertEquals(listOf("remote-only.yaml"), preview.remoteOnly)
        assertEquals(commit, client.uploadSources(location, files, preview).commit)
        val payload = JSONObject(requests.single { it.url.path.endsWith("/git/blobs") }.sent.toString("UTF-8"))
        assertArrayEquals(bytes, Base64.getDecoder().decode(payload.getString("content")))
        val treePayload = JSONObject(requests.single { it.url.path.endsWith("/git/trees") }.sent.toString("UTF-8"))
        assertEquals(tree, treePayload.getString("base_tree"))
        assertEquals(1, treePayload.getJSONArray("tree").length())
        assertEquals("a.yaml", treePayload.getJSONArray("tree").getJSONObject(0).getString("path"))
        assertEquals(blob(bytes), treePayload.getJSONArray("tree").getJSONObject(0).getString("sha"))
        val patch = requests.single { it.requestMethod == "PATCH" }
        assertFalse(JSONObject(patch.sent.toString("UTF-8")).getBoolean("force"))
        assertTrue(opened > 1)
        assertEquals(opened, closed)
    }

    @Test fun sameLengthContentChangeAfterPreviewStopsBeforeAnyWrite() {
        var bytes = "hello\n".toByteArray()
        val files = sources { mapOf("a.yaml" to source { bytes }) }
        val (client, requests) = fake(blob(bytes))
        val preview = client.previewUploadSources(location, files, null)
        bytes = "HELLO\n".toByteArray()
        assertThrows(CloudException::class.java) { client.uploadSources(location, files, preview) }
        assertTrue(requests.all { it.requestMethod == "GET" })
    }

    @Test fun addedOrRemovedSourceAfterPreviewStopsBeforeAnyWrite() {
        val bytes = "hello\n".toByteArray()
        for (add in listOf(false, true)) {
            val current = linkedMapOf("a.yaml" to source { bytes })
            val files = sources { current.toMap() }
            val (client, requests) = fake(blob(bytes))
            val preview = client.previewUploadSources(location, files, null)
            if (add) current["b.yaml"] = source("memory:b") { bytes } else current.clear()
            assertThrows(CloudException::class.java) { client.uploadSources(location, files, preview) }
            assertTrue(requests.all { it.requestMethod == "GET" })
        }
    }

    @Test fun replacedSourceIdentityCannotReusePreviewEvenWithTheSameBytes() {
        val bytes = "hello\n".toByteArray()
        var identity = "memory:original"
        val files = sources { mapOf("a.yaml" to source(identity) { bytes }) }
        val (client, requests) = fake(blob(bytes))
        val preview = client.previewUploadSources(location, files, null)
        identity = "memory:replacement"
        assertThrows(CloudException::class.java) { client.uploadSources(location, files, preview) }
        assertTrue(requests.all { it.requestMethod == "GET" })
    }

    @Test fun contentChangingBetweenFingerprintPassesIsRejectedAndStreamsClose() {
        var opened = 0
        var closed = 0
        val file = UploadSource.stream("memory:unstable") {
            val bytes = if (opened++ == 0) "hello\n".toByteArray() else "HELLO\n".toByteArray()
            object : ByteArrayInputStream(bytes) { override fun close() { closed++; super.close() } }
        }
        assertThrows(CloudException::class.java) { file.fingerprint {} }
        assertEquals(opened, closed)
    }

    @Test fun actualBlobStreamChangesCannotCreateTreeCommitOrPublishOrReplay() {
        val original = "hello\n".toByteArray()
        var sending = false
        var opened = 0
        var closed = 0
        val file = UploadSource.stream("memory:changing") {
            opened++
            object : InputStream() {
                private var offset = 0
                override fun read(): Int {
                    val bytes = if (sending) "HELLO\n".toByteArray() else original
                    return if (offset == bytes.size) -1 else bytes[offset++].toInt() and 255
                }
                override fun close() { closed++ }
            }
        }
        val files = sources { mapOf("a.yaml" to file) }
        val (client, requests) = fake(blob(original), onBlob = { sending = true })
        val preview = client.previewUploadSources(location, files, null)
        assertThrows(CloudException::class.java) { client.uploadSources(location, files, preview) }
        assertFalse(requests.any { it.requestMethod == "POST" && (it.url.path.endsWith("/git/trees") || it.url.path.endsWith("/git/commits")) })
        assertFalse(requests.any { it.requestMethod == "PATCH" })
        assertEquals(opened, closed)
        val count = requests.size
        assertThrows(CloudException::class.java) { client.uploadSources(location, files, preview) }
        assertEquals(count, requests.size)
    }

    @Test fun publicationRechecksUnchangedSourcesNotJustUploadedFiles() {
        val original = "hello\n".toByteArray()
        var unchanged = original
        val files = sources { mapOf("a.yaml" to source { unchanged }, "b.yaml" to source("memory:b") { original }) }
        val (client, requests) = fake(blob(original), remoteA = blob(original), onCommit = { unchanged = "HELLO\n".toByteArray() })
        val preview = client.previewUploadSources(location, files, null)
        assertEquals(1, preview.unchanged)
        assertEquals(listOf("b.yaml"), preview.added)
        assertThrows(CloudException::class.java) { client.uploadSources(location, files, preview) }
        assertTrue(requests.any { it.requestMethod == "POST" && it.url.path.endsWith("/git/commits") })
        assertFalse(requests.any { it.requestMethod == "PATCH" })
    }
    @Test fun uploadedFileCountAdvancesOnlyAfterEachSuccessfulBlob() {
        val bytes = "hello".toByteArray()
        val files = sources { mapOf("a.yaml" to source { bytes }, "b.yaml" to source("memory:b") { bytes }) }
        val events = mutableListOf<Pair<Int, Int>>()
        val (client, requests) = fake(blob(bytes), progress = { completed, total -> events += completed to total })
        val preview = client.previewUploadSources(location, files, null)
        assertTrue(events.isEmpty())
        assertEquals(2, client.uploadSources(location, files, preview).changedFiles)
        assertEquals(listOf(0 to 2, 1 to 2, 2 to 2), events)
        assertEquals(2, requests.count { it.url.path.endsWith("/git/blobs") })
        assertEquals(1, requests.count { it.requestMethod == "PATCH" })
    }

    @Test fun cancellingAfterOneBlobStopsRemainingFilesAndNeverPublishesOrReplays() {
        val bytes = "hello".toByteArray()
        val files = sources { mapOf("a.yaml" to source { bytes }, "b.yaml" to source("memory:b") { bytes }) }
        var cancelled = false
        val events = mutableListOf<Pair<Int, Int>>()
        val (client, requests) = fake(blob(bytes), progress = { completed, total ->
            events += completed to total
            if (completed == 1) cancelled = true
        }, check = { if (cancelled) throw java.util.concurrent.CancellationException() })
        val preview = client.previewUploadSources(location, files, null)
        assertThrows(java.util.concurrent.CancellationException::class.java) { client.uploadSources(location, files, preview) }
        assertEquals(listOf(0 to 2, 1 to 2), events)
        assertEquals(1, requests.count { it.url.path.endsWith("/git/blobs") })
        assertFalse(requests.any { it.requestMethod == "PATCH" || it.url.path.endsWith("/git/trees") || it.url.path.endsWith("/git/commits") })
        val count = requests.size
        assertThrows(CloudException::class.java) { client.uploadSources(location, files, preview) }
        assertEquals(count, requests.size)
    }

    @Test fun checkingReportsMeasuredFileProgressBeforeAnyUpload() {
        val bytes = "hello".toByteArray()
        val (client, requests) = fake(blob(bytes))
        val events = mutableListOf<Pair<Int, Int>>()
        client.onCheckProgress = { completed, total -> events += completed to total }
        client.previewUploadSources(location, sources { mapOf("a.yaml" to source { bytes }, "b.yaml" to source("memory:b") { bytes }) }, null)
        assertEquals(listOf(0 to 2, 1 to 2, 2 to 2), events)
        assertTrue(requests.all { it.requestMethod == "GET" })
    }
}
