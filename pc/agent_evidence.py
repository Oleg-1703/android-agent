"""Bounded diagnostic observations; never invokes a model or an executor."""
import json
from pathlib import Path
import re
import threading
import time
import uuid

import agent_look
import telemetry

_lock = threading.Lock()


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
