package box.dicts.app.data

import android.content.Context
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class HyperIslandSettings internal constructor(context: Context) {
    private val prefs = context.getSharedPreferences("hyper-island", Context.MODE_PRIVATE)
    private val legacyMode = runCatching {
        IslandMode.valueOf(prefs.getString("mode", null) ?: "OFF")
    }.getOrDefault(IslandMode.OFF)
    private val selectedStyle = MutableStateFlow(runCatching {
        NotificationStyle.valueOf(prefs.getString("style", null) ?: if (legacyMode == IslandMode.OFF)
            "LIVE_ACTIVITY" else "HYPER_ISLAND")
    }.getOrDefault(NotificationStyle.LIVE_ACTIVITY))
    val style = selectedStyle.asStateFlow()
    private val useShizuku = MutableStateFlow(prefs.getBoolean("shizuku", legacyMode == IslandMode.SHIZUKU))
    val shizuku = useShizuku.asStateFlow()
    private val localRoute = MutableStateFlow(runCatching {
        IslandMode.valueOf(prefs.getString("local-route", null) ?: if (legacyMode == IslandMode.DIRECT)
            "DIRECT" else "AUROGON")
    }.getOrDefault(IslandMode.AUROGON).let { if (it == IslandMode.DIRECT) it else IslandMode.AUROGON })
    val route = localRoute.asStateFlow()
    private val selected = MutableStateFlow(effectiveMode())
    val mode = selected.asStateFlow()
    private val unlocked = MutableStateFlow(prefs.getBoolean("notification-unlocked", false))
    val notificationUnlocked = unlocked.asStateFlow()
    private val message = MutableStateFlow("尚未发送通知")
    val status = message.asStateFlow()

    private fun effectiveMode(): IslandMode = when {
        selectedStyle.value != NotificationStyle.HYPER_ISLAND -> IslandMode.OFF
        useShizuku.value -> IslandMode.SHIZUKU
        else -> localRoute.value
    }
    fun selectStyle(style: NotificationStyle) {
        prefs.edit().putString("style", style.name).apply()
        selectedStyle.value = style
        selected.value = effectiveMode()
        message.value = "已选择：" + style.title
    }
    fun setShizuku(enabled: Boolean) {
        prefs.edit().putBoolean("shizuku", enabled).apply()
        useShizuku.value = enabled
        selected.value = effectiveMode()
    }
    fun selectRoute(mode: IslandMode) {
        require(mode == IslandMode.DIRECT || mode == IslandMode.AUROGON)
        prefs.edit().putString("local-route", mode.name).putBoolean("shizuku", false).apply()
        useShizuku.value = false
        localRoute.value = mode
        selected.value = effectiveMode()
    }
    fun toggleNotificationVisibility(): Boolean {
        val visible = !unlocked.value
        prefs.edit().putBoolean("notification-unlocked", visible).apply()
        unlocked.value = visible
        return visible
    }
    fun report(text: String) { message.value = text }
    fun supported(context: Context): Boolean = Build.VERSION.SDK_INT >= 37 &&
        Build.MANUFACTURER.lowercase() in setOf("xiaomi", "redmi", "poco") &&
        runCatching { Settings.System.getInt(context.contentResolver, "notification_focus_protocol", 0) >= 3 }
            .getOrDefault(false)
    // Persist before the OEM call so a process restart offers restoration instead of rearming.
    var aurogonNeedsRestore: Boolean
        get() = prefs.getBoolean("aurogon-needs-restore", false)
        set(value) { check(prefs.edit().putBoolean("aurogon-needs-restore", value).commit()) }
    companion object {
        @Volatile private var instance: HyperIslandSettings? = null
        fun get(context: Context): HyperIslandSettings = instance ?: synchronized(this) {
            instance ?: HyperIslandSettings(context.applicationContext).also { instance = it }
        }
    }
}
