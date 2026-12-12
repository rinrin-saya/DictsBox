package box.dicts.app.data

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.database.Cursor
import android.database.MatrixCursor
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic shared root, never production/user files; does not simulate an Android storage grant. */
@RunWith(AndroidJUnit4::class)
class SourceDirectoryAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val base get() = instrumentation.targetContext
    private lateinit var root: File
    private lateinit var shared: File
    private lateinit var context: Context
    private lateinit var vm: MainViewModel
    private lateinit var owner: ViewModelStore
    private lateinit var scopeJob: Job

    @Before fun createFixture() {
        check(base.packageName == "box.dicts.app.cloudpreview") { "Never run against production" }
        root = File(base.cacheDir, "source-directory-" + UUID.randomUUID()).apply { check(mkdirs()) }
        shared = File(root, "shared").apply { check(mkdirs()) }
        context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = File(root, "no-backup").apply { mkdirs() }
            override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
            override fun getExternalFilesDirs(type: String?): Array<File> = arrayOf(
                File(shared, "Android/data/" + base.packageName + "/files").apply { mkdirs() })
        }
        instrumentation.runOnMainSync {
            vm = MainViewModel(context, ThemeStore(base))
            owner = ViewModelStore().also { it.put("source-test", vm) }
            scopeJob = requireNotNull(vm.viewModelScope.coroutineContext[Job])
        }
        val restore = MainViewModel::class.java.getDeclaredField("sessionRestoreJob")
            .apply { isAccessible = true }.get(vm) as Job
        runBlocking { restore.join() }
        // ThemeStore is read-only in this fixture; wait for its initial snapshot before state injection.
        instrumentation.waitForIdleSync()
    }

    @After fun closeFixture() {
        if (::owner.isInitialized) {
            instrumentation.runOnMainSync { owner.clear() }
            runBlocking { scopeJob.join() }
        }
        if (::root.isInitialized) check(root.deleteRecursively())
    }

    private fun resolver(open: () -> ParcelFileDescriptor, queryChildren: (Uri) -> Cursor? = { null }): ContentResolver {
        val provider = object : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri) = "application/octet-stream"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = queryChildren(uri)
        override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
            throw UnsupportedOperationException()
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
            throw UnsupportedOperationException()
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = open()
        }
        provider.attachInfo(context, ProviderInfo().apply {
            authority = "fixture.local.documents;fixture.documents"
            applicationInfo = context.applicationInfo
            exported = false
            grantUriPermissions = true
        })
        return ContentResolver.wrap(provider)
    }

    private fun resolve(uri: Uri, resolver: ContentResolver = context.contentResolver): SourceDirectoryLocation? =
        MainViewModel::class.java.getDeclaredMethod("localSourceDirectoryFor", ContentResolver::class.java,
            Uri::class.java, CancellationSignal::class.java).apply { isAccessible = true }
            .invoke(vm, resolver, uri, null) as SourceDirectoryLocation?

    private fun input(name: String = "词库/输入.dict.yaml"): File = File(shared, name).apply {
        parentFile!!.mkdirs(); writeText("测试词库")
    }

    @Test fun recognizedParentIsRetainedBeforeAllFilesAccessAndRejectsUnsafeLocations() {
        val unopened = resolver { throw AssertionError("Recognized URI must not need a provider reopen") }
        val uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download/词库/输入.dict.yaml")
        val expected = File(Environment.getExternalStorageDirectory(), "Download/词库").canonicalPath
        assertEquals(expected, resolve(uri, unopened)?.localDirectoryPath)
        assertEquals("Download/词库", resolve(uri, unopened)?.relativePath)
        assertNull(resolve(DocumentsContract.buildDocumentUri("com.android.externalstorage.documents",
            "primary:Download/../private.yaml"), unopened))
        assertNull(resolve(Uri.fromFile(File(shared, "Android/data/private.yaml")), unopened))
        assertNull(resolve(Uri.fromFile(File(root, "outside.yaml")), unopened))
    }

    @Test fun opaqueLocalProviderUsesVerifiedDescriptorInsteadOfGuessingItsDocumentId() {
        val file = input()
        val opaque = Uri.parse("content://fixture.local.documents/document/not-a-path")
        val opens = AtomicInteger()
        val result = resolve(opaque, resolver {
            opens.incrementAndGet()
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        })
        assertEquals("The positive case must reach openFile", 1, opens.get())
        assertEquals(file.parentFile!!.canonicalPath, result?.localDirectoryPath)
        assertEquals("词库", result?.relativePath)
        assertEquals("", result?.treeUri)
    }

    @Test fun privateCachePipesDeletedDescriptorsAndSymlinkEscapesCannotBecomeOriginalDirectories() {
        val opaque = Uri.parse("content://fixture.documents/document/opaque")
        val opens = AtomicInteger()
        val cache = File(root, "provider-cache.bin").apply { writeText("cached cloud copy") }
        assertNull(resolve(opaque, resolver {
            opens.incrementAndGet()
            ParcelFileDescriptor.open(cache, ParcelFileDescriptor.MODE_READ_ONLY)
        }))
        assertEquals("Private cache rejection must exercise the descriptor", 1, opens.get())
        assertNull(resolve(opaque, resolver {
            opens.incrementAndGet()
            val pipe = ParcelFileDescriptor.createPipe(); pipe[1].close(); pipe[0]
        }))
        assertEquals("Pipe rejection must exercise the descriptor", 2, opens.get())
        assertNull(resolve(opaque, resolver {
            opens.incrementAndGet()
            val file = input("deleted.yaml")
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).also { check(file.delete()) }
        }))
        assertEquals("Deleted-file rejection must exercise the descriptor", 3, opens.get())
        val link = File(shared, "escape")
        java.nio.file.Files.createSymbolicLink(link.toPath(), cache.toPath())
        assertNull(resolve(Uri.fromFile(link)))
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun exportRechecksOldNullMetadataAndPersistsItWithoutReimportOrColdStartIo() {
        val source = input()
        val id = "source-fixture"
        val output = File(ProcessingArtifactCache(context).outputs, id + "-0.bin").apply {
            parentFile!!.mkdirs(); writeText("processed fixture")
        }
        val flow = MainViewModel::class.java.getDeclaredField("_state").apply { isAccessible = true }
            .get(vm) as MutableStateFlow<DictUiState>
        val outputs = MainViewModel::class.java.getDeclaredField("outputsByFile").apply { isAccessible = true }
            .get(vm) as MutableMap<String, List<ProcessOutput>>
        val file = DictFile("input.yaml", "fixture", FileStatus.PINYIN_DONE, id = id,
            uri = Uri.fromFile(source).toString(), hasOutput = true)
        instrumentation.runOnMainSync {
            outputs[id] = listOf(ProcessOutput("processed.yaml", output, result = emptyProcessResult(), outputId = "$id:0"))
            flow.value = flow.value.copy(files = listOf(file), exportPathMode = ExportPathMode.SOURCE,
                exportToSourceDirectory = true, message = null)
            val payload = requireNotNull(vm.requestExportFiles(setOf(id)))
            assertTrue(vm.exportPayloadToConfiguredPath(payload))
        }
        val end = SystemClock.elapsedRealtime() + 15_000
        while (vm.state.value.message == null && SystemClock.elapsedRealtime() < end) SystemClock.sleep(25)
        val message = vm.state.value.message.orEmpty()
        assertTrue(message, message.contains("已导出") || message.contains("管理共享存储文件"))
        assertEquals(source.parentFile!!.canonicalPath, vm.state.value.files.single().sourceDirectory?.localDirectoryPath)
        val session = File(context.noBackupFilesDir, "kirakira-session/session.json")
        assertEquals(source.parentFile!!.canonicalPath, JSONObject(session.readText()).getJSONArray("files")
            .getJSONObject(0).getJSONObject("sourceDirectory").getString("localDirectoryPath"))
    }

    @Test fun privateProviderDocumentResolvesViaGrantedTreeUriWhenDirectPathIsUnavailable() {
        val treeUri = DocumentsContract.buildTreeDocumentUri("fixture.private.documents", "root/rime")
        val docUri = DocumentsContract.buildDocumentUri("fixture.private.documents", "root/rime/dicts/custom.dict.yaml")
        val method = MainViewModel::class.java.getDeclaredMethod(
            "grantedTreeSourceDirectoryFor",
            ContentResolver::class.java,
            Uri::class.java,
            Iterable::class.java,
        ).apply { isAccessible = true }
        val resolved = method.invoke(vm, context.contentResolver, docUri, listOf(treeUri.toString())) as SourceDirectoryLocation?
        assertNotNull(resolved)
        assertEquals(treeUri.toString(), resolved?.treeUri)
        assertEquals("root/rime/dicts", resolved?.parentDocumentId)
        assertEquals("dicts", resolved?.relativePath)
        assertNull(resolved?.localDirectoryPath)
    }
    @Test fun opaquePrivateProviderIdsResolveOnlyWhenFoundInsideGrantedTree() {
        val authority = "fixture.private.documents"
        val treeUri = DocumentsContract.buildTreeDocumentUri(authority, "opaque-root-id")
        val childRows = linkedMapOf(
            "opaque-root-id" to listOf(arrayOf<Any?>("opaque-rime-id", DocumentsContract.Document.MIME_TYPE_DIR, "rime")),
            "opaque-rime-id" to listOf(arrayOf<Any?>("opaque-dicts-id", DocumentsContract.Document.MIME_TYPE_DIR, "dicts")),
            "opaque-dicts-id" to listOf(arrayOf<Any?>("opaque-file-id", "application/octet-stream", "custom.dict.yaml")),
        )
        val queried = mutableListOf<String>()
        val syntheticResolver = resolver(
            open = { throw AssertionError("Tree traversal must not guess a private provider path") },
            queryChildren = { queryUri ->
                val parentId = childRows.keys.firstOrNull { parent ->
                    queryUri == DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parent)
                }
                if (parentId == null) null else {
                    queried += parentId
                    MatrixCursor(arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    )).apply { childRows.getValue(parentId).forEach(::addRow) }
                }
            },
        )
        val method = MainViewModel::class.java.getDeclaredMethod(
            "grantedTreeSourceDirectoryFor",
            ContentResolver::class.java,
            Uri::class.java,
            Iterable::class.java,
        ).apply { isAccessible = true }
        fun resolve(documentId: String): SourceDirectoryLocation? = method.invoke(
            vm,
            syntheticResolver,
            DocumentsContract.buildDocumentUri(authority, documentId),
            listOf(treeUri.toString()),
        ) as SourceDirectoryLocation?

        val resolved = resolve("opaque-file-id")
        assertNotNull(resolved)
        assertEquals(treeUri.toString(), resolved?.treeUri)
        assertEquals("opaque-dicts-id", resolved?.parentDocumentId)
        assertEquals("rime/dicts", resolved?.relativePath)
        assertEquals(listOf("opaque-root-id", "opaque-rime-id", "opaque-dicts-id"), queried)
        assertNull(resolve("opaque-outside-id"))
    }

}
