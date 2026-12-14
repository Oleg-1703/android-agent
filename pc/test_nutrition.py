"""Lookup regressions with fake search/model functions, no external CLI or network."""
import copy
import datetime as dt
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import Mock, patch

import brain
import food_library
from food_library import FoodLibrary, normalize_lookup
from meal_jobs import validate_plan
import nutrition
import telemetry
import test_dialog


N = dict(basis_grams="100", calories="200", protein="10", fat="8", carbs="22")


def facts(**extra):
    return dict(found=True, exact_match=False, food_type="generic", source_type="table",
                source_url="https://health-diet.ru/table/food", **N, **extra)


def meal(name="Яйца (3 шт)", source="estimate"):
    return dict(date="2026-11-20", meal="lunch", notes="", question="",
                items=[dict(query=name, grams="150", grams_source="stated", source=source, nutrition=dict(N))])


class Lookup(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name) / "library.sqlite"
        self.library = FoodLibrary(self.path)

    def test_generic_tables_accepted_and_brands_require_exact_match(self):
        for host in ("fdc.nal.usda.gov", "world.openfoodfacts.org", "health-diet.ru", "national-table.example"):
            with self.subTest(host=host):
                result = nutrition.exact_facts({**facts(), "source_url": f"https://{host}/food"})
                self.assertEqual(result["source"], "table")
                plan = meal()
                nutrition.enrich(plan, "", lambda *args: {**facts(), "source_url": f"https://{host}/food"})
                self.assertEqual(plan["items"][0]["source"], "table")
                self.assertIn("[таблица]", nutrition.table(plan))
                validate_plan(plan)
        self.assertIsNone(nutrition.exact_facts({**facts(), "food_type": "branded"}))
        self.assertEqual(nutrition.exact_facts({**facts(), "food_type": "branded", "exact_match": True})["source"], "web")
        for extra in ({"found": False}, {"protein": "NaN"}, {"calories": "9999"}, {"source_url": ""}):
            self.assertIsNone(nutrition.exact_facts({**facts(), **extra}))

    def test_timeout_classes_and_invalid_result_retry_once_with_short_prompt(self):
        for failure in (subprocess.TimeoutExpired("private command", 170), TimeoutError("private"),
                        RuntimeError("private"), OSError("private"), {"found": False}):
            with self.subTest(failure=type(failure).__name__), patch.object(nutrition.telemetry, "emit") as emit:
                search = Mock(side_effect=[failure, facts()])
                plan = meal()
                nutrition.enrich(plan, "private food text", search)
                self.assertEqual(search.call_count, 2)
                self.assertEqual(plan["items"][0]["source"], "table")
                first, retry = search.call_args_list
                self.assertLess(len(retry.args[2]), len(first.args[2]))
                self.assertNotIn("user_request", retry.args[0])
                self.assertEqual(len(emit.call_args_list), 2)
                for call in emit.call_args_list:
                    event = telemetry.sanitize({"type": call.args[0], **call.kwargs})
                    self.assertIn("ms", event)
                    self.assertNotIn("private", str(event))
                    self.assertNotIn("яйца", str(event))
                self.assertEqual(emit.call_args.kwargs["flags"]["host"], "health-diet.ru")
        plan = meal()
        search = Mock(side_effect=TimeoutError())
        nutrition.enrich(plan, "", search)
        self.assertEqual(search.call_count, 2)
        self.assertEqual(plan["items"][0]["source"], "estimate")

    def test_retry_uses_shorter_real_adapter_timeout_without_calling_cli(self):
        server = brain.BrainServer.__new__(brain.BrainServer)
        server.cli, server.cwd = "unused", Path(".")
        with patch.object(brain, "parse_meal", return_value=facts()) as parse:
            server.web_search({}, nutrition.LOOKUP_SCHEMA, nutrition.LOOKUP_SYSTEM)
            first = parse.call_args.kwargs["timeout"]
            server.web_search({}, nutrition.LOOKUP_SCHEMA, nutrition.RETRY_SYSTEM)
            self.assertLess(parse.call_args.kwargs["timeout"], first)

    def test_normalization_before_search_and_persistent_cache_per_100g(self):
        self.assertEqual(normalize_lookup("  ЯЙЦА  (3 шт) "), "яйца")
        self.assertEqual(normalize_lookup(" Молоко (200 г)  3.2% "), "молоко 3.2%")
        self.assertEqual(normalize_lookup("Курица (сырая)"), "курица (сырая)")
        search = Mock(return_value={**facts(), "basis_grams": "50"})
        first = meal()
        nutrition.enrich(first, "", search, self.library)
        self.assertEqual(search.call_args.args[0]["product"], "яйца")
        self.assertEqual(self.library.all(), [])
        reopened = FoodLibrary(self.path)
        cached = reopened.lookup(" ЯЙЦА (200 г)")
        self.assertEqual(cached["nutrition"]["basis_grams"], "100")
        self.assertEqual(cached["nutrition"]["protein"], "20")
        self.assertRegex(cached["date"], r"^\d{4}-\d{2}-\d{2}$")
        second = meal("яйца (1 шт)")
        no_search = Mock(side_effect=AssertionError("Unexpected web lookup"))
        nutrition.enrich(second, "correction", no_search, reopened)
        no_search.assert_not_called()
        self.assertEqual(second["items"][0]["source"], "table")
        self.assertEqual(nutrition.table_rows(first)["total"], nutrition.table_rows(second)["total"])

    def test_web_cache_keeps_source_and_does_not_cache_carried_fiber(self):
        plan = meal("Brand")
        plan["items"][0]["nutrition"]["fiber"] = "5"
        nutrition.enrich(plan, "", Mock(return_value={**facts(), "food_type": "branded", "exact_match": True}), self.library)
        cached = self.library.lookup("brand")
        self.assertEqual(cached["source"], "web")
        self.assertNotIn("fiber", cached["nutrition"])
        self.assertTrue(plan["items"][0]["fiber_estimated"])

    def test_cache_expiry_and_cap_do_not_touch_saved_library(self):
        self.library.save({"name": "Моя еда", "nutrition": N})
        valid = nutrition.exact_facts(facts())
        with patch.object(food_library, "MAX_ENTRIES", 2):
            for name in ("паста", "масло", "яйца"):
                self.library.cache_lookup(name, valid)
            self.assertIsNone(self.library.lookup("паста"))
            self.assertIsNotNone(self.library.lookup("масло"))
        old = (dt.datetime.now(dt.timezone.utc).date() - dt.timedelta(days=90)).isoformat()
        with self.library.connection() as db:
            db.execute("UPDATE lookups SET updated=?", (old,))
        self.assertIsNone(self.library.lookup("яйца"))
        search = Mock(return_value=facts())
        nutrition.enrich(meal(), "", search, self.library)
        search.assert_called_once()
        self.assertIsNotNone(self.library.find("Моя еда"))

    def test_user_and_label_values_are_never_overwritten_even_with_cache(self):
        self.library.cache_lookup("яйца", nutrition.exact_facts(facts()))
        for source in ("user", "label"):
            plan = meal(source=source)
            plan["items"][0]["nutrition"]["calories"] = "280"
            before = copy.deepcopy(plan)
            search = Mock(side_effect=AssertionError("Unexpected lookup"))
            nutrition.enrich(plan, "~280 ккал", search, self.library)
            search.assert_not_called()
            self.assertEqual(plan, before)


class RecipeAndDraft(unittest.TestCase):
    def flow(self):
        flow = test_dialog.ServerFlow(methodName="runTest")
        flow.setUp()
        self.addCleanup(flow.doCleanups)
        return flow

    def test_recipe_prompt_schema_and_named_card_keep_ingredients_and_basis(self):
        for system in (brain.SYSTEM, brain.build_system(False)):
            self.assertIn("each ingredient as a separate item", system)
            self.assertIn("'~280 ккал'", system)
            self.assertIn("source=user", system)
            self.assertIn("глазированный сырок", system)
        self.assertIn("dish_name", brain.MEAL_PLAN["properties"])
        flow = self.flow()
        plan = meal("Творог", "user")
        plan["dish_name"] = "глазированный сырок"
        plan["items"].append({**copy.deepcopy(plan["items"][0]), "query": "Шоколад", "grams": "20"})
        original = copy.deepcopy(plan["items"])
        flow.answers.append({"kind": "meal", "reply": "", "meal": plan})
        self.assertTrue(flow.send("глазированный сырок из творога и шоколада")["confirm"])
        result = flow.send("ок")
        self.assertEqual(result["status"], "prepared")
        execution = result["plan"]
        self.assertEqual(execution["items"][0]["query"], "глазированный сырок")
        self.assertEqual(execution["components"], original)
        self.assertEqual(execution["items"][0]["nutrition"]["calories"], "340")
        self.assertEqual(execution["items"][0]["grams"], "170")
        self.assertIn("Состав: Творог 150 г, Шоколад 20 г", execution["notes"])
        self.assertEqual(flow.searches, [])
        validate_plan(execution)

    def test_estimate_notice_plain_and_rich_drafts_do_not_block_confirmation(self):
        for capabilities in ([], ["rich_table"]):
            with self.subTest(capabilities=capabilities):
                flow = self.flow()
                flow.server.web_search = Mock(return_value={"found": False})
                plan = meal("Паста")
                flow.answers.append({"kind": "meal", "reply": "", "meal": plan})
                result = flow.send("паста", capabilities=capabilities)
                self.assertTrue(result["confirm"])
                line = "Для Паста не нашёл точные данные: пришли этикетку или КБЖУ, или нажми ✅ — запишу с оценкой."
                self.assertEqual(result["message"].count(line), 1)
                self.assertEqual(flow.send("✅ Записать")["status"], "prepared")

    def test_correction_preserves_table_facts_but_never_replaces_user_source(self):
        old = meal(" Яйца (3 шт)", "table")
        old["items"][0]["source_url"] = "https://health-diet.ru/food"
        corrected = meal("яйца (2 шт)")
        brain.reuse_web_facts(corrected, old)
        self.assertEqual(corrected["items"][0]["source"], "table")
        corrected = meal("яйца", "user")
        brain.reuse_web_facts(corrected, old)
        self.assertEqual(corrected["items"][0]["source"], "user")

    def test_propose_does_not_lookup_again_after_dropping_a_draft(self):
        flow = self.flow()
        flow.server.web_search = Mock(return_value=facts())
        for name in ("Яйца (3 шт)", "  ЯЙЦА (2 шт) "):
            plan = meal(name)
            plan["items"][0]["grams_source"] = "estimate"
            flow.answers.append({"kind": "meal", "reply": "", "meal": plan})
            result = flow.send(name)
            self.assertTrue(result["confirm"])
            self.assertIn("не нашёл точные данные", result["message"])
            flow.server.threads.cancel()
        flow.server.web_search.assert_not_called()

    def test_recipe_safety_separate_single_resume_and_estimated_components(self):
        plan = meal()
        plan["dish_name"] = "Моё блюдо"
        self.assertIs(nutrition.named_recipe_plan(plan), plan)
        plan["items"].append(copy.deepcopy(plan["items"][0]))
        combined = nutrition.named_recipe_plan(plan)
        self.assertEqual(combined["items"][0]["source"], "estimate")
        plan["_resume"] = True
        self.assertIs(nutrition.named_recipe_plan(plan), plan)
        plan.pop("_resume")
        plan["items"][0]["separate"] = True
        self.assertIs(nutrition.named_recipe_plan(plan), plan)


if __name__ == "__main__":
    unittest.main()
