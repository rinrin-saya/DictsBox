package box.dicts.app.data

internal enum class IslandMode(val title: String, val description: String) {
    OFF("关闭", "使用系统实时通知或普通进度通知"),
    DIRECT("直接发送 / LSPosed", "手机需已通过外部模块解除超级岛白名单限制"),
    AUROGON("免高级权限（实验）", "短暂调整小米推送联网规则，不需要 Root 或 Shizuku"),
    SHIZUKU("Shizuku（实验）", "需启动并授权 Shizuku，短暂调整小米推送联网规则"),
}
