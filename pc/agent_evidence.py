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
    if not isinstance(body, dict) or set(body) != {"job", "stage", "error", "screen"}:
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
    with _lock:
        folder = Path(workspace) / "agent-evidence"
        folder.mkdir(parents=True, exist_ok=True)
        path = folder / f"{time.time_ns()}-{uuid.uuid4().hex}.json"
        path.write_text(json.dumps(body, ensure_ascii=False), encoding="utf-8")
        for old in sorted(folder.glob("*.json"), reverse=True)[50:]:
            old.unlink()
    telemetry.emit("agent_evidence", req=telemetry.request_hash(body["job"]), ok=True,
                   n={"nodes": len(screen.nodes)}, flags={"stage": body["stage"]})
