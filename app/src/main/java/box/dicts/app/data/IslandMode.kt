package box.dicts.app.data

internal enum class IslandMode(val title: String, val description: String) {
    OFF("关闭", "使用系统实时通知或普通进度通知"),
    DIRECT("直接发送", "按小米超级岛官方协议发送通知"),
    SHIZUKU("Shizuku（实验）", "需启动并授权 Shizuku，短暂调整小米推送联网规则"),
}
