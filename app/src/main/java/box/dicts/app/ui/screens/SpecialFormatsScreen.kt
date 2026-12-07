package box.dicts.app.ui.screens

import box.dicts.app.ui.components.DictDialogCancelButton
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import box.dicts.app.data.DictUiState
import box.dicts.app.data.SpecialDictionaryFormat
import box.dicts.app.ui.components.DictCard
import box.dicts.app.ui.components.DictTopBar
import box.dicts.app.ui.components.FixedTopScrollPage
import box.dicts.app.ui.theme.DictTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Add
import top.yukonga.miuix.kmp.icon.symbol.Delete
import top.yukonga.miuix.kmp.icon.symbol.Edit
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.utils.SinkFeedback
import box.dicts.app.ui.components.DictWindowDialog as WindowDialog

@Composable
fun SpecialFormatsScreen(
    state: DictUiState,
    onBack: () -> Unit,
    onAdd: () -> Unit,
    onEdit: (SpecialDictionaryFormat) -> Unit,
    onDelete: (String) -> Unit,
    bottomPadding: Dp = 150.dp,
) {
    var deleteTarget by remember { mutableStateOf<SpecialDictionaryFormat?>(null) }
    FixedTopScrollPage(
        bottomPadding = bottomPadding,
        topBar = {
            DictTopBar(
                title = "词库格式管理",
                onBack = onBack,
                trailingAction = {
                    GlassIconButton(onClick = onAdd, size = 44.dp) {
                        Icon(
                            MiuixIcons.Symbol.Add.toImageVector(),
                            contentDescription = "新增格式",
                            modifier = Modifier.size(28.dp),
                            tint = DictTheme.palette.text,
                        )
                    }
                },
            )
        },
    ) {
        if (state.specialProfiles.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            state.specialProfiles.forEach { format ->
                SpecialFormatItem(format, { onEdit(format) }, { deleteTarget = format })
                Spacer(Modifier.height(12.dp))
            }
        }
    }
    deleteTarget?.let { format ->
        WindowDialog(
            show = true,
            title = "删除自定义格式",
            summary = "确定删除“${format.name}”？未开始处理和排队中的关联文件将按常规格式处理；已完成文件保留格式快照，当前处理中的任务继续使用原配置。",
            onDismissRequest = { deleteTarget = null },
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                DictDialogCancelButton(text = "取消", onClick = { deleteTarget = null }, modifier = Modifier.weight(1f))
                TextButton(
                    text = "删除",
                    onClick = { deleteTarget = null; onDelete(format.id) },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                )
            }
        }
    }
}

@Composable
private fun SpecialFormatItem(
    format: SpecialDictionaryFormat,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val p = DictTheme.palette
    val interactionSource = remember { MutableInteractionSource() }
    val sinkFeedback = remember { SinkFeedback(sinkAmount = 0.85f) }
    DictCard(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp).clickable(
            interactionSource = interactionSource,
            indication = sinkFeedback,
            onClick = onEdit,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
                .padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = format.name,
                fontSize = 17.sp,
                color = p.text,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onEdit) {
                Icon(
                    imageVector = MiuixIcons.Symbol.Edit.toImageVector(),
                    contentDescription = "编辑配置",
                    modifier = Modifier.size(20.dp),
                    tint = Color.Black,
                )
            }
            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = MiuixIcons.Symbol.Delete.toImageVector(),
                    contentDescription = "删除配置",
                    modifier = Modifier.size(20.dp),
                    tint = Color.Black,
                )
            }
        }
    }
}

@Composable
fun SpecialFormatEditScreen(
    format: SpecialDictionaryFormat,
    onBack: () -> Unit,
    onSave: (SpecialDictionaryFormat) -> Unit,
    onDetectColumns: suspend (String, String, String, Boolean) -> Pair<Int, Int>?,
    wordColumn: Int,
    codeColumn: Int,
    bottomPadding: Dp = 150.dp,
) {
    val nameState = rememberTextFieldState(initialText = format.name)
    val fileNameState = rememberTextFieldState(initialText = format.fileNameMatch)
    val headerState = rememberTextFieldState(initialText = format.headerName)
    val pinyinState = rememberTextFieldState(initialText = format.pinyinSeparator)
    val auxiliaryState = rememberTextFieldState(initialText = format.auxiliarySeparator)
    val weightState = rememberTextFieldState(initialText = format.weight)
    var alignFlypy by remember { mutableStateOf(format.alignFlypy) }
    val exampleState = rememberTextFieldState()
    var exampleMessage by remember { mutableStateOf<String?>(null) }
    val exampleText = exampleState.text.toString()
    val examplePinyinSeparator = if (alignFlypy) "" else pinyinState.text.toString()
    val exampleAuxiliarySeparator = if (alignFlypy) "" else auxiliaryState.text.toString()
    val draft = format.copy(
        name = nameState.text.toString().trim(),
        fileNameMatch = fileNameState.text.toString().trim(),
        headerName = headerState.text.toString().trim(),
        wordColumn = wordColumn,
        codeColumn = codeColumn,
        pinyinSeparator = pinyinState.text.toString(),
        auxiliarySeparator = auxiliaryState.text.toString(),
        weight = weightState.text.toString().trim(),
        alignFlypy = alignFlypy,
    )
    val valid = draft.isValid()
    val blankSpace = LocalConfiguration.current.screenHeightDp.dp * 0.04f

    LaunchedEffect(exampleText, examplePinyinSeparator, exampleAuxiliarySeparator, alignFlypy, wordColumn, codeColumn) {
        exampleMessage = null
        if (exampleText.isBlank()) return@LaunchedEffect
        delay(250)
        if (exampleText.isNotBlank()) exampleMessage = "正在识别列号…"
        try {
            val columns = onDetectColumns(
                exampleText.takeIf { it.length <= 4096 } ?: "",
                examplePinyinSeparator,
                exampleAuxiliarySeparator,
                alignFlypy,
            )
            if (exampleText.isBlank()) return@LaunchedEffect
            exampleMessage = when {
                exampleText.length > 4096 -> "例句最多 4096 个字符，请只粘贴一行词条"
                columns == null -> if (alignFlypy) {
                    "无法唯一识别，请检查 Tab 分列或连续小鹤编码；列号跟随全局设置"
                } else {
                    "无法唯一识别，请检查 Tab 分列、音节分隔符或编码；列号跟随全局设置"
                }
                columns.first != wordColumn || columns.second != codeColumn ->
                    "识别为 ${columns.first} / ${columns.second} 列；当前跟随全局 $wordColumn / $codeColumn，请在全局设置调整"
                else -> "与全局列设置一致：词语第 $wordColumn 列，编码第 $codeColumn 列"
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            exampleMessage = "暂时无法识别；列号仍跟随全局设置"
        }
    }

    FixedTopScrollPage(
        bottomPadding = bottomPadding,
        topBar = { DictTopBar("编辑配置", onBack = onBack) },
    ) {
        MiuixField("格式名称", nameState, "请输入配置名称")
        MiuixField("文件名包含（必填）", fileNameState, "输入需要匹配的文件名关键字")
        MiuixField("文件头部名 name（必填）", headerState, "输入词库头部 name 值")

        MiuixField(
            "词条例句（可选）",
            exampleState,
            "粘贴一行词条，列间用 Tab 或 \\t 分隔",
            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 3),
        )
        exampleMessage?.let { message ->
            Text(
                text = message,
                fontSize = 12.sp,
                color = DictTheme.palette.text2,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
        if (!alignFlypy) {
            MiuixField("音节分隔符", pinyinState, "输入音节分隔符")
            MiuixField("辅助码分隔符（可留空）", auxiliaryState, "输入辅助码分隔符")
        }
        MiuixField("权重（可留空）", weightState, "输入权重，可留空")
        DictCard(Modifier.fillMaxWidth().padding(start = 12.dp, top = 6.dp, end = 12.dp)) {
            SettingsRow(
                title = "小鹤双拼逐段对齐识别",
                switchOn = alignFlypy,
                onSwitch = { alignFlypy = it },
                last = true,
            )
        }

        TextButton(
            text = "保存",
            onClick = { onSave(draft) },
            enabled = valid,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
            colors = ButtonDefaults.textButtonColorsPrimary(),
        )
        Spacer(Modifier.height(blankSpace))
    }
}

@Composable
private fun MiuixField(
    subtitle: String,
    state: androidx.compose.foundation.text.input.TextFieldState,
    placeholder: String,
    lineLimits: TextFieldLineLimits = TextFieldLineLimits.SingleLine,
) {
    SmallTitle(
        text = subtitle,
        insideMargin = PaddingValues(start = 34.dp, top = 6.dp, end = 12.dp, bottom = 6.dp),
    )
    TextField(
        state = state,
        label = placeholder,
        useLabelAsPlaceholder = true,
        lineLimits = lineLimits,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .padding(bottom = 6.dp),
    )
}
