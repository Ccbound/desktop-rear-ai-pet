@echo off
cd /d "%~dp0"
title AI 状态萌宠 · 一键停止

echo ============================================================
echo    AI 状态萌宠 · 一键停止
echo ============================================================
echo.

echo 正在停止服务端 / 桌面宠物 / 状态桥接 ...
powershell -NoProfile -ExecutionPolicy Bypass -Command ^
 "$n=0; Get-CimInstance Win32_Process | Where-Object { $_.Name -match '^python(w)?\.exe$' -and $_.CommandLine -match 'server\.py|octopet_desktop\.pyw|http_bridge\.py' } | ForEach-Object { try { Stop-Process -Id $_.ProcessId -Force -ErrorAction Stop; $n++ } catch {} }; Write-Host ('      已停止 ' + $n + ' 个进程')"

echo.
echo 说明：这只是停掉当前运行中的进程，没有删除开机自启。
echo       想让它们开机不再启动，请双击「一键卸载_Windows.bat」。
echo.
pause
