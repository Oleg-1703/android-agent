package com.oleg.androidagent

import java.time.LocalDate
import java.time.Month
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Compare a visible FatSecret date with the wanted day, including the year when FatSecret displays it. */
object FatUiDate {
    private val todayWords = setOf("today", "сегодня")
    private val yesterdayWords = setOf("yesterday", "вчера")
    private fun normalized(value: String) = value.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }
    private fun languages(locale: Locale) = setOf(locale, Locale.ENGLISH, Locale.forLanguageTag("ru"))
    private val styles = listOf(TextStyle.FULL, TextStyle.FULL_STANDALONE, TextStyle.SHORT, TextStyle.SHORT_STANDALONE)
    private data class Names(val months: Map<String, Set<Int>>, val weekdays: Map<String, Set<Int>>)
    private val names = java.util.concurrent.ConcurrentHashMap<Locale, Names>()
    private fun names(locale: Locale): Names = names.getOrPut(locale) {
        val months = mutableMapOf<String, MutableSet<Int>>()
        val weekdays = mutableMapOf<String, MutableSet<Int>>()
        for (language in languages(locale)) for (style in styles) {
            for (month in Month.values()) {
                val name = normalized(month.getDisplayName(style, language))
                months.getOrPut(name) { mutableSetOf() }.add(month.value)
                for (length in 3 until name.length) months.getOrPut(name.take(length)) { mutableSetOf() }.add(month.value)
            }
            for (day in DayOfWeek.values()) weekdays.getOrPut(normalized(day.getDisplayName(style, language))) { mutableSetOf() }.add(day.value)
        }
        Names(months, weekdays)
    }
    /** A formatted date only; relative words never match here. */
    fun matches(value: String, date: LocalDate, locale: Locale = Locale.getDefault()): Boolean {
        val tokens = Regex("\\p{L}+|\\p{N}+").findAll(value.lowercase(Locale.ROOT)).map { it.value }.toList()
        val names = names(locale)
        var days = 0
        var years = 0
        var months = 0
        var weekdays = 0
        for ((index, token) in tokens.withIndex()) {
            if (token.all { it in '0'..'9' }) {
                when (token.length) {
                    1, 2 -> if (++days > 1 || token.toInt() != date.dayOfMonth) return false
                    4 -> if (++years > 1 || token.toInt() != date.year) return false
                    else -> return false
                }
            } else if (token in setOf("г", "года")) {
                val previous = tokens.getOrNull(index - 1).orEmpty()
                if (previous.length != 4 || !previous.all { it in '0'..'9' }) return false
            } else {
                val month = names.months[token]
                val weekday = names.weekdays[token]
                if (month != null) {
                    if (month.size != 1 || month.single() != date.monthValue || ++months > 1) return false
                } else if (weekday != null) {
                    if (weekday.size != 1 || weekday.single() != date.dayOfWeek.value || ++weekdays > 1) return false
                } else return false
            }
        }
        return days == 1 && months == 1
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
