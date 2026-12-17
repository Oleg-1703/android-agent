package com.oleg.androidagent

import org.junit.Assert.*
import org.junit.Test

class DiaryNavigationTest {
    private val details = setOf("food_info_root", "fem_save_btn", "fem_delete_btn")

    @Test fun onlyCompleteFatSecretDetailsAreHarmless() {
        assertTrue(DiaryNavigation.existingEntry("com.fatsecret.android", details))
        assertFalse(DiaryNavigation.existingEntry("other.app", details))
        assertFalse(DiaryNavigation.existingEntry(null, details))
        for (id in details) assertFalse(DiaryNavigation.existingEntry("com.fatsecret.android", details - id))
    }

    @Test fun returnWaitsBetweenBacksAndStopsAtDiary() {
        var screen = "details"
        val actions = mutableListOf<String>()
        DiaryNavigation.returnToDiary({
            if (screen == "diary") false else { actions += "back"; true }
        }, {
            actions += "wait"
            screen = if (actions.size == 2) "intermediate" else "diary"
        })
        assertEquals(listOf("back", "wait", "back", "wait"), actions)
    }

    @Test fun returnNeverExceedsThreeBacks() {
        var backs = 0
        var waits = 0
        DiaryNavigation.returnToDiary({ backs++; true }, { waits++ })
        assertEquals(3, backs)
        assertEquals(3, waits)
    }

    @Test fun returnDoesNothingWhenBackIsRefused() {
        DiaryNavigation.returnToDiary({ false }, { fail("Must not wait without Back") })
    }

    @Test fun delayedScrollEventIsAcceptedWithoutAnotherScroll() {
        var elapsed = 0L
        DiaryNavigation.awaitScroll(4, { if (elapsed >= 700) 5 else 4 }, { elapsed += it })
        assertEquals(700L, elapsed)
    }

    @Test fun immediateScrollEventDoesNotWait() {
        DiaryNavigation.awaitScroll(4, { 5 }, { fail("Already received") })
    }

    @Test fun scrollEventAtDeadlineIsAccepted() {
        var elapsed = 0L
        DiaryNavigation.awaitScroll(4, { if (elapsed == 1000L) 5 else 4 }, { elapsed += it })
        assertEquals(1000L, elapsed)
    }

    @Test fun missingOrOlderScrollEventFailsAfterOneSecond() {
        for (sequence in listOf(0L, 3L, 4L)) {
            var elapsed = 0L
            try {
                DiaryNavigation.awaitScroll(4, { sequence }, { elapsed += it })
                fail("Missing event must fail")
            } catch (error: IllegalArgumentException) {
                assertTrue(error.message!!.contains("не подтвердил новые границы"))
                assertEquals(1000L, elapsed)
            }
        }
    }
}
