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
import java.io.Closeable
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

    override fun begin(label: String, onStop: () -> Unit): Closeable {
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
        val closed = AtomicBoolean()
        return Closeable {
            if (closed.compareAndSet(false, true)) {
                val finish = Runnable {
                    registry.remove(id)
                    _running.value = registry.labels().isNotEmpty()
                    service?.refresh()
                }
                if (Looper.myLooper() == Looper.getMainLooper()) finish.run() else main.post(finish)
            }
        }
    }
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
            val foregroundNotification = notification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION, foregroundNotification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION, foregroundNotification)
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
        if (tasks.labels().isEmpty()) shutdown()
        else notifications.notify(NOTIFICATION, notification())
    }
    private fun notification(): Notification {
        val returnToApp = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("词库后台任务")
            .setContentText(tasks.labels().distinct().joinToString(" · ").ifEmpty { "任务已结束" })
            .setContentIntent(returnToApp)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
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
