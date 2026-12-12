package com.oleg.androidagent

import org.junit.Assert.*
import org.junit.Test

class FoodNameCheckTest {
    @Test fun ignoresCaseYoSpacingAndPunctuation() {
        assertNull(FoodNameCheck.reason("  СЫРНЁК\u00a0\u0085 со\u202fсметаной\n", listOf("сырнек\tсо  сметаной")))
        assertNull(FoodNameCheck.reason("Сырники сладкие 3 шт со сметаной и ягодным соусом",
            listOf("СЫРНИКИ СЛАДКИЕ 3 ШТ СО СМЕТАНОЙ И ЯГОДНЫМ СОУСОМ")))
        // Seen on the phone 2026-11-28: FatSecret stores "шт со" as "шт.со".
        assertNull(FoodNameCheck.reason("Сырники сладкие 3 шт со сметаной и ягодным соусом",
            listOf("Сырники Сладкие 3 шт.со Сметаной и Ягодным Соусом")))
    }
    @Test fun rejectsMissingMultipleAndAlteredNames() {
        assertEquals("mismatch", FoodNameCheck.reason("Молоко 1,5%", listOf("Молоко 15%")))
        assertNull(FoodNameCheck.reason("Молоко 1,5%", listOf("Молоко 1.5 %")))
        assertEquals("absent", FoodNameCheck.reason("Сырники", emptyList()))
        assertEquals("several", FoodNameCheck.reason("Сырники", listOf("Сырники", "Сырники")))
        for (other in listOf("Сырники (бренд)", "Сырник", "", "Сырники 2")) {
            assertEquals("mismatch", FoodNameCheck.reason("Сырники", listOf(other)))
        }
    }
    @Test fun diagnosticsIncludeExpectedObservedAndCount() {
        val mismatch = FoodNameCheck.failure("Сырники", listOf("Омлет"))
        assertTrue(mismatch.contains("Сырники") && mismatch.contains("Омлет"))
        assertTrue(FoodNameCheck.failure("Сырники", emptyList()).contains("не виден (0)"))
        assertTrue(FoodNameCheck.failure("Сырники", listOf("A", "B")).contains("(2)"))
    }
}
