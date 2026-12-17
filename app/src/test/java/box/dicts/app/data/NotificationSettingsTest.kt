package box.dicts.app.data

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotificationSettingsTest {
    @Test fun legacyChoiceMigratesAndStyleSwitchPreservesIslandOptions() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("hyper-island", Context.MODE_PRIVATE)
        prefs.edit().clear().putString("mode", "SHIZUKU").commit()
        val settings = HyperIslandSettings(context)
        assertFalse(settings.notificationUnlocked.value)
        assertEquals(NotificationStyle.HYPER_ISLAND, settings.style.value)
        assertTrue(settings.shizuku.value)
        assertEquals(IslandMode.SHIZUKU, settings.mode.value)

        settings.selectStyle(NotificationStyle.STANDARD)
        assertEquals(IslandMode.OFF, settings.mode.value)
        settings.selectStyle(NotificationStyle.LIVE_ACTIVITY)
        assertEquals(IslandMode.OFF, settings.mode.value)
        settings.selectStyle(NotificationStyle.HYPER_ISLAND)
        assertEquals(IslandMode.SHIZUKU, settings.mode.value)
        settings.setShizuku(false)
        settings.selectRoute(IslandMode.DIRECT)
        assertEquals(IslandMode.DIRECT, settings.mode.value)
        settings.setShizuku(true)
        settings.setShizuku(false)
        assertEquals(IslandMode.DIRECT, settings.mode.value)
        assertTrue(settings.toggleNotificationVisibility())

        val reopened = HyperIslandSettings(context)
        assertTrue(reopened.notificationUnlocked.value)
        assertEquals(NotificationStyle.HYPER_ISLAND, reopened.style.value)
        assertEquals(IslandMode.DIRECT, reopened.mode.value)
        assertFalse(reopened.shizuku.value)
    }

    @Test fun selectingAnImplementationReplacesShizukuAndPersistsTheChoice() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("hyper-island", Context.MODE_PRIVATE).edit().clear().commit()
        val settings = HyperIslandSettings(context)
        settings.selectStyle(NotificationStyle.HYPER_ISLAND)
        settings.setShizuku(true)
        assertEquals(IslandMode.SHIZUKU, settings.mode.value)

        settings.selectRoute(IslandMode.DIRECT)
        assertFalse(settings.shizuku.value)
        assertEquals(IslandMode.DIRECT, settings.mode.value)
        assertEquals(IslandMode.DIRECT, HyperIslandSettings(context).mode.value)

        settings.setShizuku(true)
        assertEquals(IslandMode.SHIZUKU, settings.mode.value)
        settings.selectRoute(IslandMode.AUROGON)
        assertFalse(settings.shizuku.value)
        assertEquals(IslandMode.AUROGON, settings.mode.value)
        assertEquals(IslandMode.AUROGON, HyperIslandSettings(context).mode.value)
    }

    @Test fun hidingAndRevealingEntryPreservesNotificationChoicesAcrossReopens() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("hyper-island", Context.MODE_PRIVATE).edit().clear().commit()
        val settings = HyperIslandSettings(context)
        settings.selectStyle(NotificationStyle.HYPER_ISLAND)
        settings.selectRoute(IslandMode.DIRECT)
        settings.setShizuku(true)
        assertTrue(settings.toggleNotificationVisibility())
        assertFalse(settings.toggleNotificationVisibility())

        val hidden = HyperIslandSettings(context)
        assertFalse(hidden.notificationUnlocked.value)
        assertEquals(NotificationStyle.HYPER_ISLAND, hidden.style.value)
        assertEquals(IslandMode.SHIZUKU, hidden.mode.value)
        assertEquals(IslandMode.DIRECT, hidden.route.value)
        assertTrue(hidden.toggleNotificationVisibility())

        val visible = HyperIslandSettings(context)
        assertTrue(visible.notificationUnlocked.value)
        assertEquals(NotificationStyle.HYPER_ISLAND, visible.style.value)
        assertEquals(IslandMode.SHIZUKU, visible.mode.value)
        assertEquals(IslandMode.DIRECT, visible.route.value)
    }

    @Test fun existingDefaultRetainsLiveActivityAndHidesEntry() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("hyper-island", Context.MODE_PRIVATE).edit().clear().commit()
        val settings = HyperIslandSettings(context)
        assertEquals(NotificationStyle.LIVE_ACTIVITY, settings.style.value)
        assertEquals(IslandMode.OFF, settings.mode.value)
        assertFalse(settings.notificationUnlocked.value)
    }
    @Test fun channelsMigrateWithoutSharingUserSettings() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        manager.createNotificationChannel(android.app.NotificationChannel("dictionary-background-tasks", "词库后台任务", 2))
        manager.createNotificationChannel(android.app.NotificationChannel("hyper-island-test", "通知测试", 2))
        TaskNotificationChannels.initialize(context)
        assertNull(manager.getNotificationChannel("dictionary-background-tasks"))
        assertNull(manager.getNotificationChannel("hyper-island-test"))
        TaskCategory.entries.forEach { assertEquals(it.title, manager.getNotificationChannel(it.channelId).name.toString()) }
        assertEquals(3, TaskCategory.entries.map { it.channelId }.toSet().size)
        assertEquals(3, TaskCategory.entries.map { it.notificationId }.toSet().size)
    }

    @Test fun expandedViewsKeepStageWithoutPercentageAndUseCompactDictionaryCancel() {
        val context = RuntimeEnvironment.getApplication()
        val delivery = HyperIslandDelivery(context, 19000)
        try {
            for (category in TaskCategory.entries) {
                val snapshot = TaskNotification(category.title, "阶段说明 · 第 1 个文件 · 65% · 已暂停", WorkProgress("阶段", 65), category = category)
                val intent = android.app.PendingIntent.getActivity(context, 19000,
                    android.content.Intent(context, box.dicts.app.MainActivity::class.java), android.app.PendingIntent.FLAG_IMMUTABLE)
                val notification = android.app.Notification.Builder(context, category.channelId)
                    .setSmallIcon(context.applicationInfo.icon)
                    .addAction(android.app.Notification.Action.Builder(0, "取消", intent).build())
                    .addAction(android.app.Notification.Action.Builder(0, "暂停", intent).build()).build()
                val view = delivery.expandedView(snapshot, notification).apply(context, android.widget.FrameLayout(context))
                assertEquals("阶段说明 · 第 1 个文件 · 已暂停", view.findViewById<android.widget.TextView>(box.dicts.app.R.id.island_description).text.toString())
                val ring = view.findViewById<android.widget.ImageView>(box.dicts.app.R.id.island_progress)
                assertEquals("65", ring.contentDescription.toString())
                assertEquals((64 * context.resources.displayMetrics.density).toInt(), ring.layoutParams.width)
                val first = view.findViewById<android.widget.TextView>(box.dicts.app.R.id.island_action_first)
                assertEquals("取消", first.text.toString())
                assertEquals((36 * context.resources.displayMetrics.density).toInt(), first.layoutParams.height)
                val second = view.findViewById<android.widget.TextView>(box.dicts.app.R.id.island_action_second)
                assertEquals(if (category == TaskCategory.DICTIONARY) android.view.View.GONE else android.view.View.VISIBLE, second.visibility)
            }
        } finally { delivery.close() }
    }
    @Test fun islandDismissalWaitsForExitAndCannotRemoveANewerCategoryOwner() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val id = 19002
        val notification = android.app.Notification.Builder(context, TaskCategory.UPLOAD.channelId)
            .setSmallIcon(context.applicationInfo.icon).build()
        val snapshot = TaskNotification("上传", "检查文件", WorkProgress("检查", 25), category = TaskCategory.UPLOAD)
        val first = HyperIslandDelivery(context, id)
        val second = HyperIslandDelivery(context, id)
        try {
            // Reproduce an already-delivered OEM island without requiring Xiaomi's SystemUI in Robolectric.
            val ownerField = HyperIslandDelivery::class.java.getDeclaredField("ownership").apply { isAccessible = true }
            val publishedField = HyperIslandDelivery::class.java.getDeclaredField("islandPublished").apply { isAccessible = true }
            synchronized(ownerField.get(first)) {
                first.submit(snapshot, notification)
                publishedField.setBoolean(first, true)
                assertTrue(first.close(removeNotification = true))
            }
            val closing = manager.activeNotifications.single { it.id == id }.notification
            val island = org.json.JSONObject(closing.extras.getString("miui.focus.param.custom")).getJSONObject("param_island")
            assertTrue(island.getBoolean("dismissIsland"))
            assertTrue(island.getBoolean("needCloseAnimation"))
            assertTrue(closing.actions.isEmpty())
            // Repeated service cleanup must not turn the pending exit into immediate removal.
            assertFalse(first.close(removeNotification = true))
            assertTrue(manager.activeNotifications.any { it.id == id })
            second.prepare(snapshot, notification)
            manager.notify(id, notification)
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
            assertTrue(manager.activeNotifications.any { it.id == id })
            assertFalse(second.close(removeNotification = true))
            assertFalse(manager.activeNotifications.any { it.id == id })
        } finally { first.close(removeNotification = true); second.close(removeNotification = true) }
    }

    @Test fun islandDismissalEventuallyRemovesItsOwnNotification() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val id = 19003
        val delivery = HyperIslandDelivery(context, id)
        try {
            val notification = android.app.Notification.Builder(context, TaskCategory.UPLOAD.channelId)
                .setSmallIcon(context.applicationInfo.icon).build()
            val ownerField = HyperIslandDelivery::class.java.getDeclaredField("ownership").apply { isAccessible = true }
            synchronized(ownerField.get(delivery)) {
                delivery.submit(TaskNotification("上传", "检查文件", category = TaskCategory.UPLOAD), notification)
                HyperIslandDelivery::class.java.getDeclaredField("islandPublished").apply { isAccessible = true }
                    .setBoolean(delivery, true)
                assertTrue(delivery.close(removeNotification = true))
            }
            assertTrue(manager.activeNotifications.any { it.id == id })
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
            assertFalse(manager.activeNotifications.any { it.id == id })
        } finally { delivery.close(removeNotification = true) }
    }

    @Test fun uploadCheckHasExpandedRingBeforeFileCountIsKnown() {
        val context = RuntimeEnvironment.getApplication()
        val delivery = HyperIslandDelivery(context, 19001)
        try {
            val notification = android.app.Notification.Builder(context, TaskCategory.UPLOAD.channelId)
                .setSmallIcon(context.applicationInfo.icon).build()
            val view = delivery.expandedView(TaskNotification("检查上传文件", "枚举文件",
                WorkProgress("枚举文件"), category = TaskCategory.UPLOAD), notification)
                .apply(context, android.widget.FrameLayout(context))
            val ring = view.findViewById<android.widget.ImageView>(box.dicts.app.R.id.island_progress)
            assertEquals(android.view.View.VISIBLE, ring.visibility)
            assertEquals("检查中", ring.contentDescription.toString())
            assertNotNull(ring.drawable)
        } finally { delivery.close() }
    }
}
