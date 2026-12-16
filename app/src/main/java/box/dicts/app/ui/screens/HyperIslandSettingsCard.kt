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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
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
import box.dicts.app.data.IslandMode
import box.dicts.app.data.IslandShizuku
import box.dicts.app.data.TaskNotification
import box.dicts.app.data.WorkProgress
import box.dicts.app.ui.components.DictCard
import box.dicts.app.ui.components.DictWindowDialog
import box.dicts.app.ui.theme.DictTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import top.yukonga.miuix.kmp.basic.Text

@Composable
internal fun HyperIslandSettingsCard() {
    val context = LocalContext.current
    val store = remember { HyperIslandSettings.get(context) }
    val mode by store.mode.collectAsState()
    val status by store.status.collectAsState()
    var open by remember { mutableStateOf(false) }
    var pendingMode by remember { mutableStateOf<IslandMode?>(null) }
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
    DictCard(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
        SettingsRow("超级岛", value = mode.title, upDownArrow = false, onClick = { open = true })
    }
    if (open) DictWindowDialog(show = true, title = "超级岛", onDismissRequest = { open = false }) {
        Column(Modifier.heightIn(max = 500.dp).verticalScroll(rememberScrollState())) {
            Text("适配目标：HyperOS 4 / Android 17。普通进度通知始终保留，显示效果需真机确认。",
                fontSize = 13.sp, color = DictTheme.palette.text2)
            Spacer(Modifier.height(12.dp))
            IslandMode.entries.forEach { option ->
                RadioRow(option.title, selected = mode == option, last = false, onClick = {
                    if (option == IslandMode.AUROGON || option == IslandMode.SHIZUKU) pendingMode = option
                    else store.select(option)
                })
                Text(option.description, fontSize = 12.sp, color = DictTheme.palette.text2,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
            }
            SettingsRow("Shizuku 授权", value = if (shizukuReady) "已授权" else "点击授权",
                onClick = { store.report(IslandShizuku.requestPermission()) })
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
                                manager.createNotificationChannel(NotificationChannel("hyper-island-test", "超级岛测试", NotificationManager.IMPORTANCE_DEFAULT))
                                val intent = PendingIntent.getActivity(context, id, Intent(context, MainActivity::class.java),
                                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                                for (percent in listOf(15, 65, 100)) {
                                    val snapshot = TaskNotification("DictsBox 超级岛测试", "测试进度 · $percent%", WorkProgress("测试进度", percent))
                                    val notification = NotificationCompat.Builder(context, "hyper-island-test")
                                        .setSmallIcon(context.applicationInfo.icon).setContentTitle(snapshot.title)
                                        .setContentText(snapshot.text).setContentIntent(intent).setOngoing(true)
                                        .setOnlyAlertOnce(true).setProgress(100, percent, false).build()
                                    manager.notify(id, notification)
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
            Text(status, fontSize = 12.sp, color = DictTheme.palette.text2,
                modifier = Modifier.padding(10.dp))
        }
    }
    pendingMode?.let { selected ->
        DictWindowDialog(show = true, title = "启用实验模式", onDismissRequest = { pendingMode = null }) {
            Text("此模式会短暂调整小米推送服务的联网规则，可能影响消息到达。系统更新后可能失效。若恢复失败，请使用恢复入口或重启手机。",
                fontSize = 14.sp)
            SettingsRow("启用「" + selected.title + "」", value = "确认", onClick = {
                store.select(selected)
                pendingMode = null
            })
            SettingsRow("取消", value = "返回", onClick = { pendingMode = null })
        }
    }
}
