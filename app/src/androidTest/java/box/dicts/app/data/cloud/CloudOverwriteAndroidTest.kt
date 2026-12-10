package box.dicts.app.data.cloud

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Android resolver/PFD integration, confined to fresh test-owned files; no real user SAF grants. */
@RunWith(AndroidJUnit4::class)
class CloudOverwriteAndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var fixture: File
    private lateinit var documents: File
    private lateinit var provider: TestDocuments
    private lateinit var resolver: ContentResolver
    private val tree = DocumentsContract.buildTreeDocumentUri("kirakira.cloud.test.documents", "root")

    @Before fun prepare() {
        check(context.packageName == "box.dicts.app.cloudpreview") { "Never run against production" }
        fixture = Files.createTempDirectory(context.cacheDir.toPath(), "cloud-overwrite-test-").toFile()
        documents = File(fixture, "documents").apply { check(mkdir()) }
        provider = TestDocuments(documents)
        provider.attachInfo(context, ProviderInfo().apply {
            authority = "kirakira.cloud.test.documents"
            applicationInfo = context.applicationInfo
            exported = false
            grantUriPermissions = true
        })
        // No exported test provider or manifest changes. All Android stream calls route to this instance.
        resolver = ContentResolver.wrap(provider)
    }

    @After fun cleanOnlyThisFixture() {
        if (::fixture.isInitialized) {
            check(fixture.canonicalFile.parentFile == context.cacheDir.canonicalFile)
            check(fixture.name.startsWith("cloud-overwrite-test-"))
            check(fixture.deleteRecursively())
        }
    }

    private fun source(name: String, text: String): File = File(File(fixture, "sources").apply { mkdirs() }, name)
        .apply { parentFile!!.mkdirs(); writeText(text) }

    private fun waitFor(label: String, condition: () -> Boolean) {
        val end = android.os.SystemClock.elapsedRealtime() + 15_000
        while (android.os.SystemClock.elapsedRealtime() < end) {
            if (condition()) return
            android.os.SystemClock.sleep(20)
        }
        assertTrue("Timed out: $label", condition())
    }

    /** Use the actual VM, HTTP client and resolver streams without any network or real SAF grant. */
    private fun withDownloadModel(tasks: List<DownloadTask>, payloads: Map<String, ByteArray> = emptyMap(),
        action: (CloudViewModel, List<java.net.HttpURLConnection>) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        CloudPreferences(context).save(CloudProfile(targetTree = tree.toString(), downloadTasks = tasks),
            "sample-upload-never-for-download", "sample-download-only")
        val owner = androidx.lifecycle.ViewModelStore()
        lateinit var vm: CloudViewModel
        instrumentation.runOnMainSync { vm = CloudViewModel(context); owner.put("download-integration", vm) }
        waitFor("configuration loaded") { vm.state.value.configurationLoaded && !vm.state.value.busy }
        val connections = java.util.Collections.synchronizedList(mutableListOf<java.net.HttpURLConnection>())
        vm.downloadStore = CloudDirectoryStore(resolver)
        vm.downloadConnectionFactory = { url ->
            val names = listOf("a.yaml", "b.yaml", "c.yaml")
            val asset = if ("/releases/assets/" in url.path) url.path.substringAfterLast('/').toInt() - 1 else null
            val bytes = if (asset != null) payloads[names[asset]] ?: "new-${names[asset].substringBefore('.')}".toByteArray()
                else org.json.JSONObject().put("assets", org.json.JSONArray().apply {
                    names.forEachIndexed { index, name -> put(org.json.JSONObject().put("id", index + 1)
                        .put("name", name).put("size", payloads[name]?.size ?: 5)) }
                }).toString().toByteArray()
            check(url.host == "api.github.com" && "/releases/" in url.path) { "Unexpected fake request" }
            object : java.net.HttpURLConnection(url) {
                override fun connect() {}
                override fun disconnect() {}
                override fun usingProxy() = false
                override fun getResponseCode() = 200
                override fun getInputStream(): java.io.InputStream = java.io.ByteArrayInputStream(bytes)
                override fun getContentLengthLong() = bytes.size.toLong()
                override fun getContentType() = if (asset == null) "application/json" else "application/octet-stream"
            }.also { connections += it }
        }
        try { action(vm, connections) }
        finally {
            instrumentation.runOnMainSync { vm.cancel(); owner.clear() }
            waitFor("closed model and final save") { !vm.state.value.busy && !vm.state.value.saving }
        }
    }

    private fun batchTasks() = listOf("a", "b", "c").map { name ->
        DownloadTask(name, url = "https://github.com/owner/repo/releases/download/v1/$name.yaml")
    }

    @Test fun emptyDownloadTokenNeverBorrowsTheSavedUploadCredential() {
        withDownloadModel(listOf(batchTasks().first())) { vm, connections ->
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                vm.updateDownloadToken(""); vm.downloadTask("a")
            }
            waitFor("anonymous download completed") { !vm.state.value.busy }
            assertNull(vm.state.value.error)
            assertEquals(DownloadPhase.COMPLETE, vm.state.value.downloadProgress.getValue("a").phase)
            assertTrue(connections.isNotEmpty())
            assertTrue(connections.all { it.getRequestProperty("Authorization") == null })
            assertEquals("sample-upload-never-for-download", vm.tokenInputValue())
            assertEquals("", vm.downloadTokenInputValue())
            assertEquals("new-a", File(documents, "a.yaml").readText())
        }
    }

    @Test fun actualBatchUsesOnlyDownloadTokenAndSavedOrderNotCheckboxOrder() {
        withDownloadModel(batchTasks()) { vm, connections ->
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                listOf("c", "b", "a").forEach { vm.toggleDownloadTaskSelection(it) }
                vm.downloadSelectedTasks()
            }
            waitFor("ordered batch completion") { !vm.state.value.busy }
            assertNull(vm.state.value.error)
            assertTrue(vm.state.value.downloadProgress.values.all { it.phase == DownloadPhase.COMPLETE })
            assertEquals(listOf("a.yaml", "b.yaml", "c.yaml"), provider.openedForWrite)
            assertEquals(listOf("1", "2", "3"), connections.filter { "/releases/assets/" in it.url.path }.map { it.url.path.substringAfterLast('/') })
            assertTrue(connections.isNotEmpty())
            assertTrue(connections.all { it.getRequestProperty("Authorization") == "Bearer sample-download-only" })
            assertEquals("sample-upload-never-for-download", vm.tokenInputValue())
            for (name in listOf("a", "b", "c")) {
                assertEquals("new-$name", File(documents, "$name.yaml").readText())
                val progress = vm.state.value.downloadProgress.getValue(name)
                assertEquals(5L, progress.downloadedBytes); assertEquals(5L, progress.totalBytes)
                assertEquals("", progress.message)
                assertEquals(listOf("$name.yaml"), progress.completedPaths)
                assertEquals(tree.toString(), progress.targetTree)
                assertTrue(progress.possiblyIncompletePaths.isEmpty())
            }
            assertEquals(0, provider.deleteCalls)
            assertNull(vm.state.value.notice)
        }
    }

    @Test fun mixedBatchRoutesZipContentsAndOrdinaryFilesUsingEachOriginalUrl() {
        val bytes = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                for ((path, text) in linkedMapOf("nested/words.yaml" to "words", "dicts/inner.yaml" to "inner", "user.yaml" to "blocked")) {
                    zip.putNextEntry(ZipEntry(path)); zip.write(text.toByteArray()); zip.closeEntry()
                }
            }
        }.toByteArray()
        val tasks = listOf(
            DownloadTask("routed-zip", url = "https://github.com/owner/repo/releases/download/DiCtS/a.yaml"),
            DownloadTask("plain-zip", name = "dicts is only a name", url = "https://github.com/owner/repo/releases/download/v1/b.yaml"),
            DownloadTask("routed-file", url = "https://github.com/owner/repo/releases/download/dicts/c.yaml"),
        )
        File(documents, "user.yaml").writeText("original user state")
        File(documents, "c.yaml").writeText("unrelated root file")
        withDownloadModel(tasks, mapOf("a.yaml" to bytes, "b.yaml" to bytes)) { vm, _ ->
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                vm.setAllDownloadsSelected(true); vm.downloadSelectedTasks()
            }
            waitFor("mixed routed batch completed") { !vm.state.value.busy }
            assertNull(vm.state.value.error)
            assertTrue(vm.state.value.downloadProgress.values.all { it.phase == DownloadPhase.COMPLETE })
            assertEquals(listOf("dicts/dicts/inner.yaml", "dicts/nested/words.yaml", "dicts/inner.yaml", "nested/words.yaml", "dicts/c.yaml"),
                provider.openedForWrite)
            for (path in listOf("dicts/nested/words.yaml", "nested/words.yaml")) assertEquals("words", File(documents, path).readText())
            for (path in listOf("dicts/dicts/inner.yaml", "dicts/inner.yaml")) assertEquals("inner", File(documents, path).readText())
            assertEquals("new-c", File(documents, "dicts/c.yaml").readText())
            assertEquals("unrelated root file", File(documents, "c.yaml").readText())
            assertEquals("original user state", File(documents, "user.yaml").readText())
            assertFalse(File(documents, "dicts/user.yaml").exists())
            assertFalse(File(documents, "a.yaml").exists()); assertFalse(File(documents, "b.yaml").exists())
            val routed = vm.state.value.downloadProgress.getValue("routed-zip")
            assertEquals(listOf("dicts/dicts/inner.yaml", "dicts/nested/words.yaml"), routed.completedPaths)
            assertEquals(listOf("dicts/user.yaml"), routed.skippedPaths)
            assertEquals(listOf("dicts", "dicts/dicts", "dicts/nested"), routed.createdDirectories)
            assertEquals(listOf("dicts/inner.yaml", "nested/words.yaml"), vm.state.value.downloadProgress.getValue("plain-zip").completedPaths)
            assertEquals(listOf("user.yaml"), vm.state.value.downloadProgress.getValue("plain-zip").skippedPaths)
            assertEquals(listOf("dicts/c.yaml"), vm.state.value.downloadProgress.getValue("routed-file").completedPaths)
            assertEquals(tree.toString(), routed.targetTree)
            assertEquals(0, provider.deleteCalls)
        }
    }

    @Test fun releaseAttachmentSelectionKeepsTheOriginalTaskUrlForDestinationRouting() {
        val task = DownloadTask("routed-page", url = "https://github.com/owner/repo/releases/tag/DiCtS")
        withDownloadModel(listOf(task)) { vm, _ ->
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.runOnMainSync { vm.downloadTask(task.id) }
            waitFor("routed attachment picker") { !vm.state.value.busy }
            assertNull(vm.state.value.error)
            assertEquals(DownloadPhase.NOT_STARTED, vm.state.value.downloadProgress.getValue(task.id).phase)
            assertTrue(provider.openedForWrite.isEmpty())
            instrumentation.runOnMainSync { vm.downloadAsset(vm.state.value.assets.first()) }
            waitFor("selected attachment written below dicts") { !vm.state.value.busy }
            assertNull(vm.state.value.error)
            val progress = vm.state.value.downloadProgress.getValue(task.id)
            assertEquals(DownloadPhase.COMPLETE, progress.phase)
            assertEquals(listOf("dicts/a.yaml"), progress.completedPaths)
            assertEquals(listOf("dicts/a.yaml"), provider.openedForWrite)
            assertEquals("new-a", File(documents, "dicts/a.yaml").readText())
            assertFalse(File(documents, "a.yaml").exists())
        }
    }

    @Test fun routedWriteFailureReportsThePrefixedPathWithoutRetryOrRollback() {
        File(documents, "dicts").apply { check(mkdir()); resolve("a.yaml").writeText("original routed file") }
        File(documents, "a.yaml").writeText("unrelated root file")
        provider.failAfterTruncate = "dicts/a.yaml"
        val task = DownloadTask("routed-failure", url = "https://github.com/owner/repo/releases/download/DICTS/a.yaml")
        withDownloadModel(listOf(task)) { vm, _ ->
            InstrumentationRegistry.getInstrumentation().runOnMainSync { vm.downloadTask(task.id) }
            waitFor("routed target write stopped") { !vm.state.value.busy }
            assertNotNull(vm.state.value.error)
            val progress = vm.state.value.downloadProgress.getValue(task.id)
            assertEquals(DownloadPhase.FAILED, progress.phase)
            assertTrue(progress.completedPaths.isEmpty())
            assertEquals(listOf("dicts/a.yaml"), progress.possiblyIncompletePaths)
            assertEquals(listOf("dicts/a.yaml"), provider.openedForWrite)
            assertEquals("", File(documents, "dicts/a.yaml").readText())
            assertEquals("unrelated root file", File(documents, "a.yaml").readText())
            assertEquals(0, provider.deleteCalls)
        }
    }

    @Test fun batchFailureOrCancellationRetainsSuccessAndPartialEvidenceThenStops() {
        for (cancel in listOf(false, true)) {
            provider.openedForWrite.clear()
            listOf("a", "b", "c").forEach { File(documents, "$it.yaml").writeText("original-$it") }
            provider.failAfterTruncate = if (cancel) null else "b.yaml"
            withDownloadModel(batchTasks()) { vm, connections ->
                provider.afterOpen = { if (cancel && provider.openedForWrite.last() == "b.yaml") vm.cancel() }
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    vm.setAllDownloadsSelected(true); vm.downloadSelectedTasks()
                }
                waitFor("stopped batch") { !vm.state.value.busy }
                val progress = vm.state.value.downloadProgress
                assertEquals(DownloadPhase.COMPLETE, progress.getValue("a").phase)
                assertEquals(if (cancel) DownloadPhase.CANCELLED else DownloadPhase.FAILED, progress.getValue("b").phase)
                if (!cancel) assertEquals("下载失败", vm.state.value.errorTitle)
                assertEquals(DownloadPhase.NOT_STARTED, progress.getValue("c").phase)
                assertEquals(listOf("a.yaml"), progress.getValue("a").completedPaths)
                assertEquals(listOf("b.yaml"), progress.getValue("b").possiblyIncompletePaths)
                assertEquals("new-a", File(documents, "a.yaml").readText())
                assertEquals("", File(documents, "b.yaml").readText())
                assertEquals("original-c", File(documents, "c.yaml").readText())
                assertEquals(listOf("a.yaml", "b.yaml"), provider.openedForWrite)
                assertFalse(connections.any { it.url.path.endsWith("/releases/assets/3") })
                assertEquals(0, provider.deleteCalls)
            }
            provider.afterOpen = null
        }
    }

    @Test fun releasePageWaitsForSelectionAndBatchNeverGuessesAnAttachment() {
        val page = DownloadTask("page", url = "https://github.com/owner/repo/releases/latest")
        withDownloadModel(listOf(page, batchTasks().last())) { vm, connections ->
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.runOnMainSync { vm.downloadTask(page.id) }
            waitFor("attachment picker") { !vm.state.value.busy }
            assertNull(vm.state.value.error)
            assertEquals(DownloadPhase.NOT_STARTED, vm.state.value.downloadProgress.getValue(page.id).phase)
            assertEquals(3, vm.state.value.assets.size)
            assertTrue(provider.openedForWrite.isEmpty())
            assertFalse(connections.any { "/releases/assets/" in it.url.path })
            instrumentation.runOnMainSync { vm.downloadAsset(vm.state.value.assets.first()) }
            waitFor("selected attachment written") { !vm.state.value.busy }
            assertEquals(DownloadPhase.COMPLETE, vm.state.value.downloadProgress.getValue(page.id).phase)
            assertEquals(listOf("a.yaml"), provider.openedForWrite)
            provider.openedForWrite.clear()
            instrumentation.runOnMainSync { vm.setAllDownloadsSelected(true); vm.downloadSelectedTasks() }
            waitFor("batch refuses ambiguous attachment") { !vm.state.value.busy }
            assertEquals(DownloadPhase.FAILED, vm.state.value.downloadProgress.getValue(page.id).phase)
            assertEquals(DownloadPhase.NOT_STARTED, vm.state.value.downloadProgress.getValue("c").phase)
            assertTrue(provider.openedForWrite.isEmpty())
            assertTrue(vm.state.value.error.orEmpty().contains("具体附件"))
        }
    }

    @Test fun uploadBlacklistSkipsFilesBeforeReadingAndUsesTheSameRulesForVerification() {
        File(documents, "default.custom.yaml").writeText("patch: {}")
        File(documents, "wanxiang.gram").writeText("excluded model")
        File(documents, "user.yaml").writeText("built-in exclusion")
        File(documents, "private").apply { mkdir(); resolve("secret.yaml").writeText("excluded subtree") }
        File(documents, "userdb").apply { mkdir(); resolve("my.userdb.txt").writeText("portable dictionary") }
        File(documents, ".github").apply { mkdir(); resolve("workflow.yaml").writeText("built-in exclusion") }
        val rules = UploadBlacklist.compile("(?i)\\.gram$\n^private/")
        val sources = CloudDirectoryStore(resolver).uploadSources(tree, rules)
        fun fingerprints() = sources.scan {}.mapValues { it.value.fingerprint {} }
        val before = fingerprints()
        assertEquals(setOf("default.custom.yaml", "userdb/my.userdb.txt"), before.keys)
        val files = sources.scan {}
        assertEquals("patch: {}", files.getValue("default.custom.yaml").open(before.getValue("default.custom.yaml"))
            .bufferedReader().use { it.readText() })
        assertTrue(provider.openedForRead.all { it in files.keys })
        File(documents, "wanxiang.gram").writeText("excluded file changed")
        File(documents, "private/new.yaml").writeText("excluded new file")
        assertEquals(before, fingerprints())
        File(documents, "default.custom.yaml").writeText("included file changed")
        assertNotEquals(before, fingerprints()) // The client rejects this changed fingerprint before any write.
        File(documents, "new.yaml").writeText("new included source")
        assertNotEquals(before.keys, sources.scan {}.keys)
        assertTrue(provider.openedForWrite.isEmpty())
        assertEquals(0, provider.deleteCalls)
        assertEquals(setOf("documents"), fixture.listFiles()!!.map { it.name }.toSet())
    }

    @Test fun allExcludedUploadIsAnErrorAndEmptyBlacklistKeepsDefaultSources() {
        File(documents, "keep.gram").writeText("small source model")
        File(documents, "user.yaml").writeText("protected local state")
        val store = CloudDirectoryStore(resolver)
        assertThrows(CloudException::class.java) { store.uploadSources(tree, UploadBlacklist.compile(".*")).scan {} }
        assertTrue(provider.openedForRead.isEmpty())
        val files = store.uploadSources(tree).scan {}
        assertEquals(setOf("keep.gram"), files.keys)
        assertEquals("small source model", files.getValue("keep.gram").open(files.getValue("keep.gram").fingerprint {})
            .bufferedReader().use { it.readText() })
        assertTrue(provider.openedForWrite.isEmpty())
        assertEquals(0, provider.deleteCalls)
        assertEquals(setOf("documents"), fixture.listFiles()!!.map { it.name }.toSet())
    }

    @Test fun actualUploadNeedsNoWritableStageAndStillRejectsContentAndBlacklistChanges() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        for (mode in listOf("stable", "content", "blacklist")) {
            val text = "patch: {}"
            File(documents, "default.custom.yaml").writeText(text)
            val cache = File(fixture, "upload-cache-$mode").apply { check(mkdir()) }
            // A regular file occupies the stage path throughout the test: no temporary stage can be created.
            val stageBlocker = File(cache, "cloud-staging").apply { writeText("must stay a file") }
            val isolated = object : android.content.ContextWrapper(context) {
                override fun getApplicationContext(): android.content.Context = this
                override fun getCacheDir(): File = cache
                override fun getNoBackupFilesDir(): File = File(fixture, "upload-data-$mode").apply { mkdirs() }
            }
            CloudPreferences(isolated).save(CloudProfile(sourceTree = tree.toString(), repository = "owner/repo", directory = ""),
                "sample-upload-token", "sample-download-only")
            val owner = androidx.lifecycle.ViewModelStore()
            lateinit var vm: CloudViewModel
            instrumentation.runOnMainSync { vm = CloudViewModel(isolated); owner.put("upload-integration", vm) }
            waitFor("upload configuration") { vm.state.value.configurationLoaded && !vm.state.value.busy }
            val requests = java.util.Collections.synchronizedList(mutableListOf<java.net.HttpURLConnection>())
            val head = "1".repeat(40)
            val treeSha = "2".repeat(40)
            val commit = "3".repeat(40)
            val blob = CloudChecks.hex(CloudChecks.gitDigest(text.toByteArray().size.toLong()).apply { update(text.toByteArray()) }.digest())
            val preparing = java.util.concurrent.atomic.AtomicBoolean(true)
            val localChecks = java.util.concurrent.atomic.AtomicInteger()
            val remoteChecks = java.util.concurrent.atomic.AtomicInteger()
            fun assertPreflightProgress() {
                assertTrue(vm.state.value.busy); assertTrue(vm.state.value.uploading)
                assertEquals(0, vm.state.value.uploadedFiles); assertEquals(0, vm.state.value.uploadTotalFiles)
            }
            provider.beforeRead = { assertPreflightProgress(); localChecks.incrementAndGet(); Unit }
            vm.uploadStore = CloudDirectoryStore(resolver)
            vm.uploadConnectionFactory = { url ->
                assertTrue(vm.state.value.uploading)
                if (preparing.get()) { assertPreflightProgress(); remoteChecks.incrementAndGet() }
                assertTrue(stageBlocker.isFile)
                assertEquals("must stay a file", stageBlocker.readText())
                val (code, json) = when (url.path) {
                    "/repos/owner/repo" -> 200 to "{\"default_branch\":\"main\",\"private\":true}"
                    "/repos/owner/repo/git/ref/heads/main" -> 200 to "{\"object\":{\"type\":\"commit\",\"sha\":\"$head\"}}"
                    "/repos/owner/repo/git/commits/" + head -> 200 to "{\"tree\":{\"sha\":\"$treeSha\"}}"
                    "/repos/owner/repo/git/trees/" + treeSha -> 200 to "{\"truncated\":false,\"tree\":[]}"
                    "/repos/owner/repo/git/blobs" -> 201 to "{\"sha\":\"$blob\"}"
                    "/repos/owner/repo/git/trees" -> 201 to "{\"sha\":\"$treeSha\"}"
                    "/repos/owner/repo/git/commits" -> 201 to "{\"sha\":\"$commit\"}"
                    "/repos/owner/repo/git/refs/heads/main" -> 200 to "{\"object\":{\"sha\":\"$commit\"}}"
                    else -> error("Unexpected fake upload request")
                }
                object : java.net.HttpURLConnection(url) {
                    private val output = ByteArrayOutputStream()
                    override fun setRequestMethod(value: String) { method = value }
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    override fun getResponseCode() = code
                    override fun getInputStream(): java.io.InputStream = java.io.ByteArrayInputStream(json.toByteArray())
                    override fun getOutputStream(): java.io.OutputStream = output
                }.also { requests += it }
            }
            try {
                instrumentation.runOnMainSync { vm.prepareUpload() }
                waitFor("direct upload preview") { !vm.state.value.busy }
                assertNull(vm.state.value.error)
                assertNotNull(vm.state.value.upload)
                assertFalse(vm.state.value.uploading)
                assertTrue(localChecks.get() > 0); assertTrue(remoteChecks.get() > 0)
                assertEquals(0, vm.state.value.uploadedFiles); assertEquals(0, vm.state.value.uploadTotalFiles)
                preparing.set(false); provider.beforeRead = null
                val beforeConfirm = requests.size
                if (mode == "content") File(documents, "default.custom.yaml").writeText("patch: []") // Same byte length.
                if (mode == "blacklist") {
                    instrumentation.runOnMainSync { vm.updateUploadProfile { it.copy(uploadBlacklist = "^never-match$") } }
                    assertNull(vm.state.value.upload) // Even an unchanged accepted set invalidates the old plan.
                }
                instrumentation.runOnMainSync { vm.confirmUpload(false) }
                waitFor("direct upload confirmation") { !vm.state.value.busy }
                if (mode == "stable") {
                    assertNull(vm.state.value.error)
                    assertEquals(commit, vm.state.value.profile.lastCommit)
                    assertEquals(commit, CloudPreferences(isolated).load().profile.lastCommit)
                    assertEquals("已上传 1 个文件", vm.state.value.notice)
                    assertEquals(1, vm.state.value.uploadedFiles); assertEquals(1, vm.state.value.uploadTotalFiles)
                    assertFalse(vm.state.value.uploading)
                    assertEquals(1, requests.count { it.requestMethod == "PATCH" })
                } else {
                    assertNotNull(vm.state.value.error)
                    assertTrue(requests.all { it.requestMethod == "GET" })
                    if (mode == "blacklist") assertEquals(beforeConfirm, requests.size)
                }
                assertTrue(stageBlocker.isFile)
                assertEquals("must stay a file", stageBlocker.readText())
                assertTrue(provider.openedForWrite.isEmpty())
                assertEquals(0, provider.deleteCalls)
            } finally {
                instrumentation.runOnMainSync { owner.clear() }
                waitFor("upload model closed") { !vm.state.value.busy && !vm.state.value.saving }
                provider.beforeRead = null
            }
        }
    }

    @Test fun fixtureExercisesRealAndroidStreamsIncludingTruncationBeforeAnOpenFailure() {
        val file = File(documents, "existing.yaml").apply { writeText("original") }
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, "root/existing.yaml")
        assertEquals("original", resolver.openInputStream(uri)!!.bufferedReader().use { it.readText() })
        provider.failAfterTruncate = "existing.yaml"
        assertThrows(FileNotFoundException::class.java) { resolver.openOutputStream(uri, "wt")?.close() }
        assertEquals("", file.readText())
        assertEquals(listOf("existing.yaml"), provider.openedForWrite)
    }

    @Test fun overwriteReplacesCustomAndCreatesFilesButPreservesRuntimeAndUnrelatedData() {
        File(documents, "default.custom.yaml").writeText("old custom")
        File(documents, "keep.yaml").writeText("unrelated original")
        File(documents, "user.yaml").writeText("local user state")
        val files = linkedMapOf(
            "default.custom.yaml" to source("custom-source.yaml", "new custom"),
            "scheme/new.yaml" to source("new-source.yaml", "new scheme"),
            "user.yaml" to source("user-source.yaml", "untrusted runtime state"),
            "build/test.prism.bin" to source("compiled-source.bin", "untrusted deployment output"),
        )
        val events = mutableListOf<CloudDirectoryStore.OverwriteResult>()
        val result = CloudDirectoryStore(resolver).overwrite(tree, files, {}, { events += it })
        assertEquals(setOf("default.custom.yaml", "scheme/new.yaml"), result.completedPaths.toSet())
        assertEquals(setOf("user.yaml", "build/test.prism.bin"), result.skippedPaths.toSet())
        assertTrue(result.possiblyIncompletePaths.isEmpty())
        assertTrue(result.notStartedPaths.isEmpty())
        assertEquals(listOf("scheme"), result.createdDirectories)
        assertEquals("new custom", File(documents, "default.custom.yaml").readText())
        assertEquals("new scheme", File(documents, "scheme/new.yaml").readText())
        assertEquals("unrelated original", File(documents, "keep.yaml").readText())
        assertEquals("local user state", File(documents, "user.yaml").readText())
        assertFalse(File(documents, "build").exists())
        assertTrue(events.any { "default.custom.yaml" in it.possiblyIncompletePaths && "default.custom.yaml" !in it.completedPaths })
        assertEquals(0, provider.deleteCalls)
        assertEquals(setOf("documents", "sources"), fixture.listFiles()!!.map { it.name }.toSet())
        assertEquals(setOf("default.custom.yaml", "keep.yaml", "scheme", "user.yaml"), documents.listFiles()!!.map { it.name }.toSet())
    }

    @Test fun failedOpenReportsPriorSuccessAndCurrentTruncationWithoutRollbackOrLaterWrites() {
        listOf("a.yaml", "b.yaml", "c.yaml").forEach { File(documents, it).writeText("original-$it") }
        provider.failAfterTruncate = "b.yaml"
        val files = linkedMapOf(
            "a.yaml" to source("a.yaml", "new-a"),
            "b.yaml" to source("b.yaml", "new-b"),
            "c.yaml" to source("c.yaml", "new-c"),
        )
        var observed = CloudDirectoryStore.OverwriteResult()
        assertThrows(FileNotFoundException::class.java) {
            CloudDirectoryStore(resolver).overwrite(tree, files, {}, { observed = it })
        }
        assertEquals(listOf("a.yaml"), observed.completedPaths)
        assertEquals(listOf("b.yaml"), observed.possiblyIncompletePaths)
        assertEquals(listOf("c.yaml"), observed.notStartedPaths)
        assertEquals("new-a", File(documents, "a.yaml").readText())
        assertEquals("", File(documents, "b.yaml").readText())
        assertEquals("original-c.yaml", File(documents, "c.yaml").readText())
        assertEquals(listOf("a.yaml", "b.yaml"), provider.openedForWrite)
        assertEquals(0, provider.deleteCalls)
    }

    @Test fun cancellationAfterOutputOpenKeepsCurrentPathUncertainAndNeverStartsNextFile() {
        File(documents, "a.yaml").writeText("original-a")
        File(documents, "b.yaml").writeText("original-b")
        var cancelled = false
        provider.afterOpen = { cancelled = true }
        var observed = CloudDirectoryStore.OverwriteResult()
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            CloudDirectoryStore(resolver).overwrite(tree, linkedMapOf(
                "a.yaml" to source("a.yaml", "new-a"), "b.yaml" to source("b.yaml", "new-b")),
                { if (cancelled) throw java.util.concurrent.CancellationException("injected test cancellation") }, { observed = it })
        }
        assertTrue(observed.completedPaths.isEmpty())
        assertEquals(listOf("a.yaml"), observed.possiblyIncompletePaths)
        assertEquals(listOf("b.yaml"), observed.notStartedPaths)
        assertEquals("", File(documents, "a.yaml").readText())
        assertEquals("original-b", File(documents, "b.yaml").readText())
        assertEquals(listOf("a.yaml"), provider.openedForWrite)
        assertEquals(0, provider.deleteCalls)
    }

    @Test fun incompatibleDirectoryStructureIsRejectedBeforeAnyTargetStreamOpens() {
        assertTrue(File(documents, "clash.yaml").mkdir())
        val error = runCatching {
            CloudDirectoryStore(resolver).overwrite(tree, mapOf("clash.yaml" to source("clash.yaml", "must not write")), {})
        }.exceptionOrNull()
        assertTrue("Must reject file versus directory conflict", error is CloudException || error is IllegalArgumentException)
        assertTrue(provider.openedForWrite.isEmpty())
        assertTrue(File(documents, "clash.yaml").isDirectory)
        assertEquals(0, provider.deleteCalls)
    }

    private class TestDocuments(root: File) : ContentProvider() {
        // Android may expose cache paths through an aliased /data/user/0 or /data/data
        // prefix. Document IDs and relative bookkeeping must use the same canonical root
        // as resolve(), otherwise the fixture manufactures ../ paths that SafePackage must reject.
        private val root = root.canonicalFile
        var failAfterTruncate: String? = null
        var afterOpen: (() -> Unit)? = null
        var beforeRead: (() -> Unit)? = null
        val openedForWrite = mutableListOf<String>()
        val openedForRead = mutableListOf<String>()
        var deleteCalls = 0
        override fun onCreate() = true

        private fun resolve(id: String): File {
            val relative = if (id == "root") "" else id.removePrefix("root/")
            require(id == "root" || id.startsWith("root/"))
            if (relative.isNotEmpty()) SafePackage.safeRelativePath(relative)
            val file = File(root, relative).canonicalFile
            require(file == root.canonicalFile || file.toPath().startsWith(root.canonicalFile.toPath()))
            return file
        }
        private fun id(file: File): String = if (file == root) "root" else "root/" + file.relativeTo(root).invariantSeparatorsPath
        override fun getType(uri: Uri): String = if (resolve(DocumentsContract.getDocumentId(uri)).isDirectory)
            DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream"

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
            val parent = resolve(DocumentsContract.getDocumentId(uri))
            val files = if (uri.lastPathSegment == "children") parent.listFiles()?.sortedBy { it.name }.orEmpty() else listOf(parent)
            val columns = projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            return MatrixCursor(columns).apply {
                for (file in files) addRow(columns.map { column -> when (column) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> id(file)
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME -> file.name
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> if (file.isDirectory) DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream"
                    DocumentsContract.Document.COLUMN_SIZE -> file.length()
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED -> file.lastModified()
                    else -> null
                } }.toTypedArray<Any?>())
            }
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val file = resolve(DocumentsContract.getDocumentId(uri))
            if (!file.isFile) throw FileNotFoundException("test document missing")
            if ('w' !in mode) beforeRead?.invoke()
            val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
            if ('w' in mode) {
                val path = file.relativeTo(root).invariantSeparatorsPath
                openedForWrite += path
                if (path == failAfterTruncate) {
                    descriptor.close()
                    throw FileNotFoundException("injected failure after truncate, before returning stream")
                }
                afterOpen?.invoke()
            } else openedForRead += file.relativeTo(root).invariantSeparatorsPath
            return descriptor
        }

        @Suppress("DEPRECATION")
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
            if (method != "android:createDocument") return super.call(method, arg, extras)
            val values = requireNotNull(extras)
            val parentUri = requireNotNull(values.getParcelable<Uri>("uri"))
            val parent = resolve(DocumentsContract.getDocumentId(parentUri))
            val name = requireNotNull(values.getString(DocumentsContract.Document.COLUMN_DISPLAY_NAME))
            SafePackage.safeRelativePath(name); require('/' !in name)
            val made = File(parent, name)
            check(!made.exists())
            if (values.getString(DocumentsContract.Document.COLUMN_MIME_TYPE) == DocumentsContract.Document.MIME_TYPE_DIR) check(made.mkdir())
            else check(made.createNewFile())
            return Bundle().apply { putParcelable("uri", DocumentsContract.buildDocumentUriUsingTree(parentUri, id(made))) }
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            deleteCalls++
            throw AssertionError("No-backup overwrite must not silently delete or roll back")
        }
    }
}
