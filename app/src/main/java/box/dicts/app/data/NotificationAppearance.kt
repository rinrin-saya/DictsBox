package box.dicts.app.data

import android.app.Notification
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/** Apply the selected presentation to a standard notification, including after a settings change. */
internal object NotificationAppearance {
    fun apply(context: Context, snapshot: TaskNotification, source: Notification): Notification {
        if (Build.VERSION.SDK_INT < 36) return source
        val builder = runCatching { Notification.Builder.recoverBuilder(context, source)
            .setRequestPromotedOngoing(false) }.getOrElse { return source }
        val ordinary = runCatching { builder.build() }.getOrElse { return source }
        if (HyperIslandSettings.get(context).style.value != NotificationStyle.LIVE_ACTIVITY || snapshot.progress == null)
            return ordinary
        return try {
            if (!NotificationManagerCompat.from(context).canPostPromotedNotifications()) return ordinary
            val progress = snapshot.progress
            val candidate = builder.setRequestPromotedOngoing(true)
                .setShortCriticalText(progress.percent?.let { "$it%" }
                    ?: progress.stage.substringBefore(" · ").take(4)).build()
            if (NotificationCompat.hasPromotableCharacteristics(candidate)) candidate else ordinary
        } catch (_: Exception) { ordinary }
    }
}
