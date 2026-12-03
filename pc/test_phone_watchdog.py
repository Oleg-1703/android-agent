import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

import phone_watchdog as pw
import tunnel_publish as tp


class PhoneWatchdogTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.state = Path(self.tmp.name)
        (self.state / "telegram.json").write_text(json.dumps({"mcpServers": {"telegram": {"env": {
            "TELEGRAM_BOT_TOKEN": "123:fake", "TELEGRAM_CHAT_ID": "7"}}}}))
        self.tele = Mock()
        self.count = 1
        self.calls = []

    def http(self, request, timeout):
        import io
        method = request.full_url.rsplit("/", 1)[1]
        self.calls.append((method, json.loads(request.data)))
        return io.StringIO(json.dumps({"ok": True, "result": {"pending_update_count": self.count}}))

    def tick(self):
        with patch.object(tp.urllib.request, "urlopen", side_effect=self.http):
            pw.tick(self.state, self.tele)

    def alerts(self):
        return [payload for method, payload in self.calls if method == "sendMessage"]

    def test_two_ticks_once_and_rearm_only_on_zero(self):
        self.tick()
        self.assertEqual(self.alerts(), [])
        self.tick(); self.tick()
        self.assertEqual(self.alerts(), [{"chat_id": "7", "text": pw.MESSAGE}])
        (self.state / "phone-contact").touch()
        self.tick(); self.tick()
        self.assertEqual(len(self.alerts()), 1)
        self.count = 0
        self.tick()
        self.count = 3
        self.tick(); self.tick()
        self.assertEqual(len(self.alerts()), 2)
        self.tele.emit.assert_any_call("phone_not_polling", n={"pending_update_count": 3})
        self.assertTrue(all(method in {"getWebhookInfo", "sendMessage"} for method, _ in self.calls))

    def test_phone_contact_breaks_consecutive_pair(self):
        self.tick()
        (self.state / "phone-contact").touch()
        self.tick()
        self.assertEqual(self.alerts(), [])
        self.tick()
        self.assertEqual(len(self.alerts()), 1)

    def test_failed_check_breaks_pair_and_never_exposes_error_text(self):
        self.tick()
        with patch.object(tp.urllib.request, "urlopen", side_effect=OSError("SECRET URL")):
            pw.tick(self.state, self.tele)
        self.tick()
        self.assertEqual(self.alerts(), [])
        self.tick()
        self.assertEqual(len(self.alerts()), 1)
        self.assertNotIn("SECRET", str(self.tele.mock_calls))

    def test_uncertain_send_is_not_retried(self):
        self.tick()
        def fail_send(request, timeout):
            if request.full_url.endswith("/sendMessage"):
                self.http(request, timeout)
                raise OSError("uncertain")
            return self.http(request, timeout)
        with patch.object(tp.urllib.request, "urlopen", side_effect=fail_send):
            pw.tick(self.state, self.tele)
        self.tick(); self.tick()
        self.assertEqual(len(self.alerts()), 1)

    def test_no_fallback_to_another_bot(self):
        (self.state / "telegram.json").unlink()
        with patch.object(tp.urllib.request, "urlopen") as http:
            pw.tick(self.state, self.tele)
        http.assert_not_called()

    def test_empty_queue_and_invalid_response_do_not_alert(self):
        self.count = 0
        self.tick(); self.tick()
        self.assertEqual(self.alerts(), [])
        self.count = -1
        self.tick(); self.tick()
        self.assertEqual(self.alerts(), [])
        self.tele.emit.assert_any_call("phone_poll_check", ok=False, err_class="ValueError")

    def test_damaged_record_does_not_disable_the_check(self):
        for damaged in ("", "{broken", "[1]"):
            (self.state / "phone-watchdog.json").write_text(damaged)
            self.calls.clear()
            self.tick(); self.tick()
            self.assertEqual(len(self.alerts()), 1, damaged)

    def test_only_authenticated_requests_mark_phone_contact(self):
        import brain
        from types import SimpleNamespace
        server = SimpleNamespace(cwd=self.state / "empty-workspace", config={"pairing_token": "fake-pairing"})
        handler = SimpleNamespace(server=server, headers={"Authorization": "Bearer wrong"})
        self.assertFalse(brain.Handler.authorized(handler))
        self.assertFalse((self.state / "phone-contact").exists())
        handler.headers["Authorization"] = "Bearer fake-pairing"
        self.assertTrue(brain.Handler.authorized(handler))
        self.assertTrue((self.state / "phone-contact").exists())
