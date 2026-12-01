package com.oleg.androidagent

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.util.Locale

class FatUiDateTest {
    @Test fun acceptsObservedEnglishAndRussianDateLabels() {
        val day = LocalDate.of(2026, 11, 15)
        assertTrue(FatUiDate.matches("Sunday, Nov 15", day, Locale.ENGLISH))
        assertTrue(FatUiDate.matches("воскресенье, 15 нояб.", day, Locale.ENGLISH))
    }
    @Test fun rejectsStaleDayAndExplicitWrongYear() {
        val day = LocalDate.of(2026, 11, 16)
        assertFalse(FatUiDate.matches("Sunday, Nov 15", day))
        assertFalse(FatUiDate.matches("Nov 16, 2025", day))
        assertFalse(FatUiDate.matches("Today", day))
    }
    @Test fun dateMatchingKeepsNumericBoundariesAndRejectsWrongDaySubstrings() {
        val day = LocalDate.of(2026, 11, 29)
        for (value in listOf("Nov 129", "Nov 2, 9", "Nov 2, 92026", "Sunday, Nov 129", "Nov 29, 2025"))
            assertFalse(value, FatUiDate.matchesSubtitle(value, day, LocalDate.of(2026, 11, 30), Locale.ENGLISH))
        assertTrue(FatUiDate.matches("Nov 29, 2026", day, Locale.ENGLISH))
        assertTrue(FatUiDate.matches("29 ноября 2026", day, Locale.ENGLISH))
    }
    private val today = LocalDate.of(2026, 11, 30)
    private fun header(value: String, day: LocalDate, now: LocalDate = today) = FatUiDate.matchesHeader(value, day, now, Locale.ENGLISH)
    @Test fun todayHeaderReadsOnlyTheWordForToday() {
        assertTrue(header("Today", today)); assertTrue(header("Сегодня", today))
        assertFalse(header("Yesterday", today)); assertFalse(header("Monday, Nov 30", today)); assertFalse(header("", today))
    }
    @Test fun yesterdayHeaderMayBeAWordOrItsDate() {
        val day = today.minusDays(1)
        for (value in listOf("Yesterday", "Вчера", "Sunday, Nov 29", "Sun, 29 Nov", "Sunday, November 29", "November 29, 2026",
            "воскресенье, 29 нояб.")) assertTrue(value, header(value, day))
        for (value in listOf("Today", "Saturday, Nov 28", "Sunday, Nov 29, 2025", "")) assertFalse(value, header(value, day))
    }
    @Test fun olderDaysNeedTheirOwnDate() {
        val day = today.minusDays(3)
        assertTrue(header("Friday, Nov 27", day))
        assertFalse(header("Yesterday", day)); assertFalse(header("Вчера", day)); assertFalse(header("Thursday, Nov 26", day))
    }
    @Test fun headerMatchingCrossesTheYearBoundary() {
        val now = LocalDate.of(2027, 1, 1)
        val eve = LocalDate.of(2026, 12, 31)
        for (value in listOf("Yesterday", "Thursday, Dec 31", "Dec 31, 2026", "Thursday, December 31, 2026")) assertTrue(value, header(value, eve, now))
        assertFalse(header("Dec 31, 2027", eve, now)); assertFalse(header("Today", eve, now)); assertFalse(header("Friday, Jan 1", eve, now))
        assertTrue(header("Mon, Dec 28", LocalDate.of(2026, 12, 28), now))
    }
    @Test fun addFoodSubtitleKeepsTheFormattedDateForTodayAndAllowsTheWordForYesterday() {
        assertTrue(FatUiDate.matchesSubtitle("Monday, Nov 30", today, today, Locale.ENGLISH))
        assertFalse(FatUiDate.matchesSubtitle("Today", today, today, Locale.ENGLISH))
        assertTrue(FatUiDate.matchesSubtitle("Yesterday", today.minusDays(1), today, Locale.ENGLISH))
        assertTrue(FatUiDate.matchesSubtitle("Sunday, Nov 29", today.minusDays(1), today, Locale.ENGLISH))
        assertFalse(FatUiDate.matchesSubtitle("Monday, Nov 30", today.minusDays(1), today, Locale.ENGLISH))
    }
    @Test fun calendarRowNeedsTheDayAndNothingContradictingIt() {
        val day = today.minusDays(1)
        fun row(vararg texts: String) = FatUiDate.matchesCalendarRow(texts.toList(), day, today, Locale.ENGLISH)
        assertTrue(row("29 Nov", "Sunday")); assertTrue(row("Nov 29", "Sun")); assertTrue(row("29", "Sunday"))
        assertTrue(row("29/11", "")); assertTrue(row("29 нояб.", "вс")); assertTrue(row("29", "Yesterday"))
        assertFalse(row("29", "")); assertFalse(row("29", "Monday")); assertFalse(row("29 Oct", "Thu"))
        assertFalse(row("22 Nov", "Sunday")); assertFalse(row("Nov 29, 2025", "Sunday")); assertFalse(row("29", "Today"))
        assertTrue(FatUiDate.isMonth("Nov", day, Locale.ENGLISH)); assertTrue(FatUiDate.isMonth("Ноябрь 2026", day, Locale.ENGLISH))
        assertFalse(FatUiDate.isMonth("Nov 2025", day, Locale.ENGLISH)); assertFalse(FatUiDate.isMonth("December", day, Locale.ENGLISH))
    }

    @Test fun zeroPaddedDayMatchesTheLiveSubtitle() {
        val day = java.time.LocalDate.of(2026, 12, 1)
        val ru = java.util.Locale.forLanguageTag("ru")
        for (offset in 0L..30L) {
            val date = day.plusDays(offset)
            val shown = date.format(java.time.format.DateTimeFormatter.ofPattern("EEEE, MMM dd", ru))
            org.junit.Assert.assertTrue(shown, FatUiDate.matches(shown, date, ru))
            org.junit.Assert.assertFalse(shown, FatUiDate.matches(shown, date.plusDays(1), ru))
        }
        org.junit.Assert.assertFalse(FatUiDate.matches("Dec 10", day, java.util.Locale.ENGLISH))
        org.junit.Assert.assertTrue(FatUiDate.matches("Tuesday, Dec 01", day, java.util.Locale.ENGLISH))
    }
}
