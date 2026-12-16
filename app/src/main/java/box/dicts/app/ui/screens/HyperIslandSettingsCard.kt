package box.dicts.app.ui.screens

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.activity.compose.BackHandler
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import box.dicts.app.MainActivity
import box.dicts.app.data.HyperIslandDelivery
import box.dicts.app.data.HyperIslandSettings
import box.dicts.app.data.DictUiState
import box.dicts.app.data.NotificationStyle
import box.dicts.app.data.NotificationAppearance
import box.dicts.app.data.IslandMode
import box.dicts.app.data.IslandShizuku
import box.dicts.app.data.TaskNotification
import box.dicts.app.data.WorkProgress
import box.dicts.app.ui.components.DictCard
import box.dicts.app.ui.theme.DictTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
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
    val status by store.status.collectAsState()
    var menuOpen by remember { mutableStateOf(false) }
    val styleAnchor = rememberGlassPopupAnchor()
    val pageBackdrop = rememberBarBackdrop(state.blurBars)
    BackHandler(enabled = menuOpen) { menuOpen = false }
    var shizukuReady by remember { mutableStateOf(IslandShizuku.ready()) }
    var testing by remember { mutableStateOf(false) }
    var restoring by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        store.report(if (it) "通知权限已授予，请再次点击测试" else "未授予通知权限")
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) shizukuReady = IslandShizuku.ready()
        }
        val permission = Shizuku.OnRequestPermissionResultListener { _, _ -> shizukuReady = IslandShizuku.ready() }
        val received = Shizuku.OnBinderReceivedListener { shizukuReady = IslandShizuku.ready() }
        val dead = Shizuku.OnBinderDeadListener { shizukuReady = false }
        lifecycle.addObserver(observer)
        Shizuku.addRequestPermissionResultListener(permission)
        Shizuku.addBinderReceivedListenerSticky(received)
        Shizuku.addBinderDeadListener(dead)
        onDispose {
            lifecycle.removeObserver(observer)
            Shizuku.removeRequestPermissionResultListener(permission)
            Shizuku.removeBinderReceivedListener(received)
            Shizuku.removeBinderDeadListener(dead)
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
                    BasicComponent(
                        title = "绕过超级岛限制（仅 Shizuku）",
                        summary = "绕过超级岛系统签名验证限制",
                        insideMargin = PaddingValues(horizontal = 16.dp, vertical = 18.dp),
                        endActions = {
                            DictSwitch(shizuku) {
                                store.setShizuku(it)
                                if (it && !IslandShizuku.ready()) store.report(IslandShizuku.requestPermission())
                            }
                        },
                        onClick = {
                            val enabled = !shizuku
                            store.setShizuku(enabled)
                            if (enabled && !IslandShizuku.ready()) store.report(IslandShizuku.requestPermission())
                        },
                    )
                }
            }
        }
        if (style == NotificationStyle.HYPER_ISLAND) {
            Spacer(Modifier.height(16.dp))
            DictCard(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
                Column(Modifier.fillMaxWidth()) {
                    if (!shizuku) {
                        RadioRow("免高级权限（实验）", selected = route == IslandMode.AUROGON,
                            last = false, onClick = { store.selectRoute(IslandMode.AUROGON) })
                        RadioRow("直接发送 / LSPosed", selected = route == IslandMode.DIRECT,
                            last = true, onClick = { store.selectRoute(IslandMode.DIRECT) })
                    } else {
                        SettingsRow("Shizuku 授权", value = if (shizukuReady) "已授权" else "点击授权",
                            onClick = { store.report(IslandShizuku.requestPermission()) })
                    }
                }
            }
            Text("实验模式会短暂调整小米推送联网规则；直接发送需已解除白名单限制。",
                fontSize = 12.sp, color = DictTheme.palette.text3,
                modifier = Modifier.padding(horizontal = 34.dp, vertical = 8.dp))
        }
        Spacer(Modifier.height(16.dp))
        DictCard(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
        Column(Modifier.fillMaxWidth()) {
            SettingsRow("系统通知设置", value = "打开", onClick = {
                runCatching { context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)) }
                    .onFailure { store.report("无法打开系统通知设置") }
            })
            SettingsRow("发送测试通知", value = if (testing) "测试中" else "15 秒", onClick = {
                if (!testing && !restoring) {
                    if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context,
                            Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        testing = true
                        scope.launch {
                            val manager = context.getSystemService(NotificationManager::class.java)
                            val id = 17040
                            val delivery = HyperIslandDelivery(context, id)
                            try {
                                manager.createNotificationChannel(NotificationChannel("hyper-island-test", "通知测试", NotificationManager.IMPORTANCE_DEFAULT))
                                val intent = PendingIntent.getActivity(context, id, Intent(context, MainActivity::class.java),
                                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                                for (percent in listOf(15, 65, 100)) {
                                    val snapshot = TaskNotification("DictsBox 通知测试", "测试进度 · $percent%", WorkProgress("测试进度", percent))
                                    val notification = NotificationCompat.Builder(context, "hyper-island-test")
                                        .setSmallIcon(context.applicationInfo.icon).setContentTitle(snapshot.title)
                                        .setContentText(snapshot.text).setContentIntent(intent).setOngoing(true)
                                        .setOnlyAlertOnce(true).setProgress(100, percent, false).build()
                                    manager.notify(id, delivery.prepare(snapshot,
                                        NotificationAppearance.apply(context, snapshot, notification)))
                                    delivery.submit(snapshot, notification)
                                    delay(5000)
                                }
                            } catch (error: Exception) { store.report("测试中止：" + error.javaClass.simpleName) }
                            finally { delivery.close(removeNotification = true); testing = false }
                        }
                    }
                }
            })
            SettingsRow("恢复小米推送联网", value = if (restoring) "恢复中" else "执行", onClick = {
                if (!restoring && !testing) {
                    restoring = true
                    scope.launch {
                        try { store.report(withContext(Dispatchers.IO) { HyperIslandDelivery.restore(context) }) }
                        catch (error: Exception) { store.report("恢复失败：" + error.javaClass.simpleName) }
                        finally { restoring = false }
                    }
                }
            })
        }
        }
        Text(status, fontSize = 12.sp, color = DictTheme.palette.text2,
            modifier = Modifier.padding(horizontal = 34.dp, vertical = 12.dp))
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
