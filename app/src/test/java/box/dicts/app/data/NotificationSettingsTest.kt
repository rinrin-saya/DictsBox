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

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun expandedRingShowsPercentOnlyForDownloadsAndStartsClockwiseAtThreeOclock() {
        val context = RuntimeEnvironment.getApplication()
        val delivery = HyperIslandDelivery(context, 19005)
        try {
            val uploadNotification = android.app.Notification.Builder(context, TaskCategory.UPLOAD.channelId)
                .setSmallIcon(context.applicationInfo.icon).build()
            val downloadNotification = android.app.Notification.Builder(context, TaskCategory.DOWNLOAD.channelId)
                .setSmallIcon(context.applicationInfo.icon).build()
            for (percent in listOf(0, 1, 25, 65, 100)) {
                val upload = delivery.expandedView(TaskNotification("检查文件", "检查文件",
                    WorkProgress("检查文件", percent), category = TaskCategory.UPLOAD), uploadNotification)
                    .apply(context, android.widget.FrameLayout(context))
                val uploadRing = upload.findViewById<android.widget.ImageView>(box.dicts.app.R.id.island_progress)
                val uploadBitmap = (uploadRing.drawable as android.graphics.drawable.BitmapDrawable).bitmap
                for (x in 64..128) for (y in 64..128) {
                    assertEquals(0, android.graphics.Color.alpha(uploadBitmap.getPixel(x, y)))
                }
                assertEquals(percent.toString(), uploadRing.contentDescription.toString())
                val download = delivery.expandedView(TaskNotification("下载", "下载中",
                    WorkProgress("下载中", percent), category = TaskCategory.DOWNLOAD), downloadNotification)
                    .apply(context, android.widget.FrameLayout(context))
                val downloadRing = download.findViewById<android.widget.ImageView>(box.dicts.app.R.id.island_progress)
                val downloadBitmap = (downloadRing.drawable as android.graphics.drawable.BitmapDrawable).bitmap
                var whiteCenterPixels = 0
                for (x in 64..128) for (y in 64..128) {
                    val pixel = downloadBitmap.getPixel(x, y)
                    if (android.graphics.Color.alpha(pixel) > 0 && android.graphics.Color.red(pixel) > 240 &&
                        android.graphics.Color.green(pixel) > 240 && android.graphics.Color.blue(pixel) > 240) whiteCenterPixels++
                }
                assertTrue("Download ring should show its percentage", whiteCenterPixels > 0)
                assertEquals(percent.toString(), downloadRing.contentDescription.toString())
                if (percent == 25) {
                    assertEquals(android.graphics.Color.rgb(52, 130, 255), uploadBitmap.getPixel(157, 157))
                    assertEquals(android.graphics.Color.rgb(64, 81, 108), uploadBitmap.getPixel(157, 35))
                }
            }
        } finally { delivery.close() }
    }

    @Test fun uploadConfirmationShowsCountsWithoutAnyProgressRing() {
        val context = RuntimeEnvironment.getApplication()
        val delivery = HyperIslandDelivery(context, 19007)
        try {
            val summary = "新增 4 个，修改 2 个"
            val confirmation = TaskNotification("确认上传", summary,
                WorkProgress(summary, confirmationTitle = "上传"), taskId = 7L,
                category = TaskCategory.UPLOAD, confirmationTitle = "上传")
            val notification = android.app.Notification.Builder(context, TaskCategory.UPLOAD.channelId)
                .setSmallIcon(context.applicationInfo.icon).build()
            val view = delivery.expandedView(confirmation, notification).apply(context, android.widget.FrameLayout(context))
            assertEquals(android.view.View.GONE,
                view.findViewById<android.widget.ImageView>(box.dicts.app.R.id.island_progress).visibility)
            assertEquals(summary, view.findViewById<android.widget.TextView>(box.dicts.app.R.id.island_description).text.toString())
            val param = org.json.JSONObject(HyperIslandPayload.build(confirmation, listOf("取消", "上传")))
                .getJSONObject("param_v2")
            assertEquals("确认上传", param.getString("ticker"))
            assertFalse(param.has("picInfo"))
            assertFalse(param.getJSONObject("param_island").getJSONObject("bigIslandArea").has("progressTextInfo"))
        } finally { delivery.close() }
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
                    if (!island) return sent.extras.containsKey("miui.focus.param.custom")
                    val param = org.json.JSONObject(sent.extras.getString("miui.focus.param.custom"))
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

    @Test fun expandedDownloadShowsSizesAndRateWhileOrdinaryTextKeepsTheStage() {
        val context = RuntimeEnvironment.getApplication()
        val delivery = HyperIslandDelivery(context, 19004)
        try {
            val notification = android.app.Notification.Builder(context, TaskCategory.DOWNLOAD.channelId)
                .setSmallIcon(context.applicationInfo.icon).build()
            val registry = BackgroundTaskRegistry()
            val id = registry.add("下载中", {}, null, {}, {}, null, TaskCategory.DOWNLOAD)
            fun description(snapshot: TaskNotification): String {
                val view = delivery.expandedView(snapshot, notification).apply(context, android.widget.FrameLayout(context))
                return view.findViewById<android.widget.TextView>(box.dicts.app.R.id.island_description).text.toString()
            }
            val transfer = DownloadTransfer(1_572_864, 4_194_304, 524_288)
            val progress = WorkProgress("下载中 · 任务 1/2", 37, download = transfer)
            registry.update(id, progress)
            val snapshot = registry.snapshot()
            assertEquals("下载中 · 任务 1/2 · 37%", snapshot.text)
            assertEquals("1.5 MiB/4 MiB｜512 KiB/s", description(snapshot))
            assertEquals("下载中 · 任务 1/2", description(snapshot.copy(category = TaskCategory.UPLOAD)))
            assertTrue(registry.update(id, progress.copy(download = transfer.copy(downloadedBytes = 1_589_248))))
            assertEquals("1.52 MiB/4 MiB｜512 KiB/s", description(registry.snapshot()))
            registry.pause(id)
            assertEquals("下载中 · 任务 1/2 · 已暂停", description(registry.snapshot()))
            registry.resume(id)
            registry.update(id, WorkProgress("下载中", download = DownloadTransfer(0, null, null)))
            assertEquals("0 B/总大小未知｜—", description(registry.snapshot()))
            registry.update(id, WorkProgress("下载中", download = DownloadTransfer(512, null, 256)))
            assertEquals("512 B/总大小未知｜256 B/s", description(registry.snapshot()))
            registry.update(id, WorkProgress("解压中 · 任务 1/2"))
            assertEquals("解压中 · 任务 1/2", description(registry.snapshot()))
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

    @Test fun uploadCheckHasExpandedRingBeforeFileCountIsKnown() {
        val context = RuntimeEnvironment.getApplication()
        val delivery = HyperIslandDelivery(context, 19001)
        try {
            val notification = android.app.Notification.Builder(context, TaskCategory.UPLOAD.channelId)
                .setSmallIcon(context.applicationInfo.icon).build()
            val view = delivery.expandedView(TaskNotification("检查文件", "枚举文件",
                WorkProgress("枚举文件"), category = TaskCategory.UPLOAD), notification)
                .apply(context, android.widget.FrameLayout(context))
            val ring = view.findViewById<android.widget.ImageView>(box.dicts.app.R.id.island_progress)
            assertEquals(android.view.View.VISIBLE, ring.visibility)
            assertEquals("检查中", ring.contentDescription.toString())
            assertNotNull(ring.drawable)
        } finally { delivery.close() }
    }
}
