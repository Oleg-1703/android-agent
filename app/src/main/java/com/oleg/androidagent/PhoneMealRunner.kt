package com.oleg.androidagent

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** A durable claim precedes every phone write; status and receipt retries never repeat it. */
class PhoneMealRunner(private val store: StateStore, private val remote: Remote, private val stage: () -> String = { "" },
    private val version: Int = 29, private val scope: String = "",
    private val execute: (JSONObject) -> JSONObject) {
    interface Remote {
        fun claim(id: String): JSONObject
        fun claim(id: String, token: String): JSONObject = claim(id)
        /** The PC's receipt response; `draft_restored: false` (+ `reason`) means the confirmed meal did not return as a draft. */
        fun report(id: String, result: JSONObject): JSONObject
    }
    private fun key(id: String): String {
        require(id.matches(Regex("[a-f0-9]{64}")))
        return "phone_job_$id"
    }
    private fun cached(id: String): JSONObject? = store.get(key(id)).takeIf { it.isNotBlank() }?.let(::JSONObject)
    private val pendingKey = "unfinished_meal_$scope"
    fun pending(): JSONObject? = store.get(pendingKey).takeIf { it.isNotBlank() }?.let(::JSONObject)?.also {
        // The remainder keeps its own day and expires only when that day leaves the window.
        if (!MealDates.allowed(it.getJSONObject("plan").optString("date"))) {
            dropPending(); return null
        }
    }
    fun abandonPending() {
        val pending = pending() ?: return
        val id = pending.getString("id")
        val marked = journal()?.optBoolean("diary_save_pressed") == true
        val result = cached(id)?.optJSONObject("result") ?: JSONObject().put("status", if (marked) "uncertain" else "failed")
            .put("receipts", JSONArray(store.get("custom_receipts").ifBlank { "[]" })).put("stage", if (marked) "after_commit" else "before_commit")
        result.put("phone_pending", false).put("attempt", pending.optInt("attempt") + 1)
            .put("message", result.optString("message") + "\nНезаписанный остаток отменён или заменён новым запросом.")
        store.put(key(id), JSONObject().put("state", "finished").put("result", result).put("needs_report", true).toString())
        dropPending()
        status(id)
    }
    fun requestResume() { pending()?.let { store.put(pendingKey, it.put("requested", true).toString()) } }
    private fun canResume(pending: JSONObject) = pending.optBoolean("requested") ||
        (pending.getJSONObject("plan").optString("date") == java.time.LocalDate.now().toString() && pending.optInt("version") != version)
    fun shouldResume() = pending()?.let(::canResume) ?: false
    fun dropPending() { store.put("finish_msg", ""); store.put(pendingKey, "") }
    fun resume(manual: Boolean = false): JSONObject? {
        val pending = pending() ?: return null
        if (!manual && !canResume(pending)) return null
        pending.remove("requested")
        pending.put("version", version)
        store.put(pendingKey, pending.toString())
        val id = pending.getString("id")
        var journal = journal()
        val plan = JSONObject(pending.getJSONObject("plan").toString()).put("_resume", true)
        if (pending.optBoolean("running")) {
            val progress = store.get("custom_progress_$id").takeIf { it.isNotBlank() }?.let(::JSONObject)?.takeIf { it.optInt("attempt") == plan.optInt("_attempt") }
            plan.put("items", progress?.getJSONArray("remaining") ?: plan.getJSONArray("items"))
            plan.put("_receipts", progress?.getJSONArray("receipts") ?: plan.optJSONArray("_receipts") ?: JSONArray())
            progress?.getJSONArray("unverified")?.let { plan.put("_unverified", it) }
            if (progress != null && journal?.optInt("attempt") == progress.optInt("attempt") &&
                progress.optInt("next_index") > journal.optInt("card_index")) {
                store.put("write_intent", "")
                journal = null // The atomic progress record already retired this card.
            }
        }
        if (journal?.optBoolean("diary_save_pressed") == true && journal.optString("execution_id").let { it.isBlank() || it == id } && !pending.optBoolean("excluded_mark")) {
            val rest = plan.objects("items").drop(1)
            plan.put("items", JSONArray(rest))
            val unknown = plan.optJSONArray("_unverified") ?: JSONArray()
            unknown.put(journal.optJSONObject("item")?.optString("query") ?: "Запись до сбоя")
            plan.put("_unverified", unknown)
            pending.put("plan", plan).put("running", false).put("excluded_mark", true)
            if (rest.isEmpty()) dropPending() else store.put(pendingKey, pending.toString())
            val result = uncertain("Сохранение могло выполниться; повтор этой записи запрещён.")
                .put("receipts", plan.optJSONArray("_receipts") ?: JSONArray()).put("stage", "after_commit").put("attempt", pending.optInt("attempt"))
            if (rest.isNotEmpty()) result.put("phone_pending", true)
            store.put(key(id), JSONObject().put("state", "finished").put("result", result).put("needs_report", true).toString())
            return status(id)
        }
        if (plan.getJSONArray("items").length() == 0) {
            // The process died after the last card was settled but before the result was stored.
            val receipts = plan.optJSONArray("_receipts") ?: JSONArray()
            val unknown = plan.optJSONArray("_unverified") ?: JSONArray()
            val verified = unknown.length() == 0 && receipts.length() > 0
            val result = JSONObject().put("status", if (verified) "complete" else "uncertain").put("receipts", receipts)
                .put("attempt", pending.optInt("attempt")).put("notes", plan.optString("notes"))
            if (verified && plan.optJSONObject("replace")?.optString("job") == store.get("delete_intent") &&
                store.get("delete_owner") == id) {
                try {
                    val readback = execute(JSONObject(plan.toString()).put("_delete_readback", true))
                    result.put("replace_deleted", readback.optBoolean("replace_deleted")).put("notes", readback.optString("notes"))
                } catch (_: Exception) { result.put("replace_deleted", false) }
            }
            if (!verified) result.put("stage", "after_commit").put("message", "Возможно записано, дневник не удалось сверить: " +
                (0 until unknown.length()).joinToString("; ") { unknown.getString(it) } + ". Повторно не записываю.")
            store.put(key(id), JSONObject().put("state", "finished").put("result", result).put("needs_report", true).toString())
            dropPending()
            return status(id)
        }
        store.put(key(id), JSONObject().put("state", "executing").toString())
        return perform(id, plan, pending, false, false)
    }
    private fun journal(): JSONObject? = store.get("write_intent").takeIf { it.isNotBlank() }?.let {
        try { JSONObject(it) } catch (_: org.json.JSONException) { JSONObject().put("diary_save_pressed", true) }
    }
    private fun uncertain(message: String) = JSONObject().put("status", "uncertain").put("message", message)
    fun status(id: String): JSONObject? {
        val local = cached(id) ?: return null
        if (local.optString("state") == "claiming" && local.has("claim_token")) return null
        if (!local.has("result") && pending()?.optString("id") == id) {
            val journal = journal()
            if (journal == null || !journal.optBoolean("diary_save_pressed")) return JSONObject()
                .put("status", "failed").put("phone_pending", true).put("message", "Запись прервалась до сохранения в дневник. Остаток сохранён на телефоне.")
                .put("receipts", JSONArray(store.get("custom_receipts").ifBlank { "[]" }))
        }
        if (!local.has("result")) return uncertain("Запрос уже начинал выполняться на телефоне. Проверь FatSecret; автоматического повтора не будет.")
        if (local.optBoolean("needs_report")) {
            try {
                val answer = remote.report(id, local.getJSONObject("result"))
                // Old PCs send no draft_restored: then the old behaviour (the draft is there) stays.
                if (answer.has("draft_restored") && !answer.optBoolean("draft_restored", true)) local.put("not_restored", answer.optString("reason", "unknown"))
                store.put(key(id), local.put("needs_report", false).toString())
            } catch (_: IOException) {
                // The verified local receipt survives a lost acknowledgement for a later /status.
            }
        }
        // Transient (never stored): the PC has not acknowledged this receipt yet, so it cannot have restored a draft.
        return local.getJSONObject("result").also {
            if (local.optBoolean("needs_report")) it.put("unreported", true)
            // Transient (never stored in the result): the PC did not restore the draft for this job, so a ✅ would hit another one.
            if (local.has("not_restored")) it.put("not_restored", local.getString("not_restored"))
        }
    }
    /** Only the fixed stage identifier (first token, e.g. custom_nutrition_review) is logged, never the free text of the stage. */
    private fun stageFlag(result: JSONObject): Map<String, Any> =
        result.optString("ui_state").substringBefore(' ').takeIf { it.matches(Regex("[A-Za-z0-9_.-]{1,32}")) }?.let { mapOf("last_state" to it) } ?: emptyMap()
    fun run(id: String, prepared: JSONObject): JSONObject = start(id, prepared, false)
    fun cancel(id: String, prepared: JSONObject): JSONObject = start(id, prepared, true)
    private fun start(id: String, prepared: JSONObject, cancel: Boolean): JSONObject {
        status(id)?.let { return it }
        require(prepared.getString("target") == "phone" && prepared.getString("status") == "prepared")
        val plan = JSONObject(prepared.getJSONObject("plan").toString()).put("_execution_id", id).apply {
            listOf("_resume", "_receipts", "_unverified", "_attempt", "_delete_readback").forEach { remove(it) }
        }
        Meals.validate(plan)
        val local = cached(id) ?: JSONObject().put("state", "claiming").put("claim_token", java.util.UUID.randomUUID().toString())
        val expired = !MealDates.allowed(plan.getString("date"))
        val stopping = cancel || expired || local.optBoolean("cancel")
        if (stopping) local.put("cancel", true)
        store.put(key(id), local.toString())
        val claim = try { remote.claim(id, local.getString("claim_token")) } catch (error: IOException) {
            // 409 = the PC refused the claim (unknown job, other executor): retrying cannot help and would hold the queue.
            val refused = (error as? ApiFailure)?.status == 409
            if (stopping || refused) {
                val message = if (stopping) "Запрос отменён до записи. Пришли еду заново, если нужно."
                    else "ПК не дал начать запись по этому плану. На телефоне ничего не записано. Пришли еду заново."
                val result = JSONObject().put("status", "failed").put("message", message).put("receipts", JSONArray())
                store.put(key(id), local.put("state", "finished").put("result", result).toString())
                return result
            }
            val notify = !local.optBoolean("claim_notified")
            store.put(key(id), local.put("claim_notified", true).toString())
            return JSONObject().put("status", "claiming").put("notify", notify)
                .put("message", "Нет ответа ПК на начало записи. На телефоне ничего не записано. Проверь, что ПК включён; повторно еду не отправляй.")
        }
        if (claim.optString("status") != "claimed") {
            val result = uncertain(claim.optString("message", "Этот запрос уже выполнялся. Проверь дневник; повтор запрещён."))
            store.put(key(id), local.put("state", "finished").put("result", result).toString())
            return result
        }
        store.put(key(id), JSONObject().put("state", "executing").toString())
        if (!stopping) {
            abandonPending() // only one remainder is kept: tell the PC the older one is replaced
            val cards = try { WholeMeal.items(plan) } catch (error: Exception) {
                val result = JSONObject().put("status", "failed").put("stage", "before_commit").put("receipts", JSONArray())
                    .put("message", (error.message ?: "Приём пищи не прошёл проверку.") + " Ничего не записано.")
                store.put(key(id), JSONObject().put("state", "finished").put("result", result).put("needs_report", true).toString())
                return requireNotNull(status(id))
            }
            plan.put("notes", listOf(plan.optString("notes"), WholeMeal.composition(plan)).filter { it.isNotBlank() }.joinToString("\n"))
            plan.put("items", JSONArray(cards))
            store.put("custom_receipts", "[]")
        }
        val pending = JSONObject().put("id", id).put("plan", plan).put("attempt", 0)
        return perform(id, plan, pending, stopping)
    }
    private fun perform(id: String, plan: JSONObject, pending: JSONObject, stopping: Boolean, immediate: Boolean = true): JSONObject {
        val attempt = pending.optInt("attempt") + 1
        plan.put("_attempt", attempt)
        // Cleared first: a crash must never pair this attempt with the previous attempt's pressed journal.
        val stale = if (stopping) null else StaleWrite.clear(store)
        pending.remove("excluded_mark")
        pending.put("version", version).put("attempt", attempt).put("running", true).put("plan", plan)
        if (!stopping) {
            store.put("custom_remaining", plan.getJSONArray("items").toString())
            store.put(pendingKey, pending.toString())
        }
        if (!stopping) { store.put("custom_receipts", (plan.optJSONArray("_receipts") ?: JSONArray()).toString()); store.put("custom_unverified", if ((plan.optJSONArray("_unverified")?.length() ?: 0) > 0) "1" else "") }
        val startedAt = System.nanoTime()
        val result = if (stopping) JSONObject().put("status", "failed").put("receipts", JSONArray())
            .put("message", "Запрос отменён до записи. Эта еда не добавлена.")
        else try { execute(plan) } catch (error: Exception) {
            val receipts = JSONArray(store.get("custom_receipts").ifBlank { "[]" })
            val journal = journal()
            val pressed = journal?.optBoolean("diary_save_pressed") == true
            val unverified = store.get("custom_unverified").isNotBlank()
            if (!pressed) store.put("write_intent", "")
            val allRemaining = JSONArray(store.get("custom_remaining").ifBlank { plan.getJSONArray("items").toString() })
            val remaining = if (pressed) JSONArray((1 until allRemaining.length()).map { allRemaining.getJSONObject(it) }) else allRemaining
            // Cards the engine saved but could not verify stay "unverified" in every later attempt.
            val settled = store.get("custom_progress_$id").takeIf { it.isNotBlank() }?.let(::JSONObject)?.takeIf { it.optInt("attempt") == attempt }
            settled?.optJSONArray("unverified")?.let { plan.put("_unverified", it) }
            if (pressed) {
                val unknown = plan.optJSONArray("_unverified") ?: JSONArray()
                unknown.put(journal?.optJSONObject("item")?.optString("query") ?: "Запись до сбоя")
                plan.put("_unverified", unknown)
                pending.put("excluded_mark", true)
            }
            val resumable = remaining.length() > 0 && error !is TodayOnlyRefusal
            val reason = error.message?.take(600).orEmpty()
            val result = JSONObject().put("status", if (pressed || unverified) "uncertain" else "failed")
                .put("receipts", receipts).put("stage", if (pressed) "after_commit" else (error as? PreCommitFailure)?.stage ?: "before_commit")
                .put("ui_state", stage().take(500))
                .put("message", if (pressed) "$reason\nСохранение могло выполниться; автоматически не повторяю."
                    else "$reason\nОставшиеся позиции не записаны в дневник.")
            if (resumable) {
                plan.put("items", remaining).put("_receipts", receipts)
                pending.put("plan", plan).put("running", false)
                store.put(pendingKey, pending.toString())
                // Refusals and mismatching nutrition require a deliberate retry; only a screen failure gets one immediate attempt.
                val cause = (error as? PreCommitFailure)?.cause ?: error
                val interrupted = cause is InterruptedException || Thread.currentThread().isInterrupted // the service is stopping
                val screenFailure = !interrupted && cause !is MealRefusal && (error is PreCommitFailure || cause !is IllegalArgumentException || cause is ScreenTimeout || cause is DiaryReadFailure || cause is DiaryDateFailure)
                if (immediate && screenFailure && !unverified && !pressed) return perform(id, plan.put("_resume", true), pending, false, false)
                result.put("phone_pending", true)
            } else dropPending()
            result
        }
        // An unwritten or unverified past-day meal names its day (a complete one does so in its notes).
        if (result.optString("status") != "complete") MealDates.pastLine(plan.optString("date"))?.let {
            result.put("message", "$it\n" + result.optString("message"))
        }
        // A cancelled or expired other job never owns the stored remainder.
        if (!stopping && !result.optBoolean("phone_pending")) dropPending()
        result.put("attempt", attempt)
        if (result.optString("status") == "uncertain" && !result.has("stage")) result.put("stage", "after_commit")
        if (result.optString("notes").isBlank()) result.put("notes", plan.optString("notes"))
        if (stale != null) {
            // The PC receipt schema has no extra keys; a complete receipt shows notes, the others show the message.
            if (result.optString("status") == "complete") result.put("notes", listOf(result.optString("notes"), stale).filter { it.isNotBlank() }.joinToString("\n"))
            else result.put("message", listOf(result.optString("message"), stale).filter { it.isNotBlank() }.joinToString("\n"))
        }
        Telemetry.log("phone_job", Telemetry.requestHash(id), result.optString("status") == "complete", (System.nanoTime() - startedAt) / 1_000_000,
            flags = mapOf("status" to result.optString("status").take(20), "cancel" to stopping) + stageFlag(result))
        plan.optJSONObject("table")?.let { result.put("table", it).put("meal", plan.optString("meal")) }
        result.put("sources", JSONArray(plan.objects("items").mapNotNull { it.optString("source_url").takeIf(String::isNotBlank) }))
        store.put(key(id), JSONObject().put("state", "finished").put("result", result).put("needs_report", true).toString())
        return requireNotNull(status(id))
    }
}
