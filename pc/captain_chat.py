"""File mailbox for the persistent captain; no model CLI is launched here."""
from __future__ import annotations

import json
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
import time

from developer_inbox import wsl_path


def atomic_json(path: Path, value: dict) -> None:
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent,
                                         prefix=path.name + ".", suffix=".tmp", delete=False) as stream:
            temporary = Path(stream.name)
            json.dump(value, stream, ensure_ascii=True, allow_nan=False)
        os.replace(temporary, path)
    finally:
        if temporary is not None:
            remove(temporary)


def remove(path: Path) -> None:
    try:
        path.unlink(missing_ok=True)
    except OSError:
        pass  # Cleanup races must not prevent the fallback.


def _send(command):
    return subprocess.run(command, capture_output=True, timeout=10,
                          creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))


def ask(cwd, request: dict, wait_s=120, tmux_session="captain-android-agent", send=None, now=time.time) -> dict | None:
    stem = f"{int(now() * 1000)}-{secrets.token_hex(8)}"
    workspace = Path(cwd)
    inbox = workspace / "chat-inbox" / (stem + ".json")
    outbox = workspace / "chat-outbox" / (stem + ".json")
    send = _send if send is None else send
    try:
        inbox = inbox.resolve()
        outbox = outbox.resolve()
        inbox.parent.mkdir(parents=True, exist_ok=True)
        outbox.parent.mkdir(parents=True, exist_ok=True)
        images = [str(Path(path).resolve()) for path in request.get("image_paths", [])]
        if not all(Path(path).is_file() for path in images):
            return None
        atomic_json(inbox, {"id": stem, "prompt": request["prompt"], "image_paths": images,
                            "schema": request["schema"], "system": request["system"]})
        # JSON escaping keeps even Cyrillic Windows paths on one ASCII-only line.
        line = (f"Chat {stem}: read the inbox file at WSL path (JSON string, decode escapes) "
                f"{json.dumps(wsl_path(inbox), ensure_ascii=True)}; use its prompt, system, schema and image_paths "
                f"(convert Windows image paths to /mnt/...); answer by running "
                f"~/captain/projects/android-agent/chat-answer {stem} < answer.json")
        base = ["wsl.exe", "-e", "tmux", "send-keys", "-t", tmux_session]
        for command in (base + ["-l", line], base + ["Enter"]):
            result = send(command)
            if getattr(result, "returncode", result) != 0:
                return None
        deadline = now() + max(0, wait_s)
        while True:
            try:
                answer = json.loads(outbox.read_text(encoding="utf-8"))
                if isinstance(answer, dict):
                    return answer
            except (OSError, ValueError):
                pass  # The writer may still be publishing the reply.
            remaining = deadline - now()
            if remaining <= 0:
                return None
            time.sleep(min(2, remaining))
    except (OSError, ValueError, KeyError, TypeError, subprocess.TimeoutExpired):
        return None
    finally:
        remove(inbox)
        remove(outbox)
