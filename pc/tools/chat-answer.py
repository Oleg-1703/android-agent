#!/usr/bin/env python3
"""Validate and publish one captain reply to the chat mailbox.

Install as a symlink to this file so imports resolve to the repository's pc/.
Usage: chat-answer <id> [answer.json|-]; omitted input reads stdin.
"""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from brain import schema_errors, validate_model_output
from captain_chat import atomic_json

DEFAULT_WORKSPACE = "/mnt/c/Users/Oleg/.local/share/android-agent-tools/brain/empty-workspace"


def main(argv=None) -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("id")
    parser.add_argument("answer", nargs="?", default="-")
    args = parser.parse_args(argv)
    try:
        if not re.fullmatch(r"[0-9]+-[a-f0-9]+", args.id):
            raise ValueError("invalid_chat_id")
        workspace = Path(os.environ.get("AA_CHAT_DIR", DEFAULT_WORKSPACE))
        inbox = workspace / "chat-inbox" / (args.id + ".json")
        request = json.loads(inbox.read_text(encoding="utf-8"))
        answer = json.loads(sys.stdin.read() if args.answer == "-" else Path(args.answer).read_text(encoding="utf-8"))
        validate_model_output(answer)
        errors = schema_errors(answer, request["schema"])
        if errors:
            raise ValueError("\n".join(errors))
        outbox = workspace / "chat-outbox" / (args.id + ".json")
        outbox.parent.mkdir(parents=True, exist_ok=True)
        # A timed-out request must not be revived by a late reply.
        if not inbox.is_file():
            raise ValueError("chat_request_expired")
        atomic_json(outbox, answer)
        # The requester may have timed out and cleaned up between the check and the write.
        if not inbox.is_file():
            outbox.unlink(missing_ok=True)
            raise ValueError("chat_request_expired")
        return 0
    except (OSError, ValueError, KeyError, TypeError, RuntimeError) as error:
        print(str(error), file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
