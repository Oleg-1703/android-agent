import http.client
import json
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import patch

import brain
from commands import Commands, MAX_PENDING, local_request


def screen():
    return {"package": "other.app", "ts": 1234.0, "truncated": False, "screen": None, "reason": "other_app"}


class QueueTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.now = 1000
        self.path = Path(self.directory.name) / "commands.sqlite"
        self.queue = Commands(self.path, lambda: self.now)
        self.key = self.queue.enqueue("phone-a", {"kind": "observe", "ttl": 300})["id"]

    def finish(self, gen=1, pairing="phone-a", value=None):
        return self.queue.result(pairing, {"id": self.key, "lease_gen": gen, "screen": value or screen()})

    def test_durable_lease_redelivery_stale_and_idempotent(self):
        self.assertEqual(self.queue.next("phone-a", 0)["lease_gen"], 1)
        self.assertIsNone(self.queue.next("phone-a", 0))
        self.now += 60
        self.queue = Commands(self.path, lambda: self.now)
        self.assertEqual(self.queue.next("phone-a", 0)["lease_gen"], 2)
        with self.assertRaises(LookupError):
            self.finish(1)
        result = self.finish(2)
        self.assertEqual(result["status"], "complete")
        self.assertEqual(self.finish(2, value={**screen(), "package": "changed"}), result)
        self.now += 500
        self.assertEqual(self.finish(2), result)
        self.assertIsNone(self.queue.next("phone-a", 0))

    def test_other_pairing_unknown_and_unleased(self):
        with self.assertRaises(LookupError):
            self.finish(0)
        self.queue.next("phone-a", 0)
        self.assertIsNone(self.queue.next("phone-b", 0))
        self.assertIsNone(self.queue.get("phone-b", self.key))
        with self.assertRaises(LookupError):
            self.finish(pairing="phone-b")
        self.key = "f" * 32
        with self.assertRaises(LookupError):
            self.finish()

    def test_stale_owner_and_lease_precede_screen_validation(self):
        self.queue.next("phone-a", 0)
        for pairing, gen in (("phone-b", 1), ("phone-a", 0)):
            for value in ({}, {**screen(), "package": "x" * 180001}):
                with self.assertRaises(LookupError):
                    self.queue.result(pairing, {"id": self.key, "lease_gen": gen, "screen": value})
        self.now += 60
        with self.assertRaises(LookupError):
            self.queue.result("phone-a", {"id": self.key, "lease_gen": 1})

    def test_queue_cap_includes_leased_and_all_pairings(self):
        self.queue.next("phone-a", 0)
        for _ in range(MAX_PENDING - 1):
            self.queue.enqueue("phone-b", {"kind": "observe"})
        with self.assertRaisesRegex(ValueError, "queue_full"):
            self.queue.enqueue("phone-c", {"kind": "observe"})
        self.finish()
        self.queue.enqueue("phone-c", {"kind": "observe"})

    def test_cap_is_atomic_under_concurrent_enqueue(self):
        for _ in range(MAX_PENDING - 2):
            self.queue.enqueue("phone-a", {"kind": "observe"})
        results = []
        def enqueue():
            try:
                Commands(self.path, lambda: self.now).enqueue("phone-b", {"kind": "observe"})
                results.append(True)
            except ValueError:
                results.append(False)
        threads = [threading.Thread(target=enqueue) for _ in range(4)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join()
        self.assertEqual(sum(results), 1)

    def test_retention_purges_complete_and_timeout_but_keeps_fresh_rows(self):
        self.queue.next("phone-a", 0)
        self.now += 10
        self.finish()
        expired = self.queue.enqueue("phone-b", {"kind": "observe", "ttl": 1})["id"]
        self.now += 3600
        self.assertIsNotNone(self.queue.get("phone-a", self.key))
        self.now += 2
        fresh = self.queue.enqueue("phone-a", {"kind": "observe", "ttl": 3600})["id"]
        self.assertIsNone(self.queue.get("phone-a", self.key))
        self.assertIsNone(self.queue.get("phone-b", expired))
        self.assertEqual(self.queue.get("phone-a", fresh)["status"], "queued")

    def test_idle_server_periodically_purges_screen_text(self):
        self.queue.next("phone-a", 0)
        self.finish()
        self.now += 3601
        class Server:
            commands = self.queue
            draft_lock = threading.Lock()
            drafts = {}
        server = Server()
        brain.BrainServer.service_actions(server)
        with self.queue.connect() as db:
            self.assertEqual(db.execute("SELECT COUNT(*) FROM commands").fetchone()[0], 0)

    def test_deadline_and_expired_lease(self):
        self.queue.next("phone-a", 0)
        self.now += 61
        with self.assertRaises(LookupError):
            self.finish()
        self.now += 240
        with patch("commands.telemetry.emit") as emit:
            self.assertIsNone(self.queue.next("phone-a", 0))
            self.assertEqual(self.queue.get("phone-a", self.key)["status"], "timeout")
            emit.assert_called_once()
            self.assertEqual(emit.call_args.args[0], "command_timeout")
        with self.assertRaises(LookupError):
            self.finish()

    def test_size_cap_and_other_app_tree_refused(self):
        self.queue.next("phone-a", 0)
        for value in ({**screen(), "screen": {"nodes": []}}, {**screen(), "package": "x" * 180001},
                      {**screen(), "ts": float("nan")}, {**screen(), "truncated": 1}):
            with self.assertRaises(ValueError):
                self.finish(value=value)
        self.assertEqual(self.queue.get("phone-a", self.key)["status"], "leased")

    def test_sanitized_tree_and_events_without_text(self):
        self.queue.next("phone-a", 0)
        tree = {"package": "com.fatsecret.android", "size": [100, 100], "nodes": [], "truncated": False}
        with patch("commands.telemetry.emit") as emit:
            self.finish(value={**screen(), "package": tree["package"], "screen": tree, "reason": "ok"})
            self.assertNotIn("screen", str(emit.call_args))
        for kind in ("tap", "act", "write"):
            with self.assertRaises(ValueError):
                self.queue.enqueue("phone-a", {"kind": kind})

    def test_concurrent_claim_has_one_winner(self):
        results = []
        threads = [threading.Thread(target=lambda: results.append(self.queue.next("phone-a", 0))) for _ in range(6)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        self.assertEqual(sum(x is not None for x in results), 1)

    def test_loopback_rejects_tunnel_and_remote(self):
        self.assertTrue(local_request("127.0.0.1", {"Host": "127.0.0.1:8766"}))
        for peer, headers in (("10.0.0.1", {"Host": "127.0.0.1"}),
                              ("127.0.0.1", {"Host": "tunnel.example"}),
                              ("127.0.0.1", {"Host": "127.0.0.1", "CF-Connecting-IP": "1.2.3.4"}),
                              ("127.0.0.1", {"Host": "127.0.0.1", "X-Forwarded-For": "1.2.3.4"})):
            self.assertFalse(local_request(peer, headers))


class TransportTests(unittest.TestCase):
    def test_authenticated_enqueue_poll_result_get(self):
        with tempfile.TemporaryDirectory() as directory:
            server = brain.BrainServer(("127.0.0.1", 0), {"pairing_token": "test-token"}, "unused", Path(directory))
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            def request(method, path, body=None, extra=None):
                connection = http.client.HTTPConnection(*server.server_address, timeout=3)
                connection.request(method, path, json.dumps(body) if body is not None else None,
                                   {"Authorization": "Bearer test-token", **(extra or {})})
                response = connection.getresponse()
                value = response.status, json.loads(response.read())
                connection.close()
                return value
            try:
                self.assertEqual(request("POST", "/v1/commands/enqueue", {"kind": "observe"}, {"CF-Ray": "tunnel"})[0], 403)
                self.assertEqual(request("POST", "/v1/commands/enqueue", {"kind": "observe"}, {"Authorization": "Bearer other"})[0], 401)
                status, command = request("POST", "/v1/commands/enqueue", {"kind": "observe"})
                self.assertEqual(status, 200)
                key = command["id"]
                status, lease = request("GET", "/v1/commands/next")
                self.assertEqual(lease["command"]["id"], key)
                body = {"id": key, "lease_gen": 1, "screen": screen()}
                self.assertEqual(request("POST", "/v1/commands/result", {**body, "screen": {**screen(), "package": "x" * 200000}})[0], 400)
                self.assertEqual(request("POST", "/v1/commands/result", {**body, "lease_gen": 0, "screen": {}})[0], 409)
                self.assertEqual(request("POST", "/v1/commands/result", {**body, "lease_gen": 0, "screen": {**screen(), "package": "x" * 180001}})[0], 409)
                status, saved = request("POST", "/v1/commands/result", body)
                self.assertEqual(status, 200)
                self.assertEqual(request("POST", "/v1/commands/result", body)[1], saved)
                self.assertEqual(request("GET", "/v1/commands/" + key)[1], saved)
                self.assertEqual(request("POST", "/v1/commands/result", {**body, "lease_gen": 2})[0], 409)
                server.config["pairing_token"] = "replacement-token"
                self.assertEqual(request("GET", "/v1/commands/" + key)[0], 401)
                auth = {"Authorization": "Bearer replacement-token"}
                self.assertEqual(request("GET", "/v1/commands/" + key, extra=auth)[0], 404)
                self.assertEqual(request("POST", "/v1/commands/result", body, auth)[0], 409)
            finally:
                server.shutdown()
                server.server_close()
                thread.join()
