package com.oleg.androidagent

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class MealDatesTest {
    private val today = LocalDate.of(2027, 1, 3)
    @Test fun windowIsTodayAndSevenDaysBack() {
        assertTrue(MealDates.allowed(today, today))
        assertTrue(MealDates.allowed(today.minusDays(7), today))
        assertTrue(MealDates.allowed("2026-12-31", today))
        assertFalse(MealDates.allowed(today.minusDays(8), today))
        assertFalse(MealDates.allowed(today.plusDays(1), today))
        assertFalse(MealDates.allowed("2026-02-30", today))
        assertFalse(MealDates.allowed("", today))
    }
    @Test fun labelNamesNearDaysAndTheWeekday() {
        assertEquals("сегодня, вс 03.01", MealDates.label(today, today))
        assertEquals("вчера, сб 02.01", MealDates.label(today.minusDays(1), today))
        assertEquals("позавчера, пт 01.01", MealDates.label(today.minusDays(2), today))
        assertEquals("чт 31.12", MealDates.label(today.minusDays(3), today))
        assertEquals("Дата: вчера, сб 02.01", MealDates.pastLine("2027-01-02", today))
        assertNull(MealDates.pastLine("2027-01-03", today))
        assertNull(MealDates.pastLine("?", today))
    }
}
