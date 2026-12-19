package box.dicts.app.data

import android.content.Context
import box.dicts.app.R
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

    @Test fun retiredLocalRoutesUseDirectDeliveryAndKeepTheRecoveryMarker() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("hyper-island", Context.MODE_PRIVATE)
        for (legacy in listOf(true, false)) {
            for (route in listOf("AUROGON", "DIRECT")) {
                val editor = prefs.edit().clear().putBoolean("aurogon-needs-restore", true)
                if (legacy) editor.putString("mode", route)
                else editor.putString("style", "HYPER_ISLAND").putString("local-route", route)
                editor.commit()
                val settings = HyperIslandSettings(context)
                assertEquals(NotificationStyle.HYPER_ISLAND, settings.style.value)
                assertFalse(settings.shizuku.value)
                assertEquals(IslandMode.DIRECT, settings.mode.value)
                assertTrue(settings.aurogonNeedsRestore)
                settings.setShizuku(true)
                assertEquals(IslandMode.SHIZUKU, settings.mode.value)
                settings.setShizuku(false)
                assertEquals(IslandMode.DIRECT, HyperIslandSettings(context).mode.value)
                assertTrue(HyperIslandSettings(context).aurogonNeedsRestore)
            }
        }
    }

    @Test fun hidingAndRevealingEntryPreservesNotificationChoicesAcrossReopens() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("hyper-island", Context.MODE_PRIVATE).edit().clear().commit()
        val settings = HyperIslandSettings(context)
        settings.selectStyle(NotificationStyle.HYPER_ISLAND)
        settings.setShizuku(true)
        assertTrue(settings.toggleNotificationVisibility())
        assertFalse(settings.toggleNotificationVisibility())

        val hidden = HyperIslandSettings(context)
        assertFalse(hidden.notificationUnlocked.value)
        assertEquals(NotificationStyle.HYPER_ISLAND, hidden.style.value)
        assertEquals(IslandMode.SHIZUKU, hidden.mode.value)
        assertTrue(hidden.toggleNotificationVisibility())

        val visible = HyperIslandSettings(context)
        assertTrue(visible.notificationUnlocked.value)
        assertEquals(NotificationStyle.HYPER_ISLAND, visible.style.value)
        assertEquals(IslandMode.SHIZUKU, visible.mode.value)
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

    @Test fun nativePayloadKeepsStageAndUsesCompactDictionaryCancel() {
        for (category in TaskCategory.entries) {
            val snapshot = TaskNotification(category.title, "阶段说明 · 第 1 个文件 · 65% · 已暂停",
                WorkProgress("阶段", 65), paused = true, category = category)
            val param = org.json.JSONObject(HyperIslandPayload.build(snapshot, listOf("取消", "暂停")))
                .getJSONObject("param_v2")
            assertEquals("已暂停", param.getString("ticker"))
            assertEquals(snapshot.text, param.getJSONObject("coverInfo").getString("content"))
            val buttons = if (param.has("textButton")) param.getJSONArray("textButton") else org.json.JSONArray()
            assertEquals(if (category == TaskCategory.DICTIONARY) 1 else 2, buttons.length())
            assertEquals("取消", buttons.getJSONObject(0).getString("actionTitle"))
            val area = param.getJSONObject("param_island").getJSONObject("bigIslandArea")
            assertFalse(area.getJSONObject("imageTextInfoLeft").getJSONObject("textInfo").has("content"))
            assertEquals(65, area.getJSONObject("progressTextInfo").getJSONObject("progressInfo").getInt("progress"))
            assertFalse(area.has("picInfo"))
        }
    }

    @Test fun nativeProgressUsesSystemDirectionAndThemeColorsWithoutBitmapArtwork() {
        for (percent in listOf(0, 1, 25, 65, 100)) {
            val param = org.json.JSONObject(HyperIslandPayload.build(
                TaskNotification("下载", "下载中", WorkProgress("下载中", percent), category = TaskCategory.DOWNLOAD),
                emptyList())).getJSONObject("param_v2")
            val progress = param.getJSONObject("param_island").getJSONObject("bigIslandArea")
                .getJSONObject("progressTextInfo").getJSONObject("progressInfo")
            assertEquals(percent, progress.getInt("progress"))
            assertEquals("#3482FF", progress.getString("colorReach"))
            assertEquals("#40516C", progress.getString("colorUnReach"))
            assertTrue(progress.getBoolean("isCCW"))
            assertFalse(param.has("picInfo"))
        }
    }

    @Test fun uploadConfirmationShowsCountsWithoutAnyProgressRing() {
        val summary = "新增 4 个 · 修改 2 个"
        val confirmation = TaskNotification("确认上传", summary,
            WorkProgress(summary, confirmationTitle = "上传"), taskId = 7L,
            category = TaskCategory.UPLOAD, confirmationTitle = "上传")
        val param = org.json.JSONObject(HyperIslandPayload.build(confirmation, listOf("取消", "上传")))
            .getJSONObject("param_v2")
        assertEquals("确认上传", param.getString("ticker"))
        assertFalse(param.has("picInfo"))
        val area = param.getJSONObject("param_island").getJSONObject("bigIslandArea")
        assertFalse(area.has("progressTextInfo"))
        assertEquals(summary, area.getJSONObject("imageTextInfoLeft").getJSONObject("textInfo").getString("content"))
        assertEquals(summary, param.getJSONObject("coverInfo").getString("content"))
    }

    @Test fun uploadConfirmationRequestsExpansionOnlyOnItsFirstSuccessfulPublication() {
        val context = RuntimeEnvironment.getApplication()
        val id = 19006
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val delivery = HyperIslandDelivery(context, id)
        try {
            val notification = android.app.Notification.Builder(context, TaskCategory.UPLOAD.channelId)
                .setSmallIcon(context.applicationInfo.icon).build()
            val owner = HyperIslandDelivery::class.java.getDeclaredField("ownership").apply { isAccessible = true }
            val last = HyperIslandDelivery::class.java.getDeclaredField("last").apply { isAccessible = true }
            val publish = HyperIslandDelivery::class.java.getDeclaredMethod("publish", last.type,
                java.lang.Boolean.TYPE, IslandMode::class.java).apply { isAccessible = true }
            val checking = TaskNotification("检查文件", "检查文件", WorkProgress("检查文件", 100),
                taskId = 1L, category = TaskCategory.UPLOAD)
            val confirmation = checking.copy(title = "确认上传", text = "等待确认上传",
                progress = WorkProgress("等待确认上传", confirmationTitle = "上传"), confirmationTitle = "上传")
            synchronized(owner.get(delivery)) {
                fun send(snapshot: TaskNotification, island: Boolean = true): Boolean {
                    delivery.submit(snapshot, notification)
                    publish.invoke(delivery, last.get(delivery), island, HyperIslandSettings.get(context).mode.value)
                    val sent = manager.activeNotifications.single { it.id == id }.notification
                    if (!island) return sent.extras.containsKey("miui.focus.param")
                    val native = snapshot.category == TaskCategory.UPLOAD && snapshot.confirmationTitle != null
                    if (native) {
                        assertFalse(sent.extras.containsKey("miui.focus.rv"))
                        assertFalse(sent.extras.containsKey("miui.focus.rv.island.expand"))
                        assertFalse(sent.extras.containsKey("miui.focus.rvNight"))
                        assertFalse(sent.extras.containsKey("miui.focus.param.custom"))
                    } else {
                        assertNotNull(sent.extras.getParcelable<android.widget.RemoteViews>("miui.focus.rv"))
                        assertNotNull(sent.extras.getParcelable<android.widget.RemoteViews>("miui.focus.rv.island.expand"))
                        assertNotNull(sent.extras.getParcelable<android.widget.RemoteViews>("miui.focus.rvNight"))
                        assertNotNull(sent.extras.getString("miui.focus.param.custom"))
                    }
                    val param = org.json.JSONObject(requireNotNull(sent.extras.getString("miui.focus.param")))
                        .getJSONObject("param_v2")
                    val expand = param.getBoolean("enableFloat")
                    assertEquals(expand, param.getBoolean("islandFirstFloat"))
                    assertEquals(!expand, sent.extras.getBoolean("miui.island.updateNoFloat"))
                    return expand
                }
                assertFalse(send(checking))
                assertFalse(send(confirmation, island = false)) // Ordinary fallback must not consume the request.
                assertTrue(send(confirmation))
                assertFalse(send(confirmation))
                assertFalse(send(confirmation.copy(paused = true)))
                assertFalse(send(confirmation.copy(taskId = 2L, category = TaskCategory.DOWNLOAD)))
                assertTrue(send(confirmation.copy(taskId = 2L)))
                assertFalse(send(confirmation.copy(taskId = 2L)))
            }
        } finally { delivery.close() }
    }

    @Test fun dictionaryExpandedBodyKeepsTheNativeCancelAction() {
        val context = RuntimeEnvironment.getApplication()
        val delivery = HyperIslandDelivery(context, 19005)
        try {
            val pending = android.app.PendingIntent.getBroadcast(context, 19005,
                android.content.Intent("box.dicts.app.TEST_ISLAND_CANCEL").setPackage(context.packageName),
                android.app.PendingIntent.FLAG_IMMUTABLE)
            val notification = android.app.Notification.Builder(context, TaskCategory.DICTIONARY.channelId)
                .setSmallIcon(context.applicationInfo.icon)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消", pending)
                .build()
            val text = "处理阶段 · 第 1 个文件 · 15%"
            val snapshot = TaskNotification("词库处理", text, WorkProgress("处理阶段", 15),
                category = TaskCategory.DICTIONARY)
            val frameType = Class.forName(HyperIslandDelivery::class.java.name + Char(36) + "Frame")
            val frameConstructor = frameType.declaredConstructors.single().apply { isAccessible = true }
            val enrich = HyperIslandDelivery::class.java
                .getDeclaredMethod("enrich", frameType, java.lang.Boolean.TYPE).apply { isAccessible = true }
            val published = enrich.invoke(delivery, frameConstructor.newInstance(snapshot, notification), false)
                as android.app.Notification
            val native = org.json.JSONObject(requireNotNull(published.extras.getString("miui.focus.param")))
                .getJSONObject("param_v2")
            val button = native.getJSONArray("textButton").getJSONObject(0)
            assertEquals("取消", button.getString("actionTitle"))
            assertTrue(published.extras.getBundle("miui.focus.actions")?.containsKey("miui.focus.action_0") == true)
            val islandText = native.getJSONObject("param_island").getJSONObject("bigIslandArea")
                .getJSONObject("imageTextInfoLeft").getJSONObject("textInfo")
            assertFalse(islandText.has("content"))
            val remote = requireNotNull(published.extras.getParcelable<android.widget.RemoteViews>(
                "miui.focus.rv.island.expand"))
            assertNotNull(published.extras.getParcelable<android.widget.RemoteViews>("miui.focus.rvNight"))
            val rendered = remote.apply(context, android.widget.FrameLayout(context))
            assertEquals(text, rendered.findViewById<android.widget.TextView>(R.id.island_description).text.toString())
            assertEquals(android.view.View.GONE, rendered.findViewById<android.view.View>(R.id.island_progress).visibility)
            val custom = org.json.JSONObject(requireNotNull(published.extras.getString("miui.focus.param.custom")))
            assertFalse(custom.has("coverInfo"))
            assertFalse(custom.getJSONObject("param_island").getJSONObject("bigIslandArea")
                .getJSONObject("imageTextInfoLeft").getJSONObject("textInfo").has("content"))
        } finally { delivery.close() }
    }

    @Test fun expandedDownloadShowsSizesAndRateWhileOrdinaryTextKeepsTheStage() {
        val context = RuntimeEnvironment.getApplication()
        val delivery = HyperIslandDelivery(context, 19004)
        try {
            val cancelIntent = android.app.PendingIntent.getActivity(context, 19005,
                android.content.Intent(context, box.dicts.app.MainActivity::class.java).setAction("test.cancel"),
                android.app.PendingIntent.FLAG_IMMUTABLE)
            val pauseIntent = android.app.PendingIntent.getActivity(context, 19006,
                android.content.Intent(context, box.dicts.app.MainActivity::class.java).setAction("test.pause"),
                android.app.PendingIntent.FLAG_IMMUTABLE)
            val notification = android.app.Notification.Builder(context, TaskCategory.DOWNLOAD.channelId)
                .setSmallIcon(context.applicationInfo.icon)
                .setContentTitle("下载中")
                .addAction(0, "取消", cancelIntent)
                .addAction(0, "暂停", pauseIntent)
                .build()
            val registry = BackgroundTaskRegistry()
            val id = registry.add("下载中", {}, null, {}, {}, null, TaskCategory.DOWNLOAD)
            val expandedDescription = HyperIslandDelivery::class.java
                .getDeclaredMethod("expandedDescription", TaskNotification::class.java).apply { isAccessible = true }
            val frameType = Class.forName(HyperIslandDelivery::class.java.name + Char(36) + "Frame")
            val frameConstructor = frameType.declaredConstructors.single().apply { isAccessible = true }
            val enrich = HyperIslandDelivery::class.java
                .getDeclaredMethod("enrich", frameType, java.lang.Boolean.TYPE).apply { isAccessible = true }
            fun description(snapshot: TaskNotification): String =
                expandedDescription.invoke(delivery, snapshot) as String
            val themeTextColors = context.obtainStyledAttributes(intArrayOf(
                android.R.attr.textColorPrimary, android.R.attr.textColorSecondary))
            val primaryTextColor = themeTextColors.getColor(0, android.graphics.Color.BLACK)
            val secondaryTextColor = themeTextColors.getColor(1, android.graphics.Color.BLACK)
            themeTextColors.recycle()
            fun nativeDescription(snapshot: TaskNotification): String {
                val frame = frameConstructor.newInstance(snapshot, notification)
                val published = enrich.invoke(delivery, frame, false) as android.app.Notification
                val remote = requireNotNull(published.extras.getParcelable<android.widget.RemoteViews>(
                    "miui.focus.rv.island.expand"))
                assertNotNull(published.extras.getParcelable<android.widget.RemoteViews>("miui.focus.rv"))
                assertNotNull(published.extras.getParcelable<android.widget.RemoteViews>("miui.focus.rvNight"))
                val rendered = remote.apply(context, android.widget.FrameLayout(context))
                val body = rendered.findViewById<android.widget.TextView>(R.id.island_description).text.toString()
                val title = rendered.findViewById<android.widget.TextView>(R.id.island_title)
                assertEquals("下载中", title.text.toString())
                assertEquals(primaryTextColor, title.currentTextColor)
                assertEquals(secondaryTextColor,
                    rendered.findViewById<android.widget.TextView>(R.id.island_description).currentTextColor)
                val night = requireNotNull(published.extras.getParcelable<android.widget.RemoteViews>("miui.focus.rvNight"))
                    .apply(context, android.widget.FrameLayout(context))
                assertEquals(primaryTextColor,
                    night.findViewById<android.widget.TextView>(R.id.island_title).currentTextColor)
                assertEquals(secondaryTextColor,
                    night.findViewById<android.widget.TextView>(R.id.island_description).currentTextColor)
                assertNotNull(rendered.findViewById<android.widget.ImageView>(R.id.island_logo).drawable)
                assertEquals("取消", rendered.findViewById<android.widget.TextView>(R.id.island_action_first).text.toString())
                assertEquals("暂停", rendered.findViewById<android.widget.TextView>(R.id.island_action_second).text.toString())
                assertTrue(rendered.findViewById<android.widget.TextView>(R.id.island_action_first).hasOnClickListeners())
                assertTrue(rendered.findViewById<android.widget.TextView>(R.id.island_action_second).hasOnClickListeners())
                assertEquals(android.view.View.VISIBLE, rendered.findViewById<android.view.View>(R.id.island_buttons).visibility)
                assertEquals(android.view.View.GONE, rendered.findViewById<android.view.View>(R.id.island_progress).visibility)
                val native = org.json.JSONObject(requireNotNull(published.extras.getString("miui.focus.param")))
                    .getJSONObject("param_v2")
                val coverContent = native.getJSONObject("coverInfo").getString("content")
                val islandText = native.getJSONObject("param_island").getJSONObject("bigIslandArea")
                    .getJSONObject("imageTextInfoLeft").getJSONObject("textInfo")
                assertFalse(islandText.has("content"))
                assertEquals(coverContent, body)
                val custom = org.json.JSONObject(requireNotNull(published.extras.getString("miui.focus.param.custom")))
                assertFalse(custom.has("coverInfo"))
                assertFalse(custom.getJSONObject("param_island").getJSONObject("bigIslandArea")
                    .getJSONObject("imageTextInfoLeft").getJSONObject("textInfo").has("content"))
                return body
            }
            val transfer = DownloadTransfer(1_572_864, 4_194_304, 524_288)
            val progress = WorkProgress("下载中 · 任务 1/2", 37, download = transfer)
            registry.update(id, progress)
            val snapshot = registry.snapshot()
            assertEquals("下载中 · 任务 1/2 · 37%", snapshot.text)
            assertEquals("37% · 1.5 MiB/4 MiB｜512 KiB/s", description(snapshot))
            assertEquals("37% · 1.5 MiB/4 MiB｜512 KiB/s", nativeDescription(snapshot))
            assertEquals("下载中 · 任务 1/2 · 37%", description(snapshot.copy(category = TaskCategory.UPLOAD)))
            assertEquals("下载中 · 任务 1/2 · 37%", nativeDescription(snapshot.copy(category = TaskCategory.UPLOAD)))
            assertTrue(registry.update(id, progress.copy(download = transfer.copy(downloadedBytes = 1_589_248))))
            assertEquals("37% · 1.52 MiB/4 MiB｜512 KiB/s", description(registry.snapshot()))
            assertEquals("37% · 1.52 MiB/4 MiB｜512 KiB/s", nativeDescription(registry.snapshot()))
            registry.pause(id)
            assertEquals("下载中 · 任务 1/2 · 37% · 已暂停", description(registry.snapshot()))
            assertEquals("下载中 · 任务 1/2 · 37% · 已暂停", nativeDescription(registry.snapshot()))
            registry.resume(id)
            registry.update(id, WorkProgress("下载中", download = DownloadTransfer(0, null, null)))
            assertEquals("0 B/总大小未知｜—", description(registry.snapshot()))
            assertEquals("0 B/总大小未知｜—", nativeDescription(registry.snapshot()))
            registry.update(id, WorkProgress("下载中", download = DownloadTransfer(512, null, 256)))
            assertEquals("512 B/总大小未知｜256 B/s", description(registry.snapshot()))
            registry.update(id, WorkProgress("解压中 · 任务 1/2"))
            assertEquals("解压中 · 任务 1/2", description(registry.snapshot()))
            assertEquals("解压中 · 任务 1/2", nativeDescription(registry.snapshot()))
        } finally { delivery.close() }
    }

    @Test fun expandedViewShowsSingleFullWidthAction() {
        val context = RuntimeEnvironment.getApplication()
        val delivery = HyperIslandDelivery(context, 19006)
        try {
            val cancelIntent = android.app.PendingIntent.getActivity(context, 19007,
                android.content.Intent(context, box.dicts.app.MainActivity::class.java).setAction("test.cancel.single"),
                android.app.PendingIntent.FLAG_IMMUTABLE)
            val notification = android.app.Notification.Builder(context, TaskCategory.DOWNLOAD.channelId)
                .setSmallIcon(context.applicationInfo.icon)
                .addAction(0, "取消", cancelIntent)
                .build()
            val snapshot = TaskNotification("下载中", "正在下载", category = TaskCategory.DOWNLOAD)
            val rendered = delivery.expandedView(snapshot, notification)
                .apply(context, android.widget.FrameLayout(context))
            assertEquals(android.view.View.VISIBLE, rendered.findViewById<android.view.View>(R.id.island_buttons).visibility)
            val action = rendered.findViewById<android.widget.TextView>(R.id.island_action_single)
            assertEquals("取消", action.text.toString())
            assertTrue(action.hasOnClickListeners())
            assertEquals(android.view.View.GONE, rendered.findViewById<android.view.View>(R.id.island_action_first).visibility)
            assertEquals(android.view.View.GONE, rendered.findViewById<android.view.View>(R.id.island_action_second).visibility)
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
            val parsed = org.json.JSONObject(requireNotNull(closing.extras.getString("miui.focus.param")))
            val param = parsed.getJSONObject("param_v2")
            val island = param.getJSONObject("param_island")
            assertEquals("检查文件", param.getJSONObject("coverInfo").getString("content"))
            assertFalse(island.getJSONObject("bigIslandArea").getJSONObject("imageTextInfoLeft")
                .getJSONObject("textInfo").has("content"))
            assertFalse(closing.extras.containsKey("miui.focus.rv"))
            assertFalse(closing.extras.containsKey("miui.focus.rv.island.expand"))
            val customDismiss = org.json.JSONObject(requireNotNull(closing.extras.getString("miui.focus.param.custom")))
                .getJSONObject("param_island")
            assertTrue(customDismiss.getBoolean("dismissIsland"))
            assertTrue(customDismiss.getBoolean("needCloseAnimation"))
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

    @Test @Config(application = box.dicts.app.DictApplication::class)
    fun everyCategoryKeepsForegroundProgressAndWakeLockAfterLeavingTheUi() {
        val app = RuntimeEnvironment.getApplication() as box.dicts.app.DictApplication
        HyperIslandSettings.get(app).selectStyle(NotificationStyle.STANDARD)
        val tasks = app.backgroundTasks
        val controller = org.robolectric.Robolectric.buildService(ForegroundTaskService::class.java).create()
        val service = controller.get()
        val shadow = org.robolectric.Shadows.shadowOf(service)
        val wakeField = ForegroundTaskService::class.java.getDeclaredField("wakeLock").apply { isAccessible = true }
        val leases = mutableListOf<ProgressLease>()
        var stopped = 0
        try {
            for (category in TaskCategory.entries) {
                val lease = tasks.beginCategorized(category, category.title, { stopped++ }, {}, null, null, null)
                leases += lease
            }
            service.onStartCommand(android.content.Intent(app, ForegroundTaskService::class.java), 0, 1)
            app.attachActivity()
            app.detachActivity(false)
            org.robolectric.Shadows.shadowOf(app.getSystemService(android.os.PowerManager::class.java)).setIsInteractive(false)
            for ((index, category) in TaskCategory.entries.withIndex()) {
                leases[index].update(WorkProgress("后台阶段", 42))
                service.refresh()
                assertEquals(category.notificationId, shadow.lastForegroundNotificationId)
                assertEquals("后台阶段 · 42%", shadow.lastForegroundNotification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
                assertTrue((wakeField.get(service) as android.os.PowerManager.WakeLock).isHeld)
                assertTrue(tasks.running.value)
                assertFalse(shadow.isForegroundStopped)
                leases[index].close()
            }
            assertFalse(tasks.running.value)
            assertFalse((wakeField.get(service) as? android.os.PowerManager.WakeLock)?.isHeld ?: false)
            assertTrue(shadow.isForegroundStopped)
            assertEquals(0, stopped)
        } finally {
            leases.forEach { it.close() }
            controller.destroy()
        }
    }

    @Test @Config(application = box.dicts.app.DictApplication::class)
    fun notificationActionStartupAlsoAcquiresAndRefreshRestoresWakeLock() {
        val app = RuntimeEnvironment.getApplication() as box.dicts.app.DictApplication
        HyperIslandSettings.get(app).selectStyle(NotificationStyle.STANDARD)
        val tasks = app.backgroundTasks
        val lease = tasks.beginCategorized(TaskCategory.UPLOAD, "上传", {}, {}, {}, {}, null)
        val controller = org.robolectric.Robolectric.buildService(ForegroundTaskService::class.java).create()
        val service = controller.get()
        val field = ForegroundTaskService::class.java.getDeclaredField("wakeLock").apply { isAccessible = true }
        try {
            service.onStartCommand(android.content.Intent(app, ForegroundTaskService::class.java)
                .setAction("box.dicts.app.action.PAUSE_BACKGROUND_TASK")
                .putExtra("box.dicts.app.extra.BACKGROUND_TASK_OWNER", tasks.instanceId)
                .putExtra("box.dicts.app.extra.BACKGROUND_TASK_ID", requireNotNull(tasks.snapshot().taskId)), 0, 1)
            assertTrue(tasks.snapshot().paused)
            val first = field.get(service) as? android.os.PowerManager.WakeLock
            assertNotNull(first)
            assertTrue(requireNotNull(first).isHeld)
            first.release()
            service.refresh()
            assertTrue((field.get(service) as android.os.PowerManager.WakeLock).isHeld)
        } finally {
            lease.close()
            controller.destroy()
        }
    }

    @Test fun uploadCheckHasNativeProgressBeforeFileCountIsKnown() {
        val snapshot = TaskNotification("检查文件", "枚举文件",
            WorkProgress("枚举文件"), category = TaskCategory.UPLOAD)
        val param = org.json.JSONObject(HyperIslandPayload.build(snapshot, emptyList())).getJSONObject("param_v2")
        val ring = param.getJSONObject("param_island").getJSONObject("bigIslandArea").getJSONObject("progressTextInfo")
        assertEquals(0, ring.getJSONObject("progressInfo").getInt("progress"))
        assertEquals("", ring.getJSONObject("textInfo").getString("title"))
    }
}
