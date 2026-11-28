package com.oleg.androidagent

internal object FoodNameCheck {
    private fun normalize(name: String) = name.lowercase(java.util.Locale.ROOT).replace('ё', 'е')
        .replace(Regex("(?U)[\\s\\p{Z}]+"), " ").trim()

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
