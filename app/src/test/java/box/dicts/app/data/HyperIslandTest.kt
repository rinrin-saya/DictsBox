package box.dicts.app.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HyperIslandTest {
    @Test fun pausedTaskKeepsProgressAndActionOrder() {
        val snapshot = TaskNotification("上传中", "上传文件", WorkProgress("上传", 65), paused = true)
        val param = JSONObject(HyperIslandPayload.build(snapshot, listOf("取消", "继续", "上传")))
            .getJSONObject("param_v2")
        assertEquals(3, param.getInt("protocol"))
        assertEquals("已暂停", param.getString("ticker"))
        assertEquals(65, param.getJSONObject("progressInfo").getInt("progress"))
        val expanded = param.getJSONObject("chatInfo")
        assertEquals("miui.focus.pic_logo", expanded.getString("picProfile"))
        assertEquals("miui.focus.pic_logo", expanded.getString("picProfileDark"))
        assertEquals(snapshot.title, expanded.getString("title"))
        assertEquals(snapshot.text, expanded.getString("content"))
        val actions = param.getJSONArray("actions")
        assertEquals("继续", actions.getJSONObject(1).getString("actionTitle"))
        assertEquals("miui.focus.action_1", actions.getJSONObject(1).getString("actionIntent"))
        assertEquals(3, actions.getJSONObject(1).getInt("actionIntentType"))
        assertEquals(1, actions.getJSONObject(2).getInt("actionIntentType"))
    }

    @Test fun unknownProgressDoesNotClaimZeroAndTextIsEscaped() {
        val snapshot = TaskNotification("处理\"\n词库", "测试", WorkProgress("处理中"))
        val param = JSONObject(HyperIslandPayload.build(snapshot, emptyList())).getJSONObject("param_v2")
        assertFalse(param.has("progressInfo"))
        assertEquals(snapshot.title, param.getJSONObject("chatInfo").getString("title"))
        assertEquals("处理中", param.getString("ticker"))
    }

    @Test fun progressIsClamped() {
        val param = JSONObject(HyperIslandPayload.build(TaskNotification("任务", "", WorkProgress("阶段", 200)), emptyList()))
            .getJSONObject("param_v2")
        assertEquals(100, param.getJSONObject("progressInfo").getInt("progress"))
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
