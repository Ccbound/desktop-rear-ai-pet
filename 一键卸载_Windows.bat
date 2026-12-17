@echo off
title AI 状态萌宠 · 一键卸载 (Windows)
cd /d "%~dp0"
echo ============================================================
echo   AI 状态萌宠 · 一键卸载
echo   仅停止并移除开机自启/防火墙规则，不删除项目文件。
echo ============================================================
echo.

echo [1/2] 停止并删除计划任务...
for %%T in (MiRearPetServer MiRearPetDesktop MiRearPetBridge) do (
  schtasks /Delete /TN "%%T" /F >nul 2>&1
  echo      已移除 %%T
)

echo [2/2] 删除防火墙规则...
netsh advfirewall firewall delete rule name="AI Pet 8765" >nul 2>&1
echo      已删除（若存在）

echo.
echo [可选] 是否同时卸载各 AI 软件里的桌宠钩子？
echo   如需卸载，请在控制台 http://127.0.0.1:8765/?preview=1
echo   （服务停止前）或重新部署后，用 Agent 列表的「已接入·卸载」按钮逐个处理。
echo.
echo 完成。项目文件已保留，重新双击「一键部署_Windows.bat」即可恢复。
echo.
pause
