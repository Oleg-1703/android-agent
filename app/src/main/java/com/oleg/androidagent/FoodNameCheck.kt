package com.oleg.androidagent

internal object FoodNameCheck {
    // FatSecret rewrites punctuation and spacing of a saved name ("3 шт со" -> "3 шт.со"), so only letters,
    // digits and decimal separators ("1,5%" is not "15%") count.
    private fun normalize(name: String): String {
        val text = name.lowercase(java.util.Locale.ROOT).replace('ё', 'е')
        return buildString {
            text.forEachIndexed { index, char ->
                if (char.isLetterOrDigit()) append(char)
                else if (char in ",." && text.getOrNull(index - 1)?.isDigit() == true && text.getOrNull(index + 1)?.isDigit() == true) append('.')
            }
        }
    }

    fun reason(expected: String, seen: List<String>): String? = when {
        seen.isEmpty() -> "absent"
        seen.size > 1 -> "several"
        normalize(expected) != normalize(seen.single()) -> "mismatch"
        else -> null
    }

    fun failure(expected: String, seen: List<String>): String {
        val observed = if (seen.isEmpty()) "элемент названия не виден (0)"
            else "видно (${seen.size}): " + seen.joinToString("; ") { "«$it»" }
        return "Ожидался продукт «$expected»; $observed. Сохранение остановлено."
    }
}
