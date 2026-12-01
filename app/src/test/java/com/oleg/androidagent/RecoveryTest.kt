package com.oleg.androidagent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RecoveryTest {
    private fun node(text: String = "Close", id: String = "close", flags: List<String> = listOf("clickable")) = JSONObject()
        .put("index", 0).put("text", text).put("desc", "").put("id", id).put("flags", JSONArray(flags))
        .put("bounds", JSONArray(listOf(0, 0, 100, 100)))
    private fun screen(vararg nodes: JSONObject) = JSONObject().put("package", Recovery.PACKAGE).put("nodes", JSONArray(nodes.toList()))
    private fun action(kind: String, index: Int? = null) = JSONObject().put("action", kind).also { if (index != null) it.put("index", index) }
    private fun reply(kind: String) = JSONObject().put("action", action(kind))
    @Test fun tapsUseTheAllowListAndRejectDestructiveIdsAndUnsafeOk() {
        for (label in listOf(" Close ", "CANCEL", "Сегодня", "Продукты", "Дневник", "Перейти вверх")) {
            val n = node(label)
            assertTrue(label, Recovery.tapAllowed(n, screen(n)))
        }
        for ((label, id) in listOf("Save" to "save", "Delete" to "delete", "Close" to "custom_save_button", "Cancel" to "delete_dialog_cancel",
            "Premium" to "premium", "Create food" to "create")) {
            val n = node(label, id)
            assertFalse(label, Recovery.tapAllowed(n, screen(n)))
        }
        assertFalse(Recovery.tapAllowed(node("ок"), screen(node("ок"))))
        val ok = node("ок", "button1")
        assertTrue(Recovery.tapAllowed(ok, screen(ok)))
        for (bad in listOf(node("Удалить"), node("Сохранить"), node("subscribe"), node("Premium"), node("", "delete_dialog")))
            assertFalse(Recovery.tapAllowed(ok, screen(ok, bad)))
        assertFalse(Recovery.tapAllowed(ok, screen(ok).put("truncated", true)))
        assertFalse(Recovery.tapAllowed(ok, screen(ok, node("", "icon").put("desc", "Delete"))))
        assertFalse(Recovery.tapAllowed(node("OK", "custom_entry_advanced_ok"), screen()))
        assertTrue(Recovery.tapAllowed(node("", "today_link"), screen()))
        assertTrue(Recovery.tapAllowed(node("Lunch", "food_journal_heading_row_title"), screen()))
        assertFalse(Recovery.tapAllowed(node("Закрыть всё"), screen()))
    }
    @Test fun forbiddenActionsNeverReachThePerformerAndRefusalsAreInTheNextTask() {
        val n = node()
        for (kind in listOf("type", "enter", "home", "long_press", "open_app", "unknown")) {
            var calls = 0
            val result = Recovery.run("цель".repeat(1000), "ошибка".repeat(1000), { screen(n) }, { body ->
                assertTrue(body.getString("task").length <= 2000)
                if (++calls > 1) assertTrue(body.getString("task").contains("отказано"))
                JSONObject().put("action", action(kind, 0))
            }, { fail("Forbidden $kind"); true })
            assertFalse(result)
            assertEquals(5, calls)
        }
    }
    @Test fun scrollRequiresOneScrollableNodeOrAnExplicitMatchingIndex() {
        val one = node(flags = listOf("scrollable"))
        val two = JSONObject(one.toString()).put("index", 1)
        assertNotNull(Recovery.allowed(action("scroll_down"), screen(one)))
        assertNull(Recovery.allowed(action("scroll_up"), screen(one, two)))
        assertNotNull(Recovery.allowed(action("scroll_up", 1), screen(one, two)))
        assertNull(Recovery.allowed(action("tap", 99), screen(one)))
        assertNull(Recovery.allowed(action("scroll_down", 99), screen(one)))
        assertNull(Recovery.allowed(action("back"), screen().put("package", "other")))
    }
    @Test fun freshNodeIdentityIncludesEveryFieldAndBounds() {
        val n = node()
        assertTrue(Recovery.sameNode(n, JSONObject(n.toString())))
        for (field in listOf("id", "text", "desc")) assertFalse(Recovery.sameNode(n, JSONObject(n.toString()).put(field, "changed")))
        assertFalse(Recovery.sameNode(n, JSONObject(n.toString()).put("bounds", JSONArray(listOf(1, 0, 100, 100)))))
    }
    @Test fun doneAndGiveUpAndPcFailureHaveTheirSpecifiedResults() {
        assertTrue(Recovery.run("", "", { screen() }, { reply("done") }, { fail(); false }))
        assertFalse(Recovery.run("", "", { screen() }, { reply("give_up") }, { fail(); false }))
        assertFalse(Recovery.run("", "", { screen() }, { throw java.io.IOException("offline") }, { fail(); false }))
        assertFalse(Recovery.run("", "", { screen() }, { JSONObject().put("error", "bad") }, { fail(); false }))
        assertFalse(Recovery.run("", "", { null }, { fail(); reply("done") }, { fail(); false }))
        var calls = 0
        assertFalse(Recovery.run("", "", { screen() }, { if (++calls == 1) reply("wait") else reply("give_up") }, { true }))
    }
    @Test fun stepAndTimeBudgetsStopAndReturnWhetherAnActionWasPerformed() {
        for (success in listOf(true, false)) {
            var steps = 0
            var renewals = 0
            assertEquals(success, Recovery.run("", "", { screen() }, { reply("back") }, { steps++; success }, { renewals++ }))
            assertEquals(5, steps)
            assertEquals(10, renewals)
            var now = 0L
            steps = 0
            assertEquals(success, Recovery.run("", "", { screen() }, { reply("wait") }, { steps++; now += 90_000; success }, clock = { now }))
            assertEquals(1, steps)
        }
    }
    @Test fun expiredAdviceCannotPerformAnAction() {
        var now = 0L
        assertFalse(Recovery.run("", "", { screen() }, { now = 90_001; reply("back") }, { fail(); true }, clock = { now }))
    }
    @Test fun adviceRunsOffTheCallingThreadAndInterruptionsAreNotSwallowed() {
        val caller = Thread.currentThread()
        Recovery.run("", "", { screen() }, { assertNotSame(caller, Thread.currentThread()); reply("done") }, { false })
        try { Recovery.run("", "", { throw InterruptedException() }, { reply("done") }, { false }); fail() }
        catch (_: InterruptedException) { }
    }
}
