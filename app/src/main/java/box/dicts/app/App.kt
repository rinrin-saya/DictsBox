package box.dicts.app

import box.dicts.app.ui.components.DictDialogCancelButton
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.RoundedCorner
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.AbsoluteRoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.view.WindowCompat
import com.aritxonly.teak.common.material.LocalTeakMaterialSpec
import com.aritxonly.teak.common.material.TeakMaterialFineTuning
import com.aritxonly.teak.common.material.TeakMaterialSpec
import com.aritxonly.teak.common.navigation.TeakBatchAction
import com.aritxonly.teak.common.navigation.TeakBatchActionBar
import box.dicts.app.data.AuxType
import box.dicts.app.data.importCustomAuxiliaryCsv
import box.dicts.app.data.importCustomAuxiliaryCsvFromUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import box.dicts.app.data.ambiguityGroups
import box.dicts.app.data.DictUiState
import box.dicts.app.data.ExportConflictMode
import box.dicts.app.data.ExportPayload
import box.dicts.app.data.ExportPathMode
import box.dicts.app.data.InputEncoding
import box.dicts.app.data.ToneMode
import box.dicts.app.data.MainViewModel
import box.dicts.app.data.MultiFileExportMode
import box.dicts.app.data.SpecialDictionaryFormat
import box.dicts.app.data.ThemeMode
import box.dicts.app.ui.components.DictBottomBar
import box.dicts.app.ui.components.LocalBarBackdrop
import box.dicts.app.ui.components.LocalBottomBarBackdrop
import box.dicts.app.ui.components.LocalPageActive
import box.dicts.app.ui.components.rememberBarBackdrop
import box.dicts.app.ui.screens.NotificationSettingsScreen
import box.dicts.app.ui.screens.ThemeSettingsScreen
import box.dicts.app.ui.screens.SpecialFormatsScreen
import box.dicts.app.ui.screens.SpecialFormatEditScreen
import box.dicts.app.ui.screens.AboutScreen
import box.dicts.app.ui.screens.AmbiguityDetailScreen
import box.dicts.app.ui.screens.HomeScreen
import box.dicts.app.ui.screens.LibScreen
import box.dicts.app.ui.screens.ReportScreen
import box.dicts.app.ui.screens.SourceLicenseScreen
import box.dicts.app.ui.screens.SettingsScreen
import box.dicts.app.ui.theme.DictTheme
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import box.dicts.app.ui.components.DictOverlayDialog as OverlayDialog
import top.yukonga.miuix.kmp.utils.springAnimateToPage
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import java.util.UUID

/** Retain the outgoing file identity until the detail host actually finishes its exit. */
internal data class AmbiguityDetailNavigation(val fileId: String? = null, val isOpen: Boolean = false) {
    fun show(fileId: String) = AmbiguityDetailNavigation(fileId, isOpen = true)
    fun dismiss() = copy(isOpen = false)
    // A completed/obsolete exit must not clear a detail that has just been reopened.
    fun finishDismissal() = if (isOpen) this else AmbiguityDetailNavigation()
}

private const val MIUIX_DETAIL_DURATION = 500

/** Miuix nav 默认程序化过渡曲线（response 0.8 / damping 0.95），固定系数预计算。 */
private class MiuixPageEasing(
    response: Double = 0.8,
    damping: Double = 0.95,
) : Easing {
    private val r: Double
    private val w: Double
    private val c2: Double

    init {
        val omega = 2.0 * PI / response
        val k = omega * omega
        val c = damping * 4.0 * PI / response
        w = sqrt(4.0 * k - c * c) / 2.0
        r = -c / 2.0
        c2 = r / w
    }

    override fun transform(fraction: Float): Float {
        if (fraction <= 0f) return 0f
        if (fraction >= 1f) return 1f
        val t = fraction.toDouble()
        val decay = exp(r * t)
        return (decay * (-cos(w * t) + c2 * sin(w * t)) + 1.0).toFloat()
    }
}

private val MiuixPageMotionEasing = MiuixPageEasing()

// A nested host clips only after its ancestor has finished moving the whole page.
private val LocalAncestorDetailTransition = staticCompositionLocalOf<() -> Boolean> { { false } }

@Composable
fun DictApp(viewModel: MainViewModel, cloudViewModel: box.dicts.app.data.cloud.CloudViewModel) {
    val state by viewModel.state.collectAsState()
    val cloudState by cloudViewModel.state.collectAsState()
    val outputRelink by viewModel.outputRelinkRequest.collectAsState()
    val systemDark = isSystemInDarkTheme()
    val dark = when (state.themeMode) {
        ThemeMode.SYSTEM -> systemDark
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    DictTheme(darkTheme = dark) {
        val p = DictTheme.palette
        val view = LocalView.current
        val context = LocalContext.current
        val packageInfo = remember(context) {
            lazy(LazyThreadSafetyMode.NONE) {
                runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
            }
        }
        LaunchedEffect(dark) {
            val window = (view.context as? android.app.Activity)?.window ?: return@LaunchedEffect
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !dark
            controller.isAppearanceLightNavigationBars = !dark
        }
        var showDeleteConfirm by remember { mutableStateOf(false) }
        var showExportZipDialog by remember { mutableStateOf(false) }
        var pendingExportPathMode by remember { mutableStateOf<ExportPathMode?>(null) }
        var pendingBatchExport by remember { mutableStateOf<ExportPayload?>(null) }
        var detailNavigation by remember { mutableStateOf(AmbiguityDetailNavigation()) }
        var aboutOpen by remember { mutableStateOf(false) }
        var themeSettingsOpen by remember { mutableStateOf(false) }
        var notificationSettingsOpen by remember { mutableStateOf(false) }
        var settingsDetailIsNotification by remember { mutableStateOf(false) }
        var specialFormatsOpen by remember { mutableStateOf(false) }
        // Keep the outgoing page identity until its host finishes the exit animation.
        var settingsDetailIsSpecial by remember { mutableStateOf(false) }
        var specialFormatEditOpen by remember { mutableStateOf(false) }
        var specialFormatEdit by remember { mutableStateOf<SpecialDictionaryFormat?>(null) }
        var sourceLicensesOpen by remember { mutableStateOf(false) }
        val openLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            viewModel.importFiles(context.contentResolver, uris)
        }
        val auxiliaryImportScope = rememberCoroutineScope()
        val auxiliaryImportMutex = remember { Mutex() }
        val auxiliaryTableLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) auxiliaryImportScope.launch {
                auxiliaryImportMutex.withLock {
                    try {
                        withContext(Dispatchers.IO) {
                            val activeContext = coroutineContext
                            importCustomAuxiliaryCsv(context.applicationContext, uri) { activeContext.ensureActive() }
                        }
                        Toast.makeText(context, "辅助码表已导入", Toast.LENGTH_SHORT).show()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Toast.makeText(context, error.message ?: "辅助码表导入失败", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        val importAuxiliaryUrl: (String) -> Unit = { url ->
            auxiliaryImportScope.launch {
                auxiliaryImportMutex.withLock {
                    try {
                        Toast.makeText(context, "正在读取辅助码表…", Toast.LENGTH_SHORT).show()
                        withContext(Dispatchers.IO) {
                            val activeContext = coroutineContext
                            importCustomAuxiliaryCsvFromUrl(context.applicationContext, url) { activeContext.ensureActive() }
                        }
                        Toast.makeText(context, "辅助码表已导入", Toast.LENGTH_SHORT).show()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Toast.makeText(context, error.message ?: "辅助码表导入失败", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            if (uri != null) viewModel.exportTo(uri)
        }
        val relinkLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            viewModel.finishOutputRelink(uri)
        }
        val allFilesAccessLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val requestedMode = pendingExportPathMode
            pendingExportPathMode = null
            if (requestedMode != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
                    viewModel.setExportPathMode(requestedMode)
                } else {
                    Toast.makeText(context, "未开启所有文件访问权限，导出方式未更改", Toast.LENGTH_SHORT).show()
                }
            }
        }
        val folderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) viewModel.setExportDirectory(uri)
        }
        val cloudSourceLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            uri?.let { cloudViewModel.setDirectory(it, true) }
        }
        val cloudTargetLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            uri?.let { cloudViewModel.setDirectory(it, false) }
        }
        val cloudPackageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            uri?.let { cloudViewModel.exportTo(it) }
        }
        val startExport: (ExportPayload, Boolean) -> Unit = { payload, asZip ->
            val target = payload.copy(asZip = asZip)
            if (!viewModel.exportPayloadToConfiguredPath(target)) {
                if (!asZip) {
                    Toast.makeText(context, "请先在设置中选择导出目录", Toast.LENGTH_SHORT).show()
                } else {
                    exportLauncher.launch(payload.name)
                }
            }
        }
        val doBatchExport: () -> Unit = {
            val payload = viewModel.requestExportFiles(state.selectedFileIds)
            if (payload == null) {
                Toast.makeText(context, "所选词库没有可导出的处理结果", Toast.LENGTH_SHORT).show()
            } else {
                if (payload.entries.size > 1 && state.exportToSourceDirectory) {
                    startExport(payload, false)
                } else if (payload.entries.size > 1) {
                    when (state.multiFileExportMode) {
                        MultiFileExportMode.ASK -> {
                            pendingBatchExport = payload
                            showExportZipDialog = true
                        }
                        MultiFileExportMode.FILE -> startExport(payload, false)
                        MultiFileExportMode.ZIP -> startExport(payload, true)
                    }
                } else {
                    startExport(payload, true)
                }
            }
        }
        LaunchedEffect(state.autoExportPending) {
            if (state.autoExportPending) {
                val payload = viewModel.takeAutoExport()
                if (payload != null) {
                    if (!viewModel.exportPayloadToConfiguredPath(payload)) {
                        exportLauncher.launch(payload.name)
                    }
                }
            }
        }
        LaunchedEffect(state.message) {
            state.message?.let {
                Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
                viewModel.clearMessage()
            }
        }
        LaunchedEffect(state.selectedTab) {
            if (state.selectedTab != 2) detailNavigation = AmbiguityDetailNavigation()
            if (state.selectedTab != 3) cloudViewModel.flushConfigurationNow()
            if (state.selectedTab != 4) {
                aboutOpen = false
                sourceLicensesOpen = false
                themeSettingsOpen = false
                notificationSettingsOpen = false
                specialFormatsOpen = false
                specialFormatEditOpen = false
                specialFormatEdit = null
            }
        }
        LaunchedEffect(aboutOpen) {
            if (aboutOpen) sourceLicensesOpen = false
        }
        val reportGroups = viewModel.reportAmbiguityGroups()
        val detailGroup = detailNavigation.fileId?.let { id ->
            reportGroups.firstOrNull { it.fileId == id }
        }
        val detailVisible = detailNavigation.isOpen && detailGroup != null && state.selectedTab == 2

        BackHandler(enabled = state.selectionMode) { viewModel.clearSelection() }
        BackHandler(enabled = !state.selectionMode && state.selectedTab != 0) { viewModel.selectTab(0) }
        BackHandler(enabled = detailVisible) { detailNavigation = detailNavigation.dismiss() }
        BackHandler(enabled = specialFormatEditOpen) { specialFormatEditOpen = false }
        BackHandler(enabled = !specialFormatEditOpen && specialFormatsOpen) { specialFormatsOpen = false }
        BackHandler(enabled = notificationSettingsOpen) { notificationSettingsOpen = false }
        BackHandler(enabled = themeSettingsOpen && !specialFormatsOpen) { themeSettingsOpen = false }
        BackHandler(enabled = sourceLicensesOpen) { sourceLicensesOpen = false }
        BackHandler(enabled = !sourceLicensesOpen && aboutOpen) { aboutOpen = false }
        val aboutVisible = aboutOpen && state.selectedTab == 4
        // 页面级玻璃采样层：顶栏、轨道共用；底栏另用挂在 pager 静止根节点上的视口级层。
        // Pager 预组合的相邻页靠 LocalPageActive 控制，只有前台页往页面级层里录。
        val barBackdrop = rememberBarBackdrop(state.blurBars)
        // layerBackdrop records AND draws its GraphicsLayer. Detail must never overwrite
        // the retained report body's layer, or Back leaves detail pixels until a scroll redraw.
        val ambiguityBackdrop = rememberBarBackdrop(state.blurBars)
        // Nested settings pages must not overwrite either the root settings layer or each other.
        val specialFormatsBackdrop = rememberBarBackdrop(state.blurBars)
        val specialFormatEditBackdrop = rememberBarBackdrop(state.blurBars)
        val bottomBarBackdrop = rememberBarBackdrop(state.blurBars)
        val teakMaterialSpec = remember(state.blurBars) {
            TeakMaterialSpec(
                enabled = state.blurBars,
                blurEnabled = state.blurBars && Build.VERSION.SDK_INT >= 33,
                navigationTintAlpha = 0.72f,
                fineTuning = TeakMaterialFineTuning.Default,
            )
        }
        CompositionLocalProvider(
            LocalBarBackdrop provides barBackdrop,
            LocalBottomBarBackdrop provides bottomBarBackdrop,
            LocalTeakMaterialSpec provides teakMaterialSpec,
        ) {
        Box(Modifier.fillMaxSize().background(p.bg)) {
            MiuixDetailHost(
                visible = aboutVisible,
                dismissImmediately = state.selectedTab != 4,
                base = {
                    Box(Modifier.fillMaxSize()) {
                        Box(
                            Modifier
                                .fillMaxSize(),
                        ) {
                            MiuixDetailHost(
                                visible = detailVisible,
                                dismissImmediately = state.selectedTab != 2,
                                onDismissed = { detailNavigation = detailNavigation.finishDismissal() },
                                base = {
                                    Box(Modifier.fillMaxSize()) {
                                      MiuixDetailHost(
                                        visible = themeSettingsOpen || specialFormatsOpen || notificationSettingsOpen,
                                        dismissImmediately = state.selectedTab != 4,
                                        base = {
                                        Box(Modifier.fillMaxSize()) {
                                        Scaffold(
                                            modifier = Modifier.fillMaxSize(),
                                            bottomBar = {
                                                val isLibraryTab = state.selectedTab == 1
                                                // Keep BottomArea at the same composition position across tabs so
                                                // GlassNavigationBar retains its remembered indicator springs.
                                                Box(Modifier.fillMaxWidth()) {
                                                    if (!isLibraryTab || !state.selectionMode) {
                                                        Box(Modifier.align(Alignment.BottomCenter)) {
                                                            BottomArea(
                                                                state = state,
                                                                onSelectTab = viewModel::selectTab,
                                                            )
                                                        }
                                                    }
                                                    if (isLibraryTab) {
                                                        val selectableIds = state.files.mapNotNull { it.id }
                                                        val allSelected = selectableIds.isNotEmpty() &&
                                                            state.selectedFileIds.containsAll(selectableIds)
                                                        val canExport = state.files.any {
                                                            it.id in state.selectedFileIds && it.hasOutput
                                                        }
                                                        val actions = listOf(
                                                            TeakBatchAction(
                                                                key = "all",
                                                                label = if (allSelected) "取消全选" else "全选",
                                                                enabled = selectableIds.isNotEmpty(),
                                                            ),
                                                            TeakBatchAction("export", "导出", enabled = canExport),
                                                            TeakBatchAction(
                                                                "delete", "删除",
                                                                enabled = state.selectedFileIds.isNotEmpty(), danger = true,
                                                            ),
                                                            TeakBatchAction("cancel", "取消"),
                                                        )
                                                        TeakBatchActionBar(
                                                            visible = state.selectionMode,
                                                            actions = actions,
                                                            selectedCount = state.selectedFileIds.size,
                                                            backdrop = bottomBarBackdrop?.rawBackdrop,
                                                            modifier = Modifier
                                                                .align(Alignment.BottomEnd)
                                                                .navigationBarsPadding()
                                                                .padding(end = 16.dp, bottom = 28.dp),
                                                            onAction = { action ->
                                                                when (action.key) {
                                                                    "all" -> if (allSelected) viewModel.clearFileSelection()
                                                                        else viewModel.selectAllFiles()
                                                                    "export" -> doBatchExport()
                                                                    "delete" -> if (state.selectedFileIds.isNotEmpty()) {
                                                                        showDeleteConfirm = true
                                                                    }
                                                                    "cancel" -> viewModel.clearSelection()
                                                                }
                                                            },
                                                        )
                                                    }
                                                }
                                            },
                                        ) { padding ->
                                        val bottomPadding = padding.calculateBottomPadding()
                                        MiuixTabHost(selectedTab = state.selectedTab) { tab, isActive ->
                                            FullScreenContentPage {
                                                when (tab) {
                                                    0 -> HomeScreen(
                                                        state = state,
                                                        onSelectMode = viewModel::setProcessMode,
                                                        onStart = { viewModel.startProcessing() },
                                                        onCancel = viewModel::cancelProcessing,
                                                        onImport = { openLauncher.launch(arrayOf("*/*")) },
                                                        onOpenFile = viewModel::openLibraryFile,
                                                        bottomPadding = bottomPadding,
                                                    )

                                                    1 -> LibScreen(
                                                        state = state,
                                                        isActive = isActive,
                                                        onEnterSelection = viewModel::enterSelection,
                                                        onToggleSelection = viewModel::toggleSelection,
                                                        onSelectAll = viewModel::selectAllFiles,
                                                        onFocusHandled = viewModel::clearLibraryFocus,
                                                        onSortDescending = viewModel::setSortDescending,
                                                        onSortMode = viewModel::setSortMode,
                                                        bottomPadding = bottomPadding,
                                                    )

                                                    2 -> ReportScreen(
                                                        result = state.result,
                                                        reportGroups = reportGroups,
                                                        files = state.files,
                                                        sortMode = state.reportSortMode,
                                                        sortDescending = state.reportSortDescending,
                                                        onOpenFile = { group -> detailNavigation = detailNavigation.show(group.fileId) },
                                                        onSortDescending = viewModel::setReportSortDescending,
                                                        onSortMode = viewModel::setReportSortMode,
                                                        bottomPadding = bottomPadding,
                                                    )

                                                    3 -> box.dicts.app.ui.screens.CloudScreen(
                                                        state = cloudState, viewModel = cloudViewModel, isActive = isActive,
                                                        onPickDirectory = { source ->
                                                            if (source) cloudSourceLauncher.launch(null) else cloudTargetLauncher.launch(null)
                                                        },
                                                        onExportPackage = { cloudPackageLauncher.launch("cloud-download.zip") },
                                                        bottomPadding = bottomPadding,
                                                    )

                                                    else -> SettingsScreen(
                                                        state = state,
                                                        onSelectMode = viewModel::setProcessMode,
                                                        onSelectAux = viewModel::setAuxType,
                                                        onPickAuxiliaryTable = {
                                                            runCatching { auxiliaryTableLauncher.launch(arrayOf("text/csv", "text/comma-separated-values", "application/csv", "application/vnd.ms-excel", "text/plain", "application/octet-stream")) }
                                                                .onFailure { Toast.makeText(context, "无法打开系统文件选择器", Toast.LENGTH_SHORT).show() }
                                                        },
                                                        onImportAuxiliaryUrl = importAuxiliaryUrl,
                                                        onSetTone = viewModel::setTone,
                                                        onSetInputEncoding = viewModel::setInputEncoding,
                                                        onSetExportConflictMode = viewModel::setExportConflictMode,
                                                        onSetMultiFileExportMode = viewModel::setMultiFileExportMode,
                                                        onReplaceAux = viewModel::setReplaceAux,
                                                        onReplacePinyin = viewModel::setReplacePinyin,
                                                        onSetColumns = viewModel::setColumns,
                                                        onSetWeight = viewModel::setWeight,
                                                        onPickExportDirectory = {
                                                            val initial = state.exportDirectoryUri?.let(Uri::parse)
                                                                ?: Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload")
                                                            runCatching { folderLauncher.launch(initial) }
                                                                .onFailure { folderLauncher.launch(null) }
                                                        },
                                                        onSetExportPathMode = { mode ->
                                                            if (mode != ExportPathMode.SOURCE) {
                                                                viewModel.setExportPathMode(mode)
                                                            } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                                                                Toast.makeText(context, "当前系统不支持直接导出到原路径，请使用指定目录", Toast.LENGTH_LONG).show()
                                                            } else if (Environment.isExternalStorageManager()) {
                                                                viewModel.setExportPathMode(mode)
                                                            } else {
                                                                pendingExportPathMode = mode
                                                                Toast.makeText(context, "请在系统页面开启 DictsBox 的所有文件访问权限后返回", Toast.LENGTH_LONG).show()
                                                                val appSettings = Intent(
                                                                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                                                    Uri.parse("package:" + context.packageName),
                                                                )
                                                                runCatching { allFilesAccessLauncher.launch(appSettings) }
                                                                    .onFailure {
                                                                        pendingExportPathMode = null
                                                                        Toast.makeText(context, "无法打开系统权限页面", Toast.LENGTH_SHORT).show()
                                                                    }
                                                            }
                                                        },
                                                        onAbout = { aboutOpen = true },
                                                        onOpenNotificationSettings = { settingsDetailIsNotification = true; settingsDetailIsSpecial = false; themeSettingsOpen = false; specialFormatsOpen = false; notificationSettingsOpen = true },
                                                        onOpenThemeSettings = { settingsDetailIsNotification = false; notificationSettingsOpen = false; settingsDetailIsSpecial = false; specialFormatsOpen = false; themeSettingsOpen = true },
                                                        onOpenSpecialFormats = { settingsDetailIsNotification = false; notificationSettingsOpen = false; settingsDetailIsSpecial = true; themeSettingsOpen = false; specialFormatsOpen = true },
                                                        bottomPadding = bottomPadding,
                                                    )
                                                }
                                            }
                                        }
                                        DeleteConfirmDialog(
                                            show = showDeleteConfirm,
                                            count = state.selectedFileIds.size,
                                            onDismiss = { showDeleteConfirm = false },
                                            onConfirm = {
                                                showDeleteConfirm = false
                                                viewModel.deleteSelected()
                                            },
                                        )
                                        ExportZipDialog(
                                            show = showExportZipDialog,
                                            onDismiss = {
                                                showExportZipDialog = false
                                                pendingBatchExport = null
                                            },
                                            onExportFiles = {
                                                showExportZipDialog = false
                                                val payload = pendingBatchExport
                                                pendingBatchExport = null
                                                payload?.let { startExport(it, false) }
                                            },
                                            onExportZip = {
                                                showExportZipDialog = false
                                                val payload = pendingBatchExport
                                                pendingBatchExport = null
                                                payload?.let { startExport(it, true) }
                                            },
                                        )
                                        }
                                        }
                                        },
                                        detail = {
                                            FullScreenContentPage {
                                                MiuixDetailHost(
                                                    visible = specialFormatEditOpen,
                                                    dismissImmediately = !specialFormatsOpen,
                                                    base = {
                                                        if (settingsDetailIsNotification) {
                                                            NotificationSettingsScreen(state = state, onBack = { notificationSettingsOpen = false })
                                                        } else if (settingsDetailIsSpecial) {
                                                            CompositionLocalProvider(LocalBarBackdrop provides specialFormatsBackdrop) {
                                                            SpecialFormatsScreen(
                                                                state = state,
                                                                onBack = { specialFormatsOpen = false },
                                                                onAdd = {
                                                                    specialFormatEditOpen = true
                                                                    specialFormatEdit = SpecialDictionaryFormat(
                                                                        id = UUID.randomUUID().toString(), name = "", fileNameMatch = "", headerName = "",
                                                                        wordColumn = state.wordColumn, codeColumn = state.pinyinColumn, pinyinSeparator = " ", auxiliarySeparator = "", weight = "",
                                                                    )
                                                                },
                                                                onEdit = { specialFormatEdit = it; specialFormatEditOpen = true },
                                                                onDelete = viewModel::removeSpecialFormat,
                                                            )
                                                            }
                                                        } else {
                                                            ThemeSettingsScreen(
                                                                state = state,
                                                                        onBack = { themeSettingsOpen = false },
                                                                onSelectTheme = viewModel::setThemeMode,
                                                                onToggleBlur = viewModel::setBlurBars,
                                                            )
                                                        }
                                                    },
                                                    detail = {
                                                        CompositionLocalProvider(LocalBarBackdrop provides specialFormatEditBackdrop) {
                                                        specialFormatEdit?.let { format ->
                                                            SpecialFormatEditScreen(
                                                                format = format,
                                                                onDetectColumns = viewModel::detectSpecialFormatColumns,
                                                                wordColumn = state.wordColumn,
                                                                codeColumn = state.pinyinColumn,
                                                                onBack = { specialFormatEditOpen = false },
                                                                onSave = { updated ->
                                                                    viewModel.saveSpecialFormat(updated)
                                                                    specialFormatEditOpen = false
                                                                },
                                                            )
                                                        }
                                                        }
                                                    },
                                                )
                                            }
                                        },
                                      )
                                    }
                                },
                                detail = {
                                    detailGroup?.let { group ->
                                        CompositionLocalProvider(LocalBarBackdrop provides ambiguityBackdrop) {
                                        FullScreenContentPage {
                                            AmbiguityDetailScreen(
                                                group = group,
                                                isActive = detailVisible,
                                                alignFlypy = state.files.firstOrNull { it.id == group.fileId }?.specialFormat?.alignFlypy == true,
                                                auxiliarySeparator = state.files.firstOrNull { it.id == group.fileId }?.specialFormat?.auxiliarySeparator ?: state.auxSeparator,
                                                onBack = { detailNavigation = detailNavigation.dismiss() },
                                                onLoadPage = viewModel::readAmbiguousPage,
                                                onReplaceReading = { line, index, reading, replacementValue, expectedValue, expectedWord, toneChange ->
                                                    viewModel.enqueueAmbiguousReading(
                                                        fileId = group.fileId, line = line, syllableIndex = index, reading = reading,
                                                        replacementValue = replacementValue, expectedValue = expectedValue,
                                                        expectedWord = expectedWord, toneChange = toneChange,
                                                    )
                                                },
                                                pendingOverrides = viewModel.readingDisplayOverrides(group.fileId),
                                                readingRevision = state.readingEditRevision,
                                            )
                                        }
                                        }
                                    }
                                },
                            )
                        }

                    }
                },
                detail = {
                    Box(
                        Modifier
                            .fillMaxSize(),
                    ) {
                        MiuixDetailHost(
                            visible = sourceLicensesOpen,
                            dismissImmediately = !aboutOpen,
                            base = {
                                val pkgInfo = packageInfo.value
                                val versionName = pkgInfo?.versionName ?: "unknown"
                                val versionCode = pkgInfo?.let { PackageInfoCompat.getLongVersionCode(it) } ?: 0L
                                AboutScreen(
                                    onBack = { aboutOpen = false },
                                    onOpenSourceLicenses = { sourceLicensesOpen = true },
                                    versionName = versionName,
                                    versionCode = versionCode,
                                )
                            },
                            detail = {
                                FullScreenContentPage {
                                    SourceLicenseScreen(onBack = { sourceLicensesOpen = false })
                                }
                            },
                        )
                    }
                },
            )
            outputRelink?.let { receipt ->
                OverlayDialog(
                    show = true,
                    title = "重新定位导出成品",
                    summary = "无法读取或校验「${receipt.displayName}」。请选择未修改的原导出文件或 ZIP。若没有备份，请重新导入处理。",
                    onDismissRequest = viewModel::dismissOutputRelink,
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        DictDialogCancelButton(text = "取消", onClick = viewModel::dismissOutputRelink, modifier = Modifier.weight(1f))
                        TextButton(
                            text = "选择文件",
                            onClick = {
                                if (viewModel.beginOutputRelink()) runCatching { relinkLauncher.launch(arrayOf("*/*")) }
                                    .onFailure {
                                        viewModel.finishOutputRelink(null)
                                        Toast.makeText(context, "无法打开系统文件选择器", Toast.LENGTH_SHORT).show()
                                    }
                            },
                            modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary(),
                        )
                    }
                }
            }
        }
        }
    }
}

/** The page background moves edge-to-edge; only leaf content consumes the status bar inset. */
@Composable
private fun FullScreenContentPage(content: @Composable BoxScope.() -> Unit) {
    Box(
        modifier = Modifier.fillMaxSize().background(DictTheme.palette.bg),
        content = content,
    )
}

/** 详情共享进度 p：0 表示隐藏，1 表示完全显示；mounted 覆盖退出动画期间的内容挂载。 */
@Composable
private fun MiuixDetailHost(
    visible: Boolean,
    dismissImmediately: Boolean,
    onDismissed: () -> Unit = {},
    base: @Composable () -> Unit,
    detail: @Composable () -> Unit,
) {
    val palette = DictTheme.palette
    var mounted by remember { mutableStateOf(visible) }
    val visibleState = rememberUpdatedState(visible)
    val onDismissedState = rememberUpdatedState(onDismissed)
    val immediateDismissState = rememberUpdatedState(dismissImmediately)
    val progress = remember { Animatable(if (visible) 1f else 0f) }
    val screenCornerRadius = rememberScreenCornerRadius()
    val layoutDirection = LocalLayoutDirection.current
    val directionSign = if (layoutDirection == LayoutDirection.Rtl) -1f else 1f
    val ancestorTransitionActive = LocalAncestorDetailTransition.current
    val transitionActiveForChildren = remember(ancestorTransitionActive, progress, immediateDismissState) {
        {
            val fraction = progress.value
            ancestorTransitionActive() ||
                (!immediateDismissState.value && fraction > 0f && fraction < 1f)
        }
    }

    LaunchedEffect(visible, dismissImmediately) {
        if (dismissImmediately) {
            val wasMounted = mounted
            progress.stop()
            progress.snapTo(0f)
            mounted = false
            if (wasMounted) onDismissedState.value()
            return@LaunchedEffect
        }
        if (visible) {
            if (!mounted) {
                progress.snapTo(0f)
                mounted = true
                withFrameNanos { }
            }
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(MIUIX_DETAIL_DURATION, easing = MiuixPageMotionEasing),
            )
        } else if (mounted) {
            progress.animateTo(
                targetValue = 0f,
                animationSpec = tween(MIUIX_DETAIL_DURATION, easing = MiuixPageMotionEasing),
            )
            if (!visibleState.value && progress.value == 0f) {
                mounted = false
                onDismissedState.value()
            }
        }
    }

    // The screen-edge mask uses the same rounded-arc fallback as Miuix, without a shader mask.
    // Its shape stays attached; translation and clip are updated together in the layer block.
    val edgeShape = remember(screenCornerRadius, layoutDirection) {
        val left = if (layoutDirection == LayoutDirection.Ltr) screenCornerRadius else 0.dp
        val right = if (layoutDirection == LayoutDirection.Rtl) screenCornerRadius else 0.dp
        AbsoluteRoundedCornerShape(topLeft = left, topRight = right, bottomRight = right, bottomLeft = left)
    }
    val baseModifier = Modifier.fillMaxSize().graphicsLayer {
        val fraction = if (immediateDismissState.value) 0f else progress.value
        translationX = -0.25f * fraction * size.width * directionSign
        alpha = 1f - 0.1f * fraction
    }

    CompositionLocalProvider(LocalAncestorDetailTransition provides transitionActiveForChildren) {
        Box(
            Modifier
                .fillMaxSize()
                .clipToBounds(),
        ) {
            Box(baseModifier) {
                base()
            }

            if (mounted && !dismissImmediately) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = if (immediateDismissState.value) 0f else 0.5f * progress.value }
                        .background(Color.Black)
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) awaitPointerEvent()
                            }
                        },
                )
                Box(
                    Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            val fraction = if (immediateDismissState.value) 0f else progress.value
                            translationX = (1f - fraction) * size.width * directionSign
                            shape = edgeShape
                            clip = fraction > 0f && fraction < 1f && screenCornerRadius > 0.dp &&
                                !ancestorTransitionActive()
                        }
                        .background(palette.bg),
                ) {
                    detail()
                }
            }
        }
    }
}

@Composable
private fun MiuixTabHost(
    selectedTab: Int,
    modifier: Modifier = Modifier,
    content: @Composable (Int, Boolean) -> Unit,
) {
    val pageCount = 5
    val initialPage = selectedTab.coerceIn(0, pageCount - 1)
    val pagerState = rememberPagerState(initialPage = initialPage, pageCount = { pageCount })
    val saveableStateHolder = rememberSaveableStateHolder()
    // Pager 会提前组合相邻页；只有选中且滚动结束后才把页面视为前台。
    val activeTab = if (!pagerState.isScrollInProgress && pagerState.currentPage == selectedTab) selectedTab else -1

    LaunchedEffect(selectedTab) {
        if (selectedTab !in 0 until pageCount) return@LaunchedEffect
        // 仅在目标页已完全对齐且未滚动时跳过，动画中断在半页时仍从实际位置收敛。
        if (!pagerState.isScrollInProgress && pagerState.currentPage == selectedTab &&
            pagerState.currentPageOffsetFraction == 0f
        ) return@LaunchedEffect
        pagerState.springAnimateToPage(selectedTab)
    }

    val bottomBarBackdrop = LocalBottomBarBackdrop.current
    Box(
        modifier
            .fillMaxSize()
            // 底栏的视口级采样层：挂在 pager 外层的静止节点上，页面平移不会带走采样纹理。
            .then(if (bottomBarBackdrop != null) bottomBarBackdrop.recordModifier() else Modifier)
            .clipToBounds(),
    ) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            userScrollEnabled = false,
            key = { it },
        ) { tab ->
            saveableStateHolder.SaveableStateProvider(tab) {
                Box(Modifier.fillMaxSize()) {
                    // 录制用 currentPage 而不是 activeTab：activeTab 在滚动中会变成 -1，
                    // 那样没有任何页面往页面级层里录，顶栏与轨道就会闪。
                    // 用 currentPage 保证任何时刻都恰好有一页在录，不会空也不会多页同写。
                    CompositionLocalProvider(LocalPageActive provides (tab == pagerState.currentPage)) {
                        content(tab, tab == activeTab)
                    }
                }
            }
        }
    }
}

@Composable
private fun rememberScreenCornerRadius(): Dp {
    val context = LocalContext.current
    val view = LocalView.current
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val radiusPx = remember(context, view, density, configuration) {
        // API 31+ 读取真实屏幕圆角；旧系统回退框架尺寸资源，缺失时为零。
        val insets = view.rootWindowInsets
        val fromInsets = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            insets?.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)?.radius?.takeIf { it > 0 }
        } else {
            null
        }
        fromInsets ?: bottomCornerRadiusFromResources(context)
    }
    return with(density) { radiusPx.toDp() }
}

@Suppress("DiscouragedApi")
private fun bottomCornerRadiusFromResources(context: android.content.Context): Int {
    val id = context.resources.getIdentifier("rounded_corner_radius_bottom", "dimen", "android")
    return if (id > 0) context.resources.getDimensionPixelSize(id) else 0
}

@Composable
private fun BottomArea(
    state: DictUiState,
    onSelectTab: (Int) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
    ) {
        DictBottomBar(selectedIndex = state.selectedTab, onSelect = onSelectTab)
    }
}

@Composable
private fun ExportZipDialog(
    show: Boolean,
    onDismiss: () -> Unit,
    onExportFiles: () -> Unit,
    onExportZip: () -> Unit,
) {
    OverlayDialog(
        show = show,
        title = "导出词库",
        summary = "是否以 ZIP 压缩包导出？",
        onDismissRequest = onDismiss,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TextButton(
                text = "ZIP",
                onClick = onExportZip,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                text = "普通文件",
                onClick = onExportFiles,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        }
    }
}

@Composable
private fun DeleteConfirmDialog(
    show: Boolean,
    count: Int,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    OverlayDialog(
        show = show,
        title = "删除词库",
        summary = "从词库列表移除所选 $count 个词库及其处理结果？原始文件不会被修改。",
        onDismissRequest = onDismiss,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            DictDialogCancelButton(
                text = "取消",
                onClick = onDismiss,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                text = "删除",
                onClick = onConfirm,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        }
    }
}