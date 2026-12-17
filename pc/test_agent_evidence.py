import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import agent_evidence
from test_agent_look import request


class EvidenceTests(unittest.TestCase):
    def body(self):
        screen = request()
        screen.pop("task")
        return {"job": "a" * 64, "stage": "portion_preview", "error": "screen failed", "screen": screen}

    @patch.object(agent_evidence.telemetry, "emit")
    def test_retains_newest_50_and_telemetry_has_no_screen_or_error(self, emit):
        with tempfile.TemporaryDirectory() as folder:
            for _ in range(52):
                agent_evidence.save(self.body(), folder)
            paths = list((Path(folder) / "agent-evidence").glob("*.json"))
            self.assertEqual(len(paths), 50)
            self.assertEqual(json.loads(paths[0].read_text(encoding="utf-8")), self.body())
        self.assertRegex(emit.call_args.kwargs["req"], agent_evidence.telemetry.REQ_RE)  # a longer id is dropped
        self.assertNotIn("screen failed", str(emit.call_args))
        self.assertNotIn("TextView", str(emit.call_args))

    @patch.object(agent_evidence.telemetry, "emit")
    def test_failure_wakes_developer_once_and_retries_after_a_failed_wake(self, emit):
        with tempfile.TemporaryDirectory() as folder:
            body = self.body()
            path = agent_evidence.save(body, folder)
            calls, codes = [], [1, 0, 0]

            def runner(command, **kwargs):
                calls.append(command)
                return type("R", (), {"returncode": codes[len(calls) - 1]})()

            self.assertFalse(agent_evidence.escalate(path, body, [], runner, now=1000))
            self.assertFalse(agent_evidence.escalate(path, body, ["wake"], runner, now=1000))
            self.assertTrue(agent_evidence.escalate(path, body, ["wake"], runner, now=1001))
            self.assertFalse(agent_evidence.escalate(path, body, ["wake"], runner, now=1002))
            self.assertTrue(agent_evidence.escalate(path, body, ["wake"], runner, now=1001 + 1800))
            self.assertEqual(len(calls), 3)
            self.assertIn(path.name, calls[0][-1])
            self.assertNotIn(body["error"], calls[0][-1])

    def test_invalid_package_metadata_and_bounds_rejected(self):
        for update in ({"job": "../escape"}, {"stage": "private screen text"}, {"error": "x" * 701},
                       {"screen": {**self.body()["screen"], "package": "keyboard"}}):
            with self.subTest(update=update), tempfile.TemporaryDirectory() as folder, self.assertRaises(ValueError):
                agent_evidence.save({**self.body(), **update}, folder)


    @patch.object(agent_evidence.telemetry, "emit")
    def test_diary_saved_only_as_local_evidence(self, emit):
        snapshot = {"date": "2026-11-29", "meal": "lunch", "complete": True, "truncated": False,
                    "entries": [{"name": "private food", "portion": "200 g", "calories": "300"}]}
        diary = {"before": snapshot, "after": snapshot, "preview": "private preview"}
        body = {**self.body(), "diary": diary}
        with tempfile.TemporaryDirectory() as folder:
            agent_evidence.save(body, folder)
            saved = next((Path(folder) / "agent-evidence").glob("*.json"))
            self.assertEqual(json.loads(saved.read_text(encoding="utf-8"))["diary"], diary)
        self.assertNotIn("private", str(emit.call_args))
        self.assertNotIn("diary", emit.call_args.kwargs)
        with tempfile.TemporaryDirectory() as folder:
            agent_evidence.save({**body, "diary": {**diary, "after": None}}, folder)

    def test_diary_bounds_and_types_rejected(self):
        snapshot = {"date": "2026-11-29", "meal": "lunch", "complete": True, "truncated": False, "entries": []}
        diary = {"before": snapshot, "after": snapshot, "preview": "expected"}
        invalid = [None, {}, {**diary, "preview": "x" * 1001}, {**diary, "extra": "secret"}]
        for update in ({"entries": [{}] * 21}, {"complete": 1}, {"date": "x" * 33},
                       {"entries": [{"name": "x" * 61, "portion": "1 g", "calories": "1"}]},
                       {"entries": [{"name": "x", "portion": "x" * 81, "calories": "1"}]},
                       {"entries": [{"name": "x", "portion": "1 g", "calories": "x" * 25}]}):
            invalid.append({**diary, "after": {**snapshot, **update}})
        for value in invalid:
            with self.subTest(value=value), tempfile.TemporaryDirectory() as folder, self.assertRaises(ValueError):
                agent_evidence.save({**self.body(), "diary": value}, folder)


class EvidenceEndpointTests(unittest.TestCase):
    from test_brain import BrainTests
    setUp = BrainTests.setUp
    tearDown = BrainTests.tearDown
    post = BrainTests.post

    def test_paired_endpoint_rejects_unauthorized_and_oversized_without_model(self):
        with patch("agent_look.Decider") as model:
            body = EvidenceTests().body()
            self.assertEqual(self.post(body, token="wrong", path="/v1/agent/evidence")[0], 401)
            self.assertEqual(self.post({**body, "error": "x" * 180001}, path="/v1/agent/evidence")[0], 400)
            self.assertEqual(self.post(body, path="/v1/agent/evidence")[0], 200)
            model.assert_not_called()

    def test_endpoint_accepts_bounded_diary_and_rejects_extra_fields(self):
        body = EvidenceTests().body()
        snapshot = {"date": "2026-11-29", "meal": "dinner", "complete": True, "truncated": False, "entries": []}
        diary = {"before": snapshot, "after": None, "preview": "expected"}
        self.assertEqual(self.post({**body, "diary": diary}, path="/v1/agent/evidence")[0], 200)
        self.assertEqual(self.post({**body, "diary": {**diary, "extra": "text"}}, path="/v1/agent/evidence")[0], 400)

    def test_local_pending_and_cancel_receipts_never_reopen_a_pc_draft(self):
        with patch.object(self.server.threads, "try_reopen") as reopen:
            for pending in (True, False):
                self.assertEqual(self.server.on_phone_receipt("a" * 64,
                    {"status": "failed", "stage": "before_commit", "phone_pending": pending, "attempt": 2}), {})
            reopen.assert_not_called()
