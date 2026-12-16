package box.dicts.app.ui.screens

import box.dicts.app.ui.components.DictDialogCancelButton
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import box.dicts.app.data.AuxType
import box.dicts.app.data.DictUiState
import box.dicts.app.data.ExportConflictMode
import box.dicts.app.data.ExportPathMode
import box.dicts.app.data.InputEncoding
import box.dicts.app.data.MultiFileExportMode
import box.dicts.app.data.ProcessMode
import box.dicts.app.data.ThemeMode
import box.dicts.app.data.ToneMode
import box.dicts.app.ui.components.DictCard
import box.dicts.app.ui.components.FixedTopScrollPage
import box.dicts.app.ui.components.DictTopBar
import box.dicts.app.ui.components.GlassDropdownArrow
import box.dicts.app.ui.components.LocalBarBackdrop
import box.dicts.app.ui.components.rememberMiuixIndication
import box.dicts.app.ui.theme.DictTheme
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.SwitchDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.icon.symbol.Sort1
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.symbol.toImageVector
import box.dicts.app.ui.components.DictOverlayDialog as OverlayDialog
import box.dicts.app.ui.components.DictWindowDialog as WindowDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme
import box.dicts.app.ui.components.DictGlassIconDropdownMenu as GlassIconDropdownMenu
import top.yukonga.miuix.kmp.glass.GlassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor

enum class SettingsMenu { THEME, AUX_TYPE, TONE, INPUT_ENCODING, EXPORT_PATH_MODE, EXPORT_CONFLICT, MULTI_FILE_EXPORT }

@Composable
fun SettingsScreen(
    state: DictUiState,
    onSelectMode: (ProcessMode) -> Unit,
    onSelectAux: (AuxType) -> Unit,
    onSetTone: (ToneMode) -> Unit,
    onSetInputEncoding: (InputEncoding) -> Unit,
    onSetExportConflictMode: (ExportConflictMode) -> Unit,
    onSetMultiFileExportMode: (MultiFileExportMode) -> Unit,
    onReplaceAux: (Boolean) -> Unit,
    onReplacePinyin: (Boolean) -> Unit,
    onSetColumns: (Int, Int) -> Unit,
    onSetWeight: (Int) -> Unit,
    onPickExportDirectory: () -> Unit,
    onSetExportPathMode: (ExportPathMode) -> Unit,
    onAbout: () -> Unit,
    onOpenThemeSettings: () -> Unit,
    onOpenNotificationSettings: () -> Unit = {},
    onOpenSpecialFormats: () -> Unit,
    onPickAuxiliaryTable: () -> Unit = {},
    onImportAuxiliaryUrl: (String) -> Unit = {},
    modifier: Modifier = Modifier,
    bottomPadding: Dp = 150.dp,
) {
    val p = DictTheme.palette
    val contextForNotifications = androidx.compose.ui.platform.LocalContext.current
    val notificationSettings = remember { box.dicts.app.data.HyperIslandSettings.get(context = contextForNotifications) }
    val notificationUnlocked by notificationSettings.notificationUnlocked.collectAsState()
    var openedMenu by remember { mutableStateOf<SettingsMenu?>(null) }
    val auxAnchor = rememberGlassPopupAnchor()
    val toneAnchor = rememberGlassPopupAnchor()
    val encodingAnchor = rememberGlassPopupAnchor()
    val exportPathModeAnchor = rememberGlassPopupAnchor()
    val exportConflictAnchor = rememberGlassPopupAnchor()
    val multiFileExportAnchor = rememberGlassPopupAnchor()
    val backdrop = LocalBarBackdrop.current?.rawBackdrop
    BackHandler(enabled = openedMenu != null) { openedMenu = null }
    LaunchedEffect(state.selectedTab) { if (state.selectedTab != 3) openedMenu = null }
    val hapticFeedback = LocalHapticFeedback.current
    var columnsDialog by remember { mutableStateOf(false) }
    var weightDialog by remember { mutableStateOf(false) }
    var auxiliaryImportDialog by remember { mutableStateOf(false) }
    val auxiliaryUrlState = rememberTextFieldState()

    Box(Modifier.fillMaxSize()) {
    FixedTopScrollPage(modifier = modifier, bottomPadding = bottomPadding, topBar = { DictTopBar("设置") }) {
        Spacer(Modifier.height(16.dp))

        if (notificationUnlocked) {
            DictCard(Modifier.fillMaxWidth().padding(horizontal = 24.dp).height(52.dp)) {
                SettingsRow(title = "通知", value = "", upDownArrow = false,
                    last = true, onClick = onOpenNotificationSettings)
            }
            Spacer(Modifier.height(16.dp))
        }

        // 「主题设置」入口：右侧不显示当前值，点击进入二级页。
        DictCard(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp).height(52.dp),
        ) {
            SettingsRow(title = "主题设置", value = "", upDownArrow = false, last = true, onClick = onOpenThemeSettings)
        }
        Spacer(Modifier.height(16.dp))
        DictCard(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp).height(52.dp),
        ) {
            SettingsRow(
                title = "特殊词库格式配置",
                value = "",
                valueColor = p.accent,
                upDownArrow = false,
                last = true,
                onClick = onOpenSpecialFormats,
            )
        }
        Spacer(Modifier.height(16.dp))
        DictCard(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .height(224.dp),
        ) {
            Column(Modifier.fillMaxSize()) {
                ProcessMode.entries.forEachIndexed { index, mode ->
                    RadioRow(
                        title = mode.title,
                        selected = state.processMode == mode,
                        last = index == ProcessMode.entries.lastIndex,
                        onClick = { onSelectMode(mode) },
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        DictCard(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .height(if (state.auxType == AuxType.OTHER) 312.dp else 260.dp),
        ) {
            Column(Modifier.fillMaxSize()) {
                SettingsRow(
                    title = "辅助码类型",
                    value = state.auxType.label,
                    valueColor = p.accent,
                    holdDownState = openedMenu == SettingsMenu.AUX_TYPE,
                    useMiuixDropdownArrow = true,
                    dropdownAnchor = auxAnchor,
                    onClick = { openedMenu = SettingsMenu.AUX_TYPE },
                )
                if (state.auxType == AuxType.OTHER) {
                    SettingsRow(
                        title = "导入辅助码表",
                        value = "",
                        upDownArrow = false,
                        onClick = { auxiliaryImportDialog = true },
                    )
                }
                SettingsRow(
                    title = "辅助码分隔符",
                    value = ";",
                )
                SettingsRow(
                    title = "替换已有辅助码",
                    switchOn = state.replaceAux,
                    onSwitch = onReplaceAux,
                )
                SettingsRow(
                    title = "替换已有拼音",
                    switchOn = state.replacePinyin,
                    onSwitch = onReplacePinyin,
                )
                SettingsRow(
                    title = "权重",
                    value = state.weight.toString(),
                    upDownArrow = false,
                    last = true,
                    onClick = { weightDialog = true },
                )
            }
        }

        Spacer(Modifier.height(16.dp))
        DictCard(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .height(208.dp),
        ) {
            Column(Modifier.fillMaxSize()) {
                SettingsRow(
                    title = "拼音声调",
                    value = state.tone.label,
                    valueColor = p.accent,
                    holdDownState = openedMenu == SettingsMenu.TONE,
                    useMiuixDropdownArrow = true,
                    dropdownAnchor = toneAnchor,
                    onClick = { openedMenu = SettingsMenu.TONE },
                )
                SettingsRow(
                    title = "输出分隔符",
                    value = "Tab",
                    valueColor = p.text2,
                )
                SettingsRow(
                    title = "输入编码",
                    value = state.inputEncoding.label,
                    valueColor = p.accent,
                    holdDownState = openedMenu == SettingsMenu.INPUT_ENCODING,
                    useMiuixDropdownArrow = true,
                    dropdownAnchor = encodingAnchor,
                    onClick = { openedMenu = SettingsMenu.INPUT_ENCODING },
                )
                SettingsRow(
                    title = "词语列 / 拼音列",
                    value = state.wordColumn.toString() + " / " + state.pinyinColumn,
                    upDownArrow = false,
                    last = true,
                    onClick = { columnsDialog = true },
                )
            }
        }

        Spacer(Modifier.height(16.dp))
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp),
            cornerRadius = 20.dp,
            insideMargin = PaddingValues(0.dp),
            colors = CardDefaults.defaultColors(color = p.card),
        ) {
            Column(Modifier.fillMaxWidth()) {
                SettingsRow(
                    title = "导出方式",
                    value = state.exportPathMode.label,
                    valueColor = p.accent,
                    holdDownState = openedMenu == SettingsMenu.EXPORT_PATH_MODE,
                    useMiuixDropdownArrow = true,
                    dropdownAnchor = exportPathModeAnchor,
                    onClick = { openedMenu = SettingsMenu.EXPORT_PATH_MODE },
                )
                if (state.exportPathMode == ExportPathMode.CUSTOM) {
                    SettingsRow(
                        title = "导出路径",
                        value = state.exportDirectoryName,
                        valueColor = p.accent,
                        upDownArrow = false,
                        onClick = onPickExportDirectory,
                    )
                }
                SettingsRow(
                    title = "同名文件",
                    value = state.exportConflictMode.label,
                    valueColor = p.accent,
                    holdDownState = openedMenu == SettingsMenu.EXPORT_CONFLICT,
                    useMiuixDropdownArrow = true,
                    dropdownAnchor = exportConflictAnchor,
                    onClick = { openedMenu = SettingsMenu.EXPORT_CONFLICT },
                )
                BasicComponent(
                    title = "批量文件导出",
                    insideMargin = PaddingValues(start = 10.dp, top = 14.dp, end = 16.dp, bottom = 14.dp),
                    holdDownState = openedMenu == SettingsMenu.MULTI_FILE_EXPORT,
                    role = Role.DropdownList,
                    endActions = {
                        val actionColor = MiuixTheme.colorScheme.onSurfaceVariantActions
                        Text(
                            text = state.multiFileExportMode.label,
                            modifier = Modifier.padding(end = 8.dp).align(Alignment.CenterVertically).weight(1f, fill = false),
                            fontSize = MiuixTheme.textStyles.body2.fontSize,
                            color = actionColor,
                            textAlign = TextAlign.End,
                        )
                        GlassDropdownArrow(
                            actionColor = actionColor,
                            modifier = Modifier.glassPopupAnchor(multiFileExportAnchor, cornerRadius = 12.dp),
                        )
                    },
                    onClick = {
                        hapticFeedback.performHapticFeedback(HapticFeedbackType.ContextClick)
                        openedMenu = SettingsMenu.MULTI_FILE_EXPORT
                    },
                )
            }
        }

        Spacer(Modifier.height(16.dp))
        DictCard(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .height(52.dp),
        ) {
            SettingsRow(
                title = "关于",
                value = "版本信息",
                upDownArrow = false,
                last = true,
                miuixIndication = true,
                onClick = { onAbout() },
            )
        }
    }

    if (weightDialog) {
        WeightDialog(
            weight = state.weight,
            onDismiss = { weightDialog = false },
            onConfirm = {
                weightDialog = false
                onSetWeight(it)
            },
        )
    }

    if (columnsDialog) {
        ColumnsDialog(
            word = state.wordColumn,
            pinyin = state.pinyinColumn,
            onDismiss = { columnsDialog = false },
            onConfirm = { w, py ->
                columnsDialog = false
                onSetColumns(w, py)
            },
        )
    }

    if (auxiliaryImportDialog) {
        WindowDialog(
            show = true,
            title = "导入辅助码表",
            onDismissRequest = { auxiliaryImportDialog = false },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TextField(
                    state = auxiliaryUrlState,
                    label = "CSV 链接",
                    useLabelAsPlaceholder = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    lineLimits = TextFieldLineLimits.SingleLine,
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "辅助码表链接" },
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    DictDialogCancelButton(
                        text = "本地导入",
                        onClick = {
                            auxiliaryImportDialog = false
                            onPickAuxiliaryTable()
                        },
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        text = "从链接导入",
                        onClick = {
                            val url = auxiliaryUrlState.text.toString().trim()
                            if (url.isNotEmpty()) {
                                auxiliaryImportDialog = false
                                onImportAuxiliaryUrl(url)
                            }
                        },
                        enabled = auxiliaryUrlState.text.isNotBlank(),
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                    )
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(bottom = bottomPadding),
    ) {
        GlassIconDropdownMenu(
            show = openedMenu == SettingsMenu.AUX_TYPE,
            onDismissRequest = { openedMenu = null }, anchor = auxAnchor,
            anchorContent = { GlassDropdownArrow(MiuixTheme.colorScheme.onSurfaceVariantActions) },
            entries = glassSettingsEntries(AuxType.entries.map { it.label }, state.auxType.ordinal) { onSelectAux(AuxType.entries[it]) },
            backdrop = backdrop, horizontalAlignment = Alignment.End,
            collapseOnSelection = true,
        )
        GlassIconDropdownMenu(
            show = openedMenu == SettingsMenu.TONE,
            onDismissRequest = { openedMenu = null }, anchor = toneAnchor,
            anchorContent = { GlassDropdownArrow(MiuixTheme.colorScheme.onSurfaceVariantActions) },
            entries = glassSettingsEntries(ToneMode.entries.map { it.label }, state.tone.ordinal) { onSetTone(ToneMode.entries[it]) },
            backdrop = backdrop, horizontalAlignment = Alignment.End,
            collapseOnSelection = true,
        )
        GlassIconDropdownMenu(
            show = openedMenu == SettingsMenu.INPUT_ENCODING,
            onDismissRequest = { openedMenu = null }, anchor = encodingAnchor,
            anchorContent = { GlassDropdownArrow(MiuixTheme.colorScheme.onSurfaceVariantActions) },
            entries = glassSettingsEntries(InputEncoding.entries.map { it.label }, state.inputEncoding.ordinal) { onSetInputEncoding(InputEncoding.entries[it]) },
            backdrop = backdrop, horizontalAlignment = Alignment.End,
            collapseOnSelection = true,
        )
        GlassIconDropdownMenu(
            show = openedMenu == SettingsMenu.EXPORT_PATH_MODE,
            onDismissRequest = { openedMenu = null }, anchor = exportPathModeAnchor,
            anchorContent = { GlassDropdownArrow(MiuixTheme.colorScheme.onSurfaceVariantActions) },
            entries = glassSettingsEntries(ExportPathMode.entries.map { it.label }, state.exportPathMode.ordinal) {
                onSetExportPathMode(ExportPathMode.entries[it])
            },
            backdrop = backdrop, horizontalAlignment = Alignment.End,
            collapseOnSelection = true,
        )
        GlassIconDropdownMenu(
            show = openedMenu == SettingsMenu.EXPORT_CONFLICT,
            onDismissRequest = { openedMenu = null }, anchor = exportConflictAnchor,
            anchorContent = { GlassDropdownArrow(MiuixTheme.colorScheme.onSurfaceVariantActions) },
            entries = glassSettingsEntries(ExportConflictMode.entries.map { it.label }, state.exportConflictMode.ordinal) { onSetExportConflictMode(ExportConflictMode.entries[it]) },
            backdrop = backdrop, horizontalAlignment = Alignment.End,
            collapseOnSelection = true,
        )
        GlassIconDropdownMenu(
            show = openedMenu == SettingsMenu.MULTI_FILE_EXPORT,
            onDismissRequest = { openedMenu = null }, anchor = multiFileExportAnchor,
            anchorContent = { GlassDropdownArrow(MiuixTheme.colorScheme.onSurfaceVariantActions) },
            entries = glassSettingsEntries(MultiFileExportMode.entries.map { it.label }, state.multiFileExportMode.ordinal) { onSetMultiFileExportMode(MultiFileExportMode.entries[it]) },
            backdrop = backdrop, horizontalAlignment = Alignment.End,
            collapseOnSelection = true,
        )
    }
    }
}

@Composable
internal fun SettingsRow(
    title: String,
    value: String? = null,
    valueColor: Color = DictTheme.palette.text2,
    switchOn: Boolean? = null,
    holdDownState: Boolean = false,
    upDownArrow: Boolean = true,
    useMiuixDropdownArrow: Boolean = false,
    dropdownAnchor: GlassPopupAnchor? = null,
    last: Boolean = false,
    miuixIndication: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    onSwitch: ((Boolean) -> Unit)? = null,
) {
    val p = DictTheme.palette
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val mask by animateColorAsState(
        targetValue = if (holdDownState || pressed) Color.Black.copy(alpha = 0.10f) else Color.Transparent,
        animationSpec = tween(durationMillis = 120),
        label = "settings-row-mask",
    )
    val indication = if (miuixIndication) rememberMiuixIndication() else null
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp)
            .then(
                if (onClick != null) Modifier.clickable(
                    interactionSource = interactionSource,
                    indication = indication,
                ) { onClick() } else Modifier,
            )
            .background(mask),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 10.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, fontSize = 16.sp, color = p.text)
            Spacer(Modifier.weight(1f))
            if (switchOn != null) {
                DictSwitch(switchOn, onSwitch ?: {})
            } else if (value != null) {
                Text(
                    value,
                    fontSize = 15.sp,
                    color = valueColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 190.dp),
                )
                if (onClick != null) {
                    Spacer(Modifier.width(8.dp))
                    if (useMiuixDropdownArrow) {
                        GlassDropdownArrow(
                            actionColor = MiuixTheme.colorScheme.onSurfaceVariantActions,
                            modifier = dropdownAnchor?.let { Modifier.glassPopupAnchor(it, cornerRadius = 12.dp) } ?: Modifier,
                        )
                    } else {
                        Icon(
                            if (upDownArrow) MiuixIcons.Symbol.Sort1.toImageVector() else MiuixIcons.Symbol.ChevronForward.toImageVector(weight = SymbolWeights.Medium),
                            contentDescription = null,
                            modifier = if (upDownArrow) Modifier.size(13.dp) else Modifier.size(width = 14.dp, height = 32.dp),
                            tint = p.text3,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun RadioRow(
    title: String,
    selected: Boolean,
    last: Boolean,
    onClick: () -> Unit,
) {
    val p = DictTheme.palette
    val interactionSource = remember { MutableInteractionSource() }
    val indication = rememberMiuixIndication()
    val selectedColor by animateColorAsState(
        targetValue = if (selected) p.accent else p.text3,
        animationSpec = tween(durationMillis = 160),
        label = "radio-border",
    )
    val dotScale by animateFloatAsState(
        targetValue = if (selected) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.7f, stiffness = 600f),
        label = "radio-dot",
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .clickable(
                interactionSource = interactionSource,
                indication = indication,
            ) { onClick() },
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 10.dp, end = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Normal,
                    color = p.text,
                )
            }
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .border(1.6.dp, selectedColor, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(7.dp)
                        .graphicsLayer {
                            scaleX = dotScale
                            scaleY = dotScale
                            alpha = dotScale
                        }
                        .clip(CircleShape)
                        .background(p.accent),
                )
            }
        }
    }
}

@Composable
internal fun DictSwitch(checked: Boolean, onChange: (Boolean) -> Unit) {
    val p = DictTheme.palette
    Switch(
        checked = checked,
        onCheckedChange = onChange,
        colors = SwitchDefaults.switchColors(
            checkedTrackColor = p.switchOn,
            uncheckedTrackColor = p.switchOff,
            checkedThumbColor = p.onAccent,
            uncheckedThumbColor = p.onAccent,
        ),
    )
}

@Composable
private fun ColumnsDialog(word: Int, pinyin: Int, onDismiss: () -> Unit, onConfirm: (Int, Int) -> Unit) {
    val p = DictTheme.palette
    val wordState = rememberTextFieldState(initialText = word.toString())
    val pinyinState = rememberTextFieldState(initialText = pinyin.toString())
    val w = wordState.text.toString().toIntOrNull()
    val py = pinyinState.text.toString().toIntOrNull()
    val valid = w != null && py != null && w in 1..128 && py in 1..128 && w != py

    OverlayDialog(
        show = true,
        title = "词语列 / 拼音列",
        summary = "分别设置词语和拼音所在列，列号需在 1–128 且不能相同。",
        onDismissRequest = onDismiss,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MiuixNumberField("词语列", wordState, Modifier.weight(1f), maxDigits = 3)
            MiuixNumberField("拼音列", pinyinState, Modifier.weight(1f), maxDigits = 3)
        }
        if (!valid) {
            Spacer(Modifier.height(8.dp))
            Text("请输入 1–128 范围内的两个不同列号", fontSize = 11.sp, color = p.accent)
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            DictDialogCancelButton(
                text = "取消",
                onClick = onDismiss,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                text = "确定",
                onClick = { onConfirm(w!!, py!!) },
                enabled = valid,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        }
    }
}

@Composable
private fun WeightDialog(weight: Int, onDismiss: () -> Unit, onConfirm: (Int) -> Unit) {
    val p = DictTheme.palette
    val weightState = rememberTextFieldState(initialText = weight.toString())
    val value = weightState.text.toString().toIntOrNull()
    val valid = value != null && value in 1..999999

    OverlayDialog(
        show = true,
        title = "权重",
        summary = "设置默认权重，需输入 1–999999 的整数。",
        onDismissRequest = onDismiss,
    ) {
        MiuixNumberField("权重", weightState, Modifier.fillMaxWidth(), maxDigits = 6)
        if (!valid) {
            Spacer(Modifier.height(8.dp))
            Text("请输入 1–999999 的整数", fontSize = 11.sp, color = p.accent)
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            DictDialogCancelButton(
                text = "取消",
                onClick = onDismiss,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                text = "确定",
                onClick = { onConfirm(value!!) },
                enabled = valid,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        }
    }
}

@Composable
private fun MiuixNumberField(
    label: String,
    state: androidx.compose.foundation.text.input.TextFieldState,
    modifier: Modifier = Modifier,
    maxDigits: Int = 6,
) {
    TextField(
        state = state,
        insideMargin = DpSize(16.dp, 10.dp),
        inputTransformation = InputTransformation {
            if (asCharSequence().length > maxDigits || asCharSequence().any { !it.isDigit() }) {
                revertAllChanges()
            }
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        lineLimits = TextFieldLineLimits.SingleLine,
        modifier = modifier.heightIn(min = 48.dp).semantics { contentDescription = label },
    )
}

@Composable
private fun glassSettingsEntries(
    labels: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
): List<DropdownEntry> = listOf(
    DropdownEntry(
        items = labels.mapIndexed { index, label ->
            DropdownItem(
                text = label,
                selected = index == selectedIndex,
                onClick = { onSelect(index) },
            )
        },
    ),
)
