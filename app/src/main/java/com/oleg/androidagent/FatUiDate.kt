package com.oleg.androidagent

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Compare a visible FatSecret date with the wanted day, including the year when FatSecret displays it. */
object FatUiDate {
    private val formats = listOf("EEEE, MMM d", "EEE, MMM d", "EEEE, d MMM", "EEE, d MMM", "EEEE, d MMMM",
        "MMM d", "d MMM", "d MMMM", "MMM d, yyyy", "d MMM yyyy", "d MMMM yyyy", "EEEE, MMM d, yyyy", "EEEE, d MMM yyyy",
        "EEEE, MMMM d", "EEE, MMMM d", "EEE, d MMMM", "MMMM d", "MMMM d, yyyy", "EEE, MMM d, yyyy", "EEE, d MMM yyyy",
        "EEEE, MMMM d, yyyy", "EEEE, d MMMM yyyy")
    private val todayWords = setOf("today", "сегодня")
    private val yesterdayWords = setOf("yesterday", "вчера")
    // FatSecret zero-pads some days («дек. 01»), so digit runs are compared as numbers.
    private fun normalized(value: String) =
        value.lowercase(Locale.ROOT).replace(Regex("(?<![0-9])0+(?=[0-9])"), "").filter { it.isLetterOrDigit() }
    private fun numbers(value: String) = Regex("[0-9]+").findAll(value).map { it.value.trimStart('0') }.toList()
    private fun languages(locale: Locale) = setOf(locale, Locale.ENGLISH, Locale.forLanguageTag("ru"))
    /** A formatted date only; relative words never match here. */
    fun matches(value: String, date: LocalDate, locale: Locale = Locale.getDefault()): Boolean {
        val text = normalized(value)
        if (text.isBlank()) return false
        val numbers = numbers(value)
        return languages(locale).any { language ->
            formats.any {
                val formatted = date.format(DateTimeFormatter.ofPattern(it, language))
                normalized(formatted) == text && numbers(formatted) == numbers
            }
        }
    }
    /** The diary header: today reads only Today/Сегодня; a past day reads Yesterday/Вчера (yesterday only) or its date. */
    fun matchesHeader(value: String, date: LocalDate, today: LocalDate = LocalDate.now(), locale: Locale = Locale.getDefault()): Boolean {
        val word = value.trim().lowercase(Locale.ROOT)
        if (date == today) return word in todayWords
        return (date == today.minusDays(1) && word in yesterdayWords) || matches(value, date, locale)
    }
    /** The add-food screen subtitle: today's is a formatted date; a past day may also read Yesterday/Вчера. */
    fun matchesSubtitle(value: String, date: LocalDate, today: LocalDate = LocalDate.now(), locale: Locale = Locale.getDefault()): Boolean =
        if (date == today) matches(value, date, locale) else matchesHeader(value, date, today, locale)

    private fun words(value: String) = Regex("\\p{L}+").findAll(value.lowercase(Locale.ROOT)).map { it.value }.toList()
    /** Month or weekday numbers (1-based) a word may stand for: a full or short name, or 3+ first letters of one. */
    private fun named(word: String, count: Int, patterns: List<String>, locale: Locale, sample: (Int) -> LocalDate): Set<Int> =
        (1..count).filter { number ->
            languages(locale).any { language -> patterns.any { pattern ->
                val name = normalized(sample(number).format(DateTimeFormatter.ofPattern(pattern, language)))
                name == word || (word.length >= 3 && pattern.length == 4 && name.startsWith(word))
            } }
        }.toSet()
    private fun months(word: String, locale: Locale) = named(word, 12, listOf("MMM", "MMMM", "LLL", "LLLL"), locale) { LocalDate.of(2001, it, 1) }
    private fun weekdays(word: String, locale: Locale) = named(word, 7, listOf("EEE", "EEEE", "ccc", "cccc"), locale) { LocalDate.of(2001, 1, it) } // 2001-01-01 is a Monday
    /**
     * A row of the FatSecret calendar list (its date and day texts). Only picks the row to open: the diary header proves
     * the day afterwards. Needs the day number plus a matching month, weekday or relative word, and nothing contradicting.
     */
    fun matchesCalendarRow(texts: List<String>, date: LocalDate, today: LocalDate = LocalDate.now(), locale: Locale = Locale.getDefault()): Boolean {
        val joined = texts.joinToString(" ")
        val numbers = Regex("[0-9]+").findAll(joined).map { it.value.toInt() }.toMutableList()
        if (!numbers.remove(date.dayOfMonth)) return false
        var proof = numbers.remove(date.monthValue) // «29.11»
        if (numbers.any { it != date.year }) return false
        for (word in words(joined)) {
            if (word in todayWords || word in yesterdayWords) {
                if (date != if (word in todayWords) today else today.minusDays(1)) return false
                proof = true
                continue
            }
            val month = months(word, locale)
            val weekday = weekdays(word, locale)
            if (month.isEmpty() && weekday.isEmpty()) continue
            if (date.monthValue !in month && date.dayOfWeek.value !in weekday) return false
            proof = true
        }
        return proof
    }
    /** A month label of the calendar's month switcher («Nov», «Ноябрь 2026»). */
    fun isMonth(value: String, date: LocalDate, locale: Locale = Locale.getDefault()): Boolean {
        val word = words(value).singleOrNull() ?: return false
        return date.monthValue in months(word, locale) && Regex("[0-9]+").findAll(value).all { it.value.toInt() == date.year }
    }
}
