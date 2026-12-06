package kirakira.dokidoki.ui.screens

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.Locale
import kirakira.dokidoki.data.cloud.CloudUiState
import kirakira.dokidoki.data.cloud.CloudViewModel
import kirakira.dokidoki.data.cloud.DownloadPhase
import kirakira.dokidoki.data.cloud.DownloadTask
import kirakira.dokidoki.data.cloud.DownloadTaskProgress
import kirakira.dokidoki.data.cloud.UploadBlacklist
import kirakira.dokidoki.ui.components.DictCard
import kirakira.dokidoki.ui.components.DictTopBar
import kirakira.dokidoki.ui.components.FixedTopScrollPage
import kirakira.dokidoki.ui.components.LocalBarBackdrop
import kirakira.dokidoki.ui.theme.DictTheme
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.CheckboxDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.ProgressIndicatorDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRowDefaults
import top.yukonga.miuix.kmp.glass.glassShadow
import top.yukonga.miuix.kmp.material.GlassShadows
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Download
import top.yukonga.miuix.kmp.icon.symbol.Delete
import top.yukonga.miuix.kmp.icon.symbol.MoveFile
import top.yukonga.miuix.kmp.icon.symbol.ExpandMore1
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.utils.SinkFeedback

@Composable
fun CloudScreen(
    state: CloudUiState,
    viewModel: CloudViewModel,
    onPickDirectory: (Boolean) -> Unit,
    onExportPackage: () -> Unit,
    bottomPadding: Dp,
    isActive: Boolean = true,
) {
    var page by rememberSaveable { mutableIntStateOf(0) }
    var expandedTaskId by rememberSaveable { mutableStateOf<String?>(null) }
    var commitIdentityExpanded by rememberSaveable { mutableStateOf(false) }
    val selectedPage = page.coerceIn(0, 1)
    val backdrop = LocalBarBackdrop.current
    val restingBackdrop = rememberLayerBackdrop()
    val profile = state.profile
    var downloadToken by remember { mutableStateOf("") }
    var uploadToken by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<DownloadTask?>(null) }
    var directoryPickerPage by remember { mutableStateOf<Boolean?>(null) }
    var conflictConfirmed by remember(state.upload) { mutableStateOf(false) }
    val enabled = (if (selectedPage == 0) state.downloadConfigurationReady else state.configurationReady) && !state.loading && !state.busy
    val targetSelected = state.profile.targetTree.isNotEmpty()
    val blacklistError = remember(profile.uploadBlacklist) {
        try { UploadBlacklist.compile(profile.uploadBlacklist); null }
        catch (error: IllegalArgumentException) { error.message }
    }
    val commitIdentityError = remember(profile.commitName, profile.commitEmail) {
        try { profile.commitIdentity(); null }
        catch (error: IllegalArgumentException) { error.message }
    }
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) viewModel.flushConfigurationNow()
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer); viewModel.flushConfigurationNow() }
    }
    BackHandler(enabled = isActive && selectedPage == 0 && expandedTaskId != null) {
        viewModel.flushConfigurationNow(); expandedTaskId = null
    }
    // Separate credentials and editor state; loading a saved value is never a token edit.
    LaunchedEffect(state.configurationLoaded) {
        if (state.configurationLoaded) {
            downloadToken = viewModel.downloadTokenInputValue()
            uploadToken = viewModel.tokenInputValue()
        }
    }
    LaunchedEffect(state.notice) {
        state.notice?.let { Toast.makeText(context, it, Toast.LENGTH_SHORT).show(); viewModel.dismissNotice() }
    }
    FixedTopScrollPage(
        modifier = Modifier.imePadding(),
        bottomPadding = bottomPadding,
        topBar = {
            DictTopBar("云端", trailingAction = {
                if (selectedPage == 0) GlassIconButton(onClick = { if (enabled) directoryPickerPage = false }, size = 44.dp) {
                    Icon(MiuixIcons.Symbol.MoveFile.toImageVector(weight = SymbolWeights.Medium),
                        "选择解压路径", Modifier.size(28.dp), tint = if (DictTheme.palette.isDark) Color.White else Color.Black)
                } else GlassIconButton(onClick = { if (enabled) directoryPickerPage = true }, size = 44.dp) {
                    Icon(MiuixIcons.Symbol.MoveFile.toImageVector(weight = SymbolWeights.Medium),
                        "选择本地文件夹", Modifier.size(28.dp), tint = if (DictTheme.palette.isDark) Color.White else Color.Black)
                }
            }, bottomContent = {
                // c001apk OS4: one independent track material over the recorded page body.
                // Keep the official row transparent so it does not inherit a second top-bar material.
                val trackShape = GlassSegmentedTabRowDefaults.shape()
                val trackColor = GlassSegmentedTabRowDefaults.restingTrackColor()
                val trackStroke = GlassSegmentedTabRowDefaults.stroke()
                Box(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp)) {
                    Box(Modifier.fillMaxWidth().then(
                        if (backdrop != null) Modifier
                            .glassShadow(trackShape, GlassShadows.Float)
                            .clip(trackShape)
                            .then(backdrop.glassTabModifier(trackShape))
                        else Modifier,
                    )) {
                        GlassSegmentedTabRow(
                            tabs = listOf("下载", "上传"), selectedIndex = selectedPage,
                            onSelect = { page = it; viewModel.flushConfigurationNow() },
                            backdrop = restingBackdrop, surfaceAlpha = 0f,
                            trackColor = if (backdrop != null) Color.Transparent else trackColor,
                            stroke = if (backdrop != null) null else trackStroke,
                            shadow = if (backdrop != null) null else GlassShadows.Float,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            })
        },
    ) {
        key(selectedPage) {
            CloudPanel("GitHub Token", topPadding = 12.dp, bottomPadding = if (selectedPage == 0) 0.dp else 6.dp) {
                CloudField("", if (selectedPage == 0) downloadToken else uploadToken,
                    state.configurationLoaded && !state.busy, secret = true,
                    description = if (selectedPage == 0) "下载 Token输入" else "上传 Token输入") { value ->
                    if (selectedPage == 0) { downloadToken = value; viewModel.updateDownloadToken(value) }
                    else { uploadToken = value; viewModel.updateToken(value) }
                }
            }
        }
        if (!state.configurationLoaded && !state.loading) {
            CloudAction("重试读取配置", !state.busy, viewModel::reloadConfiguration)
        }
        if (selectedPage == 0) {
            val batchEnabled = enabled && targetSelected && state.selectedDownloadIds.isNotEmpty()
            Row(Modifier.fillMaxWidth().padding(start = 40.dp, end = 24.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("下载任务", modifier = Modifier.weight(1f).clickable(
                    interactionSource = remember { MutableInteractionSource() }, indication = null, enabled = enabled,
                    onClick = { viewModel.addDownloadTask()?.let { expandedTaskId = it } },
                ).semantics { contentDescription = "新增任务" }.padding(vertical = 12.dp),
                    color = DictTheme.palette.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                IconButton(onClick = viewModel::downloadSelectedTasks, enabled = batchEnabled,
                    modifier = Modifier.semantics {
                        contentDescription = "批量下载（${state.selectedDownloadIds.size}）"
                        if (!batchEnabled) disabled()
                    }) {
                    Icon(MiuixIcons.Symbol.Download.toImageVector(weight = SymbolWeights.Medium), null,
                        Modifier.size(24.dp), tint = DictTheme.palette.accent)
                }
            }
            if (state.profile.downloadTasks.isEmpty()) {
                CloudHint("点击“下载任务”标题创建任务", Modifier.padding(horizontal = 24.dp, vertical = 12.dp))
            }
            state.profile.downloadTasks.forEach { task ->
                key(task.id) {
                    DownloadTaskCard(
                        task = task, state = state, viewModel = viewModel,
                        expanded = expandedTaskId == task.id, enabled = enabled,
                        onToggleExpanded = {
                            viewModel.flushConfigurationNow()
                            expandedTaskId = if (expandedTaskId == task.id) null else task.id
                        },
                        onDelete = { deleteTarget = task },
                    )
                    Spacer(Modifier.height(12.dp))
                }
            }
            if (state.profile.legacyDownload.isNotEmpty()) {
                CloudHint("旧下载参数已保留，请在新任务中填写完整链接。", Modifier.padding(horizontal = 24.dp))
            }
            if (state.assets.isNotEmpty()) {
                CloudPanel("选择附件") {
                    CloudHint("选择后下载并写入统一解压路径；批量任务请在链接中指定附件。")
                    state.assets.forEach { asset -> CloudAction(asset.name, enabled && targetSelected) { viewModel.downloadAsset(asset) } }
                }
            }
        } else {
            CloudBusyLine(state, viewModel)
            CloudPanel("Sync", trailingAction = {
                val interaction = remember { MutableInteractionSource() }
                val pressed by interaction.collectIsPressedAsState()
                val scale by animateFloatAsState(if (pressed) 0.75f else 1f, label = "commitIdentityPress")
                Box(Modifier.size(32.dp).clickable(
                    interactionSource = interaction, indication = null, role = Role.Button,
                    onClick = { commitIdentityExpanded = !commitIdentityExpanded },
                ).semantics {
                    contentDescription = if (commitIdentityExpanded) "收起提交身份" else "展开提交身份"
                    stateDescription = if (commitIdentityExpanded) "已展开" else "已收起"
                }, contentAlignment = Alignment.Center) {
                    Icon(MiuixIcons.Symbol.ExpandMore1.toImageVector(weight = SymbolWeights.Demibold), null,
                        Modifier.size(24.dp).scale(scale), tint = if (commitIdentityExpanded) DictTheme.palette.accent
                        else if (DictTheme.palette.isDark) Color.White else Color.Black)
                }
            }) {
                CloudField("仓库（owner/repo）", profile.repository, enabled) { value ->
                    viewModel.updateUploadProfile { it.copy(repository = value) }
                }
                CloudField("分支（留空使用默认）", profile.branch, enabled) { value ->
                    viewModel.updateUploadProfile { it.copy(branch = value) }
                }
                CloudField("仓库目录", profile.directory, enabled) { value ->
                    viewModel.updateUploadProfile { it.copy(directory = value) }
                }
                // Keep the preceding field and animated gap in one stable, unspaced layout.
                Column(Modifier.fillMaxWidth()) {
                    CloudField("上传黑名单（正则表达式）", profile.uploadBlacklist, enabled,
                        description = "上传黑名单", singleLine = false) { value ->
                        viewModel.updateUploadProfile { it.copy(uploadBlacklist = value) }
                    }
                    blacklistError?.let { CloudHint(it, Modifier.padding(top = 10.dp)) }
                    UploadCommitIdentitySection(visible = commitIdentityExpanded) {
                        CloudHint("提交身份")
                        CloudField("名称", profile.commitName, enabled, description = "提交身份名称") { value ->
                            viewModel.updateUploadProfile { it.copy(commitName = value) }
                        }
                        CloudField("邮箱", profile.commitEmail, enabled, description = "提交身份邮箱") { value ->
                            viewModel.updateUploadProfile { it.copy(commitEmail = value) }
                        }
                        CloudHint("名称和邮箱均留空时使用默认 GitHub bot 身份；仅控制提交信息，不改变 Token 权限。")
                    }
                }
                commitIdentityError?.let { CloudHint(it) }
                if (state.profile.sourceTree.isNotEmpty()) CloudHint("已选择本地文件夹")
                TextButton("上传", enabled = enabled && state.tokenSaved && blacklistError == null && commitIdentityError == null,
                    onClick = viewModel::prepareUpload, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
    directoryPickerPage?.let { source ->
        val path = if (source) state.profile.sourceTree else state.profile.targetTree
        OverlayDialog(show = true, title = if (source) "上传文件夹" else "解压路径",
            summary = if (path.isBlank()) "尚未选择文件夹" else directoryLabel(path),
            onDismissRequest = { directoryPickerPage = null }) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                TextButton("取消", onClick = { directoryPickerPage = null }, modifier = Modifier.weight(1f))
                TextButton("选择文件夹", enabled = enabled,
                    onClick = { directoryPickerPage = null; onPickDirectory(source) }, modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
    deleteTarget?.let { task ->
        OverlayDialog(show = true, title = "删除任务", summary = "删除“${task.displayName}”？", onDismissRequest = { deleteTarget = null }) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton("取消", onClick = { deleteTarget = null }, modifier = Modifier.weight(1f))
                TextButton("删除", enabled = enabled, onClick = {
                    deleteTarget = null
                    if (expandedTaskId == task.id) expandedTaskId = null
                    viewModel.deleteDownloadTask(task.id)
                }, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
    state.upload?.let { preview ->
        OverlayDialog(show = true, title = "确认上传", summary =
            "${if (preview.privateRepository) "私有" else "公开"}仓库 ${state.profile.repository}\n新增 ${preview.added.size} · 修改 ${preview.changed.size}",
            onDismissRequest = { if (!state.busy) viewModel.dismissUpload() }) {
            if (!preview.privateRepository) CloudHint("上传后所有人可见")
            CloudHint("仅提交方案文件；提交可能触发目标仓库工作流。")
            if (preview.conflicts.isNotEmpty()) {
                CloudPaths(preview.conflicts)
                CloudAction(if (conflictConfirmed) "已确认覆盖差异" else "允许覆盖以上差异", !state.busy) { conflictConfirmed = !conflictConfirmed }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton("取消", enabled = !state.busy, onClick = viewModel::dismissUpload, modifier = Modifier.weight(1f))
                TextButton("上传", enabled = !state.busy && (preview.conflicts.isEmpty() || conflictConfirmed),
                    onClick = { viewModel.confirmUpload(conflictConfirmed) }, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
    state.error?.let { message ->
        OverlayDialog(show = true, title = state.errorTitle, summary = message, onDismissRequest = viewModel::dismissError) {
            TextButton("知道了", onClick = viewModel::dismissError, modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColorsPrimary())
        }
    }
}

/** Retain the visibility transition across toggles; only its content leaves after exit. */
@Composable
internal fun UploadCommitIdentitySection(visible: Boolean, content: @Composable ColumnScope.() -> Unit) {
    AnimatedVisibility(visible = visible,
        enter = expandVertically(expandFrom = Alignment.Top),
        exit = shrinkVertically(shrinkTowards = Alignment.Top)) {
        Column(Modifier.fillMaxWidth().padding(top = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

@Composable
private fun DownloadTaskCard(
    task: DownloadTask,
    state: CloudUiState,
    viewModel: CloudViewModel,
    expanded: Boolean,
    enabled: Boolean,
    onToggleExpanded: () -> Unit,
    onDelete: () -> Unit,
) {
    val p = DictTheme.palette
    val downloadEnabled = enabled && state.profile.targetTree.isNotEmpty() && task.url.isNotBlank()
    val requester = remember { BringIntoViewRequester() }
    val interactionSource = remember { MutableInteractionSource() }
    val sinkFeedback = remember { SinkFeedback() }
    LaunchedEffect(expanded) {
        if (expanded) { withFrameNanos { }; requester.bringIntoView() }
    }
    DictCard(Modifier.fillMaxWidth().padding(horizontal = 24.dp).indication(interactionSource, sinkFeedback)) {
        Column(Modifier.fillMaxWidth().animateContentSize().bringIntoViewRequester(requester).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    state = if (task.id in state.selectedDownloadIds) ToggleableState.On else ToggleableState.Off,
                    onClick = { viewModel.toggleDownloadTaskSelection(task.id) }, enabled = enabled,
                    modifier = Modifier.size(44.dp).semantics { contentDescription = "选择任务:${task.id}" },
                    colors = CheckboxDefaults.checkboxColors(checkedBackgroundColor = p.accent, checkedForegroundColor = p.onAccent),
                )
                Column(Modifier.weight(1f).clickable(
                    interactionSource = interactionSource, indication = null, onClick = onToggleExpanded,
                ).semantics { contentDescription = "${if (expanded) "收起任务" else "展开任务"}:${task.id}" }
                    .padding(horizontal = 8.dp)) {
                    Text(task.displayName, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = p.text,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (task.url.isNotEmpty()) Text(task.url.substringBefore('?'), fontSize = 11.sp, color = p.text2,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                IconButton(onClick = { viewModel.downloadTask(task.id) }, enabled = downloadEnabled,
                    modifier = Modifier.semantics {
                        contentDescription = "下载任务:${task.id}"
                        if (!downloadEnabled) disabled()
                    }) {
                    Icon(MiuixIcons.Symbol.Download.toImageVector(weight = SymbolWeights.Medium), null,
                        Modifier.size(20.dp), tint = if (downloadEnabled) p.accent else p.text2)
                }
                IconButton(onClick = { if (enabled) onDelete() }) {
                    Icon(MiuixIcons.Symbol.Delete.toImageVector(), "删除任务:${task.id}", Modifier.size(20.dp), tint = if (enabled) p.text else p.text2)
                }
            }
            state.downloadProgress[task.id]?.let { progress -> DownloadProgress(task.id, progress) }
            if (expanded) {
                CloudField("名称", task.name, enabled, description = "任务名称") { value ->
                    viewModel.updateDownloadTask(task.id) { it.copy(name = value) }
                }
                CloudField("下载链接", task.url, enabled, description = "任务下载链接") { value ->
                    viewModel.updateDownloadTask(task.id) { it.copy(url = value) }
                }
            }
            if (expanded) state.downloadProgress[task.id]?.takeIf { it.phase != DownloadPhase.COMPLETE }?.let { DownloadWriteDetails(it) }
        }
    }
}

@Composable
private fun DownloadProgress(id: String, progress: DownloadTaskProgress) {
    val p = DictTheme.palette
    val label = when (progress.phase) {
        DownloadPhase.QUEUED -> "等待下载"
        DownloadPhase.RESOLVING -> "解析中"
        DownloadPhase.DOWNLOADING -> "下载中"
        DownloadPhase.EXTRACTING -> "解压中"
        DownloadPhase.WRITING -> "写入中"
        DownloadPhase.COMPLETE -> "下载完成"
        DownloadPhase.FAILED -> "失败"
        DownloadPhase.CANCELLED -> "已取消"
        DownloadPhase.NOT_STARTED -> "未开始"
    }
    CloudHint(label)
    val active = progress.phase in setOf(DownloadPhase.RESOLVING, DownloadPhase.DOWNLOADING, DownloadPhase.EXTRACTING, DownloadPhase.WRITING)
    if (active) {
        val total = progress.totalBytes
        val fraction = if (progress.phase == DownloadPhase.DOWNLOADING && total != null && total > 0L)
            (progress.downloadedBytes.toDouble() / total).coerceIn(0.0, 1.0).toFloat() else null
        LinearProgressIndicator(progress = fraction, height = 6.dp,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "下载进度:$id" },
            colors = ProgressIndicatorDefaults.progressIndicatorColors(foregroundColor = p.accent, backgroundColor = p.card2))
    }
    if (active || progress.downloadedBytes > 0) {
        CloudHint("${downloadBytes(progress.downloadedBytes)} / ${progress.totalBytes?.let(::downloadBytes) ?: "总大小未知"}")
    }
    if (progress.message.isNotBlank()) CloudHint(progress.message)
}

@Composable
private fun DownloadWriteDetails(progress: DownloadTaskProgress) {
    if (progress.possiblyIncompletePaths.isNotEmpty()) CloudHint("已写入的文件不会撤销；可能未完整写入的文件请人工核对，勿盲目重试。")
    DownloadResultPaths("已验证写入", progress.completedPaths)
    DownloadResultPaths("可能未完整写入", progress.possiblyIncompletePaths)
    DownloadResultPaths("未开始写入", progress.notStartedPaths)
    DownloadResultPaths("已保护并跳过", progress.skippedPaths)
    DownloadResultPaths("已创建目录", progress.createdDirectories)
}

@Composable
private fun DownloadResultPaths(title: String, paths: List<String>) {
    if (paths.isEmpty()) return
    var page by remember(paths) { mutableIntStateOf(0) }
    val pageCount = (paths.size + 19) / 20
    val current = page.coerceIn(0, pageCount - 1)
    CloudHint("$title（${paths.size}）")
    paths.drop(current * 20).take(20).forEach { CloudHint(it) }
    if (pageCount > 1) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton("上一页", enabled = current > 0, onClick = { page = current - 1 })
        CloudHint("${current + 1} / $pageCount", Modifier.weight(1f))
        TextButton("下一页", enabled = current + 1 < pageCount, onClick = { page = current + 1 })
    }
}

private fun downloadBytes(bytes: Long): String {
    val units = arrayOf("B", "KiB", "MiB", "GiB")
    var value = bytes.coerceAtLeast(0).toDouble()
    var index = 0
    while (value >= 1024 && index < units.lastIndex) { value /= 1024; index++ }
    return if (index == 0) "${bytes.coerceAtLeast(0)} B" else String.format(Locale.ROOT, "%.2f %s", value, units[index])
}

private fun directoryLabel(value: String): String = runCatching {
    val uri = Uri.parse(value)
    Uri.decode(uri.lastPathSegment ?: value).replaceFirst("primary:", "内部存储/")
}.getOrDefault(value)

@Composable
private fun CloudBusyLine(state: CloudUiState, viewModel: CloudViewModel) {
    if (state.busy && !state.loading) Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(state.progress, color = DictTheme.palette.text2, fontSize = 12.sp, modifier = Modifier.weight(1f))
        if (state.cancellable) TextButton("取消", onClick = viewModel::cancel)
    }
}

@Composable
private fun CloudPanel(title: String, topPadding: Dp = 6.dp, bottomPadding: Dp = 6.dp,
    trailingAction: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    DictCard(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = topPadding, bottom = bottomPadding)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (trailingAction == null) {
                Text(title, color = DictTheme.palette.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, modifier = Modifier.weight(1f), color = DictTheme.palette.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                trailingAction()
            }
            content()
        }
    }
}

@Composable
private fun CloudHint(text: String, modifier: Modifier = Modifier) { Text(text, modifier = modifier, fontSize = 12.5.sp, color = DictTheme.palette.text2) }

@Composable
private fun CloudPaths(paths: List<String>) {
    paths.take(10).forEach { CloudHint(it) }
    if (paths.size > 10) CloudHint("另有 ${paths.size - 10} 项")
}

@Composable
private fun CloudAction(text: String, enabled: Boolean, onClick: () -> Unit) {
    TextButton(text = text, onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth())
}

@Composable
private fun CloudField(label: String, value: String, enabled: Boolean, secret: Boolean = false,
    description: String = label, singleLine: Boolean = true, onChange: (String) -> Unit) {
    val p = DictTheme.palette
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        if (label.isNotBlank()) CloudHint(label)
        BasicTextField(value = value, onValueChange = onChange, enabled = enabled, singleLine = singleLine,
            minLines = if (singleLine) 1 else 3,
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text, autoCorrectEnabled = false),
            textStyle = TextStyle(color = p.text, fontSize = 14.sp), cursorBrush = SolidColor(p.accent),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = description }
                .background(p.card2, RoundedCornerShape(12.dp)).padding(12.dp))
    }
}
