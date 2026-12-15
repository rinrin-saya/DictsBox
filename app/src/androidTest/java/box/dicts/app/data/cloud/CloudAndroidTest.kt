package box.dicts.app.data.cloud

import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import android.graphics.Color
import android.os.SystemClock
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.io.File
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import box.dicts.app.MainActivity
import box.dicts.app.DictApplication
import box.dicts.app.data.MainViewModel
import box.dicts.app.data.ThemeMode
import box.dicts.app.ui.screens.UploadCommitIdentitySection
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Isolated CI preview only. Sample credentials, no network operations or user scheme files. */
@RunWith(AndroidJUnit4::class)
class CloudAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val file get() = File(context.noBackupFilesDir, "cloud-profile-v1.json")
    private val models = mutableListOf<CloudViewModel>()
    private val owners = mutableListOf<ViewModelStore>()
    private val token = "sample-android-test-credential"

    @Before fun resetProfile() {
        check(context.packageName == "box.dicts.app.cloudpreview") { "Never run against production" }
        listOf("cloud-profile-v1.json", "cloud-profile-v1.json.bak", "cloud-profile-v1.json.new").forEach {
            val target = File(context.noBackupFilesDir, it)
            check(!target.exists() || target.delete())
        }
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null); deleteEntry("kirakira.cloud.token.v1"); deleteEntry("kirakira.cloud.download.token.v1")
        }
    }
    @After fun finishWrites() {
        File(context.noBackupFilesDir, "cloud-profile-v1.json.new").let { if (it.isDirectory) it.delete() }
        main { owners.forEach { it.clear() } }
        await("final saves") { models.none { it.state.value.saving } }
    }
    private fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)
    private fun saved() = CloudPreferences(context).load()
    private fun model(): CloudViewModel {
        lateinit var vm: CloudViewModel
        main { vm = CloudViewModel(context); ViewModelStore().also { it.put("test", vm); owners += it }; models += vm }
        await("configuration load") { vm.state.value.let { it.configurationLoaded && !it.loading && !it.busy } }
        return vm
    }
    private fun await(label: String, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < end) { if (condition()) return; SystemClock.sleep(25) }
        assertTrue("Timed out waiting for $label", condition())
    }

    @Test fun noSavedProfileGetsModelPresetAndDeletingItPersistsEmptyList() {
        val preset = DownloadTasks.initialTasks()
        assertEquals(preset, saved().profile.downloadTasks)
        assertFalse("Reading a new profile must not write it", file.exists())
        val vm = model()
        assertEquals(preset, vm.state.value.profile.downloadTasks)
        main { vm.deleteDownloadTask(preset.single().id); owners.single().clear() }
        await("deleted first-run preset saved") {
            !vm.state.value.saving && saved().profile.downloadTasks.isEmpty()
        }
        val reloaded = model()
        assertTrue(reloaded.state.value.profile.downloadTasks.isEmpty())
        assertTrue(reloaded.state.value.selectedDownloadIds.isEmpty())
    }

    @Test fun anExistingEmptyTaskListDoesNotReceiveTheFirstRunPreset() {
        CloudPreferences(context).save(CloudProfile(), "", "")
        assertTrue(saved().profile.downloadTasks.isEmpty())
    }

    @Test fun realKeystoreAndAtomicFilePreserveTaskFieldsWithoutPlaintextToken() {
        val profile = CloudProfile(repository = "owner/repo", uploadBlacklist = "(?i)\\.gram$\n^private/", downloadTasks = listOf(
            DownloadTask("encrypted", "测试任务", "https://example.com/a?signature=sample", "mine.yaml")))
        CloudPreferences(context).save(profile, token)
        val json = JSONObject(file.readText())
        assertFalse(file.readText().contains(token)); assertTrue(json.getString("iv").isNotBlank())
        assertTrue(json.getString("token").isNotBlank()); assertEquals(profile, saved().profile)
        assertEquals(token, saved().token); assertNull(saved().error)
    }

    @Test fun uploadBlacklistValidationAndPersistenceDoNotAffectEitherTokenOrDownloadTasks() {
        val before = CloudProfile(repository = "owner/repo", uploadBlacklist = "\\.gram$", downloadTasks = listOf(
            DownloadTask("kept-download", url = "https://example.com/kept.yaml")))
        CloudPreferences(context).save(before, token, "sample-download-only")
        val vm = model()
        main { vm.saveProfile(vm.state.value.profile.copy(uploadBlacklist = "valid\n[")); vm.flushConfigurationNow() }
        assertTrue(vm.state.value.error.orEmpty().contains("第 2 行"))
        assertEquals(before, vm.state.value.profile)
        assertEquals(before, saved().profile)
        val rules = "(?i)\\.gram$\n^private/"
        main { vm.dismissError(); vm.saveProfile(vm.state.value.profile.copy(uploadBlacklist = rules)); vm.flushConfigurationNow() }
        await("blacklist saved with both encrypted tokens") {
            !vm.state.value.saving && runCatching { saved().let {
                it.profile.uploadBlacklist == rules && it.token == token && it.downloadToken == "sample-download-only"
            } }.getOrDefault(false)
        }
        val reloaded = model()
        assertEquals(rules, reloaded.state.value.profile.uploadBlacklist)
        assertEquals(before.downloadTasks, reloaded.state.value.profile.downloadTasks)
        main { reloaded.saveProfile(reloaded.state.value.profile.copy(uploadBlacklist = "")); reloaded.flushConfigurationNow() }
        await("blacklist explicitly cleared") { !reloaded.state.value.saving && saved().profile.uploadBlacklist.isEmpty() }
    }

    @Test fun commitIdentityPersistencePreservesTokensDownloadsAndSyncBaseline() {
        val before = CloudProfile(repository = "owner/repo", targetTree = "content://sample/tree/target",
            lastTarget = "kept-target", lastCommit = "1".repeat(40), downloadTasks = listOf(
                DownloadTask("identity-download", url = "https://example.com/kept.yaml")))
        CloudPreferences(context).save(before, token, "sample-download-only")
        val vm = model()
        val stored = file.readText()
        main { vm.saveProfile(vm.state.value.profile.copy(commitName = "")); vm.flushConfigurationNow() }
        assertTrue(vm.state.value.error.orEmpty().contains("提交身份"))
        assertEquals(before, vm.state.value.profile); assertEquals(stored, file.readText())
        main {
            vm.dismissError()
            vm.saveProfile(vm.state.value.profile.copy(commitName = " Fixture Author ", commitEmail = " fixture@example.com "))
            vm.flushConfigurationNow()
        }
        await("commit identity saved independently") {
            !vm.state.value.saving && runCatching { saved().let {
                it.profile.commitName == "Fixture Author" && it.profile.commitEmail == "fixture@example.com" &&
                    it.token == token && it.downloadToken == "sample-download-only"
            } }.getOrDefault(false)
        }
        val reloaded = model()
        assertEquals(before.targetKey(), reloaded.state.value.profile.targetKey())
        assertEquals(before.downloadTasks, reloaded.state.value.profile.downloadTasks)
        assertEquals(before.targetTree, reloaded.state.value.profile.targetTree)
        assertEquals(before.lastTarget, reloaded.state.value.profile.lastTarget)
        assertEquals(before.lastCommit, reloaded.state.value.profile.lastCommit)
        main {
            reloaded.saveProfile(reloaded.state.value.profile.copy(commitName = " ", commitEmail = ""))
            reloaded.flushConfigurationNow()
        }
        await("both blank identity fields restore bot defaults") {
            !reloaded.state.value.saving && saved().profile.commitIdentity() == CommitIdentity()
        }
        assertEquals(CommitIdentity.DEFAULT_NAME, saved().profile.commitName)
        assertEquals(CommitIdentity.DEFAULT_EMAIL, saved().profile.commitEmail)
        assertEquals(token, saved().token); assertEquals("sample-download-only", saved().downloadToken)
    }

    @Test fun rapidUploadFieldEditsPersistRawValuesWithoutLosingTokensDownloadsOrBaseline() {
        val before = CloudProfile(repository = "owner/repo", sourceTree = "content://sample/tree/source",
            targetTree = "content://sample/tree/target", lastTarget = "kept-target", lastCommit = "1".repeat(40),
            downloadTasks = listOf(DownloadTask("upload-kept-download", url = "https://example.com/kept.yaml")))
        val downloadToken = "sample-upload-edit-download-token"
        CloudPreferences(context).save(before, token, downloadToken)
        val vm = model()
        val expected = before.copy(repository = " owner/repo-5 ", branch = " feature/edit-5 ", directory = " scheme-5 ",
            uploadBlacklist = "# edit 5\n^private/", commitName = " Fixture Author 5 ", commitEmail = " fixture5@example.com ")
        main {
            // One main-thread turn: each field must merge into the latest configuration, not a stale UI capture.
            repeat(6) { index ->
                vm.updateUploadProfile { it.copy(repository = " owner/repo-$index ") }
                vm.updateUploadProfile { it.copy(branch = " feature/edit-$index ") }
                vm.updateUploadProfile { it.copy(directory = " scheme-$index ") }
                vm.updateUploadProfile { it.copy(uploadBlacklist = "# edit $index\n^private/") }
                vm.updateUploadProfile { it.copy(commitName = " Fixture Author $index ") }
                vm.updateUploadProfile { it.copy(commitEmail = " fixture$index@example.com ") }
            }
            assertEquals(expected, vm.state.value.profile)
            owners.single().clear() // Final drain must not wait for the debounce timer or another UI frame.
        }
        await("latest raw upload edits survive immediate close") {
            !vm.state.value.saving && runCatching { saved().let {
                it.profile == expected && it.token == token && it.downloadToken == downloadToken
            } }.getOrDefault(false)
        }
        assertEquals(expected, model().state.value.profile)
        assertFalse(file.readText().contains(token)); assertFalse(file.readText().contains(downloadToken))
    }

    @Test fun incompleteUploadEditsAutosaveAndReloadButCannotReachSourceAccess() {
        CloudPreferences(context).save(CloudProfile(sourceTree = "content://invalid-test-provider/tree/source"), token)
        val vm = model()
        main {
            vm.updateUploadProfile { it.copy(uploadBlacklist = "[") }
            vm.updateUploadProfile { it.copy(commitEmail = "") }
        }
        // No explicit flush: prove that editing itself schedules persistence, even for unfinished input.
        await("incomplete upload text automatically saved") {
            !vm.state.value.saving && runCatching { saved().profile.let {
                it.uploadBlacklist == "[" && it.commitEmail.isEmpty()
            } }.getOrDefault(false)
        }
        assertNull(vm.state.value.error)
        val reloaded = model()
        assertEquals("[", reloaded.state.value.profile.uploadBlacklist)
        assertEquals("", reloaded.state.value.profile.commitEmail)
        main { reloaded.prepareUpload() }
        await("unfinished identity blocks before invalid source access") {
            !reloaded.state.value.busy && reloaded.state.value.error != null
        }
        assertTrue(reloaded.state.value.error.orEmpty().contains("提交身份")); assertNull(reloaded.state.value.upload)
        main {
            reloaded.dismissError()
            reloaded.updateUploadProfile { it.copy(commitName = "", commitEmail = "") }
            reloaded.prepareUpload()
        }
        await("unfinished blacklist still blocks before invalid source access") {
            !reloaded.state.value.busy && reloaded.state.value.error != null
        }
        assertTrue(reloaded.state.value.error.orEmpty().contains("第 1 行")); assertNull(reloaded.state.value.upload)
        main { reloaded.dismissError(); reloaded.updateUploadProfile { it.copy(uploadBlacklist = "") } }
        await("cleared fields remain empty instead of normalizing while typing") {
            !reloaded.state.value.saving && runCatching { saved().profile.let {
                it.uploadBlacklist.isEmpty() && it.commitName.isEmpty() && it.commitEmail.isEmpty() &&
                    it.commitIdentity() == CommitIdentity()
            } }.getOrDefault(false)
        }
    }

    @Test fun restoredInvalidCommitIdentityStopsBeforeScanningOrNetworking() {
        CloudPreferences(context).save(CloudProfile(sourceTree = "content://invalid-test-provider/tree/source", commitEmail = ""), token)
        val vm = model()
        main { vm.prepareUpload() }
        await("invalid restored identity rejected before source access") { !vm.state.value.busy && vm.state.value.error != null }
        assertTrue(vm.state.value.error.orEmpty().contains("提交身份"))
        assertNull(vm.state.value.upload)
        assertEquals("", saved().profile.commitEmail)
    }

    @Test fun commitIdentitySectionHasIntermediateHeightsInBothDirections() {
        val visible = androidx.compose.runtime.mutableStateOf(false)
        val heights = CopyOnWriteArrayList<Int>()
        val latestHeight = AtomicInteger(-1)
        val expandedHeight = AtomicInteger(-1)
        val failure = AtomicReference<Throwable?>(null)
        var recomposer: Recomposer? = null
        var scope: CoroutineScope? = null
        val device = UiDevice.getInstance(instrumentation)
        device.wakeUp(); device.executeShellCommand("wm dismiss-keyguard"); device.pressHome(); device.waitForIdle()
        fun settledAt(label: String, height: Int) {
            await(label) { failure.get() != null || (latestHeight.get() == height &&
                recomposer?.currentState?.value == Recomposer.State.Idle) }
            failure.get()?.let { throw AssertionError("Animation fixture failed", it) }
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    // This fixture must exercise real frames even when emulator CI disables system animations.
                    val motion = object : MotionDurationScale { override val scaleFactor = 1f }
                    val animationScope = CoroutineScope(AndroidUiDispatcher.Main + motion + SupervisorJob() +
                        CoroutineExceptionHandler { _, error -> failure.set(error) })
                    val parent = Recomposer(animationScope.coroutineContext)
                    scope = animationScope; recomposer = parent
                    animationScope.launch { parent.runRecomposeAndApplyChanges() }
                    activity.setContent(parent = parent) {
                        val density = LocalDensity.current
                        SideEffect { expandedHeight.set(with(density) { 10.dp.roundToPx() + 200.dp.roundToPx() }) }
                        Column {
                            Box(Modifier.height(40.dp))
                            // Keep the observer outside AnimatedVisibility: its layout leaves after exit.
                            Box(Modifier.fillMaxWidth().onSizeChanged { size ->
                                latestHeight.set(size.height); heights += size.height
                            }) {
                                UploadCommitIdentitySection(visible = visible.value) {
                                    Box(Modifier.fillMaxWidth().height(200.dp))
                                }
                            }
                        }
                    }
                }
                settledAt("identity initially collapsed", 0)
                assertTrue(expandedHeight.get() > 0)
                repeat(2) { cycle ->
                    main { heights.clear(); visible.value = true }
                    settledAt("identity expanded on cycle $cycle", expandedHeight.get())
                    val entering = heights.toList()
                    assertTrue("Expansion must contain intermediate heights: $entering",
                        entering.any { it > 0 && it < expandedHeight.get() })
                    android.util.Log.i("CloudUiTest", "Identity enter heights: $entering")
                    main { heights.clear(); visible.value = false }
                    settledAt("identity collapsed on cycle $cycle", 0)
                    val leaving = heights.toList()
                    assertTrue("Collapse must contain intermediate heights: $leaving",
                        leaving.any { it > 0 && it < expandedHeight.get() })
                    android.util.Log.i("CloudUiTest", "Identity exit heights: $leaving")
                }
            }
        } finally {
            main { recomposer?.cancel(); scope?.cancel() }
        }
    }

    @Test fun uploadCommitIdentityExpandsEditsAndUsesThemeSpecificIconColors() {
        val vm = model()
        val dark = androidx.compose.runtime.mutableStateOf(false)
        val device = UiDevice.getInstance(instrumentation)
        device.wakeUp(); device.executeShellCommand("wm dismiss-keyguard"); device.pressHome(); device.waitForIdle()
        fun top() {
            repeat(3) {
                device.swipe(device.displayWidth / 2, device.displayHeight * 3 / 10,
                    device.displayWidth / 2, device.displayHeight * 8 / 10, 20)
                device.waitForIdle()
            }
        }
        fun show(selector: androidx.test.uiautomator.BySelector): androidx.test.uiautomator.UiObject2 {
            device.wait(Until.findObject(selector), 1_000)?.let { return it }
            top()
            repeat(8) {
                device.findObject(selector)?.let { return it }
                device.swipe(device.displayWidth / 2, device.displayHeight * 8 / 10,
                    device.displayWidth / 2, device.displayHeight * 3 / 10, 20)
                device.waitForIdle()
            }
            dumpUiState("identity target missing: $selector")
            throw AssertionError("Commit identity UI target missing: $selector")
        }
        fun nodes(node: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> = sequence {
            yield(node)
            for (index in 0 until node.childCount) node.getChild(index)?.let { yieldAll(nodes(it)) }
        }
        fun editor(description: String): AccessibilityNodeInfo {
            show(By.desc(description))
            val root = requireNotNull(instrumentation.uiAutomation.rootInActiveWindow)
            val label = requireNotNull(nodes(root).firstOrNull { it.contentDescription?.toString() == description })
            return requireNotNull(generateSequence(label) { it.parent }.firstOrNull { it.isEditable }
                ?: nodes(label).firstOrNull { it.isEditable })
        }
        fun edit(description: String, value: String) {
            val arguments = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
            assertTrue(editor(description).performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments))
            device.waitForIdle()
        }
        fun clickIdentity(description: String, expectedDescription: String) {
            top()
            val selector = By.desc(description)
            var previous: android.graphics.Rect? = null
            var stableFrames = 0
            await("identity action settles: $description") {
                device.waitForIdle()
                val current = runCatching { device.findObject(selector)?.visibleBounds }.getOrNull()
                if (current == null || current.isEmpty) {
                    previous = null
                    stableFrames = 0
                } else if (current == previous) {
                    stableFrames++
                } else {
                    previous = android.graphics.Rect(current)
                    stableFrames = 0
                }
                stableFrames >= 3
            }
            val button = requireNotNull(device.findObject(selector))
            assertTrue("Identity action must be clickable: $description", button.isClickable)
            val clickBounds = button.visibleBounds
            assertEquals("Identity action moved after settling: $description", previous, clickBounds)
            assertTrue("Tap was not dispatched: $description",
                device.click(clickBounds.centerX(), clickBounds.centerY()))
            device.waitForIdle()
            val next = device.wait(Until.findObject(By.desc(expectedDescription)), 5_000)
            if (next == null) dumpUiState("identity action did not transition: $description -> $expectedDescription; clicked=$clickBounds")
            assertNotNull(next)
        }
        fun iconColor(description: String, expected: Int) {
            top()
            val selector = By.desc(description)
            show(selector)
            var previous: android.graphics.Rect? = null
            var stableFrames = 0
            await("commit identity icon layout settles: $description") {
                device.waitForIdle()
                val current = runCatching { device.findObject(selector)?.visibleBounds }.getOrNull()
                if (current == null || current.isEmpty) {
                    previous = null
                    stableFrames = 0
                } else if (current == previous) {
                    stableFrames++
                } else {
                    previous = android.graphics.Rect(current)
                    stableFrames = 0
                }
                stableFrames >= 2
            }
            var matches = 0
            for (attempt in 0 until 3) {
                device.waitForIdle()
                val bounds = device.findObject(selector)?.visibleBounds
                val bitmap = instrumentation.uiAutomation.takeScreenshot()
                if (bounds != null && bitmap != null) {
                    try {
                        matches = 0
                        for (y in bounds.top.coerceAtLeast(0) until bounds.bottom.coerceAtMost(bitmap.height)) {
                            for (x in bounds.left.coerceAtLeast(0) until bounds.right.coerceAtMost(bitmap.width)) {
                                val pixel = bitmap.getPixel(x, y)
                                if (kotlin.math.abs(Color.red(pixel) - Color.red(expected)) < 16 &&
                                    kotlin.math.abs(Color.green(pixel) - Color.green(expected)) < 16 &&
                                    kotlin.math.abs(Color.blue(pixel) - Color.blue(expected)) < 16) matches++
                            }
                        }
                    } finally { bitmap.recycle() }
                } else {
                    bitmap?.recycle()
                    matches = 0
                }
                if (matches > 6) break
                if (attempt < 2) SystemClock.sleep(100)
            }
            assertTrue("Expected $description to contain theme color $expected; matching pixels=$matches",
                matches > 6)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    box.dicts.app.ui.theme.DictTheme(darkTheme = dark.value) {
                        box.dicts.app.ui.screens.CloudScreen(state = vm.state.collectAsState().value, viewModel = vm,
                            onPickDirectory = {}, onExportPackage = {}, bottomPadding = 0.dp)
                    }
                }
            }
            tapAction(device, "上传", byText = true)
            assertFalse(device.hasObject(By.desc("提交身份名称")))
            iconColor("展开提交身份", Color.BLACK)
            clickIdentity("展开提交身份", "收起提交身份")
            iconColor("收起提交身份", Color.rgb(52, 130, 255))
            assertEquals(CommitIdentity.DEFAULT_NAME, editor("提交身份名称").text?.toString())
            assertEquals(CommitIdentity.DEFAULT_EMAIL, editor("提交身份邮箱").text?.toString())
            edit("提交身份名称", "Fixture Author"); edit("提交身份邮箱", "fixture@example.com")
            assertFalse(device.hasObject(By.text("保存上传配置")))
            assertFalse(device.hasObject(By.text("自动保存")))
            await("identity automatically saved from expanded form") {
                !vm.state.value.saving && runCatching {
                    saved().profile.commitIdentity() == CommitIdentity("Fixture Author", "fixture@example.com")
                }.getOrDefault(false)
            }
            clickIdentity("收起提交身份", "展开提交身份")
            assertTrue(device.wait(Until.gone(By.desc("提交身份名称")), 5_000))
            main { dark.value = true }; device.waitForIdle()
            iconColor("展开提交身份", Color.WHITE)
            clickIdentity("展开提交身份", "收起提交身份")
            iconColor("收起提交身份", Color.rgb(39, 122, 247))
            assertEquals("Fixture Author", editor("提交身份名称").text?.toString())
            assertEquals("fixture@example.com", editor("提交身份邮箱").text?.toString())
        }
    }

    @Test fun restoredInvalidUploadBlacklistStopsBeforeScanningOrNetworking() {
        CloudPreferences(context).save(CloudProfile(sourceTree = "content://invalid-test-provider/tree/source", uploadBlacklist = "["), token)
        val vm = model()
        main { vm.prepareUpload() }
        await("invalid persisted blacklist rejected") { !vm.state.value.busy && vm.state.value.error != null }
        assertTrue(vm.state.value.error.orEmpty().contains("第 1 行"))
        assertNull(vm.state.value.upload)
        assertEquals("[", saved().profile.uploadBlacklist)
    }

    @Test fun unreadableCredentialsArePreservedUntilExplicitReplacement() {
        CloudPreferences(context).save(CloudProfile(), token)
        val corrupted = JSONObject(file.readText()).put("token", "AA==").toString(); file.writeText(corrupted)
        val vm = model()
        assertFalse(vm.state.value.configurationReady); assertNotNull(vm.state.value.error)
        main { vm.flushConfigurationNow() }; assertEquals(corrupted, file.readText())
        main { vm.dismissError(); vm.updateToken("replacement-sample-token"); vm.flushConfigurationNow() }
        await("explicit replacement") { runCatching { saved().token == "replacement-sample-token" }.getOrDefault(false) }
        assertTrue(vm.state.value.configurationReady); assertNull(saved().error)
    }

    @Test fun invalidTokenInputBlocksOperationsAndCanRecover() {
        CloudPreferences(context).save(CloudProfile(), token); val vm = model()
        main { vm.updateToken("invalid token"); vm.prepareUpload() }
        assertFalse(vm.state.value.configurationReady); assertFalse(vm.state.value.busy)
        assertTrue(vm.state.value.error.orEmpty().contains("重新输入Token")); assertEquals(token, saved().token)
        main { vm.dismissError(); vm.updateToken("valid-replacement-token"); vm.flushConfigurationNow() }
        await("valid credential save") { runCatching { saved().token == "valid-replacement-token" }.getOrDefault(false) }
        assertTrue(vm.state.value.configurationReady)
    }

    @Test fun failedStorageRetainsCiphertextAndBlocksOperationUntilRetry() {
        CloudPreferences(context).save(CloudProfile(), token); val before = file.readText(); val vm = model()
        val blocker = File(context.noBackupFilesDir, "cloud-profile-v1.json.new"); assertTrue(blocker.mkdir())
        try {
            main { vm.updateToken("new-token-after-storage-failure"); vm.prepareUpload() }
            await("pre-operation save failure") { !vm.state.value.busy && vm.state.value.error != null }
            assertTrue(vm.state.value.saving); assertEquals(before, file.readText()); assertEquals(token, saved().token)
        } finally {
            // AtomicFile.failWrite may already remove the failed .new path.
            if (blocker.exists()) assertTrue(blocker.delete())
        }
        main { vm.dismissError(); vm.flushConfigurationNow() }
        await("retry latest configuration") { runCatching { saved().token == "new-token-after-storage-failure" }.getOrDefault(false) }
        assertFalse(vm.state.value.saving)
    }

    @Test fun clearingTokenAndEditingTasksCannotResurrectTheOldCredential() {
        CloudPreferences(context).save(CloudProfile(), token)
        val vm = model()
        main {
            vm.updateToken("")
            vm.addDownloadTasks("https://example.com/after-clear")
            owners.single().clear()
        }
        await("credential clear and task save") {
            !vm.state.value.saving && runCatching { saved().token.isEmpty() && saved().profile.downloadTasks.size == 1 }.getOrDefault(false)
        }
        assertFalse(JSONObject(file.readText()).has("token"))
        assertFalse(KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias("kirakira.cloud.token.v1"))
    }

    @Test fun immediateClearPersistsTaskEditsAndEmptyListAcrossReload() {
        CloudPreferences(context).save(CloudProfile(), "", "")
        val vm = model()
        main {
            assertTrue(vm.addDownloadTasks("https://example.com/a\nhttps://example.com/b\nhttps://example.com/a"))
            vm.updateDownloadTask(vm.state.value.profile.downloadTasks.first().copy(name = "最后编辑", fileName = "mine.yaml"))
            owners.single().clear()
        }
        await("last edit") { runCatching { saved().profile.downloadTasks.firstOrNull()?.name == "最后编辑" }.getOrDefault(false) }
        val next = model(); assertEquals(2, next.state.value.profile.downloadTasks.size)
        assertEquals("mine.yaml", next.state.value.profile.downloadTasks.first().fileName)
        assertEquals("https://example.com/b", next.state.value.profile.downloadTasks[1].url)
        main { next.state.value.profile.downloadTasks.toList().forEach { next.deleteDownloadTask(it.id) }; owners.last().clear() }
        await("empty task array") { runCatching { JSONObject(file.readText()).getJSONArray("downloadTasks").length() == 0 }.getOrDefault(false) }
        assertTrue(model().state.value.profile.downloadTasks.isEmpty())
    }

    @Test fun concurrentPreferenceReadersCannotDiscardInFlightSaves() {
        val profile = CloudProfile(downloadTasks = List(24) { index ->
            DownloadTask("concurrent-$index", "并发任务 $index", "https://example.com/$index?padding=" + "a".repeat(4096))
        })
        CloudPreferences(context).save(profile, token)
        val pool = Executors.newFixedThreadPool(3)
        val start = CountDownLatch(1)
        try {
            val writer = pool.submit {
                start.await()
                repeat(24) { index ->
                    CloudPreferences(context).save(profile.copy(repository = "owner/repo-$index"), token)
                    Thread.yield()
                }
            }
            val readers = List(2) { pool.submit {
                start.await()
                repeat(60) {
                    val value = saved()
                    assertNull(value.error); assertEquals(token, value.token)
                    assertEquals(24, value.profile.downloadTasks.size)
                    Thread.yield()
                }
            } }
            start.countDown()
            (readers + writer).forEach { it.get(30, TimeUnit.SECONDS) }
            assertEquals("owner/repo-23", saved().profile.repository)
            assertEquals(profile.downloadTasks, saved().profile.downloadTasks)
        } finally {
            start.countDown(); pool.shutdownNow()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        }
    }

    @Test fun failedAtomicPublicationKeepsLatestConfigurationPendingUntilRetry() {
        val vm = model()
        assertTrue(file.mkdir())
        val blocker = File(file, "blocker").apply { writeText("test-owned publication blocker") }
        try {
            main { vm.updateToken(token); vm.addDownloadTasks("https://example.com/after-rename-failure"); vm.prepareUpload() }
            await("publication failure") { !vm.state.value.busy && vm.state.value.error != null }
            assertTrue(vm.state.value.error.orEmpty().contains("自动保存"))
            assertTrue(vm.state.value.saving); assertTrue(blocker.isFile)
        } finally {
            assertTrue(blocker.delete()); assertTrue(file.delete())
        }
        main { vm.dismissError(); vm.flushConfigurationNow() }
        await("retry after publication failure") {
            !vm.state.value.saving && runCatching {
                saved().let { it.token == token && it.profile.downloadTasks.size == 2 &&
                    it.profile.downloadTasks.any { task -> task.url == "https://example.com/after-rename-failure" } }
            }.getOrDefault(false)
        }
    }

    @Test fun rapidTaskFieldEditsPreserveAllValuesWithoutRecomposition() {
        CloudPreferences(context).save(CloudProfile(), "", "")
        val vm = model()
        main {
            val id = requireNotNull(vm.addDownloadTask())
            // One main-thread turn: no Compose frame can refresh an old task capture.
            repeat(6) { index ->
                vm.updateDownloadTask(id) { it.copy(name = "连续编辑 $index") }
                vm.updateDownloadTask(id) { it.copy(url = "https://example.com/rapid-$index") }
                vm.updateDownloadTask(id) { it.copy(fileName = "rapid-$index.yaml") }
            }
            val task = vm.state.value.profile.downloadTasks.single()
            assertEquals("连续编辑 5", task.name)
            assertEquals("https://example.com/rapid-5", task.url)
            assertEquals("rapid-5.yaml", task.fileName)
            owners.single().clear()
        }
        await("all rapid edits persisted") {
            !vm.state.value.saving && runCatching {
                saved().profile.downloadTasks.single().let {
                    it.name == "连续编辑 5" && it.url == "https://example.com/rapid-5" && it.fileName == "rapid-5.yaml"
                }
            }.getOrDefault(false)
        }
        assertEquals(vm.state.value.profile.downloadTasks, model().state.value.profile.downloadTasks)
    }

    @Test fun tokenSlotsUseSeparateKeysAndClearingOneCannotRemoveOrResurrectTheOther() {
        val download = "sample-download-only-credential"
        CloudPreferences(context).save(CloudProfile(), token, download)
        assertEquals(token, saved().token); assertEquals(download, saved().downloadToken)
        assertFalse(file.readText().contains(token)); assertFalse(file.readText().contains(download))
        val vm = model()
        main { vm.updateToken(""); vm.addDownloadTask(); vm.flushConfigurationNow() }
        await("clear upload only") {
            !vm.state.value.saving && runCatching { saved().let { it.token.isEmpty() && it.downloadToken == download } }.getOrDefault(false)
        }
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            assertFalse(containsAlias("kirakira.cloud.token.v1"))
            assertTrue(containsAlias("kirakira.cloud.download.token.v1"))
        }
        assertEquals(download, model().downloadTokenInputValue())
        main { vm.updateToken("sample-new-upload"); vm.updateDownloadToken(""); vm.flushConfigurationNow() }
        await("clear download only") {
            !vm.state.value.saving && runCatching { saved().let { it.token == "sample-new-upload" && it.downloadToken.isEmpty() } }.getOrDefault(false)
        }
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            assertTrue(containsAlias("kirakira.cloud.token.v1"))
            assertFalse(containsAlias("kirakira.cloud.download.token.v1"))
        }
        assertEquals("sample-new-upload", model().tokenInputValue())
        assertEquals("", model().downloadTokenInputValue())
    }

    @Test fun legacySingleEncryptedCredentialIsKeptForUploadAndNeverCopiedToDownload() {
        CloudPreferences(context).save(CloudProfile(), token) // Provision the original upload alias.
        val alias = "kirakira.cloud.token.v1"
        val key = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(alias, null) as javax.crypto.SecretKey
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(javax.crypto.Cipher.ENCRYPT_MODE, key)
            updateAAD(alias.toByteArray(Charsets.UTF_8))
        }
        // Exact original single-slot format, not a new-format round trip masquerading as migration.
        val legacy = JSONObject().put("repository", "owner/legacy")
            .put("iv", android.util.Base64.encodeToString(cipher.iv, android.util.Base64.NO_WRAP))
            .put("token", android.util.Base64.encodeToString(cipher.doFinal(token.toByteArray(Charsets.UTF_8)), android.util.Base64.NO_WRAP))
        file.writeText(legacy.toString())
        val vm = model()
        assertEquals(token, vm.tokenInputValue()); assertEquals("", vm.downloadTokenInputValue())
        assertEquals("", vm.state.value.profile.uploadBlacklist)
        assertEquals(CommitIdentity.DEFAULT_NAME, vm.state.value.profile.commitName)
        assertEquals(CommitIdentity.DEFAULT_EMAIL, vm.state.value.profile.commitEmail)
        assertTrue(vm.state.value.tokenSaved); assertFalse(vm.state.value.downloadTokenSaved)
        main { vm.updateDownloadToken("sample-new-download"); vm.flushConfigurationNow() }
        await("legacy upload plus explicit download") {
            !vm.state.value.saving && runCatching { saved().let {
                it.token == token && it.downloadToken == "sample-new-download" && it.profile.repository == "owner/legacy"
            } }.getOrDefault(false)
        }
        assertFalse(file.readText().contains(token)); assertFalse(file.readText().contains("sample-new-download"))
        assertEquals(CommitIdentity.DEFAULT_NAME, JSONObject(file.readText()).getString("commitName"))
        assertEquals(CommitIdentity.DEFAULT_EMAIL, JSONObject(file.readText()).getString("commitEmail"))
    }

    @Test fun unreadableDownloadCredentialIsPreservedWhileUploadAndProfileCanStillSave() {
        CloudPreferences(context).save(CloudProfile(), token, "sample-download-before-key-loss")
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("kirakira.cloud.download.token.v1") }
        val vm = model()
        assertTrue(vm.state.value.configurationReady)
        assertFalse(vm.state.value.downloadConfigurationReady)
        assertNotNull(saved().downloadError); assertEquals(token, saved().token)
        main {
            vm.dismissError(); vm.updateToken("sample-upload-after-download-key-loss")
            vm.addDownloadTask(); vm.flushConfigurationNow()
        }
        await("upload and profile save without discarding unreadable download") {
            !vm.state.value.saving && runCatching { saved().let {
                it.token == "sample-upload-after-download-key-loss" && it.downloadError != null && it.profile.downloadTasks.size == 1
            } }.getOrDefault(false)
        }
        assertFalse(vm.state.value.downloadConfigurationReady)
        main { vm.updateDownloadToken("sample-explicit-download-replacement"); vm.flushConfigurationNow() }
        await("explicit download credential replacement") {
            !vm.state.value.saving && runCatching { saved().let {
                it.downloadToken == "sample-explicit-download-replacement" && it.downloadError == null && it.token == "sample-upload-after-download-key-loss"
            } }.getOrDefault(false)
        }
        assertTrue(vm.state.value.downloadConfigurationReady)
    }

    @Test fun unreadableUploadCredentialDoesNotBlockOrGetReplacedByDownloadEdits() {
        val download = "sample-independent-readable-download"
        CloudPreferences(context).save(CloudProfile(), token, download)
        val before = JSONObject(file.readText())
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("kirakira.cloud.token.v1") }
        val vm = model()
        assertFalse(vm.state.value.configurationReady)
        assertTrue(vm.state.value.downloadConfigurationReady)
        assertEquals(download, vm.downloadTokenInputValue()); assertNotNull(saved().error)
        main {
            vm.dismissError(); vm.updateDownloadToken("sample-download-after-upload-key-loss")
            vm.addDownloadTask(); vm.flushConfigurationNow()
        }
        await("download and profile save preserve unreadable upload") {
            !vm.state.value.saving && runCatching { saved().let {
                it.downloadToken == "sample-download-after-upload-key-loss" && it.error != null && it.profile.downloadTasks.size == 1
            } }.getOrDefault(false)
        }
        val after = JSONObject(file.readText())
        assertEquals(before.getString("token"), after.getString("token"))
        assertEquals(before.getString("iv"), after.getString("iv"))
        main { vm.updateToken(""); vm.flushConfigurationNow() }
        await("explicit upload clear keeps download") {
            !vm.state.value.saving && runCatching { saved().let {
                it.token.isEmpty() && it.error == null && it.downloadToken == "sample-download-after-upload-key-loss"
            } }.getOrDefault(false)
        }
        assertTrue(vm.state.value.configurationReady); assertTrue(vm.state.value.downloadConfigurationReady)
    }

    /** Match DictApp's outer Miuix host, including sibling CloudScreen overlays. */
    @Composable
    private fun CloudFixtureHost(darkTheme: Boolean = false, content: @Composable () -> Unit) {
        box.dicts.app.ui.theme.DictTheme(darkTheme = darkTheme) {
            top.yukonga.miuix.kmp.basic.Scaffold { _ -> content() }
        }
    }

    // Compose can expose a generated description/Text node underneath the real
    // action. Inspect/act on the nearest host, never skip a disabled host or use
    // its child's glyph bounds as the button bounds.
    private fun actionNode(label: String, byText: Boolean = false): AccessibilityNodeInfo {
        var result: AccessibilityNodeInfo? = null
        await("action node: $label") {
            val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
            instrumentation.uiAutomation.rootInActiveWindow?.let(queue::addLast)
            var target: AccessibilityNodeInfo? = null
            while (queue.isNotEmpty() && target == null) {
                val node = queue.removeFirst()
                val matches = if (byText) node.text?.toString() == label else node.contentDescription?.toString() == label
                if (matches && node.isVisibleToUser) target = node
                else for (index in 0 until node.childCount) node.getChild(index)?.let(queue::addLast)
            }
            result = target?.let { node -> generateSequence(node) { it.parent }.firstOrNull {
                it.isClickable || it.actionList.any { action -> action.id == AccessibilityNodeInfo.ACTION_CLICK }
            } }
            result != null
        }
        return requireNotNull(result)
    }

    private fun tapAction(device: UiDevice, label: String, byText: Boolean = false): android.graphics.Rect {
        val node = actionNode(label, byText)
        assertTrue("Action must be enabled: $label", node.isEnabled)
        assertTrue("Action host must be clickable: $label", node.isClickable)
        val bounds = android.graphics.Rect().also(node::getBoundsInScreen)
        assertTrue("Action host must be visible: $label ($bounds)", !bounds.isEmpty)
        // One physical tap on the actual action host, not on a Text/glyph child.
        // A failed postcondition must never replay the side-effecting action.
        assertTrue("Tap was not dispatched: $label", device.click(bounds.centerX(), bounds.centerY()))
        device.waitForIdle()
        return bounds
    }

    private fun actionBounds(label: String): android.graphics.Rect = android.graphics.Rect().also {
        actionNode(label).getBoundsInScreen(it)
    }

    // CI already retains per-test logcat. Record nodes while the fixture is still
    // visible; never include editable/password values or credential contents.
    private fun dumpUiState(label: String) {
        android.util.Log.i("CloudUiTest", "UI snapshot: $label")
        val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
        instrumentation.uiAutomation.rootInActiveWindow?.let(queue::addLast)
        var count = 0
        while (queue.isNotEmpty() && count++ < 250) {
            val node = queue.removeFirst()
            val bounds = android.graphics.Rect().also(node::getBoundsInScreen)
            val text = if (node.isEditable || node.isPassword) "<redacted>" else node.text?.toString().orEmpty().take(120)
            android.util.Log.i("CloudUiTest", "node class=${node.className} text=$text desc=${node.contentDescription} enabled=${node.isEnabled} clickable=${node.isClickable} visible=${node.isVisibleToUser} bounds=$bounds")
            for (index in 0 until node.childCount) node.getChild(index)?.let(queue::addLast)
        }
    }

    private fun captureScreen(device: UiDevice, name: String) {
        require(name.matches(Regex("cloud-[a-z-]+\\.png")))
        val path = "/data/local/tmp/$name"
        device.executeShellCommand("screencap -p $path")
        val size = device.executeShellCommand("stat -c %s $path").trim().toLongOrNull() ?: 0L
        assertTrue("Missing screenshot $name", size > 0)
    }

    @Test fun taskUiSupportsInlineEditingSelectionDeletionAndIndependentMaskedTokens() {
        CloudPreferences(context).save(CloudProfile(), "", "")
        val networkRequests = AtomicInteger()
        val device = UiDevice.getInstance(instrumentation)
        device.wakeUp(); device.executeShellCommand("wm dismiss-keyguard"); device.pressHome(); device.waitForIdle()
        fun top() {
            repeat(3) {
                device.swipe(device.displayWidth / 2, device.displayHeight * 3 / 10,
                    device.displayWidth / 2, device.displayHeight * 8 / 10, 20)
                device.waitForIdle()
            }
        }
        fun show(selector: androidx.test.uiautomator.BySelector): androidx.test.uiautomator.UiObject2 {
            device.wait(Until.findObject(selector), 1_000)?.let { return it }
            top()
            repeat(8) {
                device.findObject(selector)?.let { return it }
                device.swipe(device.displayWidth / 2, device.displayHeight * 8 / 10,
                    device.displayWidth / 2, device.displayHeight * 3 / 10, 20)
                device.waitForIdle()
            }
            captureScreen(device, "cloud-failure.png")
            throw AssertionError("UI target missing: $selector")
        }
        fun click(selector: androidx.test.uiautomator.BySelector) {
            var stale: Throwable? = null
            repeat(5) {
                try {
                    show(selector).click()
                    device.waitForIdle()
                    return
                } catch (error: androidx.test.uiautomator.StaleObjectException) {
                    // UiObject2 rejects a detached node before dispatching the click.
                    // Reacquire after the page transition; do not retry a completed click.
                    stale = error
                    device.waitForIdle()
                }
            }
            dumpUiState("stale target: $selector")
            throw AssertionError("UI target kept changing: $selector", stale)
        }
        fun click(text: String) { click(By.text(text)) }
        fun nodes(node: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> = sequence {
            yield(node)
            for (index in 0 until node.childCount) node.getChild(index)?.let { yieldAll(nodes(it)) }
        }
        fun editor(description: String): AccessibilityNodeInfo {
            show(By.desc(description))
            val root = requireNotNull(instrumentation.uiAutomation.rootInActiveWindow)
            val label = requireNotNull(nodes(root).firstOrNull { it.contentDescription?.toString() == description }) {
                "Field label missing: $description"
            }
            // A description can be a child of Compose's editable action node, not the input itself.
            return requireNotNull(generateSequence(label) { it.parent }.firstOrNull { it.isEditable }
                ?: nodes(label).firstOrNull { it.isEditable }) { "Editable field missing: $description" }
        }
        fun fieldText(description: String): String = editor(description).text?.toString().orEmpty()
        fun field(description: String, value: String) {
            // Never log input values, including the sample credentials used by this fixture.
            android.util.Log.i("CloudUiTest", "Locate editable action: $description")
            val target = editor(description)
            android.util.Log.i("CloudUiTest", "Set text: $description; editable=${target.isEditable}; enabled=${target.isEnabled}; password=${target.isPassword}; actions=${target.actionList.map { it.id }}")
            val arguments = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
            val accepted = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
            android.util.Log.i("CloudUiTest", "Text action returned: $description; accepted=$accepted")
            assertTrue("Field must accept text: $description", accepted)
            device.waitForIdle()
            android.util.Log.i("CloudUiTest", "Input idle: $description")
        }
        fun toggleTask(id: String) { show(By.desc("选择任务:$id")).click(); device.waitForIdle() }
        fun assertButtonDisabled(description: String) {
            val button = show(By.desc(description))
            assertFalse("Button must be disabled: $description", button.isEnabled)
            assertFalse("Disabled icon must not receive clicks: $description", button.isClickable)
        }
        fun assertMaskedToken(description: String, expected: String) {
            var actual = ""
            await("masked field rendered: $description") {
                actual = runCatching { fieldText(description) }.getOrDefault("")
                actual.isNotEmpty()
            }
            if (actual.isEmpty()) dumpUiState("masked field empty: $description")
            assertTrue("Saved token must populate a nonempty masked field", actual.isNotEmpty())
            assertNotEquals(expected, actual)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                scenario.onActivity {
                    val vm = ViewModelProvider(it.application as DictApplication)[CloudViewModel::class.java]
                    vm.downloadConnectionFactory = {
                        networkRequests.incrementAndGet()
                        throw AssertionError("No download request may start before directory selection")
                    }
                    models += vm
                    ViewModelProvider(it.application as DictApplication)[MainViewModel::class.java].setThemeMode(ThemeMode.LIGHT)
                }
                click("云端")
                assertNotNull(device.wait(Until.findObject(By.text("下载任务")), 10_000))
                assertFalse(device.hasObject(By.text("连接"))); assertFalse(device.hasObject(By.text("批量添加")))
                assertFalse(device.hasObject(By.text("操作状态"))); assertFalse(device.hasObject(By.text("恢复与范围")))
                assertFalse(device.hasObject(By.text("解压路径")))
                assertNotNull(show(By.text("GitHub Token")))
                assertFalse(device.hasObject(By.text("下载 GitHub Token")))
                assertFalse(device.hasObject(By.text("Token")))
                val folder = show(By.desc("选择解压路径")).visibleBounds
                assertTrue(folder.centerX() > device.displayWidth * 3 / 4)
                assertTrue(folder.top < device.displayHeight / 4)
                show(By.desc("选择解压路径")).click(); device.waitForIdle()
                assertNotNull(show(By.text("尚未选择文件夹")))
                assertNotNull(show(By.text("选择文件夹")))
                show(By.text("取消")).click(); device.waitForIdle()
                val tokenTitleLeft = show(By.text("GitHub Token")).visibleBounds.left
                assertEquals(tokenTitleLeft, show(By.text("下载任务")).visibleBounds.left)
                assertButtonDisabled("批量下载（0）")
                click("下载任务")
                assertFalse(device.hasObject(By.text("编辑下载任务")))
                field("任务名称", "界面持久化任务")
                field("任务下载链接", "https://github.com/rinrin-saya/kirakira/releases/download/core-latest/core-dicts.zip")
                assertFalse(device.hasObject(By.desc("任务保存文件名")))
                assertFalse(device.hasObject(By.text("保存文件名（可留空）")))
                assertFalse(device.hasObject(By.text("自动保存")))
                assertFalse(device.hasObject(By.text("收起")))
                await("all inline fields saved") {
                    runCatching { saved().profile.downloadTasks.single().let {
                        it.name == "界面持久化任务" && it.url == "https://github.com/rinrin-saya/kirakira/releases/download/core-latest/core-dicts.zip" && it.fileName.isEmpty()
                    } }.getOrDefault(false)
                }
                val first = saved().profile.downloadTasks.single().id
                captureScreen(device, "cloud-editor.png")
                // A precomposed, hidden cloud page must not consume the active settings page Back.
                scenario.onActivity {
                    it.currentFocus?.clearFocus()
                    it.window.insetsController?.hide(android.view.WindowInsets.Type.ime())
                    ViewModelProvider(it.application as DictApplication)[MainViewModel::class.java].selectTab(4)
                }
                device.waitForIdle()
                device.pressBack()
                await("active page receives Back") {
                    var tab = -1
                    scenario.onActivity { tab = ViewModelProvider(it.application as DictApplication)[MainViewModel::class.java].state.value.selectedTab }
                    tab == 0
                }
                scenario.onActivity { ViewModelProvider(it.application as DictApplication)[MainViewModel::class.java].selectTab(3) }
                device.waitForIdle()
                click(By.desc("收起任务:$first"))
                assertTrue(device.wait(Until.gone(By.desc("任务名称")), 5_000))
                click(By.desc("展开任务:$first"))
                assertEquals("界面持久化任务", fieldText("任务名称"))
                click(By.desc("收起任务:$first"))
                show(By.desc("下载任务:$first")); show(By.desc("删除任务:$first"))
                await("download/delete action hosts share one settled row") {
                    actionBounds("下载任务:$first").centerY() == actionBounds("删除任务:$first").centerY()
                }
                val downloadIcon = actionBounds("下载任务:$first")
                val deleteIcon = actionBounds("删除任务:$first")
                assertTrue(downloadIcon.centerX() < deleteIcon.centerX())
                assertEquals(downloadIcon.centerY(), deleteIcon.centerY())
                val taskDownload = show(By.desc("下载任务:$first"))
                assertTrue(taskDownload.isEnabled); assertTrue(taskDownload.isClickable)
                assertEquals(setOf(first), models.single().state.value.selectedDownloadIds)
                taskDownload.click(); device.waitForIdle()
                assertNotNull(show(By.text("尚未选择文件夹")))
                show(By.text("取消")).click(); device.waitForIdle()
                assertEquals(0, networkRequests.get())
                show(By.desc("新增任务")).click()
                field("任务名称", "第二任务")
                field("任务下载链接", "https://example.com/second.yaml")
                await("second task saved") {
                    runCatching { saved().profile.downloadTasks.size == 2 && saved().profile.downloadTasks.last().url.endsWith("second.yaml") }.getOrDefault(false)
                }
                val second = saved().profile.downloadTasks.last().id
                show(By.desc("收起任务:$second")).click()
                assertNotNull(show(By.desc("批量下载（2）")))
                assertFalse(device.hasObject(By.text("全选")))
                assertFalse(device.hasObject(By.text("取消全选")))
                await("new tasks selected by default") { models.single().state.value.selectedDownloadIds == setOf(first, second) }
                val batchDownload = show(By.desc("批量下载（2）"))
                assertTrue(batchDownload.isEnabled); assertTrue(batchDownload.isClickable)
                batchDownload.click(); device.waitForIdle()
                assertNotNull(show(By.text("尚未选择文件夹")))
                show(By.text("取消")).click(); device.waitForIdle()
                assertEquals(0, networkRequests.get())
                toggleTask(first); toggleTask(second)
                await("all deselected using checkboxes") { models.single().state.value.selectedDownloadIds.isEmpty() }
                toggleTask(first)
                await("single checkbox selected") { models.single().state.value.selectedDownloadIds == setOf(first) }
                show(By.desc("删除任务:$second")).click(); click("删除")
                await("single deletion persisted") { runCatching { saved().profile.downloadTasks.size == 1 }.getOrDefault(false) }
                assertTrue(device.wait(Until.gone(By.text("删除任务")), 5_000))
                assertEquals(setOf(first), models.single().state.value.selectedDownloadIds)
                top(); captureScreen(device, "cloud-downloads.png")
                field("下载 Token输入", token)
                await("independent encrypted download token save") {
                    !models.single().state.value.saving && runCatching {
                        saved().let { it.downloadToken == token && it.token.isEmpty() }
                    }.getOrDefault(false)
                }
                assertMaskedToken("下载 Token输入", token)
                assertFalse(file.readText().contains(token))
                click("上传")
                assertNotNull(show(By.text("Sync")))
                assertNotNull(show(By.text("GitHub Token")))
                assertFalse(device.hasObject(By.text("上传 GitHub Token")))
                assertFalse(device.hasObject(By.text("Token")))
                assertFalse(device.hasObject(By.text("请在上方填写有写权限的 Token")))
                assertFalse(device.hasObject(By.text("选择本地文件夹")))
                val folderIcon = show(By.desc("选择本地文件夹"))
                assertTrue(folderIcon.visibleBounds.centerX() > device.displayWidth * 3 / 4)
                assertTrue(folderIcon.visibleBounds.top < device.displayHeight / 4)
                assertNotNull(show(By.desc("上传黑名单")))
                assertNotNull(show(By.text("仓库（owner/repo）")))
                assertEquals("Download token must never populate upload", "", fieldText("上传 Token输入"))
                val replacement = "sample-independent-upload-token"
                field("上传 Token输入", replacement)
                await("independent encrypted upload token save") {
                    !models.single().state.value.saving && runCatching {
                        saved().let { it.token == replacement && it.downloadToken == token }
                    }.getOrDefault(false)
                }
                assertMaskedToken("上传 Token输入", replacement)
                click("下载")
                assertEquals(token, models.single().downloadTokenInputValue())
                assertEquals(replacement, models.single().tokenInputValue())
                assertMaskedToken("下载 Token输入", token)
                field("下载 Token输入", "")
                await("clearing download does not clear upload") {
                    !models.single().state.value.saving && runCatching {
                        saved().let { it.downloadToken.isEmpty() && it.token == replacement }
                    }.getOrDefault(false)
                }
                click("上传")
                assertMaskedToken("上传 Token输入", replacement)
                field("上传 Token输入", "")
                await("upload clear") { !models.single().state.value.saving && saved().token.isEmpty() }
                click("下载")
                field("下载 Token输入", token)
                await("download credential restored only in download") {
                    !models.single().state.value.saving && runCatching {
                        saved().let { it.downloadToken == token && it.token.isEmpty() }
                    }.getOrDefault(false)
                }
                click("上传")
                assertEquals("", fieldText("上传 Token输入"))
                field("上传 Token输入", replacement)
                await("two credentials persisted before recreation") {
                    !models.single().state.value.saving && runCatching {
                        saved().let { it.downloadToken == token && it.token == replacement }
                    }.getOrDefault(false)
                }
                scenario.onActivity { ViewModelProvider(it.application as DictApplication)[MainViewModel::class.java].setThemeMode(ThemeMode.DARK) }
                device.waitForIdle()
                await("actual dark upload rendering") {
                    instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
                        try { Color.luminance(bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)) < 0.2f }
                        finally { bitmap.recycle() }
                    } ?: false
                }
                top(); captureScreen(device, "cloud-upload-dark.png")
                scenario.recreate()
                assertNotNull(device.wait(Until.findObject(By.text("仓库（owner/repo）")), 5_000))
                assertFalse(device.hasObject(By.text("解压路径"))); assertFalse(device.hasObject(By.text("连接")))
                assertMaskedToken("上传 Token输入", replacement)
                click("下载")
                assertMaskedToken("下载 Token输入", token)
                assertEquals(token, saved().downloadToken)
                assertEquals(1, saved().profile.downloadTasks.size)
                assertEquals("界面持久化任务", saved().profile.downloadTasks.first().name)
                assertEquals(replacement, saved().token)
            } catch (error: Throwable) {
                runCatching { captureScreen(device, "cloud-failure.png") }; throw error
            }
        }
    }

    /** Deterministic render fixture only; byte transfer itself is tested by protocol regressions. */
    @Test fun progressCardKeepsCompletionStatusAndKnownByteTotals() {
        val task = DownloadTask("progress-fixture", "下载进度示例", "https://example.com/progress.zip")
        CloudPreferences(context).save(CloudProfile(downloadTasks = listOf(task)), "")
        val vm = model()
        val fixture = androidx.compose.runtime.mutableStateOf(vm.state.value.copy(busy = true, cancellable = false,
            downloadProgress = mapOf(task.id to DownloadTaskProgress(phase = DownloadPhase.DOWNLOADING,
                downloadedBytes = 1_572_864, totalBytes = 4_194_304))))
        val device = UiDevice.getInstance(instrumentation)
        device.wakeUp(); device.executeShellCommand("wm dismiss-keyguard"); device.pressHome(); device.waitForIdle()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    // This card has no sibling popup; retain the original local host/layout
                    // so the strict progress-row geometry checks use the production page bounds.
                    box.dicts.app.ui.theme.DictTheme(darkTheme = false) {
                        box.dicts.app.ui.screens.CloudScreen(state = fixture.value, viewModel = vm,
                            onPickDirectory = {}, onExportPackage = {}, bottomPadding = 0.dp)
                    }
                }
            }
            try {
                assertNotNull(device.wait(Until.findObject(By.text("下载任务")), 10_000))
                repeat(3) {
                    if (!device.hasObject(By.text("1.50 MiB / 4.00 MiB"))) {
                        device.swipe(device.displayWidth / 2, device.displayHeight * 8 / 10,
                            device.displayWidth / 2, device.displayHeight * 3 / 10, 20)
                        device.waitForIdle()
                    }
                }
                assertNotNull(device.wait(Until.findObject(By.text("1.50 MiB / 4.00 MiB")), 5_000))
                assertNotNull(device.findObject(By.desc("下载进度:${task.id}")))
                fun assertStage(label: String, bytes: String) {
                    device.waitForIdle()
                    val size = requireNotNull(device.wait(Until.findObject(By.text(bytes)), 10_000)) {
                        "Missing byte total: $bytes"
                    }.visibleBounds
                    val phase = requireNotNull(device.wait(Until.findObject(By.text(label)), 10_000)) {
                        "Missing progress stage: $label"
                    }.visibleBounds
                    assertTrue("Phase must be right of the byte count", size.right <= phase.left)
                    assertTrue("Phase must share the byte-count row", kotlin.math.abs(size.centerY() - phase.centerY()) <= 1)
                }
                assertStage("下载中", "1.50 MiB / 4.00 MiB")
                val transferred = fixture.value.downloadProgress.getValue(task.id)
                for ((phase, label) in listOf(DownloadPhase.RESOLVING to "解析中",
                    DownloadPhase.EXTRACTING to "解压中", DownloadPhase.WRITING to "写入中")) {
                    main { fixture.value = fixture.value.copy(downloadProgress = mapOf(task.id to transferred.copy(phase = phase))) }
                    assertStage(label, "1.50 MiB / 4.00 MiB")
                    assertFalse(device.hasObject(By.text("下载完成")))
                }
                captureScreen(device, "cloud-progress.png")
                main { fixture.value = fixture.value.copy(downloadProgress = mapOf(task.id to DownloadTaskProgress(
                    phase = DownloadPhase.DOWNLOADING, downloadedBytes = 2_097_152, totalBytes = null))) }
                assertNotNull(device.wait(Until.findObject(By.text("2.00 MiB / 总大小未知")), 5_000))
                assertStage("下载中", "2.00 MiB / 总大小未知")
                val summary = "已验证写入 1 项 · 保护跳过 0 项；未保留备份"
                main { fixture.value = fixture.value.copy(busy = false, packagePaths = listOf("result.yaml"),
                    downloadProgress = mapOf(task.id to DownloadTaskProgress(phase = DownloadPhase.COMPLETE,
                        downloadedBytes = 4_194_304, totalBytes = 4_194_304, message = "",
                        completedPaths = listOf("result.yaml")))) }
                assertNotNull(device.wait(Until.findObject(By.text("下载完成")), 5_000))
                assertNotNull(device.wait(Until.findObject(By.text("4.00 MiB / 4.00 MiB")), 5_000))
                assertStage("下载完成", "4.00 MiB / 4.00 MiB")
                assertNotNull(device.wait(Until.findObject(By.desc("下载进度:${task.id}")), 5_000))
                assertFalse(device.hasObject(By.text("已完成")))
                assertFalse(device.hasObject(By.text("2.00 MiB / 总大小未知")))
                assertFalse(device.hasObject(By.text(summary)))
                val completed = fixture.value
                main { fixture.value = completed.copy(downloadProgress = mapOf(task.id to DownloadTaskProgress(
                    phase = DownloadPhase.COMPLETE, downloadedBytes = 0, totalBytes = 0))) }
                assertStage("下载完成", "0 B / 0 B")
                main { fixture.value = completed }; device.waitForIdle()
                device.findObject(By.desc("展开任务:${task.id}")).click(); device.waitForIdle()
                repeat(3) {
                    device.swipe(device.displayWidth / 2, device.displayHeight * 8 / 10,
                        device.displayWidth / 2, device.displayHeight * 3 / 10, 20)
                    device.waitForIdle()
                }
                assertFalse(device.hasObject(By.text("已验证写入（1）")))
                assertFalse(device.hasObject(By.text("本次下载文件（1）")))
                assertFalse(device.hasObject(By.text("导出ZIP")))
                for (phase in listOf(DownloadPhase.FAILED, DownloadPhase.CANCELLED)) {
                    main { fixture.value = fixture.value.copy(downloadProgress = mapOf(task.id to DownloadTaskProgress(
                        phase = phase, targetTree = "content://sample-test-documents/tree/fixture",
                        message = "请核对结果；未自动重试或回滚", completedPaths = listOf("result.yaml"),
                        possiblyIncompletePaths = listOf("partial.yaml")))) }
                    repeat(5) {
                        if (!device.hasObject(By.text("可能未完整写入（1）"))) {
                            device.swipe(device.displayWidth / 2, device.displayHeight * 8 / 10,
                                device.displayWidth / 2, device.displayHeight * 3 / 10, 20)
                            device.waitForIdle()
                        }
                    }
                    assertNotNull(device.wait(Until.findObject(By.text("可能未完整写入（1）")), 5_000))
                    assertNotNull(device.findObject(By.text("已验证写入（1）")))
                    assertNotNull(device.findObject(By.text("partial.yaml")))
                    assertFalse(device.hasObject(By.textStartsWith("写入目录：")))
                }
            } catch (error: Throwable) {
                runCatching { captureScreen(device, "cloud-failure.png") }; throw error
            }
        }
    }

    @Test fun checkboxSelectionSurvivesImmediateCloseAndANewViewModel() {
        CloudPreferences(context).save(CloudProfile(), "", "")
        val vm = model()
        var selected = emptySet<String>()
        main {
            assertTrue(vm.addDownloadTasks("https://example.com/selected-a.yaml\nhttps://example.com/selected-b.yaml"))
            val tasks = vm.state.value.profile.downloadTasks
            vm.toggleDownloadTaskSelection(tasks.first().id)
            selected = setOf(tasks.last().id)
            vm.moveDownloadTask(tasks.last().id, 0)
            owners.single().clear()
        }
        await("selection final drain") { !vm.state.value.saving && saved().profile.selectedDownloadIds == selected }
        val next = model()
        assertEquals(selected, next.state.value.selectedDownloadIds)
        assertEquals(selected.single(), next.state.value.profile.downloadTasks.first().id)
        main { next.setAllDownloadsSelected(false); owners.last().clear() }
        await("explicit deselection survives close") { !next.state.value.saving && saved().profile.selectedDownloadIds.isEmpty() }
        val third = model()
        assertTrue(third.state.value.selectedDownloadIds.isEmpty())
        main {
            third.setAllDownloadsSelected(true)
            third.state.value.profile.downloadTasks.toList().forEach { third.deleteDownloadTask(it.id) }
            owners.last().clear()
        }
        await("deleting tasks removes saved selections") { !third.state.value.saving && saved().profile.downloadTasks.isEmpty() && saved().profile.selectedDownloadIds.isEmpty() }
        assertTrue(model().state.value.selectedDownloadIds.isEmpty())
    }

    @Test fun foregroundProgressChangesStagesAndClearsOnClose() {
        val app = context.applicationContext as DictApplication
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
        val manager = requireNotNull(context.getSystemService(android.app.NotificationManager::class.java))
        fun current() = manager.activeNotifications.firstOrNull { it.id == 1001 }?.notification
        var lease: box.dicts.app.data.ProgressLease? = null
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity {
                    lease = app.backgroundTasks.begin("词库处理") {}
                    lease?.update(box.dicts.app.data.WorkProgress("处理中", 42))
                }
                await("foreground progress") {
                    val notification = current() ?: return@await false
                    notification.extras.getInt(android.app.Notification.EXTRA_PROGRESS_MAX) == 100 &&
                        notification.extras.getInt(android.app.Notification.EXTRA_PROGRESS) == 42
                }
                val active = requireNotNull(current())
                assertTrue(active.flags and android.app.Notification.FLAG_ONGOING_EVENT != 0)
                assertNotNull(active.contentIntent)
                if (android.os.Build.VERSION.SDK_INT < 36 ||
                    !androidx.core.app.NotificationManagerCompat.from(context).canPostPromotedNotifications()) {
                    assertFalse(androidx.core.app.NotificationCompat.isRequestPromotedOngoing(active))
                }
                requireNotNull(lease).update(box.dicts.app.data.WorkProgress("保存中"))
                await("saving has no percentage") {
                    val extras = current()?.extras ?: return@await false
                    extras.getBoolean(android.app.Notification.EXTRA_PROGRESS_INDETERMINATE) &&
                        extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString() == "保存中"
                }
                main { lease?.close() }
                await("foreground notification removed") { current() == null }
            }
        } finally { main { lease?.close() } }
    }

    @Test fun activeForegroundLeaseRetainsModelsAcrossActivityFinish() {
        val app = context.applicationContext as DictApplication
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        var lease: java.io.Closeable? = null
        var original: CloudViewModel? = null
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity {
                    original = ViewModelProvider(app)[CloudViewModel::class.java]
                    models += requireNotNull(original)
                    lease = app.backgroundTasks.begin("后台生命周期回归") { }
                }
            }
            assertTrue(app.backgroundTasks.running.value)
            await("foreground service remains after Activity finish") {
                val manager = requireNotNull(context.getSystemService(android.app.ActivityManager::class.java))
                @Suppress("DEPRECATION")
                val running = manager.getRunningServices(20)
                running.any { it.service.className == "box.dicts.app.data.ForegroundTaskService" && it.foreground }
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity {
                    assertSame(original, ViewModelProvider(app)[CloudViewModel::class.java])
                    lease?.close()
                    lease = null
                }
            }
            assertFalse(app.backgroundTasks.running.value)
        } finally { main { lease?.close() } }
    }

    @Test fun newTasksAreSelectedWithoutReselectingExistingOrDuplicateDefinitions() {
        CloudPreferences(context).save(CloudProfile(), "", "")
        val vm = model()
        main {
            val first = requireNotNull(vm.addDownloadTask())
            assertEquals(setOf(first), vm.state.value.selectedDownloadIds)
            vm.toggleDownloadTaskSelection(first)
            assertTrue(vm.addDownloadTasks("https://example.com/a.yaml\nhttps://example.com/b.yaml"))
            val additions = vm.state.value.profile.downloadTasks.filter { it.id != first }
            assertEquals(additions.map { it.id }.toSet(), vm.state.value.selectedDownloadIds)
            vm.toggleDownloadTaskSelection(additions.first().id)
            val selected = vm.state.value.selectedDownloadIds
            assertTrue(vm.addDownloadTasks("https://example.com/a.yaml"))
            assertEquals(selected, vm.state.value.selectedDownloadIds)
            assertTrue(vm.addDownloadTasks("https://example.com/a.yaml\nhttps://example.com/c.yaml"))
            val newest = vm.state.value.profile.downloadTasks.last().id
            assertEquals(setOf(additions.last().id, newest), vm.state.value.selectedDownloadIds)
            val before = vm.state.value.selectedDownloadIds
            assertFalse(vm.addDownloadTasks("http://example.com/invalid"))
            assertEquals(before, vm.state.value.selectedDownloadIds)
            vm.dismissError()
            vm.deleteDownloadTask(newest)
            assertEquals(setOf(additions.last().id), vm.state.value.selectedDownloadIds)
        }
    }

    /** Render fixture plus a local Job: verifies cancellation wiring without any network or provider. */
    @Test fun syncHeaderShowsTransferCountsAndPreflightProgressAndKeepsIndependentActions() {
        val vm = model()
        val fixture = androidx.compose.runtime.mutableStateOf(vm.state.value.copy(busy = false, uploading = false,
            uploadedFiles = 0, uploadTotalFiles = 0, progress = ""))
        val device = UiDevice.getInstance(instrumentation)
        device.wakeUp(); device.executeShellCommand("wm dismiss-keyguard"); device.pressHome(); device.waitForIdle()
        fun cancellationJob(): kotlinx.coroutines.Job {
            val job = kotlinx.coroutines.Job()
            main { CloudViewModel::class.java.getDeclaredField("job").apply { isAccessible = true }.set(vm, job) }
            return job
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CloudFixtureHost {
                        box.dicts.app.ui.screens.CloudScreen(state = fixture.value, viewModel = vm,
                            onPickDirectory = {}, onExportPackage = {}, bottomPadding = 0.dp)
                    }
                }
            }
            requireNotNull(device.wait(Until.findObject(By.text("上传")), 10_000)).click()
            device.waitForIdle()
            val idleTitle = requireNotNull(device.wait(Until.findObject(By.desc("收起Sync")), 5_000))
            val idleProfile = requireNotNull(device.wait(Until.findObject(By.desc("仓库（owner/repo）")), 5_000))
            val idleTitleTop = idleTitle.visibleBounds.top
            val idleTitleBottom = idleTitle.visibleBounds.bottom
            val idleProfileTop = idleProfile.visibleBounds.top
            assertFalse(device.hasObject(By.desc("上传进度")))
            main { fixture.value = fixture.value.copy(busy = true, uploading = true,
                uploadedFiles = 1, uploadTotalFiles = 3, progress = "fixture-upload-stage") }
            device.waitForIdle()
            fun assertNoStatusRow() {
                assertFalse(device.hasObject(By.text("取消")))
                assertFalse(device.hasObject(By.text("fixture-upload-stage")))
                assertFalse(device.hasObject(By.text("fixture-upload-check")))
            }
            val title = requireNotNull(device.wait(Until.findObject(By.desc("取消上传")), 5_000))
            val progress = requireNotNull(device.findObject(By.desc("上传进度")))
            val uploadingProfile = requireNotNull(device.findObject(By.desc("仓库（owner/repo）")))
            val identity = requireNotNull(device.findObject(By.desc("展开提交身份")))
            assertTrue(progress.visibleBounds.right <= identity.visibleBounds.left)
            val count = requireNotNull(device.findObject(By.desc("已上传文件数量")))
            assertEquals("1/3", count.text)
            assertEquals(progress.visibleBounds.right, count.visibleBounds.right)
            assertTrue(count.visibleBounds.bottom <= progress.visibleBounds.top)
            val density = context.resources.displayMetrics.density
            val expectedShift = kotlin.math.round(9f * density).toInt()
            assertTrue(kotlin.math.abs(idleTitleTop - title.visibleBounds.top - expectedShift) <= 1)
            val expectedGap = kotlin.math.round(3f * density).toInt()
            assertTrue(kotlin.math.abs(progress.visibleBounds.top - title.visibleBounds.bottom - expectedGap) <= 1)
            val expectedProgressLift = kotlin.math.round(6f * density).toInt()
            assertTrue(kotlin.math.abs(idleTitleBottom - progress.visibleBounds.top - expectedProgressLift) <= 1)
            assertTrue(kotlin.math.abs(idleProfileTop - uploadingProfile.visibleBounds.top) <= 1)
            assertNoStatusRow()
            val uploadingJob = cancellationJob()
            identity.click(); device.waitForIdle()
            assertTrue("Independent identity action must not cancel", uploadingJob.isActive)
            requireNotNull(device.findObject(By.desc("取消上传"))).click(); device.waitForIdle()
            assertTrue(uploadingJob.isCancelled)
            assertFalse(device.hasObject(By.desc("展开Sync")))
            assertNotNull(device.findObject(By.desc("收起提交身份")))
            main { fixture.value = fixture.value.copy(uploading = true, uploadedFiles = 0, uploadTotalFiles = 0,
                progress = "fixture-upload-check") }
            assertNotNull(device.wait(Until.findObject(By.desc("上传进度")), 5_000))
            assertTrue(device.wait(Until.gone(By.desc("已上传文件数量")), 5_000))
            assertNoStatusRow()
            val checkingJob = cancellationJob()
            requireNotNull(device.findObject(By.desc("取消上传"))).click(); device.waitForIdle()
            assertTrue(checkingJob.isCancelled)
            assertFalse(device.hasObject(By.desc("展开Sync")))
            main { fixture.value = fixture.value.copy(cancellable = false) }
            device.waitForIdle()
            assertNotNull("Expected non-cancellable upload action after UI state update",
                device.wait(Until.findObject(By.desc("上传处理中")), 10_000))
            val nonCancellable = actionNode("上传处理中")
            assertFalse(nonCancellable.isEnabled)
            val protectedJob = cancellationJob()
            val disabledBounds = android.graphics.Rect().also(nonCancellable::getBoundsInScreen)
            assertTrue("Disabled action host must be visible", !disabledBounds.isEmpty)
            assertTrue("Disabled action host tap must be dispatched",
                device.click(disabledBounds.centerX(), disabledBounds.centerY()))
            assertTrue("Disabled header must not cancel the operation", protectedJob.isActive)
            assertFalse(device.hasObject(By.desc("取消上传")))
            main { fixture.value = fixture.value.copy(busy = false, uploading = false, cancellable = true) }
            assertTrue(device.wait(Until.gone(By.desc("上传进度")), 5_000))
            requireNotNull(device.wait(Until.findObject(By.desc("收起Sync")), 5_000)).click(); device.waitForIdle()
            assertNotNull(device.wait(Until.findObject(By.desc("展开Sync")), 5_000))
            // Keep the existing folded-card shortcut and the separate identity animation.
            requireNotNull(device.findObject(By.desc("展开提交身份"))).click(); device.waitForIdle()
            assertNotNull(device.wait(Until.findObject(By.desc("收起Sync")), 5_000))
            assertNotNull(device.findObject(By.desc("收起提交身份")))
        }
    }

    @Test fun attachmentWithoutADestinationOpensThePickerAndNeverAutoStartsAfterSelection() {
        val task = DownloadTask("asset-picker-fixture", url = "https://github.com/owner/repo/releases/latest")
        val asset = RemoteAsset("fixture-attachment.zip", "https://api.github.com/repos/owner/repo/releases/assets/17")
        val vm = model()
        val requests = AtomicInteger()
        val picks = AtomicInteger()
        vm.downloadConnectionFactory = { requests.incrementAndGet(); throw AssertionError("Unexpected fixture download") }
        val fixture = androidx.compose.runtime.mutableStateOf(vm.state.value.copy(
            profile = vm.state.value.profile.copy(downloadTasks = listOf(task)), assetTaskId = task.id, assets = listOf(asset)))
        val device = UiDevice.getInstance(instrumentation)
        device.wakeUp(); device.executeShellCommand("wm dismiss-keyguard"); device.pressHome(); device.waitForIdle()
        fun attachment(): androidx.test.uiautomator.UiObject2 {
            repeat(5) {
                device.findObject(By.text(asset.name))?.let { return it }
                device.swipe(device.displayWidth / 2, device.displayHeight * 8 / 10,
                    device.displayWidth / 2, device.displayHeight * 3 / 10, 20)
                device.waitForIdle()
            }
            return requireNotNull(device.wait(Until.findObject(By.text(asset.name)), 5_000))
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CloudFixtureHost {
                        box.dicts.app.ui.screens.CloudScreen(state = fixture.value, viewModel = vm,
                            onPickDirectory = { source ->
                                assertFalse(source); picks.incrementAndGet()
                                // UI-only stand-in, not a claim that an Android SAF grant was exercised.
                                fixture.value = fixture.value.copy(profile = fixture.value.profile.copy(
                                    targetTree = "content://sample-test-documents/tree/selected"))
                            }, onExportPackage = {}, bottomPadding = 0.dp)
                    }
                }
            }
            assertTrue("Picker fixture must have no destination", fixture.value.profile.targetTree.isEmpty())
            assertFalse("Picker fixture must finish loading", fixture.value.loading)
            assertTrue("Picker fixture download configuration must be ready", fixture.value.downloadConfigurationReady)
            assertFalse("Picker fixture must not be busy", fixture.value.busy)
            attachment(); tapAction(device, asset.name, byText = true)
            val summary = device.wait(Until.findObject(By.text("尚未选择文件夹")), 5_000)
            if (summary == null) dumpUiState("attachment picker missing")
            assertNotNull(summary)
            tapAction(device, "取消", byText = true)
            assertEquals(0, picks.get()); assertEquals(0, requests.get())
            attachment(); tapAction(device, asset.name, byText = true)
            requireNotNull(device.wait(Until.findObject(By.text("选择文件夹")), 5_000))
            tapAction(device, "选择文件夹", byText = true)
            assertEquals(1, picks.get()); assertEquals(0, requests.get())
            assertFalse(vm.state.value.busy); assertNull(vm.state.value.error)
            assertTrue(fixture.value.profile.targetTree.isNotEmpty())
        }
    }

    @Test fun sharedExtractionDirectorySurvivesTaskAndUploadConfigurationEdits() {
        val target = "content://sample-test-documents/tree/unified-target"
        CloudPreferences(context).save(CloudProfile(targetTree = target), token)
        val vm = model()
        main {
            val id = requireNotNull(vm.addDownloadTask())
            vm.updateDownloadTask(id) { it.copy(name = "统一路径任务", url = "https://example.com/a.yaml") }
            vm.saveProfile(vm.state.value.profile.copy(repository = "owner/repo", branch = "main", directory = "scheme"))
            vm.flushConfigurationNow()
        }
        await("shared extraction path preserved") {
            !vm.state.value.saving && runCatching { saved().profile.let {
                it.targetTree == target && it.downloadTasks.single().name == "统一路径任务" && it.repository == "owner/repo"
            } }.getOrDefault(false)
        }
        assertEquals(target, model().state.value.profile.targetTree)
    }
}
