package com.oleg.androidagent

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class CustomMealEngineTest {
    private class Store : StateStore {
        val values = mutableMapOf<String, String>()
        var fail = false
        override fun get(key: String) = values[key].orEmpty()
        override fun put(key: String, value: String) {
            if (fail && key == "write_intent") error("disk full")
            values[key] = value
        }
    }
    private class Screen(val store: Store) : CustomMealScreen {
        var creations = 0
        var existingSelections = 0
        var saves = 0
        var complete = true
        var uncertain = false
        var wrongNutrition = false
        override fun snapshot(meal: String) = DiarySnapshot(LocalDate.now().toString(), meal,
            if (uncertain && saves > 0) emptyList() else List(saves) { DiaryEntry("Own food", "200 g", "209") }, complete)
        override fun createCustom(meal: String, item: JSONObject, onContext: (String) -> Unit): String {
            check(store.get("write_intent").isNotBlank())
            onContext("Breakfast\nToday")
            creations++
            return "Own food: 200 g\n${if (wrongNutrition) 418 else 209} ккал; Б 9.5, Ж 11, У 18"
        }
        override fun screenStamp() = "fixed"
        override fun commitStarted() = false
        override fun prepareExisting(meal: String, item: JSONObject, onContext: (String) -> Unit): String {
            onContext("Breakfast\nToday")
            existingSelections++
            return "Own food: 200 g\n209 ккал; Б 9.5, Ж 11, У 18"
        }
        override fun searchContext() = "Breakfast\nToday"
        override fun save(expectedPreview: String, expectedStamp: String, expectedContext: String) { saves++ }
    }
    private val store = Store()
    private val screen = Screen(store)
    private val engine = CustomMealEngine(store, screen) {}
    private fun plan(): JSONObject = Meals.parse("/meal ${LocalDate.now()} breakfast own food=200").also {
        it.getJSONArray("items").getJSONObject(0).put("nutrition", JSONObject("""{"basis_grams":"200","calories":"209","protein":"9.5","fat":"11","carbs":"18"}"""))
    }
    @Test fun observesReplacementOnlyAfterVerifiedWriteAndSwallowsObservationFailure() {
        for (replacement in listOf(false, true)) for (uncertain in listOf(false, true)) for (throws in listOf(false, true)) {
            val local = Store()
            val base = Screen(local).also { it.uncertain = uncertain }
            var observations = 0
            val ui = object : CustomMealScreen by base {
                override fun deleteEntry(replace: JSONObject, verified: DiarySnapshot, store: StateStore, capture: (JSONObject, String) -> Unit): Boolean {
                    assertEquals(1, base.saves)
                    assertEquals("", local.get("write_intent"))
                    observations++
                    if (throws) throw java.util.concurrent.TimeoutException("observation")
                    capture(JSONObject(), "delete_dialog")
                    return false
                }
            }
            val request = plan()
            if (replacement) request.put("replace", JSONObject().put("name", "Old food").put("grams", "83").put("kcal", "115")
                .put("date", LocalDate.now().toString()).put("meal", "breakfast").put("job", "a".repeat(32)))
            request.put("replaces", replacement)
            val result = CustomMealEngine(local, ui, evidence = { _, error ->
                if (error is EntryDeletionEvidence) error("evidence upload failed")
            }, pause = {}).log(request)
            assertEquals(if (uncertain) "uncertain" else "complete", result.getString("status"))
            assertEquals(if (replacement && !uncertain) 1 else 0, observations)
            assertEquals(replacement && !uncertain, result.optString("notes").contains("Старую удали:"))
        }
    }
    @Test fun failedWriteDoesNotObserveReplacement() {
        var observations = 0
        val ui = object : CustomMealScreen by screen {
            override fun createCustom(meal: String, item: JSONObject, onContext: (String) -> Unit): String = error("failed")
            override fun deleteEntry(replace: JSONObject, verified: DiarySnapshot, store: StateStore, capture: (JSONObject, String) -> Unit): Boolean { observations++; return false }
        }
        val request = plan().put("replace", JSONObject().put("name", "Old food").put("grams", "83").put("kcal", "115")
            .put("date", LocalDate.now().toString()).put("meal", "breakfast").put("job", "a".repeat(32)))
        try { CustomMealEngine(store, ui, pause = {}).log(request); fail() } catch (_: Exception) { }
        assertEquals(0, observations)
    }
    @Test fun verifiedDeletionResultSurvivesEvidenceFailureAndReceiptReporting() {
        val ui = object : CustomMealScreen by screen {
            override fun deleteEntry(replace: JSONObject, verified: DiarySnapshot, store: StateStore, capture: (JSONObject, String) -> Unit): Boolean {
                assertEquals(1, screen.saves)
                assertTrue(verified.complete)
                capture(JSONObject(), "delete_dialog")
                return true
            }
        }
        val request = plan().put("replace", JSONObject().put("name", "Old food").put("grams", "83").put("kcal", "115")
            .put("date", LocalDate.now().toString()).put("meal", "breakfast").put("job", "a".repeat(32)))
        val result = CustomMealEngine(store, ui, evidence = { _, _ -> error("offline") }, pause = {}).log(request)
        assertEquals("complete", result.getString("status"))
        assertTrue(result.getBoolean("replace_deleted"))
        assertTrue(result.getString("notes").contains("Старую запись удалил и сверил по дневнику: Old food."))
        assertFalse(result.getString("notes").contains("Старую удали:"))
    }
    @Test fun replacementMatchingTheNewCardIsNeverDeleted() {
        var calls = 0
        val ui = object : CustomMealScreen by screen {
            override fun deleteEntry(replace: JSONObject, verified: DiarySnapshot, store: StateStore, capture: (JSONObject, String) -> Unit): Boolean { calls++; return false }
        }
        val request = plan().put("replace", JSONObject().put("name", "Own food").put("grams", "200").put("kcal", "209")
            .put("date", LocalDate.now().toString()).put("meal", "breakfast").put("job", "a".repeat(32)))
        assertFalse(CustomMealEngine(store, ui, pause = {}).log(request).getBoolean("replace_deleted"))
        assertEquals(0, calls)
    }
    @Test fun deletionRestartPathOnlyReadsUnderTheSameOwner() {
        val request = plan().put("_execution_id", "b".repeat(64)).put("_delete_readback", true)
            .put("_receipts", org.json.JSONArray().put(JSONObject().put("preview", "new")))
            .put("replace", JSONObject().put("name", "Old food").put("grams", "83").put("kcal", "115")
                .put("date", LocalDate.now().toString()).put("meal", "breakfast").put("job", "a".repeat(32)))
        store.put("delete_intent", "a".repeat(32))
        store.put("delete_owner", "b".repeat(64))
        store.put("delete_before", screen.snapshot("breakfast").json().toString())
        var reads = 0
        val ui = object : CustomMealScreen by screen {
            override fun deleteEntry(replace: JSONObject, verified: DiarySnapshot, store: StateStore, capture: (JSONObject, String) -> Unit): Boolean {
                assertEquals(replace.getString("job"), store.get("delete_intent"))
                reads++
                return true
            }
        }
        val engine = CustomMealEngine(store, ui, pause = {})
        assertTrue(engine.log(request).getBoolean("replace_deleted"))
        store.put("delete_owner", "c".repeat(64))
        assertFalse(engine.log(request).getBoolean("replace_deleted"))
        assertEquals(1, reads)
        assertEquals(0, screen.saves)
        assertEquals(0, screen.creations)
    }
    @Test fun prepareRecoveryRetriesTheSameStageExactlyOnceForCustomAndExisting() {
        for (source in listOf("user", "existing")) {
            val localStore = Store()
            val base = Screen(localStore)
            var attempts = 0
            var recoveries = 0
            val recovering = object : CustomMealScreen by base {
                override fun recover(goal: String, error: String): Boolean { recoveries++; return true }
                override fun createCustom(meal: String, item: JSONObject, onContext: (String) -> Unit): String {
                    if (++attempts == 1) throw IllegalArgumentException("popup")
                    return base.createCustom(meal, item, onContext)
                }
                override fun prepareExisting(meal: String, item: JSONObject, onContext: (String) -> Unit): String {
                    if (++attempts == 1) throw IllegalArgumentException("popup")
                    return base.prepareExisting(meal, item, onContext)
                }
            }
            val request = plan()
            if (source == "existing") request.objects("items").single().put("source", source).remove("nutrition")
            CustomMealEngine(localStore, recovering, pause = {}).log(request)
            assertEquals(2, attempts); assertEquals(1, recoveries); assertEquals(1, base.saves)
        }
    }
    @Test fun savedPreparationRecoversOnceAndEmitsOneRecoveryEvent() {
        for (helped in listOf(true, false)) {
            val localStore = Store()
            val base = Screen(localStore)
            var attempts = 0
            val draft = SavedMealDraft("Own food", listOf(SavedIngredient("Own food", "200")), "209", "9.5", "11", "18")
            val recovering = object : CustomMealScreen by base {
                override fun recover(goal: String, error: String) = helped
                override fun prepareSaved(meal: String, item: JSONObject, onContext: (String) -> Unit): SavedMealDraft {
                    onContext("Breakfast")
                    if (++attempts == 1) throw IllegalArgumentException("popup")
                    return draft
                }
                override fun saveSaved(draft: SavedMealDraft, meal: String, stamp: String, beforeDiarySave: () -> Unit) {
                    beforeDiarySave()
                    base.save(draft.preview(), stamp, "Breakfast")
                }
            }
            val previous = Telemetry.buffer
            val buffer = EventBuffer(localStore)
            Telemetry.buffer = buffer
            try {
                val request = plan()
                request.objects("items").single().put("source", "saved").remove("nutrition")
                try {
                    assertEquals("complete", CustomMealEngine(localStore, recovering, pause = {}).log(request).getString("status"))
                    assertTrue(helped)
                } catch (_: IllegalArgumentException) { assertFalse(helped) }
                val events = buffer.pending().filter { it.optString("type") == "stage" && it.optJSONObject("flags")?.optString("stage") == "recover" }
                assertEquals(1, events.size)
                assertEquals(helped, events.single().getBoolean("ok"))
                assertEquals(if (helped) 2 else 1, attempts)
                assertEquals(if (helped) 1 else 0, base.saves)
            } finally { Telemetry.buffer = previous }
        }
    }
    @Test fun aSecondPreparationFailurePropagatesWithEvidenceWithoutSaving() {
        var attempts = 0
        var recoveries = 0
        var captures = 0
        val failing = object : CustomMealScreen by screen {
            override fun recover(goal: String, error: String): Boolean { recoveries++; return true }
            override fun createCustom(meal: String, item: JSONObject, onContext: (String) -> Unit): String {
                attempts++; throw IllegalArgumentException("popup")
            }
            override fun failureEvidence() = JSONObject()
        }
        try { CustomMealEngine(store, failing, evidence = { _, _ -> captures++ }, pause = {}).log(plan()); fail() }
        catch (_: IllegalArgumentException) { }
        assertEquals(2, attempts); assertEquals(1, recoveries); assertEquals(1, captures); assertEquals(0, screen.saves)
    }
    @Test fun dateSnapshotRecoveryRestartsFromTheBeginningAndUsesTheItemsOnlyRecovery() {
        var snapshots = 0
        var preparations = 0
        var recoveries = 0
        val failing = object : CustomMealScreen by screen {
            override fun recover(goal: String, error: String): Boolean { recoveries++; return true }
            override fun snapshot(meal: String): DiarySnapshot {
                if (++snapshots == 1) throw DiaryDateFailure(LocalDate.now())
                return screen.snapshot(meal)
            }
            override fun createCustom(meal: String, item: JSONObject, onContext: (String) -> Unit): String {
                preparations++; throw IllegalArgumentException("wrong tab")
            }
        }
        try { CustomMealEngine(store, failing, pause = {}).log(plan()); fail() } catch (_: IllegalArgumentException) { }
        assertEquals(2, snapshots); assertEquals(1, preparations); assertEquals(1, recoveries); assertEquals(0, screen.saves)
    }
    @Test fun failedSnapshotRecoveryStillAllowsAnIncompleteSnapshotButNotAWrongDate() {
        var recoveries = 0
        val failing = object : CustomMealScreen by screen {
            override fun recover(goal: String, error: String): Boolean { recoveries++; return false }
            override fun snapshot(meal: String): DiarySnapshot = throw IllegalArgumentException("slow diary")
        }
        assertEquals("uncertain", CustomMealEngine(store, failing, pause = {}).log(plan()).getString("status"))
        assertEquals(1, recoveries); assertEquals(1, screen.saves)
    }
    @Test fun saveFailureAndReadbackNeverInvokeRecoveryOrRepeatSave() {
        for (failSave in listOf(true, false)) {
            val localStore = Store()
            val base = Screen(localStore)
            var recoveries = 0
            val failing = object : CustomMealScreen by base {
                override fun recover(goal: String, error: String): Boolean { recoveries++; return true }
                override fun save(preview: String, stamp: String, context: String, beforeDiarySave: () -> Unit) {
                    beforeDiarySave()
                    base.save(preview, stamp, context)
                    if (failSave) throw IllegalArgumentException("save failed")
                }
                override fun snapshot(meal: String): DiarySnapshot {
                    if (base.saves > 0) throw IllegalArgumentException("readback failed")
                    return base.snapshot(meal)
                }
            }
            try {
                assertEquals("uncertain", CustomMealEngine(localStore, failing, pause = {}).log(plan()).getString("status"))
                assertFalse(failSave)
            } catch (_: IllegalArgumentException) { assertTrue(failSave) }
            assertEquals(0, recoveries); assertEquals(1, base.saves)
        }
    }
    @Test fun aFailureAfterTheProductWasCreatedNeverRecoversOrCreatesAgain() {
        var attempts = 0
        var recoveries = 0
        val late = object : CustomMealScreen by screen {
            override fun commitStarted() = true
            override fun recover(goal: String, error: String): Boolean { recoveries++; return true }
            override fun createCustom(meal: String, item: JSONObject, onContext: (String) -> Unit): String {
                attempts++; throw ScreenTimeout("portion screen")
            }
        }
        try { CustomMealEngine(store, late, pause = {}).log(plan()); fail() } catch (_: PreCommitFailure) { }
        assertEquals(1, attempts); assertEquals(0, recoveries); assertEquals(0, screen.saves)
    }
    @Test fun theScreenLeaseIsRenewedBetweenRecoveryAndTheRetry() {
        val events = mutableListOf<String>()
        val recovering = object : CustomMealScreen by screen {
            override fun renewExecutionScreen() { events += "renew" }
            override fun recover(goal: String, error: String): Boolean { events += "recover"; return true }
            override fun createCustom(meal: String, item: JSONObject, onContext: (String) -> Unit): String {
                events += "create"
                if (events.count { it == "create" } == 1) throw IllegalArgumentException("popup")
                return screen.createCustom(meal, item, onContext)
            }
        }
        CustomMealEngine(store, recovering, pause = {}).log(plan())
        assertEquals(listOf("renew", "create", "recover", "renew", "create"), events)
    }
    @Test fun refusalsAndInterruptionsNeverRecover() {
        for (error in listOf(NutritionMismatch("wrong"), TodayOnlyRefusal("past"), MealRefusal("ambiguous"), InterruptedException("cancelled"),
            IllegalArgumentException("wrapped", InterruptedException("cancelled")))) {
            var recoveries = 0
            val failing = object : CustomMealScreen by screen {
                override fun recover(goal: String, message: String): Boolean { recoveries++; return true }
                override fun createCustom(meal: String, item: JSONObject, onContext: (String) -> Unit): String = throw error
            }
            try { CustomMealEngine(store, failing, pause = {}).log(plan()); fail() } catch (_: Exception) { }
            assertEquals(0, recoveries); assertEquals(0, screen.saves)
        }
    }
    @Test fun renewsScreenBeforeEveryDiaryItemIncludingSeparateCards() {
        var renewals = 0
        val events = mutableListOf<String>()
        val renewing = object : CustomMealScreen by screen {
            override fun renewExecutionScreen() { renewals++; events.add("renew") }
            override fun snapshot(meal: String): DiarySnapshot {
                events.add("snapshot")
                assertTrue(renewals == screen.saves || renewals == screen.saves + 1)
                return screen.snapshot(meal)
            }
            override fun save(expectedPreview: String, expectedStamp: String, expectedContext: String) {
                assertEquals(screen.saves + 1, renewals)
                screen.save(expectedPreview, expectedStamp, expectedContext)
            }
        }
        val request = plan()
        val first = request.getJSONArray("items").getJSONObject(0).put("separate", true)
        request.getJSONArray("items").put(JSONObject(first.toString()))
        CustomMealEngine(store, renewing, pause = {}).log(request)
        assertEquals(2, renewals)
        assertEquals(2, screen.saves)
        assertEquals(listOf("renew", "snapshot", "snapshot", "renew", "snapshot", "snapshot"), events)
    }
    private fun planFor(date: LocalDate) = plan().put("date", date.toString())
    /** A screen that records which diary day the engine selected. */
    private fun dated(events: MutableList<String>, failNavigation: Boolean = false) = object : CustomMealScreen by screen {
        var day: LocalDate? = null
        override fun useDate(date: LocalDate?) { day = date; events.add("use ${date ?: "-"}") }
        override fun returnToToday() { events.add("today") }
        override fun snapshot(meal: String): DiarySnapshot {
            if (failNavigation) throw DiaryDateFailure(day!!)
            return screen.snapshot(meal).copy(date = (day ?: LocalDate.now()).toString())
        }
        override fun failureEvidence(): JSONObject { events.add("capture"); return JSONObject() }
    }
    @Test fun aPastDayMealIsWrittenAndVerifiedOnItsDateThenTheDiaryReturnsToToday() {
        val day = LocalDate.now().minusDays(1)
        val events = mutableListOf<String>()
        val result = CustomMealEngine(store, dated(events), pause = {}).log(planFor(day))
        assertEquals("complete", result.getString("status"))
        assertTrue(result.getString("notes").startsWith("Дата: вчера, "))
        assertEquals(listOf("use $day", "today", "use -"), events)
        assertEquals(1, screen.saves)
    }
    @Test fun aTodayMealNeverReturnsTheDiaryOrNamesTheDate() {
        val events = mutableListOf<String>()
        val result = CustomMealEngine(store, dated(events), pause = {}).log(plan())
        assertFalse(result.getString("notes").contains("Дата:"))
        assertEquals(listOf("use ${LocalDate.now()}", "use -"), events)
    }
    @Test fun anUnopenedDayFailsBeforeTheWriteMarkWithOneCapture() {
        val day = LocalDate.now().minusDays(MealDates.DAYS_BACK)
        val events = mutableListOf<String>()
        try { CustomMealEngine(store, dated(events, true), pause = {}).log(planFor(day)); fail() } catch (error: DiaryDateFailure) {
            assertTrue(error.message!!.contains(MealDates.label(day)))
        }
        assertEquals(listOf("use $day", "capture", "today", "use -"), events)
        assertEquals("", store.get("write_intent"))
        assertEquals(0, screen.creations); assertEquals(0, screen.saves)
    }
    @Test fun datesOutsideTheWindowNeverReachTheScreen() {
        for (day in listOf(LocalDate.now().minusDays(MealDates.DAYS_BACK + 1), LocalDate.now().plusDays(1))) {
            try { engine.log(planFor(day)); fail() } catch (error: IllegalArgumentException) { assertEquals(MealDates.REFUSAL, error.message) }
        }
        assertEquals(0, screen.creations); assertEquals(0, screen.saves)
    }
    @Test fun existingAndSavedFoodStayTodayOnly() {
        for (source in listOf("existing", "saved")) {
            val request = planFor(LocalDate.now().minusDays(1))
            request.getJSONArray("items").getJSONObject(0).put("source", source).remove("nutrition")
            try { engine.log(request); fail() } catch (_: TodayOnlyRefusal) { }
        }
        assertEquals(0, screen.existingSelections); assertEquals(0, screen.saves)
    }
    @Test fun customFoodIsSavedAndVerifiedWithoutCatalogOrConfirmation() {
        assertEquals("complete", engine.log(plan()).getString("status"))
        assertEquals(1, screen.creations); assertEquals(1, screen.saves)
        assertEquals("", store.get("write_intent"))
    }
    @Test fun multipleCustomComponentsCreateAndSaveOneCard() {
        val request = plan()
        val half = JSONObject(request.getJSONArray("items").getJSONObject(0).toString()).put("grams", "100")
        request.put("items", org.json.JSONArray().put(half).put(JSONObject(half.toString())))
        var captured: JSONObject? = null
        val recording = object : CustomMealScreen by screen {
            override fun createCustom(meal: String, item: JSONObject, onContext: (String) -> Unit): String {
                captured = item
                return screen.createCustom(meal, item, onContext)
            }
        }
        val result = CustomMealEngine(store, recording) {}.log(request)
        assertEquals("complete", result.getString("status"))
        assertEquals(1, screen.creations)
        assertEquals(1, screen.saves)
        assertEquals(1, result.getJSONArray("receipts").length())
        assertEquals("200", requireNotNull(captured).getString("grams"))
        assertEquals("209", requireNotNull(captured).getJSONObject("nutrition").getString("calories"))
        assertTrue(result.getString("notes").contains("Состав:"))
    }
    @Test fun failedJournalPreventsProductCreation() {
        store.fail = true
        try { engine.log(plan()); fail() } catch (_: IllegalStateException) {}
        assertEquals(0, screen.creations); assertEquals(0, screen.saves)
    }
    @Test fun existingFoodIsLoggedWithoutCreatingOrEstimatingNutrition() {
        val meal = plan()
        meal.getJSONArray("items").getJSONObject(0).also { it.remove("nutrition"); it.put("source", "existing") }
        assertEquals("complete", engine.log(meal).getString("status"))
        assertEquals(0, screen.creations); assertEquals(1, screen.existingSelections); assertEquals(1, screen.saves)
    }
    @Test fun incompleteBeforeSnapshotStillWritesAndReportsUncertain() {
        screen.complete = false
        val result = engine.log(plan())
        assertEquals("uncertain", result.getString("status"))
        assertEquals(1, screen.creations); assertEquals(1, screen.saves)
        assertTrue(result.getString("message").contains("Ожидаемая позиция не сопоставлена"))
        assertTrue(result.getString("message").contains("прочитан не полностью"))
        assertEquals("", store.get("write_intent"))
    }
    @Test fun prewriteReadFailureReportsNoWriteAndKeepsNoJournal() {
        var reads = 0
        val failing = object : CustomMealScreen by screen {
            override fun snapshot(meal: String): DiarySnapshot {
                reads++
                throw IllegalArgumentException("Missing adapter row")
            }
        }
        val result = CustomMealEngine(store, failing) {}.log(plan())
        assertEquals("uncertain", result.getString("status"))
        assertEquals(6, reads)
        assertEquals(1, screen.creations)
        assertEquals(1, screen.saves)
        assertEquals("", store.get("write_intent"))
    }
    @Test fun exhaustedDiaryScanDoesNotRepeatTheSameTraversal() {
        var reads = 0
        val failing = object : CustomMealScreen by screen {
            override fun snapshot(meal: String): DiarySnapshot {
                reads++
                throw DiaryReadFailure("Missing row after both bounded passes")
            }
        }
        val result = CustomMealEngine(store, failing) {}.log(plan())
        assertEquals("uncertain", result.getString("status"))
        assertEquals(4, reads)
        assertEquals(1, screen.saves)
        assertEquals("", store.get("write_intent"))
    }
    @Test fun progressSeparatesReadingWritingAndVerification() {
        val stages = mutableListOf<String>()
        CustomMealEngine(store, screen, progress = { stages.add(it) }) {}.log(plan())
        assertEquals(3, stages.size)
        assertTrue(stages[0].contains("читаю дневник"))
        assertTrue(stages[1].contains("Вношу свою еду"))
        assertTrue(stages[2].contains("Проверяю запись"))
        assertEquals(1, screen.saves)
    }
    @Test fun nutritionCannotBeSilentlyDoubled() {
        screen.wrongNutrition = true
        try { engine.log(plan()); fail() } catch (_: IllegalArgumentException) {}
        assertEquals(0, screen.saves)
        assertEquals("", store.get("write_intent"))
    }
    @Test fun unverifiedSaveIsUncertainNotAFailureAndDoesNotBlockTheNextRequest() {
        screen.uncertain = true
        val first = engine.log(plan())
        assertEquals("uncertain", first.getString("status"))
        assertEquals(0, first.getJSONArray("receipts").length())
        assertTrue(first.getString("message").contains("Ожидаемая позиция не сопоставлена"))
        assertEquals("", store.get("write_intent"))
        screen.uncertain = false
        // A different request is not blocked; the first one was saved exactly once and never replayed by itself.
        assertEquals(1, screen.saves)
        val second = CustomMealEngine(store, screen) {}.log(plan())
        assertEquals(2, screen.saves); assertEquals(2, screen.creations)
        assertNotNull(second)
    }
    @Test fun staleJournalIsClearedWhenANewRequestStartsAndNotedInItsReceipt() {
        store.put("write_intent", JSONObject().put("mode", "custom").put("preview", "Old food: 100 g\n90 ккал").toString())
        val result = engine.log(plan())
        assertEquals("complete", result.getString("status"))
        assertTrue(result.getString("notes").contains("Предыдущая запись осталась не сверена (Old food: 100 g)"))
        assertEquals("", store.get("write_intent"))
        assertEquals(1, screen.saves)
    }
    @Test fun missingMacrosDoNotStartScreenExecution() {
        val meal = plan(); meal.getJSONArray("items").getJSONObject(0).remove("nutrition")
        try { engine.log(meal); fail() } catch (_: IllegalArgumentException) {}
        assertEquals(0, screen.creations)
    }
    @Test fun failedCleanupStillClearsTheJournalWhenNothingWasSaved() {
        val failing = object : CustomMealScreen by screen {
            override fun commitStarted() = false
            override fun createCustom(meal: String, item: JSONObject, onContext: (String) -> Unit): String =
                throw IllegalArgumentException("Original field failure")
            override fun cancelCustomDraft() { throw IllegalStateException("Cleanup unavailable") }
        }
        try {
            CustomMealEngine(store, failing) {}.log(plan())
            fail()
        } catch (error: PreCommitFailure) {
            assertEquals("open_screen", error.stage)
            assertEquals("Original field failure Ничего не записано.", error.message)
            assertEquals("Original field failure", error.cause!!.message)
            assertEquals("Cleanup unavailable", error.cause!!.suppressed.single().message)
        }
        assertEquals("", store.get("write_intent"))
        assertEquals(0, screen.saves)
    }
    @Test fun slowScreenBeforeCommitIsAClearPreCommitFailure() {
        val slow = object : CustomMealScreen by screen {
            override fun commitStarted() = false
            override fun createCustom(meal: String, item: JSONObject, onContext: (String) -> Unit): String = throw ScreenTimeout("old text")
        }
        try { CustomMealEngine(store, slow) {}.log(plan()); fail() } catch (error: PreCommitFailure) {
            assertEquals("FatSecret не открылся вовремя, ничего не записано.", error.message)
        }
        assertEquals("", store.get("write_intent"))
    }
    @Test fun unverifiedFirstCardThenPreCommitFailureOfTheSecondIsFlaggedUnverified() {
        val request = plan()
        request.put("items", org.json.JSONArray().put(request.getJSONArray("items").getJSONObject(0).put("source", "existing").also { it.remove("nutrition") })
            .put(JSONObject(request.getJSONArray("items").getJSONObject(0).toString()).put("query", "other")))
        screen.uncertain = true
        var calls = 0
        val second = object : CustomMealScreen by screen {
            override fun prepareExisting(meal: String, item: JSONObject, onContext: (String) -> Unit): String =
                if (++calls == 1) screen.prepareExisting(meal, item, onContext) else throw ScreenTimeout("slow")
            override fun commitStarted() = false
        }
        try { CustomMealEngine(store, second) {}.log(request); fail() } catch (_: PreCommitFailure) {}
        assertEquals(1, screen.saves)
        assertEquals("1", store.get("custom_unverified"))
        assertEquals("", store.get("write_intent"))
    }
    @Test fun failureAfterTheProductWasCreatedBeforeDiarySaveClearsJournal() {
        val late = object : CustomMealScreen by screen {
            override fun commitStarted() = true
            override fun createCustom(meal: String, item: JSONObject, onContext: (String) -> Unit): String = throw ScreenTimeout("portion screen")
        }
        try { CustomMealEngine(store, late) {}.log(plan()); fail() } catch (error: PreCommitFailure) {
            assertEquals("portion screen", error.cause!!.message)
        }
        assertEquals("", store.get("write_intent"))
    }
    @Test fun reconciliationOnlyReadsAndNeverRepeatsAWrite() {
        val before = screen.snapshot("breakfast")
        val item = plan().getJSONArray("items").getJSONObject(0)
        store.put("write_intent", JSONObject().put("mode", "custom").put("before", before.json()).put("item", item)
            .put("preview", "Own food: 200 g\n209 ккал; Б 9.5, Ж 11, У 18").toString())
        screen.saves = 1
        assertEquals("complete", engine.reconcile().getString("status"))
        assertEquals(0, screen.creations); assertEquals(1, screen.saves)
        assertEquals("", store.get("write_intent"))
    }

    @Test fun failedVerificationReportsObservedRowsAndBoundedEvidenceWithoutReplay() {
        var payload: JSONObject? = null
        var captures = 0
        val observing = object : CustomMealScreen by screen {
            override fun snapshot(meal: String): DiarySnapshot = screen.snapshot(meal).let {
                if (screen.saves > 0) it.copy(entries = List(25) { DiaryEntry("Observed" + "x".repeat(100), "Brand, 300 g" + "x".repeat(100), "500") }) else it
            }
        }
        val result = CustomMealEngine(store, observing, evidence = { _, error ->
            captures++
            payload = (error as DiaryVerificationFailure).diary
        }, pause = {}).log(plan())
        val message = result.getString("message")
        assertTrue(message.contains("Завтрак"))
        assertTrue(message.contains("Observed"))
        assertTrue(message.contains("300 g"))
        assertTrue(message.contains("500 ккал"))
        assertTrue(message.contains("Own food: 200 g"))
        assertFalse(message.lowercase().contains("проверь дневник"))
        assertTrue(message.length < 2000)
        assertEquals(1, captures)
        val diary = requireNotNull(payload)
        assertEquals(0, diary.getJSONObject("before").getJSONArray("entries").length())
        assertEquals(20, diary.getJSONObject("after").getJSONArray("entries").length())
        assertTrue(diary.getJSONObject("after").getBoolean("truncated"))
        assertEquals(60, diary.getJSONObject("after").objects("entries")[0].getString("name").length)
        assertEquals(1, screen.saves)
    }
    @Test fun evidenceFailureDoesNotChangeUncertainResultOrReplaySave() {
        screen.uncertain = true
        val result = CustomMealEngine(store, screen, evidence = { _, _ -> error("offline") }, pause = {}).log(plan())
        assertEquals("uncertain", result.getString("status"))
        assertTrue(result.getString("message").contains("строк не прочитано"))
        assertEquals(1, screen.saves)
    }
}
