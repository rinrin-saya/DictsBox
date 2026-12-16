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
        assertTrue(settings.toggleNotificationVisibility())

        val reopened = HyperIslandSettings(context)
        assertTrue(reopened.notificationUnlocked.value)
        assertEquals(NotificationStyle.HYPER_ISLAND, reopened.style.value)
        assertEquals(IslandMode.DIRECT, reopened.mode.value)
        assertFalse(reopened.shizuku.value)
    }

    @Test fun selectingAnImplementationReplacesShizukuAndPersistsTheChoice() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("hyper-island", Context.MODE_PRIVATE).edit().clear().commit()
        val settings = HyperIslandSettings(context)
        settings.selectStyle(NotificationStyle.HYPER_ISLAND)
        settings.setShizuku(true)
        assertEquals(IslandMode.SHIZUKU, settings.mode.value)

        settings.selectRoute(IslandMode.DIRECT)
        assertFalse(settings.shizuku.value)
        assertEquals(IslandMode.DIRECT, settings.mode.value)
        assertEquals(IslandMode.DIRECT, HyperIslandSettings(context).mode.value)

        settings.setShizuku(true)
        assertEquals(IslandMode.SHIZUKU, settings.mode.value)
        settings.selectRoute(IslandMode.AUROGON)
        assertFalse(settings.shizuku.value)
        assertEquals(IslandMode.AUROGON, settings.mode.value)
        assertEquals(IslandMode.AUROGON, HyperIslandSettings(context).mode.value)
    }

    @Test fun hidingAndRevealingEntryPreservesNotificationChoicesAcrossReopens() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("hyper-island", Context.MODE_PRIVATE).edit().clear().commit()
        val settings = HyperIslandSettings(context)
        settings.selectStyle(NotificationStyle.HYPER_ISLAND)
        settings.selectRoute(IslandMode.DIRECT)
        settings.setShizuku(true)
        assertTrue(settings.toggleNotificationVisibility())
        assertFalse(settings.toggleNotificationVisibility())

        val hidden = HyperIslandSettings(context)
        assertFalse(hidden.notificationUnlocked.value)
        assertEquals(NotificationStyle.HYPER_ISLAND, hidden.style.value)
        assertEquals(IslandMode.SHIZUKU, hidden.mode.value)
        assertEquals(IslandMode.DIRECT, hidden.route.value)
        assertTrue(hidden.toggleNotificationVisibility())

        val visible = HyperIslandSettings(context)
        assertTrue(visible.notificationUnlocked.value)
        assertEquals(NotificationStyle.HYPER_ISLAND, visible.style.value)
        assertEquals(IslandMode.SHIZUKU, visible.mode.value)
        assertEquals(IslandMode.DIRECT, visible.route.value)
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
