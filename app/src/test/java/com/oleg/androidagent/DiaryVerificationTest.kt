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
        assertFalse(DiaryVerification.addedExactly(before, before.copy(meal = "dinner", entries = listOf(old, banana)), preview))
        assertFalse(DiaryVerification.addedExactly(before, before.copy(date = "2026-11-17", entries = listOf(old, banana)), preview))
    }
    @Test fun decimalCommaAndEquivalentGramsAreAccepted() { assertTrue(verify(listOf(old, banana.copy(portion = "1,0 г")))) }
    private val cardName = "Snack: Chocolate and cottage cheese"
    private val cardPreview = "$cardName: 89 g\n172 ккал; Б 10, Ж 8, У 15"
    private val card = DiaryEntry(cardName, "89 г", "172")
    private fun verifyIncomplete(entries: List<DiaryEntry>, after: DiarySnapshot = before.copy(entries = entries)) =
        DiaryVerification.addedExactly(before.copy(entries = emptyList(), complete = false), after, cardPreview)

    @Test fun incompleteBeforeAcceptsOneMatchingCard() {
        assertTrue(verifyIncomplete(listOf(old, card)))
        assertTrue(verifyIncomplete(listOf(card.copy(name = "  SNACK:\u00a0 Chocolate  and cottage cheese  "))))
        assertTrue(verifyIncomplete(listOf(card.copy(name = "Snack: Chocolate and cot…"))))
        assertTrue(verifyIncomplete(listOf(card.copy(name = "$cardName extended"))))
        assertTrue(verifyIncomplete(listOf(card.copy(portion = "89.5 g", calories = "173"))))
        assertTrue(verifyIncomplete(listOf(card.copy(portion = "1 порция"))))
        assertTrue(DiaryVerification.addedExactly(before.copy(complete = false), before.copy(entries = listOf(banana)), preview))
    }
    @Test fun incompleteBeforeRejectsMissingOrMismatchedCard() {
        assertFalse(verifyIncomplete(emptyList()))
        for (row in listOf(old, card.copy(name = "Different card"), card.copy(name = "Snack: Chocolate"),
            card.copy(name = ""), card.copy(portion = "89.51 g"), card.copy(calories = "173.01"),
            card.copy(portion = "89 g / 90 g"), card.copy(portion = ""))) {
            assertFalse(row.toString(), verifyIncomplete(listOf(row)))
        }
        assertFalse(DiaryVerification.addedExactly(before.copy(complete = false),
            before.copy(entries = listOf(banana.copy(portion = "1 порция"))), preview))
    }
    @Test fun incompleteBeforeRejectsTwoMatchingCards() {
        assertFalse(verifyIncomplete(listOf(card, card.copy(name = "Snack: Chocolate and cot…"))))
    }
    @Test fun incompleteBaselineStillRequiresCompleteMatchingContext() {
        assertFalse(verifyIncomplete(listOf(card), before.copy(entries = listOf(card), complete = false)))
        assertFalse(verifyIncomplete(listOf(card), before.copy(entries = listOf(card), date = "2026-11-17")))
        assertFalse(verifyIncomplete(listOf(card), before.copy(entries = listOf(card), meal = "dinner")))
        assertNull(DiaryVerification.added(before.copy(complete = false), before.copy(entries = listOf(card))))
    }
    @Test fun completeBeforeStillRequiresExactDeltaWithoutNameMatching() {
        assertTrue(DiaryVerification.addedExactly(before, before.copy(entries = listOf(old, card.copy(name = "Other"))), cardPreview))
        assertFalse(DiaryVerification.addedExactly(before, before.copy(entries = listOf(card)), cardPreview))
        assertFalse(DiaryVerification.addedExactly(before, before.copy(entries = listOf(old, card, card)), cardPreview))
    }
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

    @Test fun fractionGramsAndLiveDiaryAreVerified() {
        for ((text, expected) in listOf("203 1/2 г" to "203.5", "1/2 г" to "0.5", "1 3/4 g" to "1.75",
            "203½ г" to "203.5", "½ г" to "0.5", "203\u00a01/2\u202fг" to "203.5",
            "1\u20093/4 g" to "1.75", "⅝ g" to "0.625", "1\u2009234,5 г" to "1234.5")) {
            assertEquals(text, 0, expected.toBigDecimal().compareTo(DiaryVerification.grams(text)))
        }
        val livePreview = "Approved: 203.5 g\n645 (26%) ккал; Б 0, Ж 0, У 0"
        val row = DiaryEntry("Renamed", "203 1/2 г", "645")
        fun live(portion: String, calories: String = "645") = DiaryVerification.addedExactly(before,
            before.copy(entries = listOf(old, row.copy(portion = portion, calories = calories))), livePreview)
        assertTrue(live(row.portion))
        assertTrue(live("203 г", "646"))
        assertTrue(live("204 г"))
        assertFalse(live("204.01 г"))
        assertFalse(live("203 1/2 г", "646.01"))
        val saved = SavedMealDraft("Saved", listOf(SavedIngredient("Meal", "203.5")), "645", "0", "0", "0")
        assertTrue(saved.verified(before, before.copy(entries = listOf(old, row))))
        assertTrue(saved.verified(before, before.copy(entries = listOf(old, row.copy(portion = "204 г")))))
        assertFalse(saved.verified(before, before.copy(entries = listOf(old, row.copy(portion = "204.01 г")))))
        assertEquals("407", FoodSearch.grams(org.json.JSONObject().put("count", "2"), "1 порция (203 1/2 г)"))
        assertEquals("203.5", FoodSearch.grams(org.json.JSONObject(), "203½ г"))
    }
    @Test fun malformedFractionsNeverYieldTheirDenominator() {
        for (text in listOf("203 1/0 г", "1/0 g", "203 1/x2 г", "1//2 г", "1 / 2 г", "203 1/2/3 г",
            "203 1/2x г", "-1/2 г", "203-1/2 г", "203 1/2 г, 1 g")) {
            assertNull(text, DiaryVerification.grams(text))
            try { FoodSearch.grams(org.json.JSONObject(), text); fail(text) } catch (_: MealRefusal) {}
        }
        assertNull(DiaryVerification.added(before, before.copy(entries = listOf(old.copy(portion = "200 1/4 г")))))
    }
    @Test fun servingRowsAndUnknownWordingAreVerified() {
        assertTrue(DiaryVerification.gramsMatch("2 1/2 x 100g, 250 г", java.math.BigDecimal(250)))
        assertTrue(DiaryVerification.gramsMatch("2½ x 100g", java.math.BigDecimal(250)))
        assertFalse(DiaryVerification.gramsMatch("2 1/2 x 100g, 250 г", java.math.BigDecimal(100)))
        assertNull(DiaryVerification.rowGrams("2 x 100g, 250 г"))
        val empty = before.copy(entries = emptyList())
        fun verified(portion: String, calories: String, approved: String = "Филе: 250 g\n365 (15%) ккал; Б 50г") =
            DiaryVerification.addedExactly(empty, empty.copy(entries = listOf(DiaryEntry("Филе", portion, calories))), approved)
        assertTrue(verified("2 1/2 x 100g, 250 г", "365"))
        assertFalse(verified("2 1/2 x 100g, 250 г", "300"))
        assertFalse(verified("110 г", "365"))
        assertFalse(verified("2 x 100g, 300 г", "365"))
        assertFalse(verified("203 1/0 г", "365"))
        assertFalse(verified("100 г, 250 г", "365"))
        assertTrue(verified("1 порция", "365"))
        assertFalse(verified("1 порция", "300"))
        assertFalse(verified("1 порция", "5", "Вода: 250 g\n5 ккал; Б 0г"))
    }
    @Test fun singleServingRowsUseTheLastGramTokenOnly() {
        for ((text, expected) in listOf("100g, 100 г" to "100", "73g, 73 г" to "73",
            "100,5g, 100,5 г" to "100.5",
            " 100\u00a0g,\u202f100\u00a0г " to "100", "1/2g, 1/2 г" to "0.5")) {
            assertEquals(text, 0, expected.toBigDecimal().compareTo(DiaryVerification.rowGrams(text)))
        }
        assertFalse(DiaryVerification.gramsMatch("150g, 150 г", java.math.BigDecimal(100)))
        for (text in listOf("100g, 100 г, 100g", "Brand 100g, 100 г", "100g, total 100 г",
            "100g, 100 г extra", "100g / 100 г", "1/0g, 100 г")) {
            assertNull(text, DiaryVerification.rowGrams(text))
        }
        val empty = before.copy(entries = emptyList())
        assertTrue(DiaryVerification.addedExactly(empty,
            empty.copy(entries = listOf(DiaryEntry("Meal", "100g, 100 г", "172"))), "Meal: 100 g\n172 ккал; Б 10"))
    }
}
