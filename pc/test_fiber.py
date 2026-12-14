import copy
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch
import threading

import brain
from food_library import FoodLibrary, library_lines
from meal_jobs import MealJobs, validate_plan
from nutrition import enrich, exact_facts, table, table_rows, fiber_table


def meal(fiber='4.1', source='user'):
    n = dict(basis_grams='100', calories='200', protein='10', fat='8', carbs='22')
    if fiber is not None:
        n['fiber'] = fiber
    return dict(date='2026-11-29', meal='lunch', items=[dict(query='Food', grams='200', source=source, nutrition=n)])


def facts(**extra):
    return dict(found=True, exact_match=True, source_url='https://example.org/food',
                basis_grams='50', calories='100', protein='5', fat='4', carbs='11', **extra)


class Fiber(unittest.TestCase):
    def test_validation_optional_and_bounded_independently_of_macros(self):
        for value in (None, '0', '4.1', '100'):
            validate_plan(meal(value))
        for value in ('-1', '100.1', 'NaN', 'Infinity', 'bad', '1e1', '+1', ' 1', 4.1):
            with self.subTest(value=value), self.assertRaises(ValueError):
                validate_plan(meal(value))

    def test_verified_fiber_does_not_enter_macro_math(self):
        self.assertEqual(exact_facts(facts(fiber='50'))['nutrition']['fiber'], '50')
        for value in ('-1', '50.1', 'NaN', 'Infinity', 1):
            self.assertIsNone(exact_facts(facts(fiber=value)))

    def test_lookup_carries_rescales_and_marks_estimate_or_uses_page(self):
        for found, expected, estimated in ((facts(), '2.05', True), (facts(fiber='1'), '1', False)):
            plan = meal(source='estimate')
            enrich(plan, '', lambda *args: found)
            item = plan['items'][0]
            self.assertEqual(item['nutrition']['fiber'], expected)
            self.assertEqual(item['fiber_estimated'], estimated)
            self.assertEqual(item['source'], 'web')
        plan = meal(None, 'estimate')
        enrich(plan, '', lambda *args: facts())
        self.assertIn('Кл ?', table(plan))

    def test_tables_scale_estimates_unknowns_and_lower_bound_total(self):
        plan = meal()
        plan['items'].append(copy.deepcopy(plan['items'][0]))
        plan['items'][1]['source'] = 'estimate'
        plan['items'].append(dict(query='Unknown', grams='20', source='existing'))
        data = table_rows(plan)
        self.assertEqual([row['fiber'] for row in data['rows']], ['8.2', '≈8.2', '?'])
        self.assertEqual(data['total']['fiber'], '≥≈16.4')
        for render in (table, fiber_table):
            text = render(plan)
            for expected in ('Кл 8.2', 'Кл ≈8.2', 'Кл ?', 'Кл ≥≈16.4'):
                self.assertIn(expected, text)
        self.assertEqual(table_rows(meal('0'))['total']['fiber'], '0.0')

    def test_library_persists_provenance_and_reuse_scales(self):
        with tempfile.TemporaryDirectory() as directory:
            lib = FoodLibrary(Path(directory) / 'foods.sqlite')
            lib.save(dict(name='Food', nutrition=meal()['items'][0]['nutrition'], fiber_estimated=True))
            saved = FoodLibrary(lib.path).find('Food')
            self.assertIn('Кл ≈4.1', '\n'.join(library_lines([saved])))
            plan = meal(None)
            plan['items'][0] = dict(query='Food', grams='50', source='library')
            server = object.__new__(brain.BrainServer)
            server.library = lib
            self.assertIsNone(server.resolve_library(plan))
            self.assertEqual(table_rows(plan)['rows'][0]['fiber'], '≈2.0')
            for value in ('-1', '101', 'NaN', 2):
                with self.assertRaises(ValueError):
                    lib.save(dict(name='Bad food', nutrition={**saved['nutrition'], 'fiber': value}))

    def test_reused_web_facts_keep_fiber_provenance(self):
        draft = meal(source='web')
        draft['items'][0]['fiber_estimated'] = True
        plan = meal(source='estimate')
        brain.reuse_web_facts(plan, draft)
        self.assertTrue(plan['items'][0]['fiber_estimated'])
        self.assertIn('Кл ≈8.2', table(plan))

    def test_schema_optional_and_both_model_prompts_cover_fiber(self):
        n = brain.SCHEMA['properties']['items']['items']['properties']['nutrition']
        self.assertIn('fiber', n['properties'])
        self.assertNotIn('fiber', n['required'])
        for prompt in (brain.SYSTEM, brain.THREAD_SYSTEM):
            self.assertIn('fiber_estimated=true', prompt)
            self.assertIn('SAME basis_grams', prompt)

    def test_installed_rich_table_gets_fiber_in_visible_message_and_plan_notes(self):
        server = object.__new__(brain.BrainServer)
        server.resolve_library = Mock(return_value=None)
        server.library = Mock()
        server.threads = Mock()
        server.busy = threading.Lock()
        server.dialog_text = Mock(return_value='')
        server.web_search = Mock(side_effect=AssertionError('Unexpected lookup'))
        plan = meal()
        with patch.object(brain, 'duplicate_of', return_value=None):
            response = server.propose('thread', 'a' * 64, plan, None, [],
                                      dict(text='meal', date=plan['date'], capabilities=['rich_table']), 1, True)
        self.assertIn('Клетчатка итого: 8.2', response['message'])
        stored = server.threads.set_draft.call_args.args[1]
        self.assertIn('Клетчатка итого: 8.2', stored['notes'])
        self.assertEqual(stored['table']['rows'][0]['fiber'], '8.2')

    def test_job_storage_claim_and_repeated_receipt_preserve_optional_fiber(self):
        with tempfile.TemporaryDirectory() as directory:
            plan = meal()
            processor = Mock(return_value=dict(status='prepared', target='phone', plan=plan))
            jobs = MealJobs(Path(directory) / 'jobs.sqlite', processor)
            key = 'a' * 64
            jobs.submit(key, dict(text='food'))
            jobs.close()
            self.assertEqual(jobs.get(key)['plan'], plan)
            self.assertEqual(jobs.claim_phone(key)['status'], 'claimed')
            receipt = dict(status='complete', receipts=[dict(preview='Food: 200 g')])
            self.assertEqual(jobs.finish_phone(key, receipt)['status'], 'accepted')
            self.assertEqual(jobs.finish_phone(key, receipt)['status'], 'accepted')
            self.assertEqual(processor.call_count, 1)
