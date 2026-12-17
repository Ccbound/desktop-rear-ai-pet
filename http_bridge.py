"""WorkBuddy http-hook -> AI Status Pet bridge.

WorkBuddy sends hook JSON here directly from its own process (no shell, no
python subprocess). This bridge maps events to pet states and forwards to
http://127.0.0.1:8765/api/event.

Runs as a tiny always-on HTTP server on 127.0.0.1:8798.
All exceptions are swallowed; it never blocks the agent.
"""

from __future__ import annotations

import hashlib
import json
import os
import threading
import time
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

PET_PORT = int(os.environ.get("MI_REAR_PET_PORT", "8765"))
BRIDGE_PORT = int(os.environ.get("MI_REAR_BRIDGE_PORT", "8798"))
PET_URL = f"http://127.0.0.1:{PET_PORT}/api/event"

# WorkBuddy hook event -> pet state, matching the workbuddy contract.
STATE_MAP = {
    "UserPromptSubmit": "running",
    "PreToolUse": "running",
    "PostToolUse": "running",
    "PermissionRequest": "waiting_user",
    "Notification": "waiting_user",
    "Elicitation": "waiting_user",
    "ElicitationResult": "running",
    "PostToolUseFailure": "failed",
    "Stop": "completed_unread",
    "SubagentStop": "completed_unread",
    "SessionEnd": "idle",
    "SessionStart": "running",
}
COMPLETION_EVENTS = {"Stop", "SubagentStop"}
WAITING_EVENTS = {"PermissionRequest", "Notification", "Elicitation"}


def _hash(raw: str) -> str:
    return hashlib.sha256(raw.encode("utf-8", errors="ignore")).hexdigest()[:24]


def _session(payload: dict[str, Any]) -> str:
    for key in ("session_id", "generation_id", "cwd"):
        value = payload.get(key)
        if isinstance(value, str) and value.strip():
            return _hash(f"workbuddy:{value.strip()}")
    return _hash("workbuddy:default")


def _turn(payload: dict[str, Any]) -> str:
    value = payload.get("generation_id") or payload.get("call_id")
    if isinstance(value, str) and value.strip():
        return _hash(value.strip())
    return _hash(f"t:{int(time.time() * 10)}")


def _forward(body: dict[str, Any]) -> None:
    try:
        raw = json.dumps(body, ensure_ascii=False).encode("utf-8")
        req = urllib.request.Request(
            PET_URL,
            data=raw,
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        with opener.open(req, timeout=1.0):
            pass
    except Exception:
        pass


def _handle(payload: dict[str, Any]) -> None:
    try:
        event = str(payload.get("hook_event_name") or "").strip()
        state = STATE_MAP.get(event)
        if state is None:
            return
        # Notification is only a permission prompt when explicitly flagged.
        if event in WAITING_EVENTS:
            ntype = str(payload.get("notification_type") or "").lower()
            if event == "Notification" and ntype not in (
                "permission_prompt",
                "elicitation_dialog",
            ):
                return
        body = {
            "provider": "workbuddy",
            "state": state,
            "event": event,
            "session": _session(payload),
            "turn": _turn(payload),
            "completion": event in COMPLETION_EVENTS,
            "at": time.time(),
        }
        _forward(body)
    except Exception:
        pass


class Handler(BaseHTTPRequestHandler):
    def do_POST(self) -> None:  # noqa: N802
        try:
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(min(length, 2 * 1024 * 1024))
            payload = json.loads(raw.decode("utf-8", "ignore"))
            if isinstance(payload, dict):
                _handle(payload)
        except Exception:
            pass
        try:
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(b'{"continue":true}')
        except Exception:
            pass

    def log_message(self, *args: Any) -> None:
        pass


def main() -> None:
    server = ThreadingHTTPServer(("127.0.0.1", BRIDGE_PORT), Handler)
    server.daemon_threads = True
    server.serve_forever()


if __name__ == "__main__":
    main()
