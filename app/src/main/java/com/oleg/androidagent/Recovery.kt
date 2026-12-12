package com.oleg.androidagent

import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** One recovery shared by all pre-save stages of an item. */
internal class PreSaveRecovery(private val recover: (String, String) -> Boolean) {
    private var used = false
    fun <T> run(goal: String, repeatable: () -> Boolean = { true }, stage: () -> T): T = try { stage() } catch (error: IllegalArgumentException) {
        if (used || !Recovery.recoverable(error) || !repeatable()) throw error
        used = true
        if (!recover(goal, error.message.orEmpty())) throw error
        stage()
    }
}

internal object Recovery {
    const val PACKAGE = "com.fatsecret.android"
    private val labels = setOf("close", "cancel", "later", "skip", "not now", "retry", "ok", "got it", "navigate up", "back",
        "today", "food", "diary", "закрыть", "отмена", "позже", "пропустить", "не сейчас", "повторить", "ок", "понятно",
        "перейти вверх", "назад", "сегодня", "еда", "продукты", "дневник")
    private val dangerous = Regex("delete|удал|save|сохран|subscribe|подпис|premium", RegexOption.IGNORE_CASE)
    fun recoverable(error: Throwable): Boolean = generateSequence(error) { it.cause }.none {
        // A refusal is a decision, not a screen surprise: repeating it would ask the food resolver again.
        it is MealRefusal || it is InterruptedException
    } && !Thread.currentThread().isInterrupted

    private fun nodes(screen: JSONObject): List<JSONObject> = screen.optJSONArray("nodes")?.let { array ->
        (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }.orEmpty()
    private fun flag(node: JSONObject, value: String): Boolean = node.optJSONArray("flags")?.let { flags ->
        (0 until flags.length()).any { flags.optString(it) == value }
    } == true
    // custom_entry_advanced_ok creates the custom food, whatever its label says.
    fun commitId(id: String): Boolean = id.lowercase(Locale.ROOT).let {
        "save" in it || "delete" in it || it.endsWith("custom_entry_advanced_ok") }
    fun tapAllowed(node: JSONObject, screen: JSONObject): Boolean {
        val id = node.optString("id").lowercase(Locale.ROOT)
        if (commitId(id) || flag(node, "disabled") || flag(node, "editable")) return false
        val words = listOf(node.optString("text"), node.optString("desc")).map { it.trim().lowercase(Locale.ROOT) }
        // «OK» only as a system dialog's positive button, never near a destructive or paid word.
        if (words.any { it in setOf("ok", "ок") } &&
            (id.substringAfterLast('/') != "button1" || screen.optBoolean("truncated") || nodes(screen).any { n -> dangerous.containsMatchIn(listOf("text", "desc", "id").joinToString(" ") { n.optString(it) }) })) return false
        return words.any { it in labels } || id.substringAfterLast('/') in setOf("today_link", "food_journal_heading_row_title")
    }
    fun sameNode(expected: JSONObject, actual: JSONObject): Boolean =
        listOf("id", "text", "desc").all { expected.optString(it) == actual.optString(it) } &&
            expected.optJSONArray("bounds")?.toString() == actual.optJSONArray("bounds")?.toString()

    data class Step(val action: String, val node: JSONObject? = null)
    fun allowed(action: JSONObject, screen: JSONObject): Step? {
        if (screen.optString("package") != PACKAGE) return null
        val kind = action.optString("action")
        if (kind == "wait" || kind == "back") return Step(kind)
        val nodes = nodes(screen)
        val index = action.opt("index")
        val node = if (index is Int) nodes.singleOrNull { it.optInt("index", -1) == index } else null
        return when (kind) {
            "tap" -> node?.takeIf { tapAllowed(it, screen) }?.let { Step(kind, it) }
            "scroll_down", "scroll_up" -> (if (action.has("index")) node else nodes.filter { flag(it, "scrollable") }.singleOrNull())
                ?.takeIf { flag(it, "scrollable") && !flag(it, "disabled") }?.let { Step(kind, it) }
            else -> null
        }
    }

    fun run(goal: String, error: String, observe: () -> JSONObject?, advise: (JSONObject) -> JSONObject,
        perform: (Step) -> Boolean, renew: () -> Unit = {}, clock: () -> Long = { System.nanoTime() / 1_000_000 },
        sleep: (Long) -> Unit = Thread::sleep, onExit: (String) -> Unit = {}): Boolean {
        var exitReason = "exception"
        fun finish(reason: String, result: Boolean): Boolean { exitReason = reason; return result }
        val history = mutableListOf<String>()
        var performed = false
        var settle = false
        try {
            val deadline = clock() + 90_000
            repeat(5) {
                if (clock() >= deadline) return finish("deadline", performed)
                renew()
                var observed = observe()
                if (settle) {
                    for (attempt in 1..3) {
                        if (observed?.optString("package") == PACKAGE) break
                        val remaining = deadline - clock()
                        if (remaining <= 0) return finish("deadline", performed)
                        sleep(minOf(1000L, remaining))
                        if (clock() >= deadline) return finish("deadline", performed)
                        observed = observe()
                    }
                }
                settle = false
                if (clock() >= deadline) return finish("deadline", performed)
                val screen = observed ?: return finish("observe_null", false)
                if (screen.optString("package") != PACKAGE) return finish("other_package", false)
                val task = "Восстанови экран FatSecret. Цель: ${goal.take(400)}. Ошибка: ${error.take(400)}. " +
                    "Уже сделано: ${history.joinToString("; ").take(500)}. " +
                    "Можно только закрывать всплывающие окна, ждать загрузки, идти назад, прокручивать, открывать дневник или вкладку Еда. " +
                    "Не сохраняй и не удаляй ничего. Ответь done, когда ожидаемому экрану ничего не мешает; give_up, если восстановление невозможно."
                val body = JSONObject(screen.toString()).put("task", task.take(2000))
                val remaining = deadline - clock()
                if (remaining <= 0) return finish("deadline", performed)
                // A slow adviser cannot extend the recovery's wall-clock budget or run on Android's main thread.
                val call = FutureTask { advise(body) }
                val worker = Thread(call, "screen-recovery-advice").apply { isDaemon = true; start() }
                val reply = try { call.get(remaining, TimeUnit.MILLISECONDS) } catch (_: TimeoutException) {
                    return finish("advice_timeout", false)
                } catch (error: java.util.concurrent.ExecutionException) {
                    if (!recoverable(error)) throw error
                    return finish("advice_error", false)
                } finally { call.cancel(true); worker.interrupt() }
                if (reply.has("error")) return finish("advice_error", false)
                val action = reply.optJSONObject("action") ?: return finish("no_action", false)
                val kind = action.optString("action")
                if (clock() >= deadline) return finish("deadline", performed)
                if (kind == "done") return finish("done", true)
                if (kind == "give_up") return finish("give_up", false)
                val step = allowed(action, screen)
                if (step == null) history.add("${kind.take(40)}: отказано")
                else {
                    renew()
                    if (clock() >= deadline) return finish("deadline", performed)
                    if (step.action == "wait" && deadline - clock() < 2000) return finish("deadline", performed)
                    val ok = perform(step)
                    if (ok) performed = true
                    settle = ok
                    history.add("$kind: ${if (ok) "выполнено" else "пропущено"}")
                }
            }
            return finish("steps_exhausted", performed)
        } catch (error: Exception) {
            if (error is InterruptedException) throw error
            if (!recoverable(error)) throw error
            return false
        } finally { onExit(exitReason) }
    }
}
