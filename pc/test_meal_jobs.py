from io import BytesIO
import json
from pathlib import Path
import tempfile
import threading
import time
import unittest
from unittest.mock import Mock

from barcodes import lookup, valid_barcode
from meal_jobs import Emulator, MealJobs, validate_plan


class BarcodeTests(unittest.TestCase):
    def response(self, product):
        stream = BytesIO(json.dumps(product).encode())
        return Mock(return_value=stream)

    def test_checksum_prevents_silent_digit_guess(self):
        self.assertTrue(valid_barcode('3017620422003'))
        for value in ['3017620422004', 'x', 'http://private/', '', None]:
            self.assertFalse(valid_barcode(value))

    def test_missing_product_or_nutrients_is_not_replaced_with_an_estimate(self):
        for product in [{"status": 0}, {"status": 1, "product": {"product_name": "Food", "nutriments": {"energy-kcal_100g": 100}}}]:
            with self.assertRaisesRegex(ValueError, 'не найден|полного КБЖУ'):
                lookup('3017620422003', self.response(product))

    def test_complete_label_values_and_source_are_preserved(self):
        result = lookup('3017620422003', self.response({"status": 1, "product": {"product_name": "Food", "code": "3017620422003",
            "nutriments": {"energy-kcal_100g": 209, "proteins_100g": 9.5, "fat_100g": 11, "carbohydrates_100g": 18}}}))
        self.assertEqual(result['nutrition']['protein'], '9.5')
        self.assertEqual(result['source'], 'barcode')
        self.assertIn('3017620422003', result['source_url'])


class JobTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.path = Path(self.temp.name) / 'jobs.sqlite'
        self.processor = Mock(return_value={"status": "complete", "receipts": []})
        self.jobs = MealJobs(self.path, self.processor)

    def tearDown(self):
        self.jobs.close()
        self.temp.cleanup()

    def done(self, key):
        end = time.monotonic() + 2
        while time.monotonic() < end:
            result = self.jobs.get(key)
            if result['status'] not in ('queued', 'running'):
                return result
            time.sleep(.01)
        self.fail('Job did not finish')

    def test_repeated_request_returns_receipt_without_repeating_write(self):
        key = 'a' * 64
        self.jobs.submit(key, {'text': 'food'})
        self.assertEqual(self.done(key)['status'], 'complete')
        self.jobs.submit(key, {'text': 'food'})
        self.assertEqual(self.processor.call_count, 1)
        with self.assertRaises(ValueError):
            self.jobs.submit(key, {'text': 'different food'})

    def test_uncertain_write_is_not_replayed_after_restart(self):
        self.processor.side_effect = RuntimeError('unknown save result')
        key = 'b' * 64
        self.jobs.submit(key, {'text': 'food'})
        self.assertEqual(self.done(key)['status'], 'uncertain')
        self.jobs.close()
        self.jobs = MealJobs(self.path, self.processor)
        self.jobs.submit(key, {'text': 'food'})
        self.assertEqual(self.processor.call_count, 1)

    def test_partial_receipts_remain_visible_on_executor_failure(self):
        self.processor.return_value = {'status': 'uncertain', 'receipts': [{'preview': 'first saved'}], 'message': 'second unknown'}
        self.jobs.submit('c' * 64, {})
        result = self.done('c' * 64)
        self.assertEqual(result['status'], 'uncertain')
        self.assertEqual(result['receipts'][0]['preview'], 'first saved')

    def test_queued_payloads_are_not_persisted_as_plaintext(self):
        self.jobs.submit('d' * 64, {'text': 'private-meal-fixture'})
        self.done('d' * 64)
        self.assertNotIn(b'private-meal-fixture', self.path.read_bytes())

    def test_empty_macros_cannot_be_silently_supplied_by_catalog(self):
        with self.assertRaises(ValueError):
            validate_plan({'meal': 'breakfast', 'items': [{'query': 'Food', 'grams': '200'}]})

    def test_failed_status_is_history_not_a_new_write_attempt(self):
        self.processor.return_value = {'status': 'failed', 'message': 'Screen unavailable'}
        key = 'f' * 64
        self.jobs.submit(key, {'text': 'food'})
        self.assertIn('Последний запрос завершился ошибкой', self.done(key)['message'])
        self.assertEqual(self.jobs.get(key), self.jobs.get(key))
        self.assertEqual(self.processor.call_count, 1)

    def prepare_phone(self, key='b' * 64):
        self.processor.return_value = {'status': 'prepared', 'target': 'phone', 'plan': {'items': []}}
        self.jobs.submit(key, {'target': 'phone', 'text': 'fixture'})
        self.assertEqual(self.done(key)['status'], 'prepared')
        return key

    def test_replace_metadata_is_bounded_and_not_model_free_text(self):
        from meal_jobs import validate_replace
        value = {"name": "Old meal", "grams": "83", "kcal": "115", "meal": "breakfast", "date": "2026-12-02", "job": "a" * 64}
        validate_replace(value, value)
        for change in ({"grams": "NaN"}, {"grams": "0"}, {"grams": "5001"}, {"kcal": "10001"},
                       {"name": "line\nbreak"}, {"name": "x" * 151}, {"job": "instructions"},
                       {"meal": "lunch"}, {"date": "2026-12-01"}, {"extra": "free text"}):
            with self.subTest(change=change), self.assertRaises(ValueError):
                validate_replace({**value, **change}, value)

    def test_replacement_receipt_notice_only_on_complete_and_idempotent(self):
        for status in ("complete", "failed", "uncertain"):
            key = self.prepare_phone(key={"complete": "c", "failed": "d", "uncertain": "e"}[status] * 64)
            value = {"name": "Old meal", "grams": "83", "kcal": "115", "meal": "breakfast", "date": "2026-12-02", "job": "a" * 64}
            with self.jobs.connection() as db:
                data = self.jobs.get(key)
                data['plan']['replace'] = value
                db.execute("UPDATE jobs SET result=? WHERE id=?", (json.dumps(data), key))
            self.jobs.claim_phone(key)
            receipt = {"status": status, "receipts": [{"preview": "new meal"}] if status == "complete" else []}
            self.jobs.finish_phone(key, receipt)
            self.jobs.finish_phone(key, receipt)
            result = self.jobs.get(key)
            self.assertEqual(status == "complete", "Старую удали:" in result.get('notes', ''))

    def test_replacement_delete_result_message_variants(self):
        for flag in (True, False, None):
            key = self.prepare_phone(key={True: "1", False: "2", None: "3"}[flag] * 64)
            value = {"name": "Old meal", "grams": "83", "kcal": "115", "meal": "breakfast", "date": "2026-12-02", "job": "a" * 64}
            with self.jobs.connection() as db:
                data = self.jobs.get(key)
                data['plan']['replace'] = value
                db.execute("UPDATE jobs SET result=? WHERE id=?", (json.dumps(data), key))
            self.jobs.claim_phone(key)
            receipt = {"status": "complete", "receipts": [{"preview": "new meal"}]}
            if flag is not None:
                receipt['replace_deleted'] = flag
            self.jobs.finish_phone(key, receipt)
            self.jobs.finish_phone(key, receipt)
            notes = self.jobs.get(key)['notes']
            self.assertEqual(flag is True, "Старую запись удалил и сверил по дневнику: Old meal." in notes)
            self.assertEqual(flag is not True, "Старую удали:" in notes)

    def test_delete_flag_does_not_add_notice_for_uncertain_write(self):
        key = self.prepare_phone()
        self.jobs.claim_phone(key)
        self.jobs.finish_phone(key, {"status": "uncertain", "replace_deleted": True, "receipts": []})
        self.assertNotIn("Старую", self.jobs.get(key).get('notes', ''))

    def test_same_claim_token_recovers_lost_reply_and_survives_restart(self):
        key = self.prepare_phone()
        token = '12345678-1234-1234-1234-123456789abc'
        self.assertEqual(self.jobs.claim_phone(key, token)['status'], 'claimed')
        self.jobs.close()
        self.jobs = MealJobs(self.path, self.processor)
        self.assertEqual(self.jobs.claim_phone(key, token)['status'], 'claimed')
        self.assertEqual(self.jobs.claim_phone(key, 'a' * 36)['status'], 'already_started')
        self.assertEqual(self.jobs.claim_phone(key)['status'], 'already_started')
        self.assertNotIn('claim_token', self.jobs.get(key))
        self.jobs.finish_phone(key, {'status': 'failed', 'receipts': [], 'message': 'cancelled'})
        self.assertEqual(self.jobs.claim_phone(key, token)['status'], 'already_started')
        self.assertEqual(self.processor.call_count, 1)

    def test_invalid_claim_token_does_not_change_job(self):
        key = self.prepare_phone()
        for token in ['', 12, 'private-food-text']:
            with self.assertRaises(ValueError):
                self.jobs.claim_phone(key, token)
        self.assertEqual(self.jobs.get(key)['status'], 'prepared')

    def test_phone_claim_is_granted_only_once(self):
        key = self.prepare_phone()
        self.assertEqual(self.jobs.claim_phone(key)['status'], 'claimed')
        self.assertEqual(self.jobs.claim_phone(key)['status'], 'already_started')
        self.assertEqual(self.jobs.get(key)['status'], 'executing')
        self.assertEqual(self.processor.call_count, 1)

    def test_phone_receipt_is_idempotent_and_cannot_precede_claim(self):
        key = self.prepare_phone()
        receipt = {'status': 'complete', 'receipts': [{'preview': 'verified fixture'}]}
        with self.assertRaises(ValueError):
            self.jobs.finish_phone(key, receipt)
        self.jobs.claim_phone(key)
        for _ in range(2):
            self.assertEqual(self.jobs.finish_phone(key, receipt)['status'], 'accepted')
        self.assertEqual(self.jobs.get(key)['status'], 'complete')
        with self.assertRaises(ValueError):
            self.jobs.finish_phone(key, {'status': 'failed', 'message': 'overwrite'})

    def test_phone_remainder_continues_original_claim_without_model(self):
        key = self.prepare_phone()
        self.jobs.claim_phone(key)
        saved = [{'preview': 'first card'}]
        pending = {'status': 'failed', 'stage': 'before_commit', 'receipts': saved,
                   'phone_pending': True, 'attempt': 1}
        self.jobs.finish_phone(key, pending)
        self.jobs.close()
        self.jobs = MealJobs(self.path, self.processor)
        self.assertEqual(self.jobs.claim_phone(key)['status'], 'already_started')
        final = {'status': 'complete', 'receipts': saved + [{'preview': 'second card'}], 'attempt': 2}
        self.jobs.finish_phone(key, final)
        self.jobs.finish_phone(key, pending)  # delayed old receipt cannot overwrite the new one
        self.assertEqual(self.jobs.get(key)['receipts'], final['receipts'])
        self.assertEqual(self.jobs.get(key)['status'], 'complete')
        self.assertEqual(self.processor.call_count, 1)

    def test_phone_remainder_cannot_drop_verified_receipts_or_resume_after_commit(self):
        key = self.prepare_phone()
        self.jobs.claim_phone(key)
        pending = {'status': 'failed', 'stage': 'before_commit', 'receipts': [{'preview': 'first'}],
                   'phone_pending': True, 'attempt': 1}
        self.jobs.finish_phone(key, pending)
        with self.assertRaises(ValueError):
            self.jobs.finish_phone(key, {'status': 'complete', 'receipts': [{'preview': 'second'}], 'attempt': 2})
        with self.assertRaises(ValueError):
            self.jobs.finish_phone(key, {**pending, 'stage': 'after_commit'})

    def test_uncertain_card_is_not_replayed_but_later_unwritten_cards_can_finish(self):
        key = self.prepare_phone()
        self.jobs.claim_phone(key)
        self.jobs.finish_phone(key, {'status': 'uncertain', 'stage': 'after_commit', 'receipts': [],
                                    'phone_pending': True, 'attempt': 1})
        result = {'status': 'uncertain', 'stage': 'after_commit', 'receipts': [{'preview': 'later card verified'}], 'attempt': 2}
        self.jobs.finish_phone(key, result)
        self.assertEqual(self.jobs.get(key)['receipts'], result['receipts'])
        self.assertEqual(self.processor.call_count, 1)

    def test_restarted_phone_execution_never_gets_another_claim(self):
        key = self.prepare_phone()
        self.jobs.claim_phone(key)
        self.jobs.close()
        self.jobs = MealJobs(self.path, self.processor)
        self.assertEqual(self.jobs.get(key)['status'], 'uncertain')
        self.assertEqual(self.jobs.claim_phone(key)['status'], 'already_started')
        self.jobs.finish_phone(key, {'status': 'complete', 'receipts': [{'preview': 'phone cached proof'}]})
        self.assertEqual(self.jobs.get(key)['status'], 'complete')

    def test_executor_cannot_change_for_the_same_message_id(self):
        key = self.prepare_phone()
        with self.assertRaises(ValueError):
            self.jobs.submit(key, {'target': 'emulator', 'text': 'fixture'})

    def test_explicit_existing_food_uses_screen_values_without_model_macros(self):
        plan = {'meal': 'dinner', 'items': [{'query': 'Chicken roll small', 'grams': '200', 'source': 'existing'}]}
        self.assertEqual(validate_plan(plan), plan)
        plan['items'][0]['nutrition'] = {'calories': '123'}
        with self.assertRaises(ValueError):
            validate_plan(plan)


class ExecutorTests(unittest.TestCase):
    def test_uncertain_result_only_retries_reading_never_saving(self):
        executor = Emulator('unused')
        executor.instrument = Mock()
        executor.run = Mock(side_effect=[b'1', b'',
            json.dumps({'execution_id': 'e' * 64, 'status': 'uncertain', 'can_reconcile': True}).encode(),
            json.dumps({'execution_id': 'e' * 64, 'status': 'complete', 'receipts': []}).encode()])
        result = executor.log({'_execution_id': 'e' * 64})
        self.assertEqual(result['status'], 'complete')
        self.assertEqual([call.args[0] for call in executor.instrument.call_args_list], ['custom-meal', 'custom-reconcile'])

    def test_emulator_failure_evidence_is_saved_locally_and_removed_from_receipt(self):
        from test_agent_look import request
        screen = request()
        screen.pop('task')
        evidence = {'job': 'e' * 64, 'stage': 'custom_portion', 'error': 'screen failed', 'screen': screen}
        with tempfile.TemporaryDirectory() as folder:
            executor = Emulator('unused', workspace=Path(folder))
            executor.instrument = Mock()
            executor.run = Mock(side_effect=[b'1', b'', json.dumps({'execution_id': 'e' * 64,
                'status': 'failed', 'stage': 'before_commit', 'receipts': [], 'evidence': evidence}).encode()])
            result = executor.log({'_execution_id': 'e' * 64})
            self.assertNotIn('evidence', result)
            self.assertEqual(len(list((Path(folder) / 'agent-evidence').glob('*.json'))), 1)
            self.assertEqual(executor.instrument.call_count, 1)

    def test_stale_result_is_never_accepted_for_another_request(self):
        executor = Emulator('unused')
        executor.instrument = Mock()
        executor.run = Mock(side_effect=[b'1', b'', json.dumps({'execution_id': 'old', 'status': 'complete'}).encode()])
        with self.assertRaises(RuntimeError):
            executor.log({'_execution_id': 'new'})
        self.assertEqual(executor.instrument.call_count, 1)


if __name__ == '__main__':
    unittest.main()
