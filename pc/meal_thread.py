"""Local meal threads with continuous chat history and images retained for 24 hours.

Closing a thread drops its draft, while recent closed threads remain available as model context.
"""
from __future__ import annotations

from contextlib import contextmanager
import base64
import json
from pathlib import Path
import sqlite3
import threading
import time
import uuid

import telemetry

IDLE_SECONDS = 3 * 3600
CONTEXT_SECONDS = 24 * 3600  # what he said earlier today stays valid context
IMAGE_SECONDS = 24 * 3600
MAX_IMAGES = 10
EXTENSION = {"image/jpeg": "jpg", "image/png": "png"}


class MealThreads:
    def __init__(self, path, image_dir):
        self.path, self.image_dir = Path(path), Path(image_dir)
        self.lock = threading.RLock()
        self.image_dir.mkdir(parents=True, exist_ok=True)
        with self.connection() as db:
            db.execute("CREATE TABLE IF NOT EXISTS threads (id INTEGER PRIMARY KEY AUTOINCREMENT, opened REAL NOT NULL, "
                       "closed REAL, state TEXT NOT NULL, draft TEXT, job TEXT, meal TEXT)")
            db.execute("CREATE TABLE IF NOT EXISTS turns (id INTEGER PRIMARY KEY AUTOINCREMENT, thread INTEGER NOT NULL, "
                       "role TEXT NOT NULL, ts REAL NOT NULL, text TEXT NOT NULL, voice TEXT NOT NULL, images TEXT NOT NULL)")

    @contextmanager
    def connection(self):
        db = sqlite3.connect(self.path, timeout=10)
        try:
            with db:
                yield db
        finally:
            db.close()

    # lifecycle
    def open_thread(self, now=None):
        """Id of the open thread, creating it when none is open. A thread idle for 3 h is closed first."""
        now = time.time() if now is None else now
        with self.lock, self.connection() as db:
            row = db.execute("SELECT id FROM threads WHERE state='open' ORDER BY id DESC LIMIT 1").fetchone()
            if row:
                last = db.execute("SELECT max(ts) FROM turns WHERE thread=?", (row[0],)).fetchone()[0]
                opened = db.execute("SELECT opened FROM threads WHERE id=?", (row[0],)).fetchone()[0]
                if now - (last or opened) <= IDLE_SECONDS:
                    return row[0]
                self._close(db, row[0], "expired", now)
            return db.execute("INSERT INTO threads (opened, state) VALUES (?, 'open')", (now,)).lastrowid

    def _close(self, db, thread, state, now, job=None, meal=None):
        user_turns = db.execute("SELECT count(*) FROM turns WHERE thread=? AND role='user'", (thread,)).fetchone()[0]
        telemetry.emit("thread_close", thread=thread, flags={"reason": state}, n={"user_turns": user_turns})
        db.execute("UPDATE threads SET state=?, closed=?, draft=NULL, job=?, meal=? WHERE id=?",
                   (state, now, job, json.dumps(meal, ensure_ascii=False) if meal else None, thread))

    def close(self, thread, state, now=None, job=None, meal=None):
        with self.lock, self.connection() as db:
            self._close(db, thread, state, time.time() if now is None else now, job, meal)

    def cancel(self, now=None):
        """Drop the open draft, preserving chat history. True when a draft was waiting."""
        with self.lock, self.connection() as db:
            row = db.execute("SELECT id, draft FROM threads WHERE state='open' ORDER BY id DESC LIMIT 1").fetchone()
            if not row:
                return False
            self._close(db, row[0], "cancelled", time.time() if now is None else now)
            return row[1] is not None

    # content
    def add_turn(self, thread, role, text="", voice="", images=(), now=None):
        """images: [{'media_type', 'data' (base64)}] of the user; saved under image_dir."""
        names = []
        for value in images:
            name = f"t{thread}-{uuid.uuid4().hex}.{EXTENSION.get(value.get('media_type'), 'jpg')}"
            (self.image_dir / name).write_bytes(base64.b64decode(value["data"]))
            names.append(name)
        with self.lock, self.connection() as db:
            db.execute("INSERT INTO turns (thread, role, ts, text, voice, images) VALUES (?,?,?,?,?,?)",
                       (thread, role, time.time() if now is None else now, text, voice, json.dumps(names)))

    def turns(self, thread):
        """Ordered turns: {role, ts, text, voice, images: [{'media_type', 'data'}]}."""
        with self.connection() as db:
            rows = db.execute("SELECT role, ts, text, voice, images FROM turns WHERE thread=? ORDER BY id", (thread,)).fetchall()
        return self._read_turns(rows)

    def earlier_turns(self, now=None):
        """Turns of all threads closed in the last 24 h, oldest first, excluding the open dialog."""
        now = time.time() if now is None else now
        with self.connection() as db:
            rows = db.execute("SELECT t.role, t.ts, t.text, t.voice, t.images FROM turns t "
                              "JOIN threads h ON h.id=t.thread WHERE h.state!='open' AND h.closed>=? "
                              "ORDER BY t.ts, t.id", (now - CONTEXT_SECONDS,)).fetchall()
        return self._read_turns(rows)

    def _read_turns(self, rows):
        out = []
        for role, ts, text, voice, raw in rows:
            images = []
            for name in json.loads(raw):
                path = self.image_dir / name
                if path.is_file():
                    images.append({"type": "base64", "media_type": "image/png" if name.endswith(".png") else "image/jpeg",
                                   "data": base64.b64encode(path.read_bytes()).decode()})
            out.append({"role": role, "ts": ts, "text": text, "voice": voice, "images": images})
        return out

    def draft(self, thread):
        with self.connection() as db:
            row = db.execute("SELECT draft FROM threads WHERE id=?", (thread,)).fetchone()
        return json.loads(row[0]) if row and row[0] else None

    def set_draft(self, thread, plan):
        with self.lock, self.connection() as db:
            db.execute("UPDATE threads SET draft=? WHERE id=?", (json.dumps(plan, ensure_ascii=False), thread))

    # closed meals
    def closed_meals(self, now=None, hours=6, job_state=None, job_result=None):
        """Meals handed to the executor in the last `hours`, newest first, with their state.

        job_state(job_key) -> 'complete'|'uncertain'|'failed'|other: resolves a prepared meal lazily. state is
        'written' | 'uncertain' | 'failed' (nothing was saved) | 'pending'. The model must see failed and uncertain meals,
        so that "продолжи" after a stop never meets an empty dialog."""
        now = time.time() if now is None else now
        with self.lock, self.connection() as db:
            rows = db.execute("SELECT id, closed, state, job, meal FROM threads WHERE state IN ('prepared','logged','uncertain','failed') "
                              "AND closed>? ORDER BY closed DESC", (now - hours * 3600,)).fetchall()
            out = []
            for thread, closed, state, job, meal in rows:
                resolved = None
                if state == "prepared" and job and job_state:
                    resolved = job_state(job)
                    if resolved == "complete":
                        state = "logged"
                    elif resolved == "uncertain":
                        state = "uncertain"
                    elif resolved == "failed":
                        state = "failed"
                    if state != "prepared":
                        db.execute("UPDATE threads SET state=? WHERE id=?", (state, thread))
                data = json.loads(meal) if meal else {}
                result = (job_result(job) or {}) if job and job_result else {}
                # A preview starts with "<name>: <grams> g"; the name itself may contain a colon ("Обед: A + B").
                written = [receipt.get("preview", "").split("\n", 1)[0].rsplit(":", 1)[0].strip() for receipt in result.get("receipts", [])]
                items = data.get("plan", {}).get("items", data.get("items", []))
                out.append({"closed": closed, "meal": data.get("meal", "other"), "date": data.get("plan", {}).get("date"), "items": items,
                            "written_names": [name for name in written if name], "job": job, "receipts": result.get("receipts", []),
                            "state": "queued" if state == "prepared" and resolved == "prepared" and now - closed > 90 else
                            {"logged": "written", "uncertain": "uncertain", "failed": "failed"}.get(state, "pending")})
        return out

    def reopen(self, job, text, now=None):
        return self.try_reopen(job, text, now)[0]

    def try_reopen(self, job, text, now=None):
        """The executor saved nothing for `job`: the meal thread is open again with the confirmed plan as its draft.

        Turns are kept and `text` is added as a bot turn. Idempotent: once reopened the thread no longer carries the job.
        Returns (thread id, reason): thread id None with reason "busy" when another open thread already holds a draft,
        "no_plan" for an unknown job or a thread without a stored plan; a job that was already reopened gives (None, "restored")."""
        now = time.time() if now is None else now
        with self.lock, self.connection() as db:
            row = db.execute("SELECT id, meal FROM threads WHERE job=? AND state IN ('prepared','failed')", (job,)).fetchone()
            plan = (json.loads(row[1]) if row and row[1] else {}).get("plan") if row else None
            if not plan:
                # No row: an earlier delivery of the same receipt already reopened it (the job column is cleared).
                return None, ("no_plan" if row else "restored")
            thread = row[0]
            for other, draft in db.execute("SELECT id, draft FROM threads WHERE state='open' AND id!=?", (thread,)).fetchall():
                if draft:
                    return None, "busy"
                # The owner already started talking in a new thread: its turns continue this one.
                db.execute("UPDATE turns SET thread=? WHERE thread=?", (thread, other))
                db.execute("DELETE FROM threads WHERE id=?", (other,))
            db.execute("UPDATE threads SET state='open', closed=NULL, job=NULL, meal=NULL, draft=? WHERE id=?",
                       (json.dumps(plan, ensure_ascii=False), thread))
            db.execute("INSERT INTO turns (thread, role, ts, text, voice, images) VALUES (?,?,?,?,?,?)",
                       (thread, "bot", now, text, "", "[]"))
        telemetry.emit("thread_reopen", thread=thread)
        return thread, "restored"

    def cleanup(self, now=None):
        """Drop images older than 24 h (turn or stray file); close an idle thread."""
        now = time.time() if now is None else now
        with self.lock, self.connection() as db:
            for turn, raw in db.execute("SELECT id, images FROM turns WHERE images!='[]' AND ts<?", (now - IMAGE_SECONDS,)).fetchall():
                for name in json.loads(raw):
                    (self.image_dir / name).unlink(missing_ok=True)
                db.execute("UPDATE turns SET images='[]' WHERE id=?", (turn,))
            row = db.execute("SELECT id FROM threads WHERE state='open' ORDER BY id DESC LIMIT 1").fetchone()
            if row:
                last = db.execute("SELECT max(ts) FROM turns WHERE thread=?", (row[0],)).fetchone()[0]
                opened = db.execute("SELECT opened FROM threads WHERE id=?", (row[0],)).fetchone()[0]
                if now - (last or opened) > IDLE_SECONDS:
                    self._close(db, row[0], "expired", now)
        for path in self.image_dir.glob("t*-*"):
            try:
                if now - path.stat().st_mtime > IMAGE_SECONDS:
                    path.unlink(missing_ok=True)
            except OSError:
                pass
