package box.dicts.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import kotlinx.coroutines.delay
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import box.dicts.app.data.DictFile
import box.dicts.app.data.displayTimeMillis
import box.dicts.app.data.DictUiState
import box.dicts.app.data.countdownSeconds
import box.dicts.app.data.FileStatus
import box.dicts.app.data.ProcessMode
import box.dicts.app.data.ProcessResult
import box.dicts.app.data.QueueFile
import box.dicts.app.ui.components.DictCard
import box.dicts.app.ui.components.DictTopBar
import box.dicts.app.ui.components.FixedTopScrollPage
import box.dicts.app.ui.components.LocalBarBackdrop
import box.dicts.app.ui.components.SectionHeader
import box.dicts.app.ui.components.SegmentSlider
import box.dicts.app.ui.components.StatusBadge
import box.dicts.app.ui.components.dashedBorder
import box.dicts.app.ui.components.rememberMiuixIndication
import box.dicts.app.ui.theme.DictTheme
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.ProgressIndicatorDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Add
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.icon.symbol.File
import top.yukonga.miuix.kmp.icon.symbol.Starred
import top.yukonga.miuix.kmp.icon.symbol.More
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.glass.GlassIconDropdownMenu
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorContent
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.symbol.toImageVector
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HomeScreen(
    state: DictUiState,
    onSelectMode: (ProcessMode) -> Unit,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onImport: () -> Unit,
    onOpenFile: (String) -> Unit,
    modifier: Modifier = Modifier,
    bottomPadding: Dp = 190.dp,
) {
    var showAllQueue by rememberSaveable { mutableStateOf(false) }
    var queueMenuOpen by remember { mutableStateOf(false) }
    // 每次打开时记录展开状态，关闭动画期间不随队列展开而切换菜单文案。
    var queueMenuExpandedSnapshot by remember { mutableStateOf(false) }
    val queueMenuAnchor = rememberGlassPopupAnchor()
    val queueMenuInteraction = remember { MutableInteractionSource() }
    val showQueueBlock = state.queueFiles.isNotEmpty()
    LaunchedEffect(state.selectedTab, showQueueBlock) {
        if (state.selectedTab != 0 || !showQueueBlock) queueMenuOpen = false
    }
    val queueMenuEntries = remember(state.queueFiles.size, queueMenuExpandedSnapshot, state.canContinueQueue, onStart, onCancel) {
        listOf(
            homeQueueMenuEntry(
                queueSize = state.queueFiles.size,
                showAll = queueMenuExpandedSnapshot,
                canContinue = state.canContinueQueue,
                onContinue = onStart,
                onShowAllChange = {
                    showAllQueue = it
                    queueMenuOpen = false
                },
                onCancel = onCancel,
            ),
        )
    }
    Box(modifier = modifier.fillMaxSize()) {
        FixedTopScrollPage(modifier = Modifier.fillMaxSize(), bottomPadding = bottomPadding, topBar = { HomeHeader() }) {
            Spacer(Modifier.height(12.dp))
            HomeStats(state)
            Spacer(Modifier.height(14.dp))
            ImportCard(onImport)
            Spacer(Modifier.height(14.dp))
            HomeStatusCard(state)
            AnimatedVisibility(
                visible = showQueueBlock,
                enter = fadeIn(tween(180)) + expandVertically(
                    animationSpec = tween(220),
                    expandFrom = Alignment.Top,
                ),
                exit = fadeOut(tween(120)) + shrinkVertically(
                    animationSpec = tween(180),
                    shrinkTowards = Alignment.Top,
                ),
            ) {
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(start = 34.dp, end = 34.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(if (state.queuePaused) "等待继续" else "排队中", fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = DictTheme.palette.text2)
                        Spacer(Modifier.weight(1f))
                        // 只保留点击目标和弹窗锚点，不绘制按压/保持按下时的灰色遮罩。
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .glassPopupAnchor(queueMenuAnchor, cornerRadius = 22.dp)
                                .clickable(
                                    interactionSource = queueMenuInteraction,
                                    indication = null,
                                    role = Role.Button,
                                ) {
                                    if (queueMenuOpen) {
                                        queueMenuOpen = false
                                    } else {
                                        queueMenuExpandedSnapshot = showAllQueue
                                        queueMenuOpen = true
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                MiuixIcons.Symbol.More.toImageVector(),
                                contentDescription = "队列操作",
                                modifier = Modifier.size(22.dp).glassPopupAnchorContent(queueMenuAnchor),
                                tint = DictTheme.palette.text2,
                            )
                        }
                    }
                    QueueCard(
                        queue = state.queueFiles,
                        showAll = showAllQueue,
                        paused = state.queuePaused,
                    )
                }
            }
            SectionHeader("处理方式")
            ModeSegments(state.processMode, onSelectMode)
            Spacer(Modifier.height(16.dp))
            AuxQuickRow(state.auxType.label)

            SectionHeader("最近使用")
            val recent = remember(state.files) {
                state.files.asSequence().filter { it.status != FileStatus.PENDING }.take(3).toList()
            }
            RecentCard(recent, onOpenFile)
        }
        // 在正文录制层之外显示菜单，玻璃只采样页面，不采样弹窗自身。
        Box(Modifier.fillMaxSize().padding(bottom = bottomPadding)) {
            GlassIconDropdownMenu(
                show = queueMenuOpen && showQueueBlock && state.selectedTab == 0,
                onDismissRequest = { queueMenuOpen = false },
                anchor = queueMenuAnchor,
                anchorContent = {
                    Icon(
                        MiuixIcons.Symbol.More.toImageVector(),
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                        tint = DictTheme.palette.text2,
                    )
                },
                entries = queueMenuEntries,
                backdrop = LocalBarBackdrop.current?.rawBackdrop,
                collapseOnSelection = true,
            )
        }
    }
}

/** 菜单文案使用本次打开时的快照；点击只改变队列，下次打开才更新文案。 */
internal fun homeQueueMenuEntry(
    queueSize: Int,
    showAll: Boolean,
    onShowAllChange: (Boolean) -> Unit,
    onCancel: () -> Unit,
    canContinue: Boolean = false,
    onContinue: () -> Unit = {},
): DropdownEntry = DropdownEntry(
    items = buildList {
        if (queueSize > 3) {
            add(
                DropdownItem(
                    text = if (showAll) "收起" else "显示全部",
                    onClick = { onShowAllChange(!showAll) },
                ),
            )
        }
        if (canContinue) add(DropdownItem(text = "继续处理", onClick = onContinue))
        add(DropdownItem(text = "取消处理", onClick = onCancel))
    },
)

@Composable
private fun HomeHeader() {
    DictTopBar(
        title = "DictsBox",
        subtitle = "词库离线处理",
    )
}

@Composable
private fun HomeStats(state: DictUiState) {
    val p = DictTheme.palette
    val processedCount = remember(state.files) { state.files.count { it.hasOutput } }
    val stats = listOf(
        "${state.files.size} 个" to "词库总数",
        "$processedCount 个" to "已处理",
        formatNumber(state.processedPinyin) to "累计补拼音",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        stats.forEach { (value, label) ->
            DictCard(
                modifier = Modifier
                    .weight(1f)
                    .height(64.dp),
                color = p.card2,
            ) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(value, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = p.text)
                    Spacer(Modifier.height(2.dp))
                    Text(label, fontSize = 10.sp, color = p.text2)
                }
            }
        }
    }
}

@Composable
private fun ImportCard(onImport: () -> Unit) {
    val p = DictTheme.palette
    val indication = rememberMiuixIndication()
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp)
            .height(96.dp)
            .clip(RoundedCornerShape(20.dp))
            .dashedBorder(p.dash, 1.3.dp, 20.dp)
            .clickable(
                interactionSource = interaction,
                indication = indication,
            ) { onImport() },
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 22.dp, end = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(p.tint),
                contentAlignment = Alignment.Center,
            ) {
                Icon(MiuixIcons.Symbol.Add.toImageVector(), contentDescription = null, modifier = Modifier.size(17.dp), tint = p.onTint)
            }
            Spacer(Modifier.width(14.dp))
            Column {
                Text("导入词库", fontSize = 15.5.sp, fontWeight = FontWeight.Bold, color = p.text)
                Spacer(Modifier.height(4.dp))
                Text("YAML · TXT · ZIP", fontSize = 11.sp, color = p.text2)
            }
        }
    }
}

@Composable
private fun HomeStatusCard(state: DictUiState) {
    val p = DictTheme.palette
    val result = state.result
    val active = state.processing
    val progress = if (active) state.progress.coerceIn(0f, 1f) else 0f
    val percent = (progress * 100).toInt()
    var remainingSeconds by remember { mutableIntStateOf(0) }
    LaunchedEffect(active, state.estimatedSeconds, state.estimateUpdatedAt) {
        while (true) {
            remainingSeconds = if (active) countdownSeconds(
                state.estimatedSeconds, state.estimateUpdatedAt, SystemClock.elapsedRealtime(),
            ) else 0
            if (!active || state.estimateUpdatedAt == 0L || remainingSeconds == 0) break
            delay(1_000L)
        }
    }
    val animatedProgress by animateFloatAsState(
        targetValue = progress,
        animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
        label = "processing-progress",
    )
    DictCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp)
            .height(96.dp),
    ) {
        Column(Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(60.dp)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(p.tint),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (active) MiuixIcons.Symbol.File.toImageVector() else MiuixIcons.Symbol.Add.toImageVector(),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = p.onTint,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Text(if (active) "正在处理" else if (state.queuePaused && state.queueFiles.isNotEmpty()) "等待继续处理" else "待导入词库", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = p.text)
                Spacer(Modifier.weight(1f))
                Text("${formatNumber(if (active) result.totalLines else 0)} 行", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = p.accent)
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(p.card2),
            ) {
                if (animatedProgress > 0.001f) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        progress = animatedProgress,
                        colors = ProgressIndicatorDefaults.progressIndicatorColors(
                            foregroundColor = p.accent,
                            backgroundColor = p.card2,
                        ),
                    )
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(30.dp)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (active) {
                        if (state.estimateUpdatedAt > 0L) "当前文件预计用时 ${formatEstimatedDuration(remainingSeconds)}" else "当前文件预计用时计算中…"
                    } else if (state.queuePaused && state.queueFiles.isNotEmpty()) "请在队列菜单中点击“继续处理”" else "导入词库后自动排队处理",
                    fontSize = 10.5.sp,
                    color = p.text2,
                )
                Spacer(Modifier.weight(1f))
                Text("$percent%", fontSize = 10.5.sp, color = p.accent)
            }
        }
    }
}

@Composable
private fun ModeSegments(selected: ProcessMode, onSelect: (ProcessMode) -> Unit) {
    val modes = ProcessMode.entries
    SegmentSlider(
        items = modes.map { it.title },
        selectedIndex = modes.indexOf(selected).coerceAtLeast(0),
        onSelect = { index -> onSelect(modes[index]) },
        modifier = Modifier.padding(horizontal = 24.dp),
    )
}

@Composable
private fun AuxQuickRow(value: String) {
    val p = DictTheme.palette
    DictCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp)
            .height(54.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 13.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(p.tint),
                contentAlignment = Alignment.Center,
            ) {
                Icon(MiuixIcons.Symbol.Starred.toImageVector(), contentDescription = null, modifier = Modifier.size(18.dp), tint = p.onTint)
            }
            Spacer(Modifier.width(11.dp))
            Text("辅助码", fontSize = 14.5.sp, color = p.text)
            Spacer(Modifier.weight(1f))
            Text(value, fontSize = 13.sp, color = p.accent)
        }
    }
}

@Composable
private fun QueueCard(queue: List<QueueFile>, showAll: Boolean, paused: Boolean) {
    val visible = if (showAll) queue else queue.take(3)
    DictCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp)
            .height((maxOf(visible.size, 1) * 52).dp)
                ) {
        Column(Modifier.fillMaxSize()) {
            visible.forEachIndexed { index, file ->
                key(file.id) {
                    QueueRow(file.name, index + 1, file.processing, paused, index == visible.lastIndex)
                }
            }
        }
    }
}

@Composable
private fun QueueRow(name: String, position: Int, processing: Boolean, paused: Boolean, last: Boolean) {
    val p = DictTheme.palette
    Box(Modifier.fillMaxWidth().height(52.dp)) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 8.dp, end = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(p.tint),
                contentAlignment = Alignment.Center,
            ) {
                Text(position.toString(), fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = p.onTint)
            }
            Spacer(Modifier.width(10.dp))
            Text(
                name,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = p.text,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .height(21.dp)
                    .clip(RoundedCornerShape(10.5.dp))
                    .background(p.card2)
                    .padding(horizontal = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(if (processing) "处理中" else if (paused) "待继续" else "排队中", fontSize = 10.5.sp, color = p.text2)
            }
        }
    }
}

@Composable
private fun RecentCard(files: List<DictFile>, onOpenFile: (String) -> Unit) {
    val p = DictTheme.palette
    DictCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp)
            .height((maxOf(files.size, 1) * 54).dp)
                ) {
        if (files.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("暂无处理记录", fontSize = 12.5.sp, color = p.text3)
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                files.forEachIndexed { index, file ->
                    key(file.id ?: index) {
                        RecentRow(
                            name = file.name,
                            meta = libraryFileDescription(file.meta),
                            // 取消显示取消时刻，其他状态显示处理完成时刻；未知时不回退。
                            processedAt = file.displayTimeMillis,
                            status = file.status,
                            last = index == files.lastIndex,
                            onClick = { file.id?.let(onOpenFile) },
                        )
                    }
                }
            }
        }
    }
}

internal fun recentBadge(status: FileStatus): Pair<String, Boolean>? = when (status) {
    FileStatus.CANCELLED -> "取消" to false
    FileStatus.EXPORTED, FileStatus.PINYIN_AUX_DONE, FileStatus.AUX_DONE, FileStatus.AUX_STRIPPED, FileStatus.PINYIN_DONE -> "处理完成" to true
    FileStatus.FAILED -> "失败" to false
    FileStatus.PENDING -> null
}

@Composable
private fun RecentRow(
    name: String,
    meta: String,
    processedAt: Long?,
    status: FileStatus,
    last: Boolean,
    onClick: () -> Unit,
) {
    val p = DictTheme.palette
    val indication = rememberMiuixIndication()
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp)
            .clickable(
                interactionSource = interaction,
                indication = indication,
            ) { onClick() },
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 8.dp, end = 17.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(p.tint),
                contentAlignment = Alignment.Center,
            ) {
                Icon(MiuixIcons.Symbol.File.toImageVector(), contentDescription = null, modifier = Modifier.size(18.dp), tint = p.onTint)
            }
            Spacer(Modifier.width(12.dp))
            Column {
                Text(name, fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = p.text)
                Spacer(Modifier.height(4.dp))
                // 时间放在状态文案前面，与词库页同格式 yy-MM-dd HH:mm:ss；未知时不显示。
                Row(verticalAlignment = Alignment.CenterVertically) {
                    formatModifiedTime(processedAt)?.let { time ->
                        Text(time, fontSize = 11.sp, color = p.text2)
                        Text(" · ", fontSize = 11.sp, color = p.text2)
                    }
                    Text(meta, fontSize = 11.sp, color = p.text2)
                }
            }
            Spacer(Modifier.weight(1f))
            recentBadge(status)?.let { (label, highlighted) ->
                StatusBadge(label, highlighted)
                Spacer(Modifier.width(8.dp))
            }
            Icon(
                MiuixIcons.Symbol.ChevronForward.toImageVector(weight = SymbolWeights.Medium),
                contentDescription = null,
                modifier = Modifier.size(width = 14.dp, height = 32.dp),
                tint = p.text3,
            )
        }
    }
}

/** 首页最近使用的事件时间：yy-MM-dd HH:mm:ss；取消或处理时刻未知时不显示。 */
private fun formatModifiedTime(millis: Long?): String? {
    if (millis == null || millis <= 0L) return null
    return SimpleDateFormat("yy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))
}

internal fun formatEstimatedDuration(seconds: Int): String = when {
    seconds <= 0 -> "0s"
    seconds < 60 -> "${seconds}s"
    else -> "${seconds / 60}m${seconds % 60}s"
}

fun formatNumber(value: Int): String {
    val s = value.toString()
    val sb = StringBuilder()
    s.forEachIndexed { index, c ->
        if (index > 0 && (s.length - index) % 3 == 0) sb.append(',')
        sb.append(c)
    }
    return sb.toString()
}