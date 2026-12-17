import base64
from pathlib import Path
import json
import os
import tempfile
import threading
import unittest
from unittest.mock import patch

import brain
from food_library import FoodLibrary
from meal_jobs import MealJobs
from meal_thread import MealThreads
import dialog_runner
from nutrition import enrich, exact_facts, table, table_rows

SNICKERS = {"found": True, "exact_match": True, "product": "Snickers 50.5 g", "basis_grams": "100", "calories": "488",
            "protein": "9", "fat": "24", "carbs": "60", "source_url": "https://www.mars.com/snickers"}


def item(query, grams, source, nutrition=None):
    value = {"query": query, "grams": grams, "source": source}
    if nutrition:
        value["nutrition"] = dict(zip(("basis_grams", "calories", "protein", "fat", "carbs"), nutrition))
    return value


def plan(*items):
    return {"date": "2026-11-20", "meal": "lunch", "items": list(items), "question": "", "notes": "оценка"}


class ExactFacts(unittest.TestCase):
    def test_verified_page_is_accepted(self):
        self.assertEqual(exact_facts(SNICKERS)["nutrition"]["calories"], "488")

    def test_rejects_unverified_variant_or_missing_source(self):
        for change in ({"exact_match": False}, {"found": False}, {"source_url": ""}, {"source_url": "javascript:x"}, {"protein": "-1"}):
            self.assertIsNone(exact_facts({**SNICKERS, **change}))

    def test_rejects_inconsistent_numbers(self):
        self.assertIsNone(exact_facts({**SNICKERS, "calories": "100"}))
        self.assertIsNone(exact_facts({**SNICKERS, "protein": "50", "fat": "40", "carbs": "30"}))


class Enrich(unittest.TestCase):
    def test_only_estimates_are_replaced_and_failures_stay_estimates(self):
        calls = []

        def search(payload, schema, system):
            calls.append(payload["product"])
            if payload["product"] == "сникерс":
                return SNICKERS
            raise RuntimeError("down")
        meal = plan(item("Сникерс", "26", "estimate", ("100", "1", "1", "1", "1")), item("Блюдо", "100", "estimate", ("100", "1", "1", "1", "1")),
                    item("Котлета", "335", "label", ("100", "200", "15", "10", "10")))
        enrich(meal, "обед сникерс 26 г", search)
        sources = [row["source"] for row in meal["items"]]
        self.assertEqual(sources, ["web", "estimate", "label"])
        self.assertEqual(sorted(calls), ["блюдо", "блюдо", "сникерс"])
        self.assertEqual(meal["items"][0]["source_url"], SNICKERS["source_url"])
        self.assertEqual(meal["items"][0]["nutrition"]["fat"], "24")


class Table(unittest.TestCase):
    def test_rows_and_total_use_eaten_grams_over_basis(self):
        meal = plan(item("Котлеты", "335", "label", ("100", "200", "15", "10", "10")),
                    item("Сникерс", "26", "web", ("100", "488", "9", "24", "60")))
        meal["items"][1]["source_url"] = "https://www.mars.com/snickers"
        text = table(meal)
        self.assertIn("1. Котлеты - 335 г: 670 ккал, Б 50.2 / Ж 33.5 / У 33.5 [этикетка]", text)
        self.assertIn("2. Сникерс - 26 г: 127 ккал, Б 2.3 / Ж 6.2 / У 15.6 [сайт]", text)
        self.assertIn("Итого 361 г: 797 ккал, Б 52.6 / Ж 39.7 / У 49.1", text)

    def test_unresolved_estimate_is_flagged_and_existing_is_excluded(self):
        meal = plan(item("Блюдо", "100", "estimate", ("100", "100", "5", "5", "10")),
                    {"query": "Ролл", "source": "existing", "count": "1", "unit": "pieces"})
        text = table(meal)
        self.assertIn("⚠ оценка", text)
        self.assertIn("значения возьму из карточки FatSecret", text)
        self.assertIn("без позиций из карточек FatSecret", text)


class TableRows(unittest.TestCase):
    def test_rows_total_and_rounding_match_the_plain_table(self):
        meal = plan(item("Котлеты", "335", "label", ("100", "200", "15", "10", "10")),
                    item("Сникерс", "26", "estimate", ("100", "488", "9", "24", "60")),
                    {"query": "Ролл", "source": "existing", "count": "1", "unit": "pieces"})
        data = table_rows(meal)
        self.assertEqual(data["rows"][0], {"name": "Котлеты", "grams": "335", "kcal": 670, "protein": 50.2, "fat": 33.5,
                                           "carbs": 33.5, "estimate": False, "catalog": False, "fiber": "?", "fiber_estimated": False})
        self.assertTrue(data["rows"][1]["estimate"])
        self.assertEqual(data["rows"][2], {"name": "Ролл", "grams": None, "kcal": None, "protein": None, "fat": None,
                                           "carbs": None, "estimate": False, "catalog": True, "fiber": "?", "fiber_estimated": False})
        self.assertEqual(data["skipped_catalog"], 1)
        self.assertEqual(data["total"], {"fiber": "?", "grams": "361", "kcal": 797, "protein": 52.6, "fat": 39.7, "carbs": 49.1})
        self.assertIn("Итого 361 г: 797 ккал, Б 52.6 / Ж 39.7 / У 49.1", table(meal))
        json.dumps(data)


def grams_item(query, grams, source, grams_source, nutrition=("100", "200", "10", "10", "10")):
    return {**item(query, grams, source, nutrition), "grams_source": grams_source}


def meal_answer(*items, kind="meal", reply=""):
    return {"kind": kind, "reply": reply, "meal": {"date": "2026-11-20", "meal": "lunch", "items": list(items), "notes": "оценка"}}


PNG = base64.b64encode(dialog_runner.make_png("1")).decode()


def image():
    return {"media_type": "image/png", "data": PNG}


class Store(unittest.TestCase):
    def store(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.dir = Path(directory.name)
        return MealThreads(self.dir / "t.sqlite", self.dir / "thread-images")

    def test_turns_keep_order_images_and_draft(self):
        threads = self.store()
        thread = threads.open_thread(1000)
        threads.add_turn(thread, "user", "обед", "", [image(), image()], now=1001)
        threads.add_turn(thread, "bot", "черновик", now=1002)
        threads.set_draft(thread, {"items": []})
        self.assertEqual(threads.open_thread(1100), thread)
        turns = threads.turns(thread)
        self.assertEqual([(t["role"], len(t["images"])) for t in turns], [("user", 2), ("bot", 0)])
        self.assertEqual(turns[0]["images"][0]["data"], PNG)
        self.assertEqual(len(list((self.dir / "thread-images").iterdir())), 2)
        self.assertEqual(threads.draft(thread), {"items": []})

    def test_closing_keeps_images_and_drops_the_draft(self):
        threads = self.store()
        thread = threads.open_thread(1000)
        threads.add_turn(thread, "user", "обед", "", [image()], now=1001)
        threads.set_draft(thread, {"items": []})
        threads.close(thread, "prepared", now=1002, job="j", meal={"meal": "lunch", "items": []})
        self.assertEqual(len(list((self.dir / "thread-images").iterdir())), 1)
        self.assertEqual(threads.earlier_turns(1003)[0]["images"][0]["data"], PNG)
        self.assertIsNone(threads.draft(thread))
        self.assertNotEqual(threads.open_thread(1003), thread)

    def test_cancel_closes_and_reports_a_waiting_draft(self):
        threads = self.store()
        self.assertFalse(threads.cancel(1000))
        thread = threads.open_thread(1000)
        threads.add_turn(thread, "user", "обед", "", [image()], now=1001)
        self.assertFalse(threads.cancel(1002))
        thread = threads.open_thread(1003)
        threads.set_draft(thread, {"items": []})
        self.assertTrue(threads.cancel(1004))
        self.assertEqual(len(list((self.dir / "thread-images").iterdir())), 1)
        self.assertEqual(threads.earlier_turns(1005)[0]["text"], "обед")
        self.assertIsNone(threads.draft(threads.open_thread(1005)))

    def test_idle_thread_expires_after_three_hours(self):
        threads = self.store()
        thread = threads.open_thread(1000)
        threads.add_turn(thread, "user", "обед", "", [image()], now=1000)
        self.assertEqual(threads.open_thread(1000 + 3 * 3600), thread)
        fresh = threads.open_thread(1000 + 3 * 3600 + 1)
        self.assertNotEqual(fresh, thread)
        self.assertEqual(threads.turns(fresh), [])
        self.assertEqual(len(list((self.dir / "thread-images").iterdir())), 1)

    def test_cleanup_removes_images_after_24_hours_and_stray_files(self):
        threads = self.store()
        thread = threads.open_thread(1000)
        threads.add_turn(thread, "user", "обед", "", [image()], now=1000)
        stray = self.dir / "thread-images" / "t9-old.png"
        stray.write_bytes(b"x")
        os.utime(stray, (1, 1))
        threads.cleanup(1000 + 24 * 3600 + 1)
        self.assertEqual(list((self.dir / "thread-images").iterdir()), [])
        self.assertEqual(threads.turns(thread)[0]["images"], [])

    def test_closed_retry_context_keeps_full_plan_and_receipts(self):
        threads = self.store()
        food = {**item("Сырники", "213", "estimate", ("100", "201", "12", "9", "18")), "separate": True}
        for state in ("failed", "uncertain"):
            thread = threads.open_thread(1000)
            # Old summaries lack nutrition; their full plan still has it.
            threads.close(thread, state, now=1001, job=state,
                          meal={"meal": "lunch", "items": [{"query": "Сырники", "grams": "213"}], "plan": plan(food)})
        rows = threads.closed_meals(1002, job_result=lambda _: {"receipts": [{"preview": "Омлет: 100 г\n123 ккал"}]})
        self.assertEqual([row["items"] for row in rows], [[food], [food]])
        self.assertEqual([row["written_names"] for row in rows], [["Омлет"], ["Омлет"]])
        prompt, _ = brain.build_prompt("2026-11-20", 1002, rows, [], None,
                                       {"role": "user", "ts": 1002, "text": "продолжи, нет в дневнике", "voice": "", "images": []})
        for fragment in ('"grams": "213"', '"calories": "201"', '"source": "estimate"', '"separate": true',
                         'Подтверждены квитанциями: ["Омлет"]', "скопируй вес и КБЖУ ТОЧНО", "не оценивай заново"):
            self.assertIn(fragment, prompt)
        self.assertEqual(brain.meal_summary(plan(food))["items"], [food])

    def test_closed_meals_resolve_the_job_state_lazily(self):
        threads = self.store()
        for number, job in enumerate(("w", "u", "f", "p"), 1):
            thread = threads.open_thread(1000 * number)
            threads.close(thread, "prepared", now=1000 * number + 1, job=job, meal={"meal": "lunch", "items": [{"query": job}]})
        states = {"w": "complete", "u": "uncertain", "f": "failed", "p": "executing"}
        rows = threads.closed_meals(5000, hours=6, job_state=states.get)
        self.assertEqual([(row["items"][0]["query"], row["state"]) for row in rows], [("p", "pending"), ("f", "failed"), ("u", "uncertain"), ("w", "written")])
        self.assertEqual(threads.closed_meals(5000 + 7 * 3600, hours=6, job_state=states.get), [])

    def test_unclaimed_job_is_queued_not_recorded(self):
        threads = self.store()
        thread = threads.open_thread(1000)
        threads.close(thread, "prepared", now=1001, job="q", meal={"meal": "dinner", "items": [{"query": "Курица"}]})
        row = threads.closed_meals(1200, job_state=lambda job: "prepared")[0]
        self.assertEqual(row["state"], "queued")
        self.assertIsNone(brain.duplicate_of({"meal": "dinner", "items": [{"query": "Курица"}]}, [row], 1200))
        self.assertEqual(threads.closed_meals(1030, job_state=lambda job: "prepared")[0]["state"], "pending")

    def prepared(self, threads, job="j1", now=1000):
        thread = threads.open_thread(now)
        threads.add_turn(thread, "user", "обед", now=now + 1)
        plan = {"meal": "lunch", "items": [{"query": "Курица", "grams": "150"}]}
        threads.close(thread, "prepared", now=now + 2, job=job, meal={"meal": "lunch", "items": plan["items"], "plan": plan})
        return thread, plan

    def test_reopen_restores_the_plan_keeps_turns_and_is_idempotent(self):
        threads = self.store()
        thread, plan = self.prepared(threads)
        self.assertEqual(threads.reopen("j1", "Не записалось: x.", now=1100), thread)
        self.assertEqual(threads.open_thread(1101), thread)
        self.assertEqual(threads.draft(thread), plan)
        self.assertEqual([(t["role"], t["text"]) for t in threads.turns(thread)], [("user", "обед"), ("bot", "Не записалось: x.")])
        self.assertIsNone(threads.reopen("j1", "again", now=1200))
        self.assertEqual(len(threads.turns(thread)), 2)
        self.assertEqual(threads.closed_meals(1300, job_state=lambda job: "failed"), [])

    def test_reopen_after_the_lazy_failed_marking_and_unknown_job(self):
        threads = self.store()
        thread, _ = self.prepared(threads)
        threads.closed_meals(1100, job_state=lambda job: "failed")
        self.assertEqual(threads.reopen("j1", "t", now=1200), thread)
        self.assertIsNone(threads.reopen("missing", "t"))

    def test_reopen_joins_a_thread_started_meanwhile_but_never_overrides_its_draft(self):
        threads = self.store()
        thread, plan = self.prepared(threads)
        newer = threads.open_thread(1100)
        threads.add_turn(newer, "user", "Продолжи где остановился", now=1101)
        self.assertEqual(threads.reopen("j1", "t", now=1200), thread)
        self.assertEqual([t["text"] for t in threads.turns(thread)], ["обед", "Продолжи где остановился", "t"])
        self.assertEqual(threads.draft(thread), plan)
        other, _ = self.prepared(threads, "j2", 2000)
        busy = threads.open_thread(2100)
        threads.set_draft(busy, {"items": []})
        self.assertIsNone(threads.reopen("j2", "t", now=2200))
        self.assertEqual(threads.draft(busy), {"items": []})


class StoppedMeal(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.server = server = brain.BrainServer.__new__(brain.BrainServer)
        server.threads = MealThreads(Path(directory.name) / "t.sqlite", Path(directory.name) / "thread-images")
        self.thread = server.threads.open_thread(1000)
        plan = {"meal": "lunch", "items": [{"query": "Курица", "grams": "150"}]}
        server.threads.close(self.thread, "prepared", now=1001, job="k", meal=brain.meal_summary(plan))

    def test_only_a_failure_before_the_commit_with_nothing_saved_reopens_the_meal(self):
        for body in ({"status": "failed", "stage": "after_commit", "message": "m"},
                     {"status": "uncertain", "stage": "after_commit", "message": "m"},
                     {"status": "failed", "message": "Запрос отменён до записи."},
                     {"status": "failed", "stage": "open_screen", "message": "m", "receipts": [{"preview": "A"}]},
                     {"status": "complete", "stage": "open_screen", "receipts": [{"preview": "A"}]}):
            self.server.on_phone_receipt("k", body)
            self.assertIsNone(self.server.threads.draft(self.server.threads.open_thread(1002)), body)
        self.server.on_phone_receipt("k", {"status": "failed", "stage": "before_commit", "message": "Разблокируй телефон."})
        thread = self.server.threads.open_thread(1003)
        self.assertEqual(thread, self.thread)
        self.assertEqual(self.server.threads.draft(thread)["items"][0]["query"], "Курица")
        self.assertIn("Не записалось: Разблокируй телефон. Нажми ✅", self.server.threads.turns(thread)[-1]["text"])

    def test_receipt_response_says_whether_the_draft_was_restored(self):
        failed = {"status": "failed", "stage": "open_screen", "message": "m"}
        self.assertEqual(self.server.on_phone_receipt("k", {"status": "complete"}), {})
        self.assertEqual(self.server.on_phone_receipt("k", {**failed, "stage": "after_commit"}), {})
        self.assertEqual(self.server.on_phone_receipt("k", failed), {"draft_restored": True})
        self.assertEqual(self.server.on_phone_receipt("k", failed), {"draft_restored": True})  # redelivery after a lost ack

    def test_a_draft_in_the_new_thread_is_not_overwritten_and_the_response_says_busy(self):
        other = self.server.threads.open_thread(1002)
        self.server.threads.set_draft(other, {"items": [{"query": "Рис", "grams": "200"}]})
        response = self.server.on_phone_receipt("k", {"status": "failed", "stage": "before_commit", "message": "m"})
        self.assertEqual(response, {"draft_restored": False, "reason": "busy"})
        self.assertEqual(self.server.threads.draft(self.server.threads.open_thread(1003))["items"][0]["query"], "Рис")
        self.assertEqual(self.server.threads.closed_meals(1004, job_state=lambda job: "failed")[0]["state"], "failed")

    def test_failed_job_with_saved_cards_or_after_commit_is_uncertain_for_the_model(self):
        class Jobs:
            def get(self, key):
                return {"a": {"status": "failed", "receipts": [{"preview": "A"}]}, "b": {"status": "failed", "stage": "after_commit"},
                        "c": {"status": "failed", "stage": "open_screen"}, "d": {"status": "failed", "stage": "search_results free text"}}.get(key)
        self.server.jobs = Jobs()
        self.assertEqual([self.server.job_state(k) for k in "abcd"], ["uncertain", "uncertain", "failed", "failed"])

    def test_old_apk_receipt_with_free_text_stage_is_accepted_and_never_reopens(self):
        with tempfile.TemporaryDirectory() as directory:
            jobs = MealJobs(Path(directory) / "j.sqlite", lambda payload: {"status": "complete"})
            with jobs.connection() as db:
                db.execute("INSERT INTO jobs VALUES ('k','f','executing','{\"target\": \"phone\"}')")
            body = {"status": "failed", "stage": "custom_nutrition_review Какой-то экран", "message": "m", "receipts": []}
            self.assertEqual(jobs.finish_phone("k", body), {"status": "accepted"})
        self.server.on_phone_receipt("k", body)
        self.assertEqual(self.server.threads.closed_meals(1002, job_state=lambda job: "failed")[0]["state"], "failed")

    def test_failed_and_uncertain_meals_are_in_the_prompt_with_their_items(self):
        now = 1005
        for state in ("failed", "uncertain"):
            rows = [{"closed": 1001, "meal": "lunch", "items": [{"query": "Курица", "grams": "150"}], "state": state}]
            prompt, _ = brain.build_prompt("2026-11-20", now, rows, [], None, {"role": "user", "ts": now, "text": "продолжи", "voice": "", "images": []})
            self.assertIn(state, prompt)
            self.assertIn("Курица 150 г", prompt)
        self.assertIsNone(brain.duplicate_of({"meal": "lunch", "items": [{"query": "Курица"}]}, [{"closed": 1001, "meal": "lunch", "items": [{"query": "Курица"}], "state": "failed"}], 1005))
        self.assertIn("never answer that the dialog is empty", brain.THREAD_SYSTEM)


class Prompt(unittest.TestCase):
    def turn(self, role, text, count=0, ts=1000):
        return {"role": role, "ts": ts, "text": text, "voice": "", "images": [image() for _ in range(count)]}

    def test_dialog_order_voice_draft_and_closed_meals(self):
        closed = [{"closed": 1, "meal": "lunch", "state": "written", "items": [{"query": "Суп", "grams": "300"}]}]
        voice = {**self.turn("user", "", 0), "voice": "курицы 150"}
        prompt, images = brain.build_prompt("2026-11-20", 2000, closed, [self.turn("user", "обед", 1), self.turn("bot", "Черновик?"), voice],
                                            {"date": "2026-11-20", "meal": "lunch", "items": [{"query": "Курица"}], "_execution_id": "k"},
                                            self.turn("user", "ок, но без соли"))
        self.assertEqual(len(images), 1)
        self.assertIn("УЖЕ записаны", prompt)
        self.assertIn("Суп 300 г", prompt)
        self.assertLess(prompt.index("Пользователь: обед [фото №1]"), prompt.index("Бот (ты): Черновик?"))
        self.assertLess(prompt.index("Черновик?"), prompt.index("[голос, расшифровка: курицы 150]"))
        self.assertIn('"Курица"', prompt)
        self.assertNotIn("_execution_id", prompt)
        self.assertTrue(prompt.rstrip().endswith("Пользователь: ок, но без соли"))

    def test_only_the_newest_ten_images_are_attached_and_numbered(self):
        prompt, images = brain.build_prompt("2026-11-20", 2000, [], [self.turn("user", "первые", 7), self.turn("user", "ещё", 5)], None,
                                            self.turn("user", "вот", 1))
        self.assertEqual(len(images), 10)
        self.assertEqual(prompt.count("не приложено"), 3)
        self.assertIn("фото №10", prompt)
        self.assertNotIn("фото №11", prompt)
        self.assertIn("Текущий черновик: нет.", prompt)

    def test_earlier_images_share_numbering_and_cap_with_the_open_dialog(self):
        earlier = self.turn("user", "этикетка", 8)
        opened = self.turn("user", "текущий обед", 3)
        newest = self.turn("user", "новое", 1)
        for number, photo in enumerate(earlier["images"] + opened["images"] + newest["images"]):
            photo["data"] = str(number)
        prompt, images = brain.build_prompt("2026-11-20", 2000, [], [opened], None, newest,
                                            earlier=[earlier, self.turn("bot", "отменено")])
        self.assertEqual([photo["data"] for photo in images], [str(i) for i in range(2, 12)])
        self.assertEqual(prompt.count("не приложено"), 2)
        for number in range(1, 11):
            self.assertEqual(prompt.count(f"фото №{number}]") + prompt.count(f"фото №{number},"), 1)
        self.assertLess(prompt.index("этикетка"), prompt.index("Бот (ты): отменено"))
        self.assertLess(prompt.index("Бот (ты): отменено"), prompt.index("Открытый диалог"))

    def test_earlier_turn_text_and_voice_are_bounded_but_images_still_numbered(self):
        earlier = {**self.turn("user", "x" * 5000, 1), "voice": "y" * 5000}
        prompt, images = brain.build_prompt("2026-11-20", 2000, [], [], None, self.turn("user", "дальше"), earlier=[earlier])
        self.assertIn("x" * 4000 + " [фото №1]", prompt)
        self.assertNotIn("x" * 4001, prompt)
        self.assertNotIn("y" * 5000, prompt)
        self.assertEqual(images, earlier["images"])
        self.assertIn("Never ask him to resend", brain.build_system(False))

    def test_duplicate_needs_same_type_half_the_items_and_three_hours(self):
        plan_ = plan(item("Курица", "1", "label"), item("Рис", "1", "label"))
        row = {"closed": 1000, "meal": "lunch", "state": "written", "items": [{"query": "курица!"}]}
        self.assertIs(brain.duplicate_of(plan_, [row], 1000 + 3600), row)
        self.assertIsNone(brain.duplicate_of(plan_, [row], 1000 + 3 * 3600 + 1))
        self.assertIsNone(brain.duplicate_of(plan_, [{**row, "meal": "dinner"}], 1100))
        self.assertIsNone(brain.duplicate_of(plan(item("А", "1", "label"), item("Б", "1", "label"), item("В", "1", "label")), [row], 1100))


class DuplicateWarning(unittest.TestCase):
    def test_unconfirmed_attempt_asks_to_write_again_without_a_diary_check(self):
        meal = {"items": [{"query": "Вареники"}]}
        for state in ("uncertain", "failed"):
            with self.subTest(state=state), patch.object(brain, "_hm", return_value="19:42"):
                row = {"state": state, "closed": 1000, "written_names": []}
                self.assertEqual(brain.duplicate_warning(meal, row),
                                 "Предыдущая попытка в 19:42 не подтверждена. Записать ещё раз?\n\n")


class ServerFlow(unittest.TestCase):
    DATE = "2026-11-20"

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.server = server = brain.BrainServer.__new__(brain.BrainServer)
        server.cwd, server.cli = Path(directory.name), "claude"
        server.busy = threading.Lock()
        server.jobs = MealJobs(Path(directory.name) / "jobs.sqlite", lambda payload: {"status": "complete"})
        server.threads = MealThreads(Path(directory.name) / "t.sqlite", Path(directory.name) / "thread-images")
        server.library = FoodLibrary(Path(directory.name) / "library.sqlite")
        self.addCleanup(server.jobs.close)
        self.searches, self.calls, self.answers, self.counter = [], [], [], 0

        def web(payload, schema, system):
            self.searches.append(payload["product"])
            return SNICKERS
        server.web_search = web

        def model(prompt, date, cli, cwd, **kwargs):
            self.calls.append({"prompt": prompt, **kwargs})
            return self.answers.pop(0)
        patcher = patch.object(brain, "parse_meal", side_effect=model)
        patcher.start()
        self.addCleanup(patcher.stop)

    def send(self, text, **extra):
        self.counter += 1
        key = f"{self.counter:032x}"
        result = self.server.process_custom_meal({"text": text, "date": self.DATE, "target": "phone", "_execution_id": key, **extra})
        with self.server.jobs.connection() as db:
            db.execute("INSERT OR REPLACE INTO jobs VALUES (?,?,?,?)", (key, key, result["status"], json.dumps(result, ensure_ascii=False)))
        return result

    def test_captain_reply_uses_same_context_images_and_postprocessing_without_busy_lock(self):
        self.server.config = {"captain_chat": True}
        requests = []

        def ask(cwd, request):
            self.assertFalse(self.server.busy.locked())
            self.assertEqual(cwd, self.server.cwd)
            self.assertIn("что на фото", request["prompt"])
            self.assertEqual(request["schema"], brain.build_schema(False))
            self.assertEqual(request["system"], brain.build_system(False))
            self.assertEqual(len(request["image_paths"]), 1)
            path = Path(request["image_paths"][0])
            self.assertTrue(path.is_absolute())
            self.assertEqual(path.read_bytes(), base64.b64decode(PNG))
            requests.append(request)
            return {"kind": "chat", "reply": "Вижу фото", "meal": None}

        with patch.object(brain.captain_chat, "ask", side_effect=ask), patch.object(brain, "tele") as tele:
            result = self.send("что на фото", images=[image()])
        self.assertEqual(result["message"], "Вижу фото")
        self.assertEqual(self.calls, [])
        self.assertFalse(Path(requests[0]["image_paths"][0]).exists())
        tele.assert_any_call("chat_route", flags={"route": "captain"})
        self.assertEqual(self.server.threads.turns(self.server.threads.open_thread())[-1]["text"], "Вижу фото")

    def test_captain_timeout_falls_back_with_same_prompt_and_notice(self):
        self.server.config = {"captain_chat": True}
        requests = []

        def ask(cwd, request):
            self.assertFalse(self.server.busy.locked())
            requests.append(request)
            return None

        def model(*args, **kwargs):
            self.assertTrue(self.server.busy.locked())
            self.assertEqual(args[0], requests[0]["prompt"])
            self.assertEqual(kwargs["schema"], requests[0]["schema"])
            self.assertEqual(kwargs["system"], requests[0]["system"])
            return {"kind": "chat", "reply": "Жду фото", "meal": None}

        with patch.object(brain.captain_chat, "ask", side_effect=ask), \
                patch.object(brain, "parse_meal", side_effect=model), patch.object(brain, "tele") as tele:
            result = self.send("сейчас пришлю фото")
        self.assertEqual(result["message"], "Капитан занят, отвечаю запасным путём.\nЖду фото")
        tele.assert_any_call("chat_route", flags={"route": "fallback"})
        self.assertFalse(self.server.busy.locked())

    def test_empty_fallback_reply_has_no_captain_notice(self):
        self.server.config = {"captain_chat": True}
        self.answers.append({"kind": "chat", "reply": "", "meal": None})
        with patch.object(brain.captain_chat, "ask", return_value=None):
            result = self.send("?")
        self.assertNotIn("Капитан занят", result["message"])

    def test_captain_is_disabled_by_default_and_legacy_reply_is_unchanged(self):
        self.answers.append({"kind": "chat", "reply": "Жду фото", "meal": None})
        with patch.object(brain.captain_chat, "ask") as ask:
            result = self.send("сейчас пришлю фото")
        ask.assert_not_called()
        self.assertEqual(result["message"], "Жду фото")

    def test_captain_meal_uses_existing_draft_flow(self):
        self.server.config = {"captain_chat": True}
        answer = self.estimates()
        with patch.object(brain.captain_chat, "ask", return_value=answer):
            result = self.send("обед")
        self.assertTrue(result["confirm"])
        self.assertIsNotNone(self.server.threads.draft(self.server.threads.open_thread()))
        self.assertEqual(self.calls, [])

    def test_model_drop_keeps_label_and_cancel_turns_in_the_next_request(self):
        self.answers.append(self.estimates())
        self.send("творог неверно рассчитан", images=[image()])
        old = self.server.threads.open_thread()
        self.answers.append({"kind": "drop", "reply": "Черновик отменён", "meal": None})
        self.send("нужно исправить прошлую запись")
        self.assertIsNone(self.server.threads.draft(old))
        self.answers.append({"kind": "chat", "reply": "Вижу этикетку", "meal": None})
        self.send("исправь на актуальное БЖУ творога")
        call = self.calls[-1]
        self.assertEqual(call["images"][0]["data"], PNG)
        self.assertEqual(len(call["images"]), 1)
        for text in ("Earlier in this chat (last 24 h, oldest first) - HISTORY ONLY, already handled, do not redo these requests:", "творог неверно рассчитан [фото №1]",
                     "нужно исправить прошлую запись", "Бот (ты): Черновик отменён"):
            self.assertIn(text, call["prompt"])
        self.assertIn("Текущий черновик: нет.", call["prompt"])

    def test_label_from_a_thread_closed_over_a_day_ago_is_not_attached(self):
        now = brain.time.time()
        old = self.server.threads.open_thread(now - 25 * 3600)
        self.server.threads.add_turn(old, "user", "старая этикетка", images=[image()], now=now - 25 * 3600)
        self.server.threads.close(old, "cancelled", now=now - 24 * 3600 - 1)
        self.answers.append({"kind": "chat", "reply": "Что исправить?", "meal": None})
        self.send("исправь творог")
        self.assertEqual(self.calls[-1]["images"], [])
        self.assertNotIn("старая этикетка", self.calls[-1]["prompt"])

    def recorded(self, *, age=60, state="complete", meal="lunch", date=None, unchanged_source="user", preview="Обед: еда: 83 g\n115 (5%) ккал; Б 5, Ж 5, У 5"):
        now = brain.time.time()
        thread = self.server.threads.open_thread(now - age)
        old = plan(grams_item("Хлеб", "30", unchanged_source, "stated"), grams_item("Творог", "53", "label", "stated"))
        old.update(meal=meal, date=date or self.DATE)
        job = "a" * 32
        self.server.threads.close(thread, "prepared", job=job, meal=brain.meal_summary(old), now=now - age)
        with self.server.jobs.connection() as db:
            db.execute("INSERT OR REPLACE INTO jobs VALUES (?,?,?,?)", (job, job, state, json.dumps({"receipts": [{"preview": preview}]})))
        return old

    def test_replacement_uses_receipt_and_whole_corrected_meal(self):
        old = self.recorded(unchanged_source="estimate")
        corrected = json.loads(json.dumps(old))
        corrected["items"][1]["nutrition"]["calories"] = "110"
        corrected["replaces"] = True
        self.answers.append({"kind": "meal", "reply": "", "meal": corrected})
        result = self.send("Творог неверно посчитан, исправь прошлую запись")
        self.assertTrue(result["confirm"])
        self.assertIn("Исправленный приём заменит запись", result["message"])
        self.assertIn("Обед: еда 83 г, 115 ккал", result["message"])
        self.assertNotIn("Записать ещё раз", result["message"])
        thread = self.server.threads.open_thread()
        draft = self.server.threads.draft(thread)
        self.assertEqual(draft["items"][0], old["items"][0])
        self.assertEqual(self.searches, [])
        self.assertEqual(len(draft["items"]), 2)
        self.assertEqual(draft["replace"]["job"], "a" * 32)
        self.assertIn('replaces', self.calls[-1]["system"])
        self.assertIn(json.dumps(old['items'][0], ensure_ascii=False), self.calls[-1]['prompt'])

    def test_replacement_without_matching_verified_recent_meal_is_normal(self):
        for change in (None, {"age": 24 * 3600 + 1}, {"state": "failed"}, {"state": "uncertain"},
                       {"meal": "dinner"}, {"date": "2026-11-19"}, {"preview": "broken"}):
            with self.subTest(change=change):
                self.server.threads.cancel()
                with self.server.threads.connection() as db:
                    db.execute("DELETE FROM threads")
                if change is not None:
                    self.recorded(**change)
                answer = meal_answer(grams_item("Другая еда", "100", "user", "stated"))
                answer["meal"]["replaces"] = True
                self.answers.append(answer)
                self.assertTrue(self.send("исправь запись")["confirm"])
                result = self.send("ок")
                self.assertEqual(result["status"], "prepared")
                self.assertFalse(result["plan"]["replaces"])
                self.assertNotIn("replace", result["plan"])

    def test_replacement_needs_a_shared_item_and_survives_a_revision(self):
        old = self.recorded()
        unrelated = meal_answer(grams_item("Другая еда", "100", "user", "stated"))
        unrelated["meal"]["replaces"] = True
        self.answers.append(unrelated)
        self.assertTrue(self.send("исправь запись")["confirm"])
        with self.server.threads.connection() as db:
            db.execute("DELETE FROM threads")
        old = self.recorded()
        corrected = json.loads(json.dumps(old))
        corrected["replaces"] = True
        self.answers.append({"kind": "meal", "reply": "", "meal": corrected})
        self.assertTrue(self.send("исправь прошлую запись")["confirm"])
        self.answers.append({"kind": "meal", "reply": "", "meal": json.loads(json.dumps(corrected))})
        self.send("сделай творог 90 г")
        self.assertIn('"replaces": true', self.calls[-1]["prompt"])

    def estimates(self):
        return meal_answer(grams_item("Курица", "150", "estimate", "estimate", ("100", "165", "31", "3.6", "0")),
                           grams_item("Картошка", "200", "estimate", "estimate", ("100", "80", "2", "0.1", "17")))

    def test_uncertain_duplicate_asks_to_write_again_and_keeps_draft(self):
        for rich, confirmed in ((False, False), (True, False), (False, True), (True, True)):
            with self.subTest(rich=rich, confirmed=confirmed):
                self.server.threads.cancel()
                food = grams_item("Сырники", "213", "user", "stated")
                thread = self.server.threads.open_thread()
                self.server.threads.close(thread, "uncertain", job="partial", meal=brain.meal_summary(plan(food)))
                with self.server.jobs.connection() as db:
                    receipt = [{"preview": "Сырники: 213 г\n426 ккал"}] if confirmed else []
                    db.execute("INSERT OR REPLACE INTO jobs VALUES (?,?,?,?)",
                               ("partial", "partial", "uncertain", json.dumps({"receipts": receipt})))
                self.answers.append(meal_answer(food))
                result = self.send("этого нет в дневнике", capabilities=["rich_table"] if rich else [])
                self.assertTrue(result["confirm"])
                self.assertIsNotNone(self.server.threads.draft(self.server.threads.open_thread()))
                if confirmed:
                    self.assertIn("Похоже на уже записанный", result["message"])
                    self.assertIn("Записать ещё раз?", result["message"])
                else:
                    self.assertIn("не подтверждена", result["message"])
                    self.assertIn("Записать ещё раз?", result["message"])
                    self.assertNotIn("Проверь дневник", result["message"])
                    self.assertNotIn("только если этих позиций там нет", result["message"])
                    self.assertNotIn("Похоже на уже записанный", result["message"])

    def test_meal_with_question_delivers_answer_above_draft_table(self):
        answer = "По этикетке 12 г белка на 100 г; подтвердить фактическое содержание по составу нельзя."
        for rich in (False, True):
            with self.subTest(rich=rich):
                self.server.threads.cancel()
                self.answers.append(meal_answer(
                    grams_item("Вареники", "400", "estimate", "estimate", ("100", "200", "12", "4", "29")),
                    reply="  " + answer + "  "))
                result = self.send("Вареники на ужин всю пачку. Посмотри состав и выскажи мнение, там реально столько белка?",
                                   capabilities=["rich_table"] if rich else [])
                self.assertTrue(result["confirm"])
                self.assertTrue(result["message"].startswith(answer + "\n\n"))
                thread = self.server.threads.open_thread()
                shown = self.server.threads.turns(thread)[-1]["text"]
                self.assertEqual(shown.count(answer), 1)
                self.assertLess(shown.index(answer), shown.index("1. Вареники - 400 г"))
                if rich:
                    self.assertIn("table", result)
                else:
                    self.assertLess(result["message"].index(answer), result["message"].index("✅ Записать"))

    def test_estimate_is_a_draft_with_table_and_the_thread_keeps_it(self):
        self.answers.append(self.estimates())
        result = self.send("обед", images=[image()])
        self.assertTrue(result["confirm"] and result["reply"])
        self.assertIn("1. Курица - 150 г", result["message"])
        self.assertIn("✅ Записать", result["message"])
        thread = self.server.threads.open_thread()
        self.assertEqual(self.server.threads.draft(thread)["items"][1]["query"], "Картошка")
        turns = self.server.threads.turns(thread)
        self.assertEqual([t["role"] for t in turns], ["user", "bot"])
        self.assertEqual(turns[1]["text"], result["message"])
        self.assertEqual(len(turns[0]["images"]), 1)

    def test_rich_table_replaces_the_plain_table_and_ok_prepares_it(self):
        self.answers.append(self.estimates())
        result = self.send("обед", capabilities=["rich_table"])
        self.assertEqual(result["table"]["total"]["grams"], "350")
        self.assertEqual(result["meal"], "lunch")
        self.assertNotIn("Расчёт КБЖУ", result["message"])
        self.assertNotIn("Записать так", result["message"])
        self.assertIn("Итого 350 г", self.server.threads.turns(self.server.threads.open_thread())[1]["text"])
        confirmed = self.send("ок", capabilities=["rich_table"])
        self.assertEqual(confirmed["status"], "prepared")
        self.assertEqual(confirmed["plan"]["table"], result["table"])
        self.assertEqual(len(self.calls), 1)

    def test_plain_table_without_capability(self):
        self.answers.append(self.estimates())
        result = self.send("обед")
        self.assertNotIn("table", result)
        self.assertIn("Расчёт КБЖУ по позициям", result["message"])

    def test_ok_words_and_button_prepare_without_a_model_call(self):
        for word in ("ок", "✅ Записать", "Всё верно!"):
            self.setUp()
            self.answers.append(self.estimates())
            self.send("обед")
            result = self.send(word)
            self.assertEqual(result["status"], "prepared", word)
            self.assertEqual(len(self.calls), 1)
            self.assertEqual(result["plan"]["_execution_id"], f"{self.counter:032x}")
            self.assertEqual(self.server.threads.open_thread() and self.server.threads.draft(self.server.threads.open_thread()), None)

    def test_confirm_word_with_a_photo_goes_to_the_model(self):
        self.answers.append(self.estimates())
        self.send("обед")
        self.answers.append(meal_answer(grams_item("Пицца", "100", "label", "stated")))
        self.assertTrue(self.send("ок", images=[image()])["confirm"])
        self.assertEqual(len(self.calls), 2)

    def test_ok_without_a_draft_goes_to_the_model(self):
        self.answers.append(meal_answer(grams_item("Яблоко", "100", "user", "stated")))
        self.assertTrue(self.send("ок")["confirm"])

    def test_chat_keeps_the_draft_and_empty_reply_gets_a_fallback(self):
        self.answers.append(self.estimates())
        self.send("обед")
        self.answers.append({"kind": "chat", "reply": "Около 36 г.", "meal": None})
        self.assertEqual(self.send("сколько белка?"), {"status": "failed", "reply": True, "message": "Около 36 г."})
        self.assertIsNotNone(self.server.threads.draft(self.server.threads.open_thread()))
        self.answers.append({"kind": "chat", "reply": "", "meal": None})
        self.assertTrue(self.send("эээ")["reply"])
        self.answers.append({"kind": "meal", "reply": "Записал!", "meal": None})
        self.assertNotIn("Записал", self.send("ну")["message"])

    def test_model_failure_leaves_the_thread_untouched(self):
        self.answers.append(self.estimates())
        self.send("обед", images=[image()])
        patcher = patch.object(brain, "parse_meal", side_effect=brain.SubscriptionLimit("19:00"))
        patcher.start()
        self.addCleanup(patcher.stop)
        with self.assertRaises(ValueError):
            self.send("поправка")
        self.assertEqual(len(self.server.threads.turns(self.server.threads.open_thread())), 2)

    def test_model_final_items_are_not_enriched_or_overwritten_on_correction(self):
        for calories in ("488", "500"):
            answer = meal_answer(grams_item("Хохланд Чизбургер", "26", "web", "stated",
                                           ("100", calories, "9", "24", "60")))
            answer["meal"]["notes"] = "Хохланд Чизбургер: example.org"
            self.answers.append(answer)
            result = self.send("Хохланд Чизбургер 26 г")
            self.assertTrue(result["confirm"])
            draft = self.server.threads.draft(self.server.threads.open_thread())
            self.assertEqual(draft["items"][0]["nutrition"]["calories"], calories)
            self.assertIn("example.org", result["message"])
            self.assertNotIn("не нашёл точные данные", result["message"])
            self.assertIn(f"{round(26 * int(calories) / 100)} ккал", result["message"])
        self.assertEqual(self.searches, [])
        self.assertEqual(len(self.calls), 2)
        for call in self.calls:
            self.assertEqual((call["tools"], call["timeout"], call["effort"]),
                             ("WebSearch,WebFetch", 170, "medium"))

    def test_timeout_preserves_draft_and_does_not_prepare_an_estimate(self):
        self.answers.append(self.estimates())
        self.send("обед")
        thread = self.server.threads.open_thread()
        before = self.server.threads.draft(thread)
        with patch.object(brain, "parse_meal", side_effect=brain.subprocess.TimeoutExpired("claude", 170)):
            with self.assertRaisesRegex(brain.Failure, "не успел найти точные данные. Отправь сообщение ещё раз или пришли этикетку") as caught:
                self.send("поправь")
        self.assertEqual(caught.exception.cls, "timeout")
        self.assertEqual(self.server.threads.draft(thread), before)
        self.assertEqual(self.searches, [])

    def test_exact_small_pasted_meal_is_prepared_but_missing_numbers_wait(self):
        for text, direct in (("Еда 150 г на 100 г 200 ккал Б 10 Ж 10 У 10", True),
                             ("Еда 150 г 200 ккал", False)):
            with self.subTest(text=text):
                self.server.threads.cancel()
                self.answers.append(meal_answer(grams_item("Еда", "150", "user", "stated")))
                result = self.send(text)
                self.assertEqual(result["status"] == "prepared", direct)
                if not direct:
                    self.assertTrue(result["confirm"])

    def test_three_exact_text_items_still_need_confirmation(self):
        self.answers.append(meal_answer(*(grams_item(name, "150", "user", "stated")
                                          for name in ("Первое", "Второе", "Третье"))))
        result = self.send("150 г 200 ккал Б 10 Ж 10 У 10; " * 3)
        self.assertTrue(result["confirm"])
        self.assertEqual(self.send("ок")["status"], "prepared")
        self.assertEqual(len(self.calls), 1)

    def test_web_numbers_are_checked_without_replacing_them(self):
        for source in ("web", "table", "estimate"):
            with self.subTest(source=source):
                self.answers.append(meal_answer(grams_item("Продукт", "100", source, "stated",
                                                          ("100", "1000", "10", "10", "10"))))
                with self.assertRaisesRegex(ValueError, "арифметически"):
                    self.send("продукт 100 г")
                self.assertIsNone(self.server.threads.draft(self.server.threads.open_thread()))
        self.assertEqual(self.searches, [])

    def test_web_source_without_a_named_site_is_shown_as_estimate(self):
        self.answers.append(meal_answer(grams_item("Продукт", "100", "web", "stated", ("100", "200", "10", "10", "10"))))
        self.send("продукт 100 г")
        draft = self.server.threads.draft(self.server.threads.open_thread())
        self.assertEqual(draft["items"][0]["source"], "estimate")

    def test_table_source_needs_no_site_and_adds_no_estimate_note(self):
        self.answers.append(meal_answer(grams_item("Мука", "45", "table", "stated", ("100", "334", "10", "1", "70"))))
        result = self.send("мука 45 г")
        draft = self.server.threads.draft(self.server.threads.open_thread())
        self.assertEqual(draft["items"][0]["source"], "table")
        self.assertNotIn("не нашёл точные данные", result["message"])

    def test_reusable_table_item_is_not_saved(self):
        self.answers.append(meal_answer({**grams_item("Мука", "45", "table", "stated", ("100", "334", "10", "1", "70")),
                                         "reusable": True}))
        self.send("мука 45 г")
        self.assertEqual(self.send("ок")["status"], "prepared")
        self.assertIsNone(self.server.library.find("Мука"))

    def test_typed_portion_totals_and_reply_are_preserved(self):
        self.answers.append(meal_answer(grams_item("Моё блюдо", "200", "user", "stated",
                                                  ("200", "300", "20", "10", "30")), reply="Ответ на вопрос."))
        result = self.send("Моё блюдо 200 г, всего 300 ккал Б 20 Ж 10 У 30. Что скажешь?")
        self.assertEqual(result["status"], "prepared")
        self.assertEqual(result["plan"]["items"][0]["nutrition"]["basis_grams"], "200")
        self.assertIn("Ответ на вопрос.", result["plan"]["notes"])
        self.assertIn("300 ккал", result["plan"]["notes"])

    def dated(self, date, *items):
        answer = meal_answer(*(items or [grams_item("Снек", "40", "label", "stated")]))
        answer["meal"]["date"] = date
        return answer

    def draft(self):
        return self.server.threads.draft(self.server.threads.open_thread())

    def test_old_phone_gets_a_refusal_naming_the_needed_version(self):
        for capabilities in ([], ["rich_table"]):
            self.server.threads.cancel()
            self.answers.append(self.dated("2026-11-19"))
            with self.assertRaisesRegex(ValueError, "0\\.9\\.19"):
                self.send("вчерашний снек 40 г", capabilities=capabilities)
            self.assertIsNone(self.draft())

    def test_exact_past_day_meal_waits_for_ok_and_the_draft_says_the_date_first(self):
        self.answers.append(self.dated("2026-11-19"))
        result = self.send("вчерашний снек 40 г", capabilities=["past_dates"])
        self.assertTrue(result["confirm"] and result["reply"])
        self.assertTrue(result["message"].startswith("Дата: вчера, чт 19.11\n\n"), result["message"])
        self.assertIn("Записать так", result["message"])
        self.assertEqual(self.draft()["date"], "2026-11-19")
        confirmed = self.send("ок", capabilities=["past_dates"])
        self.assertEqual((confirmed["status"], confirmed["plan"]["date"]), ("prepared", "2026-11-19"))
        self.assertEqual(len(self.calls), 1)

    def test_rich_past_day_draft_carries_the_date_line(self):
        capabilities = ["rich_table", "past_dates"]
        self.answers.append(self.dated("2026-11-17"))
        result = self.send("снек во вторник", capabilities=capabilities)
        self.assertEqual(result["date_line"], "Дата: вт 17.11")
        self.assertTrue(result["confirm"] and result["table"])
        self.assertTrue(self.server.threads.turns(self.server.threads.open_thread())[1]["text"].startswith("Дата: вт 17.11"))
        self.assertEqual(self.send("ок", capabilities=capabilities)["plan"]["date"], "2026-11-17")

    def test_today_meal_has_no_date_line(self):
        self.answers.append(self.estimates())
        result = self.send("обед", capabilities=["rich_table", "past_dates"])
        self.assertNotIn("date_line", result)
        self.assertNotIn("dated", self.draft())

    def test_window_is_seven_days_back_and_never_the_future(self):
        capabilities = ["past_dates"]
        self.answers.append(self.dated("2026-11-13"))
        self.assertTrue(self.send("снек в прошлую пятницу", capabilities=capabilities)["confirm"])
        for date in ("2026-11-12", "2026-11-21", "вчера", ""):
            self.server.threads.cancel()
            self.answers.append(self.dated(date))
            with self.assertRaises(ValueError, msg=date):
                self.send("снек", capabilities=capabilities)
            self.assertIsNone(self.draft())

    def test_today_draft_confirmed_after_midnight_is_shown_again_with_its_date(self):
        capabilities = ["past_dates"]
        self.answers.append(self.estimates())
        self.send("обед", capabilities=capabilities)
        again = self.send("ок", date="2026-11-21", capabilities=capabilities)
        self.assertTrue(again["confirm"])
        self.assertTrue(again["message"].startswith("Дата: вчера, пт 20.11"))
        confirmed = self.send("ок", date="2026-11-21", capabilities=capabilities)
        self.assertEqual((confirmed["status"], confirmed["plan"]["date"]), ("prepared", "2026-11-20"))
        self.assertEqual(len(self.calls), 1)

    def test_confirmed_draft_that_left_the_window_or_has_an_old_phone_is_refused(self):
        for date, capabilities in (("2026-11-28", ["past_dates"]), ("2026-11-21", [])):
            self.server.threads.cancel()
            self.answers.append(self.estimates())
            self.send("обед")
            with self.assertRaises(ValueError):
                self.send("ок", date=date, capabilities=capabilities)

    def test_prompt_resolves_days_and_closed_meals_name_their_date(self):
        self.answers.append(self.dated("2026-11-19"))
        self.send("вчерашний снек", capabilities=["past_dates"])
        self.send("ок", capabilities=["past_dates"])
        self.answers.append(self.estimates())
        self.send("обед")
        prompt = self.calls[1]["prompt"]
        self.assertIn("Сегодня 2026-11-20 (пятница)", prompt)
        self.assertIn("чт 2026-11-19, ср 2026-11-18", prompt)
        self.assertIn("пт 2026-11-13.", prompt)
        self.assertIn("обед за 2026-11-19", prompt)
        for system in (brain.SYSTEM, brain.THREAD_SYSTEM, brain.build_system(False)):
            self.assertIn("Date rules.", system)

    def test_catalog_food_stays_today_only_and_same_food_on_another_day_is_no_duplicate(self):
        payload = {"date": "2026-11-20", "capabilities": ["past_dates"]}
        for source in ("existing", "saved"):
            with self.assertRaisesRegex(ValueError, "только за сегодня"):
                brain.check_meal_date(plan({"query": "Ролл", "source": source}) | {"date": "2026-11-19"}, payload)
            self.assertFalse(brain.check_meal_date(plan({"query": "Ролл", "source": source}), payload))
        food = item("Снек", "40", "label")
        row = {"closed": 1000, "meal": "lunch", "date": "2026-11-19", "state": "written", "items": [food]}
        self.assertIsNone(brain.duplicate_of(plan(food), [row], 1100))
        self.assertIs(brain.duplicate_of(plan(food) | {"date": "2026-11-19"}, [row], 1100), row)

    def test_corrected_plan_with_wrong_date_is_refused_and_recorded(self):
        answer = self.estimates()
        answer["meal"]["date"] = "2026-11-19"
        self.answers.append(answer)
        with self.assertRaises(ValueError):
            self.send("обед")
        self.assertEqual([t["role"] for t in self.server.threads.turns(self.server.threads.open_thread())], ["user", "bot"])

    def test_prompt_carries_closed_meals_and_the_draft(self):
        self.answers.append(meal_answer(grams_item("Суп", "300", "label", "stated")))
        self.assertTrue(self.send("суп 300 г")["confirm"])
        self.assertEqual(self.send("ок")["status"], "prepared")
        self.answers.append(self.estimates())
        self.send("обед")
        self.assertIn("УЖЕ записаны", self.calls[1]["prompt"])
        self.assertIn("Суп 300 г", self.calls[1]["prompt"])

    def test_exact_text_numbers_require_all_weights_and_macros_and_at_most_two_items(self):
        exact = grams_item("Еда", "150.5", "user", "stated", ("100", "200", "10", "10", "10"))
        text = "Еда 150,5 г: на 100 г 200 ккал Б 10 Ж 10 У 10"
        self.assertTrue(brain.has_exact_text_numbers(plan(exact), text))
        self.assertTrue(brain.has_exact_text_numbers(plan(exact, exact), text + "\n" + text))
        self.assertFalse(brain.has_exact_text_numbers(plan(exact, exact, exact), (text + "\n") * 3))
        self.assertFalse(brain.has_exact_text_numbers(plan(exact, exact), text))
        self.assertFalse(brain.has_exact_text_numbers(plan(exact), text.replace("У 10", "")))
        self.assertFalse(brain.has_exact_text_numbers(plan(exact), "по прошлой таблице"))
        for source in ("web", "table", "label", "estimate", "library", "existing", "saved"):
            self.assertFalse(brain.has_exact_text_numbers(plan({**exact, "source": source}), text))

    def test_catalog_flag_selects_schema_and_prompt(self):
        enum = lambda schema: schema["properties"]["meal"]["anyOf"][0]["properties"]["items"]["items"]["properties"]["source"]["enum"]
        self.assertEqual(enum(brain.build_schema(False)), ["user", "label", "estimate", "barcode", "library", "web", "table"])
        self.assertIn("existing", enum(brain.build_schema(True)))
        self.assertIn("Never use source=existing", brain.build_system(False))
        self.assertIn("source=saved", brain.build_system(True))
        self.answers.append(meal_answer(grams_item("Плов", "300", "user", "stated")))
        self.send("плов 300 г")
        self.assertNotIn("existing", enum(self.calls[0]["schema"]))
        self.assertEqual(self.calls[0]["system"], brain.build_system(False))
        self.assertTrue(self.calls[0]["raw"])

    def test_catalog_item_without_grams_is_a_question_when_catalog_is_off(self):
        answer = meal_answer({"query": "Бешбармак с кониной", "source": "existing", "count": "1", "unit": "servings"})
        self.answers.append(answer)
        result = self.send("бешбармак")
        self.assertTrue(result["reply"])
        self.assertIn("вес", result["message"])
        self.assertNotIn("plan", result)
        self.server.config = {"phone_catalog": True}
        self.answers.append(answer)
        self.assertTrue(self.send("бешбармак 2")["confirm"])

    ROLL = {"action": "save", "name": "Ролл цезарь", "aliases": ["цезарь ролл"],
            "nutrition": {"basis_grams": "100", "calories": "220", "protein": "9", "fat": "10", "carbs": "23"}, "default_grams": "180"}

    def test_library_action_saves_at_once_and_is_acknowledged(self):
        self.answers.append({"kind": "chat", "reply": "Ок.", "meal": None, "library": [self.ROLL]})
        result = self.send("запомни ролл")
        self.assertIn("Сохранил в библиотеке: Ролл цезарь", result["message"])
        self.assertEqual(self.server.library.find("цезарь ролл")["default_grams"], "180")
        self.answers.append({"kind": "chat", "reply": "", "meal": None, "library": [{"action": "delete", "name": "ролл ЦЕЗАРЬ!"}]})
        self.assertIn("Удалил", self.send("забудь ролл")["message"])
        self.assertIsNone(self.server.library.find("Ролл цезарь"))

    def test_invalid_library_action_is_refused_and_reported(self):
        bad = {**self.ROLL, "nutrition": {**self.ROLL["nutrition"], "basis_grams": "0"}}
        self.answers.append({"kind": "chat", "reply": "Ок.", "meal": None, "library": [bad]})
        self.assertIn("Не сохранил", self.send("запомни")["message"])
        self.assertEqual(self.server.library.all(), [])

    def test_requested_separate_positions_stay_separate_cards(self):
        self.answers.append(meal_answer({**grams_item("Гречка", "100", "estimate", "estimate"), "separate": True},
                                        {**grams_item("Сырники", "100", "estimate", "estimate"), "separate": False}))
        self.send("запиши отдельными позициями")
        draft = self.server.threads.draft(self.server.threads.open_thread())
        self.assertEqual([item.get("separate") for item in draft["items"]], [True, None])

    def test_library_item_gets_exact_values_separate_flag_and_default_grams(self):
        self.server.library.save(self.ROLL)
        self.answers.append(meal_answer({"query": "цезарь ролл", "source": "library", "nutrition": {"basis_grams": "1", "calories": "999", "protein": "0", "fat": "0", "carbs": "0"}}))
        result = self.send("мой ролл")
        self.assertEqual(result["status"], "failed")  # the amount is a default: still asked as a draft
        item = self.server.threads.draft(self.server.threads.open_thread())["items"][0]
        self.assertEqual((item["query"], item["grams"], item["grams_source"], item["separate"]), ("Ролл цезарь", "180", "estimate", True))
        self.assertEqual(item["nutrition"]["calories"], "220")
        self.assertIn("из библиотеки", result["message"])

    def test_library_item_with_stated_grams_waits_for_confirmation_and_prompt_lists_the_library(self):
        self.server.library.save(self.ROLL)
        self.answers.append(meal_answer({"query": "Ролл цезарь", "grams": "200", "grams_source": "stated", "source": "library"}))
        self.assertTrue(self.send("ролл цезарь 200 г")["confirm"])
        result = self.send("ок")
        self.assertEqual(result["status"], "prepared")
        self.assertTrue(result["plan"]["items"][0]["separate"])
        self.assertIn("Ролл цезарь (цезарь ролл) | на 100 г: 220 ккал", self.calls[0]["prompt"])

    def test_unknown_library_name_or_missing_default_grams_asks_and_writes_nothing(self):
        self.answers.append(meal_answer({"query": "Лазанья", "grams": "200", "grams_source": "stated", "source": "library"}))
        result = self.send("лазанья")
        self.assertIn("В библиотеке нет", result["message"])
        self.assertNotIn("plan", result)
        self.server.library.save({**self.ROLL, "default_grams": None})
        self.answers.append(meal_answer({"query": "Ролл цезарь", "source": "library"}))
        self.assertIn("Сколько граммов", self.send("ролл")["message"])

    def test_reusable_item_is_saved_only_when_the_meal_is_prepared(self):
        reusable = {**grams_item("Попкорн Х", "50", "user", "estimate"), "reusable": True}
        self.answers.append(meal_answer(reusable))
        self.send("попкорн", capabilities=[])
        self.assertEqual(self.server.library.all(), [])
        draft = self.server.threads.draft(self.server.threads.open_thread())
        self.assertTrue(draft["items"][0]["separate"])
        result = self.send("ок")
        self.assertEqual(result["status"], "prepared")
        self.assertIsNotNone(self.server.library.find("Попкорн Х"))
        self.assertNotIn("reusable", result["plan"]["items"][0])
        self.assertTrue(result["plan"]["items"][0]["separate"])

    def test_reusable_estimate_is_not_saved(self):
        def no_web(payload, schema, system):
            raise RuntimeError("offline")
        self.server.web_search = no_web
        self.answers.append(meal_answer({**grams_item("Нечто", "50", "estimate", "stated"), "reusable": True}))
        self.send("нечто")
        self.assertIn("не сохранено", self.send("ок")["plan"]["notes"])
        self.assertEqual(self.server.library.all(), [])

    def test_validate_plan_accepts_separate_and_rejects_unknown_source(self):
        from meal_jobs import validate_plan
        good = grams_item("Aa", "10", "library", "stated")
        validate_plan(plan({**good, "separate": True}))
        for bad in ({**good, "source": "invented"}, {**good, "separate": "yes"}):
            with self.assertRaises(ValueError):
                validate_plan(plan(bad))

    def test_table_marks_library_rows(self):
        row = {**grams_item("A", "100", "library", "stated"), "separate": True}
        self.assertIn("из библиотеки", table(plan(row)))
        self.assertTrue(table_rows(plan(row))["rows"][0]["separate"])

    def test_cancel_endpoint_target_closes_the_thread(self):
        self.answers.append(self.estimates())
        self.send("обед", images=[image()])
        self.assertTrue(self.server.threads.cancel())
        self.assertFalse(self.server.threads.cancel())
        self.answers.append({"kind": "chat", "reply": "Что записать?", "meal": None})
        self.assertEqual(self.send("ок")["message"], "Что записать?")
        self.assertEqual(self.calls[-1]["images"][0]["data"], PNG)
        self.assertIn("Earlier in this chat (last 24 h, oldest first) - HISTORY ONLY, already handled, do not redo these requests:", self.calls[-1]["prompt"])
        self.assertIn("Текущий черновик: нет.", self.calls[-1]["prompt"])

    def test_confirm_words(self):
        for word in ("ок", "ОК.", "✅ Записать", "Окей!", "ok", "да", "Всё верно", "все верно", "подтверждаю", "запиши"):
            self.assertTrue(brain.is_confirm_word(word), word)
        for word in ("ок, но картошки больше", "не надо", "", "записать 200"):
            self.assertFalse(brain.is_confirm_word(word), word)


class RecordedDialogs(unittest.TestCase):
    def test_every_dialog_passes_with_a_scripted_model(self):
        dialogs = dialog_runner.load_dialogs()
        self.assertGreaterEqual(len(dialogs), 8)
        for dialog in dialogs:
            with self.subTest(dialog["name"]):
                failures = [(number, problems) for number, problems in dialog_runner.run_dialog(dialog) if problems]
                self.assertEqual(failures, [])

    def test_the_runner_detects_a_wrong_expectation(self):
        dialog = next(d for d in dialog_runner.load_dialogs() if d["name"] == "ok_after_draft")
        dialog["turns"][1]["expect"] = {"outcome": "draft", "model_called": True}
        problems = dict(dialog_runner.run_dialog(dialog))[2]
        self.assertEqual(len(problems), 2)

    def test_png_placeholder_is_a_valid_png(self):
        data = dialog_runner.make_png("12 3")
        self.assertTrue(data.startswith(b"\x89PNG\r\n\x1a\n"))
        brain.attachment({"media_type": "image/png", "data": base64.b64encode(data).decode()}, "image")


if __name__ == "__main__":
    unittest.main()
