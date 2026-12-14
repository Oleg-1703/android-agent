import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import threading
import unittest
from unittest.mock import patch

import brain
import captain_chat

SPEC = importlib.util.spec_from_file_location("chat_answer", Path(__file__).parent / "tools" / "chat-answer.py")
chat_answer = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(chat_answer)
ANSWER = {"kind": "chat", "reply": "Жду фото", "meal": None}


class CaptainChat(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.cwd = Path(directory.name)
        self.request = {"prompt": "Весь промпт\nНовая строка", "schema": brain.build_schema(False),
                        "system": "System", "image_paths": []}

    def assert_clean(self):
        for directory in ("chat-inbox", "chat-outbox"):
            self.assertEqual(list((self.cwd / directory).iterdir()), [])

    def test_thread_reply_atomic_request_images_and_tmux_commands(self):
        picture = self.cwd / "photo.png"
        picture.write_bytes(b"image")
        self.request["image_paths"] = [picture]
        calls, errors, workers = [], [], []

        def publish():
            try:
                inbox = next((self.cwd / "chat-inbox").glob("*.json"))
                request = json.loads(inbox.read_text(encoding="utf-8"))
                self.assertEqual(request, {**self.request, "image_paths": [str(picture.resolve())], "id": inbox.stem})
                captain_chat.atomic_json(self.cwd / "chat-outbox" / inbox.name, ANSWER)
            except BaseException as error:
                errors.append(error)

        def send(command):
            calls.append(command)
            if command[-1] == "Enter":
                worker = threading.Thread(target=publish)
                workers.append(worker)
                worker.start()
            return subprocess.CompletedProcess(command, 0)

        self.assertEqual(captain_chat.ask(self.cwd, self.request, wait_s=0.2, send=send), ANSWER)
        for worker in workers:
            worker.join()
        self.assertEqual(errors, [])
        base = ["wsl.exe", "-e", "tmux", "send-keys", "-t", "captain-android-agent"]
        self.assertEqual(calls[0][:-2], base)
        self.assertEqual(calls[0][-2], "-l")
        self.assertTrue(calls[0][-1].isascii())
        self.assertNotIn("\n", calls[0][-1])
        self.assertIn("chat-answer ", calls[0][-1])
        self.assertEqual(calls[1], base + ["Enter"])
        self.assert_clean()

    def test_timeout_and_incomplete_json_are_cleaned(self):
        def send(command):
            if command[-1] == "Enter":
                inbox = next((self.cwd / "chat-inbox").glob("*.json"))
                (self.cwd / "chat-outbox" / inbox.name).write_text("{", encoding="utf-8")
            return 0

        self.assertIsNone(captain_chat.ask(self.cwd, self.request, wait_s=0.01, send=send))
        self.assert_clean()

    def test_missing_tmux_returns_immediately_without_enter(self):
        calls = []

        def send(command):
            calls.append(command)
            return 1

        self.assertIsNone(captain_chat.ask(self.cwd, self.request, send=send))
        self.assertEqual(len(calls), 1)
        self.assert_clean()

    def test_default_send_missing_executable_and_io_race(self):
        with patch.object(captain_chat.subprocess, "run", side_effect=FileNotFoundError):
            self.assertIsNone(captain_chat.ask(self.cwd, self.request))
        self.assert_clean()
        with patch.object(captain_chat, "atomic_json", side_effect=PermissionError):
            self.assertIsNone(captain_chat.ask(self.cwd, self.request, send=lambda _: self.fail("must not send")))
        self.assert_clean()

    def test_missing_image_does_not_notify_captain(self):
        self.request["image_paths"] = [self.cwd / "missing.png"]
        self.assertIsNone(captain_chat.ask(self.cwd, self.request, send=lambda _: self.fail("must not send")))
        self.assert_clean()

    def test_windows_wsl_path_and_ascii_escape(self):
        self.assertEqual(captain_chat.wsl_path(r"C:\Users\Oleg\Всё\x.json"), "/mnt/c/Users/Oleg/Всё/x.json")


class ChatAnswer(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.cwd = Path(directory.name)
        self.inbox = self.cwd / "chat-inbox" / "123-abcd.json"
        self.inbox.parent.mkdir()
        self.inbox.write_text(json.dumps({"schema": brain.build_schema(False)}), encoding="utf-8")
        self.outbox = self.cwd / "chat-outbox" / self.inbox.name
        patcher = patch.dict(os.environ, {"AA_CHAT_DIR": str(self.cwd)})
        patcher.start()
        self.addCleanup(patcher.stop)

    def run_answer(self, answer, file=False):
        stderr = io.StringIO()
        args = [self.inbox.stem]
        if file:
            path = self.cwd / "answer.json"
            path.write_text(json.dumps(answer), encoding="utf-8")
            args.append(str(path))
        with patch("sys.stdin", io.StringIO(json.dumps(answer))), contextlib.redirect_stderr(stderr):
            return chat_answer.main(args), stderr.getvalue()

    def test_valid_stdin_and_file(self):
        for file in (False, True):
            self.assertEqual(self.run_answer(ANSWER, file=file), (0, ""))
            self.assertEqual(json.loads(self.outbox.read_text(encoding="utf-8")), ANSWER)
            self.outbox.unlink()
        self.assertEqual(list(self.outbox.parent.glob("*.tmp")), [])

    def test_invalid_schema_writes_nothing(self):
        for answer in ([], {"kind": "unknown", "reply": "", "meal": None},
                       {"kind": "chat", "meal": None}, {**ANSWER, "reply": 5},
                       {**ANSWER, "reply": "a" * 1501}, {**ANSWER, "unexpected": True},
                       {**ANSWER, "meal": {"date": "2026-12-15", "meal": "lunch", "items": [
                           {"query": "test", "nutrition": {"basis_grams": "oops"}}]}}):
            code, error = self.run_answer(answer)
            self.assertEqual(code, 1)
            self.assertTrue(error)
            self.assertFalse(self.outbox.exists())

    def test_expired_and_path_traversal_requests_are_refused(self):
        self.inbox.unlink()
        self.assertEqual(self.run_answer(ANSWER)[0], 1)
        with contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(chat_answer.main(["../123-abcd"]), 1)
        self.assertFalse(self.outbox.exists())


if __name__ == "__main__":
    unittest.main()
