import base64
from pathlib import Path
import tempfile
import unittest

from meal_thread import CONTEXT_SECONDS, IDLE_SECONDS, IMAGE_SECONDS, MealThreads


class ChatHistory(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.images = Path(directory.name) / "images"
        self.store = MealThreads(Path(directory.name) / "threads.sqlite", self.images)
        self.photo = {"media_type": "image/png", "data": base64.b64encode(b"label").decode()}

    def test_every_closed_state_preserves_turns_voice_and_images_until_cleanup(self):
        for state in ("cancelled", "prepared", "logged", "failed", "uncertain", "expired"):
            thread = self.store.open_thread(1000)
            self.store.add_turn(thread, "user", state, "БЖУ на 100 г", [self.photo], now=1001)
            self.store.add_turn(thread, "bot", "ответ " + state, now=1002)
            self.store.set_draft(thread, {"items": []})
            self.store.close(thread, state, now=1003)
            self.assertIsNone(self.store.draft(thread))
            self.assertEqual(self.store.turns(thread)[0]["images"][0]["data"], self.photo["data"])
        earlier = self.store.earlier_turns(1004)
        self.assertEqual(len(earlier), 12)
        self.assertEqual(sum(len(turn["images"]) for turn in earlier), 6)
        self.assertTrue(all(turn["voice"] == "БЖУ на 100 г" for turn in earlier if turn["role"] == "user"))
        self.store.cleanup(1001 + IMAGE_SECONDS + 1)
        self.assertEqual(list(self.images.iterdir()), [])
        self.assertEqual(self.store.turns(thread)[0]["images"], [])

    def test_cancel_keeps_history_on_disk_and_excludes_the_open_thread(self):
        thread = self.store.open_thread(1000)
        self.store.add_turn(thread, "user", "этикетка", images=[self.photo], now=1001)
        self.store.set_draft(thread, {"items": []})
        self.assertTrue(self.store.cancel(1002))
        self.assertFalse(self.store.cancel(1003))
        current = self.store.open_thread(1003)
        self.store.add_turn(current, "user", "новое", now=1004)
        restored = MealThreads(self.store.path, self.images)
        earlier = restored.earlier_turns(1005)
        self.assertEqual([turn["text"] for turn in earlier], ["этикетка"])
        self.assertEqual(earlier[0]["images"][0]["data"], self.photo["data"])
        self.assertIsNone(restored.draft(thread))

    def test_day_window_and_oldest_first_order(self):
        for text, opened, closed in (("second", 1100, 1200), ("first", 1000, 1300)):
            thread = self.store.open_thread(opened)
            self.store.add_turn(thread, "user", text, images=[self.photo], now=opened)
            self.store.close(thread, "cancelled", now=closed)
        self.assertEqual([turn["text"] for turn in self.store.earlier_turns(1301)], ["first", "second"])
        self.assertEqual(len(self.store.earlier_turns(1200 + CONTEXT_SECONDS)), 2)
        self.assertEqual([turn["text"] for turn in self.store.earlier_turns(1201 + CONTEXT_SECONDS)], ["first"])
        self.assertEqual(self.store.earlier_turns(1301 + CONTEXT_SECONDS), [])
        self.assertEqual(len(list(self.images.iterdir())), 2)

    def test_reopened_thread_is_no_longer_repeated_in_earlier_history(self):
        thread = self.store.open_thread(1000)
        self.store.add_turn(thread, "user", "этикетка", images=[self.photo], now=1001)
        self.store.close(thread, "prepared", now=1002, job="j", meal={"plan": {"items": []}})
        self.assertEqual(len(self.store.earlier_turns(1003)), 1)
        self.assertEqual(self.store.reopen("j", "не записалось", now=1004), thread)
        self.assertEqual(self.store.earlier_turns(1005), [])
        self.assertEqual(self.store.turns(thread)[0]["images"][0]["data"], self.photo["data"])
