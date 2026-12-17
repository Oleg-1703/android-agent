package com.oleg.androidagent

import org.json.JSONObject

/**
 * A leftover write journal never blocks a new request: a duplicate entry is cheap, a blocked bot is not.
 * The same request id is still never retried (PhoneMealRunner claim); only the journal gate is gone.
 */
object StaleWrite {
    /** Clears the journal of an earlier unverified write and returns a note for the receipt of the new request. */
    fun clear(store: StateStore): String? {
        val raw = store.get("write_intent")
        if (raw.isBlank()) return null
        val preview = try {
            val journal = JSONObject(raw)
            // Only journals that carry "attempt" know the mark; an older app's journal keeps its note.
            if (journal.optString("mode") == "custom" && journal.has("attempt") && !journal.optBoolean("diary_save_pressed")) {
                store.put("write_intent", "")
                return null
            }
            journal.optString("preview").ifBlank { journal.optJSONObject("draft")?.optString("preview").orEmpty() }
        } catch (_: Exception) { "" }
        store.put("write_intent", "")
        Telemetry.log("stale_write_cleared")
        return "Предыдущая запись осталась не сверена" + (if (preview.isNotBlank()) " (${preview.substringBefore('\n').take(200)})" else "") +
            ". Это не мешает новой записи; её я не повторял. Проверь дневник FatSecret."
    }
}
