package box.dicts.app.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HyperIslandTest {
    @Test fun pausedTaskKeepsProgressAndActionOrder() {
        val snapshot = TaskNotification("上传中", "上传文件", WorkProgress("上传", 65), paused = true, category = TaskCategory.UPLOAD)
        val param = JSONObject(HyperIslandPayload.build(snapshot, listOf("取消", "继续")))
            .getJSONObject("param_v2")
        assertEquals(3, param.getInt("protocol"))
        assertEquals("已暂停", param.getString("ticker"))
        val big = param.getJSONObject("param_island").getJSONObject("bigIslandArea")
        val leftText = big.getJSONObject("imageTextInfoLeft").getJSONObject("textInfo")
        assertEquals(TaskCategory.UPLOAD.title, leftText.getString("title"))
        assertFalse(leftText.has("content"))
        val ring = big.getJSONObject("progressTextInfo")
        assertEquals(65, ring.getJSONObject("progressInfo").getInt("progress"))
        assertEquals("65%", ring.getJSONObject("textInfo").getString("title"))
        val expanded = param.getJSONObject("chatInfo")
        assertEquals("miui.focus.pic_logo", expanded.getString("picProfile"))
        assertEquals("miui.focus.pic_logo_dark", expanded.getString("picProfileDark"))
        assertEquals("miui.focus.pic_dictsbox_badge", expanded.getString("appIconPkg"))
        assertEquals("miui.focus.pic_dictsbox_badge", expanded.getString("appiconPkg"))
        assertEquals("上传中", expanded.getString("title"))
        assertEquals("上传文件", expanded.getString("content"))
        assertFalse(param.has("coverInfo"))
        assertFalse(param.getBoolean("showSmallIcon"))
        assertFalse(param.has("textButton"))
        val actions = param.getJSONArray("actions")
        assertEquals(2, actions.length())
        assertEquals("取消", actions.getJSONObject(0).getString("actionTitle"))
        assertEquals("继续", actions.getJSONObject(1).getString("actionTitle"))
        assertEquals("miui.focus.action_1", actions.getJSONObject(1).getString("action"))
        assertEquals(3, actions.getJSONObject(1).getInt("actionIntentType"))
        assertEquals("miui.focus.action_1", actions.getJSONObject(1).getString("actionIntent"))
        assertEquals("#3482FF", actions.getJSONObject(1).getString("actionBgColorString"))
        assertFalse(actions.getJSONObject(0).has("actionBgColorString"))
    }

    @Test fun unknownProgressDoesNotClaimZeroAndTextIsEscaped() {
        val snapshot = TaskNotification("处理\"\n词库", "测试", WorkProgress("处理中"))
        val param = JSONObject(HyperIslandPayload.build(snapshot, emptyList())).getJSONObject("param_v2")
        assertFalse(param.has("progressInfo"))
        assertFalse(param.has("picInfo"))
        assertFalse(param.getJSONObject("param_island").getJSONObject("bigIslandArea").has("picInfo"))
        val chatInfo = param.getJSONObject("chatInfo")
        assertEquals(snapshot.title, chatInfo.getString("title"))
        assertEquals("测试", chatInfo.getString("content"))
        assertFalse(param.has("coverInfo"))
        assertFalse(param.has("textButton"))
        assertFalse(param.has("actions"))
        assertFalse(param.getJSONObject("param_island").getJSONObject("bigIslandArea")
            .getJSONObject("imageTextInfoLeft").getJSONObject("textInfo").has("content"))
        assertEquals("处理中", param.getString("ticker"))
    }

    @Test fun dictionaryHasOnlyBlueCancelAndUsesNativeTitleStyle() {
        val snapshot = TaskNotification("词库处理", "处理第 1 个文件", WorkProgress("处理", 15))
        val param = JSONObject(HyperIslandPayload.build(snapshot, listOf("取消", "暂停")))
            .getJSONObject("param_v2")
        assertFalse(param.has("actions"))
        val buttons = param.getJSONArray("textButton")
        assertEquals(1, buttons.length())
        assertEquals(1, buttons.getJSONObject(0).getInt("type"))
        assertEquals("取消", buttons.getJSONObject(0).getString("actionTitle"))
        assertEquals("miui.focus.action_0", buttons.getJSONObject(0).getString("action"))
        assertEquals("#3482FF", buttons.getJSONObject(0).getString("actionBgColorString"))
        assertEquals(3, buttons.getJSONObject(0).getInt("actionIntentType"))
        val leftText = param.getJSONObject("param_island").getJSONObject("bigIslandArea")
            .getJSONObject("imageTextInfoLeft").getJSONObject("textInfo")
        assertFalse(leftText.has("content"))
        assertFalse(leftText.getBoolean("narrowFont"))
    }

    @Test fun dictionaryTextButtonKeepsTheOriginalCancelActionIndex() {
        val snapshot = TaskNotification("词库处理", "处理中", WorkProgress("处理", 15))
        val param = JSONObject(HyperIslandPayload.build(snapshot, listOf("暂停", "取消")))
            .getJSONObject("param_v2")
        val button = param.getJSONArray("textButton").getJSONObject(0)
        assertEquals(1, button.getInt("type"))
        assertEquals("取消", button.getString("actionTitle"))
        assertEquals("miui.focus.action_1", button.getString("action"))
        assertEquals("miui.focus.action_1", button.getString("actionIntent"))
        val nonCancellable = JSONObject(HyperIslandPayload.build(snapshot, listOf("暂停")))
            .getJSONObject("param_v2")
        assertFalse(nonCancellable.has("textButton"))
        assertFalse(nonCancellable.has("actions"))
    }

    @Test fun nativeChatInfoCarriesExpandedTextAndDismissalRemovesActions() {
        val snapshot = TaskNotification("词库处理", "阶段二 · 第 2 个文件 · 42%",
            WorkProgress("阶段二", 42), category = TaskCategory.DICTIONARY)
        val param = JSONObject(HyperIslandPayload.build(snapshot, listOf("取消", "暂停"), expand = true))
            .getJSONObject("param_v2")
        assertTrue(param.getBoolean("enableFloat"))
        val chatInfo = param.getJSONObject("chatInfo")
        assertEquals(snapshot.title, chatInfo.getString("title"))
        assertEquals(snapshot.text, chatInfo.getString("content"))
        assertFalse(param.has("coverInfo"))
        assertFalse(param.has("actions"))
        val actions = param.getJSONArray("textButton")
        assertEquals(1, actions.length())
        assertEquals("取消", actions.getJSONObject(0).getString("actionTitle"))
        val dismissed = JSONObject(HyperIslandPayload.dismissSystem(snapshot, listOf("取消")))
            .getJSONObject("param_v2")
        assertTrue(dismissed.getJSONObject("param_island").getBoolean("dismissIsland"))
        assertTrue(dismissed.getJSONObject("param_island").getBoolean("needCloseAnimation"))
        assertFalse(dismissed.has("actions"))
        assertFalse(dismissed.has("textButton"))
    }

    @Test fun uploadOptionUsesItsOriginalNotificationAction() {
        val param = JSONObject(HyperIslandPayload.build(TaskNotification("上传", "", category = TaskCategory.UPLOAD), listOf("上传")))
            .getJSONObject("param_v2")
        val button = param.getJSONArray("actions").getJSONObject(0)
        assertEquals("上传", button.getString("actionTitle"))
        assertEquals("miui.focus.action_0", button.getString("action"))
        assertEquals(3, button.getInt("actionIntentType"))
    }

    @Test fun progressIsClamped() {
        val param = JSONObject(HyperIslandPayload.build(TaskNotification("任务", "", WorkProgress("阶段", 200)), emptyList()))
            .getJSONObject("param_v2")
        val ring = param.getJSONObject("param_island").getJSONObject("bigIslandArea").getJSONObject("progressTextInfo")
        assertEquals(100, ring.getJSONObject("progressInfo").getInt("progress"))
        assertEquals("100%", ring.getJSONObject("textInfo").getString("title"))
    }

    @Test fun compactPercentUsesDefaultNativeFontAndKeepsContrast() {
        for (percent in listOf(-1, 0, 1, 9, 10, 65, 98, 99, 100, 200)) {
            val param = JSONObject(HyperIslandPayload.build(TaskNotification("任务", "", WorkProgress("阶段", percent)), emptyList()))
                .getJSONObject("param_v2")
            val area = param.getJSONObject("param_island").getJSONObject("bigIslandArea")
            val ring = area.getJSONObject("progressTextInfo")
            assertEquals(percent.coerceIn(0, 100), ring.getJSONObject("progressInfo").getInt("progress"))
            assertEquals("${percent.coerceIn(0, 100)}%", ring.getJSONObject("textInfo").getString("title"))
            assertFalse(ring.getJSONObject("textInfo").getBoolean("narrowFont"))
            assertFalse(ring.getJSONObject("textInfo").getBoolean("showHighlightColor"))
            assertFalse(area.getJSONObject("imageTextInfoLeft").getJSONObject("textInfo").getBoolean("showHighlightColor"))
        }
    }

    @Test fun uploadCheckingShowsRingWithoutInventingAPercentage() {
        val param = JSONObject(HyperIslandPayload.build(TaskNotification("检查文件", "枚举文件",
            WorkProgress("枚举文件"), category = TaskCategory.UPLOAD), emptyList())).getJSONObject("param_v2")
        val ring = param.getJSONObject("param_island").getJSONObject("bigIslandArea").getJSONObject("progressTextInfo")
        assertEquals("", ring.getJSONObject("textInfo").getString("title"))
        for (title in listOf("上传", "覆盖")) {
            val buttons = JSONObject(HyperIslandPayload.build(TaskNotification("确认上传", "", category = TaskCategory.UPLOAD),
                listOf("取消", title))).getJSONObject("param_v2").getJSONArray("actions")
            assertEquals(title, buttons.getJSONObject(1).getString("actionTitle"))
            assertEquals("#3482FF", buttons.getJSONObject(1).getString("actionBgColorString"))
        }
    }

    @Test fun dismissalRequestsAnimationWithoutChangingRunningFramesOrOtherCategories() {
        for (category in TaskCategory.entries) {
            val snapshot = TaskNotification(category.title, "阶段说明", WorkProgress("阶段", 65), category = category)
            val running = JSONObject(HyperIslandPayload.build(snapshot, emptyList())).getJSONObject("param_v2")
            val dismiss = JSONObject(HyperIslandPayload.dismissSystem(snapshot, emptyList())).getJSONObject("param_v2")
            val island = dismiss.getJSONObject("param_island")
            assertTrue(island.getBoolean("dismissIsland"))
            assertTrue(island.getBoolean("needCloseAnimation"))
            assertFalse(running.getJSONObject("param_island").getBoolean("dismissIsland"))
            assertEquals(running.getString("business"), dismiss.getString("business"))
            assertEquals(running.getJSONObject("param_island").getJSONObject("bigIslandArea").toString(),
                island.getJSONObject("bigIslandArea").toString())
        }
    }

    @Test fun confirmationExpansionUsesBothOfficialFlagsAndDismissalNeverExpands() {
        val snapshot = TaskNotification("确认上传", "等待确认上传",
            WorkProgress("等待确认上传", confirmationTitle = "上传"), taskId = 7L,
            category = TaskCategory.UPLOAD, confirmationTitle = "上传")
        for (expand in listOf(false, true)) {
            val native = JSONObject(HyperIslandPayload.build(snapshot, listOf("取消", "上传"), expand)).getJSONObject("param_v2")
            assertEquals(expand, native.getBoolean("enableFloat"))
            assertEquals(expand, native.getBoolean("islandFirstFloat"))
            assertTrue(native.getBoolean("updatable"))
            assertEquals("确认上传", native.getJSONObject("chatInfo").getString("title"))
            assertEquals("等待确认上传", native.getJSONObject("chatInfo").getString("content"))
            assertEquals(2, native.getJSONArray("textButton").length())
            assertFalse(native.has("actions"))
        }
        val dismiss = JSONObject(HyperIslandPayload.dismissSystem(snapshot, listOf("取消", "上传"))).getJSONObject("param_v2")
        assertFalse(dismiss.getBoolean("enableFloat"))
        assertFalse(dismiss.getBoolean("islandFirstFloat"))
        assertTrue(dismiss.getJSONObject("param_island").getBoolean("dismissIsland"))
        assertFalse(dismiss.has("actions"))
        assertFalse(dismiss.has("textButton"))
    }


    @Test fun summaryIslandKeepsStableShapeWhileNativeChatInfoCarriesChangingText() {
        val first = JSONObject(HyperIslandPayload.build(
            TaskNotification("下载中 · 任务 1/2", "下载中 · 任务 1/2 · 12%", WorkProgress("下载中", 12), category = TaskCategory.DOWNLOAD),
            emptyList())).getJSONObject("param_v2")
        val second = JSONObject(HyperIslandPayload.build(
            TaskNotification("解压中 · 任务 1/2", "解压中 · 任务 1/2", WorkProgress("解压中", 12), category = TaskCategory.DOWNLOAD),
            emptyList())).getJSONObject("param_v2")
        for ((param, expectedTitle, expectedDescription) in listOf(
            Triple(first, "下载中 · 任务 1/2", "下载中 · 任务 1/2 · 12%"),
            Triple(second, "解压中 · 任务 1/2", "解压中 · 任务 1/2"),
        )) {
            val left = param.getJSONObject("param_island").getJSONObject("bigIslandArea")
                .getJSONObject("imageTextInfoLeft").getJSONObject("textInfo")
            assertEquals(TaskCategory.DOWNLOAD.title, left.getString("title"))
            assertFalse(left.has("content"))
            val chatInfo = param.getJSONObject("chatInfo")
            assertEquals(expectedTitle, chatInfo.getString("title"))
            assertEquals(expectedDescription, chatInfo.getString("content"))
            assertFalse(param.has("coverInfo"))
            assertFalse(chatInfo.has("colorTitle"))
            assertFalse(chatInfo.has("colorTitleDark"))
            assertFalse(chatInfo.has("colorContent"))
            assertFalse(chatInfo.has("colorContentDark"))
            assertEquals("#1B2430", left.getString("colorTitle"))
            assertEquals("#FFFFFF", left.getString("colorTitleDark"))
        }
    }
    @Test fun partiallyFailedArmStillRestoresAndDoesNotPublish() = runBlocking {
        val calls = mutableListOf<String>()
        try {
            withIslandValidation(
                arm = { calls += "arm"; error("partial failure") },
                publish = { calls += "publish" }, awaitValidation = {},
                restore = { calls += "restore"; true },
            )
            fail("Must propagate arm failure")
        } catch (_: IllegalStateException) { }
        assertEquals(listOf("arm", "restore"), calls)
    }

    @Test fun cancellationStillRestores() = runBlocking {
        val calls = mutableListOf<String>()
        try {
            withIslandValidation(
                arm = { calls += "arm" }, publish = { calls += "publish" },
                awaitValidation = { throw CancellationException("task ended") },
                restore = { calls += "restore"; true },
            )
            fail("Must propagate cancellation")
        } catch (_: CancellationException) { }
        assertEquals(listOf("arm", "publish", "restore"), calls)
    }

    @Test fun failedRestorationIsNotReportedAsSuccess() = runBlocking {
        var failed = false
        try { withIslandValidation({}, {}, {}, { false }) }
        catch (_: IllegalStateException) { failed = true }
        assertTrue(failed)
    }
}
