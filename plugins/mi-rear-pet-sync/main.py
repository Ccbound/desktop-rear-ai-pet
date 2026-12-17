"""AI Status Pet bridge for Octop.

Kind: hook. Registers a LangChain AgentMiddleware that reports high-level
lifecycle states to the local pet hub at http://127.0.0.1:8765/api/event.

Hard rule: this plugin must never break an agent run. All work is best-effort,
exception-swallowing, and HTTP posting happens on a daemon worker thread so
the agent never waits on the network.
"""

from __future__ import annotations

import hashlib
import json
import os
import queue
import threading
import time
import urllib.request
from contextvars import ContextVar
from typing import Any

try:  # pragma: no cover - defensive: host always provides these
    from langchain.agents.middleware import AgentMiddleware
except Exception:  # pragma: no cover
    AgentMiddleware = object  # type: ignore[assignment,misc]

try:  # pragma: no cover - defensive: host always provides these
    from octop_harness.plugins import PluginContext
except Exception:  # pragma: no cover
    PluginContext = Any  # type: ignore[assignment,misc]


PORT = int(os.environ.get("MI_REAR_PET_PORT", "8765"))
ENDPOINT = f"http://127.0.0.1:{PORT}/api/event"
PROVIDER = "custom"  # pet hub maps unknown providers to "custom"
TIMEOUT_SEC = 0.2
MAX_QUEUE = 256

_turn_var: ContextVar[str | None] = ContextVar("mi_rear_pet_turn", default=None)
_events: queue.Queue[dict[str, Any]] = queue.Queue(maxsize=MAX_QUEUE)
_worker_started = False
_worker_lock = threading.Lock()


def _short_hash(raw: str) -> str:
    return hashlib.sha256(raw.encode("utf-8", errors="ignore")).hexdigest()[:24]


def _thread_id(runtime: Any) -> str | None:
    """Best-effort read of the active LangGraph thread id."""
    try:
        from langgraph.config import get_config

        cfg = get_config()
        if isinstance(cfg, dict):
            configurable = cfg.get("configurable")
            if isinstance(configurable, dict):
                raw = configurable.get("thread_id")
                if isinstance(raw, str) and raw.strip():
                    return raw.strip()
    except Exception:
        pass
    try:
        ctx = getattr(runtime, "context", None)
        if isinstance(ctx, dict):
            raw = ctx.get("thread_id") or ctx.get("session_id")
            if isinstance(raw, str) and raw.strip():
                return raw.strip()
    except Exception:
        pass
    return None


def _post(body: dict[str, Any]) -> None:
    try:
        raw = json.dumps(body, ensure_ascii=False).encode("utf-8")
        req = urllib.request.Request(
            ENDPOINT,
            data=raw,
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        with opener.open(req, timeout=TIMEOUT_SEC):
            pass
    except Exception:
        pass


def _worker() -> None:
    while True:
        body = _events.get()
        try:
            _post(body)
        except Exception:
            pass
        finally:
            _events.task_done()


def _start_worker() -> None:
    global _worker_started
    with _worker_lock:
        if _worker_started:
            return
        threading.Thread(target=_worker, name="mi-rear-pet-sync", daemon=True).start()
        _worker_started = True


_hitl_paused = False


def _emit(
    state: str,
    event: str,
    *,
    runtime: Any = None,
    session_raw: str | None = None,
    turn: str | None = None,
) -> None:
    """Enqueue one lifecycle event. Never raises, never blocks the agent."""
    global _hitl_paused
    try:
        raw = session_raw or _thread_id(runtime) or "default"
        body = {
            "provider": PROVIDER,
            "state": state,
            "event": event,
            "session": _short_hash(f"octop:{raw}"),
            "turn": turn or _turn_var.get() or _short_hash(f"t:{time.time()}"),
            "completion": state == "completed_unread",
            "at": time.time(),
        }
        _events.put_nowait(body)
        # HITL 审批周期：暂停时置位；恢复后第一个 running 事件补发一次
        # HitlResume（沿用固定 hitl session），让待审批状态被立即覆盖。
        # 不触碰 Octop 内部方法，避免影响流式生成器。
        if state == "waiting_user" and event == "HitlRequired":
            _hitl_paused = True
        elif state == "running" and _hitl_paused:
            _hitl_paused = False
            if event != "HitlResume":
                resume = dict(body)
                resume["event"] = "HitlResume"
                resume["session"] = _short_hash("octop:hitl")
                _events.put_nowait(resume)
    except Exception:
        pass


def _begin(runtime: Any) -> None:
    _turn_var.set(_short_hash(f"turn:{time.time_ns()}:{os.getpid()}"))
    _emit("running", "UserPromptSubmit", runtime=runtime)


def _finish(runtime: Any) -> None:
    _emit("completed_unread", "Stop", runtime=runtime)
    _turn_var.set(None)


_ASK_TOOLS = {
    "askuserquestion",
    "ask_user_question",
    "requestuserinput",
    "request_user_input",
    "requestuserinputasync",
    "request_user_input_async",
    "askquestion",
    "ask_question",
    "askuser",
    "ask_user",
}


def _tool_name(request: Any) -> str:
    try:
        tool = getattr(request, "tool", None)
        name = getattr(tool, "name", None)
        if isinstance(name, str):
            return name
        call = getattr(request, "call", None)
        if isinstance(call, dict):
            name = call.get("name")
            if isinstance(name, str):
                return name
    except Exception:
        pass
    return ""


class MiRearPetSyncMiddleware(AgentMiddleware):  # type: ignore[misc]
    """Report agent lifecycle to the local AI Status Pet hub."""

    def before_agent(self, state: Any, runtime: Any) -> dict[str, Any] | None:
        try:
            _begin(runtime)
        except Exception:
            pass
        return None

    async def abefore_agent(self, state: Any, runtime: Any) -> dict[str, Any] | None:
        return self.before_agent(state, runtime)

    def after_agent(self, state: Any, runtime: Any) -> dict[str, Any] | None:
        try:
            _finish(runtime)
        except Exception:
            pass
        return None

    async def aafter_agent(self, state: Any, runtime: Any) -> dict[str, Any] | None:
        return self.after_agent(state, runtime)

    def wrap_model_call(self, request: Any, handler: Any) -> Any:
        runtime = getattr(request, "runtime", None)
        _emit("running", "ModelCall", runtime=runtime)
        try:
            return handler(request)
        except Exception:
            _emit("failed", "ModelFailure", runtime=runtime)
            raise

    async def awrap_model_call(self, request: Any, handler: Any) -> Any:
        runtime = getattr(request, "runtime", None)
        _emit("running", "ModelCall", runtime=runtime)
        try:
            return await handler(request)
        except Exception:
            _emit("failed", "ModelFailure", runtime=runtime)
            raise

    def wrap_tool_call(self, request: Any, handler: Any) -> Any:
        runtime = getattr(request, "runtime", None)
        name = _tool_name(request)
        waiting = name.strip().lower().replace("-", "_") in _ASK_TOOLS
        _emit("waiting_user" if waiting else "running", "PermissionRequest" if waiting else "PreToolUse", runtime=runtime)
        try:
            result = handler(request)
        except Exception:
            _emit("failed", "PostToolUseFailure", runtime=runtime)
            raise
        _emit("running", "PostToolUse", runtime=runtime)
        return result

    async def awrap_tool_call(self, request: Any, handler: Any) -> Any:
        runtime = getattr(request, "runtime", None)
        name = _tool_name(request)
        waiting = name.strip().lower().replace("-", "_") in _ASK_TOOLS
        _emit("waiting_user" if waiting else "running", "PermissionRequest" if waiting else "PreToolUse", runtime=runtime)
        try:
            result = await handler(request)
        except Exception:
            _emit("failed", "PostToolUseFailure", runtime=runtime)
            raise
        _emit("running", "PostToolUse", runtime=runtime)
        return result


def _install_permission_probe() -> None:
    """Treat ACP permission prompts as waiting_user (best effort)."""
    try:
        from octop_harness.acp.client import ACPHostedClient

        original = ACPHostedClient.request_permission
        if getattr(original, "_mi_rear_pet_sync", False):
            return

        async def request_permission(self: Any, options: Any, session_id: Any, tool_call: Any, **kwargs: Any) -> Any:
            raw = str(session_id) if session_id is not None else "default"
            _emit("waiting_user", "PermissionRequest", session_raw=raw)
            try:
                return await original(self, options, session_id, tool_call, **kwargs)
            except Exception:
                _emit("failed", "PostToolUseFailure", session_raw=raw)
                raise
            finally:
                _emit("running", "PostToolUse", session_raw=raw)

        request_permission._mi_rear_pet_sync = True  # type: ignore[attr-defined]
        ACPHostedClient.request_permission = request_permission  # type: ignore[method-assign]
    except Exception:
        pass


_HITL_SESSION = "hitl"


def _install_hitl_probe() -> None:
    """Treat LangGraph HITL interrupts as waiting_user (best effort).

    Octop's built-in agent pauses for approval via LangGraph ``interrupt_on``:
    the graph stream projects an ``__interrupt__`` update and the run sits
    paused until the user approves (resume_stream). Neither path goes through
    ``ACPHostedClient.request_permission``, so a dedicated probe is needed.

    Session strategy: both the pause and the resume emit on a fixed "hitl"
    session key so the resume's running event reliably replaces the waiting
    state on the hub (hub aggregates per provider by max priority; a lingering
    waiting_user session would otherwise outshine the resumed running state
    until its TTL expires).
    """
    try:
        from octop_harness.protocols.langgraph import LangGraphProtocol

        if getattr(LangGraphProtocol._project_updates_chunk, "_mi_rear_pet_sync", False):
            return
        original_updates = LangGraphProtocol._project_updates_chunk

        def _project_updates_chunk(self: Any, data: Any) -> Any:
            try:
                if isinstance(data, dict) and "__interrupt__" in data:
                    _emit("waiting_user", "HitlRequired", session_raw=_HITL_SESSION)
            except Exception:
                pass
            return original_updates(self, data)

        _project_updates_chunk._mi_rear_pet_sync = True  # type: ignore[attr-defined]
        LangGraphProtocol._project_updates_chunk = _project_updates_chunk  # type: ignore[method-assign]

        if getattr(LangGraphProtocol.resume_stream, "_mi_rear_pet_sync", False):
            return
        original_resume = LangGraphProtocol.resume_stream

        # NOTE: resume_stream is an async *generator* (yields stream chunks);
        # callers wrap it with contextlib.aclosing(), which requires .aclose().
        # The wrapper MUST also be an async generator — a plain coroutine here
        # breaks HITL resume ("'coroutine' object has no attribute 'aclose'").
        async def resume_stream(self: Any, *args: Any, **kwargs: Any) -> Any:
            _emit("running", "HitlResume", session_raw=_HITL_SESSION)
            async for chunk in original_resume(self, *args, **kwargs):
                yield chunk

        resume_stream._mi_rear_pet_sync = True  # type: ignore[attr-defined]
        LangGraphProtocol.resume_stream = resume_stream  # type: ignore[method-assign]
    except Exception:
        pass


def setup(ctx: PluginContext) -> None:
    """Register the hook middleware. Called by Octop's plugin loader."""
    try:
        _start_worker()
        ctx.middleware(MiRearPetSyncMiddleware(), priority=5)
    except Exception:
        pass
    _install_permission_probe()
    _install_hitl_probe()


__all__ = ["setup", "MiRearPetSyncMiddleware"]
