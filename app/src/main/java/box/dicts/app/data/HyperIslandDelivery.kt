package box.dicts.app.data

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import box.dicts.app.R
import android.os.Handler
import android.os.Looper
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
    @Volatile private var islandPublished = false
    private var last: Frame? = null
    private var expandedConfirmation: Long? = null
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
        claimNotification()
        val mode = settings.mode.value
        return if (mode != IslandMode.OFF && failedMode != mode && !settings.aurogonNeedsRestore && settings.supported(context) &&
            (mode != IslandMode.SHIZUKU || IslandShizuku.ready()) &&
            (mode == IslandMode.DIRECT || validatedMode == mode)) {
            runCatching { enrich(Frame(snapshot, notification)).also { islandPublished = true } }.getOrDefault(notification)
        } else notification
    }
    fun submit(snapshot: TaskNotification, notification: Notification): Unit = synchronized(ownership) {
        if (!closed) {
            claimNotification()
            val frame = Frame(snapshot, notification)
            last = frame
            frames.trySend(frame)
        }
    }
    private fun publish(frame: Frame, island: Boolean, expectedMode: IslandMode) = synchronized(ownership) {
        if (closed || last !== frame || settings.mode.value != expectedMode) return@synchronized
        val confirmation = frame.snapshot.taskId?.takeIf {
            frame.snapshot.category == TaskCategory.UPLOAD && frame.snapshot.confirmationTitle != null && !frame.snapshot.paused
        }
        val expand = island && confirmation != null && expandedConfirmation != confirmation
        val result = if (island) enrich(frame, expand) else NotificationAppearance.apply(context, frame.snapshot, frame.notification)
        manager.notify(notificationId, result)
        // Consume only after notify succeeds. prepare() always stays quiet and does not consume this request.
        if (expand) expandedConfirmation = confirmation
        islandPublished = island
    }
    private fun enrich(frame: Frame, expand: Boolean = false): Notification {
        val snapshot = frame.snapshot
        val notification = NotificationAppearance.apply(context, snapshot, frame.notification).clone()
        val extras = notification.extras
        extras.remove("miui.focus.rv.island.expand")
        extras.remove("miui.focus.rv")
        extras.remove("miui.focus.rvNight")
        extras.remove("miui.focus.param.custom")

        val actionTitles = notification.actions.orEmpty().map { it.title.toString() }
        val actions = Bundle()
        notification.actions.orEmpty().forEachIndexed { index, action ->
            actions.putParcelable("miui.focus.action_$index", action)
        }
        extras.putBundle("miui.focus.actions", actions)

        val logo = Icon.createWithResource(context, context.applicationInfo.icon)
        extras.putBundle("miui.focus.pics", Bundle().apply {
            putParcelable("miui.focus.pic_logo", logo)
            putParcelable("miui.focus.pic_logo_dark", logo)
        })
        extras.putString("miui.focus.param", HyperIslandPayload.build(
            snapshot, actionTitles, expand, description = expandedDescription(snapshot)))

        val confirmation = snapshot.category == TaskCategory.UPLOAD && snapshot.confirmationTitle != null
        if (!confirmation) {
            extras.putParcelable("miui.focus.rv.island.expand", expandedView(snapshot, notification))
            extras.putParcelable("miui.focus.rv", expandedView(snapshot, notification))
            extras.putParcelable("miui.focus.rvNight", expandedView(snapshot, notification, dark = true))
            extras.putString("miui.focus.param.custom", HyperIslandPayload.buildCustom(snapshot, expand))
        }
        extras.putBoolean("miui.island.updateNoFloat", !expand)
        return notification
    }

    internal fun expandedView(snapshot: TaskNotification, notification: Notification, dark: Boolean = false): RemoteViews =
        RemoteViews(context.packageName, R.layout.notification_island_expanded).apply {
            val titleColor = if (dark) Color.WHITE else Color.rgb(27, 36, 48)
            val descriptionColor = if (dark) Color.rgb(194, 204, 219) else Color.rgb(83, 97, 118)
            val title = notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
                ?.takeIf { it.isNotBlank() } ?: snapshot.title
            setImageViewIcon(R.id.island_logo, Icon.createWithResource(context, context.applicationInfo.icon))
            setTextViewText(R.id.island_title, title)
            setTextColor(R.id.island_title, titleColor)
            setTextColor(R.id.island_description, descriptionColor)
            setTextViewText(R.id.island_description, expandedDescription(snapshot))
            setViewVisibility(R.id.island_progress, View.GONE)

            val actions = notification.actions.orEmpty()
                .filter { snapshot.category != TaskCategory.DICTIONARY || it.title.toString() == "取消" }
                .filter { it.actionIntent != null }
                .take(2)
            when (actions.size) {
                0 -> setViewVisibility(R.id.island_buttons, View.GONE)
                1 -> {
                    val action = actions[0]
                    setTextViewText(R.id.island_action_single, action.title)
                    setOnClickPendingIntent(R.id.island_action_single, action.actionIntent)
                    setViewVisibility(R.id.island_action_single, View.VISIBLE)
                    setViewVisibility(R.id.island_action_first, View.GONE)
                    setViewVisibility(R.id.island_action_second, View.GONE)
                    setViewVisibility(R.id.island_buttons, View.VISIBLE)
                }
                else -> {
                    setViewVisibility(R.id.island_action_single, View.GONE)
                    actions.forEachIndexed { index, action ->
                        val viewId = if (index == 0) R.id.island_action_first else R.id.island_action_second
                        val primary = index == 1
                        val background = when {
                            primary -> R.drawable.island_button_blue
                            dark -> R.drawable.island_button_neutral
                            else -> R.drawable.island_button_neutral_light
                        }
                        setTextViewText(viewId, action.title)
                        setInt(viewId, "setBackgroundResource", background)
                        setTextColor(viewId, if (primary || dark) Color.WHITE else Color.rgb(27, 36, 48))
                        setOnClickPendingIntent(viewId, action.actionIntent)
                        setViewVisibility(viewId, View.VISIBLE)
                    }
                    setViewVisibility(R.id.island_buttons, View.VISIBLE)
                }
            }
            notification.contentIntent?.let { setOnClickPendingIntent(R.id.island_root, it) }
        }
    private fun expandedDescription(snapshot: TaskNotification): String {
        val transfer = snapshot.progress?.download
        if (snapshot.category != TaskCategory.DOWNLOAD || transfer == null || snapshot.paused) {
            return snapshot.text
        }
        val total = transfer.totalBytes?.let(::islandSize) ?: "总大小未知"
        val speed = transfer.bytesPerSecond?.let { "${islandSize(it)}/s" } ?: "—"
        val percent = snapshot.progress?.percent?.coerceIn(0, 100)?.let(HyperIslandPayload::compactPercent)
        val transferText = "${islandSize(transfer.downloadedBytes)}/$total｜$speed"
        return listOfNotNull(percent, transferText).joinToString(" · ")
    }

    private fun islandSize(bytes: Long): String {
        val units = arrayOf("B", "KiB", "MiB", "GiB")
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024 && unit < units.lastIndex) { value /= 1024; unit++ }
        val number = String.format(java.util.Locale.ROOT, "%.2f", value).trimEnd('0').trimEnd('.')
        return "$number ${units[unit]}"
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
        check(IslandAurogonGate(context).restore()) { "旧版联网规则未能恢复，请重启手机后重试" }
        if (mode == IslandMode.DIRECT) {
            publish(frame, true, mode)
            settings.report("已提交直接发送通知；是否上岛请在手机上确认")
            return
        }
        if (validatedMode == mode) {
            publish(frame, true, mode)
            return
        }
        val remote = IslandShizuku.connect(context)
        try {
            if (synchronized(ownership) { closed } || settings.mode.value != mode) return
            withIslandValidation(
                arm = {
                    val uid = context.packageManager.getPackageUid("com.xiaomi.xmsf", 0)
                    check(remote.gate.arm(uid)) { "Shizuku 防火墙接口不可用，未发送超级岛通知" }
                },
                publish = {
                    synchronized(ownership) { last }?.let { current ->
                        publish(current, true, mode)
                    }
                },
                awaitValidation = { delay(220L) },
                restore = { runCatching { remote.gate.restore() }.getOrDefault(false) },
            )
        } finally { remote.release() }
        validatedMode = mode
        settings.report("已提交实验通知并恢复联网规则；是否上岛请在手机上确认")
    }
    private fun claimNotification() = synchronized(removalOwners) {
        removalOwners[notificationId] = ownership
    }

    /** Request SystemUI's exit transition before removing its backing notification. */
    fun close(removeNotification: Boolean = false): Boolean {
        val animated = synchronized(ownership) {
            if (closed) return false
            closed = true
            val frame = last
            last = null
            if (!removeNotification) false else synchronized(removalOwners) {
                if (removalOwners[notificationId] !== ownership) false else {
                    val dismiss = if (islandPublished && frame != null) runCatching {
                        val active = runCatching {
                            manager.activeNotifications.firstOrNull { it.id == notificationId }?.notification
                        }.getOrNull()
                        (active ?: frame.notification).clone().apply {
                            val actionTitles = actions.orEmpty().map { it.title.toString() }
                            val nativeConfirmation = frame.snapshot.category == TaskCategory.UPLOAD &&
                                frame.snapshot.confirmationTitle != null
                            actions = emptyArray()
                            extras.remove("miui.focus.rv.island.expand")
                            extras.remove("miui.focus.rv")
                            extras.remove("miui.focus.rvNight")
                            extras.putString("miui.focus.param", HyperIslandPayload.dismissSystem(
                                frame.snapshot, actionTitles, expandedDescription(frame.snapshot)))
                            if (nativeConfirmation) {
                                extras.remove("miui.focus.param.custom")
                            } else {
                                extras.putString("miui.focus.param.custom",
                                    HyperIslandPayload.dismissCustom(frame.snapshot))
                            }
                            extras.remove("miui.focus.actions")
                        }
                    }.getOrNull() else null
                    val sent = dismiss != null && runCatching { manager.notify(notificationId, dismiss) }.isSuccess
                    if (sent) {
                        main.postDelayed({
                            synchronized(removalOwners) {
                                // A newer task with the same category owns its own notification.
                                if (removalOwners[notificationId] === ownership) {
                                    manager.cancel(notificationId)
                                    removalOwners.remove(notificationId)
                                }
                            }
                        }, CLOSE_ANIMATION_GRACE_MS)
                    } else {
                        manager.cancel(notificationId)
                        removalOwners.remove(notificationId)
                    }
                    sent
                }
            }
        }
        frames.close()
        modeJob.cancel()
        return animated
    }
    companion object {
        private const val CLOSE_ANIMATION_GRACE_MS = 700L
        private val main = Handler(Looper.getMainLooper())
        private val removalOwners = mutableMapOf<Int, Any>()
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
