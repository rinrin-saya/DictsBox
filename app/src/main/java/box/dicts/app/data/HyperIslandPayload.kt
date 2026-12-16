package box.dicts.app.data

import org.json.JSONArray
import org.json.JSONObject

/** Xiaomi Focus V3 wire format; shared by all three delivery modes. */
internal object HyperIslandPayload {
    fun build(snapshot: TaskNotification, actionTitles: List<String>): String {
        val percent = snapshot.progress?.percent?.coerceIn(0, 100)
        val short = if (snapshot.paused) "已暂停" else percent?.let { "$it%" } ?: "处理中"
        val pic = JSONObject().put("type", 1).put("pic", "miui.focus.pic_logo")
        val left = JSONObject().put("type", 1).put("picInfo", pic)
            .put("textInfo", JSONObject().put("title", snapshot.title.take(40)))
        val big = JSONObject().put("imageTextInfoLeft", left)
            .put("imageTextInfoRight", JSONObject().put("type", 2)
                .put("textInfo", JSONObject().put("title", short)))
        val island = JSONObject().put("islandProperty", 1).put("islandPriority", 2)
            .put("dismissIsland", false).put("needCloseAnimation", true)
            .put("smallIslandArea", JSONObject().put("picInfo", pic))
            .put("bigIslandArea", big)
        val actions = JSONArray()
        actionTitles.take(2).forEachIndexed { index, title ->
            actions.put(JSONObject().put("type", 2).put("actionTitle", title)
                .put("action", "miui.focus.action_$index")
                .put("clickWithCollapse", false))
        }
        val param = JSONObject().put("protocol", 3).put("business", "dictsbox_background_tasks")
            .put("updatable", true).put("ticker", short).put("enableFloat", false)
            .put("islandFirstFloat", false).put("isShowNotification", true)
            .put("showSmallIcon", false)
            .put("chatInfo", JSONObject().put("picProfile", "miui.focus.pic_logo")
                .put("picProfileDark", "miui.focus.pic_logo")
                .put("title", snapshot.title.take(40)).put("content", snapshot.text.take(100)))
            .put("param_island", island)
        if (actions.length() > 0) param.put("textButton", actions)
        if (percent != null) param.put("progressInfo", JSONObject().put("progress", percent))
        return JSONObject().put("param_v2", param).toString()
    }
}
