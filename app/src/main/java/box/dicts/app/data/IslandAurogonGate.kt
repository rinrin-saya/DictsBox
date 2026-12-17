package box.dicts.app.data

import android.content.Context
import android.net.ConnectivityManager
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Aurogon validation mechanism adapted from Xiaomi-SuperIsland-Playground.
 * Copyright 2026 Huber_HaYu. Licensed under the Apache License, Version 2.0.
 * https://www.apache.org/licenses/LICENSE-2.0
 * Provided AS IS, without warranties or conditions of any kind.
 * Source: 0390883c620597a33acf5039600f32567af077b3,
 * island-super-island/.../XiaomiAurogonNetworkGate.java
 * Modified: durable recovery marker; no automatic retry on each progress update.
 */
internal class IslandAurogonGate(context: Context) {
    private val context = context.applicationContext
    private val settings = HyperIslandSettings.get(context)
    private val manager = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
    private fun setBlocked(blocked: Boolean) {
        HiddenApiBypass.addHiddenApiExemptions("Landroid/net/ConnectivityManager;")
        val uid = context.packageManager.getPackageUid("com.xiaomi.xmsf", 0)
        check(uid >= 10000)
        HiddenApiBypass.invoke(ConnectivityManager::class.java, manager, "updateAurogonUidRule", uid, blocked)
    }
    fun arm() {
        check(!settings.aurogonNeedsRestore) { "请先恢复小米推送联网状态" }
        settings.aurogonNeedsRestore = true
        setBlocked(true)
    }
    fun restore(): Boolean {
        if (!settings.aurogonNeedsRestore) return true
        return runCatching {
            setBlocked(false)
            settings.aurogonNeedsRestore = false
        }.isSuccess
    }
}
