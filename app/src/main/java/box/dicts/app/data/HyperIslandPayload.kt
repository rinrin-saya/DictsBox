package box.dicts.app.data

import org.json.JSONArray
import org.json.JSONObject

/** Xiaomi Focus V3 wire format for ordinary and Shizuku-assisted delivery. */
internal object HyperIslandPayload {
    fun compactPercent(percent: Int): String = "$percent%"

    fun dismissSystem(snapshot: TaskNotification, actionTitles: List<String>): String =
        JSONObject(build(snapshot, actionTitles)).apply {
            getJSONObject("param_v2").apply {
                remove("textButton")
                getJSONObject("param_island").put("dismissIsland", true).put("needCloseAnimation", true)
            }
        }.toString()

    fun build(snapshot: TaskNotification, actionTitles: List<String>, expand: Boolean = false): String {
        val percent = snapshot.progress?.percent?.coerceIn(0, 100)
        val confirmation = snapshot.category == TaskCategory.UPLOAD && snapshot.confirmationTitle != null
        val short = when {
            snapshot.paused -> "已暂停"
            confirmation -> "确认上传"
            else -> percent?.let(::compactPercent) ?: "处理中"
        }
        val pic = JSONObject().put("type", 1).put("pic", "miui.focus.pic_logo")
        val textInfo = JSONObject().put("title", snapshot.title.take(40)).put("narrowFont", false).put("showHighlightColor", false)
        // Keep the supporting description in the native left text component; the progress ring occupies the separate B area.
        if (snapshot.text.isNotBlank()) textInfo.put("content", snapshot.text.take(100))
        val left = JSONObject().put("type", 1).put("picInfo", pic).put("textInfo", textInfo)
        val big = JSONObject().put("imageTextInfoLeft", left)
        if (!confirmation && (percent != null || snapshot.category == TaskCategory.UPLOAD)) {
            // SystemUI renders the native progress label and adapts it to the active theme.
            big.put("progressTextInfo", JSONObject()
                .put("progressInfo", JSONObject().put("progress", percent ?: 0)
                    .put("colorReach", "#3482FF").put("colorUnReach", "#40516C").put("isCCW", true))
                // Keep the number and % in one native label so SystemUI lays them out together.
                .put("textInfo", JSONObject().put("title", percent?.let(::compactPercent).orEmpty())
                    .put("narrowFont", false).put("showHighlightColor", false)))
        }
        val island = JSONObject().put("islandProperty", 1).put("islandPriority", 2)
            .put("dismissIsland", false).put("needCloseAnimation", true)
            .put("smallIslandArea", JSONObject().put("picInfo", pic))
            .put("bigIslandArea", big)
        val actions = JSONArray()
        actionTitles.withIndex().filter { snapshot.category != TaskCategory.DICTIONARY || it.value == "取消" }
            .take(2).forEachIndexed { buttonIndex, indexedAction ->
                val actionIndex = indexedAction.index
                val title = indexedAction.value
                val actionKey = "miui.focus.action_$actionIndex"
                val action = JSONObject().put("actionTitle", title).put("action", actionKey)
                    .put("actionIntent", actionKey).put("actionIntentType", 3)
                if (buttonIndex == 1 || (snapshot.category == TaskCategory.DICTIONARY && buttonIndex == 0)) {
                    action.put("actionBgColorString", "#3482FF").put("actionBgColorDark", "#3482FF")
                        .put("actionBgPressColor", "#2868CC").put("actionBgPressColorDark", "#2868CC")
                        .put("actionTitleColorString", "#FFFFFF")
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
        return JSONObject().put("param_v2", param).toString()
    }
}
