package com.oleg.androidagent

import org.json.JSONObject
import java.math.BigDecimal

object MealReplacement {
    fun validate(value: JSONObject, plan: JSONObject) {
        require(value.keys().asSequence().toSet() == setOf("name", "grams", "kcal", "meal", "date", "job"))
        val name = value.getString("name")
        require(name.length in 1..150 && name.none { it.code < 32 })
        require(value.getString("date") == plan.getString("date") && value.getString("meal") == plan.getString("meal"))
        require(Regex("[a-f0-9]{32,64}").matches(value.getString("job")))
        for ((key, limit) in listOf("grams" to "5000", "kcal" to "10000")) {
            val text = value.getString(key)
            require(text.length <= 20 && Regex("[0-9]+(?:\\.[0-9]+)?").matches(text))
            val number = text.toBigDecimal()
            require(number >= BigDecimal.ZERO && number <= limit.toBigDecimal())
            if (key == "grams") require(number > BigDecimal.ZERO)
        }
    }

    fun notice(value: JSONObject, deleted: Boolean = false): String = if (deleted)
        "Новая запись добавлена и проверена. Старую запись удалил и сверил по дневнику: ${value.getString("name")}."
        else "Новая запись добавлена и проверена. Старую удали: " +
        "${value.getString("name")}, ${value.getString("grams")} г, ${value.getString("kcal")} ккал " +
        "(${MealTable.mealName(value.getString("meal")).lowercase()})"
}
