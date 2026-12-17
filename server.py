#!/usr/bin/env python3
"""AI Status Pet — Standalone Cross-Platform Local Server.

Works out-of-the-box on macOS, Windows, and Linux with ZERO external dependencies
(Python 3.9+ standard library only):
  - Built-in universal HTTP event hub (POST /api/event) for Claude Code, Codex,
    Antigravity, Cursor, Gemini CLI, DeepSeek Harness, and custom scripts.
  - One-click Hook install/uninstall API (/api/agents) powering the web console.
  - UDP LAN Auto-Discovery (port 8766) so the native Android app finds the PC
    automatically without typing IP addresses.
  - Built-in QR code generator (/api/qr.svg) and direct Wi-Fi APK download route
    (/download/MiRearPet.apk).
"""

import argparse
import json
import mimetypes
import os
import platform
import queue
import re
import socket
import subprocess
import sys
import threading
import time
import uuid
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple
from urllib.parse import parse_qs, urlparse

import hook_manager
import qrcode_svg

# pythonw.exe（无控制台）下 sys.stdout/stderr 为 None，print 会抛异常导致服务退出。
# 用空流兜底，保证脚本在任何解释器下都能安全运行。
class _NullStream:
    def write(self, *args, **kwargs):
        return 0
    def flush(self):
        pass
    def isatty(self):
        return False
    def fileno(self):
        raise OSError("no fileno")

if sys.stdout is None:
    sys.stdout = _NullStream()
if sys.stderr is None:
    sys.stderr = _NullStream()


def _resource_root() -> Path:
    """打包后资源在 exe 同级目录；源码运行时用脚本目录。"""
    if getattr(sys, "frozen", False):
        return Path(sys.executable).resolve().parent
    return Path(__file__).resolve().parent


ROOT_DIR = _resource_root()
WEB_DIR = ROOT_DIR / "web"


def resolve_static(rel: str) -> Optional[Path]:
    """把 URL 相对路径解析成磁盘文件：先查 web/，再回落工程根的 assets/。

    网页以前在 web/assets 下另存了一整份素材拷贝（93 个文件与 assets/ 逐字节
    相同，纯属重复）。两份同步一旦漏掉一处，就会出现「网页上还是旧图、桌宠
    已经是新图」这种极难查的偏差 —— 之前耳朵/尾巴那几轮排查就被它坑过。
    现在素材只在 assets/ 存一份，/assets/* 由这里回落过去，包体也少 29 MB。

    两个根都做了目录穿越校验：解析后的路径必须仍在根目录之内。
    """
    cands = [(WEB_DIR, rel)]
    if rel.startswith("assets/"):
        cands.append((ROOT_DIR / "assets", rel[len("assets/"):]))
    for base, sub in cands:
        try:
            root = base.resolve()
            cand = (base / sub).resolve()
        except OSError:
            continue
        if str(cand).startswith(str(root) + os.sep) and cand.is_file():
            return cand
    return None
APK_PATH = ROOT_DIR / "android" / "dist" / "MiRearPet.apk"
SHIZUKU_APK_PATH = ROOT_DIR / "android" / "dist" / "Shizuku.apk"
APK_MANIFEST_PATH = ROOT_DIR / "android" / "AndroidManifest.xml"
DISCOVERY_PORT = 8766
# 双击桌宠启动目标配置：桌面端与服务端同机读取，走用户目录避免部署覆盖个人设置
LAUNCH_CONFIG_PATH = (
    Path.home() / ".local" / "state" / "mi-rear-pet" / "launch_config.json"
)
# 桌面皮肤配置：与桌宠 octopet_desktop.pyw 的 CFG 同路径（脚本同级目录），
# 控制台切换皮肤时写这里，桌宠轮询热加载。
PET_CFG_PATH = ROOT_DIR / "octopet_desktop.cfg"
VALID_SKINS = ("default", "cat")
LAUNCH_PROVIDERS = (
    "codex", "dsh", "antigravity", "claude", "workbuddy", "cursor",
    "gemini", "custom", "octop",
)
# 配置页只需一个「默认软件」下拉；其余按桌宠当前展示的 AI 自动打开
LAUNCH_APPS = (
    "octop", "workbuddy", "cursor", "claude", "codex",
    "dsh", "antigravity", "gemini",
)
# 静默收敛阈值（秒）：AI 工具真正在跑的时候，每次工具调用都会打 hook 刷新
# last_event_at。关键：AI 思考/等模型响应时工具调用间隔常达 30~70s，旧值
# 22s 会把正常运行的任务误判为停摆 → 网页/安卓端过早收敛、桌面端过早趴睡。
# 必须对running 会话的 TTL(90s) 对齐，故改为 90s；与桌宠
# octopet_desktop.pyw 的 SILENCE_CONVERGE_AFTER 保持一致，避免两边一先一后。
SILENT_AFTER = 90.0


def _default_launch_config() -> Dict[str, Any]:
    return {
        "version": 2,
        "default_app": "",
        "default": "",
        "providers": {k: "" for k in LAUNCH_PROVIDERS},
    }


def load_launch_config() -> Dict[str, Any]:
    """读取双击启动配置；文件缺失或损坏时返回空配置（向后兼容）。"""
    cfg = _default_launch_config()
    try:
        if LAUNCH_CONFIG_PATH.is_file():
            raw = json.loads(LAUNCH_CONFIG_PATH.read_text(encoding="utf-8"))
            if isinstance(raw, dict):
                cfg["default_app"] = str(raw.get("default_app") or "").strip()
                cfg["default"] = str(raw.get("default") or "").strip()
                provs = raw.get("providers")
                if isinstance(provs, dict):
                    for k in LAUNCH_PROVIDERS:
                        cfg["providers"][k] = str(provs.get(k) or "").strip()
    except (OSError, ValueError):
        pass
    return cfg


def save_launch_config(body: Dict[str, Any]) -> Dict[str, Any]:
    """保存双击启动配置（只接受白名单键与字符串值）。"""
    cfg = load_launch_config()
    if "default_app" in body:
        app = str(body.get("default_app") or "").strip().lower()
        cfg["default_app"] = app if app in LAUNCH_APPS else ""
    if "default" in body:
        cfg["default"] = str(body.get("default") or "").strip()[:2048]
    provs = body.get("providers")
    if isinstance(provs, dict):
        for k in LAUNCH_PROVIDERS:
            if k in provs:
                cfg["providers"][k] = str(provs.get(k) or "").strip()[:2048]
    try:
        LAUNCH_CONFIG_PATH.parent.mkdir(parents=True, exist_ok=True)
        LAUNCH_CONFIG_PATH.write_text(
            json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8"
        )
        return {"ok": True, "config": cfg}
    except OSError as exc:
        return {"ok": False, "error": f"保存失败: {exc}"}




def _read_apk_manifest_version() -> Tuple[int, str]:
    try:
        text = APK_MANIFEST_PATH.read_text(encoding="utf-8")
        vc_m = re.search(r'android:versionCode="(\d+)"', text)
        vn_m = re.search(r'android:versionName="([^"]+)"', text)
        vc = int(vc_m.group(1)) if vc_m else 0
        vn = vn_m.group(1) if vn_m else "0.0.0"
        return vc, vn
    except OSError:
        return 0, "0.0.0"

PROVIDERS = ("codex", "dsh", "antigravity", "claude", "workbuddy", "cursor", "gemini", "custom")
PRIORITY = {
    "idle": 0,
    "completed_unread": 1,
    "failed": 2,
    "running": 3,
    "waiting_user": 4,
}


def _is_good_lan_ip(ip: str) -> bool:
    if not ip or ip.startswith("127.") or ip.startswith("169.254.") or ip.startswith("198.18."):
        return False
    return bool(re.match(r"^\d{1,3}(\.\d{1,3}){3}$", ip))


def get_lan_ips() -> List[str]:
    """Cross-platform real LAN IPv4 discovery (filters Clash/VPN 198.18.x.x & loopback)."""
    candidates: List[str] = []

    def add(ip: str) -> None:
        ip = ip.strip()
        if _is_good_lan_ip(ip) and ip not in candidates:
            candidates.append(ip)

    sys_name = platform.system().lower()
    if sys_name == "darwin":
        ipconfig_bin = "/usr/sbin/ipconfig" if Path("/usr/sbin/ipconfig").exists() else "ipconfig"
        for iface in ("en0", "en1", "en2", "en3"):
            try:
                out = subprocess.check_output(
                    [ipconfig_bin, "getifaddr", iface],
                    stderr=subprocess.DEVNULL,
                    text=True,
                    timeout=1,
                ).strip()
                add(out)
            except Exception:
                pass
        if not candidates:
            try:
                ifconfig_bin = "/sbin/ifconfig" if Path("/sbin/ifconfig").exists() else "ifconfig"
                out = subprocess.check_output(
                    [ifconfig_bin], stderr=subprocess.DEVNULL, text=True, timeout=1
                )
                for match in re.findall(r"\binet\s+(\d{1,3}(?:\.\d{1,3}){3})\b", out):
                    add(match)
            except Exception:
                pass
    elif sys_name == "windows":
        try:
            out = subprocess.check_output(
                ["ipconfig"], stderr=subprocess.DEVNULL, text=True, errors="ignore", timeout=2
            )
            for match in re.findall(r"(?:IPv4[^:]*:\s*)(\d{1,3}(?:\.\d{1,3}){3})", out):
                add(match)
        except Exception:
            pass
    else:
        try:
            out = subprocess.check_output(
                ["hostname", "-I"], stderr=subprocess.DEVNULL, text=True, timeout=1
            )
            for token in out.split():
                add(token)
        except Exception:
            pass

    # Fallback UDP routing trick (no packets actually sent)
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.connect(("192.0.2.1", 80))
        add(sock.getsockname()[0])
    except OSError:
        pass
    finally:
        sock.close()

    # Prefer RFC1918 private LAN ranges (192.168.x.x > 10.x.x.x > 172.16-31.x.x)
    def score(ip: str) -> int:
        if ip.startswith("192.168."):
            return 0
        if ip.startswith("10."):
            return 1
        if ip.startswith("172."):
            return 2
        return 3

    candidates.sort(key=score)
    return candidates or ["127.0.0.1"]


def get_lan_ip() -> str:
    return get_lan_ips()[0]


class UniversalStatusHub:
    """Standalone multi-agent state reducer + SSE broadcaster."""

    def __init__(self, poll_interval: float = 1.0):
        self.poll_interval = poll_interval
        self._lock = threading.Lock()
        self._subscribers: Dict[queue.Queue, str] = {}  # queue -> role ("phone" | "preview")
        self._sessions: Dict[Tuple[str, str], Dict[str, Any]] = {}
        self._recent_events: List[Dict[str, Any]] = []
        self._completion_epoch = uuid.uuid4().hex
        self._completion_seq = 0
        self._completions: List[Dict[str, Any]] = []
        self._notifications: List[Dict[str, Any]] = []
        self._notification_ids: Set[str] = set()
        self._agy_ax_waiting = False
        self._agy_ax_next_check = 0.0
        self._agy_ax_backoff_until = 0.0
        self._last_payload_str = ""
        self._last_event_at = 0.0
        self._current = self._build_snapshot()
        self._stop_event = threading.Event()
        self._thread = threading.Thread(target=self._watch_loop, daemon=True)

    def start(self) -> None:
        self._thread.start()

    def stop(self) -> None:
        self._stop_event.set()

    def accept_event(self, body: Dict[str, Any]) -> Dict[str, Any]:
        """Accept a lifecycle event from POST /api/event or POST /api/test."""
        now = time.time()
        provider = str(body.get("provider", "custom")).strip().lower()
        if provider not in PROVIDERS:
            provider = "custom"
        state = str(body.get("state", "idle")).strip().lower()
        if state not in PRIORITY:
            return {"ok": False, "error": f"Invalid state: {state}"}

        session = str(body.get("session") or "default")[:48]
        turn = str(body.get("turn") or "")[:48]
        event_name = str(body.get("event") or state)[:48]
        is_completion = bool(body.get("completion", False)) or state == "completed_unread"

        with self._lock:
            self._last_event_at = now
            key = (provider, session)
            # An approval prompt and real activity are mutually exclusive: once
            # a tool/model event arrives, the HITL pause is already over.
            # waiting_user has the highest priority (4) and a 300s TTL, so if
            # the pause event and the resumed events land on different session
            # keys it would otherwise mask running/completed for five minutes.
            # This is provider-agnostic (Octop, WorkBuddy, ACP agents alike).
            if state in ("running", "failed", "completed_unread"):
                for stale in [k for k, v in self._sessions.items()
                              if k[0] == provider and v.get("state") == "waiting_user"]:
                    self._sessions.pop(stale, None)
            # A completion marks the end of a turn for this provider. Drop any
            # lingering sessions (e.g. a "running" left behind by a late tool
            # event) so the completed state is not masked at aggregation time:
            # providers[] takes the MAX priority across sessions, and running(3)
            # would otherwise permanently shadow completed_unread(1).
            if is_completion:
                for stale in [k for k in self._sessions if k[0] == provider]:
                    self._sessions.pop(stale, None)
            old = self._sessions.get(key)
            self._sessions[key] = {
                "provider": provider,
                "state": state,
                "at": now,
                "turn": turn,
                "event": event_name,
            }
            # 控制台联调推的状态带 25 秒锁定：这段时间内优先于同 provider 的真实事件。
            # 不加锁的话，被测 agent 自己的心跳/工具事件会立刻把联调状态顶掉，
            # 表现就是「点了联调按钮，界面一闪又回去了」。
            if session == "console-test":
                self._sessions[key]["pinned_until"] = now + 25.0
            if is_completion:
                old_turn = old.get("completed_turn") if old else None
                if not turn or turn != old_turn:
                    self._completion_seq += 1
                    self._completions.append(
                        {
                            "provider": provider,
                            "sequence": self._completion_seq,
                            "at": now,
                        }
                    )
                    self._completions = self._completions[-64:]
                    self._sessions[key]["completed_turn"] = turn or str(self._completion_seq)

            self._recent_events.insert(
                0,
                {
                    "provider": provider,
                    "state": state,
                    "event": event_name,
                    "at": round(now, 3),
                },
            )
            self._recent_events = self._recent_events[:12]

        self._refresh_and_broadcast()
        return {"ok": True, "provider": provider, "state": state}

    def acknowledge_all(self) -> None:
        with self._lock:
            for item in self._sessions.values():
                if item.get("state") in ("completed_unread", "failed"):
                    item["state"] = "idle"
        self._refresh_and_broadcast()

    def clear_test_sessions(self) -> None:
        with self._lock:
            self._sessions = {k: v for k, v in self._sessions.items() if k[1] != "console-test"}
        self._refresh_and_broadcast()

    def reset_provider(self, provider: str) -> None:
        """清掉某个 provider 的全部会话，包括真实会话（联调专用）。

        联调推送走 console-test 会话，但同一个 provider 下往往还挂着真实会话。
        快照按 provider 取最高优先级，真实会话的 running(3) 会压掉测试的
        failed(2) / completed_unread(1)，表现就是「点了联调按钮，界面毫无反应」。
        所以联调期间要让测试状态独占该 provider；下一次真实事件到来会自动恢复。
        """
        with self._lock:
            self._sessions = {k: v for k, v in self._sessions.items() if k[0] != provider}
        self._refresh_and_broadcast()

    def add_notification(self, body: Dict[str, Any]) -> Dict[str, Any]:
        """Queue a reminder bubble for the desktop pet.

        Accepts: title, body, source, url, ttl, id. Duplicate ids are ignored
        while still active, so a re-run automation cannot spam the screen.
        """
        title = str(body.get("title") or "提醒").strip()[:80] or "提醒"
        text = str(body.get("body") or body.get("message") or "").strip()[:400]
        if not text:
            return {"ok": False, "error": "Missing body"}
        source = str(body.get("source") or "AI").strip()[:40] or "AI"
        url = str(body.get("url") or "").strip()[:500]
        nid = str(body.get("id") or "").strip()[:80]
        try:
            ttl = float(body.get("ttl", 300))
        except (TypeError, ValueError):
            ttl = 300.0
        ttl = max(30.0, min(3600.0, ttl))
        now = time.time()
        with self._lock:
            if nid and nid in self._notification_ids:
                return {"ok": True, "duplicate": True, "id": nid}
            if not nid:
                nid = uuid.uuid4().hex[:12]
            while nid in self._notification_ids:
                nid = uuid.uuid4().hex[:12]
            self._notification_ids.add(nid)
            self._notifications.insert(0, {
                "id": nid,
                "title": title,
                "body": text,
                "source": source,
                "url": url,
                "at": now,
                "expires_at": now + ttl,
            })
            self._notifications = self._notifications[:16]
        self._refresh_and_broadcast()
        return {"ok": True, "id": nid}

    def acknowledge_notifications(self, ids: Optional[List[str]] = None,
                                  all_items: bool = False) -> Dict[str, Any]:
        """Mark queued reminders as seen so they do not reappear on next poll."""
        with self._lock:
            if all_items or not ids:
                removed = len(self._notifications)
                self._notifications = []
                self._notification_ids = set()
            else:
                wanted = set(str(v) for v in ids)
                before = len(self._notifications)
                self._notifications = [
                    n for n in self._notifications if n.get("id") not in wanted
                ]
                for nid in wanted:
                    self._notification_ids.discard(nid)
                removed = before - len(self._notifications)
        self._refresh_and_broadcast()
        return {"ok": True, "removed": removed}

    def get_notifications(self) -> List[Dict[str, Any]]:
        now = time.time()
        with self._lock:
            alive = [n for n in self._notifications if float(n.get("expires_at", 0)) > now]
            if len(alive) != len(self._notifications):
                self._notifications = alive
                self._notification_ids = {str(n.get("id")) for n in alive}
            return [dict(n) for n in alive]

    def _build_snapshot(self) -> Dict[str, Any]:
        now = time.time()

        with self._lock:
            # Auto-decay stale sessions so crashes never leave rear screen stuck
            alive_sessions: Dict[Tuple[str, str], Dict[str, Any]] = {}
            for key, item in self._sessions.items():
                age = now - float(item.get("at", 0))
                st = item.get("state", "idle")
                # running auto-decays quickly: WorkBuddy heartbeats every few
                # seconds while active, so a 90s TTL never drops a live agent,
                # but guarantees a crashed/interrupted run shows idle instead
                # of being stuck on "running" forever.
                # failed stays visible 180s so errors are not missed;
                # completed_unread decays to idle after only 30s.
                if st == "running":
                    ttl = 90.0
                elif st == "waiting_user":
                    ttl = 300.0
                elif st == "failed":
                    ttl = 180.0
                else:
                    ttl = 30.0
                if age < ttl and st != "idle":
                    alive_sessions[key] = item
            self._sessions = alive_sessions

            # Prune completions older than 30s
            self._completions = [
                c for c in self._completions if now >= float(c.get("at", 0)) and float(c.get("at", 0)) + 30.0 >= now
            ]

            alive_notifications = [
                n for n in self._notifications
                if float(n.get("expires_at", 0)) > now
            ]
            if len(alive_notifications) != len(self._notifications):
                self._notifications = alive_notifications
                self._notification_ids = {str(n.get("id")) for n in alive_notifications}

            providers: Dict[str, str] = {p: "idle" for p in PROVIDERS}
            pins: Dict[str, Tuple[float, str]] = {}
            for item in self._sessions.values():
                p = item["provider"]
                st = item["state"]
                if PRIORITY.get(st, 0) > PRIORITY.get(providers[p], 0):
                    providers[p] = st
                until = float(item.get("pinned_until") or 0)
                if until > now and (p not in pins or until > pins[p][0]):
                    pins[p] = (until, st)
            # 联调锁定优先：让控制台推的测试状态在 25 秒内盖过该 provider 的真实状态
            for p, (_, st) in pins.items():
                providers[p] = st

            if self._agy_ax_waiting and providers.get("antigravity") == "running":
                providers["antigravity"] = "waiting_user"

            combined = max(providers.values(), key=PRIORITY.get)

            # 静默收敛：running 的 TTL 是 90s，会把「其实早就停下」的任务继续挂成
            # running。桌面端靠自己的 last_event_at 判据 22 秒就趴睡了，网页端却要
            # 等服务端 TTL 掉到 idle 再多等 22 秒（≈112 秒），两边观感完全对不上。
            # 这里把桌面端那条判据做进快照，网页/安卓端直接消费，不必各自实现
            # —— 也避免客户端自己用 server_time 推算时被「只在状态变化才推送」骗到。
            silent = False
            if self._last_event_at > 0 and (now - self._last_event_at) > SILENT_AFTER:
                active_states = [v for v in providers.values() if v != "idle"]
                silent = bool(active_states) and all(v == "running" for v in active_states)

            phone_count = sum(1 for role in self._subscribers.values() if role == "phone")
            total_clients = len(self._subscribers)

            return {
                "hub_online": True,
                "stale": False,
                "providers": providers,
                "combined": combined,
                "silent": silent,
                # 静默时长（秒）：客户端用它把「困倦计时」回拨到最后一次事件的时刻，
                # 否则静默收敛的那一刻才刚把 idleStart 归零，还要再白等 22 秒。
                "silent_for": round(now - self._last_event_at, 1) if silent else 0.0,
                "completion_epoch": self._completion_epoch,
                "completions": list(self._completions[-16:]),
                "notifications": [dict(n) for n in self._notifications],
                "connected_phones": phone_count,
                "connected_clients": total_clients,
                "server_time": now,
                "last_event_at": self._last_event_at,
            }

    def _snapshot_key(self, snap: Dict[str, Any]) -> str:
        seqs = [(c.get("provider"), c.get("sequence")) for c in snap.get("completions", [])]
        notif_ids = [n.get("id") for n in snap.get("notifications", [])]
        key_obj = {
            "providers": snap["providers"],
            "combined": snap["combined"],
            # silent 必须进 key：静默收敛的那个瞬间 providers 还没变（要等 90s TTL），
            # 只有 silent 从 False 翻成 True。不带上它就永远不广播，客户端只能干等 TTL。
            "silent": snap.get("silent", False),
            "completion_epoch": snap.get("completion_epoch", ""),
            "completion_seqs": seqs,
            "notification_ids": notif_ids,
            "connected_phones": snap.get("connected_phones", 0),
        }
        return json.dumps(key_obj, sort_keys=True)

    def _refresh_and_broadcast(self) -> None:
        snap = self._build_snapshot()
        key = self._snapshot_key(snap)
        changed = False
        with self._lock:
            self._current = snap
            if key != self._last_payload_str:
                self._last_payload_str = key
                changed = True
        if changed:
            self._broadcast(snap)

    def _poll_antigravity_permission_ui(self) -> None:
        """macOS-only lightweight Accessibility check while Antigravity is running.
        Detects native permission/question cards (e.g. Allow...? / Yes, allow this time /
        Skip + Submit / Waiting for user input.) without reading text inputs or storing text.
        Gracefully no-ops if Accessibility permission is not granted or on non-macOS."""
        if platform.system() != "Darwin":
            return
        now = time.time()
        if now < self._agy_ax_backoff_until or now < self._agy_ax_next_check:
            return
        with self._lock:
            agy_running = any(
                item.get("provider") == "antigravity" and item.get("state") == "running"
                for item in self._sessions.values()
            )
        if not agy_running:
            self._agy_ax_waiting = False
            return

        self._agy_ax_next_check = now + 0.65
        jxa = (
            'var se = Application("System Events");'
            'var procs = se.applicationProcesses.whose({name: {_contains: "Antigravity"}});'
            'if (procs.length === 0) { "NO_PROC"; } else {'
            '  var p = procs[0];'
            '  var found = false, hasSkip = false, hasSubmit = false;'
            '  try {'
            '    var wins = p.windows();'
            '    for (var w = 0; w < Math.min(wins.length, 2) && !found; w++) {'
            '      var elems = wins[w].entireContents();'
            '      var limit = Math.min(elems.length, 320);'
            '      for (var i = 0; i < limit && !found; i++) {'
            '        try {'
            '          var el = elems[i];'
            '          var role = el.role();'
            '          if (role === "AXTextField" || role === "AXTextArea") continue;'
            '          if (role !== "AXButton" && role !== "AXStaticText") continue;'
            '          var txt = "";'
            '          try { txt = String(el.title() || el.description() || el.value() || ""); } catch (e) {}'
            '          if (!txt || txt.length > 120) continue;'
            '          if (txt === "Skip") hasSkip = true;'
            '          if (txt === "Submit") hasSubmit = true;'
            '          if (txt.indexOf("Yes, allow this time") !== -1 ||'
            '              txt.indexOf("Waiting for user input") !== -1 ||'
            '              /^Allow .+\\?$/.test(txt) ||'
            '              (hasSkip && hasSubmit)) { found = true; }'
            '        } catch (e) {}'
            '      }'
            '    }'
            '    found ? "WAITING" : "NONE";'
            '  } catch (e) { "AX_ERR"; }'
            '}'
        )
        try:
            proc = subprocess.run(
                ["osascript", "-l", "JavaScript", "-e", jxa],
                capture_output=True,
                text=True,
                timeout=0.55,
                check=False,
            )
            out = (proc.stdout or "").strip()
            if "AX_ERR" in out or proc.returncode != 0:
                self._agy_ax_waiting = False
                self._agy_ax_backoff_until = now + 60.0
                return
            self._agy_ax_waiting = (out == "WAITING")
        except Exception:
            self._agy_ax_waiting = False
            self._agy_ax_backoff_until = now + 30.0

    def _watch_loop(self) -> None:
        while not self._stop_event.is_set():
            try:
                self._poll_antigravity_permission_ui()
                self._refresh_and_broadcast()
            except Exception:
                pass
            self._stop_event.wait(self.poll_interval)

    def get_current(self) -> Dict[str, Any]:
        with self._lock:
            return dict(self._current)

    def get_recent_events(self) -> List[Dict[str, Any]]:
        with self._lock:
            return list(self._recent_events)

    def get_connected_counts(self) -> Tuple[int, int]:
        with self._lock:
            phones = sum(1 for role in self._subscribers.values() if role == "phone")
            return phones, len(self._subscribers)

    def subscribe(self, role: str = "phone") -> queue.Queue:
        q: queue.Queue = queue.Queue(maxsize=16)
        with self._lock:
            self._subscribers[q] = "preview" if role == "preview" else "phone"
        self._refresh_and_broadcast()
        return q

    def unsubscribe(self, q: queue.Queue) -> None:
        with self._lock:
            self._subscribers.pop(q, None)
        self._refresh_and_broadcast()

    def _broadcast(self, payload: Dict[str, Any]) -> None:
        data = json.dumps(payload, ensure_ascii=False)
        with self._lock:
            subs = list(self._subscribers.keys())
        for q in subs:
            try:
                q.put_nowait(data)
            except queue.Full:
                try:
                    q.get_nowait()
                    q.put_nowait(data)
                except queue.Empty:
                    pass


class LanDiscoveryResponder:
    """UDP broadcaster responder on port 8766 so the Android app discovers the PC in < 0.5s."""

    def __init__(self, http_port: int, discovery_port: int = DISCOVERY_PORT):
        self.http_port = http_port
        self.discovery_port = discovery_port
        self._stop = threading.Event()
        self._sock: Optional[socket.socket] = None
        self._thread = threading.Thread(target=self._run, daemon=True)

    def start(self) -> None:
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        if self._sock:
            try:
                self._sock.close()
            except OSError:
                pass

    def _run(self) -> None:
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.bind(("0.0.0.0", self.discovery_port))
            sock.settimeout(1.0)
            self._sock = sock
        except OSError:
            return

        hostname = socket.gethostname().split(".")[0] or "My-PC"
        while not self._stop.is_set():
            try:
                data, addr = sock.recvfrom(512)
                if b"MI_REAR_PET_DISCOVER" in data:
                    lan_ip = get_lan_ip()
                    reply = json.dumps(
                        {
                            "service": "mi-rear-pet",
                            "version": "2.0",
                            "host": hostname,
                            "os": platform.system(),
                            "ip": lan_ip,
                            "port": self.http_port,
                            "url": f"http://{lan_ip}:{self.http_port}/",
                        },
                        ensure_ascii=False,
                    ).encode("utf-8")
                    sock.sendto(reply, addr)
            except socket.timeout:
                continue
            except OSError:
                break


def make_handler(hub: UniversalStatusHub, port: int):
    class PetRequestHandler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, format: str, *args) -> None:
            client_ip = self.client_address[0] if self.client_address else ""
            if client_ip and client_ip not in ("127.0.0.1", "::1"):
                print(f"[局域网设备 {client_ip}] {format % args}", flush=True)

        def _send_bytes(
            self,
            body: bytes,
            content_type: str,
            status: int = HTTPStatus.OK,
            extra_headers: Optional[Dict[str, str]] = None,
            head_only: bool = False,
        ) -> None:
            self.close_connection = True
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Connection", "close")
            self.send_header("Cache-Control", "no-cache, no-store, must-revalidate")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Access-Control-Allow-Private-Network", "true")
            if extra_headers:
                for k, v in extra_headers.items():
                    self.send_header(k, v)
            self.end_headers()
            if not head_only and body:
                self.wfile.write(body)

        def do_HEAD(self) -> None:
            self._handle_get_or_head(head_only=True)

        def do_GET(self) -> None:
            self._handle_get_or_head(head_only=False)

        def _send_json(self, obj: Any, status: int = HTTPStatus.OK) -> None:
            body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
            self._send_bytes(body, "application/json; charset=utf-8", status)

        def _read_json_body(self) -> Dict[str, Any]:
            try:
                length = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                length = 0
            if length <= 0 or length > 256 * 1024:
                return {}
            raw = self.rfile.read(length)
            try:
                parsed = json.loads(raw.decode("utf-8"))
                return parsed if isinstance(parsed, dict) else {}
            except ValueError:
                return {}

        def do_OPTIONS(self) -> None:
            self.close_connection = True
            self.send_response(HTTPStatus.NO_CONTENT)
            self.send_header("Connection", "close")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Access-Control-Allow-Private-Network", "true")
            self.send_header("Access-Control-Allow-Methods", "GET, HEAD, POST, OPTIONS")
            self.send_header("Access-Control-Allow-Headers", "Content-Type")
            self.end_headers()

        def do_POST(self) -> None:
            parsed = urlparse(self.path)
            path = parsed.path

            if path == "/api/event":
                body = self._read_json_body()
                res = hub.accept_event(body)
                self._send_json(res, HTTPStatus.OK if res.get("ok") else HTTPStatus.BAD_REQUEST)
                return

            if path == "/api/test":
                body = self._read_json_body()
                provider = str(body.get("provider", "codex"))
                state = str(body.get("state", "running"))
                if state == "idle":
                    # 「恢复空闲」要真的回到空闲：连真实会话一起清掉，
                    # 否则真实会话还在 running，按一下等于没按。
                    hub.reset_provider(provider)
                    self._send_json({"ok": True, "provider": provider, "state": "idle"})
                    return
                # 联调状态要独占该 provider，否则会被同 provider 的真实会话按优先级压掉。
                hub.reset_provider(provider)
                res = hub.accept_event(
                    {
                        "provider": provider,
                        "state": state,
                        "session": "console-test",
                        "turn": uuid.uuid4().hex[:12],
                        "event": "ConsoleTest",
                        "completion": state == "completed_unread",
                    }
                )
                self._send_json(res, HTTPStatus.OK if res.get("ok") else HTTPStatus.BAD_REQUEST)
                return

            if path == "/api/ack":
                hub.acknowledge_all()
                self._send_json({"ok": True})
                return

            if path == "/api/notify":
                res = hub.add_notification(self._read_json_body())
                self._send_json(res, HTTPStatus.OK if res.get("ok") else HTTPStatus.BAD_REQUEST)
                return

            if path == "/api/notify/ack":
                body = self._read_json_body()
                ids = body.get("ids")
                if not isinstance(ids, list):
                    ids = [str(body["id"])] if body.get("id") else []
                res = hub.acknowledge_notifications(ids=ids, all_items=bool(body.get("all")))
                self._send_json(res)
                return

            if path == "/api/agents/install":
                body = self._read_json_body()
                agent = str(body.get("agent", "")).strip().lower()
                res = hook_manager.install_agent(agent)
                self._send_json(res, HTTPStatus.OK if res.get("ok") else HTTPStatus.BAD_REQUEST)
                return

            if path == "/api/agents/remove":
                body = self._read_json_body()
                agent = str(body.get("agent", "")).strip().lower()
                res = hook_manager.remove_agent(agent)
                self._send_json(res, HTTPStatus.OK if res.get("ok") else HTTPStatus.BAD_REQUEST)
                return

            if path == "/api/launch-config":
                res = save_launch_config(self._read_json_body())
                self._send_json(res, HTTPStatus.OK if res.get("ok") else HTTPStatus.BAD_REQUEST)
                return

            if path == "/api/skin":
                body = self._read_json_body()
                skin = str(body.get("skin") or "").strip()
                if skin not in VALID_SKINS:
                    self._send_json({"ok": False, "error": "invalid skin"}, HTTPStatus.BAD_REQUEST)
                    return
                # 排查用：记录每次皮肤写入的来源，便于定位「皮肤自己变回去」是谁干的
                try:
                    _log = Path.home() / ".local" / "state" / "mi-rear-pet" / "skin_writes.log"
                    _log.parent.mkdir(parents=True, exist_ok=True)
                    with _log.open("a", encoding="utf-8") as _fh:
                        _fh.write(
                            f"{time.strftime('%Y-%m-%d %H:%M:%S')} skin={skin} "
                            f"from={self.client_address[0]} "
                            f"ua={self.headers.get('User-Agent', '-')!r} "
                            f"ref={self.headers.get('Referer', '-')!r}\n"
                        )
                except Exception:
                    pass
                # 写桌宠 cfg，保留现有位置；桌宠每秒轮询 /api/skin 热加载皮肤
                data = {"x": 200, "y": 200, "skin": skin}
                try:
                    raw = json.loads(PET_CFG_PATH.read_text(encoding="utf-8-sig"))
                    if isinstance(raw, dict):
                        if raw.get("x") is not None:
                            data["x"] = raw.get("x")
                        if raw.get("y") is not None:
                            data["y"] = raw.get("y")
                except Exception:
                    pass
                try:
                    PET_CFG_PATH.write_text(
                        json.dumps(data, ensure_ascii=False), encoding="utf-8")
                    self._send_json({"ok": True, "skin": skin})
                except OSError as exc:
                    self._send_json({"ok": False, "error": str(exc)},
                                    HTTPStatus.INTERNAL_SERVER_ERROR)
                return

            if path == "/api/client-log":
                try:
                    length = int(self.headers.get("Content-Length", "0"))
                except ValueError:
                    length = 0
                raw = self.rfile.read(min(max(length, 0), 256 * 1024)) if length > 0 else b""
                text = raw.decode("utf-8", errors="replace").strip()
                if text:
                    log_path = Path.home() / ".local" / "state" / "mi-rear-pet" / "android_client.log"
                    try:
                        log_path.parent.mkdir(parents=True, exist_ok=True)
                        with log_path.open("a", encoding="utf-8") as fh:
                            fh.write(text + "\n")
                    except OSError:
                        pass
                self._send_json({"ok": True})
                return

            self._send_json({"ok": False, "error": "Not Found"}, HTTPStatus.NOT_FOUND)

        def _handle_get_or_head(self, head_only: bool = False) -> None:
            parsed = urlparse(self.path)
            path = parsed.path
            qs = parse_qs(parsed.query)

            if path == "/api/status":
                body = json.dumps(hub.get_current(), ensure_ascii=False).encode("utf-8")
                self._send_bytes(body, "application/json; charset=utf-8", head_only=head_only)
                return

            if path == "/api/info":
                lan_ips = get_lan_ips()
                lan_ip = lan_ips[0]
                lan_url = f"http://{lan_ip}:{port}/"
                apk_ok = APK_PATH.is_file()
                shizuku_ok = SHIZUKU_APK_PATH.is_file()
                apk_vc, apk_vn = _read_apk_manifest_version()
                phones, total = hub.get_connected_counts()
                body = json.dumps(
                    {
                        "version": "2.1",
                        "hostname": socket.gethostname().split(".")[0],
                        "os": platform.system(),
                        "lan_ip": lan_ip,
                        "lan_ips": lan_ips,
                        "port": port,
                        "lan_url": lan_url,
                        "apk_available": apk_ok,
                        "apk_version_code": apk_vc,
                        "apk_version_name": apk_vn,
                        "apk_url": f"http://{lan_ip}:{port}/download/MiRearPet.apk",
                        "apk_size_kb": round(APK_PATH.stat().st_size / 1024, 1) if apk_ok else 0,
                        "shizuku_apk_available": shizuku_ok,
                        "shizuku_apk_url": f"http://{lan_ip}:{port}/download/Shizuku.apk",
                        "shizuku_apk_size_mb": round(SHIZUKU_APK_PATH.stat().st_size / (1024 * 1024), 2) if shizuku_ok else 0,
                        "connected_phones": phones,
                        "connected_clients": total,
                        "recent_events": hub.get_recent_events(),
                    },
                    ensure_ascii=False,
                ).encode("utf-8")
                self._send_bytes(body, "application/json; charset=utf-8", head_only=head_only)
                return

            if path == "/api/client-log":
                log_path = Path.home() / ".local" / "state" / "mi-rear-pet" / "android_client.log"
                content = log_path.read_text(encoding="utf-8", errors="replace") if log_path.is_file() else ""
                self._send_bytes(content.encode("utf-8"), "text/plain; charset=utf-8", head_only=head_only)
                return

            if path == "/api/agents":
                body = json.dumps({"agents": hook_manager.get_agents_status()}, ensure_ascii=False).encode("utf-8")
                self._send_bytes(body, "application/json; charset=utf-8", head_only=head_only)
                return

            if path == "/api/launch-config":
                body = json.dumps(
                    {"ok": True, "config": load_launch_config()}, ensure_ascii=False
                ).encode("utf-8")
                self._send_bytes(body, "application/json; charset=utf-8", head_only=head_only)
                return

            if path == "/api/qr.svg":
                data = (qs.get("data") or [""])[0].strip()
                if not data:
                    data = f"http://{get_lan_ip()}:{port}/"
                try:
                    svg = qrcode_svg.render_svg(data)
                    self._send_bytes(svg.encode("utf-8"), "image/svg+xml; charset=utf-8", head_only=head_only)
                except Exception as exc:
                    self._send_bytes(
                        str(exc).encode("utf-8"), "text/plain; charset=utf-8", HTTPStatus.BAD_REQUEST, head_only=head_only
                    )
                return

            if path == "/download/Shizuku.apk":
                if not SHIZUKU_APK_PATH.is_file():
                    self._send_bytes(
                        b"Shizuku APK not bundled", "text/plain; charset=utf-8", HTTPStatus.NOT_FOUND, head_only=head_only
                    )
                    return
                try:
                    body = SHIZUKU_APK_PATH.read_bytes()
                    self._send_bytes(
                        body,
                        "application/vnd.android.package-archive",
                        HTTPStatus.OK,
                        {"Content-Disposition": 'attachment; filename="Shizuku-v13.6.0.apk"'},
                        head_only=head_only,
                    )
                except OSError:
                    self._send_bytes(
                        b"Internal Error",
                        "text/plain; charset=utf-8",
                        HTTPStatus.INTERNAL_SERVER_ERROR,
                        head_only=head_only,
                    )
                return

            if path == "/download/MiRearPet.apk":
                if not APK_PATH.is_file():
                    self._send_bytes(
                        b"APK not built yet", "text/plain; charset=utf-8", HTTPStatus.NOT_FOUND, head_only=head_only
                    )
                    return
                try:
                    body = APK_PATH.read_bytes()
                    self._send_bytes(
                        body,
                        "application/vnd.android.package-archive",
                        HTTPStatus.OK,
                        {"Content-Disposition": 'attachment; filename="MiRearPet.apk"'},
                        head_only=head_only,
                    )
                except OSError:
                    self._send_bytes(
                        b"Internal Error",
                        "text/plain; charset=utf-8",
                        HTTPStatus.INTERNAL_SERVER_ERROR,
                        head_only=head_only,
                    )
                return

            if path == "/api/notifications":
                body = json.dumps(
                    {"notifications": hub.get_notifications()}, ensure_ascii=False
                ).encode("utf-8")
                self._send_bytes(body, "application/json; charset=utf-8", head_only=head_only)
                return

            if path == "/api/events":
                if head_only:
                    self._send_bytes(b"", "text/event-stream; charset=utf-8", head_only=True)
                    return
                role = (qs.get("role") or ["phone"])[0]
                self._handle_sse(role)
                return

            if path == "/api/skin":
                skin = "default"
                pos = {}
                try:
                    raw = json.loads(PET_CFG_PATH.read_text(encoding="utf-8-sig"))
                    if isinstance(raw, dict):
                        skin = str(raw.get("skin") or "default")
                        if raw.get("x") is not None:
                            pos = {"x": raw.get("x"), "y": raw.get("y")}
                except Exception:
                    pass
                self._send_json({"ok": True, "skin": skin, "valid": list(VALID_SKINS), **pos})
                return

            rel = "index.html" if path in ("/", "") else path.lstrip("/")
            target = resolve_static(rel)
            if target is None:
                self._send_bytes(b"Not Found", "text/plain; charset=utf-8", HTTPStatus.NOT_FOUND, head_only=head_only)
                return

            ctype, _ = mimetypes.guess_type(str(target))
            if not ctype:
                ctype = "application/octet-stream"
            if ctype.startswith("text/") or ctype in ("application/json", "application/javascript", "image/svg+xml"):
                ctype += "; charset=utf-8"

            try:
                body = target.read_bytes()
                self._send_bytes(body, ctype, head_only=head_only)
            except OSError:
                self._send_bytes(
                    b"Internal Error",
                    "text/plain; charset=utf-8",
                    HTTPStatus.INTERNAL_SERVER_ERROR,
                    head_only=head_only,
                )

        def _handle_sse(self, role: str) -> None:
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "text/event-stream; charset=utf-8")
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Connection", "keep-alive")
            self.send_header("X-Accel-Buffering", "no")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.end_headers()

            q = hub.subscribe(role=role)
            try:
                initial = json.dumps(hub.get_current(), ensure_ascii=False)
                self.wfile.write(f"data: {initial}\n\n".encode("utf-8"))
                self.wfile.flush()

                while True:
                    try:
                        data = q.get(timeout=15.0)
                        self.wfile.write(f"data: {data}\n\n".encode("utf-8"))
                        self.wfile.flush()
                    except queue.Empty:
                        self.wfile.write(b": ping\n\n")
                        self.wfile.flush()
            except (BrokenPipeError, ConnectionResetError, OSError):
                pass
            finally:
                hub.unsubscribe(q)

    return PetRequestHandler


class QuietThreadingHTTPServer(ThreadingHTTPServer):
    """Suppress noisy stack traces when mobile browsers sleep or reset keep-alive sockets."""

    daemon_threads = True
    allow_reuse_address = True

    def handle_error(self, request, client_address) -> None:
        exc = sys.exc_info()[1]
        if isinstance(exc, (ConnectionResetError, BrokenPipeError, ConnectionAbortedError, TimeoutError)):
            return
        super().handle_error(request, client_address)


_SINGLETON_HANDLE = None


def _acquire_single_instance() -> bool:
    """防止 server 多开。

    HTTPServer 的 allow_reuse_address=True 在 Windows 上等价于 SO_REUSEADDR，
    会允许多个进程同时绑定同一端口，导致请求被随机分到旧代码进程
    （表现为状态衰减、TTL 等行为时旧时新）。命名互斥体保证全局只有一个实例。
    """
    global _SINGLETON_HANDLE
    import os
    if os.name != "nt":
        return True
    try:
        import ctypes
        from ctypes import wintypes
        k32 = ctypes.WinDLL("kernel32", use_last_error=True)
        k32.CreateMutexW.argtypes = (wintypes.LPVOID, wintypes.BOOL, wintypes.LPCWSTR)
        k32.CreateMutexW.restype = wintypes.HANDLE
        # 互斥名默认固定，保证全局只有一个服务端。允许用环境变量改名：
        # 换端口 + 换互斥名就能在同一台机器上另起一个「测试用」实例而不打架，
        # 打包自检正是靠这个在备用端口上把服务端真正跑一遍（否则第二个实例
        # 直接被这里挡掉，自检永远只能得出「起不来」的错误结论）。
        name = (os.environ.get("MIPET_SERVER_MUTEX") or "").strip() \
            or "Local\\MiRearPetServerSingleton"
        h = k32.CreateMutexW(None, False, name)
        if ctypes.get_last_error() == 183:  # ERROR_ALREADY_EXISTS
            return False
        _SINGLETON_HANDLE = h  # 保活到进程结束，退出时由系统释放
        return True
    except Exception:
        return True  # 拿不到锁也不阻塞服务（降级为原行为）


def main() -> None:
    if not _acquire_single_instance():
        return
    parser = argparse.ArgumentParser(description="AI Status Pet Standalone Server")
    parser.add_argument("--host", default="0.0.0.0", help="Bind host (default: 0.0.0.0)")
    parser.add_argument("--port", type=int, default=8765, help="Bind port (default: 8765)")
    parser.add_argument("--open", action="store_true", help="Auto-open desktop preview & setup console in browser")
    args = parser.parse_args()

    hub = UniversalStatusHub()
    hub.start()

    discovery = LanDiscoveryResponder(http_port=args.port)
    discovery.start()

    server = QuietThreadingHTTPServer((args.host, args.port), make_handler(hub, args.port))

    lan_ip = get_lan_ip()
    console_url = f"http://127.0.0.1:{args.port}/?preview=1"
    phone_url = f"http://{lan_ip}:{args.port}/"

    print("=" * 64)
    print("  AI 状态萌宠 · 通用独立版服务已启动 (v2.0)")
    print("=" * 64)
    print(f"  电脑控制台/预览 : {console_url}")
    print(f"  手机局域网直连  : {phone_url}")
    print(f"  APK 扫码直装    : http://{lan_ip}:{args.port}/download/MiRearPet.apk")
    print(f"  局域网自动发现  : UDP :{DISCOVERY_PORT} 已开启（App 打开自动搜到本机）")
    print(f"  USB 数据线直连  : adb reverse tcp:{args.port} tcp:{args.port}")
    print("=" * 64)

    if args.open:
        import webbrowser

        threading.Timer(0.6, lambda: webbrowser.open(console_url)).start()

    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n正在停止服务...")
    finally:
        discovery.stop()
        hub.stop()
        server.server_close()


if __name__ == "__main__":
    main()
