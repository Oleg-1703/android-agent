package com.oleg.androidagent

import org.json.JSONArray
import org.json.JSONObject

data class DiaryEntry(val name: String, val portion: String, val calories: String)

data class DiarySnapshot(val date: String, val meal: String, val entries: List<DiaryEntry>, val complete: Boolean) {
    fun json(): JSONObject = JSONObject().put("date", date).put("meal", meal).put("complete", complete)
        .put("entries", JSONArray(entries.map { JSONObject().put("name", it.name).put("portion", it.portion).put("calories", it.calories) }))

    companion object {
        fun parse(value: JSONObject) = DiarySnapshot(value.getString("date"), value.getString("meal"),
            value.objects("entries").map { DiaryEntry(it.getString("name"), it.getString("portion"), it.getString("calories")) },
            value.getBoolean("complete"))
    }
}

/** A numeric multiset delta, never an acknowledgement of an uncertain click. */
object DiaryVerification {
    private const val NUMBER = "[0-9]+(?:[ \\u00a0\\u202f][0-9]{3})*(?:[.,][0-9]+)?"
    private fun number(value: String) = value.replace(Regex("[\\s\\p{Zs}]"), "").replace(',', '.').toBigDecimalOrNull()
    fun grams(value: String): java.math.BigDecimal? {
        val matches = Regex("(?<![\\p{L}\\p{N}.,+\\-])($NUMBER)[\\s\\p{Zs}]*[gг](?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE).findAll(value).toList()
        return matches.singleOrNull()?.groupValues?.get(1)?.let(::number)
    }
    fun calories(value: String): java.math.BigDecimal? = Regex("^[\\s\\p{Zs}]*($NUMBER)[\\s\\p{Zs}]*(?:\\([0-9]+%\\))?[\\s\\p{Zs}]*(?:ккал|kcal)?[\\s\\p{Zs}]*$", RegexOption.IGNORE_CASE)
        .matchEntire(value)?.groupValues?.get(1)?.let(::number)

    fun added(before: DiarySnapshot, after: DiarySnapshot): List<DiaryEntry>? {
        if (!before.complete || !after.complete || before.date != after.date || before.meal != after.meal) return null
        val remaining = after.entries.toMutableList()
        for (entry in before.entries) {
            val kcal = calories(entry.calories) ?: return null
            val portion = grams(entry.portion)
            val index = remaining.indexOfFirst { row ->
                calories(row.calories)?.compareTo(kcal) == 0 &&
                    (if (portion != null) grams(row.portion)?.compareTo(portion) == 0
                     else row.portion.trim().replace(Regex("[\\s\\p{Zs}]+"), " ") == entry.portion.trim().replace(Regex("[\\s\\p{Zs}]+"), " "))
            }
            if (index < 0) return null
            remaining.removeAt(index)
        }
        return remaining
    }

    @Suppress("UNUSED_PARAMETER")
    fun addedExactly(before: DiarySnapshot, after: DiarySnapshot, preview: String, screenName: String? = null): Boolean {
        val row = added(before, after)?.singleOrNull() ?: return false
        val lines = preview.lines()
        val approvedGrams = grams(lines.firstOrNull()?.substringAfterLast(':') ?: return false) ?: return false
        val approvedCalories = calories(lines.getOrNull(1)?.substringBefore(';') ?: return false) ?: return false
        val actualCalories = calories(row.calories) ?: return false
        return grams(row.portion)?.compareTo(approvedGrams) == 0 && (actualCalories - approvedCalories).abs() <= java.math.BigDecimal.ONE
    }
}

class DiaryVerificationFailure(before: DiarySnapshot, after: DiarySnapshot?, preview: String) : IllegalArgumentException(
    describe(after, before.meal, preview)) {
    val diary: JSONObject = JSONObject().put("before", bounded(before)).put("after", after?.let(::bounded) ?: JSONObject.NULL)
        .put("preview", preview.take(1000))
    companion object {
        private fun bounded(snapshot: DiarySnapshot): JSONObject = snapshot.copy(entries = snapshot.entries.take(20).map {
            DiaryEntry(it.name.take(60), it.portion.take(80), it.calories.take(24))
        }).json().put("truncated", snapshot.entries.size > 20 || snapshot.entries.any { it.name.length > 60 || it.portion.length > 80 || it.calories.length > 24 }).put("date", snapshot.date.take(32)).put("meal", snapshot.meal.take(32))
        private fun describe(after: DiarySnapshot?, meal: String, preview: String): String {
            val name = mapOf("breakfast" to "Завтрак", "lunch" to "Обед", "dinner" to "Ужин", "snacks" to "Перекус")[meal] ?: meal.take(32)
            val rows = after?.entries?.take(8)?.joinToString("; ") { "${it.name.take(60)}, ${it.portion.take(60)}, ${it.calories.take(24)} ккал" }
            val seen = when { after == null -> "прочитать не удалось"; rows.isNullOrEmpty() -> "строк не прочитано"; else -> rows }
            val note = if (after != null && !after.complete) " (прочитан не полностью)" else ""
            val more = if (after != null && after.entries.size > 8) "; ещё ${after.entries.size - 8} строк" else ""
            return "$name$note: $seen$more. Ожидаемая позиция не сопоставлена: ${preview.take(300)}. Повторно не записываю."
        }
    }
}
