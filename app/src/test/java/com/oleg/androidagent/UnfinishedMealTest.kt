package com.oleg.androidagent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class UnfinishedMealTest {
    private class Store : StateStore {
        val data = mutableMapOf<String, String>()
        override fun get(key: String) = data[key].orEmpty()
        override fun put(key: String, value: String) { data[key] = value }
    }
    private class Crash : Error("process died")
    private val store = Store()
    private val id = "d".repeat(64)
    private var claims = 0
    private var reports = 0
    private val remote = object : PhoneMealRunner.Remote {
        override fun claim(id: String): JSONObject { claims++; return JSONObject().put("status", "claimed") }
        override fun report(id: String, result: JSONObject): JSONObject { reports++; return JSONObject().put("status", "accepted") }
    }
    private fun plan() = Meals.parse("/meal ${LocalDate.now()} lunch Fixture=100").also {
        it.objects("items").forEach { item -> item.put("source", "user").put("nutrition", JSONObject()
            .put("basis_grams", "100").put("calories", "100").put("protein", "10").put("fat", "0").put("carbs", "15")) }
    }
    private fun prepared() = JSONObject().put("status", "prepared").put("target", "phone").put("plan", plan())
    private fun complete() = JSONObject().put("status", "complete").put("receipts", JSONArray().put(JSONObject().put("preview", "Fixture")))
    private fun runner(version: Int = 29, execute: (JSONObject) -> JSONObject) = PhoneMealRunner(store, remote, version = version, execute = execute)

    @Test fun screenFailureRetriesOnlyOnceThenKeepsPlanForButtonWithoutNewClaim() {
        var calls = 0
        val runner = runner { calls++; throw ScreenTimeout("screen") }
        val result = runner.run(id, prepared())
        assertEquals(2, calls)
        assertTrue(result.getBoolean("phone_pending"))
        assertFalse(result.getString("message").contains("Проверь дневник"))
        assertNull(runner.resume())
        assertEquals(2, calls)
        assertEquals("complete", runner { calls++; complete() }.resume(true)!!.getString("status"))
        assertEquals(3, calls); assertEquals(1, claims)
    }
    @Test fun changedVersionResumesOnceAndSameVersionNeverAutomaticallyResumes() {
        var calls = 0
        runner(28) { calls++; throw NutritionMismatch("nutrition mismatch") }.run(id, prepared())
        assertEquals(1, calls)
        assertNull(runner(28) { error("same version") }.resume())
        val updated = runner(29) { calls++; throw NutritionMismatch("still mismatching") }
        assertTrue(updated.shouldResume())
        assertNotNull(updated.resume())
        assertNull(updated.resume())
        assertEquals(2, calls); assertEquals(1, claims)
    }
    @Test fun crashBeforeMarkResumesButBetweenMarkAndClickAndAfterClickNeverResume() {
        for (phase in 0..2) {
            store.data.clear(); claims = 0
            var clicks = 0
            val crashing = runner(28) {
                val journal = JSONObject().put("execution_id", id).put("mode", "custom")
                store.put("write_intent", journal.toString())
                if (phase == 0) throw Crash()
                store.put("write_intent", journal.put("diary_save_pressed", true).toString())
                if (phase == 1) throw Crash()
                clicks++
                throw Crash()
            }
            try { crashing.run(id, prepared()); fail() } catch (_: Crash) { }
            var resumed = 0
            val result = runner(29) { resumed++; complete() }.resume()!!
            assertEquals(if (phase == 0) "complete" else "uncertain", result.getString("status"))
            assertEquals(if (phase == 0) 1 else 0, resumed)
            assertEquals(if (phase == 2) 1 else 0, clicks)
            assertEquals(1, claims)
        }
    }
    @Test fun multiCardRemainderDoesNotReplayVerifiedCards() {
        val request = prepared()
        request.getJSONObject("plan").getJSONArray("items").put(JSONObject(plan().objects("items").single().toString()).put("query", "Second").put("separate", true))
        request.getJSONObject("plan").objects("items").first().put("separate", true)
        val receipt = JSONObject().put("preview", "Fixture: 100 g")
        runner {
            store.put("custom_receipts", JSONArray().put(receipt).toString())
            store.put("custom_remaining", JSONArray().put(it.objects("items")[1]).toString())
            throw NutritionMismatch("second failed")
        }.run(id, request)
        val result = runner {
            assertEquals(listOf("Second"), it.objects("items").map { item -> item.getString("query") })
            assertEquals(1, it.getJSONArray("_receipts").length())
            JSONObject().put("status", "complete").put("receipts", JSONArray().put(receipt).put(JSONObject().put("preview", "Second")))
        }.resume(true)!!
        assertEquals(2, result.getJSONArray("receipts").length())
        assertEquals(1, claims)
    }
    private fun daysAgo(days: Long) = LocalDate.now().minusDays(days).toString()
    private fun expiredDate() = daysAgo(MealDates.DAYS_BACK + 1)
    private fun preparedFor(date: String) = prepared().also { it.getJSONObject("plan").put("date", date) }
    @Test fun aPastDayRemainderKeepsItsDateThroughTheWholeWindow() {
        for (days in listOf(1L, MealDates.DAYS_BACK)) {
            store.data.clear()
            val first = runner { throw NutritionMismatch("mismatch") }.run(id, preparedFor(daysAgo(days)))
            assertTrue(first.getBoolean("phone_pending"))
            assertTrue(first.getString("message").startsWith("Дата: "))
            var written = ""
            assertEquals("complete", runner { written = it.getString("date"); complete() }.resume(true)!!.getString("status"))
            assertEquals(daysAgo(days), written)
        }
    }
    @Test fun anUpdateNeverAutomaticallyResumesAPastDayRemainder() {
        for (days in listOf(1L, MealDates.DAYS_BACK)) {
            store.data.clear(); claims = 0
            runner(30) { throw NutritionMismatch("mismatch") }.run(id, preparedFor(daysAgo(days)))
            store.put("finish_msg", "42")
            val kept = store.get("unfinished_meal_")
            val updated = runner(31) { error("An update must not execute a past-day remainder") }
            assertFalse(updated.shouldResume())
            assertNull(updated.resume())
            assertEquals(kept, store.get("unfinished_meal_"))
            assertEquals("42", store.get("finish_msg"))
            assertEquals("complete", runner(31) { request ->
                assertEquals(daysAgo(days), request.getString("date"))
                complete()
            }.resume(true)!!.getString("status"))
            assertEquals(1, claims)
        }
    }
    @Test fun aRequestedPastDayRemainderResumesAfterUnlockWithoutAnotherClaim() {
        runner(30) { throw NutritionMismatch("mismatch") }.run(id, preparedFor(daysAgo(1)))
        runner(30) { error("Request only") }.requestResume()
        val updated = runner(31) { request ->
            assertEquals(daysAgo(1), request.getString("date"))
            complete()
        }
        assertTrue(updated.shouldResume())
        assertEquals("complete", updated.resume()!!.getString("status"))
        assertFalse(updated.shouldResume())
        assertEquals(1, claims)
    }
    @Test fun aPlanOutsideTheWindowNeverExecutes() {
        for (date in listOf(expiredDate(), daysAgo(-1))) {
            store.data.clear()
            assertEquals("failed", runner { error("never executes") }.run(id, preparedFor(date)).getString("status"))
            assertNull(runner { complete() }.pending())
        }
    }
    @Test fun anUnopenedDayIsRetriedOnceAndKept() {
        var calls = 0
        val result = runner { calls++; throw DiaryDateFailure(LocalDate.now().minusDays(1)) }.run(id, preparedFor(daysAgo(1)))
        assertEquals(2, calls)
        assertEquals("failed", result.getString("status")); assertEquals("before_commit", result.getString("stage"))
        assertTrue(result.getBoolean("phone_pending"))
        assertTrue(result.getString("message").contains("Не удалось открыть в FatSecret дневник за нужную дату (вчера, "))
    }
    @Test fun aTodayOnlyRefusalKeepsNoRemainder() {
        var calls = 0
        val result = runner { calls++; throw TodayOnlyRefusal("только за сегодня") }.run(id, preparedFor(daysAgo(1)))
        assertEquals(1, calls); assertEquals("failed", result.getString("status"))
        assertFalse(result.optBoolean("phone_pending"))
        assertNull(runner { complete() }.pending())
    }
    @Test fun cancelAndNewerRequestReplaceTheOnlyPendingMealAndExpiredPlanIsDropped() {
        val runner = runner { throw NutritionMismatch("mismatch") }
        runner.run(id, prepared()); runner.dropPending(); assertNull(runner.pending())
        runner.run("e".repeat(64), prepared())
        assertEquals("e".repeat(64), runner.pending()!!.getString("id"))
        runner.pending()!!.also { it.getJSONObject("plan").put("date", expiredDate()); store.put("unfinished_meal_", it.toString()) }
        assertNull(runner.pending()); assertNull(runner.resume(true))
    }
    @Test fun actualEngineMarksAfterChecksAndCapturesFailureBeforeCleanup() {
        for (phase in 0..2) {
            store.data.clear()
            var clicks = 0
            val events = mutableListOf<String>()
            val screen = object : CustomMealScreen {
                override fun snapshot(meal: String) = DiarySnapshot(LocalDate.now().toString(), meal, emptyList(), true)
                override fun createCustom(meal: String, item: JSONObject, onContext: (String) -> Unit): String {
                    onContext("context")
                    return "Fixture: 100 g\n100 ккал; Б 10, Ж 0, У 15"
                }
                override fun screenStamp() = "stamp"
                override fun searchContext() = "context"
                override fun save(expectedPreview: String, expectedStamp: String, expectedContext: String) = error("Use guarded save")
                override fun save(preview: String, stamp: String, context: String, beforeDiarySave: () -> Unit) {
                    assertFalse(JSONObject(store.get("write_intent")).optBoolean("diary_save_pressed"))
                    if (phase == 0) throw ScreenTimeout("checks failed")
                    beforeDiarySave()
                    assertTrue(JSONObject(store.get("write_intent")).getBoolean("diary_save_pressed"))
                    if (phase == 2) clicks++
                    throw ScreenTimeout("save failed")
                }
                override fun failureEvidence(): JSONObject { events.add("capture"); return JSONObject() }
                override fun cancelCustomDraft() { events.add("cleanup") }
            }
            val engine = CustomMealEngine(store, screen, pause = {}, evidence = { _, _ -> events.add("evidence") })
            try { engine.log(plan()); fail() } catch (_: IllegalArgumentException) { }
            assertEquals(listOf("capture", "evidence") + if (phase == 0) listOf("cleanup") else emptyList<String>(), events)
            assertEquals(phase != 0, store.get("write_intent").isNotBlank())
            assertEquals(if (phase == 2) 1 else 0, clicks)
        }
    }
    @Test fun upgradeRunsOneAttemptEvenForScreenFailure() {
        var calls = 0
        runner(28) { throw NutritionMismatch("nutrition") }.run(id, prepared())
        val upgraded = runner(29) { calls++; throw ScreenTimeout("screen") }
        assertTrue(upgraded.resume()!!.optBoolean("phone_pending"))
        assertNull(upgraded.resume())
        assertEquals(1, calls)
    }
    @Test fun savedMealUsesTheSameDurableDiaryBoundary() {
        var clicks = 0
        val screen = object : CustomMealScreen {
            override fun snapshot(meal: String) = DiarySnapshot(LocalDate.now().toString(), meal, emptyList(), true)
            override fun createCustom(meal: String, item: JSONObject, onContext: (String) -> Unit): String = error("No custom food")
            override fun prepareSaved(meal: String, item: JSONObject, onContext: (String) -> Unit): SavedMealDraft {
                onContext("context")
                return SavedMealDraft("Fixture", listOf(SavedIngredient("Ingredient", "100")), "100", "10", "0", "15")
            }
            override fun saveSaved(draft: SavedMealDraft, meal: String, stamp: String, beforeDiarySave: () -> Unit) {
                assertFalse(JSONObject(store.get("write_intent")).optBoolean("diary_save_pressed"))
                beforeDiarySave()
                assertTrue(JSONObject(store.get("write_intent")).optBoolean("diary_save_pressed"))
                clicks++
                throw ScreenTimeout("after saved meal click")
            }
            override fun screenStamp() = "stamp"
            override fun searchContext() = "context"
            override fun save(expectedPreview: String, expectedStamp: String, expectedContext: String) = error("No custom save")
        }
        val p = plan().also { it.objects("items").single().put("source", "saved").remove("nutrition") }
        val result = runner { CustomMealEngine(store, screen, pause = {}).log(it) }.run(id, prepared().put("plan", p))
        assertEquals("uncertain", result.getString("status"))
        assertFalse(result.optBoolean("phone_pending"))
        assertEquals(1, clicks)
    }
    @Test fun markedCardIsExcludedAndOnlyLaterUnwrittenCardsRemain() {
        val request = prepared()
        request.getJSONObject("plan").objects("items").single().put("separate", true)
        request.getJSONObject("plan").getJSONArray("items").put(JSONObject(plan().objects("items").single().toString()).put("query", "Later").put("separate", true))
        var calls = 0
        val result = runner {
            calls++
            store.put("write_intent", JSONObject().put("execution_id", id).put("item", it.objects("items").first()).put("diary_save_pressed", true).toString())
            throw ScreenTimeout("after click")
        }.run(id, request)
        assertEquals("uncertain", result.getString("status")); assertEquals(1, calls)
        assertTrue(result.optBoolean("phone_pending"))
        runner {
            assertEquals(listOf("Later"), it.objects("items").map { item -> item.getString("query") })
            assertEquals(1, it.getJSONArray("_unverified").length())
            complete()
        }.resume(true)
        assertEquals(1, claims)
    }
    @Test fun explicitRefusalDoesNotReceiveAnImmediateRetry() {
        var calls = 0
        runner { calls++; throw PreCommitFailure("refused", "open_screen", MealRefusal("ambiguous")) }.run(id, prepared())
        assertEquals(1, calls)
    }
    @Test fun oneFinishTapCanWaitForUnlockAndRunsOnlyOnce() {
        runner { throw NutritionMismatch("mismatch") }.run(id, prepared())
        var calls = 0
        val active = runner { calls++; complete() }
        active.requestResume()
        assertTrue(active.shouldResume())
        assertEquals("complete", active.resume()!!.getString("status"))
        assertFalse(active.shouldResume())
        assertNull(active.resume())
        assertEquals(1, calls)
    }
    @Test fun crashAfterAtomicProgressDoesNotSkipTheNextUnwrittenCard() {
        val request = prepared()
        request.getJSONObject("plan").objects("items").single().put("separate", true)
        request.getJSONObject("plan").getJSONArray("items").put(JSONObject(plan().objects("items").single().toString()).put("query", "Later").put("separate", true))
        try {
            runner(28) {
                val remaining = JSONArray().put(it.objects("items")[1])
                val receipts = JSONArray().put(JSONObject().put("preview", "first verified"))
                store.put("custom_progress_$id", JSONObject().put("attempt", 1).put("next_index", 1)
                    .put("remaining", remaining).put("receipts", receipts).put("unverified", JSONArray()).toString())
                store.put("write_intent", JSONObject().put("execution_id", id).put("attempt", 1).put("card_index", 0).put("diary_save_pressed", true).toString())
                throw Crash()
            }.run(id, request)
            fail()
        } catch (_: Crash) { }
        var resumed = 0
        runner(29) {
            resumed++
            assertEquals(listOf("Later"), it.objects("items").map { item -> item.getString("query") })
            assertEquals(1, it.getJSONArray("_receipts").length())
            complete()
        }.resume()
        assertEquals(1, resumed)
    }
    private fun cards(vararg names: String) = prepared().also { request ->
        val one = request.getJSONObject("plan").objects("items").single().put("separate", true)
        request.getJSONObject("plan").put("items", JSONArray(names.map { JSONObject(one.toString()).put("query", it) }))
    }
    @Test fun finishPressIsStoredAsAResumeRequestNotAsAMealMessage() {
        val pc = PcBrain(JSONObject(), okhttp3.OkHttpClient(), store)
        val callback = JSONObject().put("id", "c1").put("data", TelegramApi.CALLBACK_FINISH).put("from", JSONObject().put("id", 7))
            .put("message", JSONObject().put("date", 1000).put("chat", JSONObject().put("id", 7)))
        // The runner behind PcBrain keys the remainder by the pairing scope.
        pc.keepPress(TelegramCallbacks.asMessage(callback, true), 2)
        assertTrue(pc.acceptedMessages().rows().isEmpty())
        pc.keepPress(TelegramCallbacks.asMessage(callback.put("data", TelegramApi.CALLBACK_CONFIRM), true), 3)
        assertEquals(1, pc.acceptedMessages().rows().size)
    }
    @Test fun anExpiredOtherJobDoesNotDropTheRemainder() {
        runner { throw NutritionMismatch("mismatch") }.run(id, prepared())
        runner { error("cancelled jobs never execute") }.run("e".repeat(64), preparedFor(expiredDate()))
        assertEquals(id, runner { complete() }.pending()!!.getString("id"))
    }
    @Test fun aStoppingServiceDoesNotRetryAtOnce() {
        var calls = 0
        runner { calls++; throw InterruptedException() }.run(id, prepared())
        assertEquals(1, calls)
    }
    @Test fun anUnverifiedCardStaysUnverifiedInLaterAttempts() {
        runner {
            store.put("custom_unverified", "1")
            store.put("custom_progress_$id", JSONObject().put("attempt", 1).put("next_index", 1)
                .put("remaining", JSONArray().put(it.objects("items")[1])).put("receipts", JSONArray()).put("unverified", JSONArray().put("First")).toString())
            store.put("custom_remaining", JSONArray().put(it.objects("items")[1]).toString())
            throw NutritionMismatch("second")
        }.run(id, cards("First", "Second"))
        runner { assertEquals("First", it.getJSONArray("_unverified").getString(0)); complete() }.resume(true)
    }
    @Test fun aCrashAfterTheLastCardReportsItsReceipt() {
        try {
            runner(28) {
                store.put("custom_progress_$id", JSONObject().put("attempt", 1).put("next_index", 1).put("remaining", JSONArray())
                    .put("receipts", JSONArray().put(JSONObject().put("preview", "Fixture"))).put("unverified", JSONArray()).toString())
                throw Crash()
            }.run(id, prepared())
            fail()
        } catch (_: Crash) { }
        assertEquals("complete", runner(29) { error("nothing left to write") }.resume()!!.getString("status"))
        assertEquals(1, reports)
        assertNull(runner { complete() }.pending())
    }
    @Test fun anOversizedWholeMealFailsBeforeTheWriteWithoutAskingToCheckTheDiary() {
        val request = prepared()
        val one = request.getJSONObject("plan").objects("items").single().put("grams", "3000")
        request.getJSONObject("plan").getJSONArray("items").put(JSONObject(one.toString()).put("query", "Second"))
        val result = runner { error("never executes") }.run(id, request)
        assertEquals("failed", result.getString("status")); assertEquals("before_commit", result.getString("stage"))
        assertNull(runner { complete() }.pending())
    }
    @Test fun aQueuedNewerMealReportsTheReplacedRemainder() {
        val sent = mutableListOf<JSONObject>()
        val recording = object : PhoneMealRunner.Remote {
            override fun claim(id: String) = JSONObject().put("status", "claimed")
            override fun report(id: String, result: JSONObject): JSONObject { sent.add(JSONObject(result.toString())); return JSONObject().put("status", "accepted") }
        }
        PhoneMealRunner(store, recording) { throw NutritionMismatch("mismatch") }.run(id, prepared())
        sent.clear()
        PhoneMealRunner(store, recording) { complete() }.run("e".repeat(64), prepared())
        assertFalse(sent.first().getBoolean("phone_pending"))
        assertEquals(2, sent.first().getInt("attempt"))
    }
    @Test fun aRefusedCancelAfterProductCreationStillLeavesTheDraft() {
        var left = 0
        val screen = object : CustomMealScreen {
            override fun snapshot(meal: String) = DiarySnapshot(LocalDate.now().toString(), meal, emptyList(), true)
            override fun createCustom(meal: String, item: JSONObject, onContext: (String) -> Unit): String = throw ScreenTimeout("portion")
            override fun screenStamp() = "stamp"
            override fun searchContext() = "context"
            override fun save(expectedPreview: String, expectedStamp: String, expectedContext: String) = error("No save")
            override fun cancelCustomDraft() { throw IllegalArgumentException("already created") }
            override fun cancelExistingDraft() { left++ }
        }
        try { CustomMealEngine(store, screen, pause = {}).log(plan()); fail() } catch (_: PreCommitFailure) { }
        assertEquals(1, left)
    }
    @Test fun finishButtonSurvivesDraftRetirementOnlyWhileItsMealIsPending() {
        val active = runner { throw NutritionMismatch("mismatch") }
        active.run(id, prepared())
        val marker = TelegramCallbacks.markerKey(TelegramApi.CALLBACK_FINISH)
        assertEquals("finish_msg", marker)
        store.put(marker, "42")
        store.put(TelegramCallbacks.markerKey(TelegramApi.CALLBACK_CONFIRM), "99")
        store.put("confirm_msg", "")
        assertTrue(TelegramCallbacks.isCurrentDraft(42, store.get(marker)))
        assertFalse(TelegramCallbacks.isCurrentDraft(99, store.get(marker)))
        runner { complete() }.resume(true)
        assertEquals("", store.get(marker))
        active.run("e".repeat(64), prepared()); store.put(marker, "43")
        active.abandonPending()
        assertEquals("", store.get(marker))
        active.run("f".repeat(64), prepared()); store.put(marker, "44")
        active.run("a".repeat(64), prepared())
        assertEquals("", store.get(marker))
        store.put(marker, "45")
        active.pending()!!.also { it.getJSONObject("plan").put("date", expiredDate()); store.put("unfinished_meal_", it.toString()) }
        assertNull(active.pending())
        assertEquals("", store.get(marker))
    }
    @Test fun anOlderAppsJournalKeepsItsCheckNote() {
        store.put("write_intent", JSONObject().put("mode", "custom").put("execution_id", id).put("preview", "Old: 100 g").toString())
        assertNotNull(StaleWrite.clear(store))
    }
}
