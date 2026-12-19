package box.dicts.app.data

import org.json.JSONArray
import org.json.JSONObject

/** Xiaomi Focus V3 wire format for ordinary and Shizuku-assisted delivery. */
internal object HyperIslandPayload {
    fun compactPercent(percent: Int): String = "$percent%"

    private fun summaryTitle(snapshot: TaskNotification): String = snapshot.category.title

    fun buildCustom(snapshot: TaskNotification, expand: Boolean = false): String {
        val param = JSONObject(build(snapshot, emptyList(), expand, systemTextButtons = false)).getJSONObject("param_v2")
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

    fun build(
        snapshot: TaskNotification,
        actionTitles: List<String>,
        expand: Boolean = false,
        systemTextButtons: Boolean = true,
    ): String {
        val percent = snapshot.progress?.percent?.coerceIn(0, 100)
        val confirmation = snapshot.category == TaskCategory.UPLOAD && snapshot.confirmationTitle != null
        val short = when {
            snapshot.paused -> "已暂停"
            confirmation -> "确认上传"
            else -> percent?.let(::compactPercent) ?: "处理中"
        }
        val pic = JSONObject()
            .put("type", 1)
            .put("pic", "miui.focus.pic_logo")
            .put("picDark", "miui.focus.pic_logo_dark")
        val textInfo = JSONObject()
            .put("title", summaryTitle(snapshot))
            .put("narrowFont", false)
            .put("showHighlightColor", false)
            .put("colorTitle", "#1B2430")
            .put("colorTitleDark", "#FFFFFF")
        if (confirmation && snapshot.text.isNotBlank()) {
            textInfo.put("content", snapshot.text.take(100))
                .put("colorContent", "#536176")
                .put("colorContentDark", "#C2CCDB")
        }
        val left = JSONObject().put("type", 1).put("picInfo", pic).put("textInfo", textInfo)
        val big = JSONObject().put("imageTextInfoLeft", left)
        if (!confirmation && (percent != null || snapshot.category == TaskCategory.UPLOAD)) {
            big.put("progressTextInfo", JSONObject()
                .put("progressInfo", JSONObject()
                    .put("progress", percent ?: 0)
                    .put("colorReach", "#3482FF")
                    .put("colorUnReach", "#40516C")
                    .put("isCCW", true))
                .put("textInfo", JSONObject()
                    .put("title", percent?.let(::compactPercent).orEmpty())
                    .put("narrowFont", false)
                    .put("showHighlightColor", false)
                    .put("colorTitle", "#1B2430")
                    .put("colorTitleDark", "#FFFFFF")))
        }
        val island = JSONObject()
            .put("islandProperty", 1)
            .put("islandPriority", 2)
            .put("dismissIsland", false)
            .put("needCloseAnimation", true)
            .put("smallIslandArea", JSONObject().put("picInfo", pic))
            .put("bigIslandArea", big)
        val actions = JSONArray()
        actionTitles.withIndex()
            .filter { snapshot.category != TaskCategory.DICTIONARY || it.value == "取消" }
            .take(2)
            .forEachIndexed { buttonIndex, indexedAction ->
                val actionIndex = indexedAction.index
                val title = indexedAction.value
                val actionKey = "miui.focus.action_$actionIndex"
                val action = JSONObject()
                    .put("actionTitle", title)
                    .put("action", actionKey)
                if (systemTextButtons) {
                    action.put("actionIntent", actionKey).put("actionIntentType", 3)
                    if (buttonIndex == 1 || (snapshot.category == TaskCategory.DICTIONARY && buttonIndex == 0)) {
                        action.put("actionBgColorString", "#3482FF")
                            .put("actionBgColorDark", "#3482FF")
                            .put("actionBgPressColor", "#2868CC")
                            .put("actionBgPressColorDark", "#2868CC")
                            .put("actionTitleColorString", "#FFFFFF")
                    }
                } else {
                    action.put("type", 2).put("clickWithCollapse", false)
                    if (buttonIndex == 1 || (snapshot.category == TaskCategory.DICTIONARY && buttonIndex == 0)) {
                        action.put("actionBgColor", "#3482FF")
                            .put("actionBgColorDark", "#3482FF")
                            .put("actionBgPressColor", "#2868CC")
                            .put("actionBgPressColorDark", "#2868CC")
                            .put("actionTitleColor", "#FFFFFF")
                            .put("actionTitleColorDark", "#FFFFFF")
                    }
                }
                actions.put(action)
            }
        val cover = JSONObject()
            .put("picCover", "miui.focus.pic_logo")
            .put("title", summaryTitle(snapshot))
            .put("colorTitle", "#1B2430")
            .put("colorTitleDark", "#FFFFFF")
        if (confirmation && snapshot.text.isNotBlank()) {
            cover.put("content", snapshot.text.take(100))
                .put("colorContent", "#536176")
                .put("colorContentDark", "#C2CCDB")
        }
        val param = JSONObject()
            .put("protocol", 3)
            .put("business", "dictsbox_" + snapshot.category.channelId)
            .put("updatable", true)
            .put("ticker", short)
            .put("enableFloat", expand)
            .put("islandFirstFloat", expand)
            .put("isShowNotification", true)
            .put("showSmallIcon", false)
            .put("coverInfo", cover)
            .put("param_island", island)
        if (actions.length() > 0) param.put("textButton", actions)
        return JSONObject().put("param_v2", param).toString()
    }
}
