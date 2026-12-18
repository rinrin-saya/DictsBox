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
        assertEquals("65%", param.getJSONObject("param_island").getJSONObject("bigIslandArea")
            .getJSONObject("progressTextInfo").getJSONObject("textInfo").getString("title"))
        val expanded = param.getJSONObject("coverInfo")
        assertEquals("miui.focus.pic_logo", expanded.getString("picCover"))
        assertFalse(param.has("chatInfo"))
        assertEquals(snapshot.title, expanded.getString("title"))
        assertEquals(snapshot.text, expanded.getString("content"))
        assertFalse(param.getBoolean("showSmallIcon"))
        assertFalse(param.has("actions"))
        val actions = param.getJSONArray("textButton")
        assertEquals(2, actions.length())
        assertEquals("取消", actions.getJSONObject(0).getString("actionTitle"))
        assertEquals("继续", actions.getJSONObject(1).getString("actionTitle"))
        assertEquals("miui.focus.action_1", actions.getJSONObject(1).getString("action"))
        assertEquals(2, actions.getJSONObject(1).getInt("type"))
        assertFalse(actions.getJSONObject(1).has("actionIntent"))
        assertFalse(actions.getJSONObject(1).getBoolean("clickWithCollapse"))
    }

    @Test fun unknownProgressDoesNotClaimZeroAndTextIsEscaped() {
        val snapshot = TaskNotification("处理\"\n词库", "测试", WorkProgress("处理中"))
        val param = JSONObject(HyperIslandPayload.build(snapshot, emptyList())).getJSONObject("param_v2")
        assertFalse(param.has("progressInfo"))
        assertFalse(param.has("picInfo"))
        assertFalse(param.getJSONObject("param_island").getJSONObject("bigIslandArea").has("picInfo"))
        assertFalse(param.has("textButton"))
        assertEquals(snapshot.title, param.getJSONObject("coverInfo").getString("title"))
        assertEquals("处理中", param.getString("ticker"))
    }

    @Test fun dictionaryHasOnlyBlueCancelAndCustomLayoutKeepsIslandProgress() {
        val snapshot = TaskNotification("词库处理", "处理第 1 个文件", WorkProgress("处理", 15))
        val param = JSONObject(HyperIslandPayload.build(snapshot, listOf("取消", "暂停")))
            .getJSONObject("param_v2")
        val buttons = param.getJSONArray("textButton")
        assertEquals(1, buttons.length())
        assertEquals("取消", buttons.getJSONObject(0).getString("actionTitle"))
        assertEquals("miui.focus.action_0", buttons.getJSONObject(0).getString("action"))
        assertEquals("#3482FF", buttons.getJSONObject(0).getString("actionBgColor"))
        val custom = JSONObject(HyperIslandPayload.buildCustom(snapshot))
        assertTrue(custom.has("param_island"))
        assertFalse(custom.has("coverInfo"))
        assertFalse(custom.getBoolean("showSmallIcon"))
    }

    @Test fun uploadOptionUsesItsOriginalNotificationAction() {
        val param = JSONObject(HyperIslandPayload.build(TaskNotification("上传", "", category = TaskCategory.UPLOAD), listOf("上传")))
            .getJSONObject("param_v2")
        val button = param.getJSONArray("textButton").getJSONObject(0)
        assertEquals("上传", button.getString("actionTitle"))
        assertEquals("miui.focus.action_0", button.getString("action"))
        assertFalse(button.has("actionIntentType"))
    }

    @Test fun progressIsClamped() {
        val param = JSONObject(HyperIslandPayload.build(TaskNotification("任务", "", WorkProgress("阶段", 200)), emptyList()))
            .getJSONObject("param_v2")
        val ring = param.getJSONObject("param_island").getJSONObject("bigIslandArea").getJSONObject("progressTextInfo")
        assertEquals(100, ring.getJSONObject("progressInfo").getInt("progress"))
        assertEquals("100%", ring.getJSONObject("textInfo").getString("title"))
    }

    @Test fun compactPercentUsesOneNarrowNativeLabelAndKeepsContrast() {
        for (percent in listOf(-1, 0, 1, 9, 10, 65, 98, 99, 100, 200)) {
            val param = JSONObject(HyperIslandPayload.buildCustom(TaskNotification("任务", "", WorkProgress("阶段", percent))))
            val area = param.getJSONObject("param_island").getJSONObject("bigIslandArea")
            val ring = area.getJSONObject("progressTextInfo")
            assertEquals(percent.coerceIn(0, 100), ring.getJSONObject("progressInfo").getInt("progress"))
            assertEquals("${percent.coerceIn(0, 100)}%", ring.getJSONObject("textInfo").getString("title"))
            assertTrue(ring.getJSONObject("textInfo").getBoolean("narrowFont"))
            assertFalse(ring.getJSONObject("textInfo").getBoolean("showHighlightColor"))
            assertFalse(area.getJSONObject("imageTextInfoLeft").getJSONObject("textInfo").getBoolean("showHighlightColor"))
        }
    }

    @Test fun uploadCheckingShowsRingWithoutInventingAPercentage() {
        val param = JSONObject(HyperIslandPayload.buildCustom(TaskNotification("检查文件", "枚举文件",
            WorkProgress("枚举文件"), category = TaskCategory.UPLOAD)))
        val ring = param.getJSONObject("param_island").getJSONObject("bigIslandArea").getJSONObject("progressTextInfo")
        assertEquals("", ring.getJSONObject("textInfo").getString("title"))
        for (title in listOf("上传", "覆盖")) {
            val buttons = JSONObject(HyperIslandPayload.build(TaskNotification("确认上传", "", category = TaskCategory.UPLOAD),
                listOf("取消", title))).getJSONObject("param_v2").getJSONArray("textButton")
            assertEquals(title, buttons.getJSONObject(1).getString("actionTitle"))
            assertEquals("#3482FF", buttons.getJSONObject(1).getString("actionBgColor"))
        }
    }

    @Test fun dismissalRequestsAnimationWithoutChangingRunningFramesOrOtherCategories() {
        for (category in TaskCategory.entries) {
            val snapshot = TaskNotification(category.title, "阶段说明", WorkProgress("阶段", 65), category = category)
            val running = JSONObject(HyperIslandPayload.buildCustom(snapshot))
            val dismiss = JSONObject(HyperIslandPayload.dismissCustom(snapshot))
            val island = dismiss.getJSONObject("param_island")
            assertTrue(island.getBoolean("dismissIsland"))
            assertTrue(island.getBoolean("needCloseAnimation"))
            assertFalse(running.getJSONObject("param_island").getBoolean("dismissIsland"))
            assertEquals(running.getString("business"), dismiss.getString("business"))
            assertEquals(running.getJSONObject("param_island").getJSONObject("bigIslandArea").toString(),
                island.getJSONObject("bigIslandArea").toString())
        }
    }

    @Test fun uploadConfirmationUsesSystemTextButtonsWithoutAppColors() {
        val snapshot = TaskNotification("确认上传", "新增 0 个，修改 1 个",
            WorkProgress("等待确认上传", confirmationTitle = "上传"), taskId = 7L,
            category = TaskCategory.UPLOAD, confirmationTitle = "上传")
        val param = JSONObject(HyperIslandPayload.buildCustom(snapshot, expand = true, actionTitles = listOf("取消", "上传")))
        val buttons = param.getJSONArray("textButton")
        assertEquals(2, buttons.length())
        assertEquals("取消", buttons.getJSONObject(0).getString("actionTitle"))
        assertEquals("miui.focus.action_0", buttons.getJSONObject(0).getString("action"))
        assertEquals("上传", buttons.getJSONObject(1).getString("actionTitle"))
        assertEquals("miui.focus.action_1", buttons.getJSONObject(1).getString("action"))
        for (index in 0 until buttons.length()) {
            assertFalse(buttons.getJSONObject(index).has("actionBgColor"))
            assertFalse(buttons.getJSONObject(index).has("actionTitleColor"))
        }
        assertEquals("新增 0 个，修改 1 个", param.getJSONObject("param_island")
            .getJSONObject("bigIslandArea").getJSONObject("imageTextInfoLeft")
            .getJSONObject("textInfo").getString("content"))
    }

    @Test fun confirmationExpansionUsesBothOfficialFlagsAndDismissalNeverExpands() {
        val snapshot = TaskNotification("确认上传", "等待确认上传",
            WorkProgress("等待确认上传", confirmationTitle = "上传"), taskId = 7L,
            category = TaskCategory.UPLOAD, confirmationTitle = "上传")
        for (expand in listOf(false, true)) {
            val custom = JSONObject(HyperIslandPayload.buildCustom(snapshot, expand))
            assertEquals(expand, custom.getBoolean("enableFloat"))
            assertEquals(expand, custom.getBoolean("islandFirstFloat"))
            assertTrue(custom.getBoolean("updatable"))
        }
        val dismiss = JSONObject(HyperIslandPayload.dismissCustom(snapshot))
        assertFalse(dismiss.getBoolean("enableFloat"))
        assertFalse(dismiss.getBoolean("islandFirstFloat"))
        assertTrue(dismiss.getJSONObject("param_island").getBoolean("dismissIsland"))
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
