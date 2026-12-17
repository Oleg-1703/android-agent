package com.oleg.androidagent

import java.time.LocalDate
import java.util.Locale

/** The days a custom meal may be written to: today and [DAYS_BACK] days back, never the future. */
object MealDates {
    const val DAYS_BACK = 7L
    const val REFUSAL = "Записать можно только за сегодня или не дальше $DAYS_BACK дней назад, не в будущее."
    private val weekdays = listOf("пн", "вт", "ср", "чт", "пт", "сб", "вс")
    fun parse(value: String): LocalDate? = runCatching { LocalDate.parse(value) }.getOrNull()
    fun allowed(date: LocalDate, today: LocalDate = LocalDate.now()) = !date.isAfter(today) && !date.isBefore(today.minusDays(DAYS_BACK))
    fun allowed(value: String, today: LocalDate = LocalDate.now()) = parse(value)?.let { allowed(it, today) } ?: false
    /** «вчера, вс 29.11», as the PC draft writes it. */
    fun label(date: LocalDate, today: LocalDate = LocalDate.now()): String {
        val relative = when (date) { today -> "сегодня, "; today.minusDays(1) -> "вчера, "; today.minusDays(2) -> "позавчера, "; else -> "" }
        return relative + "%s %02d.%02d".format(Locale.ROOT, weekdays[date.dayOfWeek.value - 1], date.dayOfMonth, date.monthValue)
    }
    /** The «Дата: …» line of a past-day message; null for today (and for an unreadable date). */
    fun pastLine(value: String, today: LocalDate = LocalDate.now()): String? =
        parse(value)?.takeIf { it != today }?.let { "Дата: ${label(it, today)}" }
}

/** The diary of [date] could not be opened or proved on screen. Thrown before a save, the screen is left as it is for evidence. */
class DiaryDateFailure(date: LocalDate, cause: Throwable? = null) :
    IllegalArgumentException("Не удалось открыть в FatSecret дневник за нужную дату (${MealDates.label(date)}).", cause)
