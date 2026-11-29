package com.oleg.androidagent

import org.junit.Assert.*
import org.junit.Test

class DiaryVerificationTest {
    private val old = DiaryEntry("Existing", "200 g", "300")
    private val banana = DiaryEntry("Banana", "1 g", "1")
    private val before = DiarySnapshot("2026-11-16", "lunch", listOf(old), true)
    private val preview = "Banana: 1 g\n1 ккал; Б 0, Ж 0, У 0"
    private fun verify(entries: List<DiaryEntry>, complete: Boolean = true) = DiaryVerification.addedExactly(
        before, before.copy(entries = entries, complete = complete), preview)
    @Test fun exactDeltaIsVerified() { assertTrue(verify(listOf(old, banana))) }
    @Test fun duplicatesAreCounted() {
        assertTrue(DiaryVerification.addedExactly(before.copy(entries = listOf(banana)), before.copy(entries = listOf(banana, banana)), preview))
    }
    @Test fun extraOrMissingRowsFail() {
        assertFalse(verify(listOf(old)))
        assertFalse(verify(listOf(banana)))
        assertFalse(verify(listOf(old, banana, banana)))
    }
    @Test fun ChangedExistingRowFails() { assertFalse(verify(listOf(old.copy(calories = "301"), banana))) }
    @Test fun wrongQuantityOrCaloriesFail() {
        assertFalse(verify(listOf(old, banana.copy(portion = "2 g"))))
        assertTrue(verify(listOf(old, banana.copy(name = "Other"))))
        assertTrue(verify(listOf(old, banana.copy(calories = "2"))))
        assertFalse(verify(listOf(old, banana.copy(calories = "2,01"))))
    }
    @Test fun incompleteOrDifferentContextFails() {
        assertFalse(verify(listOf(old, banana), false))
        assertFalse(DiaryVerification.addedExactly(before.copy(complete = false), before.copy(entries = listOf(old, banana)), preview))
        assertFalse(DiaryVerification.addedExactly(before, before.copy(meal = "dinner", entries = listOf(old, banana)), preview))
        assertFalse(DiaryVerification.addedExactly(before, before.copy(date = "2026-11-17", entries = listOf(old, banana)), preview))
    }
    @Test fun decimalCommaAndEquivalentGramsAreAccepted() { assertTrue(verify(listOf(old, banana.copy(portion = "1,0 г")))) }
    @Test fun observedCalorieTargetPercentageIsAccepted() {
        assertTrue(DiaryVerification.addedExactly(before, before.copy(entries = listOf(old, banana)), preview.replace("1 ккал", "1 (0%) ккал")))
    }
    @Test fun displayFormatAmbiguityFailsClosed() {
        assertFalse(DiaryVerification.addedExactly(before, before.copy(entries = listOf(old, banana)), "Banana: 1 g"))
        assertTrue(verify(listOf(old, banana.copy(portion = "1 g, serving"))))
    }

    @Test fun renamedOldAndNewRowsAreVerifiedByNumbers() {
        assertTrue(verify(listOf(old.copy(name = "New spelling", portion = "Brand, 200,00\u00a0г", calories = "300,0\u00a0ккал"), banana.copy(name = "Other"))))
    }
    @Test fun extraDetailTextAndThousandsSpacesAreAccepted() {
        val empty = before.copy(entries = emptyList())
        val row = DiaryEntry("Renamed", "Brand 2026, 1\u00a0234,50 г, portion", "1\u202f200,5 (30%) ккал")
        assertTrue(DiaryVerification.addedExactly(empty, empty.copy(entries = listOf(row)), "Approved: 1 234.50 g\n1 200,0 ккал; Б 0"))
    }
    @Test fun duplicateNumbersWithDifferentNamesStillCountOneNewEntry() {
        val prior = before.copy(entries = listOf(banana.copy(name = "Earlier")))
        assertTrue(DiaryVerification.addedExactly(prior, prior.copy(entries = listOf(banana.copy(name = "Renamed earlier"), banana.copy(name = "New"))), preview))
    }
    @Test fun invalidOrAmbiguousNumbersAreNotGuessed() {
        for (portion in listOf("brand only", "1 g / 2 g", "-1 g", "1 grams"))
            assertFalse(verify(listOf(old, banana.copy(portion = portion))))
        for (kcal in listOf("unknown", "1 20", "1 kcal extra"))
            assertFalse(verify(listOf(old, banana.copy(calories = kcal))))
    }
    @Test fun savedMealSubtractsRenamedRowsAndReadsNumericPortions() {
        val draft = SavedMealDraft("Saved", listOf(SavedIngredient("Banana", "1")), "1", "0", "0", "0")
        val after = before.copy(entries = listOf(old.copy(name = "Renamed", portion = "Brand, 200,0 г", calories = "300 ккал"), banana.copy(name = "Renamed ingredient", portion = "Brand, 1,0 г", calories = "1 (0%) ккал")))
        assertTrue(draft.verified(before, after))
        assertFalse(draft.verified(before, after.copy(entries = after.entries + banana)))
    }
}
