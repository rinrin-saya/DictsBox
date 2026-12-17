package box.dicts.app.ui.screens

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.activity.compose.BackHandler
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import box.dicts.app.data.HyperIslandSettings
import box.dicts.app.data.DictUiState
import box.dicts.app.data.NotificationStyle
import box.dicts.app.data.IslandMode
import box.dicts.app.data.IslandShizuku
import box.dicts.app.ui.components.DictCard
import box.dicts.app.ui.theme.DictTheme
import box.dicts.app.ui.components.DictTopBar
import box.dicts.app.ui.components.FixedTopScrollPage
import box.dicts.app.ui.components.LocalBarBackdrop
import box.dicts.app.ui.components.rememberBarBackdrop
import box.dicts.app.ui.components.GlassDropdownArrow
import box.dicts.app.ui.components.DictGlassIconDropdownMenu as GlassIconDropdownMenu
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.ui.semantics.Role
import top.yukonga.miuix.kmp.basic.Text

@Composable
internal fun NotificationSettingsScreen(state: DictUiState, onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember { HyperIslandSettings.get(context) }
    val style by store.style.collectAsState()
    val shizuku by store.shizuku.collectAsState()
    val route by store.route.collectAsState()
    var menuOpen by remember { mutableStateOf(false) }
    val styleAnchor = rememberGlassPopupAnchor()
    val pageBackdrop = rememberBarBackdrop(state.blurBars)
    BackHandler(enabled = menuOpen) { menuOpen = false }
    val selectImplementation: (IslandMode) -> Unit = { implementation ->
        if (implementation == IslandMode.SHIZUKU) {
            store.setShizuku(true)
            if (!IslandShizuku.ready()) {
                Toast.makeText(context, IslandShizuku.requestPermission(), Toast.LENGTH_SHORT).show()
            }
        } else {
            store.selectRoute(implementation)
        }
    }
    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalBarBackdrop provides pageBackdrop) {
            FixedTopScrollPage(topBar = { DictTopBar("通知", onBack = { menuOpen = false; onBack() }) }) {
                Spacer(Modifier.height(16.dp))
                Text("通知样式", fontSize = 13.sp, color = DictTheme.palette.text3,
                    modifier = Modifier.padding(start = 34.dp, end = 24.dp, bottom = 10.dp))
                DictCard(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
                    Column(Modifier.fillMaxWidth()) {
                        BasicComponent(
                            title = "通知样式", summary = style.title,
                            insideMargin = PaddingValues(horizontal = 16.dp, vertical = 18.dp),
                            holdDownState = menuOpen, role = Role.DropdownList,
                            endActions = {
                                Text(style.title, color = DictTheme.palette.text3, fontSize = 15.sp,
                                    modifier = Modifier.padding(end = 8.dp))
                                GlassDropdownArrow(MiuixTheme.colorScheme.onSurfaceVariantActions,
                                    modifier = Modifier.glassPopupAnchor(styleAnchor, cornerRadius = 12.dp))
                            },
                            onClick = { menuOpen = true },
                        )
                        if (style == NotificationStyle.HYPER_ISLAND) {
                            for (implementation in listOf(IslandMode.SHIZUKU, IslandMode.AUROGON, IslandMode.DIRECT)) {
                                val checked = if (implementation == IslandMode.SHIZUKU) shizuku
                                    else !shizuku && route == implementation
                                BasicComponent(
                                    title = if (implementation == IslandMode.SHIZUKU)
                                        "绕过超级岛限制（仅 Shizuku）" else implementation.title,
                                    summary = if (implementation == IslandMode.SHIZUKU)
                                        "绕过超级岛系统签名验证限制" else null,
                                    insideMargin = PaddingValues(horizontal = 16.dp, vertical = 18.dp),
                                    endActions = {
                                        DictSwitch(checked) { enabled ->
                                            if (enabled) selectImplementation(implementation)
                                        }
                                    },
                                    onClick = { selectImplementation(implementation) },
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
        GlassIconDropdownMenu(
            show = menuOpen, onDismissRequest = { menuOpen = false }, anchor = styleAnchor,
            anchorContent = { GlassDropdownArrow(MiuixTheme.colorScheme.onSurfaceVariantActions) },
            entries = listOf(DropdownEntry(items = NotificationStyle.entries.map { option ->
                DropdownItem(text = option.title, selected = style == option,
                    onClick = { store.selectStyle(option) })
            })),
            backdrop = pageBackdrop?.rawBackdrop, horizontalAlignment = Alignment.End,
            collapseOnSelection = true,
        )
    }
}
