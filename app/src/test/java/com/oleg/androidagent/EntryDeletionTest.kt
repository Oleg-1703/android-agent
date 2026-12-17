package com.oleg.androidagent

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EntryDeletionTest {
    private class Store : StateStore {
        val data = mutableMapOf<String, String>()
        override fun get(key: String) = data[key].orEmpty()
        override fun put(key: String, value: String) { data[key] = value }
    }
    private val store = Store()
    private val replace = JSONObject("""{"name":"Old","grams":"83","kcal":"115","meal":"breakfast","date":"2026-12-02","job":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}""")
    private val old = DiaryEntry("Old", "83 g", "115")
    private val fresh = DiaryEntry("New", "90 g", "130")
    private val other = DiaryEntry("Other", "100 g", "150")
    private val before = DiarySnapshot("2026-12-02", "breakfast", listOf(old, fresh, other), true)
    private inner class Screen : EntryDeletion.Screen {
        var current = before
        var detail = Triple<String?, String?, String?>("Old", "83", "115 (5%)")
        var taps = 0
        var opens = 0
        var backs = 0
        var confirmTaps = 0
        var dialogKnown = true
        var removeOther = false
        var crash = false
        override fun snapshot() = current
        override fun open(): Boolean { opens++; return true }
        override fun details() = detail
        override fun delete() {
            assertEquals(replace.getString("job"), store.get("delete_intent"))
            assertEquals(before, DiarySnapshot.parse(JSONObject(store.get("delete_before"))))
            taps++
            if (crash) throw IllegalStateException("process died")
        }
        override fun confirm(capture: (String) -> Unit): Boolean {
            capture("delete_dialog")
            if (!dialogKnown) return false
            confirmTaps++
            current = before.copy(entries = if (removeOther) listOf(fresh) else listOf(fresh, other))
            return true
        }
        override fun back() { backs++ }
    }
    @Test fun journalPrecedesDeleteAndExactReadbackConfirms() {
        val ui = Screen()
        val stages = mutableListOf<String>()
        assertTrue(EntryDeletion.run(store, replace, before, ui, stages::add))
        assertEquals(1, ui.taps)
        assertEquals(listOf("delete_dialog"), stages)
        assertEquals(replace.getString("job"), store.get("delete_intent"))
    }
    @Test fun restartReadsOnlyAndNeverTapsEvenWhenOldRemains() {
        val ui = Screen().also { it.crash = true }
        assertFalse(EntryDeletion.run(store, replace, before, ui) {})
        val restarted = Screen()
        assertFalse(EntryDeletion.run(store, replace, before, restarted) {})
        restarted.current = before.copy(entries = listOf(fresh, other))
        assertTrue(EntryDeletion.run(store, replace, before, restarted) {})
        assertEquals(0, restarted.opens)
        assertEquals(0, restarted.taps)
        assertEquals(0, restarted.confirmTaps)
        store.put("write_intent", "{}")
        StaleWrite.clear(store)
        assertEquals(replace.getString("job"), store.get("delete_intent"))
    }
    @Test fun mismatchedDetailsNeverTapAndReturnBack() {
        for (details in listOf(Triple("Wrong", "83", "115"), Triple("Old", "84", "115"),
                Triple("Old", "83", "117"), Triple("Old", "1", "115"))) {
            val ui = Screen().also { it.detail = details }
            assertFalse(EntryDeletion.run(store, replace, before, ui) {})
            assertEquals(0, ui.taps)
            assertEquals(1, ui.backs)
            assertEquals("", store.get("delete_intent"))
        }
    }
    @Test fun incompleteChangedDuplicateOrMissingNewCardDoesNotOpen() {
        for (snapshot in listOf(before.copy(complete = false), before.copy(entries = listOf(old, other)),
                before.copy(entries = before.entries + old), before.copy(entries = before.entries + fresh))) {
            val ui = Screen().also { it.current = snapshot }
            assertFalse(EntryDeletion.run(store, replace, before, ui) {})
            assertEquals(0, ui.opens)
            assertEquals(0, ui.taps)
        }
    }
    @Test fun unknownDialogCapturedWithoutConfirmAndNoSecondAttempt() {
        val ui = Screen().also { it.dialogKnown = false }
        val stages = mutableListOf<String>()
        assertFalse(EntryDeletion.run(store, replace, before, ui, stages::add))
        assertEquals(0, ui.confirmTaps)
        assertEquals(listOf("delete_dialog"), stages)
        assertFalse(EntryDeletion.run(store, replace, before, ui) {})
        assertEquals(1, ui.taps)
    }
    @Test fun extraMissingOrChangedRowMakesReadbackUnconfirmed() {
        val ui = Screen().also { it.removeOther = true }
        val stages = mutableListOf<String>()
        assertFalse(EntryDeletion.run(store, replace, before, ui, stages::add))
        assertTrue(stages.contains("delete_readback"))
        assertFalse(EntryDeletion.removed(before, before.copy(entries = listOf(fresh, other.copy(name = "Changed"))), replace))
        assertFalse(EntryDeletion.removed(before, before.copy(entries = listOf(fresh, other), complete = false), replace))
    }
    @Test fun confirmationsRequireExactIdOrExactButtonTextInsideDialog() {
        assertTrue(EntryDeletion.confirmAllowed("com.fatsecret.android:id/dialog_delete_button", "", "Button", false, true, true, true))
        for (text in listOf("Удалить", "УДАЛИТЬ", "Да", "ОК", "да"))
            assertTrue(EntryDeletion.confirmAllowed("android:id/button1", text, "android.widget.Button", true, true, true, true))
        for (text in listOf("Сохранить", "Удалить всё", " Да", "Unknown"))
            assertFalse(EntryDeletion.confirmAllowed("android:id/button1", text, "Button", true, true, true, true))
        assertFalse(EntryDeletion.confirmAllowed("android:id/button1", "Удалить", "Button", false, true, true, true))
        assertFalse(EntryDeletion.confirmAllowed("com.fatsecret.android:id/dialog_delete_button", "Удалить", "Button", true, true, false, true))
    }
}
