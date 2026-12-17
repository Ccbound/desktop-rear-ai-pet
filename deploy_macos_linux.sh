#!/usr/bin/env bash
# AI 状态萌宠 - macOS / Linux 一键部署
# 用法: bash deploy_macos_linux.sh   （幂等，可重复运行）
set -e
DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$DIR"

echo "============================================================"
echo "  AI 状态萌宠 · 一键部署 (macOS / Linux)"
echo "============================================================"

# ---------- 1. Python ----------
echo; echo ">>> 1/4 定位 Python 3"
PY=""
for c in python3 python; do
  if command -v "$c" >/dev/null 2>&1 && "$c" -c 'import sys;sys.exit(0 if sys.version_info[0]==3 else 1)' 2>/dev/null; then
    PY="$c"; break
  fi
done
if [ -z "$PY" ]; then
  echo "[错误] 未找到 Python 3。请先安装 Python 3 后重试。"; exit 1
fi
echo "    Python: $($PY --version 2>&1)"

# ---------- 2. Pillow ----------
echo; echo ">>> 2/4 检查依赖 Pillow（仅桌面悬浮窗需要）"
if ! $PY -c 'import PIL' >/dev/null 2>&1; then
  echo "    正在安装 Pillow ..."
  if ! $PY -m pip install --user --disable-pip-version-check Pillow; then
    echo "    [警告] Pillow 安装失败：桌面悬浮窗不可用，网页看板正常。"
  else
    echo "    Pillow 已安装"
  fi
else
  echo "    Pillow 已存在"
fi

# ---------- 3. 生成自启配置 ----------
echo; echo ">>> 3/4 配置开机自启"
UNAME=$(uname -s)
if [ "$UNAME" = "Darwin" ]; then
  # macOS: launchd
  LABEL="com.aipet.hub"
  PLIST="$HOME/Library/LaunchAgents/$LABEL.plist"
  mkdir -p "$HOME/Library/LaunchAgents"
  launchctl unload "$PLIST" >/dev/null 2>&1 || true
  cat > "$PLIST" <<PLISTEOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>Label</key><string>$LABEL</string>
  <key>ProgramArguments</key><array>
    <string>$PY</string><string>$DIR/server.py</string><string>--port</string><string>8765</string>
  </array>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><true/>
  <key>StandardOutPath</key><string>$DIR/server_out.log</string>
  <key>StandardErrorPath</key><string>$DIR/server_err.log</string>
</dict></plist>
PLISTEOF
  launchctl load "$PLIST" >/dev/null 2>&1 || true
  echo "    [OK] launchd 已配置: $PLIST"

  # 桌面悬浮窗（macOS 用独立 agent）
  LABEL2="com.aipet.desktop"
  PLIST2="$HOME/Library/LaunchAgents/$LABEL2.plist"
  launchctl unload "$PLIST2" >/dev/null 2>&1 || true
  cat > "$PLIST2" <<PLISTEOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>Label</key><string>$LABEL2</string>
  <key>ProgramArguments</key><array><string>$PY</string><string>$DIR/octopet_desktop.pyw</string></array>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><true/>
</dict></plist>
PLISTEOF
  launchctl load "$PLIST2" >/dev/null 2>&1 || true
  echo "    [OK] 桌面悬浮窗已配置"

  # 桥接（WorkBuddy HTTP hook 依赖）
  LABEL3="com.aipet.bridge"
  PLIST3="$HOME/Library/LaunchAgents/$LABEL3.plist"
  launchctl unload "$PLIST3" >/dev/null 2>&1 || true
  cat > "$PLIST3" <<PLISTEOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>Label</key><string>$LABEL3</string>
  <key>ProgramArguments</key><array><string>$PY</string><string>$DIR/http_bridge.py</string></array>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><true/>
</dict></plist>
PLISTEOF
  launchctl load "$PLIST3" >/dev/null 2>&1 || true
  echo "    [OK] HTTP 桥接已配置"

elif [ "$UNAME" = "Linux" ]; then
  # Linux: systemd user（若不可用则降级为手动启动）
  if command -v systemctl >/dev/null 2>&1; then
    UNIT="$HOME/.config/systemd/user/ai-pet.service"
    mkdir -p "$HOME/.config/systemd/user"
    cat > "$UNIT" <<UNITEOF
[Unit]
Description=AI Status Pet Hub
[Service]
WorkingDirectory=$DIR
ExecStart=$PY $DIR/server.py --port 8765
Restart=always
[Install]
WantedBy=default.target
UNITEOF
    systemctl --user daemon-reload >/dev/null 2>&1 || true
    systemctl --user enable --now ai-pet.service >/dev/null 2>&1 || true
    echo "    [OK] systemd user 已配置: $UNIT"
    echo "    [提示] 桌面悬浮窗/桥接可在控制台需要时手动启动："
    echo "           nohup $PY $DIR/octopet_desktop.pyw >/dev/null 2>&1 &"
    echo "           nohup $PY $DIR/http_bridge.py >/dev/null 2>&1 &"
  else
    echo "    [跳过] 未找到 systemd，请手动启动："
    echo "           nohup $PY $DIR/server.py --port 8765 >/dev/null 2>&1 &"
  fi
else
  echo "    [跳过] 未知系统 $UNAME，请手动启动 server.py"
fi

# ---------- 4. 启动并验证 ----------
echo; echo ">>> 4/4 启动并验证"
if [ "$UNAME" != "Darwin" ]; then
  # macOS launchd 已拉起；其他平台兜底启动 server
  if ! curl -s --max-time 2 http://127.0.0.1:8765/api/status >/dev/null 2>&1; then
    nohup $PY "$DIR/server.py" --port 8765 >/dev/null 2>&1 &
    sleep 2
  fi
fi
if curl -s --max-time 3 http://127.0.0.1:8765/api/status >/dev/null 2>&1; then
  echo "    [OK] 服务在线"
else
  echo "    [警告] 服务端未响应，请手动运行: $PY $DIR/server.py --port 8765"
fi

echo
echo "============================================================"
echo "  部署完成！"
echo "  本机控制台: http://127.0.0.1:8765/?preview=1"
echo "  下一步："
echo "   1. 打开控制台，Agent 列表点「一键接入」你的 AI 软件"
echo "   2. 完全退出并重启该 AI 软件生效"
echo "   3. 手机连同一 Wi-Fi，扫控制台二维码装 App"
echo "============================================================"
