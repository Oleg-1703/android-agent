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
    private val vulgar = mapOf('¼' to "1/4", '½' to "1/2", '¾' to "3/4", '⅐' to "1/7",
        '⅑' to "1/9", '⅒' to "1/10", '⅓' to "1/3", '⅔' to "2/3", '⅕' to "1/5", '⅖' to "2/5",
        '⅗' to "3/5", '⅘' to "4/5", '⅙' to "1/6", '⅚' to "5/6", '⅛' to "1/8", '⅜' to "3/8",
        '⅝' to "5/8", '⅞' to "7/8", '↉' to "0/3")
    fun grams(value: String): java.math.BigDecimal? {
        val normalized = value.map { vulgar[it]?.let { fraction -> " $fraction" } ?: it.toString() }.joinToString("")
        val matches = Regex("(?<![\\p{L}\\p{N}.,+\\-/])([0-9](?:[0-9./\\s\\p{Zs}]|,(?=[0-9]))*)[gг](?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
            .findAll(normalized).toList()
        val match = matches.singleOrNull() ?: return null
        // Reject a suffix of a malformed fraction instead of reading its denominator.
        if (normalized.substring(0, match.range.first).trimEnd().lastOrNull()?.let { it.isDigit() || it in "/+-" } == true) return null
        val token = match.groupValues[1].trim().replace(Regex("[\\s\\p{Zs}]+"), " ")
        val fraction = Regex("(?:([0-9]+) )?([0-9]+)/([0-9]+)").matchEntire(token)
        if (fraction != null) {
            val denominator = fraction.groupValues[3].toBigDecimal()
            if (denominator.signum() == 0) return null
            return (fraction.groupValues[1].toBigDecimalOrNull() ?: java.math.BigDecimal.ZERO) +
                fraction.groupValues[2].toBigDecimal().divide(denominator, java.math.MathContext.DECIMAL128)
        }
        return if (Regex(NUMBER).matches(token)) number(token) else null
    }
    private val servings = Regex("^[\\s\\p{Zs}]*([0-9½¼¾⅓⅔][0-9½¼¾⅓⅔./ \\u00a0]*?)[\\s\\p{Zs}]*[x×х][\\s\\p{Zs}]*([0-9]+(?:[.,][0-9]+)?[\\s\\p{Zs}]*[gг])(?:,[\\s\\p{Zs}]+(.+))?$")
    /** A diary row's total weight. FatSecret also writes servings: «2 1/2 x 100g, 250 г» (the last part is the total). */
    fun rowGrams(value: String): java.math.BigDecimal? {
        val gramToken = "[0-9¼½¾⅐⅑⅒⅓⅔⅕⅖⅗⅘⅙⅚⅛⅜⅝⅞↉][0-9¼½¾⅐⅑⅒⅓⅔⅕⅖⅗⅘⅙⅚⅛⅜⅝⅞↉.,/\\s\\p{Zs}]*[gг]"
        val pair = Regex("($gramToken),[\\s\\p{Zs}]*($gramToken)", RegexOption.IGNORE_CASE).matchEntire(value.trim())
        if (pair != null) return grams(pair.groupValues[1])?.let { first -> grams(pair.groupValues[2])?.takeIf { it.compareTo(first) == 0 } }
        val match = servings.matchEntire(value.trim()) ?: return grams(value)
        val (count, unit, total) = match.destructured
        val product = grams("$count g")?.let { n -> grams(unit)?.multiply(n, java.math.MathContext.DECIMAL128) } ?: return null
        if (total.isEmpty()) return product
        return grams(total)?.takeIf { (it - product).abs() <= java.math.BigDecimal.ONE }
    }
    private val weight = Regex("[0-9½¼¾⅓⅔][\\s\\p{Zs}]*[gг](?![\\p{L}])", RegexOption.IGNORE_CASE)
    fun gramsMatch(value: String, approved: java.math.BigDecimal): Boolean =
        rowGrams(value)?.let { (it - approved).abs() <= java.math.BigDecimal("0.5") } ?: false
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
        if (!after.complete || before.date != after.date || before.meal != after.meal) return false
        val lines = preview.lines()
        val approvedGrams = grams(lines.firstOrNull()?.substringAfterLast(':') ?: return false) ?: return false
        val approvedCalories = calories(lines.getOrNull(1)?.substringBefore(';') ?: return false) ?: return false
        fun matchesNumbers(row: DiaryEntry): Boolean {
            val actualCalories = calories(row.calories) ?: return false
            // Any weight written in grams must parse and agree. Tiny calories cannot prove an unknown portion.
            val portion = if (weight.containsMatchIn(row.portion)) gramsMatch(row.portion, approvedGrams)
                else row.portion.isNotBlank() && approvedCalories >= java.math.BigDecimal(20)
            return portion && (actualCalories - approvedCalories).abs() <= java.math.BigDecimal.ONE
        }
        if (before.complete) return added(before, after)?.singleOrNull()?.let(::matchesNumbers) ?: false

        // Without a complete baseline, require a unique card identity as well as its nutrition.
        fun normalizedName(value: String) = value.trim().removeSuffix("…").removeSuffix("...").trim()
            .replace(Regex("[\\s\\p{Zs}]+"), " ").lowercase(java.util.Locale.ROOT)
        val approvedName = normalizedName(lines.first().substringBeforeLast(':', ""))
        if (approvedName.isEmpty()) return false
        return after.entries.count { row ->
            val name = normalizedName(row.name)
            val sameName = name == approvedName || (minOf(name.length, approvedName.length) >= 20 &&
                (name.startsWith(approvedName) || approvedName.startsWith(name)))
            sameName && matchesNumbers(row)
        } == 1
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
