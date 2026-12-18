package box.dicts.app.data

import org.json.JSONArray
import org.json.JSONObject

/** Xiaomi Focus V3 wire format for ordinary and Shizuku-assisted delivery. */
internal object HyperIslandPayload {
    fun compactPercent(percent: Int): String = "$percent%"

    fun buildCustom(snapshot: TaskNotification, expand: Boolean = false, actionTitles: List<String> = emptyList()): String {
        val useSystemTextButtons = snapshot.category == TaskCategory.UPLOAD &&
            snapshot.confirmationTitle != null && actionTitles.isNotEmpty()
        val param = JSONObject(build(snapshot, actionTitles, expand, useSystemTextButtons)).getJSONObject("param_v2")
        param.remove("coverInfo")
        param.remove("picInfo")
        return param.toString()
    }

    fun dismissCustom(snapshot: TaskNotification): String = JSONObject(buildCustom(snapshot)).apply {
        getJSONObject("param_island").put("dismissIsland", true).put("needCloseAnimation", true)
    }.toString()

    fun dismissSystem(snapshot: TaskNotification, actionTitles: List<String>): String =
        JSONObject(build(snapshot, actionTitles, systemTextButtons = true)).apply {
            getJSONObject("param_v2").apply {
                remove("textButton")
                getJSONObject("param_island").put("dismissIsland", true).put("needCloseAnimation", true)
            }
        }.toString()

    fun build(snapshot: TaskNotification, actionTitles: List<String>, expand: Boolean = false, systemTextButtons: Boolean = false): String {
        val percent = snapshot.progress?.percent?.coerceIn(0, 100)
        val confirmation = snapshot.category == TaskCategory.UPLOAD && snapshot.confirmationTitle != null
        val short = when {
            snapshot.paused -> "已暂停"
            confirmation -> "确认上传"
            else -> percent?.let(::compactPercent) ?: "处理中"
        }
        val pic = JSONObject().put("type", 1).put("pic", "miui.focus.pic_logo")
        val textInfo = JSONObject().put("title", snapshot.title.take(40)).put("showHighlightColor", false)
        if (confirmation && snapshot.text.isNotBlank()) textInfo.put("content", snapshot.text.take(100))
        val left = JSONObject().put("type", 1).put("picInfo", pic).put("textInfo", textInfo)
        val big = JSONObject().put("imageTextInfoLeft", left)
        if (!confirmation && (percent != null || snapshot.category == TaskCategory.UPLOAD)) {
            // Native text participates in SystemUI's status-bar contrast updates, unlike bitmap digits.
            big.put("progressTextInfo", JSONObject()
                .put("progressInfo", JSONObject().put("progress", percent ?: 0)
                    .put("colorReach", "#3482FF").put("colorUnReach", "#40516C").put("isCCW", true))
                // Keep the number and % in one native label so SystemUI lays them out together.
                .put("textInfo", JSONObject().put("title", percent?.let(::compactPercent).orEmpty())
                    .put("narrowFont", percent != null).put("showHighlightColor", false)))
        }
        val island = JSONObject().put("islandProperty", 1).put("islandPriority", 2)
            .put("dismissIsland", false).put("needCloseAnimation", true)
            .put("smallIslandArea", JSONObject().put("picInfo", pic))
            .put("bigIslandArea", big)
        val actions = JSONArray()
        actionTitles.withIndex().filter { snapshot.category != TaskCategory.DICTIONARY || it.value == "取消" }
            .take(2).forEach { (index, title) ->
            val actionKey = "miui.focus.action_$index"
            val action = JSONObject().put("type", if (systemTextButtons) 1 else 2)
                .put("actionTitle", title).put("action", actionKey)
            if (systemTextButtons) action.put("actionIntent", actionKey).put("actionIntentType", 3)
            else action.put("clickWithCollapse", false)
            if (!systemTextButtons && (title == "暂停" || title == "继续" || title == "上传" || title == "覆盖" || snapshot.category == TaskCategory.DICTIONARY)) {
                action.put("actionBgColor", "#3482FF").put("actionBgColorDark", "#3482FF")
                    .put("actionBgPressColor", "#2868CC").put("actionBgPressColorDark", "#2868CC")
                    .put("actionTitleColor", "#FFFFFF").put("actionTitleColorDark", "#FFFFFF")
            }
            actions.put(action)
        }
        val param = JSONObject().put("protocol", 3).put("business", "dictsbox_" + snapshot.category.channelId)
            .put("updatable", true).put("ticker", short)
            // Official guide: enableFloat is for updates; islandFirstFloat covers a new notification.
            .put("enableFloat", expand).put("islandFirstFloat", expand).put("isShowNotification", true)
            .put("showSmallIcon", false)
            // Cover artwork has no chat-avatar application badge.
            .put("coverInfo", JSONObject().put("picCover", "miui.focus.pic_logo")
                .put("title", snapshot.title.take(40)).put("content", snapshot.text.take(100)))
            .put("param_island", island)
        if (actions.length() > 0) param.put("textButton", actions)
        if (percent != null && !confirmation) param.put("picInfo", JSONObject().put("type", 1)
            .put("pic", "miui.focus.pic_progress").put("picDark", "miui.focus.pic_progress"))
        return JSONObject().put("param_v2", param).toString()
    }
}
