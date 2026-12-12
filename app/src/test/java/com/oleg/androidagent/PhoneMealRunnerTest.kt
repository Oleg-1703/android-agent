package com.oleg.androidagent

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.time.LocalDate

class PhoneMealRunnerTest {
    private class Store : StateStore {
        val values = mutableMapOf<String, String>()
        var failWrites = false
        override fun get(key: String) = values[key].orEmpty()
        override fun put(key: String, value: String) { check(!failWrites); values[key] = value }
    }
    private val store = Store()
    private val id = "a".repeat(64)
    private var claims = 0
    private var reports = 0
    private var writes = 0
    private var lostClaim = false
    private var lostReceipt = false
    private var pcAnswer = JSONObject().put("status", "accepted")
    private val remote = object : PhoneMealRunner.Remote {
        override fun claim(id: String): JSONObject {
            assertEquals("claiming", JSONObject(store.get("phone_job_$id")).getString("state"))
            claims++
            if (lostClaim) throw IOException("Lost claim response")
            return JSONObject().put("status", if (claims == 1) "claimed" else "already_started")
        }
        override fun report(id: String, result: JSONObject): JSONObject {
            reports++
            assertEquals(result.toString(), JSONObject(store.get("phone_job_$id")).getJSONObject("result").toString())
            if (lostReceipt) throw IOException("Lost receipt response")
            return pcAnswer
        }
    }
    private fun prepared() = JSONObject().put("status", "prepared").put("target", "phone")
        .put("plan", Meals.parse("/meal ${LocalDate.now()} breakfast Fixture=100"))
    private fun saved() = JSONObject("""{"status":"complete","receipts":[{"preview":"Fixture: 100 g\n89 ккал; Б 1, Ж 0, У 20"}]}""")
    private fun runner() = PhoneMealRunner(store, remote) {
        assertEquals("executing", JSONObject(store.get("phone_job_$id")).getString("state"))
        writes++
        saved()
    }
    @Test fun claimedPhoneJobWritesOnceAcrossNewRunnerAndDuplicateDelivery() {
        assertEquals("complete", runner().run(id, prepared()).getString("status"))
        assertEquals("complete", runner().run(id, prepared()).getString("status"))
        assertEquals(1, writes); assertEquals(1, claims); assertEquals(1, reports)
    }
    @Test fun wholeMealCompositionSurvivesReceiptCachingAndReporting() {
        val runner = PhoneMealRunner(store, remote) { saved().put("notes", "Estimate\nComposition: rice, fish") }
        val request = prepared().also { it.getJSONObject("plan").put("notes", "Estimate") }
        assertEquals("Estimate\nComposition: rice, fish", runner.run(id, request).getString("notes"))
        assertEquals("Estimate\nComposition: rice, fish", runner.status(id)!!.getString("notes"))
        assertEquals(1, claims)
        assertEquals(1, reports)
    }
    @Test fun restartAfterDeletionIntentOnlyRequestsReadbackAndCachesIt() {
        val plan = prepared().getJSONObject("plan").put("_execution_id", id).put("_attempt", 1)
            .put("replace", JSONObject().put("job", "b".repeat(64)))
        store.put("unfinished_meal_", JSONObject().put("id", id).put("plan", plan).put("running", true)
            .put("attempt", 1).put("version", 29).toString())
        store.put("custom_progress_$id", JSONObject().put("attempt", 1).put("next_index", 1)
            .put("remaining", org.json.JSONArray()).put("receipts", saved().getJSONArray("receipts"))
            .put("unverified", org.json.JSONArray()).toString())
        store.put("delete_owner", id)
        store.put("delete_intent", "b".repeat(64))
        var reads = 0
        val runner = PhoneMealRunner(store, remote) {
            assertTrue(it.getBoolean("_delete_readback"))
            assertEquals(0, it.getJSONArray("items").length())
            reads++
            saved().put("replace_deleted", true).put("notes", "Старую запись удалил и сверил по дневнику: Old.")
        }
        val result = runner.resume(true)!!
        assertEquals("complete", result.getString("status"))
        assertTrue(result.getBoolean("replace_deleted"))
        assertTrue(runner.status(id)!!.getBoolean("replace_deleted"))
        assertEquals(1, reads)
        assertEquals(0, claims)
        assertEquals(1, reports)
    }
    @Test fun refusedClaimIsFinalAndNeverWrites() {
        var attempts = 0
        val refusing = object : PhoneMealRunner.Remote {
            override fun claim(id: String): JSONObject { attempts++; throw ApiFailure(409) }
            override fun report(id: String, result: JSONObject): JSONObject = error("Nothing to report")
        }
        val runner = PhoneMealRunner(store, refusing) { error("No write") }
        assertEquals("failed", runner.run(id, prepared()).getString("status"))
        assertEquals("failed", runner.run(id, prepared()).getString("status"))
        assertEquals(1, attempts)
    }
    @Test fun lostClaimRetriesSameTokenThenWritesOnce() {
        val tokens = mutableListOf<String>()
        val retryRemote = object : PhoneMealRunner.Remote {
            override fun claim(id: String): JSONObject = error("Token required")
            override fun claim(id: String, token: String): JSONObject {
                tokens.add(token)
                if (tokens.size <= 2) throw IOException()
                return JSONObject().put("status", "claimed")
            }
            override fun report(id: String, result: JSONObject) = JSONObject().put("status", "accepted")
        }
        fun fresh() = PhoneMealRunner(store, retryRemote) { writes++; saved() }
        assertTrue(fresh().run(id, prepared()).getBoolean("notify"))
        assertFalse(fresh().run(id, prepared()).getBoolean("notify"))
        assertEquals("complete", fresh().run(id, prepared()).getString("status"))
        assertEquals("complete", fresh().run(id, prepared()).getString("status"))
        assertEquals(1, writes); assertEquals(3, tokens.size); assertEquals(1, tokens.toSet().size)
    }
    @Test fun claimingCanBeCancelledEvenWhenOffline() {
        lostClaim = true
        runner().run(id, prepared())
        assertEquals("failed", runner().cancel(id, prepared()).getString("status"))
        assertEquals("failed", runner().run(id, prepared()).getString("status"))
        assertEquals(0, writes)
    }
    @Test fun expiredClaimingStopsWithoutWritingOrRetryingForever() {
        lostClaim = true
        val old = prepared().also { it.getJSONObject("plan").put("date", LocalDate.now().minusDays(MealDates.DAYS_BACK + 1).toString()) }
        assertEquals("failed", runner().run(id, old).getString("status"))
        assertEquals("failed", runner().run(id, old).getString("status"))
        assertEquals(0, writes); assertEquals(1, claims)
    }
    @Test fun legacyClaimingStateRemainsUncertainWithoutRetry() {
        store.put("phone_job_$id", """{"state":"claiming"}""")
        assertEquals("uncertain", runner().run(id, prepared()).getString("status"))
        assertEquals(0, claims); assertEquals(0, writes)
    }
    @Test fun lostReceiptReturnsLocalSuccessAndStatusOnlyRetriesReceipt() {
        lostReceipt = true
        assertEquals("complete", runner().run(id, prepared()).getString("status"))
        lostReceipt = false
        assertEquals("complete", runner().status(id)!!.getString("status"))
        assertEquals(1, writes); assertEquals(1, claims); assertEquals(2, reports)
    }
    @Test fun interruptedSaveCannotBeReplayed() {
        val runner = PhoneMealRunner(store, remote, stage = { "portion_preview" }) {
            writes++
            store.put("write_intent", "pending")
            throw IOException("Save uncertain")
        }
        assertEquals("uncertain", runner.run(id, prepared()).getString("status"))
        assertEquals("portion_preview", runner.status(id)!!.getString("ui_state"))
        assertEquals("after_commit", runner.status(id)!!.getString("stage"))
        assertEquals("uncertain", runner().run(id, prepared()).getString("status"))
        assertEquals(1, writes); assertEquals(1, claims)
    }
    @Test fun storageFailurePreventsRemoteClaimAndPhoneWrite() {
        store.failWrites = true
        try { runner().run(id, prepared()); fail() } catch (_: IllegalStateException) {}
        assertEquals(0, claims); assertEquals(0, writes)
    }
    @Test fun phoneExecutorRejectsAnEmulatorPlan() {
        try { runner().run(id, prepared().put("target", "emulator")); fail() } catch (_: IllegalArgumentException) {}
        assertEquals(0, claims); assertEquals(0, writes)
    }
    @Test fun unresolvedPreviousWriteDoesNotBlockTheNewRequestAndIsNotedInItsReceipt() {
        store.put("write_intent", "previous uncertain write")
        val result = runner().run(id, prepared())
        assertEquals("complete", result.getString("status"))
        assertTrue(result.getString("notes").contains("Предыдущая запись осталась не сверена"))
        assertEquals("", store.get("write_intent"))
        assertEquals(1, claims); assertEquals(1, writes)
    }
    @Test fun noteOfAStaleWriteIsInTheMessageOfAnUncertainReceipt() {
        store.put("write_intent", "previous uncertain write")
        val result = PhoneMealRunner(store, remote) { JSONObject().put("status", "uncertain").put("receipts", org.json.JSONArray()).put("message", "Возможно записано") }.run(id, prepared())
        assertEquals("uncertain", result.getString("status"))
        assertTrue(result.getString("message").startsWith("Возможно записано"))
        assertTrue(result.getString("message").contains("Предыдущая запись осталась не сверена"))
        assertFalse(result.has("stale_note"))
    }
    @Test fun cancellingUnstartedPlanPreservesAnUncertainOlderWrite() {
        store.put("write_intent", "previous uncertain write")
        store.put("custom_receipts", "older verified receipts")
        assertEquals("failed", runner().cancel(id, prepared()).getString("status"))
        assertEquals("failed", runner().run(id, prepared()).getString("status"))
        assertEquals("previous uncertain write", store.get("write_intent"))
        assertEquals("older verified receipts", store.get("custom_receipts"))
        assertEquals(0, writes); assertEquals(1, claims); assertEquals(1, reports)
    }
    @Test fun failureBeforeCommitIsFailedWithStageAndNoJournal() {
        val runner = PhoneMealRunner(store, remote, stage = { "custom_open" }) {
            writes++
            throw PreCommitFailure("FatSecret не открылся вовремя, ничего не записано.", "open_screen", ScreenTimeout("x"))
        }
        val result = runner.run(id, prepared())
        assertEquals("failed", result.getString("status"))
        assertEquals("open_screen", result.getString("stage"))
        assertEquals("custom_open", result.getString("ui_state"))
        assertTrue(result.getString("message").startsWith("FatSecret не открылся вовремя, ничего не записано."))
        assertEquals(0, result.getJSONArray("receipts").length())
        assertEquals(1, reports)
        assertEquals("failed", runner().run(id, prepared()).getString("status"))
        assertEquals(2, writes); assertEquals(1, claims); assertEquals(1, reports)
    }
    @Test fun plainFailureWithoutJournalIsBeforeCommit() {
        val result = PhoneMealRunner(store, remote) { throw IllegalArgumentException("Разблокируй телефон.") }.run(id, prepared())
        assertEquals("failed", result.getString("status")); assertEquals("before_commit", result.getString("stage"))
    }
    @Test fun failureAfterAnEarlierCardKeepsOnlyTheRemainderRetryable() {
        val result = PhoneMealRunner(store, remote) {
            store.put("custom_receipts", """[{"preview":"A: 100 g"}]""")
            throw PreCommitFailure("second card failed", "open_screen", ScreenTimeout("x"))
        }.run(id, prepared())
        assertEquals("failed", result.getString("status"))
        assertEquals(1, result.getJSONArray("receipts").length())
        assertEquals("open_screen", result.getString("stage"))
        assertTrue(result.optBoolean("phone_pending"))
    }
    @Test fun earlierUnverifiedSaveMakesALaterPreCommitFailureUncertain() {
        val result = PhoneMealRunner(store, remote) {
            store.put("custom_unverified", "1")
            throw PreCommitFailure("second card failed", "open_screen", ScreenTimeout("x"))
        }.run(id, prepared())
        assertEquals("uncertain", result.getString("status"))
        assertEquals("open_screen", result.getString("stage"))
        assertTrue(result.optBoolean("phone_pending"))
    }
    @Test fun unacknowledgedReceiptIsMarkedUnreportedOnlyInTheReturnedCopy() {
        lostReceipt = true
        val result = PhoneMealRunner(store, remote) { throw IllegalArgumentException("x") }.run(id, prepared())
        assertTrue(result.optBoolean("unreported"))
        assertFalse(JSONObject(store.get("phone_job_$id")).getJSONObject("result").has("unreported"))
        lostReceipt = false
        assertFalse(runner().status(id)!!.optBoolean("unreported"))
    }
    @Test fun uncertainResultFromTheEngineGetsAfterCommitStage() {
        val result = PhoneMealRunner(store, remote) { JSONObject().put("status", "uncertain").put("receipts", org.json.JSONArray()).put("message", "m") }.run(id, prepared())
        assertEquals("after_commit", result.getString("stage"))
    }
    private fun failedBeforeCommit() = PhoneMealRunner(store, remote) { throw PreCommitFailure("FatSecret не открылся вовремя.", "open_screen", ScreenTimeout("x")) }.run(id, prepared())
    @Test fun pcAnswerDraftRestoredFalseMarksTheResultAndSurvivesLaterStatus() {
        pcAnswer = JSONObject().put("status", "accepted").put("draft_restored", false).put("reason", "busy")
        val result = failedBeforeCommit()
        assertEquals("busy", result.getString("not_restored"))
        assertFalse(JSONObject(store.get("phone_job_$id")).getJSONObject("result").has("not_restored"))
        assertEquals("busy", runner().status(id)!!.getString("not_restored"))
        assertEquals(1, reports)
    }
    @Test fun restoredTrueOrAnOldPcAnswerKeepsTheRetry() {
        pcAnswer = JSONObject().put("status", "accepted").put("draft_restored", true)
        assertFalse(failedBeforeCommit().has("not_restored"))
    }
    @Test fun anOldPcAnswerWithoutTheFieldKeepsTheRetry() {
        assertFalse(failedBeforeCommit().has("not_restored"))
    }
}
