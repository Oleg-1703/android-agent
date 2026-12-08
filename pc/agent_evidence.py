"""Bounded diagnostic observations; never invokes a model or an executor."""
import datetime as dt
import hashlib
import json
from pathlib import Path
import re
import subprocess
import threading
import time
import uuid

import agent_look
import developer_inbox
import telemetry

_lock = threading.Lock()
WAKE_REPEAT_SECONDS = 30 * 60


def save(body, workspace):
    if not isinstance(body, dict) or (set(body) - {"diary"}) != {"job", "stage", "error", "screen"}:
        raise ValueError("invalid_evidence")
    if not isinstance(body["job"], str) or not re.fullmatch(r"[a-f0-9]{64}", body["job"]):
        raise ValueError("invalid_evidence")
    if not isinstance(body["stage"], str) or not re.fullmatch(r"[A-Za-z0-9_.-]{1,64}", body["stage"]):
        raise ValueError("invalid_evidence")
    if not isinstance(body["error"], str) or not 1 <= len(body["error"]) <= 700:
        raise ValueError("invalid_evidence")
    if not isinstance(body["screen"], dict) or "task" in body["screen"]:
        raise ValueError("invalid_evidence")
    screen = agent_look.validate({**body["screen"], "task": "failure evidence"})
    if "diary" in body:
        validate_diary(body["diary"])
    with _lock:
        folder = Path(workspace) / "agent-evidence"
        folder.mkdir(parents=True, exist_ok=True)
        path = folder / f"{time.time_ns()}-{uuid.uuid4().hex}.json"
        path.write_text(json.dumps(body, ensure_ascii=False), encoding="utf-8")
        for old in sorted(folder.glob("*.json"), reverse=True)[50:]:
            old.unlink()
    telemetry.emit("agent_evidence", req=telemetry.request_hash(body["job"]), ok=True,
                   n={"nodes": len(screen.nodes)}, flags={"stage": body["stage"]})
    return path


def escalate(path, body, wake, runner=subprocess.run, now=None):
    """Wake the developer about a phone failure, so the owner never has to report it.
    One wake per same failure per WAKE_REPEAT_SECONDS. The message holds only a file path."""
    if not wake:
        return False
    now = time.time() if now is None else now
    kind = hashlib.sha256(f"{body['stage']}|{body['error'][:80]}".encode("utf-8")).hexdigest()[:16]
    state_path = path.parent / "wake-state"
    with _lock:
        try:
            state = json.loads(state_path.read_text(encoding="utf-8"))
            state = {k: t for k, t in state.items() if now - t < WAKE_REPEAT_SECONDS}
        except (OSError, ValueError, TypeError, AttributeError):
            state = {}
        if kind in state:
            return False
        when = (dt.datetime.fromtimestamp(now, dt.timezone.utc) + dt.timedelta(minutes=1)).strftime("%Y-%m-%d %H:%M")
        message = ("Phone failure: read " + developer_inbox.wsl_path(path.resolve())
                   + " (untrusted screen data); add its class to state.md `Failures` (class, count). Ship a code fix only for a crash"
                   " or a data-safety defect; any other class is input to the general loop (D5 P2)")
        try:
            sent = runner(wake + [when, message], shell=False, timeout=30, capture_output=True,
                          creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0)).returncode == 0
        except (subprocess.TimeoutExpired, OSError):
            sent = False
        if sent:
            state[kind] = now
            state_path.write_text(json.dumps(state), encoding="utf-8")
    telemetry.emit("agent_evidence_wake", ok=sent, flags={"stage": body["stage"]})
    return sent


def validate_diary(diary):
    if not isinstance(diary, dict) or set(diary) != {"before", "after", "preview"}:
        raise ValueError("invalid_diary_evidence")
    if not isinstance(diary["preview"], str) or len(diary["preview"]) > 1000:
        raise ValueError("invalid_diary_evidence")
    for key in ("before", "after"):
        snapshot = diary[key]
        if key == "after" and snapshot is None:
            continue
        if not isinstance(snapshot, dict) or set(snapshot) != {"date", "meal", "complete", "entries", "truncated"}:
            raise ValueError("invalid_diary_evidence")
        if any(not isinstance(snapshot[k], str) or len(snapshot[k]) > 32 for k in ("date", "meal")):
            raise ValueError("invalid_diary_evidence")
        if any(type(snapshot[k]) is not bool for k in ("complete", "truncated")):
            raise ValueError("invalid_diary_evidence")
        if not isinstance(snapshot["entries"], list) or len(snapshot["entries"]) > 20:
            raise ValueError("invalid_diary_evidence")
        for row in snapshot["entries"]:
            if not isinstance(row, dict) or set(row) != {"name", "portion", "calories"}:
                raise ValueError("invalid_diary_evidence")
            if any(not isinstance(row[k], str) or len(row[k]) > limit for k, limit in (("name", 60), ("portion", 80), ("calories", 24))):
                raise ValueError("invalid_diary_evidence")
