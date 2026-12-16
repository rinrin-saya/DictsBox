package box.dicts.app.data

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Bundle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The ordinary foreground notification is posted synchronously before this optional enhancement. */
internal class HyperIslandDelivery(context: Context, private val notificationId: Int) {
    private val context = context.applicationContext
    private val settings = HyperIslandSettings.get(context)
    private val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
    private data class Frame(val snapshot: TaskNotification, val notification: Notification)
    private val frames = Channel<Frame>(Channel.CONFLATED)
    private val ownership = Any()
    private var closed = false
    private var last: Frame? = null
    @Volatile private var failedMode: IslandMode? = null
    @Volatile private var validatedMode: IslandMode? = null
    private val modeJob = scope.launch {
        settings.mode.collect {
            synchronized(ownership) {
                failedMode = null
                validatedMode = null
                last?.let { frame -> if (!closed) frames.trySend(frame) }
            }
        }
    }
    init {
        scope.launch {
            for (frame in frames) transaction.withLock {
                try { deliver(frame) }
                catch (error: Exception) {
                    failedMode = settings.mode.value
                    synchronized(ownership) { last }?.let { current ->
                        runCatching { publish(current, false, settings.mode.value) }
                    }
                    settings.report("超级岛发送失败：" + (error.message ?: error.javaClass.simpleName))
                    android.util.Log.w("HyperIsland", "Optional notification enhancement failed", error)
                }
            }
        }
    }
    fun prepare(snapshot: TaskNotification, notification: Notification): Notification {
        val mode = settings.mode.value
        return if (mode != IslandMode.OFF && failedMode != mode && settings.supported(context) &&
            (mode != IslandMode.SHIZUKU || IslandShizuku.ready()) &&
            (mode == IslandMode.DIRECT || validatedMode == mode)) {
            runCatching { enrich(Frame(snapshot, notification)) }.getOrDefault(notification)
        } else notification
    }
    fun submit(snapshot: TaskNotification, notification: Notification): Unit = synchronized(ownership) {
        if (!closed) {
            val frame = Frame(snapshot, notification)
            last = frame
            frames.trySend(frame)
        }
    }
    private fun publish(frame: Frame, island: Boolean, expectedMode: IslandMode) = synchronized(ownership) {
        if (closed || last !== frame || settings.mode.value != expectedMode) return@synchronized
        val result = if (island) enrich(frame) else NotificationAppearance.apply(context, frame.snapshot, frame.notification)
        manager.notify(notificationId, result)
    }
    private fun enrich(frame: Frame): Notification {
        val notification = NotificationAppearance.apply(context, frame.snapshot, frame.notification).clone()
        val resources = Bundle()
        notification.actions.orEmpty().forEachIndexed { index, action ->
            resources.putParcelable("miui.focus.action_$index", action)
        }
        notification.extras.putBundle("miui.focus.actions", resources)
        notification.extras.putBundle("miui.focus.pics", Bundle().apply {
            putParcelable("miui.focus.pic_logo", Icon.createWithResource(context, context.applicationInfo.icon))
        })
        notification.extras.putString("miui.focus.param", HyperIslandPayload.build(frame.snapshot,
            notification.actions.orEmpty().map { it.title.toString() }))
        notification.extras.putBoolean("miui.island.updateNoFloat", true)
        return notification
    }
    private suspend fun deliver(frame: Frame) {
        val mode = settings.mode.value
        if (synchronized(ownership) { closed || last !== frame }) return
        if (mode == IslandMode.OFF || !settings.supported(context)) {
            publish(frame, false, mode)
            if (mode != IslandMode.OFF) settings.report("当前系统未检测到 Android 17 超级岛协议，已使用普通通知")
            return
        }
        if (mode == IslandMode.SHIZUKU && !IslandShizuku.ready()) {
            validatedMode = null
            publish(frame, false, mode)
            settings.report("Shizuku 未运行或授权已撤销，已保留普通通知")
            return
        }
        if (failedMode == mode) return
        if (mode == IslandMode.DIRECT) {
            publish(frame, true, mode)
            settings.report("已提交直接发送通知；是否上岛请在手机上确认")
            return
        }
        if (validatedMode == mode) {
            publish(frame, true, mode)
            return
        }
        check(!settings.aurogonNeedsRestore) { "存在未恢复的联网状态，请先点击恢复" }
        var remote: IslandShizuku.Connection? = null
        val local = IslandAurogonGate(context)
        try {
            if (mode == IslandMode.SHIZUKU) remote = IslandShizuku.connect(context)
            if (synchronized(ownership) { closed } || settings.mode.value != mode) return
            val connection = remote
            withIslandValidation(
                arm = {
                    if (connection != null) {
                        val uid = context.packageManager.getPackageUid("com.xiaomi.xmsf", 0)
                        check(connection.gate.arm(uid)) { "Shizuku 防火墙接口不可用，未发送超级岛通知" }
                    } else local.arm()
                },
                publish = {
                    synchronized(ownership) { last }?.let { current -> publish(current, true, mode) }
                },
                awaitValidation = { delay(220L) },
                restore = {
                    if (connection != null) runCatching { connection.gate.restore() }.getOrDefault(false)
                    else local.restore()
                },
            )
        } finally { remote?.release() }
        validatedMode = mode
        settings.report("已提交实验通知并恢复联网规则；是否上岛请在手机上确认")
    }
    fun close(removeNotification: Boolean = false) {
        synchronized(ownership) {
            closed = true
            last = null
            if (removeNotification) manager.cancel(notificationId)
        }
        frames.close()
        modeJob.cancel()
    }
    companion object {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val transaction = Mutex()
        suspend fun restore(context: Context): String = transaction.withLock {
            val local = IslandAurogonGate(context).restore()
            var privileged = true
            if (IslandShizuku.ready()) {
                privileged = runCatching {
                    val connection = IslandShizuku.connect(context)
                    try { connection.gate.restore() } finally { connection.release() }
                }.getOrDefault(false)
            }
            if (local && privileged) "已执行联网恢复；若此前异常仍持续，请重启手机"
            else "联网恢复未完成，请保留 Shizuku 运行并重试，或重启手机"
        }
    }
}
