package box.dicts.app.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import box.dicts.app.data.AmbiguousFileGroup
import box.dicts.app.data.DictFile
import box.dicts.app.data.FileSortMode
import box.dicts.app.data.ProcessResult
import box.dicts.app.data.ambiguityGroups
import box.dicts.app.ui.components.DictCard
import box.dicts.app.ui.components.DictTopBar
import box.dicts.app.ui.components.LocalBarBackdrop
import box.dicts.app.ui.components.FixedTopScrollPage
import box.dicts.app.ui.components.IconBubble
import box.dicts.app.ui.components.rememberMiuixIndication
import box.dicts.app.ui.theme.DictTheme
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TextFieldDefaults
import top.yukonga.miuix.kmp.icon.MiuixIcons
import box.dicts.app.ui.components.DictGlassIconDropdownMenu as GlassIconDropdownMenu
import top.yukonga.miuix.kmp.glass.GlassPopupAnchor
import top.yukonga.miuix.kmp.glass.GlassPopupSizing
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorContent
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.icon.symbol.ConvertFile
import top.yukonga.miuix.kmp.icon.symbol.DigitalStatistics
import top.yukonga.miuix.kmp.icon.symbol.File
import top.yukonga.miuix.kmp.icon.symbol.Report
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.icon.symbol.Sort2
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.time.LocalDate
import java.time.ZoneId

@Composable
fun ReportScreen(
    result: ProcessResult,
    /** 所有保留会话中的多音字文件组；文件展示会按其所属导入时间筛选。 */
    reportGroups: List<AmbiguousFileGroup>,
    /** 当前词库列表：用于在会话记录缺少时间时回退到词库里的修改时间。 */
    files: List<DictFile>,
    /** 多音字卡片的排序方式，与词库页互不影响。 */
    sortMode: FileSortMode,
    sortDescending: Boolean,
    onOpenFile: (AmbiguousFileGroup) -> Unit,
    onSortDescending: (Boolean) -> Unit,
    onSortMode: (FileSortMode) -> Unit,
    modifier: Modifier = Modifier,
    bottomPadding: Dp = 150.dp,
) {
    val sortMenuAnchor = rememberGlassPopupAnchor()
    var sortMenuOpen by remember { mutableStateOf(false) }
    val backdrop = LocalBarBackdrop.current?.rawBackdrop
    Box(modifier = modifier.fillMaxSize()) {
            FixedTopScrollPage(modifier = Modifier.fillMaxSize(), bottomPadding = bottomPadding, topBar = { DictTopBar("处理详情") }) {
            SmallTitle(
                "统计",
                insideMargin = PaddingValues(start = 34.dp, top = 8.dp, end = 28.dp, bottom = 8.dp),
            )
            StatsGrid(result)
            SmallTitle(
                "报告详情",
                insideMargin = PaddingValues(start = 34.dp, top = 8.dp, end = 28.dp, bottom = 8.dp),
            )
            PolyphonicCard(
                reportGroups = reportGroups,
                files = files,
                sortMode = sortMode,
                sortDescending = sortDescending,
                sortAnchor = sortMenuAnchor,
                onOpenFile = onOpenFile,
                onOpenSortMenu = { sortMenuOpen = true },
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = bottomPadding),
        ) {
            GlassIconDropdownMenu(
                show = sortMenuOpen,
                onDismissRequest = { sortMenuOpen = false },
                anchor = sortMenuAnchor,
                anchorContent = {
                    Icon(
                        MiuixIcons.Symbol.Sort2.toImageVector(weight = SymbolWeights.Regular),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = MiuixTheme.colorScheme.primary,
                    )
                },
                entries = listOf(
                    DropdownEntry(items = listOf(
                        DropdownItem(text = "正序", selected = !sortDescending, onClick = { onSortDescending(false) }),
                        DropdownItem(text = "倒序", selected = sortDescending, onClick = { onSortDescending(true) }),
                    )),
                    DropdownEntry(items = FileSortMode.entries.map { mode ->
                        DropdownItem(text = mode.label, selected = mode == sortMode, onClick = { onSortMode(mode) })
                    }),
                ),
                backdrop = backdrop,
                sizing = GlassPopupSizing(minWidth = 196.dp, maxWidth = 196.dp, safeMargin = 12.dp),
                horizontalAlignment = Alignment.End,
                collapseOnSelection = true,
            )
        }
    }
}
@Composable
private fun StatsGrid(result: ProcessResult) {
    val colors = MiuixTheme.colorScheme
    val stats = listOf(
        Triple(formatNumber(result.totalLines), "处理行数", MiuixIcons.Symbol.DigitalStatistics.toImageVector()),
        Triple(formatNumber(result.pinyinAdded), "补拼音", MiuixIcons.Symbol.File.toImageVector()),
        Triple(formatNumber(result.auxReplaced), "替换辅助码", MiuixIcons.Symbol.ConvertFile.toImageVector()),
        Triple(result.ambiguousCount.toString(), "多音字行数", MiuixIcons.Symbol.Report.toImageVector()),
    )
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        for (row in 0 until 2) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                for (col in 0 until 2) {
                    val (value, label, icon) = stats[row * 2 + col]
                    DictCard(
                        modifier = Modifier.weight(1f).height(96.dp),
                        color = colors.surfaceContainer,
                    ) {
                        Row(
                            modifier = Modifier.fillMaxSize().padding(start = 14.dp, end = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconBubble(icon, size = 34.dp, iconSize = 18.dp, background = colors.tertiaryContainer, tint = colors.onTertiaryContainer)
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text(value, fontSize = 17.sp, lineHeight = 18.sp, fontWeight = FontWeight.Bold, color = colors.onBackground)
                                Spacer(Modifier.height(1.dp))
                                Text(label, fontSize = 10.5.sp, lineHeight = 12.sp, color = colors.onBackgroundVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 多音字分组所属文件的修改时间：与词库页一致 yy-MM-dd HH:mm:ss；0 表示未知，返回 null 由组件省略摘要。 */
private fun formatGroupModified(millis: Long): String? {
    if (millis <= 0L) return null
    return SimpleDateFormat("yy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))
}

@Composable
private fun PolyphonicCard(
    reportGroups: List<AmbiguousFileGroup>,
    files: List<DictFile>,
    sortMode: FileSortMode,
    sortDescending: Boolean,
    sortAnchor: GlassPopupAnchor,
    onOpenFile: (AmbiguousFileGroup) -> Unit,
    onOpenSortMenu: () -> Unit,
) {
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val searchFocusRequester = remember { FocusRequester() }
    var searchVisible by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var today by remember { mutableStateOf(LocalDate.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            val zone = ZoneId.systemDefault()
            val nextDay = LocalDate.now(zone).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            delay((nextDay - System.currentTimeMillis()).coerceAtLeast(1L))
            today = LocalDate.now(zone)
        }
    }
    val zone = ZoneId.systemDefault()
    val recentStart = remember(today, zone) {
        today.minusDays(2).atStartOfDay(zone).toInstant().toEpochMilli()
    }
    val tomorrowStart = remember(today, zone) {
        today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    }
    val importedAtById = remember(files) {
        files.mapNotNull { file -> file.id?.let { it to file.importedAt } }.toMap()
    }
    val groups = remember(reportGroups, importedAtById, recentStart, tomorrowStart) {
        reportGroups.filter { group ->
            val importId = group.fileId.substringBefore('/')
            val importedAt = importedAtById[importId] ?: 0L
            importedAt >= recentStart && importedAt < tomorrowStart
        }
    }
    val entryCount = groups.sumOf { it.entryCount }
    val libraryTimes = remember(files) { files.mapNotNull { f -> f.id?.let { it to f.modifiedAt } }.toMap() }
    // 修改时间优先取会话记录，缺失时回退到词库列表。
    fun modifiedOf(group: AmbiguousFileGroup): Long =
        group.modifiedAt.takeIf { it > 0L } ?: libraryTimes[group.fileId] ?: 0L
    val q = query.trim()
    // 先按搜索词过滤，再按排序方式与方向排列。
    val filtered = if (q.isEmpty()) groups else groups.filter { it.fileName.contains(q, ignoreCase = true) }
    val shown = remember(filtered, sortMode, sortDescending, libraryTimes) {
        val sorted = when (sortMode) {
            FileSortMode.NAME -> filtered.sortedBy { it.fileName.lowercase() }
            FileSortMode.SIZE -> filtered.sortedBy { it.entryCount }
            FileSortMode.MODIFIED -> filtered.sortedBy { modifiedOf(it) }
        }
        if (sortDescending) sorted.asReversed() else sorted
    }
    val colors = MiuixTheme.colorScheme
    val indication = rememberMiuixIndication()
    LaunchedEffect(groups.isEmpty()) {
        if (groups.isEmpty()) {
            searchVisible = false
            query = ""
            focusManager.clearFocus()
            keyboard?.hide()
        }
    }
    LaunchedEffect(searchVisible) {
        if (searchVisible) {
            // 等卡片内搜索行展开后再请求焦点，确保输入法自动弹出。
            delay(155)
            searchFocusRequester.requestFocus()
            keyboard?.show()
        }
    }

    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
        // 标题行与搜索行用 miuix 的过渡规范切换：淡入 + 纵向展开，高度随内容平滑变化。
        AnimatedContent(
            targetState = searchVisible && groups.isNotEmpty(),
            transitionSpec = {
                val entering = fadeIn(tween(150)) + expandVertically(
                    animationSpec = spring(dampingRatio = 0.82f, stiffness = 362.5f),
                    expandFrom = Alignment.Top,
                )
                val leaving = fadeOut(tween(120)) + shrinkVertically(
                    animationSpec = spring(dampingRatio = 0.82f, stiffness = 362.5f),
                    shrinkTowards = Alignment.Top,
                )
                entering togetherWith leaving
            },
            label = "report-search-toggle",
        ) { searching ->
            if (!searching) {
                BasicComponent(
                    modifier = Modifier.height(62.dp),
                    insideMargin = PaddingValues(horizontal = 16.dp, vertical = 15.dp),
                    title = if (groups.isEmpty()) "多音字详情" else "多音字详情 · ${entryCount} 行",
                    onClick = null,
                    endActions = {
                        if (groups.isNotEmpty()) {
                            // 放大镜在左，排序按钮在右。
                            Icon(
                                MiuixIcons.Symbol.Search.toImageVector(),
                                contentDescription = "搜索文件",
                                tint = if (DictTheme.palette.isDark) Color.White else Color.Black,
                                modifier = Modifier.clip(CircleShape)
                                    .clickable(interactionSource = null, indication = indication) { searchVisible = true }
                                    .size(32.dp).padding(8.dp),
                            )
                            Spacer(Modifier.width(2.dp))
                            Row(
                                modifier = Modifier
                                    .glassPopupAnchor(sortAnchor, cornerRadius = 10.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable(interactionSource = null, indication = indication) {
                                        onOpenSortMenu()
                                    }
                                    .padding(horizontal = 6.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        MiuixIcons.Symbol.Sort2.toImageVector(weight = SymbolWeights.Regular),
                                        contentDescription = "排序",
                                        modifier = Modifier.size(18.dp).glassPopupAnchorContent(sortAnchor),
                                        tint = colors.primary,
                                    )
                                }
                            }
                        }
                    },
                )
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth().height(74.dp).padding(start = 18.dp, end = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 尺寸对齐多音字详情页的搜索框：52dp 高、26dp 圆角、14sp、Miuix 默认内边距。
                    TextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.weight(1f).height(52.dp).focusRequester(searchFocusRequester),
                        colors = TextFieldDefaults.textFieldColors(
                            backgroundColor = colors.surfaceContainerHigh,
                            labelColor = colors.onBackgroundVariant,
                            borderColor = colors.primary,
                        ),
                        label = "搜文件名",
                        useLabelAsPlaceholder = true,
                        singleLine = true,
                        cornerRadius = 26.dp,
                        textStyle = MiuixTheme.textStyles.main.copy(fontSize = 14.sp),
                        leadingIcon = {
                            Icon(
                                MiuixIcons.Symbol.Search.toImageVector(),
                                contentDescription = null,
                                modifier = Modifier.padding(start = 16.dp, end = 10.dp).size(17.dp),
                                tint = if (DictTheme.palette.isDark) Color.White else Color.Black,
                            )
                        },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "取消",
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.primary,
                        modifier = Modifier.clip(RoundedCornerShape(10.dp))
                            .clickable(interactionSource = null, indication = indication) {
                                searchVisible = false
                                query = ""
                                focusManager.clearFocus()
                                keyboard?.hide()
                            }
                            .padding(horizontal = 4.dp, vertical = 6.dp),
                    )
                }
            }
        }
        if (groups.isEmpty()) {
            BasicComponent(
                title = if (reportGroups.isEmpty()) "本次处理未发现多音字行" else "近三天内没有可显示的多音字文件",
                titleColor = BasicComponentDefaults.summaryColor(),
            )
            return@Card
        }
        shown.forEachIndexed { index, group ->
            BasicComponent(
                title = group.fileName,
                // 文件下方显示源文件的修改时间：yy-MM-d hh:mm:ss。
                summary = formatGroupModified(modifiedOf(group)),
                onClick = { onOpenFile(group) },
                onClickLabel = "查看多音字",
                startAction = {
                    Icon(MiuixIcons.Symbol.File.toImageVector(), null, Modifier.size(18.dp), tint = colors.onTertiaryContainer)
                },
                endActions = {
                    Text(
                        text = "${group.entryCount} 行",
                        modifier = Modifier.align(Alignment.CenterVertically),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.primary,
                    )
                    Icon(MiuixIcons.Symbol.ChevronForward.toImageVector(weight = SymbolWeights.Medium), null, Modifier.padding(start = 8.dp).size(width = 14.dp, height = 32.dp), tint = colors.onSurfaceContainerHigh)
                },
            )
        }
        when {
            q.isNotEmpty() && shown.isEmpty() -> Text("没有匹配的文件", fontSize = 10.sp, color = colors.onBackgroundVariant, modifier = Modifier.padding(start = 18.dp, top = 10.dp, bottom = 12.dp))
            q.isNotEmpty() -> Text("找到 ${shown.size} 个文件 · ${shown.sumOf { it.entryCount }} 行", fontSize = 10.sp, color = colors.onBackgroundVariant, modifier = Modifier.padding(start = 18.dp, top = 10.dp, bottom = 12.dp))
            groups.size > 1 -> Text("共 ${entryCount} 行 · 涉及 ${groups.size} 个文件", fontSize = 10.sp, color = colors.onBackgroundVariant, modifier = Modifier.padding(start = 18.dp, top = 10.dp, bottom = 12.dp))
        }
    }
}



