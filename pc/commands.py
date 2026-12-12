"""Durable, pairing-scoped read-only phone observations. No executor or model."""
from contextlib import contextmanager
import hashlib
import json
import sqlite3
import threading
import time
import uuid

import agent_look
import telemetry

MAX_SCREEN_BYTES = 180000
MAX_PENDING = 20
RETENTION_SECONDS = 3600


def local_request(peer, headers):
    # The tunnel also connects from loopback; its forwarding headers must be refused.
    return (peer == "127.0.0.1" and headers.get("Host", "").split(":")[0] == "127.0.0.1"
            and not any(k.lower().startswith(("cf-", "x-forwarded-")) or k.lower() == "forwarded" for k in headers))


def validate_screen(screen):
    if not isinstance(screen, dict) or set(screen) != {"package", "ts", "truncated", "screen", "reason"}:
        raise ValueError("invalid_screen")
    if len(json.dumps(screen, ensure_ascii=False).encode()) > MAX_SCREEN_BYTES:
        raise ValueError("screen_too_large")
    if (not isinstance(screen["package"], str) or len(screen["package"]) > 200
            or type(screen["ts"]) not in (int, float) or not 0 <= screen["ts"] <= 1e12
            or type(screen["truncated"]) is not bool or not isinstance(screen["reason"], str)):
        raise ValueError("invalid_screen")
    if screen["reason"] == "ok":
        if screen["package"] != agent_look.PACKAGE or not isinstance(screen["screen"], dict):
            raise ValueError("invalid_screen")
        if set(screen["screen"]) != {"package", "size", "nodes", "truncated"}:
            raise ValueError("invalid_screen")
        agent_look.validate({**screen["screen"], "task": "observe"})
        if screen["truncated"] != screen["screen"]["truncated"]:
            raise ValueError("invalid_screen")
    elif screen["reason"] not in {"other_app", "locked", "stopped", "cancelled", "busy", "unavailable"} or screen["screen"] is not None:
        raise ValueError("invalid_screen")


class Commands:
    def __init__(self, path, clock=time.time):
        self.path, self.clock = str(path), clock
        self.changed = threading.Condition()
        with self.connect() as db:
            db.execute("""CREATE TABLE IF NOT EXISTS commands (
                id TEXT PRIMARY KEY, pairing TEXT NOT NULL, created REAL NOT NULL,
                deadline REAL NOT NULL, lease_gen INTEGER NOT NULL DEFAULT 0,
                lease_until REAL NOT NULL DEFAULT 0, status TEXT NOT NULL DEFAULT 'queued', result TEXT)""")
            if "finished" not in {row[1] for row in db.execute("PRAGMA table_info(commands)")}:
                db.execute("ALTER TABLE commands ADD COLUMN finished REAL")

    @contextmanager
    def connect(self):
        db = sqlite3.connect(self.path, timeout=10)
        try:
            with db:
                yield db
        finally:
            db.close()

    @staticmethod
    def pairing(token):
        return hashlib.sha256(token.encode()).hexdigest()

    def expire(self, db):
        ids = db.execute("SELECT id FROM commands WHERE deadline<=? AND status IN ('queued','leased')", (self.clock(),)).fetchall()
        db.execute("UPDATE commands SET status='timeout' WHERE deadline<=? AND status IN ('queued','leased')", (self.clock(),))
        db.execute("DELETE FROM commands WHERE status IN ('complete','timeout') AND COALESCE(finished,deadline)<?",
                   (self.clock() - RETENTION_SECONDS,))
        for (key,) in ids:
            telemetry.emit("command_timeout", req=telemetry.request_hash(key))

    def enqueue(self, pairing, body):
        if not isinstance(body, dict) or set(body) - {"kind", "ttl"} or body.get("kind") != "observe":
            raise ValueError("invalid_command")
        ttl = body.get("ttl", 120)
        if type(ttl) not in (int, float) or not 1 <= ttl <= 3600:
            raise ValueError("invalid_deadline")
        key, now = uuid.uuid4().hex, self.clock()
        with self.changed:
            with self.connect() as db:
                db.execute("BEGIN IMMEDIATE")
                self.expire(db)
                if db.execute("SELECT COUNT(*) FROM commands WHERE status IN ('queued','leased')").fetchone()[0] >= MAX_PENDING:
                    raise ValueError("queue_full")
                db.execute("INSERT INTO commands(id,pairing,created,deadline) VALUES(?,?,?,?)", (key, pairing, now, now + ttl))
            self.changed.notify_all()
        telemetry.emit("command_enqueue", req=telemetry.request_hash(key))
        return self.get(pairing, key)

    def get(self, pairing, key):
        with self.connect() as db:
            db.execute("BEGIN IMMEDIATE")
            self.expire(db)
            row = db.execute("SELECT id,created,deadline,lease_gen,status,result FROM commands WHERE id=? AND pairing=?", (key, pairing)).fetchone()
        if row is None:
            return None
        key, created, deadline, gen, status, result = row
        return {"id": key, "kind": "observe", "created": created, "deadline": deadline,
                "lease_gen": gen, "status": status, "result": json.loads(result) if result else None}

    def next(self, pairing, wait=25):
        until = time.monotonic() + min(25, max(0, wait))
        with self.changed:
            while True:
                with self.connect() as db:
                    db.execute("BEGIN IMMEDIATE")
                    self.expire(db)
                    row = db.execute("SELECT id,created,deadline,lease_gen FROM commands WHERE pairing=? AND status IN ('queued','leased') AND lease_until<=? ORDER BY created,id LIMIT 1", (pairing, self.clock())).fetchone()
                    if row:
                        key, created, deadline, gen = row
                        db.execute("UPDATE commands SET lease_gen=?,lease_until=?,status='leased' WHERE id=?", (gen + 1, self.clock() + 60, key))
                if row:
                    telemetry.emit("command_lease", req=telemetry.request_hash(key), n={"lease_gen": gen + 1})
                    return {"id": key, "kind": "observe", "created": created, "deadline": deadline, "lease_gen": gen + 1}
                remaining = until - time.monotonic()
                if remaining <= 0:
                    return None
                self.changed.wait(min(remaining, 0.5))

    def result(self, pairing, body):
        if not isinstance(body, dict) or not isinstance(body.get("id"), str) or type(body.get("lease_gen")) is not int:
            raise ValueError("invalid_result")
        key, gen = body["id"], body["lease_gen"]
        conflict = False
        with self.connect() as db:
            db.execute("BEGIN IMMEDIATE")
            self.expire(db)
            row = db.execute("SELECT lease_gen,status,lease_until FROM commands WHERE id=? AND pairing=?", (key, pairing)).fetchone()
            if not row or gen != row[0] or row[1] not in {"leased", "complete"} or (row[1] == "leased" and row[2] <= self.clock()):
                conflict = True
            elif row[1] == "leased":
                if set(body) != {"id", "lease_gen", "screen"}:
                    raise ValueError("invalid_result")
                validate_screen(body["screen"])
                db.execute("UPDATE commands SET status='complete',result=?,finished=? WHERE id=?", (json.dumps(body["screen"], ensure_ascii=False), self.clock(), key))
        if conflict:
            telemetry.emit("command_stale_result", req=telemetry.request_hash(key), ok=False)
            raise LookupError("stale_result")
        telemetry.emit("command_result", req=telemetry.request_hash(key), ok=True)
        return self.get(pairing, key)
