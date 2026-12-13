package box.dicts.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.unit.sp
import box.dicts.app.data.DictFile
import box.dicts.app.data.displayTimeMillis
import box.dicts.app.data.FileStatus
import box.dicts.app.data.DictUiState
import box.dicts.app.data.FileSortMode
import box.dicts.app.ui.components.DictCard
import box.dicts.app.ui.components.DictTopBar
import box.dicts.app.ui.components.LocalBarBackdrop
import box.dicts.app.ui.components.DictScaffoldPage
import box.dicts.app.ui.components.GlassScrollableSegmentedTabRow
import box.dicts.app.ui.components.PageBottomSpacing
import box.dicts.app.ui.components.StatusBadge
import box.dicts.app.ui.components.rememberMiuixIndication
import box.dicts.app.ui.theme.DictTheme
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TextFieldDefaults
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.glass.GlassIconButton
import box.dicts.app.ui.components.DictGlassIconDropdownMenu as GlassIconDropdownMenu
import top.yukonga.miuix.kmp.glass.GlassPopupAnchor
import top.yukonga.miuix.kmp.glass.GlassPopupSizing
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorContent
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.icon.symbol.File
import top.yukonga.miuix.kmp.icon.symbol.Ok
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.icon.symbol.More
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// One lazy item contains the filter chips and sort row, before the first file.
private const val LIBRARY_ITEMS_START = 1

@Composable
fun LibScreen(
    state: DictUiState,
    isActive: Boolean,
    onEnterSelection: (String) -> Unit,
    onToggleSelection: (String) -> Unit,
    onSelectAll: () -> Unit,
    onFocusHandled: () -> Unit,
    onSortDescending: (Boolean) -> Unit,
    onSortMode: (FileSortMode) -> Unit,
    modifier: Modifier = Modifier,
    bottomPadding: Dp = 190.dp,
) {
    val p = DictTheme.palette
    val sortMenuAnchor = rememberGlassPopupAnchor()
    val sortButtonSize = 44.dp
    var sortMenuOpen by remember { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var selectedFilter by rememberSaveable { mutableIntStateOf(0) }
    // 只读取当前仍在管理列表、且辅助码分隔符为空的配置；不改动文件的处理快照。
    val specialFormatIds = remember(state.specialProfiles) {
        state.specialProfiles.filter { it.auxiliarySeparator.isEmpty() }.map { it.id }.toSet()
    }
    // 标签 = 全部 + 文件格式 + 处理标记；统一在一行里横向滑动。
    val libraryFilters = remember(specialFormatIds) { buildLibraryFilters(specialFormatIds) }
    val filterLabels = remember(libraryFilters) { libraryFilters.map { it.label } }
    var highlightedId by remember { mutableStateOf<String?>(null) }
    var searchVisible by rememberSaveable { mutableStateOf(false) }
    var searchFocusRequest by remember { mutableIntStateOf(0) }
    var wasActive by remember { mutableStateOf(isActive) }
    val activeState = rememberUpdatedState(isActive)
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val listState = rememberLazyListState()
    fun toggleSearch() {
        if (searchVisible) {
            searchVisible = false
            query = ""
            focusManager.clearFocus()
            keyboard?.hide()
        } else {
            searchVisible = true
            searchFocusRequest += 1
        }
    }
    LaunchedEffect(searchFocusRequest) {
        if (searchFocusRequest == 0) return@LaunchedEffect
        delay(40)
        if (activeState.value && searchVisible) {
            focusRequester.requestFocus()
            keyboard?.show()
        }
    }
    LaunchedEffect(isActive) {
        if (isActive) {
            wasActive = true
        } else if (wasActive) {
            focusManager.clearFocus()
            keyboard?.hide()
            wasActive = false
        }
    }
    LaunchedEffect(state.selectionMode) {
        if (state.selectionMode) {
            sortMenuOpen = false
            searchVisible = false
            query = ""
            focusManager.clearFocus()
            keyboard?.hide()
        }
    }
    val orderedFiles = remember(state.files, state.sortMode) {
        when (state.sortMode) {
            // 已处理项按卡片显示的处理时间排序；未处理项保持源文件修改时间排序。
            FileSortMode.MODIFIED -> state.files.sortedBy { it.processedAt.takeIf { time -> time > 0L } ?: it.modifiedAt }
            FileSortMode.SIZE -> state.files.sortedBy { it.sizeBytes }
            // Compute the lowercase sort key once per file, not for each comparison.
            FileSortMode.NAME -> state.files.map { it to it.name.lowercase() }
                .sortedBy { it.second }
                .map { it.first }
        }
    }
    val visibleFiles = remember(orderedFiles, query, selectedFilter, state.sortDescending, libraryFilters) {
        val noQuery = query.isBlank()
        val spec = libraryFilters.getOrNull(selectedFilter) ?: libraryFilters.first()
        val filtered = if (noQuery && spec === libraryFilters.first()) orderedFiles else orderedFiles.filter { file ->
            (noQuery || file.name.contains(query, ignoreCase = true)) && spec.matches(file)
        }
        if (state.sortDescending) filtered.asReversed() else filtered
    }
    // 只在收到新的定位请求时清一次筛选；否则用户自己选的标签会被反复重置。
    var handledFocusRequest by rememberSaveable { mutableIntStateOf(-1) }
    LaunchedEffect(state.libraryFocusId, state.libraryFocusRequest, isActive, visibleFiles) {
        if (!isActive) return@LaunchedEffect
        val focusId = state.libraryFocusId ?: return@LaunchedEffect
        if (state.libraryFocusRequest == handledFocusRequest) return@LaunchedEffect
        if (query.isNotEmpty() || selectedFilter != 0) {
            // 先恢复成完整列表，下一轮再解析行号。
            query = ""
            selectedFilter = 0
            return@LaunchedEffect
        }
        handledFocusRequest = state.libraryFocusRequest
        val targetIndex = visibleFiles.indexOfFirst { it.id == focusId }
        if (targetIndex >= 0) {
            listState.requestScrollToItem(LIBRARY_ITEMS_START + targetIndex)
            highlightedId = focusId
        }
        onFocusHandled()
    }
    LaunchedEffect(highlightedId) {
        val focusId = highlightedId ?: return@LaunchedEffect
        delay(1600)
        if (highlightedId == focusId) highlightedId = null
    }
    val selectableIds = state.files.mapNotNull { it.id }
    val allSelected = selectableIds.isNotEmpty() && state.selectedFileIds.containsAll(selectableIds)
    Box(modifier = modifier.fillMaxSize()) {
    DictScaffoldPage(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            DictTopBar(
                title = if (state.selectionMode) "选择词库" else "词库",
                badge = if (state.selectionMode) null else "${state.files.size} 个",
                searchActive = searchVisible,
                onSearchClick = if (state.selectionMode) null else ({ toggleSearch() }),
                trailingAction = if (state.selectionMode) null else ({
                    GlassIconButton(
                        onClick = { sortMenuOpen = true },
                        modifier = Modifier.glassPopupAnchor(sortMenuAnchor, cornerRadius = sortButtonSize / 2),
                        size = sortButtonSize,
                    ) {
                        Icon(
                            MiuixIcons.Symbol.More.toImageVector(weight = SymbolWeights.Regular),
                            contentDescription = "排序",
                            modifier = Modifier.size(28.dp).glassPopupAnchorContent(sortMenuAnchor),
                            tint = p.text,
                        )
                    }
                }),
                // 搜索框与分类标签同处顶栏的 bottomContent 槽位：
                // 展开搜索时搜索框紧贴标题下方，分类标签顺延到它下面，两者位置互换。
                bottomContent = {
                    Column {
                        AnimatedVisibility(
                            visible = searchVisible,
                            enter = fadeIn(tween(120)) + expandVertically(tween(170)),
                            exit = fadeOut(tween(90)) + shrinkVertically(tween(130)),
                        ) {
                            Column {
                                Spacer(Modifier.height(12.dp))
                                SearchBar(
                                    query = query,
                                    onQueryChange = { query = it },
                                    focusRequester = focusRequester,
                                )
                                Spacer(Modifier.height(10.dp))
                            }
                        }
                        FilterChips(
                            labels = filterLabels,
                            selected = selectedFilter,
                            onSelect = { selectedFilter = it },
                        )
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            // 正文延伸到顶栏下方：顶栏高度用内容内边距让开，滚动内容仍从玻璃下面经过。
            contentPadding = PaddingValues(
                top = padding.calculateTopPadding(),
                bottom = bottomPadding,
            ),
        ) {
            item(key = "controls") { SortHeader() }
            if (visibleFiles.isEmpty()) {
                item(key = "empty") { EmptyLibraryCard() }
            } else {
                itemsIndexed(
                    items = visibleFiles,
                    key = { index, file -> file.id?.let { "file:$it" } ?: "untracked:$index" },
                    contentType = { _, _ -> "file" },
                ) { index, file ->
                    LibRow(
                        file = file,
                        special = file.hasSpecialMarker(specialFormatIds),
                        first = index == 0,
                        last = index == visibleFiles.lastIndex,
                        selectionMode = state.selectionMode,
                        selected = file.id != null && file.id in state.selectedFileIds,
                        highlighted = file.id != null && file.id == highlightedId,
                        onEnterSelection = onEnterSelection,
                        onToggleSelection = onToggleSelection,
                        onSelectAll = onSelectAll,
                    )
                }
            }
            // 选择模式不显示底部提示：整条摘要只在浏览时出现。
            if (!state.selectionMode) {
                item(key = "summary") {
                    val totalSize = remember(visibleFiles) { formatTotalSize(visibleFiles) }
                    Text(
                        "共 ${visibleFiles.size} 个词库 · 总计 $totalSize",
                        fontSize = 10.5.sp,
                        color = p.text3,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
                    )
                }
            }
            item(key = "bottom-gap") { Spacer(Modifier.height(PageBottomSpacing)) }
        }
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
                        MiuixIcons.Symbol.More.toImageVector(weight = SymbolWeights.Regular),
                        contentDescription = null,
                        modifier = Modifier.size(28.dp),
                        tint = p.accent,
                    )
                },
                entries = listOf(
                    DropdownEntry(items = listOf(
                        DropdownItem(text = "正序", selected = !state.sortDescending, onClick = { onSortDescending(false) }),
                        DropdownItem(text = "倒序", selected = state.sortDescending, onClick = { onSortDescending(true) }),
                    )),
                    DropdownEntry(items = FileSortMode.entries.map { mode ->
                        DropdownItem(text = mode.label, selected = mode == state.sortMode, onClick = { onSortMode(mode) })
                    }),
                ),
                backdrop = LocalBarBackdrop.current?.rawBackdrop,
                sizing = GlassPopupSizing(minWidth = 196.dp, maxWidth = 196.dp, safeMargin = 12.dp),
                horizontalAlignment = Alignment.End,
                collapseOnSelection = true,
            )
        }
    }
}
@Composable
private fun SortHeader() {
    val p = DictTheme.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 34.dp, end = 24.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("全部词库", fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = p.text2)
    }
}

@Composable
private fun SearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    focusRequester: FocusRequester,
) {
    val colors = MiuixTheme.colorScheme
    val focusManager = LocalFocusManager.current
    TextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp)
            .height(52.dp)
            .focusRequester(focusRequester),
        colors = TextFieldDefaults.textFieldColors(
            backgroundColor = colors.surfaceContainerHigh,
            labelColor = colors.onBackgroundVariant,
            borderColor = colors.primary,
        ),
        cornerRadius = 26.dp,
        label = "搜索词库名",
        useLabelAsPlaceholder = true,
        singleLine = true,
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
}

/** 词库页的一个筛选标签：文案 + 命中条件。 */
internal class LibraryFilter(val label: String, val matches: (DictFile) -> Boolean)

/** Also shorten the exact legacy missing-table and cleared-cache hints in already-persisted file records. */
internal fun libraryFileDescription(meta: String): String = meta
    .replace(
        "请先导入辅助码表 · 请重新导入后重试",
        box.dicts.app.data.MISSING_CUSTOM_AUX_TABLE_MESSAGE,
    )
    .replace(
        "处理缓存已清理，请重新导入处理",
        "缓存已清理，请重新导入",
    )
    .replace(
        "处理缓存已清理,请重新导入处理",
        "缓存已清理，请重新导入",
    )

// 只识别 formatSize 生成的前缀；旧记录可能使用整数、本地数字或不同的小数点。
private val fileSizePrefix = Regex("""\p{Nd}+(?:[.,٫]\p{Nd}+)? (?:B|KB|MB)""")

@Composable
internal fun FileDescriptionLine(time: String?, meta: String) {
    val color = DictTheme.palette.text2
    val size = remember(meta) { meta.substringBefore(" · ").takeIf { fileSizePrefix.matches(it) } }
    val fixed = listOfNotNull(time, size).joinToString(" · ")
    val description = if (size == null) meta else meta.substringAfter(" · ", "")
    if (description.isEmpty()) {
        Text(fixed, fontSize = 11.sp, color = color)
        return
    }

    Layout(
        content = {
            if (fixed.isNotEmpty()) {
                Text(fixed, fontSize = 11.sp, color = color)
                Text(" · ", fontSize = 11.sp, color = color, maxLines = 1)
            }
            key(description) {
                Text(
                    description.replace('\n', ' ').replace('\r', ' '),
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    fontSize = 11.sp,
                    color = color,
                    maxLines = 1,
                )
            }
        },
    ) { items, constraints ->
        val width = constraints.maxWidth
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val prefix = if (fixed.isNotEmpty()) items[0].measure(loose) else null
        val separator = if (prefix != null) items[1].measure(loose) else null
        val start = (prefix?.width ?: 0) + (separator?.width ?: 0)
        // 窄屏或多徽标时，若连短说明或最小滑动区域都放不下，仅将说明移到下一行。
        val text = items.last()
        val below = prefix != null && width - start < minOf(48.dp.roundToPx(), text.maxIntrinsicWidth(Constraints.Infinity))
        val x = if (below) 0 else start
        val y = if (below) prefix?.height ?: 0 else 0
        val detail = text.measure(loose.copy(maxWidth = width - x))
        layout(width, maxOf(prefix?.height ?: 0, y + detail.height)) {
            prefix?.placeRelative(0, 0)
            if (!below) separator?.placeRelative(prefix?.width ?: 0, 0)
            detail.placeRelative(x, y)
        }
    }
}

/** 文件沿用导入时的配置关联，但标记条件读取当前管理列表。 */
private fun DictFile.hasSpecialMarker(specialFormatIds: Set<String>): Boolean =
    specialFormat?.let { it.id in specialFormatIds } == true

internal fun buildLibraryFilters(specialFormatIds: Set<String>) = listOf(
    LibraryFilter("全部") { true },
    LibraryFilter("YAML") { it.name.endsWith(".yaml", true) || it.name.endsWith(".yml", true) },
    LibraryFilter("TXT") { it.name.endsWith(".txt", true) },
    LibraryFilter("ZIP") { it.name.endsWith(".zip", true) },
    // 处理标记分类。
    LibraryFilter("拼辅") { it.status == FileStatus.PINYIN_AUX_DONE },
    LibraryFilter("拼音") { it.status == FileStatus.PINYIN_DONE },
    LibraryFilter("辅助码") { it.status == FileStatus.AUX_DONE },
    LibraryFilter("多音字") { it.polyphonicHandled },
    LibraryFilter("特殊") { it.hasSpecialMarker(specialFormatIds) },
    LibraryFilter("删辅") { it.status == FileStatus.AUX_STRIPPED },
    LibraryFilter("取消") { it.status == FileStatus.CANCELLED },
    LibraryFilter("失败") { it.status == FileStatus.FAILED },
)

/** 分类标签轨道：本地移植的 GlassSegmentedTabRow，自绘指示器并保留 miuix 按压动画。 */
@Composable
private fun FilterChips(
    labels: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
) {
    GlassScrollableSegmentedTabRow(
        labels = labels,
        selectedIndex = selected,
        onSelected = onSelect,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun EmptyLibraryCard() {
    DictCard(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp).height(54.dp),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("还没有导入词库", fontSize = 12.5.sp, color = DictTheme.palette.text3)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LibRow(
    file: DictFile,
    special: Boolean,
    first: Boolean,
    last: Boolean,
    selectionMode: Boolean,
    selected: Boolean,
    highlighted: Boolean,
    onEnterSelection: (String) -> Unit,
    onToggleSelection: (String) -> Unit,
    onSelectAll: () -> Unit,
) {
    val p = DictTheme.palette
    val indication = rememberMiuixIndication()
    val interaction = remember { MutableInteractionSource() }
    // Keep the joined card appearance without one GPU layer as tall as the entire list.
    val cap = remember(first, last) {
        val top = if (first) 20.dp else 0.dp
        val bottom = if (last) 20.dp else 0.dp
        if (first || last) Modifier.clip(RoundedCornerShape(top, top, bottom, bottom)) else Modifier
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp)
            .then(cap)
            .background(p.card)
            .then(
                when {
                    highlighted -> Modifier.background(p.tint)
                    selected -> Modifier.background(p.card2)
                    else -> Modifier
                },
            )
            .combinedClickable(
                interactionSource = interaction,
                indication = indication,
                onClick = {
                    if (selectionMode && file.id != null) onToggleSelection(file.id)
                },
                onLongClick = {
                    if (selectionMode) onSelectAll()
                    else file.id?.let(onEnterSelection)
                },
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 54.dp)
                .padding(start = 8.dp, end = 16.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selectionMode) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(if (selected) p.accent else p.card2)
                        .border(1.3.dp, if (selected) p.accent else p.text3, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (selected) {
                        Icon(
                            MiuixIcons.Symbol.Ok.toImageVector(),
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = p.onAccent,
                        )
                    }
                }
                Spacer(Modifier.width(10.dp))
            } else {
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
            }
            Column(Modifier.weight(1f)) {
                Text(file.name, fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = p.text, maxLines = 1)
                Spacer(Modifier.height(4.dp))
                // 取消显示取消时刻，其他状态显示处理完成时刻；未知时不回退。
                val processedTime = file.displayTimeMillis
                val processed = remember(processedTime) { processedTime?.let { formatModified(it) } }
                FileDescriptionLine(time = processed, meta = libraryFileDescription(file.meta))
            }
            if (!selectionMode) {
                Spacer(Modifier.width(8.dp))
                if (special) {
                    // 特殊标记独占状态徽标，不与处理状态或多音字标记叠加。
                    StatusBadge("特殊", highlighted = true)
                } else {
                    // 手动替换过多音字拼音的文件额外带一个标记。
                    if (file.polyphonicHandled) {
                        PolyphonicBadge()
                        Spacer(Modifier.width(6.dp))
                    }
                    // 空文案的状态（如旧记录里的已导出）不渲染徽章。
                    if (file.status.label.isNotEmpty()) {
                        StatusBadge(file.status.label, file.status.highlighted)
                    }
                }
            }
        }
    }
}
/** 已手动替换过多音字拼音的标记。 */
@Composable
private fun PolyphonicBadge() {
    val p = DictTheme.palette
    // 与 StatusBadge 保持一致：同样的高度、圆角、tint 背景与内边距。
    Box(
        modifier = Modifier
            .height(20.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(p.tint)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text("多音字", fontSize = 10.sp, color = p.onTint)
    }
}

/** 列表事件时间：yy-MM-dd HH:mm:ss（取消或处理时刻，0 表示未知）。 */
private fun formatModified(millis: Long): String? {
    if (millis <= 0L) return null
    return SimpleDateFormat("yy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))
}

private fun formatTotalSize(files: List<DictFile>): String {
    val total = files.sumOf { it.sizeBytes }
    return if (total < 1024 * 1024) String.format("%.1f KB", total / 1024.0) else String.format("%.1f MB", total / (1024.0 * 1024.0))
}