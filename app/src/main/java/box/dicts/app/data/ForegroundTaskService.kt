package box.dicts.app.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.util.concurrent.atomic.AtomicBoolean
import box.dicts.app.DictApplication
import box.dicts.app.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Main-thread service bridge. Closing a lease off Main posts only its bookkeeping, never its IO. */
internal class ForegroundTasks(private val context: Context) : BackgroundWork {
    private val registry = BackgroundTaskRegistry()
    private val main = Handler(Looper.getMainLooper())
    private val _running = MutableStateFlow(false)
    val running = _running.asStateFlow()
    var notificationPermissionRequested = false
    var service: ForegroundTaskService? = null

    private val refreshPending = AtomicBoolean()

    override fun begin(label: String, onStop: () -> Unit): ProgressLease {
        check(Looper.myLooper() == Looper.getMainLooper()) { "后台任务必须从主线程启动" }
        val first = registry.labels().isEmpty()
        val id = registry.add(label, onStop)
        try {
            if (first) ContextCompat.startForegroundService(context, Intent(context, ForegroundTaskService::class.java))
            _running.value = true
            service?.refresh()
        } catch (error: Exception) {
            registry.remove(id)
            _running.value = registry.labels().isNotEmpty()
            throw error
        }
        return object : ProgressLease {
            private val closed = AtomicBoolean()

            override fun update(progress: WorkProgress) {
                if (closed.get() || !registry.update(id, progress)) return
                if (refreshPending.compareAndSet(false, true)) {
                    main.postDelayed({
                        refreshPending.set(false)
                        service?.refresh()
                    }, 500L)
                }
            }

            override fun close() {
                if (!closed.compareAndSet(false, true)) return
                val finish = Runnable {
                    registry.remove(id)
                    _running.value = registry.labels().isNotEmpty()
                    service?.refresh()
                }
                if (Looper.myLooper() == Looper.getMainLooper()) finish.run() else main.post(finish)
            }
        }
    }
    fun snapshot() = registry.snapshot()
    fun labels(): List<String> = registry.labels()
    fun stopAll() = registry.stopAll()
}

/** Only user-started work; START_NOT_STICKY deliberately avoids replaying uncertain remote/SAF IO. */
class ForegroundTaskService : Service() {
    private val tasks get() = (application as DictApplication).backgroundTasks
    private val notifications get() = requireNotNull(getSystemService(NotificationManager::class.java))
    private var started = false
    private var shuttingDown = false
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        tasks.service = this
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "词库后台任务", NotificationManager.IMPORTANCE_LOW))
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        shuttingDown = false
        try {
            // Even already-finished short tasks must satisfy the foreground-start deadline.
            postNotification { notification ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                } else {
                    startForeground(NOTIFICATION, notification)
                }
            }
            started = true
            if (tasks.labels().isEmpty()) shutdown() else {
                if (wakeLock?.isHeld != true) {
                    wakeLock = requireNotNull(getSystemService(PowerManager::class.java))
                        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, packageName + ":dictionary-tasks")
                        .apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
                }
            }
        } catch (_: Exception) {
            tasks.stopAll()
            shutdown()
        }
        return START_NOT_STICKY
    }
    internal fun refresh() {
        if (!started) return
        if (tasks.labels().isEmpty()) {
            shutdown()
            return
        }
        try {
            postNotification { notifications.notify(NOTIFICATION, it) }
        } catch (error: Exception) {
            // The foreground service is already running. A failed refresh must not abort its work.
            android.util.Log.w("ForegroundTaskService", "无法刷新后台任务通知", error)
        }
    }

    private fun postNotification(post: (Notification) -> Unit) {
        val snapshot = tasks.snapshot()
        if (snapshot.progress != null && Build.VERSION.SDK_INT >= 36) {
            try {
                if (NotificationManagerCompat.from(this).canPostPromotedNotifications()) {
                    val candidate = notification(snapshot, promote = true)
                    if (NotificationCompat.hasPromotableCharacteristics(candidate)) {
                        post(candidate)
                        return
                    }
                }
            } catch (error: Exception) {
                android.util.Log.w("ForegroundTaskService", "实时通知不可用，改用普通进度通知", error)
            }
        }
        post(notification(snapshot, promote = false))
    }

    private fun notification(snapshot: TaskNotification, promote: Boolean): Notification {
        val returnToApp = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(snapshot.title)
            .setContentText(snapshot.text)
            .setContentIntent(returnToApp)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        snapshot.progress?.let { progress ->
            builder.setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setProgress(100, progress.percent ?: 0, progress.percent == null)
            if (promote) {
                builder.setRequestPromotedOngoing(true)
                    .setShortCriticalText(progress.percent?.let { "$it%" } ?: progress.stage.substringBefore(" · ").take(4))
            }
        }
        return builder.build()
    }
    override fun onTimeout(startId: Int, fgsType: Int) {
        // Do not wait on QuickJS/provider/network shutdown on Main, or restart the queue.
        tasks.stopAll()
        shutdown()
    }
    private fun shutdown() {
        shuttingDown = true
        started = false
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }
    override fun onDestroy() {
        if (tasks.service === this) {
            tasks.service = null
            if (!shuttingDown) tasks.stopAll()
        }
        releaseWakeLock()
        super.onDestroy()
    }
    private companion object {
        const val CHANNEL = "dictionary-background-tasks"
        const val NOTIFICATION = 1001
    }
}
