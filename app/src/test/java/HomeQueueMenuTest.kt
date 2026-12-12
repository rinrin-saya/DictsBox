package box.dicts.app.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeQueueMenuTest {
    @Test fun toggleIsShownBeforeCancelInBothStates() {
        for ((expanded, label) in listOf(false to "显示全部", true to "收起")) {
            val entry = homeQueueMenuEntry(4, expanded, {}, {})
            assertEquals(listOf(label, "取消处理"), entry.items.map { it.text })
        }
    }

    @Test fun smallQueuesKeepOnlyCancel() {
        for (size in 0..3) {
            for (expanded in listOf(false, true)) {
                val entry = homeQueueMenuEntry(size, expanded, {}, {})
                assertEquals(listOf("取消处理"), entry.items.map { it.text })
            }
        }
    }

    @Test fun expandingKeepsTheClosingLabelUntilTheNextOpenSnapshot() {
        var expanded = false
        var open = true
        val closing = homeQueueMenuEntry(4, expanded, {
            expanded = it
            open = false
        }, {})
        requireNotNull(closing.items.first().onClick).invoke()
        assertTrue(expanded)
        assertFalse(open)
        assertEquals("显示全部", closing.items.first().text)

        val reopened = homeQueueMenuEntry(4, expanded, {}, {})
        assertEquals("收起", reopened.items.first().text)
        assertEquals("显示全部", closing.items.first().text)
    }

    @Test fun collapsingKeepsTheClosingLabelUntilTheNextOpenSnapshot() {
        var expanded = true
        var open = true
        val closing = homeQueueMenuEntry(4, expanded, {
            expanded = it
            open = false
        }, {})
        requireNotNull(closing.items.first().onClick).invoke()
        assertFalse(expanded)
        assertFalse(open)
        assertEquals("收起", closing.items.first().text)

        val reopened = homeQueueMenuEntry(4, expanded, {}, {})
        assertEquals("显示全部", reopened.items.first().text)
    }

    @Test fun cancelStillUsesItsOwnCallbackWithoutChangingExpansion() {
        var cancelCalls = 0
        var expansionCalls = 0
        val entry = homeQueueMenuEntry(4, false, { expansionCalls++ }, { cancelCalls++ })
        requireNotNull(entry.items.last().onClick).invoke()
        assertEquals(1, cancelCalls)
        assertEquals(0, expansionCalls)
    }
    @Test fun interruptedQueueAddsContinueBeforeCancelWithoutChangingExpansion() {
        var continued = 0
        var cancelled = 0
        var expanded = 0
        val entry = homeQueueMenuEntry(4, false, { expanded++ }, { cancelled++ },
            canContinue = true, onContinue = { continued++ })
        assertEquals(listOf("显示全部", "继续处理", "取消处理"), entry.items.map { it.text })
        requireNotNull(entry.items[1].onClick).invoke()
        assertEquals(1, continued)
        assertEquals(0, cancelled)
        assertEquals(0, expanded)
    }

    @Test fun pausedSmallQueuesOfferContinueWithoutAnExpandItem() {
        for (size in 1..3) for (expanded in listOf(false, true)) {
            val entry = homeQueueMenuEntry(size, expanded, {}, {}, canContinue = true)
            assertEquals(listOf("继续处理", "取消处理"), entry.items.map { it.text })
        }
    }

    @Test fun recentFailureUsesShortLabelWhileCompletedStatusStaysTheSame() {
        assertEquals("失败" to false, recentBadge(box.dicts.app.data.FileStatus.FAILED))
        assertEquals("处理完成" to true, recentBadge(box.dicts.app.data.FileStatus.PINYIN_DONE))
    }
}
