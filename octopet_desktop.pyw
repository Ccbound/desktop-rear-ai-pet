# -*- coding: utf-8 -*-
"""OctopPet Desktop v3 — 真透明、抗锯齿悬浮桌宠。

渲染：Pillow 3x 超采样 + 高斯模糊光晕 + LANCZOS 缩放（消灭锯齿与色阶带），
      逐像素 alpha 通过 Win32 UpdateLayeredWindow 合成（真透明，非颜色键抠图）。
视觉：复刻 xiaomi-rear-ai-pet 的 cyber-visor 眼（状态四色 / 眨眼 / 注视 /
      眉毛 / 扫描线 / completed 月牙眼 / 空闲时钟）。
交互：拖动移动（记忆位置）；单击 = wink；双击 = 按配置启动当前展示的 AI
      （待机/困倦走默认目标）；右键 = 菜单；Ctrl+Alt+O = 启动/聚焦 Octop。
数据：本机 xiaomi-rear-ai-pet /api/status 1s 轮询。零第三方 UI 库（仅 Pillow）。
"""
import ctypes
import json
import math
import os
import random
import re
import shlex
import shutil
import socket
import sqlite3
import subprocess
import sys
import threading
import webbrowser
import time
import urllib.request
import winreg
from ctypes import wintypes

from PIL import Image, ImageChops, ImageDraw, ImageFilter, ImageFont

# ---------------- 配置 ----------------
W, H = 340, 230          # 悬浮窗尺寸：必须容下 眼睛+眉毛+辉光(~40px)+时钟，否则内容被窗口边界裁掉
CX, CY = W // 2, 100
EYE_W, EYE_H = 34, 46
EYE_DX = 42
BROW_DY = -44
S = 3                                   # 超采样倍率

CYAN   = (0x34, 0xE8, 0xFF)
AMBER  = (0xFF, 0xB8, 0x30)
MINT   = (0x2C, 0xF5, 0x9E)   # 对齐 web COLORS.completed_unread (44,245,158)
CORAL  = (0xFF, 0x48, 0x5C)   # 对齐 web COLORS.failed (255,72,92)
SILVER = (0xD4, 0xE8, 0xFC)

STATE_COLOR = {"running": CYAN, "waiting_user": AMBER,
               "completed_unread": MINT, "failed": CORAL, "idle": SILVER}
STATE_NAME  = {"running": "运行中", "waiting_user": "等你拍板",
               "completed_unread": "已完成", "failed": "出错了", "idle": ""}

# ================= 皮肤系统（桌宠桌面 UI）=================
# 皮肤 = 桌宠在桌面上的整套 UI。两种渲染模式：
#   render="vector" —— 程序化矢量脸（默认，机甲霓虹配色）
#   render="sprite" —— 手绘角色贴图按状态切换（粉紫兔猫等插画皮肤）
# 后期新增皮肤：往 SKINS 加一项，vector 给 colors:{state:(r,g,b)}，
# sprite 给 sprites_dir + 每个状态一张透明 PNG（缺图自动回落矢量、不报错）。
# 并在控制台/配置里选中即可，桌宠启动时按 cfg["skin"] 生效。
SKINS = {
    "default": {
        "name": "默认皮肤",
        "render": "vector",
        "colors": dict(STATE_COLOR),   # 原始配色
    },
    "cat": {
        "name": "粉紫兔猫",
        "render": "sprite",
        "sprites_dir": "assets/skin_cat",
        "fallback_skin": "default",    # 某状态贴图缺失时借用的配色皮肤
        "fit": 0.58,                   # 角色在画布内的占比（留出底部文字带，不遮挡宠物）
        "anchor_y": 0.42,              # 角色垂直中心（上移，脚落在文字带上方）
        # 帧动画状态：优先读 run/ 目录下 run_0.png..run_7.png（或 run_00），
        # 找到几帧播几帧；一张都没有则回落单张 run.png → running.png。
        # 明日按 SOP 生成奔跑帧丢进 assets/skin_cat/run/ 即自动播。
        #
        # fit 可按状态单独覆盖（渲染端 scale = ws * fit / max(im.size)，也就是
        # 「图的长边」决定屏幕上画多大）。各状态贴图四周留白不一样，按长边归一化后
        # 角色在屏幕上的宽度会不齐：idle/run/failed 内容占长边 ~0.96~1.00，
        # waiting_user 只有 0.851、completed_unread 0.841 —— 切过去猫会明显缩一圈。
        # 下面两条把这两个状态按 0.96 的口径放大回去：waiting_user 取 0.654
        # （=0.58*0.96/0.851），completed_unread 理论值 0.662 会顶到窗口上沿 1px，
        # 所以收一点取 0.650。让所有姿势在屏幕上角色宽度一致，不再忽大忽小。
        "animations": {
            "run": {"fps": 10, "dir": "run"},
            # 运行时状态名是 running，配置键是 run；补别名避免回落到坐姿单图
            "running": {"fps": 10, "dir": "run"},
            # 空闲：24 帧耳朵摆动（10fps × 24 = 2.4s 一轮），素材 idle/idle_00..23.png。
            # 只动耳朵、身体不动：耳廓绕耳根旋转，转角按距耳根的距离衰减，
            # 耳根处位移为 0，所以耳朵和头连接的位置不会裂开。
            "idle": {"fps": 10, "dir": "idle"},
            # 困倦趴睡：24 帧呼吸（8fps × 24 = 3s 一轮），素材 sleepy/sleepy_00..23.png。
            # 画布 408×256 与 idle 帧完全一致、角色宽度按 idle 口径对齐（392px），
            # 所以「醒着 ↔ 睡着」之间切换不会有尺寸跳变。
            # 呼吸用整图绕底边中点做各向异性缩放：均匀仿射，不存在局部掩膜，
            # 结构上不可能出现耳朵/尾巴那种「一层动一层不动」的重影。
            "sleepy": {"fps": 8, "dir": "sleepy"},
            "waiting_user": {"fps": 9, "dir": "waiting_user", "fit": 0.654},
            # 已完成：盘坐抱花篮撒花。三张姿势图（抱篮闭眼 / 扬手 / 抱篮睁眼），
            # seq 是「帧序号表」——用重复下标表达每张贴图各停几帧的节奏，
            # 不必真的存 24 张重复 PNG。12fps × 24 步 = 2s 一轮。
            "completed_unread": {"fps": 12, "dir": "completed_unread",
                                 "fit": 0.650,
                                 "seq": [0, 2, 2, 0, 0] + [1] * 13 + [0] * 6},
            # 出错原先是单张静态图，现在改成 12 帧抽泣动画（整图缩放，无局部变形）
            "failed": {"fps": 7, "dir": "failed"},
        },
        # 眨眼：sprite 贴图是静态睁眼图，没有闭眼帧，所以按下面的眼睛位置
        # 用「毛色眼睑 + 上扬眼线」在画布上盖一层（绘制在仿射之前，
        # 因此眨眼会跟着歪头/挤压一起动，不会漂）。
        # 坐标是相对贴图像素的归一化值，换图后需要重新量（_measure_eyes.py）。
        "blink": {
            "failed": {"l": (0.337, 0.414), "r": (0.550, 0.414),
                       "rx": 0.062, "ry": 0.058},
        },
        # 甩尾：对贴图里「尾巴那一块」做绕尾根的旋转，运行时逐帧算角度。
        # 坐标是相对贴图的归一化比例（贴图 592×512 → 尾巴支点 (337,459)）。
        # amp 用「单侧摆」：只朝身体一侧甩，往另一侧甩会把尾巴和身体拉开一道缝。
        # box 必须硬边整块替换（不能羽化混合），否则尾巴会拖一条半透明鬼影。
        "tail_wag": {
            "state": "completed_unread",
            "pivot": (0.5507, 0.8945),
            "box": (0.5473, 0.3984, 0.8649, 1.0078),
            "amp": 7.0,
            "hz": 1.0,
        },
        # 单图状态的程序化动效（注意：这几项目前没有任何代码读取，
        # 是给矢量/未来实现预留的配置，改它不会产生效果，别被误导）
        #   breathe : 呼吸挤压（幅度）  tail : 摆动角度(弧度)
        #   ear     : 耳朵抖动周期(s, 0=关)  bob : 上下浮动(px)
        "sprite_motion": {
            "idle":             {"breathe": 0.018, "tail": 0.05, "ear": 5.5, "bob": 1.2},
            "sleepy":           {"breathe": 0.042, "tail": 0.02, "ear": 9.0, "bob": 2.2},
            "waiting_user":     {"breathe": 0.020, "tail": 0.09, "ear": 3.2, "bob": 1.0},
            "completed_unread": {"breathe": 0.030, "tail": 0.14, "ear": 2.2, "bob": 2.0},
            "failed":           {"breathe": 0.015, "tail": 0.03, "ear": 0.0, "bob": 0.6},
        },
        # 状态文字/描边配色与默认皮肤完全一致（青/琥珀/绿/红）；唯一差异只有图画。
        # apply_skin 只覆盖 STATE_COLOR 的 5 个 key，sleepy 走 SLEEPY 常量，故此处仅列 5 项。
        "colors": {
            "running": CYAN,
            "waiting_user": AMBER,
            "completed_unread": MINT,
            "failed": CORAL,
            "idle": SILVER,
        },
    },
}

# 运行时解析出的 sprite 路径缓存：{(皮肤id, 状态): 绝对路径 或 None}
_SPRITE_PATH_CACHE = {}


def skin_of(skin_id):
    return SKINS.get(skin_id) or SKINS["default"]


def sprite_frames(skin_id, state):
    """返回该皮肤某状态的贴图路径列表（多帧动画按序；单状态一张）。

    解析顺序：
      1) 皮肤 animations[state] 的 dir 下 run_0.png / run_00.png（任意前缀=状态名）
      2) 顶层 state.png 3) 顶层 running.png（sleepy 缺图时借 idle，再借 running）
    全部缺失 → []。
    """
    key = ("frames", skin_id, state)
    if key in _SPRITE_PATH_CACHE:
        return _SPRITE_PATH_CACHE[key]
    frames = []
    skin = skin_of(skin_id)
    if skin.get("render") == "sprite":
        base = os.path.join(PET_DIR, skin.get("sprites_dir", ""))
        anim = (skin.get("animations") or {}).get(state)
        if anim:
            adir = os.path.join(base, anim.get("dir", state))
            prefix = anim.get("prefix") or anim.get("dir") or state
            if os.path.isdir(adir):
                for fn in os.listdir(adir):
                    if (fn.startswith(prefix + "_") and fn.lower().endswith(".png")
                            and not fn.startswith(prefix + "_flip")):
                        frames.append(os.path.join(adir, fn))
                def _frame_no(p):
                    tail = os.path.splitext(os.path.basename(p))[0].rsplit("_", 1)[-1]
                    return int(tail) if tail.isdigit() else 0
                frames.sort(key=_frame_no)
        if not frames:
            cand = os.path.join(base, state + ".png")
            if os.path.exists(cand):
                frames.append(cand)
        # sleepy 优先独立趴睡图；缺则借 idle；再缺由上层回落 vector
        if not frames and state == "sleepy":
            cand = os.path.join(base, "idle.png")
            if os.path.exists(cand):
                frames.append(cand)
    _SPRITE_PATH_CACHE[key] = frames
    return frames


def sprite_path(skin_id, state):
    """返回该皮肤某状态的贴图绝对路径；无皮肤/非 sprite/文件不存在 → None。"""
    fr = sprite_frames(skin_id, state)
    return fr[0] if fr else None


def has_sprite_skin(skin_id):
    """该皮肤是否至少有一张可用状态贴图（决定走 sprite 还是回落 vector）。"""
    skin = skin_of(skin_id)
    if skin.get("render") != "sprite":
        return False
    return any(sprite_path(skin_id, st) for st in STATE_COLOR.keys())


def apply_skin(skin_id):
    """按皮肤 id 覆盖全局 STATE_COLOR；未知皮肤回落 default。"""
    skin = skin_of(skin_id)
    colors = skin.get("colors") or {}
    for st in list(STATE_COLOR.keys()):
        if st in colors:
            STATE_COLOR[st] = tuple(colors[st])


def default_skin():
    """没有配置皮肤时用哪个。

    octopet_desktop.cfg 不进分发（里面是本机的窗口坐标），所以新电脑第一次
    启动时一定走这里。这个包的主角是粉紫兔猫、素材也随包发了，有猫就用猫——
    否则一键启动后看到的是一双青色矢量眼睛，和主人在自己机器上看到的不是一回事。
    控制台里切回「默认皮肤」照样生效，切过之后就以配置为准。
    """
    try:
        if os.path.isdir(os.path.join(PET_DIR, "assets", "skin_cat")):
            return "cat"
    except Exception:
        pass
    return "default"

# AI 名称映射，与 web/index.html 的 PROVIDER_META 保持一致
PROVIDER_NAME = {
    "codex": "Codex", "dsh": "DSH", "antigravity": "AGY", "claude": "Claude",
    "workbuddy": "WorkBuddy", "cursor": "Cursor", "gemini": "Gemini",
    "custom": "Octop", "octop": "Octop",
}
# 多 AI 同时活跃时的展示优先级（与 server.py 的 PRIORITY 对齐，高者先显示）
PRIORITY_LOCAL = {"idle": 0, "completed_unread": 1, "failed": 2,
                  "running": 3, "waiting_user": 4}
ROTATE_SECONDS = 5.0   # 多 AI 时每个状态停留时长，之后轮换到下一个
SLEEPY_AFTER = 22.0    # 进入 idle 后多久趴睡（主人确认 22s 合适，保持不变）
# 静默收敛阈值：连续这么久没有任何 AI 事件，才把「仅剩的 running」强行清成 idle。
# 必须与服务端 running TTL(90s) 对齐：AI 思考时工具调用间隔常达 30~70s，
# 用 22s 会把正常运行的任务误判为停摆 → 强制 idle → 紧接着秒睡（用户报障根因）。
SILENCE_CONVERGE_AFTER = 90.0
DRAG_THRESHOLD = 5     # 左键按下后移动超过这么多像素才算拖拽，否则算单击

SLEEPY = (0x7E, 0x77, 0xD6)   # 困倦紫罗兰 #7E77D6（按主人指定的手机端配色；web COLORS.sleepy 仍为灰蓝）
WAKE_ICE = (0xD4, 0xE8, 0xFC)  # 对齐 web wake_startle 银冰色

# 定时提醒气泡：霓虹描边对话气泡 + 指向眼睛的小尾巴，不抢占系统通知
NOTICE_RECT = (10, 4, 330, 82)
NOTICE_TAIL = ((238, 82), (170, 110), (262, 82))
NOTICE_CLOSE_RECT = (300, 8, 326, 34)
NOTICE_SHOW_SECONDS = 18.0

class Spring:
    """对齐 web makeSpring/stepSpring 的阻尼弹簧（k 刚度 / d 阻尼）。"""
    __slots__ = ("v", "vel", "target", "k", "d")

    def __init__(self, v, k, d):
        self.v = v
        self.vel = 0.0
        self.target = v
        self.k = k
        self.d = d

    def step(self, dt):
        self.vel += (self.target - self.v) * self.k * dt
        self.vel *= math.exp(-self.d * dt)
        self.v += self.vel * dt
        return self.v

SERVER = os.environ.get("MI_REAR_PET_STATUS", "http://127.0.0.1:8765/api/status")
SERVER_START = "http://127.0.0.1:8765/"
def _resource_dir():
    """打包后资源在 exe 同级目录；源码运行时用脚本目录。"""
    if getattr(sys, "frozen", False):
        return os.path.dirname(os.path.abspath(sys.executable))
    return os.path.dirname(os.path.abspath(__file__))

PET_DIR = _resource_dir()

def _find_octop_exe():
    """跨电脑探测 Octop 安装位置；找不到返回空串（点击悬浮窗时不启动）。"""
    override = os.environ.get("OCTOP_EXE", "").strip()
    if override and os.path.exists(override):
        return override
    roots = []
    for drive in ("C:", "D:", "E:"):
        roots += [os.path.join(drive + os.sep, "Program Files", "Octop", "Octop.exe"),
                  os.path.join(drive + os.sep, "Program Files (x86)", "Octop", "Octop.exe")]
    roots.append(os.path.expanduser("~/AppData/Local/Programs/Octop/Octop.exe"))
    for p in roots:
        if os.path.exists(p):
            return p
    return ""

OCTOP_EXE = _find_octop_exe()

# 双击启动配置：服务端 /api/launch-config 写入同一路径，桌宠每次双击即时读取
LAUNCH_CONFIG_PATH = os.path.join(
    os.path.expanduser("~"), ".local", "state", "mi-rear-pet", "launch_config.json"
)
def _candidate_paths(folder, exe):
    """常见安装位置（含 D/E 盘 Program Files，主人本机即 D 盘）。"""
    out = [f"~/AppData/Local/Programs/{folder}/{exe}"]
    for drive in ("C:", "D:", "E:"):
        out += [f"{drive}/Program Files/{folder}/{exe}",
                f"{drive}/Program Files (x86)/{folder}/{exe}"]
    return out


# 当前显示哪个 AI 就自动打开哪个软件：进程路径 > 候选安装路径 > 命令行
APP_PROFILES = {
    "octop": {"images": ("Octop.exe",),
              "paths": tuple([OCTOP_EXE] if OCTOP_EXE else []) + tuple(_candidate_paths("Octop", "Octop.exe")),
              "cmd": ""},
    "workbuddy": {"images": ("WorkBuddy.exe", "CodeBuddy.exe"),
                  "paths": tuple(_candidate_paths("WorkBuddy", "WorkBuddy.exe"))
                           + tuple(_candidate_paths("CodeBuddy", "CodeBuddy.exe")),
                  "cmd": ""},
    "cursor": {"images": ("Cursor.exe",),
               "paths": tuple(_candidate_paths("Cursor", "Cursor.exe")), "cmd": ""},
    "claude": {"images": ("Claude.exe",),
               "paths": tuple(_candidate_paths("Claude", "Claude.exe"))
                        + tuple(_candidate_paths("AnthropicClaude", "Claude.exe")), "cmd": ""},
    "codex": {"images": ("codex.exe",),
              "paths": (
                  "~/AppData/Local/Programs/Codex/resources/codex.exe",
                  "~/AppData/Local/Programs/ChatGPT/resources/codex-cli/codex.exe",
                  "~/AppData/Local/OpenAI/Codex/codex.exe",
              ), "cmd": "codex"},
    "dsh": {"images": ("DeepSeek Harness.exe", "dsh.exe"),
            "paths": (), "cmd": "dsh"},
    "antigravity": {"images": ("Antigravity.exe",),
                    "paths": tuple(_candidate_paths("Antigravity", "Antigravity.exe")),
                    "cmd": "antigravity"},
    "gemini": {"images": ("gemini.exe",),
               "paths": (), "cmd": "gemini"},
}
APP_PROFILES["custom"] = APP_PROFILES["octop"]


def _load_launch_config():
    """读取双击配置；文件缺失/损坏时返回空配置（保持旧行为）。"""
    cfg = {"default_app": "", "default": "", "providers": {}}
    try:
        with open(LAUNCH_CONFIG_PATH, "r", encoding="utf-8") as fh:
            raw = json.load(fh)
        if isinstance(raw, dict):
            cfg["default_app"] = str(raw.get("default_app") or "").strip().lower()
            cfg["default"] = str(raw.get("default") or "").strip()
            provs = raw.get("providers")
            if isinstance(provs, dict):
                for k, v in provs.items():
                    cfg["providers"][str(k).lower()] = str(v or "").strip()
    except Exception:
        pass
    return cfg


def _query_process_path(pid):
    """从 PID 取完整 exe 路径（无需 wmic / PowerShell）。"""
    try:
        h = kernel32.OpenProcess(0x1000, False, int(pid))  # QUERY_LIMITED_INFORMATION
        if not h:
            return ""
        try:
            buf = ctypes.create_unicode_buffer(32768)
            size = wintypes.DWORD(len(buf))
            if kernel32.QueryFullProcessImageNameW(h, 0, buf, ctypes.byref(size)):
                return buf.value
        finally:
            kernel32.CloseHandle(h)
    except Exception:
        pass
    return ""


_PID_CACHE = {}   # image_name -> (timestamp, pids)，避免一次双击跑两次 tasklist


class PROCESSENTRY32W(ctypes.Structure):
    _fields_ = [
        ("dwSize", wintypes.DWORD), ("cntUsage", wintypes.DWORD),
        ("th32ProcessID", wintypes.DWORD), ("th32DefaultHeapID", ctypes.c_void_p),
        ("th32ModuleID", wintypes.DWORD), ("cntThreads", wintypes.DWORD),
        ("th32ParentProcessID", wintypes.DWORD), ("pcPriClassBase", ctypes.c_long),
        ("dwFlags", wintypes.DWORD), ("szExeFile", wintypes.WCHAR * 260),
    ]


try:
    kernel32.CreateToolhelp32Snapshot.argtypes = [wintypes.DWORD, wintypes.DWORD]
    kernel32.CreateToolhelp32Snapshot.restype = wintypes.HANDLE
    kernel32.Process32FirstW.argtypes = [wintypes.HANDLE, ctypes.POINTER(PROCESSENTRY32W)]
    kernel32.Process32FirstW.restype = wintypes.BOOL
    kernel32.Process32NextW.argtypes = [wintypes.HANDLE, ctypes.POINTER(PROCESSENTRY32W)]
    kernel32.Process32NextW.restype = wintypes.BOOL
except Exception:
    pass


def _tasklist_pids(image_name):
    """查同名进程 PID：原生 Toolhelp 快照（毫秒级），失败才回退 tasklist。"""
    name = str(image_name or "").strip()
    if not name:
        return set()
    if not name.lower().endswith(".exe"):
        name += ".exe"
    key = name.lower()
    now = time.time()
    hit = _PID_CACHE.get(key)
    if hit and now - hit[0] < 2.0:
        return set(hit[1])
    pids = set()
    try:
        snap = kernel32.CreateToolhelp32Snapshot(0x00000002, 0)  # TH32CS_SNAPPROCESS
        if snap and snap != ctypes.c_void_p(-1).value:
            entry = PROCESSENTRY32W()
            entry.dwSize = ctypes.sizeof(PROCESSENTRY32W)
            ok = kernel32.Process32FirstW(snap, ctypes.byref(entry))
            while ok:
                if entry.szExeFile.lower() == key:
                    pids.add(entry.th32ProcessID)
                ok = kernel32.Process32NextW(snap, ctypes.byref(entry))
            kernel32.CloseHandle(snap)
    except Exception:
        pids = set()
    if not pids:
        # 回退：仍然隐藏控制台
        try:
            out = subprocess.check_output(
                ["tasklist", "/fi", f"IMAGENAME eq {name}", "/fo", "csv", "/nh"],
                **_hidden_kwargs({"text": True, "errors": "ignore", "timeout": 2,
                                  "stderr": subprocess.DEVNULL})
            )
            for line in out.splitlines():
                parts = line.split('","')
                if len(parts) >= 2 and parts[0].strip('"').lower() == key:
                    try:
                        pids.add(int(parts[1].strip('"')))
                    except ValueError:
                        pass
        except Exception:
            pass
    _PID_CACHE[key] = (now, tuple(pids))
    return pids


def _find_running_process_path(images):
    """优先复用已经运行的程序（拿到真实 exe 路径，便于聚焦旧窗口）。"""
    for image in images:
        for pid in _tasklist_pids(image):
            path = _query_process_path(pid)
            if path and os.path.exists(path):
                return path
    return ""


def _auto_provider_target(provider):
    """按 AI 名称自动定位程序：运行进程 → 安装路径 → 命令行兜底。"""
    p = str(provider or "").strip().lower()
    if p == "custom":
        p = "octop"
    prof = APP_PROFILES.get(p)
    if not prof:
        return ""
    path = _find_running_process_path(prof["images"])
    if path:
        return path
    for raw in prof["paths"]:
        path = os.path.expandvars(os.path.expanduser(raw))
        if path and os.path.exists(path):
            return path
    return prof.get("cmd", "")


def _focus_by_image(image_name):
    """把同名进程已打开的窗口切到前台；成功返回 True。"""
    image_name = str(image_name or "").strip()
    if not image_name:
        return False
    if not image_name.lower().endswith(".exe"):
        image_name += ".exe"
    pids = _tasklist_pids(image_name)
    if not pids:
        return False
    found = []

    @ctypes.WINFUNCTYPE(ctypes.c_bool, wintypes.HWND, wintypes.LPARAM)
    def cb(h, unused):
        if user32.IsWindowVisible(h):
            pid = wintypes.DWORD()
            user32.GetWindowThreadProcessId(h, ctypes.byref(pid))
            if pid.value in pids:
                buf = ctypes.create_unicode_buffer(256)
                user32.GetWindowTextW(h, buf, 256)
                if buf.value:
                    found.append(h)
        return True

    try:
        user32.EnumWindows(cb, 0)
        if found:
            h = found[0]
            if user32.IsIconic(h):
                user32.ShowWindow(h, 9)
            user32.SetForegroundWindow(h)
            return True
    except Exception:
        pass
    return False


def _launch_target(target):
    """启动目标：网址用默认浏览器；exe 先聚焦旧窗口；其余按命令执行。"""
    target = os.path.expandvars(os.path.expanduser(str(target or "").strip().strip('"')))
    if not target:
        return False
    low = target.lower()
    if low.startswith(("http://", "https://", "file://", "mailto:")):
        try:
            if os.name == "nt":
                os.startfile(target)
            else:
                webbrowser.open(target)
            return True
        except Exception:
            return False
    if os.path.exists(target):
        name = os.path.basename(target)
        if name.lower().endswith(".exe") and _focus_by_image(name):
            return True
        try:
            if os.name == "nt":
                os.startfile(target)
            else:
                subprocess.Popen([target])
            return True
        except Exception:
            pass
    try:
        # 先解析成 exe + 参数，能不用 shell 就不用；必须 shell 时也隐藏控制台
        parts = shlex.split(target, posix=False) if os.name == "nt" else shlex.split(target)
        exe = shutil.which(parts[0].strip('"')) if parts else ""
        if exe:
            subprocess.Popen([exe] + [p.strip('"') for p in parts[1:]],
                             **_hidden_kwargs({"close_fds": (os.name != "nt")}))
        else:
            subprocess.Popen(target, shell=True,
                             **_hidden_kwargs({"close_fds": (os.name != "nt")}))
        return True
    except Exception:
        return False


_URL_RE = re.compile(r"(?:https?://|file://|mailto:)[^\s<>\"'，。；、）)\]]+",
                     re.IGNORECASE)
_SAFE_SCHEMES = ("http://", "https://", "file://", "mailto:")


def _clean_url(u):
    u = str(u or "").strip().strip('"').strip("'").strip("<>")
    return u.rstrip(".,;:!?，。；：！？、）)]】\"'")


def _extract_links(notice):
    """汇总气泡里的可点击链接：url 字段优先，再扫标题与正文中的 URL 文本。

    去重保序、最多 3 条；只放行 http/https/file/mailto，避免误把本地路径当命令执行。
    """
    out = []

    def add(u):
        u = _clean_url(u)
        if u.lower().startswith(_SAFE_SCHEMES) and u not in out and len(out) < 3:
            out.append(u)

    add(notice.get("url"))
    for key in ("title", "body"):
        for hit in _URL_RE.findall(str(notice.get(key) or "")):
            add(hit)
    return out


def _split_by_links(text, links):
    """把一段文本切成 [(片段, 完整 url 或 None)]，链接片段整体保留。"""
    parts, pos = [], 0
    while pos < len(text):
        best = None
        for url in links:
            k = text.find(url, pos)
            if k != -1 and (best is None or k < best[0]):
                best = (k, url)
        if best is None:
            parts.append((text[pos:], None))
            break
        if best[0] > pos:
            parts.append((text[pos:best[0]], None))
        parts.append((best[1], best[1]))
        pos = best[0] + len(best[1])
    return parts


def _wrap_body_with_links(text, font, max_width, max_lines, links):
    """按像素折行，URL 作为整体不拆；返回 (行, 是否被截断)。

    每行是 [(片段, 完整 url 或 None)]，供绘制时把链接文字染色并生成热区，
    避免逐字符折行把链接拦腰截断后无法点击。
    """
    probe = ImageDraw.Draw(Image.new("RGB", (8, 8)))
    lines = []
    for para in str(text or "").splitlines() or [""]:
        cur, cur_text = [], ""
        for part_text, url in _split_by_links(para, links):
            tokens = [part_text] if url else list(part_text)
            for tk in tokens:
                if url and probe.textlength(tk, font=font) > max_width:
                    pieces = list(tk)      # 超长 URL 才逐字符拆，每片仍归属该 url
                else:
                    pieces = [tk]
                for t in pieces:
                    if cur_text and probe.textlength(cur_text + t, font=font) > max_width:
                        lines.append(cur)
                        cur, cur_text = [], ""
                    if cur and cur[-1][1] == url:
                        cur[-1] = (cur[-1][0] + t, url)
                    else:
                        cur.append((t, url))
                    cur_text += t
        if cur:
            lines.append(cur)
    truncated = False
    if len(lines) > max_lines:
        tail = "".join(t for line in lines[max_lines - 1:] for t, _ in line)
        lines = lines[:max_lines - 1] + [[(_fit_line(tail, font, max_width, probe), None)]]
        truncated = True
    return lines, truncated


def _chunks_for_line(text, links):
    """已折行的一行文本 → 分段；兼容链接被折行拆断后的残片。"""
    for url in links:
        if len(text) >= 4 and url.find(text) != -1:
            return [(text, url)]
    return _split_by_links(text, links)


def _draw_line_chunks(d, x, y, chunks, font, s, rects):
    """绘制一行分段文本：链接段蓝色带下划线，并把 1x 命中矩形记入 rects。"""
    cx = x
    for text, url in chunks:
        w = d.textlength(text, font=font)
        if url:
            d.text((cx, y), text, font=font, fill=(24, 95, 165, 255))
            d.line([(cx, y + 26 * s), (cx + w, y + 26 * s)],
                   fill=(133, 183, 235, 255), width=1 * s)
            if rects is not None:
                rects.append((url, (cx / s, y / s - 3,
                                   (cx + w) / s, y / s + 27)))
        else:
            d.text((cx, y), text, font=font, fill=(44, 44, 42, 255))
        cx += w


# 所有子进程隐藏控制台：pythonw 下调用 tasklist/cmd 也会闪黑框
NO_WINDOW_FLAGS = getattr(subprocess, "CREATE_NO_WINDOW", 0x08000000)


def _hidden_kwargs(extra=None):
    """Windows 下统一追加无窗口 + 空 stdin，避免任何控制台闪现。"""
    kw = dict(extra or {})
    if os.name == "nt":
        kw["creationflags"] = kw.get("creationflags", 0) | NO_WINDOW_FLAGS
        kw.setdefault("stdin", subprocess.DEVNULL)
    return kw


# 桌宠服务（server.py）的可靠 python：优先 pythonw.exe（无黑框），再退回当前解释器
def _python_candidates():
    out = []
    # 当前解释器若是 python.exe，优先换成同目录 pythonw.exe（避免拉起 server 弹黑框）
    cur = sys.executable or ""
    if cur.lower().endswith("python.exe"):
        pyw = cur[:-2] + "w.exe"
        if os.path.exists(pyw):
            out.append(pyw)
    out.append(cur)
    local = os.environ.get("LOCALAPPDATA", "")
    if local and os.path.isdir(local):
        base = os.path.join(local, "Python")
        # 新版官方安装：Python\bin\pythonw.exe
        for p in (os.path.join(base, "bin", "pythonw.exe"),):
            if os.path.exists(p):
                out.append(p)
        try:
            for d in sorted(os.listdir(base), reverse=True):
                if d.startswith("pythoncore-"):
                    out.append(os.path.join(base, d, "pythonw.exe"))
        except Exception:
            pass
    # 去重，保持顺序
    seen = set()
    return [p for p in out if p and not (p.lower() in seen or seen.add(p.lower()))]

PY_CANDIDATES = _python_candidates()
SERVER_PORT = os.environ.get("MI_REAR_PET_PORT", "8765")
# WorkBuddy 的 http hook 固定投递到 8798（见 http_bridge.py），桥不在 = 状态不实时。
BRIDGE_PORT = int(os.environ.get("MI_REAR_BRIDGE_PORT", "8798"))
BASE = PET_DIR
CFG = os.path.join(BASE, "octopet_desktop.cfg")
MUTEX_NAME = "Local\\OctopPetDesktopSingleton"
# 本脚本所在目录 = 正式部署目录（自启命令行包含它，用于识别"自己人"）
DEPLOY_DIR = os.path.dirname(os.path.abspath(__file__))
# 自启注册表名：改用部署目录专属名，避免与旧版自启项（不同解释器路径）互撞
RUN_KEY_NAME = "OctopPetDesktop_" + "".join(c for c in DEPLOY_DIR if c.isalnum())[:24]
# 默认启动位置（物理像素）：主人在 2880x1800 屏上实际使用的位置（2628,1504）。
# 其他分辨率下若完全放不下，load_pos() 会自动回退到右下角贴边。
DEFAULT_X = 2628
DEFAULT_Y = 1504

def _font_dirs():
    """跨系统字体搜索目录。"""
    dirs = []
    if os.name == "nt":
        windir = os.environ.get("WINDIR", r"C:\Windows")
        dirs.append(os.path.join(windir, "Fonts"))
    else:
        dirs += ["/System/Library/Fonts", "/Library/Fonts",
                 os.path.expanduser("~/Library/Fonts"), "/usr/share/fonts"]
    return [d for d in dirs if os.path.isdir(d)]

def _font(name, size):
    # 先按绝对路径直接用
    try:
        if os.path.isabs(name) and os.path.exists(name):
            return ImageFont.truetype(name, size)
    except Exception:
        pass
    for d in _font_dirs():
        try:
            return ImageFont.truetype(os.path.join(d, name), size)
        except Exception:
            continue
    return ImageFont.load_default()


class _MONITORINFO(ctypes.Structure):
    _fields_ = [("cbSize", wintypes.DWORD),
                ("rcMonitor", wintypes.RECT),
                ("rcWork", wintypes.RECT),
                ("dwFlags", wintypes.DWORD)]


def _monitor_work_area(hwnd):
    """返回窗口所在显示器的「工作区」矩形 (l, t, r, b)。

    必须用工作区而不是整块屏幕：整屏高度包含底部任务栏，按整屏钳位会让气泡
    底边压在任务栏上（任务栏是普通窗口，会被顶层气泡盖住，看着像气泡"顶到"栏里）。
    rcWork 已经把任务栏、以及贴在边上的停靠栏排除了。
    """
    fallback = (0, 0, user32.GetSystemMetrics(0), user32.GetSystemMetrics(1))
    try:
        MONITOR_DEFAULTTONEAREST = 2
        hmon = user32.MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST)
        if not hmon:
            return fallback
        mi = _MONITORINFO()
        mi.cbSize = ctypes.sizeof(_MONITORINFO)
        if user32.GetMonitorInfoW(hmon, ctypes.byref(mi)):
            r = mi.rcWork
            if r.right > r.left and r.bottom > r.top:
                return (r.left, r.top, r.right, r.bottom)
    except Exception:
        pass
    return fallback

def _fit_line(text, font, max_width, draw):
    text = str(text or "")
    if draw.textlength(text, font=font) <= max_width:
        return text
    while text and draw.textlength(text + "…", font=font) > max_width:
        text = text[:-1]
    return text + "…"

def _wrap_text(text, font, max_width, max_lines=3):
    """按像素宽度折行，中文/URL 都能断；超出用省略号。"""
    probe = ImageDraw.Draw(Image.new("RGB", (8, 8)))
    lines = []
    for para in str(text or "").splitlines() or [""]:
        cur = ""
        for ch in para:
            trial = cur + ch
            if not cur or probe.textlength(trial, font=font) <= max_width:
                cur = trial
            else:
                lines.append(cur)
                cur = ch
        if cur:
            lines.append(cur)
    if len(lines) > max_lines:
        lines = lines[: max_lines - 1] + [
            _fit_line("".join(lines[max_lines - 1:]), font, max_width, probe)
        ]
    return lines

def _wrap_text_smart(text, font, max_width):
    """按词折行：ASCII 串（15:00、12/23）与全角括号内容整体不拆，中文逐字。

    仅供「今日安排」专用排版使用，避免逐字符折行把 15:00 断成 15:0 / 0)，
    也避免把「（12/23 腾讯会议）」拆得七零八落。
    """
    probe = ImageDraw.Draw(Image.new("RGB", (8, 8)))
    src = str(text or "")
    closes = "），,、。；：!?"
    tokens, buf, i = [], "", 0
    while i < len(src):
        ch = src[i]
        if ch in "（(":
            if buf:
                tokens.append(buf)
                buf = ""
            close = "）" if ch == "（" else ")"
            j = src.find(close, i + 1)
            if j != -1:
                tokens.append(src[i:j + 1])
                i = j + 1
                continue
        if ch.isascii() and (ch.isalnum() or ch in ":/-._"):
            buf += ch
            i += 1
            continue
        if buf:
            tokens.append(buf)
            buf = ""
        tokens.append(ch)
        i += 1
    if buf:
        tokens.append(buf)
    lines, cur = [], ""
    for tk in tokens:
        trial = cur + tk
        if not cur or probe.textlength(trial, font=font) <= max_width:
            cur = trial
            continue
        lines.append(cur)
        if tk in closes:
            lines[-1] += tk
            cur = ""
            continue
        cur = tk
        if probe.textlength(cur, font=font) > max_width:
            part = ""
            for ch in cur:
                if part and probe.textlength(part + ch, font=font) > max_width:
                    lines.append(part)
                    part = ch
                else:
                    part += ch
            cur = part
    if cur:
        lines.append(cur)
    return lines

def _cubic_bez(p0, p1, p2, p3, n=28):
    """三次贝塞尔采样点，用于复刻 web 上扬月牙眼。"""
    pts = []
    for i in range(n + 1):
        t = i / n
        u = 1 - t
        pts.append((u*u*u*p0[0] + 3*u*u*t*p1[0] + 3*u*t*t*p2[0] + t*t*t*p3[0],
                    u*u*u*p0[1] + 3*u*u*t*p1[1] + 3*u*t*t*p2[1] + t*t*t*p3[1]))
    return pts


def _quad_bez(p0, p1, p2, n=16):
    """二次贝塞尔采样点。"""
    pts = []
    for i in range(n + 1):
        t = i / n
        u = 1 - t
        pts.append((u*u*p0[0] + 2*u*t*p1[0] + t*t*p2[0],
                    u*u*p0[1] + 2*u*t*p1[1] + t*t*p2[1]))
    return pts


# ---------------- Win32 ----------------
user32 = ctypes.windll.user32
gdi32 = ctypes.windll.gdi32
kernel32 = ctypes.windll.kernel32
try:
    kernel32.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
    kernel32.OpenProcess.restype = wintypes.HANDLE
    kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
    kernel32.QueryFullProcessImageNameW.argtypes = [
        wintypes.HANDLE, wintypes.DWORD, wintypes.LPWSTR, ctypes.POINTER(wintypes.DWORD)
    ]
    kernel32.QueryFullProcessImageNameW.restype = wintypes.BOOL
except Exception:
    pass

class POINT(ctypes.Structure):
    _fields_ = [("x", ctypes.c_long), ("y", ctypes.c_long)]
class SIZE(ctypes.Structure):
    _fields_ = [("cx", ctypes.c_long), ("cy", ctypes.c_long)]
class BLENDFUNCTION(ctypes.Structure):
    _fields_ = [("BlendOp", ctypes.c_byte), ("BlendFlags", ctypes.c_byte),
                ("SourceConstantAlpha", ctypes.c_byte), ("AlphaFormat", ctypes.c_byte)]

# 64 位参数类型声明（否则 DefWindowProc 的 LPARAM 溢出）
user32.DefWindowProcW.argtypes = [wintypes.HWND, ctypes.c_uint,
                                  wintypes.WPARAM, wintypes.LPARAM]
user32.DefWindowProcW.restype = ctypes.c_longlong

# 句柄/指针类型（防 64 位截断；返回 BOOL 的显式 c_int，返回句柄的显式 c_void_p）
_gdi = [
    ("CreateCompatibleDC", [wintypes.HDC], wintypes.HDC),
    ("CreateCompatibleBitmap", [wintypes.HDC, ctypes.c_int, ctypes.c_int], wintypes.HBITMAP),
    ("CreateDIBSection", [wintypes.HDC, ctypes.c_void_p, ctypes.c_uint,
                          ctypes.POINTER(ctypes.c_void_p), wintypes.HANDLE, ctypes.c_uint],
     wintypes.HBITMAP),
    ("SelectObject", [wintypes.HDC, wintypes.HGDIOBJ], wintypes.HGDIOBJ),
    ("DeleteObject", [wintypes.HGDIOBJ], wintypes.BOOL),
    ("DeleteDC", [wintypes.HDC], wintypes.BOOL),
    ("BitBlt", [wintypes.HDC, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_int,
                wintypes.HDC, ctypes.c_int, ctypes.c_int, wintypes.DWORD], wintypes.BOOL),
]
for _n, _a, _r in _gdi:
    _f = getattr(gdi32, _n)
    _f.argtypes = _a
    _f.restype = _r
_u = [
    ("GetDC", [wintypes.HWND], wintypes.HDC),
    ("ReleaseDC", [wintypes.HWND, wintypes.HDC], ctypes.c_int),
    ("CreateWindowExW", [wintypes.DWORD, wintypes.LPCWSTR, wintypes.LPCWSTR,
                         wintypes.DWORD, ctypes.c_int, ctypes.c_int, ctypes.c_int,
                         ctypes.c_int, wintypes.HWND, wintypes.HMENU,
                         wintypes.HINSTANCE, wintypes.LPVOID], wintypes.HWND),
    ("DefWindowProcW", [wintypes.HWND, ctypes.c_uint, wintypes.WPARAM,
                        wintypes.LPARAM], ctypes.c_longlong),
    ("RegisterClassExW", [ctypes.c_void_p], ctypes.c_ushort),
    ("UpdateLayeredWindow", [wintypes.HWND, wintypes.HDC, ctypes.c_void_p,
                             ctypes.POINTER(SIZE), wintypes.HDC, ctypes.POINTER(POINT),
                             wintypes.DWORD, ctypes.POINTER(BLENDFUNCTION),
                             wintypes.DWORD], wintypes.BOOL),
    ("GetWindowRect", [wintypes.HWND, ctypes.c_void_p], wintypes.BOOL),
    ("SetWindowPos", [wintypes.HWND, wintypes.HWND, ctypes.c_int, ctypes.c_int,
                      ctypes.c_int, ctypes.c_int, wintypes.UINT], wintypes.BOOL),
    ("SetForegroundWindow", [wintypes.HWND], wintypes.BOOL),
    ("IsWindowVisible", [wintypes.HWND], wintypes.BOOL),
    ("IsIconic", [wintypes.HWND], wintypes.BOOL),
    ("ShowWindow", [wintypes.HWND, ctypes.c_int], wintypes.BOOL),
    ("DestroyWindow", [wintypes.HWND], wintypes.BOOL),
    ("PostQuitMessage", [ctypes.c_int], None),
    ("SetTimer", [wintypes.HWND, ctypes.c_size_t, ctypes.c_uint, ctypes.c_void_p],
     ctypes.c_size_t),
    ("KillTimer", [wintypes.HWND, ctypes.c_size_t], wintypes.BOOL),
    ("RegisterHotKey", [wintypes.HWND, ctypes.c_int, ctypes.c_uint, ctypes.c_uint],
     wintypes.BOOL),
    ("UnregisterHotKey", [wintypes.HWND, ctypes.c_int], wintypes.BOOL),
    ("SetCapture", [wintypes.HWND], wintypes.HWND),
    ("ReleaseCapture", [], wintypes.BOOL),
    ("GetCursorPos", [ctypes.POINTER(POINT)], wintypes.BOOL),
    ("GetWindowThreadProcessId", [wintypes.HWND, ctypes.POINTER(wintypes.DWORD)],
     wintypes.DWORD),
    ("GetWindowTextW", [wintypes.HWND, wintypes.LPWSTR, ctypes.c_int], ctypes.c_int),
    ("LoadCursorW", [wintypes.HINSTANCE, ctypes.c_void_p], wintypes.HANDLE),
    ("SetCursor", [wintypes.HANDLE], wintypes.HANDLE),
    ("TrackPopupMenu", [wintypes.HMENU, ctypes.c_uint, ctypes.c_int, ctypes.c_int,
                        ctypes.c_int, wintypes.HWND, ctypes.c_void_p], ctypes.c_uint),
    ("CreatePopupMenu", [], wintypes.HMENU),
    ("AppendMenuW", [wintypes.HMENU, ctypes.c_uint, ctypes.c_uint, wintypes.LPCWSTR],
     wintypes.BOOL),
    ("DestroyMenu", [wintypes.HMENU], wintypes.BOOL),
    ("GetMessageW", [ctypes.c_void_p, wintypes.HWND, ctypes.c_uint, ctypes.c_uint],
     ctypes.c_int),
]
for _n, _a, _r in _u:
    _f = getattr(user32, _n)
    _f.argtypes = _a
    _f.restype = _r
kernel32.GetModuleHandleW.argtypes = [wintypes.LPCWSTR]
kernel32.GetModuleHandleW.restype = wintypes.HINSTANCE
kernel32.CreateMutexW.argtypes = [wintypes.LPVOID, wintypes.BOOL, wintypes.LPCWSTR]
kernel32.CreateMutexW.restype = wintypes.HANDLE
kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
kernel32.CloseHandle.restype = wintypes.BOOL

WS_EX_TOOLWINDOW = 0x00000080
WS_EX_TOPMOST    = 0x00000008
WS_EX_LAYERED    = 0x00080000
WS_POPUP         = 0x80000000
CS_DBLCLKS       = 0x0008
WM_DESTROY = 0x0002; WM_LBUTTONDOWN = 0x0201; WM_LBUTTONUP = 0x0202
WM_LBUTTONDBLCLK = 0x0203; WM_RBUTTONUP = 0x0205; WM_MOUSEMOVE = 0x0200
WM_TIMER = 0x0113; WM_HOTKEY = 0x0312; WM_SETCURSOR = 0x0020; WM_COMMAND = 0x0111
WM_NCHITTEST = 0x0084; HTCLIENT = 1; HTTRANSPARENT = -1
SM_XVIRTUALSCREEN = 76; SM_YVIRTUALSCREEN = 77
SM_CXVIRTUALSCREEN = 78; SM_CYVIRTUALSCREEN = 79
SW_HIDE = 0
MK_LBUTTON = 0x0001
ULW_ALPHA = 0x00000002
AC_SRC_OVER = 0x00; AC_SRC_ALPHA = 0x01
IDC_HAND = 32513
IDC_HAND_LINK = 32649   # 真正的手型光标，仅用于气泡内链接热区
TPM_RETURNCMD = 0x0100; TPM_LEFTBUTTON = 0x0000
MOD_CONTROL = 0x0002; MOD_ALT = 0x0001; VK_O = 0x4F
HOTKEY_ID = 0xA001
TIMER_ID = 1
NOTICE_TIMER_ID = 2   # 气泡窗动画定时器：甩尾 + 眨眼
NOTICE_ANIM_MS = 70   # 约 14fps，比桌宠主循环慢一点，气泡是"静态提醒"不需要那么高
# 动画节奏：甩尾 0.85 圈/秒（约 1.2 秒一轮），眨眼每次闭 0.16 秒
NOTICE_TAIL_HZ = 0.85
NOTICE_BLINK_SEC = 0.16
# 气泡距屏幕/工作区边缘的最小留白
EDGE_MARGIN = 8

HWND_TOPMOST = -1
SWP_NOSIZE = 0x0001; SWP_NOMOVE = 0x0002; SWP_NOACTIVATE = 0x0010

WNDPROC = ctypes.WINFUNCTYPE(ctypes.c_longlong, wintypes.HWND, ctypes.c_uint,
                             wintypes.WPARAM, wintypes.LPARAM)
class WNDCLASSEXW(ctypes.Structure):
    _fields_ = [("cbSize", ctypes.c_uint), ("style", ctypes.c_uint),
                ("lpfnWndProc", WNDPROC), ("cbClsExtra", ctypes.c_int),
                ("cbWndExtra", ctypes.c_int), ("hInstance", wintypes.HINSTANCE),
                ("hIcon", wintypes.HICON), ("hCursor", wintypes.HANDLE),
                ("hbrBackground", wintypes.HBRUSH), ("lpszMenuName", wintypes.LPCWSTR),
                ("lpszClassName", wintypes.LPCWSTR), ("hIconSm", wintypes.HICON)]
class BITMAPINFOHEADER(ctypes.Structure):
    _fields_ = [("biSize", ctypes.c_uint), ("biWidth", ctypes.c_long),
                ("biHeight", ctypes.c_long), ("biPlanes", ctypes.c_ushort),
                ("biBitCount", ctypes.c_ushort), ("biCompression", ctypes.c_uint),
                ("biSizeImage", ctypes.c_uint), ("biXPelsPerMeter", ctypes.c_long),
                ("biYPelsPerMeter", ctypes.c_long), ("biClrUsed", ctypes.c_uint),
                ("biClrImportant", ctypes.c_uint)]
class BITMAPINFO(ctypes.Structure):
    _fields_ = [("bmiHeader", BITMAPINFOHEADER), ("bmiColors", wintypes.DWORD * 3)]


def lerp(a, b, t):
    return a + (b - a) * max(0.0, min(1.0, t))


# ---------------- 渲染 ----------------
class Renderer:
    def __init__(self):
        self.ws, self.hs = W * S, H * S
        self.font_clock = _font("consola.ttf", 18 * S)
        self.font_name = _font("msyhbd.ttc", 15 * S)
        self.font_bang = _font("arialbd.ttf", 44 * S)  # failed 浮动的 "!"（主人要求放大）
        self.font_notice_title = _font("msyhbd.ttc", 13)
        self.font_notice_src = _font("msyh.ttc", 11)
        self.font_notice_body = _font("msyh.ttc", 11)
        self.font_notice_close = _font("arialbd.ttf", 12)

    @staticmethod
    def _glow_mask(size, rect, radius, blur):
        """半分辨率画光晕掩码再放大（模糊在低分辨率做，省 4 倍开销，视觉无损）。"""
        w2, h2 = size[0] // 2, size[1] // 2
        m = Image.new("L", (w2, h2), 0)
        d = ImageDraw.Draw(m)
        d.rounded_rectangle([v / 2 for v in rect], radius=max(1, int(radius / 2)), fill=255)
        m = m.filter(ImageFilter.GaussianBlur(blur / 2))
        return m.resize(size, Image.BILINEAR)

    @staticmethod
    def _tint(size, rgb, mask, alpha):
        layer = Image.new("RGBA", size, rgb + (0,))
        layer.putalpha(mask.point(lambda v: v * alpha // 255, mode="L"))
        return layer

    def _sprite_layer(self, skin, st):
        """加载并缓存某皮肤某状态的角色贴图（3x 画布尺寸），任意失败返回 None。"""
        if skin == "default":
            return None
        cache = getattr(self, "_sprite_cache", None)
        if cache is None:
            cache = self._sprite_cache = {}
        key = (skin, st)
        if key in cache:
            return cache[key]
        path = sprite_path(skin, st)
        layer = None
        if path:
            try:
                im = Image.open(path).convert("RGBA")
                sk = skin_of(skin)
                fit = float(sk.get("fit", 0.82))
                scale = (self.ws * fit) / max(im.size)
                if scale < 1e-3:
                    scale = 1.0
                nsize = (max(1, int(im.width * scale)),
                         max(1, int(im.height * scale)))
                layer = im.resize(nsize, Image.LANCZOS)
            except Exception:
                layer = None
        cache[key] = layer
        return layer

    def _sprite_frame_layers(self, skin, anim):
        """加载 animations[anim] 的多帧贴图（含水平翻转副本），缓存。

        帧序 = dir 下按文件名排序的 <anim>_N.png；运行目录新增帧后
        调用方清 _SPRITE_PATH_CACHE + _sprite_cache 即可热生效。
        返回 [(正立, 镜像), ...]；无帧 → []。
        """
        cache = getattr(self, "_sprite_frame_cache", None)
        if cache is None:
            cache = self._sprite_frame_cache = {}
        key = (skin, anim)
        if key in cache:
            return cache[key]
        frames = []
        sk = skin_of(skin)
        paths = sprite_frames(skin, anim)
        anim_cfg = (sk.get("animations") or {}).get(anim) or {}
        fit = float(sk.get("fit", 0.82))
        for path in paths:
            try:
                im = Image.open(path).convert("RGBA")
                scale = (self.ws * float(anim_cfg.get("fit", fit))) / max(im.size)
                if scale < 1e-3:
                    scale = 1.0
                im = im.resize((max(1, int(im.width * scale)),
                                max(1, int(im.height * scale))), Image.LANCZOS)
                frames.append((im, im.transpose(Image.FLIP_LEFT_RIGHT)))
            except Exception:
                continue
        cache[key] = frames
        return frames

    def _draw_state_label(self, img, st, col, phase, off_y, provider=""):
        """绘制「WorkBuddy 运行中」这类状态提示条。

        无底板：状态色字 + 深色描边，画在宠物脚下方空白带，不遮挡角色。
        waiting_user 保留呼吸闪烁。
        """
        state_text = STATE_NAME.get(st, "")
        ai_name = PROVIDER_NAME.get(provider, "")
        name = f"{ai_name} · {state_text}".strip() if (ai_name and state_text) else state_text
        if not name:
            return
        a = 255
        if st == "waiting_user":
            a = int(175 + 80 * abs(math.sin(phase * 2)))
        d = ImageDraw.Draw(img, "RGBA")
        f = self.font_name
        tw = d.textlength(name, font=f)
        # 位置：窗口最底部居中（宠物已缩小上移，脚下留白），不遮挡角色
        tx = (self.ws - tw) / 2
        # waiting_user 的白板下沿更低，文字上移一点才贴近宠物；其他状态保持原位
        ty = (H - (42 if st == "waiting_user" else 30)) * S + off_y
        # 纯色状态文字：无底板、无描边、无阴影（主人要求只留有颜色的字）
        d.text((tx, ty), name, font=f, fill=col + (a,))

    @staticmethod
    def _wag_tail(sprite, cfg, phase):
        """把贴图里的尾巴绕尾根旋转一个小角度，返回新图（不改缓存里的原图）。

        两条硬约束，改参数前先读：
          ① 掩膜是**硬边**圆角矩形 + 整块 paste 替换。用羽化椭圆做 alpha 混合的话，
             原图和旋过来的一份各露一半，尾巴左缘会拖一条半透明灰影。
          ② 摆角是**单侧**区间 [-amp, 0]（往身体一侧甩）。往另一侧甩时尾巴左缘
             会和身体拉开一道缝，看着像尾巴飞出去了。
        """
        amp = float(cfg.get("amp", 6.0))
        hz = float(cfg.get("hz", 1.0))
        # PIL 正角度是逆时针（尾巴尖往身体一侧压），所以只取 [0, +amp]。
        # 取负角度会把尾巴往远离身体的一侧甩，左缘和身体之间会拉开一道缝。
        ang = amp * 0.5 * (1.0 - math.cos(2 * math.pi * hz * phase))
        if abs(ang) < 0.35:
            return sprite
        w, h = sprite.size
        pivot = (cfg["pivot"][0] * w, cfg["pivot"][1] * h)
        b = cfg["box"]
        box = (int(b[0] * w), int(b[1] * h),
               min(w, int(b[2] * w)), min(h, int(b[3] * h)))
        rot = sprite.rotate(ang, center=pivot, resample=Image.BICUBIC)
        mask = Image.new("L", sprite.size, 0)
        radius = max(6, int((box[2] - box[0]) * 0.28))
        ImageDraw.Draw(mask).rounded_rectangle(box, radius=radius, fill=255)
        out = sprite.copy()
        out.paste(rot, (0, 0), mask)
        return out

    def _sprite_blink(self, img, skin, st, ox, oy, ssize):
        """给 sprite 贴图补闭眼：毛色眼睑 + 上扬眼线（画在仿射之前）。

        贴图是静态睁眼图，没有闭眼帧。这里按皮肤的 blink 配置（归一化眼位）
        用「环采样取眼周毛色 → 羽化椭圆盖住眼睛 → 画一道月牙眼线」来合成，
        只在配了眼位的状态生效：宁可某些状态不眨，也不要眼睑盖歪。
        """
        cfg = (skin_of(skin).get("blink") or {}).get(st)
        if not cfg:
            return
        sw, sh = ssize
        rx_r = float(cfg.get("rx", 0.062))
        ry_r = float(cfg.get("ry", 0.058))

        def sample(xx, yy):
            xx = max(0, min(img.width - 1, int(xx)))
            yy = max(0, min(img.height - 1, int(yy)))
            return img.getpixel((xx, yy))

        for key in ("l", "r"):
            pos = cfg.get(key)
            if not pos:
                continue
            cx = ox + pos[0] * sw
            cy = oy + pos[1] * sh
            rx = rx_r * sw
            ry = ry_r * sh

            # 眼周毛色：绕眼睛一圈取样，只保留不透明的亮像素取平均，
            # 避开虹膜/睫毛的深色与贴图外的透明区。
            cand = []
            for k in range(16):
                ang = k / 16.0 * math.pi * 2
                r, g, b, al = sample(cx + math.cos(ang) * rx * 1.6,
                                     cy + math.sin(ang) * ry * 1.5)
                if al > 210:
                    cand.append((r + g + b, (r, g, b)))
            if not cand:
                continue
            cand.sort(key=lambda t: -t[0])
            take = cand[:max(2, len(cand) * 2 // 3)]
            fur = tuple(sum(c[1][i] for c in take) // len(take) for i in range(3))

            # 眼线色：眼区里最深的那个不透明像素（虹膜/睫毛色），保持画风一致
            line, lum_min = (120, 96, 130), 999.0
            for yy in range(int(cy - ry), int(cy + ry) + 1, 2):
                for xx in range(int(cx - rx), int(cx + rx) + 1, 2):
                    r, g, b, al = sample(xx, yy)
                    if al <= 210:
                        continue
                    lum = 0.299 * r + 0.587 * g + 0.114 * b
                    if lum < lum_min:
                        lum_min, line = lum, (r, g, b)

            # 毛色眼睑：局部羽化椭圆，边缘不留硬接缝
            x0, y0 = max(0, int(cx - rx * 1.35)), max(0, int(cy - ry * 1.25))
            x1 = min(img.width, int(cx + rx * 1.35) + 1)
            y1 = min(img.height, int(cy + ry * 1.25) + 1)
            if x1 <= x0 or y1 <= y0:
                continue
            patch = Image.new("RGBA", (x1 - x0, y1 - y0), fur + (0,))
            mask = Image.new("L", patch.size, 0)
            ImageDraw.Draw(mask).ellipse(
                (cx - rx * 1.22 - x0, cy - ry * 1.10 - y0,
                 cx + rx * 1.22 - x0, cy + ry * 1.10 - y0), fill=255)
            mask = mask.filter(ImageFilter.GaussianBlur(max(2.0, rx * 0.18)))
            patch.putalpha(mask)
            img.alpha_composite(patch, (x0, y0))

            # 月牙眼线「⌒」：两端略低于眼心，像被挤住的眼睛
            d = ImageDraw.Draw(img, "RGBA")
            d.arc((cx - rx * 0.88, cy - ry * 0.45,
                   cx + rx * 0.88, cy + ry * 0.37),
                  200, 340, fill=line + (255,),
                  width=max(2, int(rx * 0.11)))

    def _frame_sprite(self, img, sprite, st, col, phase, tilt, sx, sy, dy,
                      shiver, oshift, override, particles, skin, provider="",
                      sprite_anim=None, sprite_dx=0.0, dash=0.0, run_dir=1,
                      blink=0.0):
        """sprite 皮肤成帧：贴角色图 → 复用矢量同款仿射动画 → 状态名 → 粒子。

        sprite_anim=(正立,镜像) 为奔跑帧动画的当前帧（优先于 sprite）；
        sprite_dx 水平位移（1x px）；dash>0 时叠加疾跑速度线。
        """
        Ws, Hs = self.ws, self.hs
        sk = skin_of(skin)
        anchor_y = float(sk.get("anchor_y", 0.60))

        # 奔跑帧动画优先于单图（正立/镜像由主循环按朝向选好传入）
        # 修复：render_frame 传入的是"单张当前帧 Image"，不是 (正立,镜像) 元组。
        # 旧代码在此把单张图当元组取下标，导致 running/idle 冲刺每帧抛 TypeError
        # 被 _wndproc 吞掉、画面冻结。这里做类型兼容，单张与二元组都能用。
        if sprite_anim is not None:
            sprite = (sprite_anim[0] if isinstance(sprite_anim, (tuple, list))
                      else sprite_anim)

        # 疾跑：整体前倾（朝运动方向压下去）
        if dash > 0 and st != "running":
            # 前倾是给"真有位移的疾跑"用的；running 是原地打字，前倾会显得歪
            tilt = tilt + run_dir * 0.13 * dash

        # 甩尾：贴图上「尾巴那一块」绕尾根小幅旋转（配置见 SKINS[*]["tail_wag"]）
        wag_cfg = sk.get("tail_wag")
        if wag_cfg and wag_cfg.get("state") == st:
            sprite = self._wag_tail(sprite, wag_cfg, phase)

        # 角色贴到 3x 画布（居中、按 anchor_y 定位、叠加水平位移）
        px = int(Ws * 0.5 - sprite.width * 0.5 + sprite_dx * S)
        py = int(Hs * anchor_y - sprite.height * 0.5)
        img.alpha_composite(sprite, (px, py))

        # ---- 眨眼（必须在仿射之前画，眼睑才会跟着歪头/挤压一起动）----
        if blink > 0.45:
            self._sprite_blink(img, skin, st, px, py, sprite.size)

        # ---- 整脸仿射：歪头 + 果冻挤压 + 弹跳/抖动/漂移（同矢量版算法）----
        off_x = (shiver + oshift[0]) * S
        off_y = (dy + oshift[1]) * S
        ca, sa = math.cos(tilt), math.sin(tilt)
        det = sx * sy
        i00, i01 = ca * sy / det, sa * sy / det
        i10, i11 = -sa * sx / det, ca * sx / det
        fcx, fcy = Ws * 0.5, CY * S
        bbox = img.getbbox()
        if bbox:
            pad = 100
            bx0 = max(0, bbox[0] - pad); by0 = max(0, bbox[1] - pad)
            bx1 = min(Ws, bbox[2] + pad); by1 = min(Hs, bbox[3] + pad)
            crop = img.crop((bx0, by0, bx1, by1))
            lcx, lcy = fcx - bx0, fcy - by0
            a = i00; b = i01
            c = lcx - i00 * (lcx + off_x) - i01 * (lcy + off_y)
            e = i10; f = i11
            dd = lcy - i10 * (lcx + off_x) - i11 * (lcy + off_y)
            crop = crop.transform(crop.size, Image.AFFINE,
                                  (a, b, c, e, f, dd), resample=Image.BILINEAR)
            img.paste((0, 0, 0, 0), (bx0, by0, bx1, by1))
            img.alpha_composite(crop, (bx0, by0))

        # 疾跑速度线：角色身后三道渐隐横线（程序化，无需贴图）
        if dash > 0:
            d = ImageDraw.Draw(img, "RGBA")
            # running 是原地打字动画（没有真实位移方向），两侧都画才是"全力运转"；
            # 其它情况（待机冲刺）只画在身后一侧。
            # 参考图只借了「高度」：y = 142 / 161 / 180（1x，间距 19px，键盘桌面带）。
            # 主人要求：两侧必须镜像对称，长度自上而下递增（上短下长）。
            # 外端点固定 x=20 / x=W-20，镜像后内端点自然对齐。
            base_len = (34.0, 44.0, 54.0)
            sides = (1, -1) if st == "running" else (run_dir,)
            for rd in sides:
                x_out = 20.0 if rd > 0 else W - 20.0
                for i in range(3):
                    w_i = (0.78 + 0.22 * abs(math.sin(phase * 22 + i * 2.1))) * dash
                    ln = base_len[i] * w_i
                    yy = (CY + 41 + i * 19) * S + dy * S * 0.5
                    x_in = x_out + ln if rd > 0 else x_out - ln
                    al = int(130 * dash * (1.0 - i * 0.16) + 45)
                    d.line([(x_out * S, yy), (x_in * S, yy)],
                           fill=col + (max(0, min(255, al)),),
                           width=max(2, int(3.0 * S * w_i)))

        # failed：右上角浮动 "!"（贴图不含警示符，补画一个）
        if st == "failed":
            d = ImageDraw.Draw(img, "RGBA")
            bx = (CX + EYE_DX + 38) * S
            by = (CY - 56) * S + math.sin(phase * 5.2) * 3 * S
            a2 = int(180 + 75 * abs(math.sin(phase * 5.2)))
            d.text((bx, by), "!", font=self.font_bang, fill=col + (a2,))

        # 状态名文字（DOM 层，不随脸旋转）—— 带底板的高对比提示条
        self._draw_state_label(img, st, col, phase, off_y, provider)

        return img.resize((W, H), Image.LANCZOS)

    def frame(self, st, blink, gx, gy, wink_l, wink_r, happy, phase, clock_text,
              provider="", tilt=0.0, sx=1.0, sy=1.0, dy=0.0, shiver=0.0,
              oshift=(0.0, 0.0), override=None, particles=(), skin="default",
              sprite_anim=None, sprite_dx=0.0, dash=0.0, run_dir=1):
        """渲染一帧 RGBA（straight alpha）。

        tilt/sx/sy/dy/shiver/oshift 对齐 web 的头倾斜+果冻挤压+弹跳+抖动+OLED 漂移；
        状态名文字不参与旋转（同 web：文字是 DOM 层，画布只转脸）。
        skin 为 sprite 皮肤（如粉紫兔猫）时，用该状态的手绘贴图替换矢量脸，
        并复用同一套 tilt/sx/sy/dy 仿射动画；贴图缺失则回落矢量绘制。
        """
        Ws, Hs = self.ws, self.hs
        img = Image.new("RGBA", (Ws, Hs), (0, 0, 0, 0))
        col = override or STATE_COLOR.get(st, SILVER)

        # ---- sprite 皮肤：贴手绘角色图（缺图自动回落矢量，不报错）----
        sprite = None if sprite_anim is not None else self._sprite_layer(skin, st)
        if sprite is not None or sprite_anim is not None:
            # 单张 Image 直接传；若是 (正立,镜像) 元组则取正立帧。
            # 旧代码固定 sprite_anim[0]，对单张 Image 取下标会崩 → 画面冻结。
            sprite_img = (sprite_anim[0] if isinstance(sprite_anim, (tuple, list))
                          else sprite_anim) if sprite_anim is not None else None
            return self._frame_sprite(img, sprite or sprite_img, st, col,
                                      phase, tilt, sx, sy, dy, shiver, oshift,
                                      override, particles, skin, provider,
                                      sprite_anim=sprite_anim,
                                      sprite_dx=sprite_dx, dash=dash,
                                      run_dir=run_dir, blink=blink)

        def eye_closed(wink):
            c = blink
            if wink > 0:
                c = max(c, math.sin(min(1.0, wink) * math.pi))
            return c

        alert = 1.0 if st == "failed" else 0.0
        if happy > 0.5:
            # completed：web 版是「两只上扬实心月牙眼」，不再画眉毛
            self._happy_eye(img, (CX - EYE_DX) * S, (CY + 0) * S, col)
            self._happy_eye(img, (CX + EYE_DX) * S, (CY + 0) * S, col)
        else:
            self._visor_eye(img, (CX - EYE_DX) * S, (CY + 0) * S,
                            eye_closed(wink_l), col, gx, gy, alert)
            self._visor_eye(img, (CX + EYE_DX) * S, (CY + 0) * S,
                            eye_closed(wink_r), col, gx, gy, alert)
            self._brow(img, (CX - EYE_DX) * S, (CY + BROW_DY + 0) * S, -1, col, st)
            self._brow(img, (CX + EYE_DX) * S, (CY + BROW_DY + 0) * S, 1, col, st)

        # failed：右上角浮动的 "!" 警示符（对齐 web 版）
        d = ImageDraw.Draw(img, "RGBA")
        if alert > 0.5:
            bx = (CX + EYE_DX + 38) * S
            by = (CY - 56) * S + math.sin(phase * 5.2) * 3 * S
            a = int(180 + 75 * abs(math.sin(phase * 5.2)))
            d.text((bx, by), "!", font=self.font_bang, fill=col + (a,))

        # ---- 整脸仿射变换：歪头旋转 + 果冻挤压 + 弹跳/抖动/OLED 漂移 ----
        # 性能：只对内容包围盒（+余量）做仿射，不做全画布变换
        off_x = (shiver + oshift[0]) * S
        off_y = (dy + oshift[1]) * S
        ca, sa = math.cos(tilt), math.sin(tilt)
        # 前向矩阵 F = R(tilt)·S(sx,sy)，F 逆矩阵（det = sx*sy）
        det = sx * sy
        i00, i01 = ca * sy / det, sa * sy / det
        i10, i11 = -sa * sx / det, ca * sx / det
        fcx, fcy = Ws * 0.5, CY * S
        bbox = img.getbbox()
        if bbox:
            pad = 100   # 3x 余量：旋转外扩 + 位移（±13px*3）+ 抗锯齿边缘
            bx0 = max(0, bbox[0] - pad); by0 = max(0, bbox[1] - pad)
            bx1 = min(Ws, bbox[2] + pad); by1 = min(Hs, bbox[3] + pad)
            crop = img.crop((bx0, by0, bx1, by1))
            lcx, lcy = fcx - bx0, fcy - by0      # 脸部中心（局部坐标）
            a = i00; b = i01
            c = lcx - i00 * (lcx + off_x) - i01 * (lcy + off_y)
            e = i10; f = i11
            dd = lcy - i10 * (lcx + off_x) - i11 * (lcy + off_y)
            crop = crop.transform(crop.size, Image.AFFINE,
                                  (a, b, c, e, f, dd), resample=Image.BILINEAR)
            # 关键：先清空原区域再合成，避免变换前后新旧两帧叠影
            img.paste((0, 0, 0, 0), (bx0, by0, bx1, by1))
            img.alpha_composite(crop, (bx0, by0))

        # 状态名（DOM 层，不随脸旋转；随 bY 轻微浮动）—— 带底板的高对比提示条
        self._draw_state_label(img, st, col, phase, off_y, provider)

        # 3x -> 1x，LANCZOS 抗锯齿收尾
        out = img.resize((W, H), Image.LANCZOS)

        # 粒子统一由 OctopPet._apply_fx 在 1x 成品帧上绘制（sprite 皮肤走的是
        # _frame_sprite 早返回、从不到这里，若在此再画一遍，矢量皮肤会重影）。
        # particles 参数保留仅为兼容旧调用签名。
        return out

    def draw_notice(self, img, notice, now=0.0):
        """在 1x 成品帧上叠加霓虹对话气泡：圆角框 + 指向眼睛的尾巴。"""
        if not notice:
            return
        age = max(0.0, now - float(notice.get("shown_at", now)))
        left = max(0.0, float(notice.get("until", now + 1)) - now)
        fade = min(1.0, age / 0.22, left / 0.45)
        if fade <= 0.01:
            return
        a = int(255 * fade)
        x0, y0, x1, y1 = NOTICE_RECT
        # 霓虹外发光：先画粗描边和尾巴，再模糊叠加
        glow = Image.new("RGBA", img.size, (0, 0, 0, 0))
        gd = ImageDraw.Draw(glow, "RGBA")
        gd.rounded_rectangle([x0, y0, x1, y1], radius=18,
                             outline=(140, 215, 255, int(235 * fade)), width=4)
        gd.polygon(NOTICE_TAIL, fill=(140, 215, 255, int(235 * fade)))
        glow = glow.filter(ImageFilter.GaussianBlur(5))
        img.alpha_composite(glow)

        d = ImageDraw.Draw(img, "RGBA")
        inner = (7, 9, 16, int(238 * fade))
        edge = (224, 246, 255, a)
        d.rounded_rectangle([x0, y0, x1, y1], radius=18,
                            fill=inner, outline=edge, width=2)
        d.polygon(NOTICE_TAIL, fill=inner)
        d.line([NOTICE_TAIL[0], NOTICE_TAIL[1]], fill=edge, width=2)
        d.line([NOTICE_TAIL[1], NOTICE_TAIL[2]], fill=edge, width=2)

        probe = ImageDraw.Draw(Image.new("RGB", (8, 8)))
        title = _fit_line(notice.get("title") or "提醒", self.font_notice_title,
                          (x1 - x0) - 68, probe)
        source = _fit_line(notice.get("source") or "AI", self.font_notice_src,
                           (x1 - x0) - 68, probe)
        d.text((x0 + 14, y0 + 10), title, font=self.font_notice_title,
               fill=(224, 246, 255, a))
        d.text((x0 + 14, y0 + 28), source, font=self.font_notice_src,
               fill=(150, 196, 226, a))
        lines = _wrap_text(notice.get("body") or "", self.font_notice_body,
                           (x1 - x0) - 28, max_lines=2)
        for i, line in enumerate(lines):
            d.text((x0 + 14, y0 + 46 + i * 15), line,
                   font=self.font_notice_body, fill=(212, 232, 252, a))
        cx0, cy0, cx1, cy1 = NOTICE_CLOSE_RECT
        d.text(((cx0 + cx1) / 2, (cy0 + cy1) / 2), "×",
               font=self.font_notice_close, fill=(170, 220, 250, a), anchor="mm")

    def _visor_eye(self, img, cx, cy, closed, col, gx, gy, alert=0.0):
        Ws, Hs = img.size
        # failed：更宽更扁、尖角的机甲警示眼（对齐 web tLW=1.12 / tLH=0.56）
        eh = max(5 * S, EYE_H * S * (1 - closed * 0.92) * (0.60 if alert > 0.5 else 1.0))
        ew = EYE_W * S * (1 + closed * 0.06) * (1.12 if alert > 0.5 else 1.0)
        rad = min(ew, eh) * (0.22 if alert > 0.5 else 0.46)
        rect = [cx - ew / 2, cy - eh / 2, cx + ew / 2, cy + eh / 2]

        # 性能：只在眼睛局部窗口内绘制（辉光模糊代价随面积线性，全画布 -> 局部约 8x 提速）
        pad = 26 * S + 12 * S
        bx0 = max(0, int(rect[0] - pad)); by0 = max(0, int(rect[1] - pad))
        bx1 = min(Ws, int(rect[2] + pad)); by1 = min(Hs, int(rect[3] + pad))
        if bx1 - bx0 < 4 or by1 - by0 < 4:
            return
        lw_, lh_ = bx1 - bx0, by1 - by0
        crop = Image.new("RGBA", (lw_, lh_), (0, 0, 0, 0))
        lcx, lcy = cx - bx0, cy - by0           # 局部坐标
        lrect = [rect[0] - bx0, rect[1] - by0, rect[2] - bx0, rect[3] - by0]

        # 光晕两层：宽而淡 + 窄而亮（模糊产生连续渐变，无色阶）
        for g, blur, alpha in ((26, 26, 95), (10, 11, 175)):
            m = self._glow_mask((lw_, lh_), [lrect[0] - g, lrect[1] - g,
                                             lrect[2] + g, lrect[3] + g], rad + g, blur)
            crop.alpha_composite(self._tint(crop.size, col, m, alpha))

        # 本体
        body = Image.new("L", (lw_, lh_), 0)
        ImageDraw.Draw(body).rounded_rectangle(lrect, radius=int(rad), fill=255)
        layer = Image.new("RGBA", (lw_, lh_), col + (255,))
        layer.putalpha(body)
        crop.alpha_composite(layer)

        # 扫描线（裁剪到本体）
        if eh > 14 * S:
            lines = Image.new("RGBA", (lw_, lh_), (0, 0, 0, 0))
            ld = ImageDraw.Draw(lines)
            step = max(3 * S, int(eh / 11))
            y = lrect[1] + 2 * S
            while y < lrect[3] - S:
                ld.line([lrect[0] + 2 * S, y, lrect[2] - 2 * S, y],
                        fill=(0, 0, 0, 46), width=max(1, S - 1))
                y += step
            la = ImageChops.multiply(lines.split()[3], body)
            lines.putalpha(la)
            crop.alpha_composite(lines)

        # 瞳孔（不透明近黑，同原版）+ 高光
        if closed < 0.5:
            pr = max(5 * S, int(EYE_H * S * 0.17))
            px = lcx + gx * (ew / 2 - pr - 3 * S)
            py = lcy + gy * (eh / 2 - pr - 4 * S)
            d = ImageDraw.Draw(crop, "RGBA")
            # failed：暗红机甲内瞳（对齐 web rgba(45,0,8,0.34)）
            pupil = (45, 6, 12, 240) if alert > 0.5 else (6, 8, 12, 240)
            d.ellipse([px - pr, py - pr, px + pr, py + pr], fill=pupil)
            hr = pr * 0.42
            d.ellipse([px - pr * 0.45, py - pr * 0.62,
                       px - pr * 0.45 + hr * 2, py - pr * 0.62 + hr * 1.5],
                      fill=(255, 255, 255, 235))

        img.alpha_composite(crop, (bx0, by0))

    def _happy_eye(self, img, cx, cy, col):
        """completed：上扬实心月牙眼（复刻 web drawExpressiveEye happy 分支）。"""
        Ws, Hs = img.size
        w = EYE_W * S * 1.12          # web: baseW*1.12
        h = EYE_H * S * 1.08          # web: baseH*1.08
        cw2 = w * 0.56                # web: w*0.56
        topY, botY = -h * 0.42, h * 0.26
        innerPeak = -h * 0.04

        # 外轮廓：三次贝塞尔上沿 + 二次贝塞尔下沿（web moveTo/bezierCurveTo/quadraticCurveTo）
        outline = _cubic_bez((-cw2, botY),
                             (-cw2 * 0.85, topY * 1.15),
                             (cw2 * 0.85, topY * 1.15),
                             (cw2, botY))
        outline += _quad_bez((cw2, botY),
                             (cw2 * 0.92, botY + h * 0.14),
                             (cw2 * 0.72, botY + h * 0.04))
        outline += _quad_bez((cw2 * 0.72, botY + h * 0.04),
                             (0, innerPeak),
                             (-cw2 * 0.72, botY + h * 0.04))
        outline += _quad_bez((-cw2 * 0.72, botY + h * 0.04),
                             (-cw2 * 0.92, botY + h * 0.14),
                             (-cw2, botY))

        # 性能：局部窗口绘制（辉光 blur 14*S 只糊眼睛邻域）
        xs = [p[0] for p in outline]; ys = [p[1] for p in outline]
        pad = 14 * S + 8 * S
        bx0 = max(0, int(cx + min(xs) - pad)); by0 = max(0, int(cy + min(ys) - pad))
        bx1 = min(Ws, int(cx + max(xs) + pad)); by1 = min(Hs, int(cy + max(ys) + pad))
        if bx1 - bx0 < 4 or by1 - by0 < 4:
            return
        lw_, lh_ = bx1 - bx0, by1 - by0
        lcx, lcy = cx - bx0, cy - by0

        mask = Image.new("L", (lw_, lh_), 0)
        ImageDraw.Draw(mask).polygon([(lcx + x, lcy + y) for x, y in outline], fill=255)

        glow = mask.filter(ImageFilter.GaussianBlur(14 * S))
        crop = Image.new("RGBA", (lw_, lh_), (0, 0, 0, 0))
        crop.alpha_composite(self._tint(crop.size, col, glow, 150))

        layer = Image.new("RGBA", (lw_, lh_), col + (255,))
        layer.putalpha(mask)
        crop.alpha_composite(layer)

        # 高光脊（web: strokeStyle rgba(255,255,255,0.42)）
        d = ImageDraw.Draw(crop, "RGBA")
        hi = _quad_bez((-cw2 * 0.52, -h * 0.06), (0, topY * 0.72), (cw2 * 0.42, -h * 0.12))
        d.line([(lcx + x, lcy + y) for x, y in hi],
               fill=(255, 255, 255, 170), width=max(2, S), joint="curve")

        img.alpha_composite(crop, (bx0, by0))

    def _brow(self, img, cx, cy, side, col, st):
        # failed：下压内倾的愤怒浓眉（对齐 web tBrowY=-0.58 / tBrowA 内倾）
        alert = st == "failed"
        alpha = 190 if alert else (110 if st != "idle" else 60)
        w = EYE_W * S * (1.18 if alert else 1.05)
        h = 11 * S * (1.25 if alert else 1.0)
        ang = math.radians((-16 if alert else -4) * side)
        ca, sa = math.cos(ang), math.sin(ang)

        def rot(dx, dy):
            return cx + dx * ca - dy * sa, cy + dx * sa + dy * ca

        pts = [rot(-w / 2, -h * 0.32), rot(0, -h / 2), rot(w / 2, -h * 0.32),
               rot(w / 2, h * 0.30), rot(0, h / 2), rot(-w / 2, h * 0.30)]
        d = ImageDraw.Draw(img, "RGBA")
        d.polygon(pts, fill=col + (alpha,))
        p1 = rot(-w / 2 + 6 * S, -h * 0.30)
        p2 = rot(w / 2 - 6 * S, -h * 0.30)
        d.line([p1, p2], fill=(255, 255, 255, min(200, alpha + 70)), width=max(1, S))


class NoticeWindow:
    """E5 眨眼小泡：白底浅蓝不规则圆角气泡 + 高保真粉紫兔耳猫 + 点链贴角 + 已收到。"""

    # 气泡随文字自适应；顶部额外留白给趴泡猫，左右仍保持紧凑避免靠边被顶远。
    MIN_BW, MAX_BW = 360, 580
    MIN_BH, MAX_BH = 180, 420
    PAD_X = 50
    PAD_BOTTOM = 50
    # 猫咪按气泡宽度缩放，只额外占用所需顶部空间；白色气泡尺寸逻辑保持不变。
    MAX_CAT_W = 200
    CAT_RATIO = 0.644
    # 猫在气泡内的落点（相对气泡左上角，1x 像素）：脸部中心 x、脚底 y。
    # 「替换桌宠」定位就是按这两个值反推窗口坐标的，所以只能有一处定义。
    CAT_ANCHOR_X = 112
    CAT_FOOT_Y = 18
    MAX_PAD_TOP = 120
    MAX_NW = MAX_BW + PAD_X * 2
    MAX_NH = MAX_BH + MAX_PAD_TOP + PAD_BOTTOM
    SS = 2
    # 桌宠可见 UI 在 340x230 窗口内的内缩：眼睛/眉毛区域，不是整个透明窗口。
    UI_PAD_X = 92
    UI_PAD_TOP = 44
    UI_PAD_BOTTOM = 56

    def __init__(self, on_received):
        self.on_received = on_received
        self.notice = None
        self.side = "left"
        self.vside = "top"
        self.style = self._style_for("")
        self.NW, self.NH = 520, 320
        self.BW, self.BH = 420, 220
        self.pad_top = 80
        self.cat_w = 150
        self.bubble_rect = (0, 0, 0, 0)
        self.btn_rect = (0, 0, 0, 0)
        self._pet_rect = (0, 0, 0, 0)
        self._source_text = ""
        self._title_text = ""
        self._body_lines = []
        self._cron_draw = []        # 「今日安排」专用排版指令，空 = 走普通正文
        self._notice_links = []     # 本条气泡的可点击链接（url 字段 + 正文 URL）
        self._orphan_links = []     # 未显示在正文/标题里的链接，需补一行链接文字
        self._link_rects = []       # [(url, 1x 命中矩形)]，由 _draw_base 生成
        self._link_y_rel = 0        # 链接行相对气泡顶的 1x y
        self.hwnd = None
        self.hinstance = None
        self.wndproc = None
        self.bits = None
        self.hbmp = None
        self.hbmp_screen = None
        self.hdc_screen = None
        self.hdc_dib = None
        self.hdc_ulw = None
        self.font_title = _font("msyhbd.ttc", 28 * self.SS)
        self.font_src = _font("msyh.ttc", 18 * self.SS)
        self.font_body = _font("msyh.ttc", 22 * self.SS)
        self.font_time = _font("msyhbd.ttc", 19 * self.SS)
        self.font_link = _font("msyhbd.ttc", 15 * self.SS)
        self.font_btn = _font("msyhbd.ttc", 17 * self.SS)
        # ---- 气泡猫动画（甩尾 + 眨眼）----
        # 静态底图（气泡/文字/按钮，不含猫）只算一次，每帧只重贴猫，
        # 否则 14fps 下每帧都重画整张气泡会明显吃 CPU。
        self._base_frame = None
        self._cat_frames = None      # 甩尾帧序列（按 cat_w 缓存的 1x 图）
        self._cat_blink = None       # 眨眼覆盖层（同上）
        self._cat_cache_w = 0
        self._anim_t0 = 0.0
        self._blink_from = 0.0       # 本次眨眼开始时刻
        self._next_blink = 0.0       # 下次眨眼时刻
        self._timer_on = False
        # 气泡出现时把桌宠本体藏起来：同一只猫不要出现两次（气泡上一只、桌角一只）。
        self.replace_pet = True

    @staticmethod
    def _style_for(key):
        seed = 0
        for i, ch in enumerate(str(key or "notice")):
            seed = (seed * 131 + ord(ch) + i) & 0xFFFFFFFF
        rng = random.Random(seed)
        # 四个角半径取同一个值 —— 主人家要求卡片对称。
        # 仍然从随机数里取，所以不同提醒卡之间圆润程度略有差别，但每张自己
        # 左/右、上/下严格对称（原先四个角各取一个值，看着像手抖画歪的）。
        r = rng.randint(42, 56)
        return {
            "tilt": rng.choice([-3.6, -2.4, -1.2, 1.0, 2.2, 3.4]),
            "radii": (r, r, r, r),
            "sat": ((rng.randint(-10, 10), rng.randint(-8, 6)),
                    (rng.randint(-8, 8), rng.randint(-6, 10))),
            "dot_off": (rng.randint(-4, 4), rng.randint(-3, 3), rng.randint(-2, 2)),
        }

    @staticmethod
    def _blob_points(rect, radii):
        x0, y0, x1, y1 = rect
        tl, tr, br, bl = radii
        pts = []

        def arc(cx, cy, r, a0, a1):
            steps = max(4, int(abs(a1 - a0) / 8))
            for i in range(steps + 1):
                a = math.radians(a0 + (a1 - a0) * i / steps)
                pts.append((cx + math.cos(a) * r, cy + math.sin(a) * r))

        arc(x0 + tl, y0 + tl, tl, 180, 270)
        arc(x1 - tr, y0 + tr, tr, 270, 360)
        arc(x1 - br, y1 - br, br, 0, 90)
        arc(x0 + bl, y1 - bl, bl, 90, 180)
        return pts

    @staticmethod
    def _paste_layer(img, layer, x, y):
        sx0 = max(0, -x); sy0 = max(0, -y)
        sx1 = min(layer.width, img.width - x)
        sy1 = min(layer.height, img.height - y)
        if sx0 >= sx1 or sy0 >= sy1:
            return
        img.alpha_composite(layer.crop((sx0, sy0, sx1, sy1)),
                            (max(0, x), max(0, y)))

    def create(self):
        # 提醒窗可能由独立测试进程创建；必须先声明 DPI 感知，否则 Windows
        # 会把分层窗口按系统缩放插值放大，导致气泡变大、边框发糊。
        try:
            if not user32.SetProcessDpiAwarenessContext(ctypes.c_void_p(-4)):
                user32.SetProcessDPIAware()
        except Exception:
            try:
                user32.SetProcessDPIAware()
            except Exception:
                pass
        self.hinstance = kernel32.GetModuleHandleW(None)
        self.wndproc = WNDPROC(self._wndproc)
        cls = WNDCLASSEXW()
        cls.cbSize = ctypes.sizeof(WNDCLASSEXW)
        cls.style = CS_DBLCLKS
        cls.lpfnWndProc = self.wndproc
        cls.hInstance = self.hinstance
        cls.hCursor = user32.LoadCursorW(None, IDC_HAND)
        cls.lpszClassName = "OctopPetNoticeClass"
        if not user32.RegisterClassExW(ctypes.byref(cls)):
            if kernel32.GetLastError() != 1410:
                raise ctypes.WinError()
        self.hwnd = user32.CreateWindowExW(
            WS_EX_TOOLWINDOW | WS_EX_TOPMOST | WS_EX_LAYERED,
            "OctopPetNoticeClass", "OctopPet Notice",
            WS_POPUP, 0, 0, self.NW, self.NH,
            None, None, self.hinstance, None)
        if not self.hwnd:
            raise ctypes.WinError()
        self._init_dib()
        user32.ShowWindow(self.hwnd, SW_HIDE)

    def _init_dib(self):
        bmi = BITMAPINFO()
        bmi.bmiHeader.biSize = ctypes.sizeof(BITMAPINFOHEADER)
        bmi.bmiHeader.biWidth = self.MAX_NW
        bmi.bmiHeader.biHeight = -self.MAX_NH
        bmi.bmiHeader.biPlanes = 1
        bmi.bmiHeader.biBitCount = 32
        bmi.bmiHeader.biCompression = 0
        bits = ctypes.c_void_p()
        self.hbmp = gdi32.CreateDIBSection(0, ctypes.byref(bmi), 0,
                                           ctypes.byref(bits), None, 0)
        if not self.hbmp or not bits.value:
            raise ctypes.WinError()
        self.bits = bits
        self.hdc_screen = user32.GetDC(0)
        hdc_tmp = gdi32.CreateCompatibleDC(self.hdc_screen)
        self.hbmp_screen = gdi32.CreateCompatibleBitmap(self.hdc_screen,
                                                        self.MAX_NW, self.MAX_NH)
        gdi32.SelectObject(hdc_tmp, self.hbmp_screen)
        gdi32.DeleteDC(hdc_tmp)
        self.hdc_dib = gdi32.CreateCompatibleDC(self.hdc_screen)
        gdi32.SelectObject(self.hdc_dib, self.hbmp)
        self.hdc_ulw = gdi32.CreateCompatibleDC(self.hdc_screen)
        gdi32.SelectObject(self.hdc_ulw, self.hbmp_screen)

    def _present(self, img):
        r, g, b, a = img.split()
        r = ImageChops.multiply(r, a)
        g = ImageChops.multiply(g, a)
        b = ImageChops.multiply(b, a)
        layer = Image.merge("RGBA", (r, g, b, a))
        if layer.size != (self.MAX_NW, self.MAX_NH):
            # DIB 为复用而按最大尺寸创建，行宽固定为 MAX_NW。动态气泡必须
            # 补到最大画布再写入，否则短行按紧凑宽度排列会变成横向条纹。
            canvas = Image.new("RGBA", (self.MAX_NW, self.MAX_NH), (0, 0, 0, 0))
            canvas.paste(layer, (0, 0))
            data = canvas.tobytes("raw", "BGRA")
        else:
            data = layer.tobytes("raw", "BGRA")
        ctypes.memmove(self.bits, data, len(data))
        gdi32.BitBlt(self.hdc_ulw, 0, 0, self.NW, self.NH,
                     self.hdc_dib, 0, 0, 0x00CC0020)
        blend = BLENDFUNCTION(AC_SRC_OVER, 0, 255, AC_SRC_ALPHA)
        user32.UpdateLayeredWindow(
            self.hwnd, self.hdc_screen, None,
            ctypes.byref(SIZE(self.NW, self.NH)), self.hdc_ulw,
            ctypes.byref(POINT(0, 0)), 0,
            ctypes.byref(blend), ULW_ALPHA)

    @staticmethod
    def _in_rect(x, y, rect):
        x0, y0, x1, y1 = rect
        return x0 <= x <= x1 and y0 <= y <= y1

    def _measure_notice(self, notice):
        """按内容选择最小可用气泡尺寸，长文优先换行而不是截断。"""
        self._cron_draw = []
        self._link_rects = []
        self._notice_links = _extract_links(notice)
        self._link_y_rel = 0
        # 正文/标题里没出现过的链接（通常来自 url 字段）：单独补一行链接文字
        self._orphan_links = [u for u in self._notice_links
                              if u not in str(notice.get("body") or "")
                              and u not in str(notice.get("title") or "")]
        # 「今日安排」专用排版：其余通知一律走下面的通用逻辑，不受影响。
        if notice.get("layout") == "cron_summary" and notice.get("rows"):
            self._measure_cron_summary(notice)
            return
        source = f"{notice.get('source') or 'AI'} · 提醒"
        title = str(notice.get("title") or "提醒")
        body = str(notice.get("body") or "").strip()
        probe = ImageDraw.Draw(Image.new("RGB", (8, 8)))
        max_lines = 6 if self._orphan_links else 7

        def wrap_at(width):
            if self._notice_links:
                return _wrap_body_with_links(body, self.font_body, width,
                                             max_lines, self._notice_links)
            plain = _wrap_text(body, self.font_body, width, max_lines=max_lines)
            return plain, any("…" in ln for ln in plain)

        chosen = None
        for bw in range(self.MIN_BW, self.MAX_BW + 1, 20):
            inner_title = (bw - 96) * self.SS
            inner_body = (bw - 110) * self.SS
            title_ok = probe.textlength(title, font=self.font_title) <= inner_title
            source_ok = probe.textlength(source, font=self.font_src) <= inner_title
            lines, truncated = wrap_at(inner_body)
            if title_ok and source_ok and not truncated:
                chosen = (bw, lines)
                break
        if chosen is None:
            bw = self.MAX_BW
            lines, _ = wrap_at((bw - 110) * self.SS)
        else:
            bw, lines = chosen
        if lines:
            bh = 206 + (len(lines) - 1) * 34
        else:
            bh = 190
        self._link_y_rel = 100 + max(1, len(lines)) * 34 + 2
        if self._orphan_links:
            bh += 30          # 补一行链接文字（来自 url 字段）
        self.BW = bw
        self.BH = max(self.MIN_BH, min(self.MAX_BH, bh))
        # 猫宽随气泡宽度缩放，并受气泡高度约束，避免短气泡被大猫压住。
        self.cat_w = min(self.MAX_CAT_W, max(120, round(self.BW * 0.42)),
                         max(120, round(self.BH * 0.62)))
        cat_h = round(self.cat_w * self.CAT_RATIO)
        self.pad_top = max(50, cat_h - 18 + 8)
        self.NW = self.BW + self.PAD_X * 2
        self.NH = self.BH + self.pad_top + self.PAD_BOTTOM
        self._source_text = _fit_line(source, self.font_src,
                                      (self.BW - 96) * self.SS, probe)
        self._title_text = _fit_line(title, self.font_title,
                                     (self.BW - 96) * self.SS, probe)
        self._body_lines = lines

    def _measure_cron_summary(self, notice):
        """「今日安排」专用排版测量：编号 + 时间列 + 名称列，项间留白与细分隔线。

        只作用于 layout='cron_summary' 的气泡；选最小可用气泡宽度，
        名称按词折行，整体高度受 MAX_BH 约束，不会挤压「已收到」按钮。
        """
        s = self.SS
        probe = ImageDraw.Draw(Image.new("RGB", (8, 8)))
        source = f"{notice.get('source') or 'AI'} · 提醒"
        title = str(notice.get("title") or "提醒")
        rows = [(str(hm), str(name)) for hm, name in (notice.get("rows") or [])]
        # 1x 逻辑布局：编号圆 22 + 间隔 10 + 时间列 46 + 间隔 12 = 90
        prefix = 90
        line_h, gap_h = 36, 14       # 行距由通用 34 放松到 36，项间额外留白
        body_top = 100
        bottom_pad = 72 + (30 if self._orphan_links else 0)
        max_body_y = self.MAX_BH - bottom_pad

        def layout_for(bw, allow_truncate):
            name_w = (bw - 68 - prefix) * s
            draw, y, n_lines = [], body_top, 0
            for idx, (hm, name) in enumerate(rows):
                lines = _wrap_text_smart(name, self.font_body, name_w) or [""]
                if idx:
                    draw.append(("sep", y + gap_h / 2, idx, "", ""))
                    y += gap_h
                for j, ln in enumerate(lines):
                    if y > max_body_y:
                        if not allow_truncate:
                            return None
                        return bw, draw, y, n_lines
                    draw.append(("item" if j == 0 else "cont", y, idx,
                                 hm if j == 0 else "", ln))
                    y += line_h
                    n_lines += 1
            if y + bottom_pad > self.MAX_BH and not allow_truncate:
                return None
            return bw, draw, y, n_lines

        candidates = []
        for bw in range(self.MIN_BW, self.MAX_BW + 1, 20):
            if probe.textlength(title, font=self.font_title) > (bw - 96) * s:
                continue
            if probe.textlength(source, font=self.font_src) > (bw - 96) * s:
                continue
            got = layout_for(bw, False)
            if got:
                candidates.append(got)
        if candidates:
            # 优先折行最少（最透气），其次气泡最窄
            candidates.sort(key=lambda c: (c[3], c[0]))
            bw, draw, y = candidates[0][:3]
        else:
            bw, draw, y = layout_for(self.MAX_BW, True)[:3]
        self._link_y_rel = y + 2
        self.BW = bw
        self.BH = max(self.MIN_BH, min(self.MAX_BH, y + bottom_pad))
        self.cat_w = min(self.MAX_CAT_W, max(120, round(self.BW * 0.42)),
                         max(120, round(self.BH * 0.62)))
        cat_h = round(self.cat_w * self.CAT_RATIO)
        self.pad_top = max(50, cat_h - 18 + 8)
        self.NW = self.BW + self.PAD_X * 2
        self.NH = self.BH + self.pad_top + self.PAD_BOTTOM
        self._source_text = _fit_line(source, self.font_src,
                                      (self.BW - 96) * s, probe)
        self._title_text = _fit_line(title, self.font_title,
                                     (self.BW - 96) * s, probe)
        self._body_lines = []
        self._cron_draw = draw

    def _layout(self):
        # 气泡固定在窗口左上：通过窗口定位把它贴近桌宠，避开高 DPI 缩放裁切。
        bx0, by0 = self.PAD_X, self.pad_top
        return (bx0, by0, bx0 + self.BW, by0 + self.BH)

    def _ui_pads(self):
        l, t, r, b = self._pet_rect
        w, h = max(1, r - l), max(1, b - t)
        return (int(round(self.UI_PAD_X * w / 340.0)),
                int(round(self.UI_PAD_TOP * h / 230.0)),
                int(round(self.UI_PAD_BOTTOM * h / 230.0)))

    def _pet_corner_local(self):
        if not self.hwnd:
            return (self.NW - 8, self.NH - 8)
        r = wintypes.RECT()
        user32.GetWindowRect(self.hwnd, ctypes.byref(r))
        pad_x, pad_top, pad_bottom = self._ui_pads()
        px = (self._pet_rect[0] + pad_x if self.side == "left"
              else self._pet_rect[2] - pad_x)
        py = (self._pet_rect[1] + pad_top if self.vside == "top"
              else self._pet_rect[3] - pad_bottom)
        return (max(4, min(self.NW - 4, px - r.left)),
                max(4, min(self.NH - 4, py - r.top)))

    def _position(self, pet_hwnd):
        pr = wintypes.RECT()
        user32.GetWindowRect(pet_hwnd, ctypes.byref(pr))
        self._pet_rect = (pr.left, pr.top, pr.right, pr.bottom)
        vx = user32.GetSystemMetrics(SM_XVIRTUALSCREEN)
        vy = user32.GetSystemMetrics(SM_YVIRTUALSCREEN)
        vw = user32.GetSystemMetrics(SM_CXVIRTUALSCREEN)
        vh = user32.GetSystemMetrics(SM_CYVIRTUALSCREEN)
        # 工作区 = 屏幕减去任务栏/停靠栏；所有最终钳位都用它，避免气泡压在任务栏上
        wa = _monitor_work_area(pet_hwnd)
        pet_cx = (pr.left + pr.right) // 2
        pet_cy = (pr.top + pr.bottom) // 2
        screen_cx = vx + vw // 2
        screen_cy = vy + vh // 2
        side = "left" if pet_cx >= screen_cx else "right"
        vside = "top" if pet_cy >= screen_cy else "bottom"
        # 气泡边缘到桌宠可见 UI 的净距：容得下两颗思考点，又不会明显悬空。
        gap = 28
        bx0, by0, bx1, by1 = self._layout()
        pad_x, pad_top, pad_bottom = self._ui_pads()
        ui_l = pr.left + pad_x
        ui_r = pr.right - pad_x
        ui_t = pr.top + pad_top
        ui_b = pr.bottom - pad_bottom

        def anchor_x(s):
            # 对齐桌宠可见 UI（眼睛区域），不是透明窗口外框。
            return ui_l - gap - bx1 if s == "left" else ui_r + gap - bx0

        def anchor_y(v):
            return ui_t - gap - by1 if v == "top" else ui_b + gap - by0

        if self.replace_pet:
            # 替换模式：气泡上的猫直接坐落在桌宠原来露脸的这块区域中央，
            # 而不是像以前那样贴着桌宠旁边"再养一只猫"。
            ui_cx = (ui_l + ui_r) // 2
            x = ui_cx - (bx0 + self.CAT_ANCHOR_X)
            y = ui_b - (by0 + self.CAT_FOOT_Y)
            self.side = side
            self.vside = vside
            # 钳位到工作区（不含任务栏）：宁可把气泡整体往上抬，也不能压住任务栏；
            # 再留 EDGE_MARGIN 的余量，避免卡片贴着屏幕边被裁掉一角。
            x = max(wa[0] + EDGE_MARGIN, min(x, wa[2] - self.NW - EDGE_MARGIN))
            y = max(wa[1] + EDGE_MARGIN, min(y, wa[3] - self.NH - EDGE_MARGIN))
            user32.SetWindowPos(self.hwnd, 0, x, y, self.NW, self.NH, SWP_NOACTIVATE)
            return

        x, y = anchor_x(side), anchor_y(vside)
        if x < vx or x + self.NW > vx + vw:
            side = "right" if side == "left" else "left"
            x = anchor_x(side)
        if y < vy or y + self.NH > vy + vh:
            vside = "bottom" if vside == "top" else "top"
            y = anchor_y(vside)
        x = max(wa[0] + EDGE_MARGIN, min(x, wa[2] - self.NW - EDGE_MARGIN))
        y = max(wa[1] + EDGE_MARGIN, min(y, wa[3] - self.NH - EDGE_MARGIN))
        self.side = side
        self.vside = vside
        user32.SetWindowPos(self.hwnd, 0, x, y, self.NW, self.NH, SWP_NOACTIVATE)

    def show(self, notice, pet_hwnd):
        self.style = self._style_for(notice.get("id") or notice.get("title") or "")
        self.notice = notice
        self._measure_notice(notice)
        self._base_frame = None      # 换了内容，静态底图要重算
        self._position(pet_hwnd)
        self._redraw()
        # 动画计时从「出现这一刻」开始，眨眼第一次随机 2~4.5 秒后，不会一出现就闭眼
        now = time.time()
        self._anim_t0 = now
        self._blink_from = 0.0
        self._next_blink = now + random.uniform(2.0, 4.5)
        self._start_timer()
        user32.ShowWindow(self.hwnd, 5)
        user32.SetWindowPos(self.hwnd, HWND_TOPMOST, 0, 0, 0, 0,
                            SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE)

    def _start_timer(self):
        if not self.hwnd or self._timer_on:
            return
        user32.SetTimer(self.hwnd, NOTICE_TIMER_ID, NOTICE_ANIM_MS, None)
        self._timer_on = True

    def _stop_timer(self):
        if not self.hwnd or not self._timer_on:
            return
        user32.KillTimer(self.hwnd, NOTICE_TIMER_ID)
        self._timer_on = False

    def hide(self):
        self.notice = None
        self._stop_timer()
        if self.hwnd:
            user32.ShowWindow(self.hwnd, SW_HIDE)

    def _bubble_layer(self):
        s = self.SS
        bw, bh = self.BW * s, self.BH * s
        pad = 60 * s
        layer = Image.new("RGBA", (bw + 2 * pad, bh + 2 * pad), (0, 0, 0, 0))
        d = ImageDraw.Draw(layer, "RGBA")
        rect = [pad, pad, pad + bw, pad + bh]
        radii = [int(v * s) for v in self.style["radii"]]
        d.polygon(self._blob_points(rect, radii), fill=(91, 139, 168, 255))
        inner = [rect[0] + 7 * s, rect[1] + 7 * s,
                 rect[2] - 7 * s, rect[3] - 7 * s]
        d.polygon(self._blob_points(inner, [max(12, v - 7 * s) for v in radii]),
                  fill=(191, 225, 245, 255))
        core = [rect[0] + 13 * s, rect[1] + 13 * s,
                rect[2] - 13 * s, rect[3] - 13 * s]
        d.polygon(self._blob_points(core, [max(10, v - 13 * s) for v in radii]),
                  fill=(255, 255, 255, 255))
        d.rounded_rectangle([rect[2] - 92 * s, rect[1] + 26 * s,
                             rect[2] - 30 * s, rect[1] + 34 * s],
                            radius=4 * s, fill=(232, 245, 255, 255))
        sat1 = self.style["sat"][0]
        sat2 = self.style["sat"][1]
        d.ellipse([pad + 22 * s + sat1[0] * s - 16 * s,
                   pad + 10 * s + sat1[1] * s - 12 * s,
                   pad + 22 * s + sat1[0] * s + 16 * s,
                   pad + 10 * s + sat1[1] * s + 12 * s],
                  fill=(216, 236, 250, 255), outline=(91, 139, 168, 255), width=2 * s)
        d.ellipse([pad + bw - 8 * s + sat2[0] * s - 12 * s,
                   pad + 38 * s + sat2[1] * s - 9 * s,
                   pad + bw - 8 * s + sat2[0] * s + 12 * s,
                   pad + 38 * s + sat2[1] * s + 9 * s],
                  fill=(216, 236, 250, 255), outline=(91, 139, 168, 255), width=2 * s)
        # 左右边框必须垂直：整块气泡不再做倾斜旋转。
        # 之前按 style["tilt"]（-3.6°~+3.4°）整体 rotate，侧边线跟着斜，但正文是
        # 水平画的，两者一错位，观感就像"卡片被摆歪了"。手绘感由四个角不等半径的
        # 圆角和侧边小胶囊保留，不需要靠歪着撑。
        return layer

    def _vector_cat_layer_legacy(self):
        """旧版简化矢量猫，保留作回退参考；当前使用透明高保真素材。"""
        s = self.SS
        layer = Image.new("RGBA", (260 * s, 150 * s), (0, 0, 0, 0))
        d = ImageDraw.Draw(layer, "RGBA")
        outline = (105, 74, 125, 255)
        fur = (228, 199, 244, 255)
        fur_light = (247, 221, 253, 255)
        pink = (244, 160, 196, 255)
        pink_dark = (196, 111, 153, 255)
        white = (255, 248, 253, 255)
        gold = (250, 205, 112, 255)

        def rounded_line(points, fill, width):
            pts = [(x * s, y * s) for x, y in points]
            w = max(1, int(width * s))
            d.line(pts, fill=fill, width=w, joint="curve")
            r = w / 2
            for x, y in (pts[0], pts[-1]):
                d.ellipse([x - r, y - r, x + r, y + r], fill=fill)

        def star(cx, cy, outer, inner, fill, rotation=-90):
            pts = []
            for i in range(10):
                a = math.radians(rotation + i * 36)
                r = outer if i % 2 == 0 else inner
                pts.append(((cx + math.cos(a) * r) * s,
                            (cy + math.sin(a) * r) * s))
            d.polygon(pts, fill=fill)

        # 尾巴从身体右侧绕出，尾尖带一颗小星星。
        d.arc([166 * s, 66 * s, 252 * s, 142 * s], 275, 78,
              fill=outline, width=20 * s)
        d.arc([166 * s, 66 * s, 252 * s, 142 * s], 275, 78,
              fill=fur, width=14 * s)
        star(243, 72, 12, 5.5, gold)

        # 兔耳先画，随后被头和身体压住根部。
        rounded_line([(104, 70), (84, 10)], outline, 36)
        rounded_line([(104, 70), (84, 10)], fur, 30)
        rounded_line([(101, 57), (87, 18)], pink, 10)
        rounded_line([(151, 70), (179, 6)], outline, 36)
        rounded_line([(151, 70), (179, 6)], fur, 30)
        rounded_line([(154, 57), (175, 15)], pink, 10)

        # 圆滚身体与头部。
        d.ellipse([50 * s, 60 * s, 210 * s, 130 * s],
                  fill=fur, outline=outline, width=3 * s)
        d.ellipse([64 * s, 36 * s, 196 * s, 126 * s],
                  fill=fur_light, outline=outline, width=3 * s)

        # 额头星星、闭眼、腮红和小嘴。
        star(130, 60, 11, 5, gold)
        d.arc([86 * s, 74 * s, 116 * s, 98 * s], 200, 340,
              fill=outline, width=3 * s)
        d.arc([144 * s, 74 * s, 174 * s, 98 * s], 200, 340,
              fill=outline, width=3 * s)
        d.ellipse([73 * s, 90 * s, 98 * s, 108 * s], fill=(244, 160, 196, 190))
        d.ellipse([162 * s, 90 * s, 187 * s, 108 * s], fill=(244, 160, 196, 190))
        d.ellipse([107 * s, 94 * s, 153 * s, 117 * s], fill=white)
        d.polygon([(125 * s, 96 * s), (135 * s, 96 * s), (130 * s, 103 * s)],
                  fill=pink_dark)
        d.arc([115 * s, 101 * s, 130 * s, 113 * s], 0, 95,
              fill=pink_dark, width=2 * s)
        d.arc([130 * s, 101 * s, 145 * s, 113 * s], 85, 180,
              fill=pink_dark, width=2 * s)

        # 两只前爪搭在气泡上沿，形成“趴着”的感觉。
        d.ellipse([76 * s, 106 * s, 118 * s, 142 * s],
                  fill=fur_light, outline=outline, width=3 * s)
        d.ellipse([142 * s, 106 * s, 184 * s, 142 * s],
                  fill=fur_light, outline=outline, width=3 * s)
        d.arc([88 * s, 121 * s, 98 * s, 134 * s], 250, 90,
              fill=pink_dark, width=2 * s)
        d.arc([100 * s, 121 * s, 110 * s, 134 * s], 250, 90,
              fill=pink_dark, width=2 * s)
        d.arc([154 * s, 121 * s, 164 * s, 134 * s], 250, 90,
              fill=pink_dark, width=2 * s)
        d.arc([166 * s, 121 * s, 176 * s, 134 * s], 250, 90,
              fill=pink_dark, width=2 * s)

        # 两枚小闪粉，让画面更轻盈。
        star(43, 43, 7, 2.5, (244, 160, 196, 220), rotation=-90)
        star(221, 31, 6, 2, (250, 205, 112, 230), rotation=-90)
        return layer

    def _cat_asset_img(self):
        """源素材（500x322），只读一次。"""
        if not getattr(self, "_cat_asset", None):
            path = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                                "assets", "notice_cat_d.png")
            self._cat_asset = Image.open(path).convert("RGBA")
        return self._cat_asset

    def _load_cat_anim(self):
        """把甩尾帧与眨眼层按当前 cat_w 缩放到 1x 并缓存。

        缓存按宽度命中：气泡尺寸随文字长度变化，cat_w 也就跟着变，
        尺寸变了要重新缩放，否则猫会被拉伸。
        """
        tw = max(1, int(self.cat_w))
        if self._cat_frames is not None and self._cat_cache_w == tw:
            return
        base = self._cat_asset_img()
        th = max(1, round(base.height * tw / base.width))
        anim_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                                "assets", "notice_cat_anim")
        frames = []
        blink = None
        try:
            names = sorted(n for n in os.listdir(anim_dir)
                           if n.startswith("f") and n.endswith(".png"))
            for n in names:
                im = Image.open(os.path.join(anim_dir, n)).convert("RGBA")
                frames.append(im.resize((tw, th), Image.LANCZOS))
            blink = Image.open(os.path.join(anim_dir, "blink.png")).convert("RGBA")
            blink = blink.resize((tw, th), Image.LANCZOS)
        except Exception:
            frames = []
        if not frames:
            # 动画资源缺失时退回静态猫，绝不能因为少了素材让气泡变成空白
            frames = [base.resize((tw, th), Image.LANCZOS)]
            blink = None
        self._cat_frames = frames
        self._cat_blink = blink
        self._cat_cache_w = tw

    def _cat_anim_frame(self):
        self._load_cat_anim()
        if not self._cat_frames:
            return None
        phase = ((time.time() - self._anim_t0) * NOTICE_TAIL_HZ) % 1.0
        idx = int(phase * len(self._cat_frames)) % len(self._cat_frames)
        return self._cat_frames[idx]

    def _is_blinking(self):
        if not self._blink_from:
            return False
        return (time.time() - self._blink_from) < NOTICE_BLINK_SEC

    def _on_anim(self):
        """动画定时器回调：推进甩尾相位、按需眨眼，只重贴一层猫。"""
        if not self.notice or self._base_frame is None:
            return
        now = time.time()
        if not self._blink_from and self._next_blink and now >= self._next_blink:
            self._blink_from = now
            self._next_blink = now + random.uniform(2.4, 5.2)
        if self._blink_from and now - self._blink_from >= NOTICE_BLINK_SEC:
            self._blink_from = 0.0
        self._present_frame()

    def _present_frame(self):
        """底图 + 当前甩尾帧 +（眨眼时）眼皮层，按 1x 直接提交。"""
        if not self.notice or self._base_frame is None:
            return
        frame = self._base_frame.copy()
        cat = self._cat_anim_frame()
        if cat is not None:
            bx0, by0, _, _ = self.bubble_rect
            cx = bx0 + self.CAT_ANCHOR_X
            cy = by0 + self.CAT_FOOT_Y
            frame.alpha_composite(cat, (int(cx - cat.width / 2),
                                        int(cy - cat.height)))
            if self._is_blinking() and self._cat_blink is not None:
                bl = self._cat_blink
                frame.alpha_composite(bl, (int(cx - bl.width / 2),
                                           int(cy - bl.height)))
        self._present(frame)

    def _draw_base(self):
        """静态底图：气泡 + 文字 + 按钮（不含猫），返回 1x 图。"""
        s = self.SS
        img = Image.new("RGBA", (self.NW * s, self.NH * s), (0, 0, 0, 0))
        d = ImageDraw.Draw(img, "RGBA")
        bubble = self._layout()
        self.bubble_rect = bubble
        bx0, by0, bx1, by1 = bubble

        # 两颗「连向桌宠」的小圆点：替换模式下桌宠已经藏起来了，这两点会直接压在
        # 猫身上，所以那种情况下不画 —— 独立悬浮卡片不需要指向谁。
        if not self.replace_pet:
            sx = bx1 if self.side == "left" else bx0
            sy = by1 if self.vside == "top" else by0
            ex, ey = self._pet_corner_local()
            dx, dy = ex - sx, ey - sy
            length = max(1.0, math.hypot(dx, dy))
            px, py = -dy / length, dx / length
            for t, off, size in zip((0.38, 0.78),
                                    self.style["dot_off"][:2], (5, 8)):
                cx = sx + dx * t + px * off
                cy = sy + dy * t + py * off
                r = size * s
                d.ellipse([cx * s - r, cy * s - r, cx * s + r, cy * s + r],
                          fill=(216, 236, 250, 255),
                          outline=(133, 183, 235, 255), width=2 * s)

        layer = self._bubble_layer()
        cx = (bx0 + bx1) / 2 * s
        cy = (by0 + by1) / 2 * s
        self._paste_layer(img, layer, int(cx - layer.width / 2),
                          int(cy - layer.height / 2))

        tx = (bx0 + 34) * s
        d.text((tx, (by0 + 24) * s), self._source_text, font=self.font_src,
               fill=(24, 95, 165, 255))
        d.text((tx, (by0 + 52) * s), self._title_text, font=self.font_title,
               fill=(12, 68, 124, 255))
        self._link_rects = []
        if self._cron_draw:
            self._draw_cron_rows(d, tx, bx0, bx1, by0, s)
        else:
            for i, line in enumerate(self._body_lines):
                y = (by0 + 100 + i * 34) * s
                if isinstance(line, list):       # 有链接时的结构化行
                    _draw_line_chunks(d, tx, y, line, self.font_body, s,
                                      self._link_rects)
                else:
                    d.text((tx, y), line, font=self.font_body,
                           fill=(44, 44, 42, 255))

        # 正文/标题里没出现过的链接（通常来自 url 字段）：补一行链接文字，
        # 蓝色带下划线，点击文字本身用默认浏览器打开。
        if self._orphan_links:
            ly = (by0 + self._link_y_rel) * s
            for url in self._orphan_links:
                label = _fit_line(url, self.font_link, (bx1 - 34) * s - tx, d)
                w = d.textlength(label, font=self.font_link)
                d.text((tx, ly), label, font=self.font_link,
                       fill=(24, 95, 165, 255))
                d.line([(tx, ly + 22 * s), (tx + w, ly + 22 * s)],
                       fill=(133, 183, 235, 255), width=1 * s)
                self._link_rects.append((url, (tx / s, ly / s - 2,
                                               (tx + w) / s, ly / s + 24)))
                ly += 26 * s

        btn = (bx1 - 152, by1 - 58, bx1 - 20, by1 - 18)
        self.btn_rect = btn
        d.rounded_rectangle([v * s for v in btn], radius=18 * s,
                            fill=(24, 95, 165, 255),
                            outline=(133, 183, 235, 255), width=2 * s)
        label = "已收到"
        tw = d.textlength(label, font=self.font_btn)
        d.text(((btn[0] + btn[2]) * s / 2 - tw / 2,
                (btn[1] + btn[3]) * s / 2 - 9 * s), label,
               font=self.font_btn, fill=(255, 255, 255, 255))

        return img.resize((self.NW, self.NH), Image.LANCZOS)

    def _draw_cron_rows(self, d, tx, bx0, bx1, by0, s):
        """按 _measure_cron_summary 产出的指令绘制分列正文。"""
        num_x = (bx0 + 34) * s
        time_x = (bx0 + 34 + 32) * s
        name_x = (bx0 + 34 + 90) * s
        for kind, y, idx, hm, text in self._cron_draw:
            if kind == "sep":
                d.line([(tx, (by0 + y) * s), ((bx1 - 34) * s, (by0 + y) * s)],
                       fill=(206, 226, 246, 255), width=1 * s)
                continue
            if kind == "item":
                ny = (by0 + y + 3) * s
                d.ellipse([num_x, ny, num_x + 22 * s, ny + 22 * s],
                          fill=(219, 238, 253, 255),
                          outline=(133, 183, 235, 255), width=1 * s)
                label = str(idx + 1)
                tw = d.textlength(label, font=self.font_time)
                d.text((num_x + (22 * s - tw) / 2, ny + 1 * s), label,
                       font=self.font_time, fill=(24, 95, 165, 255))
                d.text((time_x, (by0 + y) * s), hm, font=self.font_time,
                       fill=(24, 95, 165, 255))
            _draw_line_chunks(d, name_x, (by0 + y) * s,
                              _chunks_for_line(text, self._notice_links),
                              self.font_body, s, self._link_rects)

    def _redraw(self):
        if not self.notice:
            return
        self._base_frame = self._draw_base()
        self._present_frame()

    def _wndproc(self, hwnd, msg, wp, lp):
        if msg == WM_TIMER and wp == NOTICE_TIMER_ID:
            # 甩尾/眨眼：只重贴猫那一层，不重画气泡，14fps 也不会吃 CPU
            self._on_anim()
            return 0
        if msg == WM_NCHITTEST:
            if not self.notice:
                return HTTRANSPARENT
            sx = lp & 0xFFFF
            sy = (lp >> 16) & 0xFFFF
            r = wintypes.RECT()
            user32.GetWindowRect(hwnd, ctypes.byref(r))
            mx, my = sx - r.left, sy - r.top
            if self._in_rect(mx, my, self.bubble_rect):
                return HTCLIENT
            return HTTRANSPARENT
        if msg == WM_SETCURSOR and self.notice and self._link_rects:
            pt = POINT()
            if user32.GetCursorPos(ctypes.byref(pt)):
                r = wintypes.RECT()
                user32.GetWindowRect(hwnd, ctypes.byref(r))
                for _, lr in self._link_rects:
                    if self._in_rect(pt.x - r.left, pt.y - r.top, lr):
                        user32.SetCursor(user32.LoadCursorW(None, IDC_HAND_LINK))
                        return 1
        if msg == WM_LBUTTONUP and self.notice:
            mx = lp & 0xFFFF
            my = (lp >> 16) & 0xFFFF
            for url, lr in self._link_rects:
                if self._in_rect(mx, my, (lr[0] - 4, lr[1] - 4,
                                          lr[2] + 4, lr[3] + 4)):
                    _launch_target(url)   # 默认浏览器打开，不关闭气泡
                    return 0
            b = self.btn_rect
            hit = (b[0] - 6, b[1] - 6, b[2] + 6, b[3] + 6)
            if self._in_rect(mx, my, hit):
                n = self.notice
                self.hide()
                if self.on_received:
                    self.on_received(n)
                return 0
        return user32.DefWindowProcW(hwnd, msg, wp, lp)


# ---------------- 桌宠窗口 ----------------
class OctopPet:
    def __init__(self):
        self.state = "idle"
        self.provider = ""   # 当前展示的 AI（用于状态名前缀）
        self.active_list = []  # 活跃 AI 列表 [(provider, state)]，供交替展示
        self.rotate_at = 0.0   # 上次轮换的时间戳
        self.cur = list(SILVER)
        self.phase = 0.0
        self.last_t = time.time()
        self.last_event_at = 0.0   # 服务端最近一次收到 AI 事件的时间（静默判定）
        self._silent = False       # 当前是否因长时间无事件而视为静默
        # 弹簧组（参数对齐 web anim 定义）
        self.gx_s = Spring(0.0, 160, 14)      # 瞳孔水平
        self.gy_s = Spring(0.0, 160, 14)      # 瞳孔垂直
        self.tilt_s = Spring(0.0, 130, 13)    # 歪头（弧度）
        self.bounce_s = Spring(0.0, 220, 15)  # 上下弹跳（1x 像素）
        self.sqx_s = Spring(1.0, 250, 15)     # 水平挤压（果冻感）
        self.sqy_s = Spring(1.0, 250, 15)     # 垂直挤压
        self.tgx = self.tgy = 0.0             # 瞳孔目标
        self.wink = {"l": 0.0, "r": 0.0}
        # 眨眼（对齐 web 节律）
        self.blink_phase = 0.0
        self.next_blink = time.time() + random.uniform(2.0, 4.5)
        self.double_blink = False
        # 微生命周期编排
        self.idle_start = time.time()
        self.prev_state = "idle"
        self.next_wait_hop = time.time() + 1.2
        self.next_happy_hop = time.time() + 1.8
        self.next_fail_shiver = time.time() + 1.6
        self._petal_step = -1          # 已完成撒花：上一次触发的帧动画步号
        self.shiver_until = 0.0
        self.next_z_at = 0.0
        # 状态氛围小效果计时
        self.next_idle_bubble = 0.0
        self.next_wait_bubble = 0.0
        self.next_fail_bubble = 0.0
        self.next_fail_tear = 0.0
        self.next_run_key = 0.0
        self.pet_until = 0.0
        self.ring_until = 0.0
        # 最近一次「人主动交互」的时间（单击抚摸/拖拽放下）。
        # 用途：静默收敛会把 idle_start 拽回 last_event_at，若不加这条，
        # 摸完下一帧就被拽回旧的 last_event_at → 立刻判睡（用户报障根因）。
        self.last_user_at = 0.0
        # sprite 皮肤动效（奔跑帧动画 / 朝向 / 位移过渡 / 疾跑节奏）
        self.run_dir = 1              # 奔跑朝向：1 右 / -1 左
        self.sprite_dx = 0.0          # 当前水平位移（1x px，渲染时叠加）
        self.sprite_dx_t = 0.0        # 目标水平位移
        self.next_dash_at = 0.0       # 待机下一次小冲刺时间
        self.dash_until = 0.0         # 冲刺结束时间
        self.dash_dir = 1
        # 点击反应（对齐 web tapReact）
        self.react_kind = None
        self.react_until = 0.0
        self.react_side = 1
        self.react_tx = 0.0
        self.last_click = 0.0
        self._dbl_fired = 0.0  # 系统双击已处理，吞掉紧随其后的 UP，避免重复触发
        self.particles = []   # [{"x","y","vx","vy","gravity","wobble","life","decay","kind","text"}]
        # 定时提醒气泡队列：服务端去重，本地按序弹，不打断 AI 状态动画
        self.notice = None
        self.notice_queue = []
        self._seen_notice_ids = set()
        self._notices_initialized = False
        self.notice_win = NoticeWindow(self._on_notice_received)
        self.dragging = False
        self.drag_off = (0, 0)
        self.moved = False
        self.click_t = 0.0
        self.cur_pos = (0, 0)
        self.renderer = Renderer()
        # 1x 叠加层字体（不能复用 renderer 的高分辨率字体，否则气泡会巨大）
        try:
            self.fx_font = ImageFont.truetype(r"C:\Windows\Fonts\arialbd.ttf", 18)
            self.fx_font_big = ImageFont.truetype(r"C:\Windows\Fonts\arialbd.ttf", 26)
            # 惊醒的「!」：太大会顶掉半只猫（font_bang 是 3 倍超采样字，90px），
            # 单独给一个 32px 的
            self.fx_font_alert = ImageFont.truetype(r"C:\Windows\Fonts\arialbd.ttf", 32)
        except Exception:
            self.fx_font = ImageFont.load_default()
            self.fx_font_big = self.fx_font
            self.fx_font_alert = self.fx_font
        # 中文提示（已重载 / 未找到脚本…）要用中文字体，arialbd 没有 CJK 字形；
        # 备几档字号，按可用宽度自动挑最大的一档，避免文字被窗口右边裁掉。
        self.fx_cjk = {}
        for _sz in (40, 34, 30, 24, 20, 17):
            try:
                self.fx_cjk[_sz] = ImageFont.truetype(
                    r"C:\Windows\Fonts\msyhbd.ttc", _sz)
            except Exception:
                self.fx_cjk[_sz] = self.fx_font
        self.skin = default_skin()
        self.hwnd = None
        self.bits = None
        self.hdc_mem = None
        self.hbmp = None

    # ---- Win32 窗口 ----
    def create_window(self):
        # 关键：先声明 DPI 感知，CreateWindowEx/坐标才会按物理像素处理，
        # 否则高 DPI 下坐标被虚拟化钳位（1335 被挤到 0 => 跳左上角）
        try:
            if not user32.SetProcessDpiAwarenessContext(ctypes.c_void_p(-4)):
                user32.SetProcessDPIAware()
        except Exception:
            try:
                user32.SetProcessDPIAware()
            except Exception:
                pass
        self.hinstance = kernel32.GetModuleHandleW(None)
        self.wndproc = WNDPROC(self._wndproc)
        cls = WNDCLASSEXW()
        cls.cbSize = ctypes.sizeof(WNDCLASSEXW)
        cls.style = CS_DBLCLKS
        cls.lpfnWndProc = self.wndproc
        cls.hInstance = self.hinstance
        cls.hCursor = user32.LoadCursorW(None, IDC_HAND)
        cls.lpszClassName = "OctopPetDesktopClass"
        if not user32.RegisterClassExW(ctypes.byref(cls)):
            if kernel32.GetLastError() != 1410:   # already registered
                raise ctypes.WinError()

        x, y = self.load_pos()
        try:
            self._cfg_mtime = os.path.getmtime(CFG)
        except OSError:
            self._cfg_mtime = None
        hwnd = user32.CreateWindowExW(
            WS_EX_TOOLWINDOW | WS_EX_TOPMOST | WS_EX_LAYERED,
            "OctopPetDesktopClass", "OctopPet Desktop",
            WS_POPUP, x, y, W, H, None, None, self.hinstance, None)
        if not hwnd:
            raise ctypes.WinError()
        self.hwnd = hwnd
        # 记录位置，便于"找不到窗口"时定位
        try:
            r = wintypes.RECT()
            user32.GetWindowRect(hwnd, ctypes.byref(r))
            with open(os.path.join(BASE, "octopet_lastrect.log"), "w",
                      encoding="utf-8") as f:
                f.write("hwnd=%s rect=%d,%d %dx%d screen=%dx%d\n" % (
                    hwnd, r.left, r.top, r.right - r.left, r.bottom - r.top,
                    user32.GetSystemMetrics(0), user32.GetSystemMetrics(1)))
        except Exception:
            pass
        self._init_dib()
        self.render_frame()
        # 关键：必须 ShowWindow 才进入桌面合成（仅 ULW/SetWindowPos 不会显示）
        user32.ShowWindow(hwnd, 5)      # SW_SHOW
        user32.ShowWindow(hwnd, 4)      # SW_SHOWNA
        user32.SetWindowPos(hwnd, HWND_TOPMOST, 0, 0, 0, 0,
                            SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE)
        user32.UpdateWindow(hwnd)
        self.notice_win.create()
        user32.RegisterHotKey(hwnd, HOTKEY_ID, MOD_CONTROL | MOD_ALT, VK_O)
        user32.SetTimer(hwnd, TIMER_ID, 40, None)

    def _init_dib(self):
        bmi = BITMAPINFO()
        bmi.bmiHeader.biSize = ctypes.sizeof(BITMAPINFOHEADER)
        bmi.bmiHeader.biWidth = W
        bmi.bmiHeader.biHeight = -H              # top-down
        bmi.bmiHeader.biPlanes = 1
        bmi.bmiHeader.biBitCount = 32
        bmi.bmiHeader.biCompression = 0          # BI_RGB
        bits = ctypes.c_void_p()
        self.hbmp = gdi32.CreateDIBSection(0, ctypes.byref(bmi), 0,
                                           ctypes.byref(bits), None, 0)
        if not self.hbmp or not bits.value:
            raise ctypes.WinError()
        self.bits = bits
        # 双内存 DC：hdc_dib 装 DIB（写入图像），hdc_screen 装屏幕兼容位图（ULW 绘制源）
        self.hdc_screen = user32.GetDC(0)
        hdc_tmp = gdi32.CreateCompatibleDC(self.hdc_screen)
        self.hbmp_screen = gdi32.CreateCompatibleBitmap(self.hdc_screen, W, H)
        gdi32.SelectObject(hdc_tmp, self.hbmp_screen)
        gdi32.DeleteDC(hdc_tmp)
        self.hdc_dib = gdi32.CreateCompatibleDC(self.hdc_screen)
        gdi32.SelectObject(self.hdc_dib, self.hbmp)
        self.hdc_ulw = gdi32.CreateCompatibleDC(self.hdc_screen)
        gdi32.SelectObject(self.hdc_ulw, self.hbmp_screen)

    def _present(self, img_rgba):
        """straight alpha -> premultiplied BGRA -> UpdateLayeredWindow。
        返回 True 表示系统接受了本次合成。"""
        r, g, b, a = img_rgba.split()
        r = ImageChops.multiply(r, a)
        g = ImageChops.multiply(g, a)
        b = ImageChops.multiply(b, a)
        data = Image.merge("RGBA", (r, g, b, a)).tobytes("raw", "BGRA")
        ctypes.memmove(self.bits, data, len(data))
        # DIB -> 屏幕兼容位图（ULW 要求源是与屏幕兼容的位图）
        gdi32.BitBlt(self.hdc_ulw, 0, 0, W, H, self.hdc_dib, 0, 0, 0x00CC0020)  # SRCCOPY
        sz = SIZE(W, H)
        pt = POINT(*self.cur_pos)
        src = POINT(0, 0)
        blend = BLENDFUNCTION(AC_SRC_OVER, 0, 255, AC_SRC_ALPHA)
        # 传 NULL 位置 => ULW 只更新内容不挪窗口（窗口位置由 SetWindowPos/拖动管理）
        ok = user32.UpdateLayeredWindow(self.hwnd, self.hdc_screen, None,
                                        ctypes.byref(sz), self.hdc_ulw,
                                        ctypes.byref(src), 0,
                                        ctypes.byref(blend), ULW_ALPHA)
        if not ok:
            self._ulw_fail = getattr(self, "_ulw_fail", 0) + 1
            if self._ulw_fail == 1:
                sys.stderr.write("UpdateLayeredWindow failed: %s\n" % ctypes.WinError())
        return bool(ok)

    # ---- 交互 ----
    def _wndproc(self, hwnd, msg, wp, lp):
        try:
            if msg == WM_TIMER and wp == TIMER_ID:
                self.tick()
                return 0
            if msg == WM_LBUTTONDOWN:
                self.dragging = True
                self.moved = False
                pt = POINT()
                user32.GetCursorPos(ctypes.byref(pt))
                wx = wintypes.RECT()
                user32.GetWindowRect(hwnd, ctypes.byref(wx))
                self.drag_off = (pt.x - wx.left, pt.y - wx.top)
                # 记下按下的屏幕坐标与窗口位置：手指抖 1px 不该被当成拖拽
                self._down_screen = (pt.x, pt.y)
                self._down_win = (wx.left, wx.top)
                user32.SetCapture(hwnd)
                return 0
            if msg == WM_MOUSEMOVE and self.dragging and (wp & MK_LBUTTON):
                pt = POINT()
                user32.GetCursorPos(ctypes.byref(pt))
                if not self.moved:
                    dx = pt.x - self._down_screen[0]
                    dy = pt.y - self._down_screen[1]
                    # 阈值内不动窗口：真拖拽才跟手，单击就还是单击
                    if dx * dx + dy * dy < DRAG_THRESHOLD * DRAG_THRESHOLD:
                        return 0
                    self.moved = True
                user32.SetWindowPos(hwnd, 0, pt.x - self.drag_off[0],
                                    pt.y - self.drag_off[1], 0, 0,
                                    SWP_NOSIZE | SWP_NOACTIVATE)
                return 0
            if msg == WM_LBUTTONUP:
                user32.ReleaseCapture()
                was_drag = self.dragging
                self.dragging = False
                if was_drag and not self.moved:
                    now = time.time()
                    mx = lp & 0xFFFF
                    near = abs(mx - getattr(self, "_last_click_x", -999)) <= 14
                    if now - self._dbl_fired < 0.6:
                        # 系统 WM_LBUTTONDBLCLK 已经处理过了，忽略这次 UP
                        pass
                    elif now - self.last_click < 0.45 and near:
                        # 兜底双击：时间 0.45s 内且落点接近才算双击，
                        # 否则连点两下想摸两次猫的人会莫名其妙打开软件
                        self.last_click = 0.0
                        self.launch_current()
                    else:
                        self.last_click = now
                        self._last_click_x = mx
                        # 点击反应（对齐 web 单击交互：眨眼/惊醒 + 视线 + 歪头）
                        side = -1 if mx < W // 2 else 1
                        sleepy = (self.state == "idle"
                                  and now - self.idle_start > SLEEPY_AFTER)
                        if sleepy:
                            # 困倦时被点：先惊醒（银冰色 + 弹跳 + 歪头 + "!"）
                            self.react_kind = "wake_startle"
                            self.react_until = now + 0.7
                            self.react_side = side
                            self.react_tx = (mx / W - 0.5) * 2
                            self.idle_start = now
                            self.bounce_s.vel -= 220
                            self.sqx_s.vel -= 2.0
                            self.tilt_s.vel += side * 1.4
                            self._spawn("text", mx, H * 0.30,
                                        text="!", vy=-42, vx=side * 14, size=9)
                        # 抚摸反馈：不管醒着还是被摸醒都要给，否则猫只要一睡着，
                        # 怎么点都只有惊醒、永远摸不到（原先是 if/else 二选一）
                        key = "l" if side < 0 else "r"
                        self.wink[key] = 1.0
                        self.gx_s.target = (mx / W - 0.5) * 2
                        self.gy_s.target = -0.4
                        self.pet_until = now + 1.4
                        # 摸一下也算互动：重置困倦计时，否则摸完一两秒又趴下了
                        self.idle_start = now
                        self.last_user_at = now
                        if not sleepy:
                            self.bounce_s.vel -= 95
                            self.tilt_s.vel += side * 1.15
                        n_heart = 3 if not sleepy else 2
                        for i in range(n_heart):
                            self._spawn("heart",
                                        mx + (i - (n_heart - 1) / 2) * 30
                                        + random.uniform(-6, 6),
                                        H * (0.30 - i * 0.035),
                                        vx=random.uniform(-9, 9),
                                        vy=-24 - random.random() * 14,
                                        decay=0.46, size=7 + random.random() * 3,
                                        color=(255, 86, 140))
                    # 单击过程中窗口可能被 WM_MOUSEMOVE 挪动过几像素，回位
                    if not self.moved and getattr(self, "_down_win", None):
                        user32.SetWindowPos(hwnd, 0, self._down_win[0],
                                            self._down_win[1], 0, 0,
                                            SWP_NOSIZE | SWP_NOACTIVATE)
                        self.cur_pos = self._down_win
                    if self.moved:
                        # 真拖拽也是一次主动交互：放下后不该马上判睡
                        self.last_user_at = time.time()
                        self.idle_start = self.last_user_at
                self.save_pos()
                return 0
            if msg == WM_LBUTTONDBLCLK:
                # 系统识别到双击就立刻响应，不再等 UP + 0.4s 时间窗
                self._dbl_fired = time.time()
                self.last_click = 0.0
                self._spawn("spark", W // 2, H * 0.46, size=7, decay=1.2)
                self.launch_current()
                return 0
            if msg == WM_RBUTTONUP:
                self.show_menu()
                return 0
            if msg == WM_HOTKEY and wp == HOTKEY_ID:
                self.launch_octop()
                return 0
            if msg == WM_SETCURSOR:
                user32.SetCursor(user32.LoadCursorW(None, IDC_HAND))
                return 1
            if msg == WM_DESTROY:
                try:
                    _stamp("WM_DESTROY restart=1 (重载配置→自我重启)"
                           if getattr(self, "_restarting", False)
                           else "WM_DESTROY (窗口销毁→退出, 菜单退出或系统关闭)")
                except Exception:
                    pass
                self.save_pos()
                user32.KillTimer(hwnd, TIMER_ID)
                user32.UnregisterHotKey(hwnd, HOTKEY_ID)
                user32.PostQuitMessage(0)
                return 0
        except Exception:
            try:
                import traceback as _tb
                _diag.write("_wndproc exception msg=" + hex(msg) + ":\n" + _tb.format_exc() + "\n"); _diag.flush()
            except Exception:
                pass
        return user32.DefWindowProcW(hwnd, msg, wp, lp)

    def show_menu(self):
        menu = user32.CreatePopupMenu()
        user32.AppendMenuW(menu, 0, 104, "打开当前 AI")
        user32.AppendMenuW(menu, 0x00000800, 0, None)     # MF_SEPARATOR
        user32.AppendMenuW(menu, 0, 109, "今日安排")
        user32.AppendMenuW(menu, 0, 106, "上班ing")
        user32.AppendMenuW(menu, 0, 107, "下班ing")
        user32.AppendMenuW(menu, 0x00000800, 0, None)     # MF_SEPARATOR
        user32.AppendMenuW(menu, 0, 108, "桌面整理")
        user32.AppendMenuW(menu, 0, 102, "打开控制台")
        user32.AppendMenuW(menu, 0, 105, "重新加载配置")
        user32.AppendMenuW(menu, 0, 103, "退出")
        pt = POINT()
        user32.GetCursorPos(ctypes.byref(pt))
        cmd = user32.TrackPopupMenu(menu, TPM_RETURNCMD | TPM_LEFTBUTTON,
                                    pt.x, pt.y, 0, self.hwnd, None)
        user32.DestroyMenu(menu)
        if cmd == 104:
            self.launch_current()
        elif cmd == 108:
            self.run_desktop_tidy()
        elif cmd == 109:
            self._queue_today_cron_notices()
        elif cmd == 106:
            self.run_work_switch("In")
        elif cmd == 107:
            self.run_work_switch("Out")
        elif cmd == 102:
            os.startfile("http://127.0.0.1:8765/?preview=1")
        elif cmd == 105:
            self.reload_config()
        elif cmd == 103:
            user32.DestroyWindow(self.hwnd)

    def run_desktop_tidy(self):
        """右键「桌面整理」：无窗口启动 WPS 桌面整理，给粒子反馈。"""
        exe = r"D:\Program Files (x86)\Kingsoft\WPS Office\ksolaunch.exe"
        if not os.path.exists(exe):
            self._spawn("hint", W * 0.42, H * 0.30, text="未找到 WPS", vy=-22, decay=0.55)
            return False
        try:
            subprocess.Popen(
                [exe, "/kdesktop", "/StartFrom=desktop_shortcut"],
                **_hidden_kwargs({"cwd": os.path.dirname(exe), "close_fds": True})
            )
            ok = True
        except Exception:
            ok = False
        self._spawn("hint", W * 0.42, H * 0.30,
                    text=("桌面整理" if ok else "失败"), vy=-22, decay=0.6)
        return ok

    def run_work_switch(self, mode):
        """上班ing / 下班ing：无窗口调用 work_switch.ps1，给粒子反馈。"""
        script = os.path.join(_stable_work_dir(), "work_switch.ps1")
        if not os.path.exists(script):
            self._spawn("hint", W * 0.42, H * 0.30, text="未找到脚本", vy=-22, decay=0.55)
            return False
        ps = _find_powershell()
        if not ps:
            self._spawn("hint", W * 0.42, H * 0.30, text="无 PowerShell", vy=-22, decay=0.55)
            return False
        try:
            subprocess.Popen(
                [ps, "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
                 "-ExecutionPolicy", "Bypass", "-File", script, "-Mode", mode],
                **_hidden_kwargs({"cwd": os.path.dirname(script), "close_fds": True})
            )
            ok = True
        except Exception:
            ok = False
        label = "上班ing" if mode == "In" else "下班ing"
        self._spawn("hint", W * 0.42, H * 0.30,
                    text=(label if ok else "失败"), vy=-22, decay=0.6)
        # 上班：把 Octop 里「今天计划触发」的定时任务用现有气泡逐条通知
        if mode == "In":
            self._queue_today_cron_notices()
        return ok

    def _queue_today_cron_notices(self):
        """读 Octop 今日定时任务，汇总成「一张」气泡（复用通知系统）。

        由右键「今日安排」手动触发，也在「上班ing」后自动调用。
        有任务 → 单张气泡，正文每行一项列出今日全部「时间 任务名」，
                 标题标注总项数；气泡窗口会按内容自动放大（最多 7 行）。
        今天没有 → 一张"今日无定时任务"的气泡。
        全程只读，异常静默不影响主流程。
        """
        try:
            tasks = _octop_today_tasks()
        except Exception:
            tasks = []
        now = time.time()
        if tasks:
            body = "\n".join(f"{hm}  {name}" for hm, name in tasks)
            self.notice_queue.append({
                "id": f"local:cron:summary:{now:.3f}",
                "title": f"今日安排 · {len(tasks)} 项",
                "source": "Octop 定时任务",
                "body": body,
                "layout": "cron_summary",
                "rows": [[hm, name] for hm, name in tasks],
                "url": "",
                "shown_at": now,
                "until": 0.0,   # 单条常驻，点「已收到」才消失
            })
        else:
            self.notice_queue.append({
                "id": f"local:cron:none:{now:.3f}",
                "title": "今日定时任务",
                "source": "Octop 定时任务",
                "body": "今天没有配置的定时任务",
                "url": "",
                "shown_at": now,
                "until": 0.0,
            })

    def _poll_cron_results(self):
        """轮询 Octop 定时任务执行结果，新完成的用气泡弹出。

        首次只记录已有 run_id 不回放旧消息；之后按 run_id 去重，
        每次最多补 3 条，避免刷屏。全程只读，异常静默。
        """
        results = _octop_cron_results(since_ts=time.time() - 3600)
        if not hasattr(self, "_seen_cron_run_ids"):
            self._seen_cron_run_ids = {rid for rid, _, _ in results}
            return
        fresh = []
        for rid, name, summary in results:
            if rid in self._seen_cron_run_ids:
                continue
            self._seen_cron_run_ids.add(rid)
            fresh.append((rid, name, summary))
        if len(self._seen_cron_run_ids) > 200:
            self._seen_cron_run_ids = set(list(self._seen_cron_run_ids)[-100:])
        if not fresh:
            return
        now = time.time()
        for rid, name, summary in fresh[-3:]:
            if len(self.notice_queue) >= 8:
                break
            self.notice_queue.append({
                "id": f"local:cronrun:{rid}",
                "title": f"⏰ {name}"[:80],
                "source": "Octop 定时任务 · 执行结果",
                "body": summary[:400],
                "url": "",
                "shown_at": now,
                "until": 0.0,
            })

    def reload_config(self):
        """右键「重新加载配置」：清缓存 + 一键自我重启，加载磁盘上最新的 .pyw。

        主程序代码无法在进程内热替换（Win32 窗口/定时器/轮询线程都在内存里），
        所以拉起一个带 --restart-wait 的新实例、本进程随即退出，
        新实例会等旧实例释放单实例锁后接管，省掉手动关闭再双击启动。
        """
        try:
            _PID_CACHE.clear()
        except Exception:
            pass
        # 主人纠正过两次文案：重载的是「桌宠自己的启动配置」，跟哪个 AI 无关，
        # 所以不再拼 default_app 或内部 key，固定只显示「已重载」。
        self._spawn("hint", W * 0.42, H * 0.30, text="已重载", vy=-22, decay=0.55)
        py, script = sys.executable, os.path.abspath(__file__)
        if not py or not os.path.exists(script):
            return False
        try:
            subprocess.Popen(
                [py, script, "--restart-wait"],
                **_hidden_kwargs({"cwd": os.path.dirname(script),
                                  "creationflags": 0x00000008 | 0x00000200,
                                  "close_fds": True})
            )
        except Exception:
            return False
        self._restarting = True
        user32.DestroyWindow(self.hwnd)   # 窗口线程内调用，走 WM_DESTROY 正常退出
        return True

    def launch_octop(self):
        """原有语义：启动 / 聚焦 Octop（快捷键固定走它）。"""
        if OCTOP_EXE:
            _launch_target(OCTOP_EXE)

    def launch_current(self):
        """双击语义：当前展示哪个 AI 就自动打开它；待机/困倦打开默认软件。"""
        cfg = _load_launch_config()
        provs = cfg.get("providers") or {}
        key = str(self.provider or "").strip().lower()
        if self.state == "idle" or not key:
            key = ""
        target = ""
        if key:
            # 兼容旧版手工配置（新配置页已不再暴露这些输入框）
            target = provs.get(key) or ""
            if not target and key == "custom":
                target = provs.get("octop") or ""
            elif not target and key == "octop":
                target = provs.get("custom") or ""
            if not target:
                target = _auto_provider_target(key)
        if not target:
            # 配置页唯一的默认软件下拉（软件名）
            app = str(cfg.get("default_app") or "").strip().lower()
            if app:
                target = _auto_provider_target(app) or app
        if not target:
            target = str(cfg.get("default") or "").strip()   # 旧版路径/命令兜底
        if not target and key in ("octop", "custom"):
            target = OCTOP_EXE
        if not target:
            self._spawn("hint", W * 0.42, H * 0.30, text="未设置默认软件", vy=-22, decay=0.55)
            return False
        ok = _launch_target(target)
        self._spawn("hint", W * 0.42, H * 0.30,
                    text="已打开" if ok else "启动失败", vy=-22, decay=0.55)
        return ok

    # ---- 位置 ----
    def load_pos(self):
        try:
            # utf-8-sig：容忍外部工具（PowerShell 等）写入的 BOM，避免 json 解析失败导致 skin 回落
            with open(CFG, "r", encoding="utf-8-sig") as f:
                d = json.load(f)
                # 皮肤：读到就应用（找不到皮肤会自动回落 default）
                skin = str(d.get("skin") or default_skin())
                apply_skin(skin)
                self.skin = skin
                x, y = int(d.get("x", 0)), int(d.get("y", 0))
                sw = user32.GetSystemMetrics(0)
                sh = user32.GetSystemMetrics(1)
                # 越界保护：配置位置至少留 100px 可见，否则视为无效回默认
                # （放宽到允许边缘悬挂，窗口边缘有透明留白，贴边属正常用法）
                if not (x + 100 <= sw and y + 100 <= sh
                        and x + W - 100 >= 0 and y + H - 100 >= 0):
                    raise ValueError("out of screen")
                return x, y
        except Exception:
            pass
        # 默认：DEFAULT_X/DEFAULT_Y（主人常用位置）；屏上几乎不可见则回退右下角贴边
        sw = user32.GetSystemMetrics(0)
        sh = user32.GetSystemMetrics(1)
        if (DEFAULT_X + 100 > sw or DEFAULT_Y + 100 > sh
                or DEFAULT_X + W - 100 < 0 or DEFAULT_Y + H - 100 < 0):
            return sw - W - 16, sh - H - 64
        return DEFAULT_X, DEFAULT_Y

    def _maybe_reload_skin(self):
        """控制台切换皮肤会改写 CFG 的 skin 字段；按 mtime 便宜地轮询，
        变了就热切换 self.skin 并清贴图缓存（无需重启桌宠）。"""
        try:
            mt = os.path.getmtime(CFG)
        except OSError:
            return
        if getattr(self, "_cfg_mtime", None) == mt:
            return
        self._cfg_mtime = mt
        try:
            with open(CFG, "r", encoding="utf-8-sig") as f:
                d = json.load(f)
        except Exception:
            return
        skin = str(d.get("skin") or default_skin())
        if skin != self.skin:
            apply_skin(skin)
            self.skin = skin
        # 清掉渲染器贴图缓存，下一帧按新皮肤重取（含奔跑帧目录重新扫描 →
        # 往 run/ 里放新帧后无需重启即热生效）
        self.renderer._sprite_cache = {}
        self.renderer._sprite_frame_cache = {}
        _SPRITE_PATH_CACHE.clear()

    def save_pos(self):
        try:
            r = wintypes.RECT()
            user32.GetWindowRect(self.hwnd, ctypes.byref(r))
            # 读出来再改，不要从零新造一个 dict：work_dir 这类键是别处存进去的，
            # 整份覆盖会把它抹掉，下次「下班ing」又找不到脚本。
            try:
                with open(CFG, "r", encoding="utf-8-sig") as f:
                    data = json.load(f) or {}
            except Exception:
                data = {}
            data["x"], data["y"] = r.left, r.top
            # 保留已选皮肤，避免拖动位置时把 skin 抹掉。
            # 必须以「磁盘上的 skin」为准：内存里的 self.skin 可能还没轮到
            # _maybe_reload_skin 轮询（50ms 级窗口期），这时点一下窗口就会把
            # 控制台刚切好的皮肤回写成旧值 —— 表现就是「皮肤改不上去/自己变回去」。
            try:
                with open(CFG, "r", encoding="utf-8-sig") as f:
                    disk_skin = str((json.load(f) or {}).get("skin") or "")
            except Exception:
                disk_skin = ""
            skin = disk_skin or getattr(self, "skin", None) or "default"
            data["skin"] = skin
            with open(CFG, "w", encoding="utf-8") as f:
                json.dump(data, f)
            # 自己写的，刷新 mtime，避免下一 tick 误判为控制台改动而重载
            self._cfg_mtime = os.path.getmtime(CFG)
        except Exception:
            pass

    def _apply_active_state(self, now):
        """按 active_list 决定当前展示哪个 AI 的状态。

        - 0 个活跃：idle
        - 1 个活跃：固定展示它
        - 多个活跃：每个停留 ROTATE_SECONDS 秒后轮换；列表变化时立即从头展示
        """
        items = self.active_list
        # 静默判定：超过 SILENCE_CONVERGE_AFTER(90s) 没有任何 AI 事件时，
        # 仅剩的 running 会话才视为停摆（对齐服务端 running TTL 90s）。
        # 关键：AI 思考/等模型响应时工具调用间隔常达 30~70s，旧值 22s 会
        # 把正常运行的任务误判为停摆 → 强制 idle → 紧接着秒睡。改用 90s。
        # 待审批/已完成/出错属高优先级终态，必须保持显示，不参与静默收敛。
        if (self.last_event_at > 0
                and now - self.last_event_at > SILENCE_CONVERGE_AFTER
                and all(v == "running" for _, v in items)):
            items = []
            self._silent = True
        else:
            self._silent = False
        if not items:
            self.state, self.provider = "idle", ""
            self.rotate_at = now
            return
        if len(items) == 1:
            self.state, self.provider = items[0][1], items[0][0]
            self.rotate_at = now
            return
        # 列表内容变化（新增/减少 AI 或状态改变）→ 立即从第 0 个重新展示
        sig = tuple(items)
        if sig != getattr(self, "_last_active_sig", None):
            self._last_active_sig = sig
            self._rotate_idx = 0
            self.rotate_at = now
        # 到点轮换到下一个
        if now - self.rotate_at >= ROTATE_SECONDS:
            self._rotate_idx = (getattr(self, "_rotate_idx", 0) + 1) % len(items)
            self.rotate_at = now
        idx = getattr(self, "_rotate_idx", 0) % len(items)
        self.state, self.provider = items[idx][1], items[idx][0]

    # ---- 动画 ----
    def _spawn(self, kind, x, y, **opts):
        """粒子（坐标 1x 像素），对齐 web spawnParticle。"""
        self.particles.append({
            "kind": kind, "x": x, "y": y,
            "vx": opts.get("vx", (random.random() - 0.5) * 26),
            "vy": opts.get("vy", -24 - random.random() * 28),
            "gravity": opts.get("gravity", 0.0),
            "wobble": random.random() * math.pi * 2,
            "life": 1.0,
            "decay": opts.get("decay", 0.5 + random.random() * 0.35),
            "size": opts.get("size", 8 + random.random() * 6),
            "text": opts.get("text"),
            "color": opts.get("color"),
        })

    # 撒花用的花瓣配色（粉紫兔猫水彩风）
    PETAL_COLORS = ((255, 176, 200), (255, 205, 220),
                    (255, 150, 185), (255, 232, 240))
    # 扬手时的爪心位置（1x 像素）：与 completed_unread_02.png（扬手帧）实测对齐，
    # 3x 画布上在 (334, 330) / 3 ≈ (111, 110)。改贴图后要重新量。
    PAW_XY = (91.7, 95.7)

    def _petal_burst(self, power=1.0):
        """扬手撒一把花瓣：爪心扇形抛出 + 画面上方飘落。power 递减出三波。"""
        px, py = self.PAW_XY
        cols = self.PETAL_COLORS
        for _ in range(max(4, int(round(10 * power)))):
            th = math.radians(random.uniform(22, 158))
            spd = random.uniform(110, 205) * power
            off = random.uniform(8, 16)          # 出生点沿抛出方向前移，别糊在爪子上
            self._spawn("petal",
                        px + math.cos(th) * off + random.uniform(-5, 5),
                        py - math.sin(th) * off + random.uniform(-5, 5),
                        vx=math.cos(th) * spd, vy=-math.sin(th) * spd,
                        gravity=95, decay=0.95,
                        size=random.uniform(3.6, 6.2),
                        color=random.choice(cols))
        for _ in range(2):                       # 天上一直有花在落
            self._spawn("petal", random.uniform(24, W - 24), random.uniform(-14, -4),
                        vx=random.uniform(-24, 24), vy=random.uniform(55, 95),
                        gravity=40, decay=0.8,
                        size=random.uniform(3.4, 5.6),
                        color=random.choice(cols))

    @staticmethod
    def _in_rect(x, y, rect):
        x0, y0, x1, y1 = rect
        return x0 <= x <= x1 and y0 <= y <= y1

    def _ack_notice(self, nid):
        """通知服务端该提醒已看，避免下次轮询又弹。"""
        if not nid or str(nid).startswith("local:"):
            # 本地生成的气泡（如上班时的今日定时任务）没有服务端记录，无需 ack
            return
        def worker():
            try:
                data = json.dumps({"id": nid}).encode("utf-8")
                req = urllib.request.Request(
                    f"http://127.0.0.1:{SERVER_PORT}/api/notify/ack",
                    data=data, headers={"Content-Type": "application/json"})
                with urllib.request.urlopen(req, timeout=2):
                    pass
            except Exception:
                pass
        threading.Thread(target=worker, daemon=True).start()

    def _set_pet_visible(self, visible):
        """气泡期间把桌宠本体藏起来。

        气泡上沿本来就趴着同一只猫，桌角再站一只就成了"两只猫"。
        藏起来后气泡直接占据桌宠原来的位置，视觉上就是"桌宠变成了提醒卡"。
        """
        if not self.hwnd:
            return
        try:
            if visible:
                user32.ShowWindow(self.hwnd, 5)   # SW_SHOW
                user32.SetWindowPos(self.hwnd, HWND_TOPMOST, 0, 0, 0, 0,
                                    SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE)
            else:
                user32.ShowWindow(self.hwnd, SW_HIDE)
        except Exception:
            pass

    def _dismiss_notice(self, ack=True):
        notice = self.notice
        self.notice = None
        self.notice_win.hide()
        # 还有排队气泡时不急着把桌宠放出来，否则会闪一下又被下一张盖回去
        if not self.notice_queue:
            self._set_pet_visible(True)
        if notice and ack:
            self._ack_notice(str(notice.get("id") or ""))

    def _on_notice_received(self, notice):
        """气泡里点「已收到」：确认服务端并立刻准备下一条。"""
        self._dismiss_notice(ack=True)

    def tick(self):
        now = time.time()
        dt = max(0.008, min(0.1, now - self.last_t))
        self.last_t = now
        self.phase += dt
        self._maybe_reload_skin()
        # 提醒气泡：单条必须点「已收到」才消失；仅当还有排队时才 8 秒自动轮播，
        # 避免被第一条独占，同时保证"最后一条"停留等待确认。
        if not self.notice and self.notice_queue:
            self.notice = self.notice_queue.pop(0)
            self.notice["shown_at"] = now
            # 后面还排着队 → 8 秒后自动切下一条；已是最后一条 → 常驻待确认。
            self.notice["until"] = (now + 8.0) if self.notice_queue else 0.0
            # E5：提醒冒出来时桌宠调皮地眨一次眼
            self.wink["r" if random.random() < 0.5 else "l"] = 1.0
            self.bounce_s.vel -= 70
            if self.hwnd:
                self.notice_win.show(self.notice, self.hwnd)
                # 气泡占位：藏起桌宠本体，避免同屏两只猫
                self._set_pet_visible(False)
                pr = wintypes.RECT()
                user32.GetWindowRect(self.hwnd, ctypes.byref(pr))
                self._notice_pet_pos = (pr.left, pr.top, pr.right, pr.bottom)
        elif self.notice and self.hwnd:
            pr = wintypes.RECT()
            user32.GetWindowRect(self.hwnd, ctypes.byref(pr))
            pos = (pr.left, pr.top, pr.right, pr.bottom)
            if pos != getattr(self, "_notice_pet_pos", None):
                self._notice_pet_pos = pos
                self.notice_win._position(self.hwnd)
                self.notice_win._redraw()
            # 仅当设了轮播截止时间才自动切换（多条排队时）；最后一条 until=0 常驻。
            until = self.notice.get("until", 0)
            if until and now >= until:
                self._dismiss_notice(ack=True)
        self._apply_active_state(now)
        st = self.state

        # ---- 状态切换瞬间的爆发动作（对齐 web prevCombined 检测）----
        if st != self.prev_state:
            # 离开困倦/任何时候切状态：清掉残留 Z 粒子与上一个状态的气泡，
            # 否则「等你拍板」的问号会和「已完成」的对勾同时挂在头上。
            self.particles = [p for p in self.particles
                              if p.get("kind") not in ("z", "bubble")]
            self.ring_until = now + 0.5
            # 切换：一圈光环 + 少量星点（只做一次性 pop 视觉，不加弹跳，
            # 主人明确要求运行中/等待审批不上下抖动，两者不能打架）
            for _ in range(6):
                ang = random.random() * math.pi * 2
                rr = W * 0.20
                self._spawn("spark", W * 0.5 + math.cos(ang) * rr,
                            H * 0.48 + math.sin(ang) * rr * 0.62,
                            vx=math.cos(ang) * 26, vy=math.sin(ang) * 15 - 8,
                            decay=0.9, size=6 + random.random() * 3)
            if st == "running":
                # 主人要求 running 不上下抖动：清空弹跳弹簧，不加冲量
                self.idle_start = now
                self.next_run_key = now + 0.2
                self.bounce_s.v = 0.0
                self.bounce_s.vel = 0.0
                self.sqx_s.target = 1.0
                self.sqy_s.target = 1.0
            elif st == "waiting_user":
                # 主人要求 waiting_user 不上下抖动：清空弹跳弹簧，不加冲量
                self.idle_start = now
                self.bounce_s.v = 0.0
                self.bounce_s.vel = 0.0
                self.sqx_s.target = 1.0
                self.sqy_s.target = 1.0
                self.next_wait_hop = now + 9999
                self.next_wait_bubble = now + 1.4
            elif st == "completed_unread":
                self.idle_start = now
                # 已完成改为「挎花篮撒花」帧动画：清空弹跳/挤压，避免和动画叠加
                self.bounce_s.v = 0.0
                self.bounce_s.vel = 0.0
                self.sqx_s.target = 1.0
                self.sqy_s.target = 1.0
                self.next_happy_hop = now + 9999
                # 完成：立刻来一圈星点 + 对勾气泡（花瓣交给帧动画第 5 步触发）
                self._petal_step = -1
                for _ in range(10):
                    self._spawn("spark", W * 0.5 + (random.random() - 0.5) * W * 0.56,
                                H * 0.34 + (random.random() - 0.5) * H * 0.16,
                                vx=(random.random() - 0.5) * 70,
                                vy=-10 - random.random() * 55,
                                gravity=18, decay=0.45, size=7 + random.random() * 5)
                self._spawn("bubble", W * 0.73, H * 0.20,
                            text="✓", vy=-5, decay=0.22, size=20)
            elif st == "failed":
                self.idle_start = now
                self.shiver_until = now + 0.45
                self.tilt_s.vel += 1.8
                self.next_fail_bubble = now + 1.0
                self.next_fail_tear = now + 0.8
            else:  # idle
                self.idle_start = now
                self.next_idle_bubble = now + 1.0
            self.prev_state = st

        # 静默收敛时把空闲起点对齐到最后一次真实事件，避免「切回 idle 又重等 22 秒」。
        # 但「人刚摸过」必须优先：取两者较晚者，否则抚摸重置的 idle_start
        # 会被旧的 last_event_at 覆盖回去，摸完一帧就睡。
        if self._silent and self.last_event_at > 0:
            self.idle_start = min(self.idle_start,
                                  max(self.last_event_at, self.last_user_at))

        is_sleepy = (st == "idle" and (now - self.idle_start) > SLEEPY_AFTER
                     and self.react_kind is None)
        # ---- 目标颜色（sleepy 换暗蓝）----
        tgt = SLEEPY if is_sleepy else STATE_COLOR.get(st, SILVER)
        for i in range(3):
            self.cur[i] = lerp(self.cur[i], tgt[i], min(1.0, dt * 6.0))

        # ---- 点击反应处理 ----
        reacting = now < self.react_until
        if reacting and self.react_kind == "wake_startle":
            col_override = WAKE_ICE
            self.tgx = self.react_tx * 20
            self.tgy = self.react_tx * 10 - 4
            self.tilt_s.target = self.react_side * 0.08
        else:
            col_override = None
            # 反应结束后必须清空：残留的 react_kind 会让 is_sleepy 永远为 False
            self.react_kind = None
            self.tilt_s.target = 0.0

        # ---- 各状态编排（对齐 web per-mood choreography）----
        # 所有皮肤共用同一套编排与时序；皮肤差异只在图画本身（贴图 vs 矢量脸）。
        dash = 0.0
        t = self.phase
        if st == "running":
            # 主人要求：running 完全不上下抖动（动画帧自身已有敲键盘律动）
            self.tilt_s.target = 0.0
            self.bounce_s.target = 0.0
            self.sqx_s.target = 1.0
            self.tgx, self.tgy = 0, 0
        elif st == "waiting_user":
            # 主人要求：waiting_user 完全不上下抖动，动画帧自身完成眨眼/尾巴/耳朵
            self.tilt_s.target = 0.0
            self.bounce_s.target = 0.0
            self.sqx_s.target = 1.0
            self.sqy_s.target = 1.0
            self.tgx, self.tgy = 0, 0
        elif st == "completed_unread":
            # 已完成：撒花帧动画自带动作，代码层不再上下弹跳/挤压
            self.tilt_s.target = 0.0
            self.bounce_s.target = 0.0
            self.sqx_s.target = 1.0
            self.sqy_s.target = 1.0
            # 撒花与帧动画严格对齐：一轮 24 步、12fps，扬手在第 5 步，
            # 花瓣就在第 5/7/9 步各抛一把（力度递减），正好是手臂扬起那 0.3 秒。
            # 用 phase 推导步号，状态从任意时刻切进来都对得上。
            _anim = (skin_of(self.skin).get("animations") or {}).get("completed_unread") or {}
            _fps = float(_anim.get("fps", 12))
            _cycle = len(_anim.get("seq") or []) or 24
            _step = int(self.phase * _fps)
            if _step != self._petal_step:
                self._petal_step = _step
                _ph = _step % _cycle
                if _ph in (5, 7, 9):
                    self._petal_burst(1.0 if _ph == 5 else (0.86 if _ph == 7 else 0.74))
        elif st == "failed":
            # 主人要求：出错态也不要上下抖。原先这里是
            # bounce.target = sin(t*3.6)*2 + 2（±2px 常驻正弦）并且每 1.6s
            # 再 vel -= 75 向上弹一下，帧里改掉纵向位移也压不住它。
            # 现在纵向全部归零，只保留左右抖一下 + 帧自身的横向起伏。
            self.tilt_s.target = 0.0
            self.bounce_s.target = 0.0
            self.sqx_s.target = 1.02
            if now >= self.next_fail_shiver:
                self.shiver_until = now + 0.22
                self.next_fail_shiver = now + 1.6
        elif is_sleepy:
            self.tilt_s.target = math.sin(t * 0.45) * 0.03
            self.bounce_s.target = math.sin(t * 1.05) * 2.2 + 4
            self.sqx_s.target = 1.02
            if now >= self.next_z_at:
                self._spawn("z", W * 0.73 + (random.random() - 0.5) * 8,
                            H * 0.30, vy=-13, vx=5, decay=0.5, size=9)
                self.next_z_at = now + 1.3 + random.random() * 0.9
        else:  # idle 清醒
            self.tilt_s.target = math.sin(t * 0.45) * 0.03
            self.bounce_s.target = math.sin(t * 1.45) * 2.2
            self.sqx_s.target = 1.0
            if random.random() < 0.02 * (dt * 60):
                self.tgx = random.uniform(-0.5, 0.5)
                self.tgy = random.uniform(-0.3, 0.3)

        # ---- sprite 速度线接线 ----
        # 回归修复：_sprite_dash_level / _sprite_run / _sprite_idle_dash 三个函数
        # 都还在，但没有任何地方调用它们，dash 恒为 0 → 运行中的三道速度线整体消失。
        # 这里只接「线」：running 常驻满强度。打字动画是原地动作，不做左右位移
        # （_sprite_run 会带 ±0.18W 滑步和 7px 弹跳，跟"不许整只上下抖"打架）。
        if has_sprite_skin(self.skin):
            dash = self._sprite_dash_level(now) if st == "running" else 0.0

        # ---- 状态氛围小效果 ----
        if st == "idle" and not is_sleepy:
            if now >= self.next_idle_bubble:
                txt = "?" if random.random() < 0.7 else "!"
                self._spawn("bubble", W * 0.72, H * 0.20,
                            text=txt, vy=-6, decay=0.28, size=18)
                self.next_idle_bubble = now + random.uniform(6.0, 10.0)
        elif st == "waiting_user":
            if now >= self.next_wait_bubble:
                self._spawn("bubble", W * 0.74, H * 0.22,
                            text="?", vy=-5, decay=0.26, size=18)
                self.next_wait_bubble = now + random.uniform(4.5, 7.0)
        elif st == "running":
            if now >= self.next_run_key:
                self._spawn("spark", W * 0.5 + random.uniform(-0.16, 0.16) * W,
                            H * 0.76, vx=random.uniform(-8, 8), vy=-18,
                            decay=1.6, size=7)
                self.next_run_key = now + 0.14
        elif st == "failed":
            # 落泪：从两只眼睛的下眼睑交替掉，眼睛在 1x 画布上的位置约
            # x=0.41W / 0.515W、y=0.555H（sprite 520x512 居中、anchor 0.60 推出来的）
            if now >= self.next_fail_tear:
                # 眼睛在成品 1x 画布上的实测位置：x≈0.405W / 0.525W，下眼睑 y≈0.43H
                # （之前按 sprite 原始像素换算成 0.555H，落点偏低 30px，泪珠掉在爪子上）
                ex = W * (0.405 if random.random() < 0.5 else 0.525)
                self._spawn("tear", ex, H * 0.43, vx=random.uniform(-1.2, 1.2),
                            vy=2.5, gravity=18, decay=0.7,
                            size=4.0 + random.random() * 1.0)
                self.next_fail_tear = now + 0.9 + random.random() * 0.8

        # ---- 弹簧步进 ----
        gx = self.gx_s.step(dt)
        gy = self.gy_s.step(dt)
        tilt = self.tilt_s.step(dt)
        bY = self.bounce_s.step(dt)
        sX = max(0.75, min(1.28, self.sqx_s.step(dt)))
        sY = max(0.72, min(1.28, self.sqy_s.step(dt)))

        # ---- 眨眼（对齐 web：双眨概率/困倦慢眨/睁眼小 pop）----
        # completed 用月牙笑眼，眨眼会互相打架，保持排除；failed 现在有闭眼帧了，
        # 允许眨眼（主人要求在出错状态也眨眼）。
        if (st != "completed_unread" and not reacting
                and self.blink_phase == 0 and now >= self.next_blink):
            self.blink_phase = 0.001
            self.double_blink = random.random() < (0.3 if is_sleepy else 0.18)
        blink_lid = 0.0
        if self.blink_phase > 0:
            self.blink_phase += dt * (5.2 if is_sleepy else 8.8)
            if self.blink_phase >= 1:
                self.blink_phase = 0.0
                if st != "failed":
                    # 睁眼小 pop 是纵向弹一下；failed 明确不许上下抖，跳过
                    self.sqy_s.vel += 0.65
                if self.double_blink:
                    self.double_blink = False
                    self.next_blink = now + 0.115
                else:
                    self.next_blink = now + ((3.8 + random.random() * 3.2) if is_sleepy
                                             else (2.1 + random.random() * 3.1))
            else:
                blink_lid = math.sin(self.blink_phase * math.pi)

        # ---- wink 衰减 ----
        for k in self.wink:
            if self.wink[k] > 0:
                self.wink[k] = max(0.0, self.wink[k] - dt * 2.2)

        # ---- 粒子步进（对齐 web 粒子物理）----
        # Z 粒子只在真正趴睡（is_sleepy）时存在：非困倦时立即剔除，
        # 杜绝"任何时候都飘 z"（旧实现里 Z 脱离状态残留数秒）。
        alive = []
        for p in self.particles:
            if p.get("kind") == "z" and not is_sleepy:
                continue
            p["vy"] += p["gravity"] * dt
            p["x"] += (p["vx"] + math.sin(t * 4 + p["wobble"]) * 8) * dt
            p["y"] += p["vy"] * dt
            p["life"] -= p["decay"] * dt
            if p["life"] > 0:
                alive.append(p)
        self.particles = alive

        self.render_frame(blink_lid, gx, gy, tilt, bY, sX, sY,
                          col_override, is_sleepy, now, dash)

    def _sprite_dash_level(self, now):
        """当前疾跑强度 0..1（running 常驻 + 待机冲刺包络）。"""
        d = 0.0
        if self.state == "running":
            d = 1.0
        if now < self.dash_until:
            remain = self.dash_until - now
            d = max(d, min(1.0, remain / 0.12))  # 收尾 0.12s 淡出
        return d

    def _sprite_run(self, now, dt):
        """sprite 皮肤 running：窗内水平疾驰折返 + 步频弹跳挤压 + 扬尘。"""
        t = self.phase
        lo, hi = -W * 0.18, W * 0.18
        period = 3.4
        u = (t % period) / period
        tri = u * 2 if u < 0.5 else 2 - u * 2
        pos = lo + (hi - lo) * (1 - math.cos(tri * math.pi)) / 2
        self.sprite_dx = pos
        # 方向：三角波前半段向右、后半段向左 → 换帧镜像与速度线方向
        new_dir = 1 if u < 0.5 else -1
        if new_dir != self.run_dir:
            self.run_dir = new_dir
        self.sprite_dx_t = pos
        # 步频：高频起伏 + 每步落地挤压
        self.tilt_s.target = self.run_dir * 0.115 + math.sin(t * 15.0) * 0.012
        self.bounce_s.target = abs(math.sin(t * 8.2)) * -7.0
        self.sqx_s.target = 1.05 + math.sin(t * 8.2) * 0.03
        self.sqy_s.target = 1.0 - math.sin(t * 8.2) * 0.028
        # 扬尘：脚后跟周期性冒小点
        if not hasattr(self, "_next_dust_at"):
            self._next_dust_at = 0.0
        if now >= self._next_dust_at:
            self._spawn("dot", W * 0.5 - self.run_dir * W * 0.22 + self.sprite_dx,
                        H * 0.74, vx=-self.run_dir * (26 + random.random() * 18),
                        vy=-8 - random.random() * 10, gravity=46,
                        decay=1.9, size=4.5)
            self._next_dust_at = now + 0.13

    def _sprite_idle_dash(self, now, dt):
        """sprite 皮肤 idle：偶发原地短冲刺（借奔跑帧+速度线展示灵动），返回 dash 强度。"""
        t = self.phase
        dashing = now < self.dash_until
        if dashing:
            # 冲刺期：从 0 冲到 ±0.16W 再回弹（sin 半周期），短暂奔跑律动
            span = 0.62
            prog = 1.0 - max(0.0, (self.dash_until - now) / span)
            self.sprite_dx = self.dash_dir * W * 0.16 * math.sin(prog * math.pi)
            self.tilt_s.target = self.dash_dir * 0.08
            self.bounce_s.target = abs(math.sin(t * 9.5)) * -4.0
            return min(1.0, (self.dash_until - now) / 0.12)
        else:
            self.tilt_s.target = math.sin(t * 0.45) * 0.03
            self.sprite_dx *= max(0.0, 1.0 - dt * 6.0)  # 回中
        if now >= self.next_dash_at:
            self.dash_dir = 1 if random.random() < 0.5 else -1
            self.dash_until = now + 0.62
            self.next_dash_at = now + 9.0 + random.random() * 8.0
            self.bounce_s.vel -= 90
        return 0.0

    def _maybe_sleep_twitch(self, now):
        """趴睡偶发睡姿抽动：耳朵/身体轻抖一下（whisker twitch）。"""
        if not hasattr(self, "_next_twitch_at"):
            self._next_twitch_at = now + random.uniform(6.0, 14.0)
        if now >= self._next_twitch_at:
            self.tilt_s.vel += random.choice([-1, 1]) * 0.45
            self.sqx_s.vel += random.choice([-1, 1]) * 0.5
            self._next_twitch_at = now + random.uniform(7.0, 16.0)

    @staticmethod
    def _fx_col(col):
        """氛围层对比色：白/银状态色叠在浅色桌面上等于隐形，按亮度压暗或提亮。"""
        r, g, b = col[0], col[1], col[2]
        lum = 0.299 * r + 0.587 * g + 0.114 * b
        if lum >= 185:            # 近白 → 压到 ~55% 亮度
            k = 0.55
            return (int(r * k), int(g * k), int(b * k))
        if lum <= 46:             # 过暗 → 提到可读亮度
            k = 1.9
            return (min(255, int(r * k) + 40), min(255, int(g * k) + 40),
                    min(255, int(b * k) + 40))
        return (r, g, b)

    def _apply_fx(self, img, st, col, phase):
        """状态氛围层：气泡/爱心/撒花/雨云/速度线/板光/光环/脸红。"""
        out = img
        now = time.time()
        pd = ImageDraw.Draw(out, "RGBA")
        fxc = self._fx_col(col)
        # ---- 粒子 ----
        petal_layer = None          # 花瓣单独一层，最后再 alpha_composite（见下方注释）
        for p in self.particles:
            alpha = int(max(0.0, min(1.0, p.get("life", 1.0))) * 255)
            if alpha <= 0:
                continue
            x, y = p["x"], p["y"]
            c = p.get("color") or fxc
            kind = p.get("kind")
            if kind == "spark":
                r = max(2.0, p.get("size", 8) * 0.5)
                # 先画一圈反向亮度描边：浅色桌面靠深描边、深色桌面靠亮描边，
                # 这样宝石绿/银白的星点在两种壁纸上都不会糊掉。
                halo = (255, 255, 255, int(alpha * 0.55)) if sum(c) < 470 \
                    else (58, 48, 82, int(alpha * 0.55))
                hp = []
                for i in range(8):
                    ang = math.pi / 4 * i
                    rr = (r + 1.6) if i % 2 == 0 else (r + 1.6) * 0.42
                    hp.append((x + math.cos(ang) * rr, y + math.sin(ang) * rr))
                pd.polygon(hp, fill=halo)
                pts = []
                for i in range(8):
                    ang = math.pi / 4 * i
                    rr = r if i % 2 == 0 else r * 0.32
                    pts.append((x + math.cos(ang) * rr, y + math.sin(ang) * rr))
                pd.polygon(pts, fill=c + (alpha,))
            elif kind == "petal":
                # 撒花花瓣：小水滴形，用 wobble + 存活度做翻转感。
                # 只画到独立图层再 alpha_composite：ImageDraw 在 "RGBA" 模式下
                # 直接用半透明色画多边形，会把像素 alpha 改成墨色 alpha（不合成），
                # 而 _present 会做预乘 → 半透明花瓣会被乘暗成灰褐色（实测 123,117,121）。
                s = p.get("size", 5.0)
                ang = p["wobble"] + (1.0 - p.get("life", 1.0)) * 4.2
                ca, sa = math.cos(ang), math.sin(ang)
                # 淡入淡出：出生 10% 段淡入，余下靠 life 自然淡出，
                # 否则花瓣会「啪」地冒出来，看着像闪烁。
                a_p = int(alpha * min(1.0, (1.0 - p.get("life", 1.0)) * 9.0))
                if a_p > 4:
                    if petal_layer is None:
                        petal_layer = Image.new("RGBA", out.size, (0, 0, 0, 0))
                        pd_petal = ImageDraw.Draw(petal_layer)
                    pp = []
                    for k in range(7):
                        th = math.pi * k / 6.0
                        rx = math.sin(th) * s * 0.62
                        ry = math.cos(th) * s
                        pp.append((x + rx * ca - ry * sa, y + rx * sa + ry * ca))
                    for k in range(5, -1, -1):
                        th = math.pi * k / 6.0
                        rx = -math.sin(th) * s * 0.62
                        ry = math.cos(th) * s
                        pp.append((x + rx * ca - ry * sa, y + rx * sa + ry * ca))
                    pd_petal.polygon(pp, fill=c + (a_p,))
            elif kind == "heart":
                s = p.get("size", 5)
                pd.ellipse((x - s, y - s * 0.7, x, y + s * 0.1), fill=c + (alpha,))
                pd.ellipse((x, y - s * 0.7, x + s, y + s * 0.1), fill=c + (alpha,))
                pd.polygon([(x - s * 0.9, y), (x + s * 0.9, y), (x, y + s * 1.2)],
                           fill=c + (alpha,))
            elif kind == "bubble":
                txt = p.get("text") or "?"
                f = self.fx_font
                # 对勾在 arialbd 里是缺字（会画成空心方框），改成矢量折线
                tick = txt in ("✓", "✔", "√")
                if tick:
                    bw = bh = 12
                    bb = (0, 0, bw, bh)
                else:
                    bb = pd.textbbox((0, 0), txt, font=f)
                    bw, bh = bb[2] - bb[0], bb[3] - bb[1]
                pad = 8
                w, h = bw + pad * 2, bh + pad * 2
                x0, y0 = x - w / 2, y - h
                # 描边用对比色：白细边在浅色桌面上等于没有边框
                edge = self._fx_col(c)
                # 阴影保证浅色桌面也看得见
                pd.rounded_rectangle((x0 + 2, y0 + 3, x0 + w + 2, y0 + h + 3),
                                     radius=h / 2, fill=(40, 34, 60, int(alpha * 0.22)))
                pd.rounded_rectangle((x0, y0, x0 + w, y0 + h), radius=h / 2,
                                     fill=(255, 255, 255, alpha),
                                     outline=edge + (alpha,), width=2)
                pd.polygon([(x - 5, y0 + h - 2), (x - 11, y0 + h + 7),
                            (x + 2, y0 + h - 2)], fill=(255, 255, 255, alpha))
                pd.line([(x - 5, y0 + h - 1), (x - 11, y0 + h + 7),
                         (x + 2, y0 + h - 1)], fill=edge + (alpha,), width=2)
                if tick:
                    tx0, ty0 = x0 + pad, y0 + pad
                    pd.line([(tx0 + 1, ty0 + 6.5), (tx0 + 4.5, ty0 + 10.5),
                             (tx0 + 11, ty0 + 1.5)],
                            fill=(72, 62, 96, alpha), width=3, joint="curve")
                else:
                    pd.text((x0 + pad - bb[0], y0 + pad - bb[1]), txt, font=f,
                            fill=(72, 62, 96, alpha))
            elif kind == "z":
                # 深色底/浅色底都要看得见：浅色字 + 深色描边
                try:
                    pd.text((x, y), "z", font=self.fx_font_big,
                            fill=(246, 249, 255, alpha),
                            stroke_width=2, stroke_fill=(64, 58, 92, int(alpha * 0.9)))
                except TypeError:
                    pd.text((x, y), "z", font=self.fx_font_big, fill=c + (alpha,))
            elif kind == "hint":
                # 中文提示：按可用宽度自动选字号并水平居中，保证整句完整显示
                # （之前用 arialbd 18px，CJK 没有字形 → 已重载/未找到脚本 全变成空白）
                txt = p.get("text") or ""
                max_w = W - 24
                f = self.fx_font
                for _sz in (40, 34, 30, 24, 20, 17):
                    cand = self.fx_cjk.get(_sz, self.fx_font)
                    try:
                        tw = pd.textlength(txt, font=cand)
                    except Exception:
                        tw = 999
                    if tw <= max_w:
                        f = cand
                        break
                tw = pd.textlength(txt, font=f) if txt else 0
                pd.text((max(6, W * 0.5 - tw / 2), y), txt, font=f,
                        fill=c + (alpha,))
            elif kind == "text":
                # 惊醒/惊讶的「!」：32px + 白描边，深色壁纸也看得见
                try:
                    pd.text((x, y), p.get("text") or "!", font=self.fx_font_alert,
                            fill=c + (alpha,), stroke_width=2,
                            stroke_fill=(250, 250, 255, int(alpha * 0.9)))
                except TypeError:
                    pd.text((x, y), p.get("text") or "!", font=self.fx_font_alert,
                            fill=c + (alpha,))
            elif kind == "tear":
                # 泪滴：浅蓝椭圆 + 左上高光，落下时随 gravity 加速
                s = p.get("size", 3)
                pd.ellipse((x - s * 0.62, y - s, x + s * 0.62, y + s),
                           fill=(168, 214, 255, alpha))
                pd.ellipse((x - s * 0.30, y - s * 0.70, x + s * 0.06, y - s * 0.30),
                           fill=(255, 255, 255, int(alpha * 0.85)))
            else:
                pd.ellipse([x - 2.6, y - 2.6, x + 2.6, y + 2.6],
                           fill=c + (alpha,))

        # 花瓣图层合成：放在粒子循环之后、其它 UI 之前，花瓣压在猫身上但在气泡之下
        if petal_layer is not None:
            out.alpha_composite(petal_layer)

        # ---- 运行速度线 ----
        # 不在这里画：_frame_sprite 里原有 dash 速度线（sprite.width*0.46 处三道）
        # 已经覆盖这个需求，再叠一层会变成六道，比原来看起来乱。

        # ---- 等待：板子呼吸光 ----
        if st == "waiting_user":
            glow = Image.new("RGBA", out.size, (0, 0, 0, 0))
            gd = ImageDraw.Draw(glow)
            a = int(20 + 18 * abs(math.sin(phase * 2.0)))
            gd.rounded_rectangle((W * 0.20, H * 0.70, W * 0.80, H * 0.94),
                                 radius=14, fill=fxc + (a,))
            glow = glow.filter(ImageFilter.GaussianBlur(8))
            out.alpha_composite(glow)
            pd = ImageDraw.Draw(out, "RGBA")

        # ---- 失败：小雨云 ----
        if st == "failed":
            cx, cy = W * 0.80, H * 0.10
            cloud = (150, 150, 175, 225)
            pd.ellipse((cx - 16, cy - 7, cx + 2, cy + 11), fill=cloud)
            pd.ellipse((cx - 25, cy + 2, cx - 7, cy + 16), fill=cloud)
            pd.ellipse((cx - 2, cy, cx + 18, cy + 16), fill=cloud)
            for i in range(3):
                rx = cx - 18 + i * 14
                ry = cy + 18 + int((phase * 16 + i * 9) % 18)
                pd.line((rx, ry, rx - 2, ry + 6), fill=(140, 190, 255, 200), width=2)

        # ---- 完成：进入光环 ----
        if now < self.ring_until:
            t = 1.0 - (self.ring_until - now) / 0.5
            r = int(W * (0.18 + 0.16 * t))
            al = int(210 * (1 - t))
            pd.arc((W / 2 - r, H * 0.48 - r, W / 2 + r, H * 0.48 + r),
                   200, 340, fill=fxc + (max(0, al),), width=4)

        # ---- 被摸：柔光脸红 ----
        if now < self.pet_until:
            glow = Image.new("RGBA", out.size, (0, 0, 0, 0))
            gd = ImageDraw.Draw(glow)
            gd.ellipse((W * 0.37, H * 0.50, W * 0.47, H * 0.57),
                       fill=(255, 96, 150, 120))
            gd.ellipse((W * 0.57, H * 0.50, W * 0.67, H * 0.57),
                       fill=(255, 96, 150, 120))
            glow = glow.filter(ImageFilter.GaussianBlur(5))
            out.alpha_composite(glow)
        return out

    def render_frame(self, blink_lid=0.0, gx=0.0, gy=0.0, tilt=0.0, bY=0.0,
                     sX=1.0, sY=1.0, col_override=None, sleepy=False, now=0.0,
                     dash=0.0):
        # OLED 防烧屏极慢漂移（±3.5px / ~4 分钟）
        shift_x = math.sin(now * 0.000028) * 3.5
        shift_y = math.cos(now * 0.000021) * 3.0
        # 颜色接线：点击惊醒覆盖色 > 每帧渐变色。
        # tick() 已把 self.cur 渐变到目标色（困倦时 SLEEPY 暗蓝、状态切换时状态色）；
        # 之前只传 col_override（非反应时为 None），渲染器便永远回退到 STATE_COLOR[st]，
        # 导致困倦只有 Z 粒子和慢眨眼、颜色却仍是银白。这里恢复渐变色的使用。
        col = col_override or tuple(int(round(v)) for v in self.cur)
        # sprite 皮肤 running：仅把图画换成 run/ 目录的多帧贴图并按 fps 轮播。
        # 时序/编排/位移/速度线与 default 完全一致（sprite_dx=0、dash=0、run_dir=1），
        # 唯一差异是"看到的图"本身。
        # 关键：sprite/vector 都要用派生后的 sleepy 状态名，否则 idle 永不切趴睡图。
        # 这里必须先算 draw_state 再选帧动画 —— 困倦时 self.state 仍是 "idle"，
        # 只要 animations 里存在 idle，用 self.state 去查就会命中 idle 的帧动画，
        # 把 sleepy.png 顶掉，表现就是「一直显示睁眼的待机图，看不出已经睡了」。
        draw_state = "sleepy" if sleepy else self.state
        sprite_anim = None
        if has_sprite_skin(self.skin):
            anim_cfg = ((skin_of(self.skin).get("animations") or {})
                        .get(draw_state) or {})
            if anim_cfg:
                frames = self.renderer._sprite_frame_layers(self.skin, draw_state)
                if frames:
                    fps = float(anim_cfg.get("fps", 10))
                    step = int(self.phase * fps)
                    seq = anim_cfg.get("seq")
                    # seq 允许「一张图停好几帧」：撒花只有 3 张姿势图，
                    # 靠序号表排节奏，比存 24 张重复图省 90% 体积。
                    idx = (seq[step % len(seq)] if seq else step) % len(frames)
                    sprite_anim = frames[idx][0]
        img = self.renderer.frame(
            draw_state, blink_lid, gx, gy,
            self.wink["l"], self.wink["r"],
            1.0 if self.state == "completed_unread" else 0.0,
            self.phase, time.strftime("%H:%M"), self.provider,
            tilt=tilt, sx=sX, sy=sY, dy=bY, shiver=shift_x,
            oshift=(shift_x, shift_y), override=col,
            particles=self.particles, skin=self.skin,
            sprite_anim=sprite_anim,
            # 之前这里漏了 dash/sprite_dx/run_dir：render_frame 收到了 dash，
            # 却没往下传，于是 _frame_sprite 里 `if dash > 0` 永远不成立 →
            # 运行中的三道速度线凭空消失（同时滑步位移也一起失效）。
            dash=dash, sprite_dx=self.sprite_dx, run_dir=self.run_dir)
        img = self._apply_fx(img, draw_state, col, self.phase)
        self._present(img)

    # ---- 状态轮询 ----
    def _server_alive(self):
        try:
            with urllib.request.urlopen(SERVER, timeout=1.5):
                return True
        except Exception:
            return False

    def _spawn_server(self):
        """桌宠服务不在时自动拉起（脱离本进程，重启桌宠不重复起）。

        安装版直接启动 server.exe；源码版仍用 python server.py。
        """
        if getattr(sys, "frozen", False):
            server_exe = os.path.join(PET_DIR, "server.exe")
            if os.path.exists(server_exe):
                try:
                    subprocess.Popen([server_exe, "--port", SERVER_PORT],
                                     **_hidden_kwargs({"cwd": PET_DIR,
                                                       "creationflags": 0x00000008,
                                                       "close_fds": True}))
                except Exception:
                    pass
                return
        server_py = os.path.join(PET_DIR, "server.py")
        if not os.path.exists(server_py):
            return
        for py in PY_CANDIDATES:
            if os.path.exists(py):
                try:
                    # DETACHED + 无窗口：不要再建控制台，否则启动时闪黑框
                    subprocess.Popen([py, server_py, "--port", SERVER_PORT],
                                     **_hidden_kwargs({"cwd": PET_DIR,
                                                       "creationflags": 0x00000008,
                                                       "close_fds": True}))
                except Exception:
                    pass
                return

    @staticmethod
    def _port_open(port, timeout=0.35):
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=timeout):
                return True
        except OSError:
            return False

    def _spawn_bridge(self):
        """兜底拉起 WorkBuddy 的 8798 桥接（hook 投递口）。

        桥不在了，WorkBuddy 的 hook 会全部连接失败，桌宠就"不实时"了——
        这个进程跟桌宠不一样，没有别的守护，所以由桌宠每 10 秒探一次端口，
        发现没人监听就拉起来（带 20 秒节流，避免反复起进程）。
        """
        now = time.time()
        if now < getattr(self, "_bridge_next_try", 0.0):
            return
        self._bridge_next_try = now + 20.0
        if getattr(sys, "frozen", False):
            bridge_exe = os.path.join(PET_DIR, "bridge.exe")
            if os.path.exists(bridge_exe):
                try:
                    subprocess.Popen([bridge_exe],
                                     **_hidden_kwargs({"cwd": PET_DIR,
                                                       "creationflags": 0x00000008,
                                                       "close_fds": True}))
                except Exception:
                    pass
                return
        bridge_py = os.path.join(PET_DIR, "http_bridge.py")
        if not os.path.exists(bridge_py):
            return
        for py in PY_CANDIDATES:
            if os.path.exists(py):
                try:
                    subprocess.Popen([py, bridge_py],
                                     **_hidden_kwargs({"cwd": PET_DIR,
                                                       "creationflags": 0x00000008,
                                                       "close_fds": True}))
                except Exception:
                    pass
                return

    def poll(self):
        def worker():
            spawn_attempted = False
            while True:
                try:
                    with urllib.request.urlopen(SERVER, timeout=2) as r:
                        d = json.loads(r.read().decode("utf-8"))
                    prov = d.get("providers", {}) or {}
                    self.last_event_at = float(d.get("last_event_at") or 0)
                    # 定时提醒：首轮只记录已存在 id，不回放旧消息；之后新消息入队
                    notes = d.get("notifications") or []
                    now_note = time.time()
                    if not self._notices_initialized:
                        self._seen_notice_ids = {
                            str(n.get("id") or "") for n in notes if n.get("id")
                        }
                        self._notices_initialized = True
                    else:
                        for n in reversed(notes):
                            nid = str(n.get("id") or (
                                str(n.get("title", "")) + str(n.get("body", ""))
                            ))
                            if nid in self._seen_notice_ids:
                                continue
                            self._seen_notice_ids.add(nid)
                            if len(self.notice_queue) >= 8:
                                break
                            self.notice_queue.append({
                                "id": nid,
                                "title": str(n.get("title") or "提醒"),
                                "source": str(n.get("source") or "AI"),
                                "body": str(n.get("body") or ""),
                                "url": str(n.get("url") or ""),
                                "shown_at": now_note,
                                "until": now_note + NOTICE_SHOW_SECONDS,
                            })
                        if len(self._seen_notice_ids) > 200:
                            self._seen_notice_ids = set(list(self._seen_notice_ids)[-100:])
                    # 收集所有活跃 AI（状态非 idle），供交替展示
                    # 按状态优先级降序排列：最重要（如待审批）的状态先展示
                    order = ("workbuddy", "custom", "octop", "codex", "dsh",
                             "antigravity", "claude", "cursor", "gemini")
                    items = [(k, v) for k, v in prov.items()
                             if v in STATE_COLOR and v != "idle"]
                    items.sort(key=lambda kv: (-PRIORITY_LOCAL.get(kv[1], 0),
                                               order.index(kv[0]) if kv[0] in order else 99))
                    self.active_list = items
                    spawn_attempted = False
                except Exception:
                    self.active_list = []
                    if not spawn_attempted:
                        spawn_attempted = True
                        self._spawn_server()   # 只试一次，成功后复位标志
                # WorkBuddy 的 hook 投递口(8798)没有别的守护，这里每 10 秒探一次：
                # 桥被误杀/没注册计划任务时静默拉起，避免"状态不实时"。
                if time.time() >= getattr(self, "_bridge_check_at", 0.0):
                    self._bridge_check_at = time.time() + 10.0
                    if not self._port_open(BRIDGE_PORT):
                        self._spawn_bridge()
                # Octop 定时任务执行结果：每 5 秒只读查一次 cron_runs，
                # 新完成的自动弹气泡（首次只记基线、不回放旧消息）。
                if time.time() >= getattr(self, "_cron_check_at", 0.0):
                    self._cron_check_at = time.time() + 5.0
                    try:
                        self._poll_cron_results()
                    except Exception:
                        pass
                time.sleep(1)
        threading.Thread(target=worker, daemon=True).start()

    def run(self):
        self.create_window()
        self.poll()
        msg = wintypes.MSG()
        while True:
            try:
                r = user32.GetMessageW(ctypes.byref(msg), None, 0, 0)
            except Exception:
                try:
                    _diag.write("GetMessage exception:\n" + traceback.format_exc() + "\n"); _diag.flush()
                except Exception:
                    pass
                break
            if r in (0, -1):
                try:
                    _stamp(f"message loop end r={r} (0=WM_QUIT 正常退出, -1=GetMessage出错)")
                except Exception:
                    pass
                break
            user32.TranslateMessage(ctypes.byref(msg))
            user32.DispatchMessageW(ctypes.byref(msg))


def _cfg_get(key, default=""):
    """读 octopet_desktop.cfg 里的一个字段，读不到就返回默认值。"""
    try:
        with open(CFG, "r", encoding="utf-8-sig") as f:
            return (json.load(f) or {}).get(key, default) or default
    except Exception:
        return default


def _cfg_set(key, value):
    """写回单个字段，保留文件里其它键（不能整份覆盖，否则会抹掉坐标和皮肤）。"""
    try:
        data = {}
        try:
            with open(CFG, "r", encoding="utf-8-sig") as f:
                data = json.load(f) or {}
        except Exception:
            data = {}
        data[key] = value
        with open(CFG, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False)
    except Exception:
        pass


_DRIVE_SKIP = {"windows", "$recycle.bin", "program files", "program files (x86)",
               "programdata", "system volume information", "users", "recovery",
               "perflogs", "msocache", "config.msi", "$windows.~bt", "$windows.~ws"}


def _scan_for_work_dir(limit=600):
    """在本地盘的「盘符\\一级\\二级」里找 work_switch.ps1。

    为什么需要扫：work_switch.ps1 是主人自己的脚本，位置随机器而定，
    各台电脑可能放在完全不同的盘和目录。写死某条路径换机就是废的，
    全盘递归又会把界面卡住，所以只扫两跳并限量、跳过系统目录；
    一旦找到就写进 cfg，之后启动直接命中，不再扫。
    """
    import string

    def find_in(d):
        return os.path.exists(os.path.join(d, "work_switch.ps1"))

    hits = 0
    # 先扫非系统盘（脚本基本不会在 C:），倒序让 D/E 在前
    for letter in reversed(string.ascii_uppercase):
        root = letter + ":\\"
        if not os.path.isdir(root):
            continue
        try:
            if ctypes.windll.kernel32.GetDriveTypeW(root) != 3:   # 3 = 本地固定盘
                continue
            lvl1 = [e.path for e in os.scandir(root) if e.is_dir()]
        except Exception:
            continue
        lvl1 = [d for d in lvl1 if os.path.basename(d).lower() not in _DRIVE_SKIP]
        for d1 in lvl1:
            if find_in(d1):
                return d1
            hits += 1
            if hits > limit:
                return ""
            try:
                lvl2 = [e.path for e in os.scandir(d1) if e.is_dir()]
            except Exception:
                continue
            for d2 in lvl2:
                if find_in(d2):
                    return d2
                hits += 1
                if hits > limit:
                    return ""
    return ""


# 工作目录解析结果缓存。必须连「没找到」一起缓存：
# 没有这个脚本的机器上，不缓存就会每次点菜单都重扫一遍盘，界面卡住。
_WORK_DIR_CACHE = {"settled": False, "dir": ""}


def _octop_today_tasks():
    """只读读取 Octop 定时任务里「计划触发日 = 今天」的启用任务。

    数据源 ~/.octop/octop.db 的 cron_jobs 表，schedule_spec 两种格式：
      cron:45 13 31 12 *               → 分 时 日 月 周（日/月是具体数字才是"某天"）
      date:2026-12-04T14:45:00+08:00   → 一次性任务的具体日期时间
    返回 [(HH:MM, 任务名), ...] 按时间升序；任何异常都静默返回空，绝不影响桌宠。
    """
    import datetime as _dt
    db = os.path.join(os.path.expanduser("~"), ".octop", "octop.db")
    if not os.path.isfile(db):
        return []
    now = _dt.datetime.now()
    out = []
    try:
        # 只读 URI 模式：不锁库、不写盘，Octop 主进程照常运行
        con = sqlite3.connect("file:" + db.replace("\\", "/") + "?mode=ro", uri=True,
                              timeout=1.5)
        rows = con.execute(
            "SELECT name, schedule_spec FROM cron_jobs WHERE enabled=1"
        ).fetchall()
        con.close()
    except Exception:
        return []

    for name, spec in rows:
        name = str(name or "").strip()
        spec = str(spec or "").strip()
        if not spec:
            continue
        try:
            mon = day = hh = mm = None
            if spec.startswith("date:"):
                # date:2026-12-04T14:45:00+08:00 —— 直接按固定位置切，避开时区
                raw = spec[5:]
                mon, day = int(raw[5:7]), int(raw[8:10])
                hh, mm = int(raw[11:13]), int(raw[14:16])
            elif spec.startswith("cron:"):
                fields = spec[5:].split()
                if len(fields) < 4:
                    continue
                mm_s, hh_s, day_s, mon_s = fields[:4]
                # 只认"具体某月某日"；含 * / , / 等表达式的是周期任务，不算"今天"
                if not (day_s.isdigit() and mon_s.isdigit()
                        and hh_s.isdigit() and mm_s.isdigit()):
                    continue
                mon, day = int(mon_s), int(day_s)
                hh, mm = int(hh_s), int(mm_s)
            else:
                continue
            if mon == now.month and day == now.day:
                out.append((f"{hh:02d}:{mm:02d}", name or "定时任务"))
        except Exception:
            continue
    out.sort(key=lambda x: x[0])
    return out


def _octop_cron_results(since_ts=None):
    """只读读取 Octop 定时任务最近成功执行的结果（cron_runs 表）。

    返回按时间升序的 [(run_id, 任务名, 结果正文), ...]；
    since_ts 用于只取最近一段时间的记录，避免补弹很久以前的旧消息。
    任何异常都静默返回空，绝不影响桌宠。
    """
    db = os.path.join(os.path.expanduser("~"), ".octop", "octop.db")
    if not os.path.isfile(db):
        return []
    try:
        # 只读 URI 模式：不锁库、不写盘，Octop 主进程照常运行
        con = sqlite3.connect("file:" + db.replace("\\", "/") + "?mode=ro",
                              uri=True, timeout=1.5)
        rows = con.execute(
            "SELECT r.run_id, r.started_at, r.summary, j.name "
            "FROM cron_runs r LEFT JOIN cron_jobs j ON r.cron_id = j.cron_id "
            "WHERE r.status='succeeded' ORDER BY r.id DESC LIMIT 20"
        ).fetchall()
        con.close()
    except Exception:
        return []
    out = []
    for run_id, started_at, summary, name in rows:
        run_id = str(run_id or "").strip()
        summary = " ".join(str(summary or "").split())
        if not run_id or not summary:
            continue
        try:
            if since_ts is not None and int(started_at or 0) < since_ts:
                continue
        except (TypeError, ValueError):
            continue
        out.append((run_id, str(name or "Octop 定时任务").strip(), summary))
    out.reverse()
    return out


def _stable_work_dir():
    """定位 work_switch.ps1 所在目录。

    查找顺序：环境变量 > 配置里记住的目录 > 桌宠目录本身 > 常见位置 > 浅层扫描。
    找到就写进 cfg，下次启动第一条就命中，不用再扫。
    都没有则返回空串，调用方按「未找到」处理（换台电脑不放这个脚本也不会崩）。
    """
    if _WORK_DIR_CACHE["settled"]:
        return _WORK_DIR_CACHE["dir"]

    cands = []
    env = os.environ.get("AI_PET_WORK_DIR", "").strip()
    if env:
        cands.append(env)
    remembered = str(_cfg_get("work_dir", "")).strip()
    if remembered:
        cands.append(remembered)
    # 把脚本放在桌宠目录旁边也能用（分发包里最省事的位置）
    cands.append(BASE)
    cands += [
        os.path.expandvars(r"%USERPROFILE%\WorkBuddy\Workbuddy"),
        os.path.join(os.path.expanduser("~"), "WorkBuddy", "Workbuddy"),
        os.path.join(os.path.expanduser("~"), "WorkBuddy"),
        os.path.join(os.path.expanduser("~"), "Workbuddy"),
    ]
    found = ""
    for d in cands:
        if d and os.path.exists(os.path.join(d, "work_switch.ps1")):
            found = d
            if d != remembered:
                _cfg_set("work_dir", d)
            break
    if not found:
        found = _scan_for_work_dir()
        if found:
            _cfg_set("work_dir", found)

    _WORK_DIR_CACHE["dir"] = found
    _WORK_DIR_CACHE["settled"] = True
    return found


def _find_powershell():
    """找 powershell.exe：优先系统目录，兜底 PATH。"""
    for p in (
        os.path.expandvars(r"%WINDIR%\System32\WindowsPowerShell\v1.0\powershell.exe"),
        os.path.expandvars(r"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe"),
    ):
        if os.path.exists(p):
            return p
    return ""


def _stable_python():
    """优先用系统 Python 注册自启（Octop 卸载/升级不影响）；无则退回当前解释器。"""
    exe = os.path.abspath(sys.executable)
    if "Octop" not in exe.replace("\\", "/"):
        return exe
    for cand in (os.path.expandvars(r"%LOCALAPPDATA%\Microsoft\WindowsApps\pyw.exe"),
                 r"C:\Python313\pythonw.exe", r"C:\Python312\pythonw.exe",
                 r"C:\Python311\pythonw.exe", r"C:\Python310\pythonw.exe"):
        if os.path.exists(cand):
            return cand
    return exe


def set_autostart(enable: bool):
    key = winreg.OpenKey(winreg.HKEY_CURRENT_USER,
                         r"Software\Microsoft\Windows\CurrentVersion\Run",
                         0, winreg.KEY_SET_VALUE)
    if enable:
        # 统一走协同启动器：6 秒延迟 + 存活检测，避免与计划任务同时拉起抢 mutex。
        # 注意不要在这里写回 octopet_desktop.pyw 自己，否则会覆盖启动器设置。
        launcher = os.path.join(DEPLOY_DIR, "autostart_pet.pyw")
        if os.path.exists(launcher) and not getattr(sys, "frozen", False):
            launch = f'"{_stable_python()}" "{launcher}"'
        elif getattr(sys, "frozen", False):
            launch = f'"{os.path.abspath(sys.executable)}"'
        else:
            launch = f'"{_stable_python()}" "{os.path.abspath(__file__)}"'
        winreg.SetValueEx(key, "OctopPetDesktop", 0, winreg.REG_SZ, launch)
    else:
        try:
            winreg.DeleteValue(key, "OctopPetDesktop")
        except FileNotFoundError:
            pass
    winreg.CloseKey(key)


if __name__ == "__main__":
    # 诊断：记录本次实例的启动与退出原因
    import atexit, faulthandler, time as _t, traceback
    _diag = open(os.path.join(os.path.dirname(os.path.abspath(__file__)),
                              "octopet_trace.log"), "a", encoding="utf-8")

    def _stamp(msg):
        # 带时间戳：之前日志没有时间，进程"静默消失"时完全对不上时间线
        _diag.write(f"{_t.strftime('%Y-%m-%d %H:%M:%S')} {msg}\n")
        _diag.flush()

    # 原生崩溃（访问违例、栈溢出等）不会走 atexit、也不会有 Python 堆栈，
    # 表现就是"进程凭空没了、日志一个字都没加"。faulthandler 能把崩溃现场写进来。
    try:
        faulthandler.enable(_diag)
    except Exception:
        pass

    def _diag_exit():
        try:
            _stamp(f"EXIT pid={os.getpid()}")
        except Exception:
            pass
    atexit.register(_diag_exit)
    _stamp(f"START pid={os.getpid()} argv={sys.argv}")
    # 单实例：--restart-wait 表示「重新加载配置」拉起的新实例，
    # 旧进程尚未退完时短暂等锁（最多 12 秒），避免新实例被误判为重复实例直接退出。
    _restart_wait = "--restart-wait" in sys.argv
    _mutex_deadline = _t.time() + 12.0 if _restart_wait else 0.0
    while True:
        _h = kernel32.CreateMutexW(None, False, MUTEX_NAME)
        if not _h:
            break
        if kernel32.GetLastError() != 183:        # 拿到锁，本实例有效
            break
        kernel32.CloseHandle(_h)
        if not _restart_wait or _t.time() >= _mutex_deadline:
            _diag.write("EXIT reason=mutex ALREADY_EXISTS (另一实例在跑)\n"); _diag.flush()
            sys.exit(0)
        _t.sleep(0.15)
    # 单实例互斥已由上面的 mutex 保证，不再扫描/强杀其它 python 进程。
    # 旧版这段"残留清理"会按命令行路径判断是否自己人，相对路径启动的实例
    # 因不含 DEPLOY_DIR 被误判为野进程强制终止 → 表现为桌宠"出来一下就闪退"。
    # 移除后可杜绝开机自启 / 一键启动 / 手动调试实例之间的互杀。
    try:
        set_autostart(True)
    except Exception:
        _diag.write("autostart failed:\n" + traceback.format_exc() + "\n"); _diag.flush()
    try:
        OctopPet().run()
    except BaseException:
        _diag.write("RUN CRASH:\n" + traceback.format_exc() + "\n"); _diag.flush()
        raise
