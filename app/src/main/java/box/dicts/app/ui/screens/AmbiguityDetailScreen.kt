package box.dicts.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import box.dicts.app.data.AmbiguousEntry
import box.dicts.app.data.AmbiguousFileGroup
import box.dicts.app.data.AmbiguousDetailPage
import box.dicts.app.data.withReadingOverrides
import box.dicts.app.data.replacementLabel
import box.dicts.app.data.stripAuxiliaryCodesFromPinyin
import box.dicts.app.data.neutralTonePinyin
import box.dicts.app.data.neutralToneAlternatives
import box.dicts.app.data.pinyinTokenIndicesForHanCharacters
import kotlinx.coroutines.CancellationException
import box.dicts.app.ui.components.DictTopBar
import box.dicts.app.ui.components.LocalDictTopBarScrollBehavior
import box.dicts.app.ui.theme.DictTheme
import box.dicts.app.ui.components.FixedTopPage
import box.dicts.app.ui.components.rememberMiuixIndication
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.FloatingActionButton
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TextFieldDefaults
import top.yukonga.miuix.kmp.basic.TopAppBarState
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.icon.symbol.Close2
import top.yukonga.miuix.kmp.icon.symbol.File
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.glass.GlassMotion
import top.yukonga.miuix.kmp.theme.MiuixTheme

private const val DETAIL_PAGE_SIZE = 200

@Composable
fun AmbiguityDetailScreen(
    group: AmbiguousFileGroup,
    isActive: Boolean,
    onBack: () -> Unit,
    onLoadPage: suspend (String, Int, Int, String) -> AmbiguousDetailPage,
    /** 替换模式点读音时调用：把该读音写回输出文件对应行。返回是否成功。 */
    onReplaceReading: suspend (line: Int, syllableIndex: Int, reading: String, replacementValue: String?, expectedValue: String?, expectedWord: String?, toneChange: Boolean) -> Boolean,
    alignFlypy: Boolean = false,
    auxiliarySeparator: String = "",
    modifier: Modifier = Modifier,
) {
    // 普通多音字页替换常驻；长按进入变调模式。
    var toneMode by remember(group.fileId) { mutableStateOf(false) }
    var toneModeSourcePinyin by remember(group.fileId) { mutableStateOf(emptyMap<Int, String>()) }
    var flypyReplaceMode by remember(group.fileId) { mutableStateOf(false) }
    val replaceMode = !alignFlypy || flypyReplaceMode
    var query by remember { mutableStateOf("") }
    var searchVisible by remember { mutableStateOf(false) }
    var wasActive by remember { mutableStateOf(isActive) }
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    fun toggleSearch() {
        if (searchVisible) {
            searchVisible = false
            query = ""
            focusManager.clearFocus()
            keyboard?.hide()
        } else {
            searchVisible = true
        }
    }
    LaunchedEffect(searchVisible, isActive) {
        if (searchVisible && isActive) {
            // 等搜索框的展开动画完成后再请求焦点，确保输入法能自动弹出。
            delay(220)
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
    val q = query.trim()
    var pageIndex by remember(group.fileId, q) { mutableIntStateOf(0) }
    var shown by remember(group.fileId, q, pageIndex) { mutableStateOf(emptyList<AmbiguousEntry>()) }
    val offsets = remember(group.fileId, q) { mutableStateListOf(0) }
    var nextOffset by remember(group.fileId, q, pageIndex) { mutableStateOf<Int?>(null) }
    var loading by remember(group.fileId, q, pageIndex) { mutableStateOf(true) }
    var loadError by remember(group.fileId, q, pageIndex) { mutableStateOf<String?>(null) }
    var refreshVersion by remember(group.fileId, q) { mutableIntStateOf(0) }
    var previewOverrides by remember(group.fileId) { mutableStateOf(emptyMap<String, String>()) }
    LaunchedEffect(group, q, pageIndex, refreshVersion) {
        loading = true
        loadError = null
        try {
            val offset = offsets[pageIndex]
            val loaded = if (group.summary != null) {
                if (q.isNotEmpty()) delay(150)
                onLoadPage(group.fileId, offset, DETAIL_PAGE_SIZE, q)
            } else {
                val numeric = q.isNotEmpty() && q.all(Char::isDigit)
                val exact = q.drop(1).takeIf { q.startsWith("l", true) && it.isNotEmpty() && it.all(Char::isDigit) }
                val rows = group.entries.withReadingOverrides(previewOverrides, alignFlypy).filter { entry ->
                    entry.message.contains(q, true) || entry.pinyin.contains(q, true) ||
                        entry.readings.any { reading -> reading.character.contains(q) || reading.used.contains(q, true) ||
                            reading.others.any { it.contains(q, true) } } ||
                        (numeric && entry.line.toString().contains(q)) || entry.line.toString() == exact
                }
                AmbiguousDetailPage(rows.drop(offset).take(DETAIL_PAGE_SIZE),
                    (offset + DETAIL_PAGE_SIZE).takeIf { it < rows.size })
            }
            shown = loaded.entries
            nextOffset = loaded.nextOffset
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loadError = "明细读取失败：" + (e.message ?: "文件已移除或不可读")
        } finally {
            loading = false
        }
    }
    LaunchedEffect(shown, toneMode) {
        if (toneMode) {
            val missing = shown.asSequence()
                .filterNot { toneModeSourcePinyin.containsKey(it.line) }
                .associate { it.line to it.pinyin }
            if (missing.isNotEmpty()) toneModeSourcePinyin = toneModeSourcePinyin + missing
        }
    }
    val listState = rememberLazyListState()
    LaunchedEffect(q, pageIndex) {
        if (listState.layoutInfo.totalItemsCount > 0) listState.scrollToItem(0)
    }
    val scope = rememberCoroutineScope()
    // 右下角翻页按钮的显示条件：不在顶部显示「回到顶部」，不在底部显示「翻到底部」。
    val notAtTop by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            info.visibleItemsInfo.isNotEmpty() &&
                (info.visibleItemsInfo.first().index > 0 || listState.firstVisibleItemScrollOffset > 0)
        }
    }
    val notAtBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull() ?: return@derivedStateOf false
            val viewportHeight = info.viewportEndOffset - info.viewportStartOffset
            last.index < info.totalItemsCount - 1 || last.offset + last.size > viewportHeight - 1
        }
    }

    FixedTopPage(
        modifier = modifier,
        topBar = {
            DictTopBar(
                title = if (alignFlypy) "小鹤双拼详情" else "多音字详情",
                onBack = onBack,
                badge = null,
                searchActive = searchVisible,
                onSearchClick = { toggleSearch() },
                bottomContent = {
                    Column {
                        AnimatedVisibility(
                            visible = searchVisible,
                            enter = fadeIn(tween(120)) + expandVertically(tween(170)),
                            exit = fadeOut(tween(90)) + shrinkVertically(tween(130)),
                        ) {
                            Column {
                                Spacer(Modifier.height(16.dp))
                                SearchField(query, { query = it }, focusRequester, alignFlypy)
                            }
                        }
                        if (shown.isNotEmpty() && (pageIndex > 0 || nextOffset != null)) {
                        // 左右两侧各占一半剩余宽度，中间的页码才会真正居中。
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                if (pageIndex > 0) {
                                    Text(
                                        "上一页",
                                        modifier = Modifier.clickable(enabled = !loading) { pageIndex-- },
                                        color = MiuixTheme.colorScheme.primary,
                                    )
                                }
                            }
                            Text(
                                "第 " + (pageIndex + 1) + " 页",
                                fontSize = 11.sp,
                                color = MiuixTheme.colorScheme.onBackgroundVariant,
                                textAlign = TextAlign.Center,
                            )
                            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                                val next = nextOffset
                                if (next != null) {
                                    Text("下一页", modifier = Modifier.clickable(enabled = !loading) {
                                        if (pageIndex + 1 == offsets.size) offsets.add(next)
                                        pageIndex++
                                    }, color = MiuixTheme.colorScheme.primary)
                                }
                            }
                        }
                        }
                    }
                },
            )
        },
    ) { contentPadding ->
        // 必须在 FixedTopPage 的 content 内读取：ScrollBehavior 由 FixedTopPage 内部的
        // CompositionLocalProvider 提供，在函数开头读只会拿到默认值 null。
        val topBarScrollBehavior = LocalDictTopBarScrollBehavior.current
        Column(Modifier.weight(1f).fillMaxWidth()) {
            Box(
                Modifier.weight(1f).fillMaxWidth(),
            ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().clipToBounds(),
                    contentPadding = PaddingValues(
                        top = contentPadding.calculateTopPadding(),
                        bottom = 24.dp,
                    ),
                    overscrollEffect = null,
                ) {
                    item(key = "top-spacing", contentType = "top-spacing") {
                        Spacer(Modifier.height(16.dp))
                    }
                    if (shown.isEmpty()) {
                        item(key = "empty", contentType = "empty-state") {
                            Card(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp).height(72.dp),
                                insideMargin = PaddingValues(0.dp),
                            ) {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    Text(if (loading) "读取中…" else loadError ?: "没有匹配的行", fontSize = 12.5.sp, color = MiuixTheme.colorScheme.onBackgroundVariant)
                                }
                            }
                        }
                    } else {
                        item(key = "file:${group.fileId}", contentType = "file-header") {
                            Surface(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                                shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp, bottomStart = 0.dp, bottomEnd = 0.dp),
                                color = MiuixTheme.colorScheme.surfaceContainer,
                                contentColor = MiuixTheme.colorScheme.onSurfaceContainer,
                            ) {
                                Column {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Card(
                                            modifier = Modifier.size(30.dp),
                                            cornerRadius = 9.dp,
                                            insideMargin = PaddingValues(0.dp),
                                            colors = CardDefaults.defaultColors(
                                                color = MiuixTheme.colorScheme.tertiaryContainer,
                                                contentColor = MiuixTheme.colorScheme.onTertiaryContainer,
                                            ),
                                        ) {
                                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                                Icon(MiuixIcons.Symbol.File.toImageVector(), null, Modifier.size(16.dp), tint = MiuixTheme.colorScheme.onTertiaryContainer)
                                            }
                                        }
                                        Spacer(Modifier.width(10.dp))
                                        Text(
                                            text = group.fileName,
                                            modifier = Modifier.weight(1f),
                                            fontSize = 13.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = MiuixTheme.colorScheme.onBackground,
                                            maxLines = 1,
                                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(12.dp))
                                                .background(MiuixTheme.colorScheme.tertiaryContainer)
                                                .padding(horizontal = 8.dp, vertical = 4.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = group.entryCount.toString() + " 行",
                                                fontSize = 11.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = MiuixTheme.colorScheme.onTertiaryContainer,
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        itemsIndexed(
                            items = shown,
                            key = { _, entry -> "line:${group.fileId}:${entry.line}" },
                            contentType = { _, _ -> "polyphonic-line" },
                        ) { index, entry ->
                            DetailEntryRow(
                                entry,
                                last = index == shown.lastIndex,
                                replaceMode = replaceMode,
                                toneMode = toneMode,
                                toneModeSourcePinyin = toneModeSourcePinyin[entry.line] ?: entry.pinyin,
                                alignFlypy = alignFlypy,
                                auxiliarySeparator = auxiliarySeparator,
                                onLongPress = {
                                    if (alignFlypy) {
                                        flypyReplaceMode = true
                                    } else if (!toneMode) {
                                        toneModeSourcePinyin = shown.associate { it.line to it.pinyin }
                                        toneMode = true
                                    }
                                },
                                onReplaceReading = { line, index, reading, replacementValue, expectedValue, expectedWord, toneChange ->
                                    val updated = onReplaceReading(line, index, reading, replacementValue, expectedValue, expectedWord, toneChange)
                                    if (updated) {
                                        if (group.summary == null) {
                                            previewOverrides = previewOverrides + ("$line:$index" to reading)
                                        }
                                        refreshVersion++
                                    }
                                    updated
                                },
                                modifier = Modifier.padding(horizontal = 24.dp),
                            )
                        }
                    }
                }
                DetailJumpButtons(
                    listState = listState,
                    notAtTop = notAtTop,
                    notAtBottom = notAtBottom,
                    modeButtonVisible = if (alignFlypy) flypyReplaceMode else toneMode,
                    modeButtonDescription = if (alignFlypy) "退出替换模式" else "退出变调模式",
                    onExitMode = {
                        if (alignFlypy) {
                            flypyReplaceMode = false
                        } else {
                            toneMode = false
                            toneModeSourcePinyin = emptyMap()
                        }
                    },
                    onJumpTop = {
                        scope.launch {
                            // 上滚期间保持顶栏折叠，避免标题跟着程序化滚动提前展开；
                            // 滚到顶部（上箭头消失的位置）后再恢复展开标题。
                            holdTopBar(topBarScrollBehavior?.state, collapse = true) {
                                listState.animateScrollToItem(0)
                            }
                            syncTopBar(topBarScrollBehavior?.state, collapse = false)
                        }
                    },
                    onJumpBottom = {
                        // 只滚到本页底部，不自动翻页：翻页交给顶栏「下一页」，避免滚动完立刻跳页。
                        scope.launch {
                            val lastIndex = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                            val scrollable = listState.canScrollBackward || listState.canScrollForward
                            if (scrollable) {
                                holdTopBar(topBarScrollBehavior?.state, collapse = true) {
                                    listState.animateScrollToItem(lastIndex)
                                }
                            } else {
                                listState.animateScrollToItem(lastIndex)
                            }
                        }
                    },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        // 保留原有右侧悬浮位置，不随分页行移到顶栏而改变。
                        // 额外 6dp 是 FAB 阴影绘制边距，抵消后保持圆形按钮的视觉位置不变。
                        .padding(end = 42.dp, bottom = 61.dp),
                )
            }
        }
    }
}
/**
 * 在 [block]（通常是滚动动画）执行期间，每帧把顶栏压到目标折叠态。
 *
 * 程序化滚动不派发 nestedScroll，顶栏不会自己跟随；而只在开始或结束时设一次
 * `heightOffset` 又会被顶栏自身的测量与回弹改写，所以这里逐帧重申目标值。
 * [block] 结束后再落一次最终状态，避免最后一帧被覆盖。
 */
private suspend fun holdTopBar(state: TopAppBarState?, collapse: Boolean, block: suspend () -> Unit) {
    if (state == null) {
        block()
        return
    }
    val target = { if (collapse) state.heightOffsetLimit else 0f }
    coroutineScope {
        val holder = launch {
            while (isActive) {
                state.heightOffset = target()
                withFrameNanos { }
            }
        }
        try {
            block()
        } finally {
            holder.cancel()
        }
    }
    // 落一次最终状态，避免最后一帧被顶栏自身改写。
    state.heightOffset = target()
    if (!collapse) state.contentOffset = 0f
}

/**
 * 程序化滚动后同步顶栏折叠状态。
 *
 * Miuix 顶栏的折叠量只由 ScrollBehavior 的 nestedScrollConnection 累加，
 * 而 animateScrollToItem 不会派发 nested scroll 事件，所以必须手动补齐，
 * 否则列表动了、顶栏高度不变，大标题会卡在原地。
 */
private suspend fun syncTopBar(state: TopAppBarState?, collapse: Boolean, animate: Boolean = true) {
    if (state == null) return
    val target = if (collapse) state.heightOffsetLimit else 0f
    if (state.heightOffset != target) {
        if (animate) {
            androidx.compose.animation.core.animate(
                initialValue = state.heightOffset,
                targetValue = target,
                animationSpec = tween(240),
            ) { value, _ ->
                state.heightOffset = value
            }
        } else {
            state.heightOffset = target
        }
    }
    if (!collapse) state.contentOffset = 0f
}

/** 右下角单个悬浮按钮：按最近滚动方向指向顶部或底部，点击跳到对应一端。 */
@Composable
private fun DetailJumpButtons(
    listState: LazyListState,
    notAtTop: Boolean,
    notAtBottom: Boolean,
    modeButtonVisible: Boolean,
    modeButtonDescription: String,
    onExitMode: () -> Unit,
    onJumpTop: () -> Unit,
    onJumpBottom: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = DictTheme.palette
    // 只根据首项索引/偏移的实际变化判断方向，避免 LazyListState 的瞬时方向标记
    // 在滑动过程中反复跳变，导致箭头重复旋转。
    var lastScrolledDown by remember { mutableStateOf(true) }
    LaunchedEffect(listState) {
        var previousIndex = listState.firstVisibleItemIndex
        var previousOffset = listState.firstVisibleItemScrollOffset
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
            .collect { (index, offset) ->
                val movedDown = index > previousIndex ||
                    (index == previousIndex && offset > previousOffset)
                val movedUp = index < previousIndex ||
                    (index == previousIndex && offset < previousOffset)
                if (movedDown) lastScrolledDown = true
                else if (movedUp) lastScrolledDown = false
                previousIndex = index
                previousOffset = offset
            }
    }
    // 页面中段按最近一次滚动方向决定指向；到顶/到底后强制指向仍可前往的一端。
    val jumpToTop = when {
        !notAtTop -> false
        !notAtBottom -> true
        else -> !lastScrolledDown
    }
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        AnimatedVisibility(
            visible = notAtTop || notAtBottom,
            enter = fadeIn(tween(120)) + scaleIn(
                animationSpec = GlassMotion.scaleIn<Float>(),
                initialScale = 1.12f,
            ),
            exit = fadeOut(tween(120)) + scaleOut(
                animationSpec = GlassMotion.scaleOut<Float>(),
                targetScale = 1.12f,
            ),
        ) {
            // AnimatedVisibility 的淡入淡出会生成临时 alpha 图层；给 FAB 外包 6dp 透明边距，
            // 让 4dp 阴影在 alpha 图层内有足够绘制空间，避免过渡时被裁成方形。
            Box(Modifier.padding(6.dp)) {
                JumpButton(
                    description = if (jumpToTop) "回到顶部" else "翻到底部",
                    rotation = if (jumpToTop) -90f else 90f,
                    tint = p.text2,
                    containerColor = p.card,
                    onClick = if (jumpToTop) onJumpTop else onJumpBottom,
                )
            }
        }
        if (modeButtonVisible) {
            IconButton(
                onClick = onExitMode,
                modifier = Modifier.padding(6.dp),
                backgroundColor = p.accent,
                cornerRadius = 22.dp,
                minHeight = 44.dp,
                minWidth = 44.dp,
            ) {
                Icon(
                    MiuixIcons.Symbol.Close2.toImageVector(weight = SymbolWeights.Medium),
                    contentDescription = modeButtonDescription,
                    modifier = Modifier.size(20.dp),
                    tint = Color.White,
                )
            }
        }
    }
}

@Composable
private fun JumpButton(
    description: String,
    rotation: Float,
    tint: Color,
    containerColor: Color,
    onClick: () -> Unit,
) {
    // 单个圆形 FAB 自己绘制阴影；旋转角度随滚动方向在上下箭头之间平滑切换。
    // 固定动画 spec，避免滚动重组时每次新建 spec 导致动画重复启动。
    val rotationSpec = remember { GlassMotion.default<Float>() }
    val animatedRotation by animateFloatAsState(
        targetValue = rotation,
        animationSpec = rotationSpec,
        label = "jumpArrowRotation",
    )
    FloatingActionButton(
        onClick = onClick,
        minWidth = 44.dp,
        minHeight = 44.dp,
        containerColor = containerColor,
        shadowElevation = 4.dp,
    ) {
        Icon(
            MiuixIcons.Symbol.ChevronForward.toImageVector(weight = SymbolWeights.Medium),
            contentDescription = description,
            modifier = Modifier.size(width = 14.dp, height = 32.dp).rotate(animatedRotation),
            tint = tint,
        )
    }
}

@Composable
private fun DetailEntryRow(
    entry: AmbiguousEntry,
    last: Boolean,
    replaceMode: Boolean,
    toneMode: Boolean,
    toneModeSourcePinyin: String,
    alignFlypy: Boolean,
    auxiliarySeparator: String,
    onLongPress: () -> Unit,
    onReplaceReading: suspend (line: Int, syllableIndex: Int, reading: String, replacementValue: String?, expectedValue: String?, expectedWord: String?, toneChange: Boolean) -> Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val interaction = remember { MutableInteractionSource() }
    val badgeInteraction = remember { MutableInteractionSource() }
    val indication = rememberMiuixIndication()
    val colors = MiuixTheme.colorScheme
    val scope = rememberCoroutineScope()
    val currentPinyin = stripAuxiliaryCodesFromPinyin(entry.pinyin, auxiliarySeparator)
    val toneDisplayPinyin = stripAuxiliaryCodesFromPinyin(
        if (toneMode) toneModeSourcePinyin else entry.pinyin,
        auxiliarySeparator,
    )
    val currentPinyinTokens = Regex("""[^\s'’]+""").findAll(currentPinyin).map { it.value }.toList()
    val tonePinyinIndices = remember(entry.word, currentPinyin, entry.readings) {
        entry.pinyinTokenIndicesForHanCharacters(currentPinyin)
    }
    val shape = remember(last) {
        RoundedCornerShape(
            topStart = 0.dp,
            topEnd = 0.dp,
            bottomStart = if (last) 16.dp else 0.dp,
            bottomEnd = if (last) 16.dp else 0.dp,
        )
    }
    // 替换模式下点读音即替换；普通模式保持复制。
    fun handleReading(reading: String, syllableIndex: Int, replacementValue: String?, expectedValue: String?, expectedWord: String?, toneChange: Boolean = false) {
        val displayValue = if (alignFlypy) replacementValue ?: reading else reading
        if (!replaceMode) {
            copyDetailText(context, displayValue)
            return
        }
        scope.launch {
            val ok = onReplaceReading(entry.line, syllableIndex, reading, replacementValue, expectedValue, expectedWord, toneChange)
            Toast.makeText(
                context,
                if (ok) "已替换为 " + displayValue else "替换失败：该行没有可写入的输出",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }
    Column(modifier.fillMaxWidth().clip(shape).background(colors.surfaceContainer).combinedClickable(
        interactionSource = interaction,
        indication = indication,
        onClick = {},
        onLongClick = onLongPress,
    )) {
        Row(
            // 左右留白各 16dp。
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Card(
                // 行号徽章：圆角 8dp。
                modifier = Modifier.widthIn(min = 58.dp).wrapContentWidth(unbounded = true).heightIn(min = 32.dp)
                    .clickable(interactionSource = badgeInteraction, indication = null) {
                        copyDetailText(context, entry.line.toString())
                    },
                cornerRadius = 8.dp,
                // 左右内边距 21dp。
                insideMargin = PaddingValues(horizontal = 21.dp),
                colors = CardDefaults.defaultColors(
                    color = colors.tertiaryContainer,
                    contentColor = colors.onTertiaryContainer,
                ),
            ) {
                Box(
                    modifier = Modifier.heightIn(min = 32.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "L${entry.line}",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.onTertiaryContainer,
                        maxLines = 1,
                    )
                }
            }
            // 行号与多音字之间间距 6dp。
            Spacer(Modifier.width(6.dp))
            Text(
                text = if (alignFlypy) entry.message.replaceFirst("多音字：", "小鹤双拼：") else entry.message,
                modifier = Modifier.weight(1f),
                fontSize = 12.sp,
                color = colors.onBackground,
                maxLines = 3,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        }
        if (!alignFlypy) {
            val displayPinyin = toneDisplayPinyin
            if (displayPinyin.isNotBlank()) {
                val replaced = entry.readings.filter { it.replacementLabel != null }
                val replacementSuffix = if (replaced.isEmpty()) "" else " · " +
                    replaced.joinToString("、") { reading ->
                        if (replaced.size == 1) reading.replacementLabel.orEmpty()
                        else reading.character + "[" + (reading.index + 1) + "] " + reading.replacementLabel.orEmpty()
                    }
                if (toneMode) {
                    val displayTokens = Regex("""[^\s'’]+""").findAll(displayPinyin).toList()
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(start = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(0.dp),
                    ) {
                        Text(
                            "当前读音：",
                            fontSize = 11.5.sp,
                            color = colors.primary,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                        var cursor = 0
                        displayTokens.forEachIndexed { syllableIndex, match ->
                            if (match.range.first > cursor) {
                                Text(
                                    displayPinyin.substring(cursor, match.range.first),
                                    fontSize = 11.5.sp,
                                    color = colors.primary,
                                    modifier = Modifier.padding(vertical = 8.dp),
                                )
                            }
                            val actualReading = currentPinyinTokens.getOrNull(syllableIndex) ?: match.value
                            val neutralReading = neutralTonePinyin(actualReading)
                            val toneEligible = syllableIndex in tonePinyinIndices
                            CopyableReading(
                                value = match.value,
                                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 8.dp),
                                onClick = if (toneEligible && neutralReading != actualReading && entry.word.isNotBlank()) ({
                                    handleReading(
                                        neutralReading,
                                        syllableIndex,
                                        neutralReading,
                                        actualReading,
                                        entry.word,
                                        toneChange = true,
                                    )
                                }) else null,
                            )
                            cursor = match.range.last + 1
                        }
                        if (cursor < displayPinyin.length) {
                            Text(
                                displayPinyin.substring(cursor),
                                fontSize = 11.5.sp,
                                color = colors.primary,
                                modifier = Modifier.padding(vertical = 8.dp),
                            )
                        }
                        if (replacementSuffix.isNotEmpty()) {
                            Text(
                                replacementSuffix,
                                fontSize = 11.5.sp,
                                color = colors.primary,
                                modifier = Modifier.padding(vertical = 8.dp),
                            )
                        }
                    }
                } else {
                    CopyableReading(
                        value = displayPinyin,
                        label = "当前读音：" + displayPinyin + replacementSuffix,
                        modifier = Modifier.padding(start = 16.dp),
                    )
                }
            } else {
                Text(
                    text = "当前行未记录有效读音",
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    fontSize = 10.5.sp,
                    color = colors.onBackgroundVariant,
                )
            }
        }
        entry.readings.forEach readingLoop@{ reading ->
            val usedCode = reading.replacementValues[reading.used]
            val choices = if (alignFlypy) {
                reading.others.mapNotNull { other ->
                    val code = reading.replacementValues[other]
                    if (code != null && code.matches(Regex("[a-z]{2}")) && code != usedCode) other to code else null
                }.distinctBy { it.second }
            } else reading.others.map { it to it }
            if (alignFlypy && usedCode != null && usedCode.matches(Regex("[a-z]{2}"))) {
                CopyableReading(
                    value = usedCode,
                    label = reading.character + " · 当前编码：" + usedCode,
                    modifier = Modifier.padding(start = 16.dp),
                )
            }
            if (alignFlypy && choices.isEmpty()) return@readingLoop
            Text(
                text = reading.character + when {
                    alignFlypy -> " · 其他编码"
                    reading.used.isBlank() -> " · 可选读音"
                    reading.toneUnspecified -> " · 可选读音（原行未标声调）"
                    else -> " · 其他读音"
                },
                modifier = Modifier.fillMaxWidth().padding(start = 20.dp, top = 4.dp),
                fontSize = 10.5.sp,
                color = colors.onBackgroundVariant,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
            val currentReading = currentPinyinTokens.getOrNull(reading.index)
                ?: reading.replacementValues[reading.used]
                ?: reading.used
            val displayedChoices = if (toneMode && !alignFlypy) {
                reading.neutralToneAlternatives(currentReading).map { it.first to it.second }
            } else choices
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                displayedChoices.forEach { (other, displayed) ->
                    val expectedCurrent = reading.replacementValues[reading.used] ?: currentReading
                    CopyableReading(
                        value = displayed,
                        contentPadding = PaddingValues(horizontal = 5.dp, vertical = 8.dp),
                        onClick = if (replaceMode) ({
                            if (toneMode && !alignFlypy) {
                                handleReading(
                                    displayed,
                                    reading.index,
                                    displayed,
                                    expectedCurrent,
                                    entry.word.takeIf { it.isNotBlank() },
                                    toneChange = true,
                                )
                            } else {
                                handleReading(
                                    other,
                                    reading.index,
                                    reading.replacementValues[other],
                                    reading.replacementValues[reading.used],
                                    entry.word.takeIf { it.isNotBlank() },
                                )
                            }
                        }) else null,
                    )
                }
            }
            if (!alignFlypy && reading.unavailableOthers.isNotEmpty()) {
                Text(
                    text = "原编码无法区分：" + reading.unavailableOthers.joinToString("、"),
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, top = 4.dp),
                    fontSize = 10.5.sp,
                    color = colors.onBackgroundVariant,
                )
            }
        }
    }
}

@Composable
private fun CopyableReading(
    value: String,
    label: String = value,
    modifier: Modifier = Modifier,
    /** 为空时按默认行为复制；替换模式下由调用方传入替换动作。 */
    onClick: (() -> Unit)? = null,
    /** 文字内边距；卡片内传 0 水平内边距，使文字与左侧行号徽章对齐。 */
    contentPadding: PaddingValues = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
) {
    val context = LocalContext.current
    val interaction = remember { MutableInteractionSource() }
    val indication = rememberMiuixIndication()
    Text(
        label, fontSize = 11.5.sp, color = MiuixTheme.colorScheme.primary,
        modifier = modifier.clip(RoundedCornerShape(7.dp))
            .clickable(interactionSource = interaction, indication = indication) {
                onClick?.invoke() ?: copyDetailText(context, value)
            }
            .padding(contentPadding),
    )
}

private fun copyDetailText(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("多音字详情", text))
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun SearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    focusRequester: FocusRequester,
    alignFlypy: Boolean,
) {
    val focusManager = LocalFocusManager.current
    val colors = MiuixTheme.colorScheme
    TextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp).height(52.dp).focusRequester(focusRequester),
        colors = TextFieldDefaults.textFieldColors(
            backgroundColor = colors.surfaceContainerHigh,
            labelColor = colors.onBackgroundVariant,
            borderColor = colors.primary,
        ),
        cornerRadius = 26.dp,
        label = if (alignFlypy) "搜行号 / 词语 / 编码" else "搜行号 / 词语 / 读音",
        useLabelAsPlaceholder = true,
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
        singleLine = true,
    )
}
