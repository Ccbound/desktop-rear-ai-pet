@echo off
title AI 状态萌宠 · 一键部署 (Windows)
cd /d "%~dp0"
echo ============================================================
echo   AI 状态萌宠 · 一键部署
echo ============================================================
echo.

powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0deploy_windows.ps1"
if errorlevel 1 (
  echo.
  echo [部署失败] 请检查上方错误信息。
)

echo.
pause
