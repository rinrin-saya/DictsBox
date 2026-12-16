package box.dicts.app.data

import android.content.Context
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class HyperIslandSettings private constructor(context: Context) {
    private val prefs = context.getSharedPreferences("hyper-island", Context.MODE_PRIVATE)
    private val selected = MutableStateFlow(runCatching {
        IslandMode.valueOf(prefs.getString("mode", null) ?: "OFF")
    }.getOrDefault(IslandMode.OFF))
    val mode = selected.asStateFlow()
    private val message = MutableStateFlow("尚未发送超级岛通知")
    val status = message.asStateFlow()
    fun select(mode: IslandMode) {
        prefs.edit().putString("mode", mode.name).apply()
        selected.value = mode
        message.value = "已选择：" + mode.title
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
