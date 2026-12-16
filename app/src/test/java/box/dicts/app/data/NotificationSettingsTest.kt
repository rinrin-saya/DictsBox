package box.dicts.app.data

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotificationSettingsTest {
    @Test fun legacyChoiceMigratesAndStyleSwitchPreservesIslandOptions() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("hyper-island", Context.MODE_PRIVATE)
        prefs.edit().clear().putString("mode", "SHIZUKU").commit()
        val settings = HyperIslandSettings(context)
        assertFalse(settings.notificationUnlocked.value)
        assertEquals(NotificationStyle.HYPER_ISLAND, settings.style.value)
        assertTrue(settings.shizuku.value)
        assertEquals(IslandMode.SHIZUKU, settings.mode.value)

        settings.selectStyle(NotificationStyle.STANDARD)
        assertEquals(IslandMode.OFF, settings.mode.value)
        settings.selectStyle(NotificationStyle.LIVE_ACTIVITY)
        assertEquals(IslandMode.OFF, settings.mode.value)
        settings.selectStyle(NotificationStyle.HYPER_ISLAND)
        assertEquals(IslandMode.SHIZUKU, settings.mode.value)
        settings.setShizuku(false)
        settings.selectRoute(IslandMode.DIRECT)
        assertEquals(IslandMode.DIRECT, settings.mode.value)
        settings.setShizuku(true)
        settings.setShizuku(false)
        assertEquals(IslandMode.DIRECT, settings.mode.value)
        settings.unlockNotifications()

        val reopened = HyperIslandSettings(context)
        assertTrue(reopened.notificationUnlocked.value)
        assertEquals(NotificationStyle.HYPER_ISLAND, reopened.style.value)
        assertEquals(IslandMode.DIRECT, reopened.mode.value)
        assertFalse(reopened.shizuku.value)
    }

    @Test fun existingDefaultRetainsLiveActivityAndHidesEntry() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("hyper-island", Context.MODE_PRIVATE).edit().clear().commit()
        val settings = HyperIslandSettings(context)
        assertEquals(NotificationStyle.LIVE_ACTIVITY, settings.style.value)
        assertEquals(IslandMode.OFF, settings.mode.value)
        assertFalse(settings.notificationUnlocked.value)
    }
}
