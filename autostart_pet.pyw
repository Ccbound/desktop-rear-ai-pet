# -*- coding: utf-8 -*-
"""登录自启启动器：与计划任务 MiRearPetDesktop 协同，避免抢 mutex 导致双失败。

逻辑：登录时先等 6 秒让计划任务先启动；检测桌宠进程是否已存活（通过
octopet_trace.log 的最新 START 或 python 进程命令行），若已跑则直接退出；
未跑则用 pythonw 无控制台拉起桌宠，并确保 8765 服务端在线。

用 pythonw 运行，全程无黑框。注册表 Run 项指向本脚本。
"""
import os
import sys
import time
import subprocess

HERE = os.path.dirname(os.path.abspath(__file__))
PYW = sys.executable  # 用启动器自身的 pythonw（无控制台）
SCRIPT = os.path.join(HERE, "octopet_desktop.pyw")
SERVER = os.path.join(HERE, "server.py")
TRACE = os.path.join(HERE, "octopet_trace.log")
PORT = 8765

# DETACHED_PROCESS | CREATE_NEW_PROCESS_GROUP | CREATE_NO_WINDOW
# 关键：必须 DETACHED，否则启动器从对话会话里跑时，桌宠会挂在会话进程组下，
# 工具调用/会话一结束就被连带回收（表现：桌宠"出来一下又没了"）。
HIDDEN = 0x00000008 | 0x00000200 | 0x08000000


def _pet_alive():
    """检测桌宠是否已在运行：优先查 trace 最新 START 对应的进程是否存活。"""
    try:
        out = subprocess.check_output(
            ["tasklist", "/FO", "CSV"],
            creationflags=0x08000000,  # 仅隐藏窗口，tasklist 需要保留输出管道
        ).decode("gbk", errors="replace")
        pids = set()
        for line in out.splitlines():
            parts = line.strip().strip('"').split('","')
            if len(parts) >= 2 and parts[0].lower() in ("python.exe", "pythonw.exe"):
                try:
                    pids.add(int(parts[1]))
                except ValueError:
                    pass
        # 读 trace 最后一条 START 的 pid
        if os.path.exists(TRACE):
            with open(TRACE, encoding="utf-8", errors="replace") as f:
                tail = f.read()[-4000:]
            import re
            starts = re.findall(r"START pid=(\d+)", tail)
            if starts:
                return int(starts[-1]) in pids
        return False
    except Exception:
        return False


def _port_open():
    import socket
    try:
        with socket.create_connection(("127.0.0.1", PORT), timeout=1):
            return True
    except OSError:
        return False


def main():
    time.sleep(6)  # 让计划任务先跑，避免同时抢 mutex
    if _pet_alive():
        return 0

    # 服务端没起就先起服务端
    if not _port_open() and os.path.exists(SERVER):
        subprocess.Popen(
            [PYW, SERVER, "--port", str(PORT)],
            cwd=HERE, creationflags=HIDDEN,
            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )
        time.sleep(2)

    subprocess.Popen(
        [PYW, SCRIPT],
        cwd=HERE, creationflags=HIDDEN,
        stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    return 0


if __name__ == "__main__":
    main()
