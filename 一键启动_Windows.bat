@echo off
setlocal
cd /d "%~dp0"
title AI 状态萌宠 · 一键启动

echo ============================================================
echo    AI 状态萌宠 · 一键启动
echo ============================================================
echo.

rem ---------- 1. 找 Python ----------
set "PY="
where py >nul 2>nul && set "PY=py -3"
if not defined PY (
  where python >nul 2>nul && set "PY=python"
)
if not defined PY (
  where python3 >nul 2>nul && set "PY=python3"
)
if not defined PY (
  echo [X] 未检测到 Python 3。
  echo.
  echo     请先双击「一键部署_Windows.bat」，它会自动装好 Python 和依赖；
  echo     也可以自己装 https://www.python.org/downloads/ 并勾选 Add Python to PATH。
  echo.
  pause
  exit /b 1
)

rem ---------- 2. 找 pythonw.exe（桌宠必须无控制台，否则一关黑框就退出） ----------
set "PYDIR="
for /f "delims=" %%i in ('%PY% -c "import sys,os;print(os.path.dirname(sys.executable))"') do set "PYDIR=%%i"
set "PYW=%PY%"
if exist "%PYDIR%\pythonw.exe" set "PYW=%PYDIR%\pythonw.exe"

echo    Python : %PY%
echo    桌宠   : %PYW%
echo.

rem ---------- 3. 服务端 8765 ----------
call :probe 8765
if errorlevel 1 (
  echo [1/3] 启动服务端 ...
  start "" "%PYW%" "%~dp0server.py" --port 8765
  call :wait_port 8765
) else (
  echo [1/3] 服务端已在运行
)

rem ---------- 4. 桌宠（自带单实例互斥，重复启动会自动退出） ----------
echo [2/3] 启动桌面宠物 ...
start "" "%PYW%" "%~dp0octopet_desktop.pyw"

rem ---------- 5. 状态桥接 8798（接 AI 软件钩子用，可选） ----------
call :probe 8798
if errorlevel 1 (
  echo [3/3] 启动状态桥接 ...
  start "" "%PYW%" "%~dp0http_bridge.py"
) else (
  echo [3/3] 状态桥接已在运行
)

echo.
echo 正在打开控制台 ...
timeout /t 2 >nul
start "" "http://127.0.0.1:8765/?preview=1"

echo.
echo ============================================================
echo   已启动。控制台地址：http://127.0.0.1:8765/?preview=1
echo   手机连同一个 Wi-Fi，扫控制台里的二维码即可连接。
echo   停止全部服务：双击「一键停止_Windows.bat」
echo ============================================================
timeout /t 4 >nul
exit /b 0

:probe
rem 端口在监听返回 0，否则返回 1
netstat -ano | findstr /R /C:"LISTENING" | findstr /C:":%1" >nul 2>nul
if errorlevel 1 (exit /b 1) else (exit /b 0)

:wait_port
for /l %%n in (1,1,15) do (
  call :probe %1
  if not errorlevel 1 exit /b 0
  timeout /t 1 >nul
)
echo        [!] 端口 %1 十五秒内未就绪，可能是杀毒软件拦截，请查看 DEPLOY.md。
exit /b 1
