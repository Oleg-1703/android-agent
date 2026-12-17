package com.oleg.androidagent

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.util.Locale

class FatUiDateTest {
    @Test fun everyDayInTwoYearsMatchesItsFieldsAcrossRussianAndEnglishPatterns() {
        val patterns = listOf("EEEE, MMM dd", "EEEE, dd MMM", "EEE, d MMMM", "MMMM d, yyyy", "EEEE, d MMM yyyy", "d LLLL yyyy")
        for (locale in listOf(Locale.ENGLISH, Locale.forLanguageTag("ru"))) {
            var date = LocalDate.of(2026, 1, 1)
            while (date.year <= 2027) {
                for (pattern in patterns) {
                    val text = date.format(java.time.format.DateTimeFormatter.ofPattern(pattern, locale))
                    assertTrue("$text / $date", FatUiDate.matches(text, date, locale))
                    for (other in listOf(date.minusDays(1), date.plusDays(1), date.minusMonths(1)))
                        assertFalse("$text / $other", FatUiDate.matches(text, other, locale))
                    if ('y' in pattern) assertFalse(text, FatUiDate.matches(text, date.minusYears(1), locale))
                }
                date = date.plusDays(1)
            }
        }
    }
    @Test fun liveRussianAbbreviationUsesTheMonthAndWeekdayMeaning() {
        val date = LocalDate.of(2026, 12, 1)
        for (text in listOf("вторник, дек. 01", "01 декабря 2026 г.", "декаб 01 2026 года", "Dec/01"))
            assertTrue(text, FatUiDate.matches(text, date, Locale.ENGLISH))
        for (text in listOf("ноя. 01", "среда, дек. 01", "Dec 01 01", "Dec 01 2026 2026", "Dec 01 г", "Dec 01 2026 г года",
            "Dec 001", "Dec 01 extra", "Dec Dec 01", "Tue Tue Dec 01", "Dec 01 ³", "Dec 01 ٣"))
            assertFalse(text, FatUiDate.matches(text, date, Locale.ENGLISH))
        assertTrue(FatUiDate.matches("mardi, 01 décembre 2026", date, Locale.FRENCH))
        assertTrue(FatUiDate.matches("сент. 01", LocalDate.of(2026, 9, 1), Locale.ENGLISH))
    }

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
