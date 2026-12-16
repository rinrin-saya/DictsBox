package box.dicts.app.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HyperIslandTest {
    @Test fun pausedTaskKeepsProgressAndActionOrder() {
        val snapshot = TaskNotification("上传中", "上传文件", WorkProgress("上传", 65), paused = true)
        val param = JSONObject(HyperIslandPayload.build(snapshot, listOf("取消", "继续")))
            .getJSONObject("param_v2")
        assertEquals(3, param.getInt("protocol"))
        assertEquals("已暂停", param.getString("ticker"))
        assertEquals("65", param.getJSONObject("param_island").getJSONObject("bigIslandArea")
            .getJSONObject("picInfo").getString("contentDescription"))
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

    @Test fun runningTaskUsesTheSameCancelAndPauseActionsAsTheNotification() {
        val snapshot = TaskNotification("词库处理", "处理中", WorkProgress("处理", 15))
        val param = JSONObject(HyperIslandPayload.build(snapshot, listOf("取消", "暂停")))
            .getJSONObject("param_v2")
        val buttons = param.getJSONArray("textButton")
        assertEquals(2, buttons.length())
        listOf("取消", "暂停").forEachIndexed { index, title ->
            val button = buttons.getJSONObject(index)
            assertEquals(title, button.getString("actionTitle"))
            assertEquals("miui.focus.action_$index", button.getString("action"))
            assertEquals(2, button.getInt("type"))
            if (title == "暂停") {
                assertEquals("#3482FF", button.getString("actionBgColor"))
                assertEquals("#3482FF", button.getString("actionBgColorDark"))
            } else assertFalse(button.has("actionBgColor"))
        }
    }

    @Test fun uploadOptionUsesItsOriginalNotificationAction() {
        val param = JSONObject(HyperIslandPayload.build(TaskNotification("上传", ""), listOf("上传")))
            .getJSONObject("param_v2")
        val button = param.getJSONArray("textButton").getJSONObject(0)
        assertEquals("上传", button.getString("actionTitle"))
        assertEquals("miui.focus.action_0", button.getString("action"))
        assertFalse(button.has("actionIntentType"))
    }

    @Test fun progressIsClamped() {
        val param = JSONObject(HyperIslandPayload.build(TaskNotification("任务", "", WorkProgress("阶段", 200)), emptyList()))
            .getJSONObject("param_v2")
        val ring = param.getJSONObject("param_island").getJSONObject("bigIslandArea").getJSONObject("picInfo")
        assertEquals("100", ring.getString("contentDescription"))
    }

    @Test fun compactAndExpandedUseTheSameNumericRingForProgressBoundaries() {
        for (percent in listOf(-1, 0, 15, 65, 100, 200)) {
            val snapshot = TaskNotification("任务", "处理", WorkProgress("阶段", percent))
            val param = JSONObject(HyperIslandPayload.build(snapshot, emptyList())).getJSONObject("param_v2")
            val expanded = param.getJSONObject("picInfo")
            val compact = param.getJSONObject("param_island").getJSONObject("bigIslandArea")
            assertFalse(compact.has("imageTextInfoRight"))
            assertEquals("miui.focus.pic_progress", compact.getJSONObject("picInfo").getString("pic"))
            assertEquals(compact.getJSONObject("picInfo").getString("pic"), expanded.getString("pic"))
            assertEquals(expanded.getString("pic"), expanded.getString("picDark"))
            assertEquals(percent.coerceIn(0, 100).toString(),
                compact.getJSONObject("picInfo").getString("contentDescription"))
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
