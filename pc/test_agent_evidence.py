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

    def test_invalid_package_metadata_and_bounds_rejected(self):
        for update in ({"job": "../escape"}, {"stage": "private screen text"}, {"error": "x" * 701},
                       {"screen": {**self.body()["screen"], "package": "keyboard"}}):
            with self.subTest(update=update), tempfile.TemporaryDirectory() as folder, self.assertRaises(ValueError):
                agent_evidence.save({**self.body(), **update}, folder)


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

    def test_local_pending_and_cancel_receipts_never_reopen_a_pc_draft(self):
        with patch.object(self.server.threads, "try_reopen") as reopen:
            for pending in (True, False):
                self.assertEqual(self.server.on_phone_receipt("a" * 64,
                    {"status": "failed", "stage": "before_commit", "phone_pending": pending, "attempt": 2}), {})
            reopen.assert_not_called()
