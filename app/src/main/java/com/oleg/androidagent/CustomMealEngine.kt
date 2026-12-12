package com.oleg.androidagent

import org.json.JSONObject
import java.time.LocalDate

interface CustomMealScreen {
    fun renewExecutionScreen() {}
    fun canRecover(): Boolean = false
    fun recover(goal: String, error: String): Boolean = false
    fun lastRecoveryExit(): String = ""
    /** The diary day every following call reads and writes; null = today. */
    fun useDate(date: LocalDate?) {}
    /** Best effort after a past-day write or read: leave the diary on today. */
    fun returnToToday() {}
    fun snapshot(meal: String): DiarySnapshot
    fun createCustom(meal: String, item: JSONObject, onContext: (String) -> Unit): String
    fun prepareExisting(meal: String, item: JSONObject, onContext: (String) -> Unit): String = throw IllegalArgumentException("Existing food unsupported")
    fun prepareSaved(meal: String, item: JSONObject, onContext: (String) -> Unit): SavedMealDraft = throw IllegalArgumentException("Saved meal unsupported")
    fun saveSaved(draft: SavedMealDraft, meal: String, stamp: String) { throw IllegalArgumentException("Saved meal unsupported") }
    fun saveSaved(draft: SavedMealDraft, meal: String, stamp: String, beforeDiarySave: () -> Unit) {
        beforeDiarySave(); saveSaved(draft, meal, stamp)
    }
    fun cancelExistingDraft() {}
    fun diaryName(): String? = null
    fun finishPreparedCustom(item: JSONObject): String = throw IllegalArgumentException("No prepared custom form")
    fun finishCustomPortion(item: JSONObject): String = throw IllegalArgumentException("No prepared custom portion")
    fun commitStarted(): Boolean = true
    fun cancelCustomDraft() {}
    fun screenStamp(): String
    fun searchContext(): String
    fun save(expectedPreview: String, expectedStamp: String, expectedContext: String)
    fun save(preview: String, stamp: String, context: String, beforeDiarySave: () -> Unit) {
        beforeDiarySave(); save(preview, stamp, context)
    }
    fun deleteEntry(replace: JSONObject, verified: DiarySnapshot, store: StateStore, capture: (JSONObject, String) -> Unit): Boolean = false
    fun failureEvidence(): JSONObject? = null
    /** Up to 60 visible view resource ids of the current screen (ids only, no text), for diagnosing a failed scan or verification. */
    fun fingerprint(): List<String> = emptyList()
}

/** The owner authorizes exact custom foods; a catalog substitute is never used. */
class CustomMealEngine(private val store: StateStore, private val ui: CustomMealScreen,
    private val cleanupPrewrite: Boolean = true,
    private val progress: (String) -> Unit = {},
    private val evidence: (JSONObject, Exception) -> Unit = { _, _ -> },
    private val pause: () -> Unit = { Thread.sleep(700) }) {
    private fun beforeSnapshot(meal: String): DiarySnapshot {
        var failure: Exception? = null
        for (attempt in 0 until 3) {
            if (attempt > 0) pause()
            try { return ui.snapshot(meal) } catch (error: Exception) {
                // The wanted day did not open: stop before the write journal; log() captures this very screen.
                if (error is InterruptedException || error is DiaryDateFailure) throw error
                capture(error)
                failure = error
                if (error is DiaryReadFailure) break
            }
        }
        throw IllegalArgumentException("Не удалось прочитать дневник перед записью.", failure)
    }
    fun reconcile(): JSONObject {
        val journal = JSONObject(store.get("write_intent"))
        require(journal.getString("mode") == "custom" && journal.has("preview")) { "Нет результата сохранения для сверки." }
        val before = DiarySnapshot.parse(journal.getJSONObject("before"))
        require(before.complete && MealDates.allowed(before.date))
        return onDate(before.date) { reconcileOn(journal, before) }
    }
    /** Runs [block] with the screen on the day [value]; a past day that was opened is left on today again. */
    private fun <T> onDate(value: String, used: () -> Boolean = { true }, block: () -> T): T {
        val date = MealDates.parse(value)
        ui.useDate(date)
        try { return block() } finally {
            if (date != null && date != LocalDate.now() && cleanupPrewrite && used() && !Thread.currentThread().isInterrupted)
                try { ui.returnToToday() } catch (_: Exception) { }
            ui.useDate(null)
        }
    }
    private fun reconcileOn(journal: JSONObject, before: DiarySnapshot): JSONObject {
        val preview = journal.getString("preview")
        var verified = false
        var observed: DiarySnapshot? = null
        for (attempt in 0 until 3) {
            if (attempt > 0) pause()
            val after = try { ui.snapshot(before.meal) } catch (_: IllegalArgumentException) { null }
            if (after != null) observed = after
            if (after != null && if (journal.has("saved_recipe")) SavedMealDraft.parse(journal.getJSONObject("saved_recipe")).verified(before, after)
                else DiaryVerification.addedExactly(before, after, preview, journal.optString("diary_name").takeIf { it.isNotBlank() })) { verified = true; break }
        }
        if (!verified) throw DiaryVerificationFailure(before, observed, preview).also { capture(it) }
        val item = journal.getJSONObject("item")
        store.put("write_intent", "")
        val receipts = org.json.JSONArray().put(JSONObject().put("preview", preview).put("source", item.optString("source", "user")))
        store.put("custom_receipts", receipts.toString())
        return JSONObject().put("status", "complete").put("receipts", receipts)
    }
    fun finishInspectedForm(portionOnly: Boolean = false): JSONObject {
        val journal = JSONObject(store.get("write_intent"))
        require(journal.getString("mode") == "custom" && !journal.has("preview")) { "Повтор сохранения запрещён." }
        val before = DiarySnapshot.parse(journal.getJSONObject("before"))
        require(before.complete && MealDates.allowed(before.date))
        return onDate(before.date) { finishOn(journal, before, portionOnly) }
    }
    private fun finishOn(journal: JSONObject, before: DiarySnapshot, portionOnly: Boolean): JSONObject {
        val item = journal.getJSONObject("item")
        val preview = if (portionOnly) ui.finishCustomPortion(item) else ui.finishPreparedCustom(item)
        MealNutrition.mismatch(item, preview)?.let { throw NutritionMismatch(it) }
        store.put("write_intent", journal.put("preview", preview).toString())
        ui.save(preview, ui.screenStamp(), journal.getString("context"), ::markDiarySave)
        var verified = false
        var observed: DiarySnapshot? = null
        for (attempt in 0 until 3) {
            if (attempt > 0) pause()
            val after = try { ui.snapshot(before.meal) } catch (_: IllegalArgumentException) { null }
            if (after != null) observed = after
            if (after != null && DiaryVerification.addedExactly(before, after, preview)) { verified = true; break }
        }
        if (!verified) throw DiaryVerificationFailure(before, observed, preview).also { capture(it) }
        store.put("write_intent", "")
        val receipts = org.json.JSONArray().put(JSONObject().put("preview", preview).put("source", item.optString("source", "user")))
        store.put("custom_receipts", receipts.toString())
        return JSONObject().put("status", "complete").put("receipts", receipts)
    }
    private fun capture(error: Exception) {
        try {
            val screen = (try { ui.failureEvidence() } catch (_: Exception) { null }) ?: if (error is DiaryVerificationFailure)
                AgentLook.screen(1, 1, emptySequence()).put("truncated", true) else null
            screen?.let { evidence(it, error) }
        } catch (_: Exception) { }
    }
    fun log(plan: JSONObject): JSONObject {
        var used = false
        if (plan.optBoolean("_delete_readback")) {
            val result = JSONObject().put("status", "complete").put("receipts", plan.getJSONArray("_receipts"))
                .put("notes", plan.optString("notes")).put("replace_deleted", false)
            val replacement = plan.optJSONObject("replace") ?: return result
            if (store.get("delete_intent") != replacement.getString("job") || store.get("delete_owner") != plan.optString("_execution_id")) return result
            val deleted = try {
                onDate(plan.getString("date")) {
                    ui.deleteEntry(replacement, DiarySnapshot.parse(JSONObject(store.get("delete_before"))), store) { tree, stage ->
                        try { evidence(tree, EntryDeletionEvidence(stage)) } catch (_: Exception) { }
                    }
                }
            } catch (_: Exception) { false }
            return result.put("replace_deleted", deleted).put("notes", MealReplacement.notice(replacement, deleted) + "\n" + plan.optString("notes"))
        }
        return onDate(plan.optString("date"), { used }) { logOrExplain(plan) { used = true } }
    }
    private fun logOrExplain(plan: JSONObject, onScreen: () -> Unit): JSONObject = try { logItems(plan, onScreen) } catch (error: Exception) {
        capture(error)
        val raw = store.get("write_intent")
        if (raw.isNotBlank() && !JSONObject(raw).optBoolean("diary_save_pressed")) {
            val journal = JSONObject(raw)
            store.put("write_intent", "")
            if (cleanupPrewrite) {
                val catalog = journal.optJSONObject("item")?.optString("source") in setOf("existing", "saved")
                try { if (catalog) ui.cancelExistingDraft() else ui.cancelCustomDraft() }
                catch (cleanup: Exception) {
                    error.addSuppressed(cleanup)
                    // A created product's form refuses "cancel", but left open it blocks every later attempt: go back to the diary.
                    if (!catalog) try { ui.cancelExistingDraft() } catch (second: Exception) { error.addSuppressed(second) }
                }
            }
            if (error !is NutritionMismatch && error !is InterruptedException) {
                val earlier = store.get("custom_receipts").let { it.isNotBlank() && it != "[]" } || store.get("custom_unverified").isNotBlank()
                val nothing = if (earlier) "эта позиция не записана." else "ничего не записано."
                val reason = if (error is ScreenTimeout) "FatSecret не открылся вовремя, $nothing"
                    else (error.message ?: "Сбой экрана FatSecret.").trimEnd() + " " + nothing.replaceFirstChar { it.uppercase() }
                throw PreCommitFailure(reason.take(700), if (journal.has("preview")) "before_commit" else "open_screen", error)
            }
        }
        throw error
    }
    private fun saveProgress(plan: JSONObject, remaining: List<JSONObject>, receipts: org.json.JSONArray, unverified: List<String>, nextIndex: Int = 0) {
        store.put("custom_progress_" + plan.optString("_execution_id"), JSONObject()
            .put("attempt", plan.optInt("_attempt")).put("next_index", nextIndex).put("remaining", org.json.JSONArray(remaining)).put("receipts", receipts).put("unverified", org.json.JSONArray(unverified)).toString())
    }
    private fun markDiarySave() {
        store.put("write_intent", JSONObject(store.get("write_intent")).put("diary_save_pressed", true).toString())
    }
    private fun logItems(plan: JSONObject, onScreen: () -> Unit): JSONObject {
        Meals.validate(plan)
        val date = plan.getString("date")
        require(MealDates.allowed(date)) { MealDates.REFUSAL }
        if (date != LocalDate.now().toString() && plan.objects("items").any { it.optString("source") in setOf("existing", "saved") })
            throw TodayOnlyRefusal("Еду из карточек FatSecret и сохранённые блюда пока записываю только за сегодня.")
        val req = Telemetry.requestHash(plan.optString("_execution_id"))
        val notes = mutableListOf<String>()
        val execution = plan.optString("_execution_id")
        if (execution.isNotBlank() && store.get("delete_owner") != execution) {
            store.put("delete_intent", "")
            store.put("delete_before", "")
            store.put("delete_owner", execution)
        }
        StaleWrite.clear(store)?.let { notes.add(it) }
        plan.objects("items").forEach {
            if (it.optString("source") in setOf("existing", "saved")) require(!it.has("nutrition") && !it.has("barcode"))
            else { require(it.has("nutrition")) { "Для своей еды нужны КБЖУ." }; MealNutrition.validate(it) }
        }
        val items = if (plan.optBoolean("_resume")) plan.objects("items") else WholeMeal.items(plan)
        val receipts = plan.optJSONArray("_receipts") ?: org.json.JSONArray()
        val unverified = plan.optJSONArray("_unverified")?.let { a -> (0 until a.length()).map { a.getString(it) }.toMutableList() } ?: mutableListOf()
        store.put("custom_receipts", receipts.toString())
        store.put("custom_unverified", if (unverified.isEmpty()) "" else "1")
        store.put("custom_remaining", org.json.JSONArray(items).toString())
        saveProgress(plan, items, receipts, unverified)
        var verifiedDiary: DiarySnapshot? = null
        var replacementDistinct = false
        for ((index, item) in items.withIndex()) {
            val recovery = PreSaveRecovery { goal, error ->
                var ok = false
                try {
                    // Recovery changes the screen, and the developer needs the first surprise.
                    if (ui.canRecover()) capture(IllegalStateException(error.ifBlank { "pre-save screen failure" }))
                    ok = ui.recover(goal, error)
                    // Advice may have used most of the lease; the retry, Save and readback need a full one.
                    if (ok) ui.renewExecutionScreen()
                    ok
                } finally {
                    Telemetry.log("stage", req, ok, flags = mapOf("stage" to "recover", "exit" to ui.lastRecoveryExit()))
                }
            }
            onScreen()
            ui.renewExecutionScreen()
            progress("ИИ разобрал запрос. Открываю FatSecret и читаю дневник перед записью.")
            // An unreadable diary does not stop the write (a duplicate is cheap); it only makes verification impossible.
            val before = try { recovery.run("Открыть дневник за $date и прочитать приём пищи ${plan.getString("meal")}") {
                Telemetry.stage(req, "before_snapshot") { beforeSnapshot(plan.getString("meal")) }
            } }
                catch (error: IllegalArgumentException) { if (error is DiaryDateFailure) throw error else null }
                ?: DiarySnapshot(date, plan.getString("meal"), emptyList(), false)
            if (!before.complete) {
                val note = "Дневник перед записью прочитан не полностью, поэтому записанное нельзя сверить автоматически."
                if (note !in notes) notes.add(note)
            }
            store.put("write_intent", JSONObject().put("mode", "custom").put("execution_id", plan.optString("_execution_id")).put("attempt", plan.optInt("_attempt")).put("card_index", index).put("item", item).put("before", before.json()).toString())
            val saved = item.optString("source") == "saved"
            val existing = item.optString("source") in setOf("existing", "saved")
            progress(if (existing) "Ищу указанную существующую еду в FatSecret." else "Дневник прочитан. Вношу свою еду и КБЖУ в FatSecret.")
            val onContext: (String) -> Unit = { context ->
                store.put("write_intent", JSONObject(store.get("write_intent")).put("context", context).toString())
            }
            var savedDraft: SavedMealDraft? = null
            val preview = recovery.run("Подготовить еду в FatSecret за $date, ${plan.getString("meal")}, до сохранения в дневник",
                // Once the custom product was created, a retry would create it again.
                repeatable = { !ui.commitStarted() }) {
                Telemetry.stage(req, if (saved) "prepare_saved" else if (existing) "prepare_existing" else "create_custom") {
                    if (saved) ui.prepareSaved(plan.getString("meal"), item, onContext).also { savedDraft = it }.preview()
                    else if (existing) ui.prepareExisting(plan.getString("meal"), item, onContext)
                    else ui.createCustom(plan.getString("meal"), item, onContext)
                }
            }
            if (!existing) MealNutrition.mismatch(item, preview)?.let { throw NutritionMismatch(it) }
            val diaryName = if (existing) ui.diaryName() else null
            val intent = JSONObject(store.get("write_intent")).put("preview", preview)
            if (diaryName != null) intent.put("diary_name", diaryName)
            savedDraft?.let { intent.put("saved_recipe", it.json()) }
            store.put("write_intent", intent.toString())
            Telemetry.stage(req, "save") {
                if (saved) ui.saveSaved(requireNotNull(savedDraft), plan.getString("meal"), ui.screenStamp(), ::markDiarySave)
                else ui.save(preview, ui.screenStamp(), JSONObject(store.get("write_intent")).getString("context"), ::markDiarySave)
            }
            progress("Сохранение отправлено. Проверяю запись в дневнике; повторно сохранять не буду.")
            var verified = false
            var observed: DiarySnapshot? = null
            for (attempt in 0 until 3) {
                if (attempt > 0) pause()
                val after = try { ui.snapshot(plan.getString("meal")) } catch (error: Exception) { if (error is InterruptedException) throw error; capture(error); null }
                if (after != null) observed = after
                if (after != null && (savedDraft?.verified(before, after) ?: DiaryVerification.addedExactly(before, after, preview, diaryName))) { verified = true; break }
            }
            Telemetry.log("stage", req, verified, flags = mapOf("stage" to "verify", "diary_complete" to before.complete))
            if (!verified) Telemetry.log("verify_failed", req, false, ids = ui.fingerprint())
            if (verified) {
                verifiedDiary = observed
                replacementDistinct = plan.optJSONObject("replace")?.let { replacement ->
                    DiaryVerification.added(before, requireNotNull(observed))?.singleOrNull()?.let { !EntryDeletion.matches(it, replacement) }
                } == true
                receipts.put(JSONObject().put("preview", preview).put("source", item.optString("source", "user")))
                store.put("custom_receipts", receipts.toString())
                store.put("last_result", preview)
            } else {
                // Save was pressed exactly once. Unreadable or unmatched diary = uncertain, never a failure and never a lock.
                val failure = DiaryVerificationFailure(before, observed, preview)
                capture(failure)
                unverified.add(requireNotNull(failure.message))
                store.put("custom_unverified", "1") // a later pre-commit failure must not look like "nothing was written"
                store.put("last_result", "Возможно записано (дневник не сверен): " + preview.substringBefore('\n'))
            }
            saveProgress(plan, items.drop(index + 1), receipts, unverified, index + 1)
            store.put("custom_remaining", org.json.JSONArray(items.drop(index + 1)).toString())
            store.put("write_intent", "")
        }
        if (unverified.isNotEmpty()) return JSONObject().put("status", "uncertain").put("receipts", receipts)
            .put("message", "Возможно записано. " + unverified.joinToString("\n") +
                notes.joinToString("") { "\n$it" })
        val replacement = plan.optJSONObject("replace")
        val deleted = if (replacement != null && replacementDistinct && verifiedDiary != null && items.size == 1) try {
            ui.deleteEntry(replacement, verifiedDiary, store) { tree, stage ->
                try { evidence(tree, EntryDeletionEvidence(stage)) } catch (_: Exception) { }
            }
        } catch (_: Exception) { false } else false
        val notice = replacement?.let { MealReplacement.notice(it, deleted) }.orEmpty()
        val allNotes = (listOf(notice.takeIf { it !in plan.optString("notes") }.orEmpty(), MealDates.pastLine(date).orEmpty(), plan.optString("notes"), WholeMeal.composition(plan)) + notes).filter { it.isNotBlank() }.joinToString("\n")
        return JSONObject().put("status", "complete").put("receipts", receipts).put("notes", allNotes).also {
            if (replacement != null) it.put("replace_deleted", deleted)
        }
    }
}

open class MealRefusal(message: String) : IllegalArgumentException(message)
/** No later attempt can write this past-day meal, so no remainder is kept. */
class TodayOnlyRefusal(message: String) : MealRefusal(message)
class NutritionMismatch(message: String) : MealRefusal(message)
