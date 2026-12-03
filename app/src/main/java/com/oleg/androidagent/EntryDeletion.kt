package com.oleg.androidagent

import org.json.JSONObject
import java.math.BigDecimal

/** One destructive attempt, followed only by reads, including after process death. */
internal object EntryDeletion {
    fun confirmAllowed(id: String, text: String, cls: String, dialog: Boolean, visible: Boolean, clickable: Boolean, enabled: Boolean): Boolean =
        visible && clickable && enabled && (id == "com.fatsecret.android:id/dialog_delete_button" ||
            dialog && cls.endsWith("Button") && text.lowercase(java.util.Locale.ROOT) in setOf("удалить", "да", "ок"))
    interface Screen {
        fun snapshot(): DiarySnapshot
        fun open(): Boolean
        fun details(): Triple<String?, String?, String?>
        fun delete()
        /** null = diary already visible; false = unknown/ambiguous dialog. */
        fun confirm(capture: (String) -> Unit): Boolean?
        fun back()
    }

    fun matches(row: DiaryEntry, replace: JSONObject): Boolean = row.name == replace.getString("name") &&
        DiaryVerification.gramsMatch(row.portion, replace.getString("grams").toBigDecimal()) &&
        DiaryVerification.calories(row.calories)?.let { (it - replace.getString("kcal").toBigDecimal()).abs() <= BigDecimal.ONE } == true

    fun detailsMatch(details: Triple<String?, String?, String?>, replace: JSONObject): Boolean =
        details.first == replace.getString("name") &&
            details.second?.replace(',', '.')?.toBigDecimalOrNull()?.compareTo(replace.getString("grams").toBigDecimal()) == 0 &&
            details.third?.let(DiaryVerification::calories)?.let { (it - replace.getString("kcal").toBigDecimal()).abs() <= BigDecimal.ONE } == true

    fun removed(before: DiarySnapshot, after: DiarySnapshot, replace: JSONObject): Boolean {
        if (!before.complete || !after.complete || before.date != after.date || before.meal != after.meal) return false
        val old = before.entries.singleOrNull { matches(it, replace) } ?: return false
        if (after.entries.any { matches(it, replace) }) return false
        val remaining = before.entries.toMutableList().also { it.remove(old) }
        if (remaining.size != after.entries.size) return false
        for (row in after.entries) if (!remaining.remove(row)) return false
        return remaining.isEmpty()
    }

    fun run(store: StateStore, replace: JSONObject, verified: DiarySnapshot, ui: Screen, capture: (String) -> Unit): Boolean {
        val job = replace.getString("job")
        var attempted = store.get("delete_intent") == job
        var opened = false
        try {
            val before: DiarySnapshot
            if (attempted) {
                before = DiarySnapshot.parse(JSONObject(store.get("delete_before")))
            } else {
                before = ui.snapshot()
                // Exact multiset equality preserves the newly verified card and all other rows.
                if (!before.complete || !verified.complete || before.date != verified.date || before.meal != verified.meal ||
                    before.entries.groupingBy { it }.eachCount() != verified.entries.groupingBy { it }.eachCount() ||
                    before.entries.count { matches(it, replace) } != 1) return false
                if (!ui.open()) return false
                opened = true
                if (!detailsMatch(ui.details(), replace)) return false
                store.put("delete_before", before.json().toString())
                store.put("delete_intent", job)
                attempted = true
                ui.delete()
                if (ui.confirm(capture) == false) return false
            }
            ui.back()
            opened = false
            val ok = removed(before, ui.snapshot(), replace)
            if (!ok) capture("delete_readback")
            return ok
        } catch (_: Exception) {
            if (attempted) capture("delete_readback")
            return false
        } finally {
            if (opened) try { ui.back() } catch (_: Exception) { }
        }
    }
}

class EntryDeletionEvidence(val stage: String) : Exception(stage)
