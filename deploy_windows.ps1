# AI 状态萌宠 - Windows 全自动引导部署（PowerShell 核心逻辑）
# 由 一键部署_Windows.bat 调用；幂等，可重复运行。
# 目标：逐步检测 -> 自动安装缺失环境 -> 配置 -> 启动 -> 验证到可用状态。

$ErrorActionPreference = 'Continue'
$Dir = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $Dir

$TOTAL = 7
function Step([int]$n, [string]$msg) { Write-Host "`n[$n/$TOTAL] $msg" -ForegroundColor Cyan }
function OK([string]$m)   { Write-Host "    [OK] $m" -ForegroundColor Green }
function WARN([string]$m) { Write-Host "    [!]  $m" -ForegroundColor Yellow }
function INFO([string]$m) { Write-Host "    $m" }
function FAIL([string]$m) { Write-Host "    [X]  $m" -ForegroundColor Red }
function Die([string]$m)  { Write-Host "`n[部署中止] $m" -ForegroundColor Red; exit 1 }

# ---------- 探测 Python（返回 @{Path;Ver;Score} 或 $null） ----------
function Find-Python {
    $cands = @()
    # 用户级安装（winget / 官方 installer / 新版官方 bin 目录）
    foreach ($root in @((Join-Path $env:LOCALAPPDATA 'Programs\Python'),
                        (Join-Path $env:LOCALAPPDATA 'Python'))) {
        if (Test-Path $root) {
            # 新版官方安装：python.exe / pythonw.exe 直接在 Python\bin 下
            foreach ($n in @('pythonw.exe', 'python.exe')) {
                $p = Join-Path (Join-Path $root 'bin') $n
                if (Test-Path $p) { $cands += $p }
            }
            Get-ChildItem $root -Directory -ErrorAction SilentlyContinue | ForEach-Object {
                foreach ($n in @('pythonw.exe', 'python.exe')) {
                    $p = Join-Path $_.FullName $n
                    if (Test-Path $p) { $cands += $p }
                    # pythoncore-* 目录下还有 bin 子目录
                    $pb = Join-Path $_.FullName 'bin'
                    if (Test-Path $pb) {
                        $pbExe = Join-Path $pb $n
                        if (Test-Path $pbExe) { $cands += $pbExe }
                    }
                }
            }
        }
    }
    # 系统级安装
    foreach ($pf in @($env:ProgramFiles, [Environment]::GetEnvironmentVariable('ProgramFiles(x86)'))) {
        if ($pf -and (Test-Path $pf)) {
            Get-ChildItem $pf -Directory -Filter 'Python3*' -ErrorAction SilentlyContinue | ForEach-Object {
                foreach ($n in @('pythonw.exe', 'python.exe')) {
                    $p = Join-Path $_.FullName $n
                    if (Test-Path $p) { $cands += $p }
                }
            }
        }
    }
    # PATH
    $c = Get-Command pythonw -ErrorAction SilentlyContinue
    if ($c) { $cands += $c.Source }
    # py 启动器
    $pyc = Get-Command py -ErrorAction SilentlyContinue
    if ($pyc) {
        $exe = & $pyc.Source -3 -c 'import sys;print(sys.executable)' 2>$null
        if ($exe) {
            $p = $exe -replace 'python\.exe$', 'pythonw.exe'
            if (-not (Test-Path $p)) { $p = $exe }
            if (Test-Path $p) { $cands += $p }
        }
    }
    # 选版本最高且 >= 3.9 的（跳过 Microsoft Store 占位符 exe）
    # 同版本优先 pythonw.exe（无控制台窗口，桌宠不弹黑框）
    $best = $null
    foreach ($p in ($cands | Select-Object -Unique)) {
        if ($p -match '\\WindowsApps\\') { continue }
        try {
            # pythonw.exe 无 stdout，-c 读不到版本；改用同目录 python.exe 探测，Path 仍保留 pythonw
            $probe = $p
            if ($p -match 'pythonw\.exe$') {
                $probeExe = $p -replace 'pythonw\.exe$', 'python.exe'
                if (Test-Path $probeExe) { $probe = $probeExe }
            }
            $v = & $probe -c "import sys; print(str(sys.version_info[0]) + '.' + str(sys.version_info[1]))" 2>$null
            if ($v -match '^(\d+)\.(\d+)$') {
                $maj = [int]$Matches[1]; $min = [int]$Matches[2]
                if ($maj -gt 3 -or ($maj -eq 3 -and $min -ge 9)) {
                    $score = $maj * 100 + $min
                    if ($p -match 'pythonw\.exe$') { $score += 0.5 }
                    if (-not $best -or $score -gt $best.Score) {
                        $best = @{ Path = $p; Ver = $v; Score = $score }
                    }
                }
            }
        } catch {}
    }
    return $best
}

# ---------- 1. 系统环境 ----------
Step 1 '检测系统环境'
$os = Get-CimInstance Win32_OperatingSystem -ErrorAction SilentlyContinue
if ($os) { INFO ("系统: " + $os.Caption + " " + [string]$os.Version).Trim() }
INFO ("架构: " + $env:PROCESSOR_ARCHITECTURE)
$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
INFO ("权限: " + $(if ($isAdmin) { '管理员' } else { '普通用户（防火墙规则将跳过，不影响本机使用）' }))

# ---------- 2. Python（自动安装） ----------
Step 2 '检测 Python 3.9+（缺失则自动安装）'
$pyInfo = Find-Python
if ($pyInfo) {
    OK ("Python " + $pyInfo.Ver + " 已存在: " + $pyInfo.Path)
} else {
    WARN '未检测到 Python 3.9+，开始自动安装...'
    $installed = $false

    # 方案 A：winget
    if (Get-Command winget -ErrorAction SilentlyContinue) {
        INFO '尝试 winget 静默安装 Python 3.13 ...'
        try {
            & winget install --id Python.Python.3.13 --exact --silent --accept-package-agreements --accept-source-agreements 2>&1 | Out-Null
            $pyInfo = Find-Python
            if ($pyInfo) { OK ("winget 安装成功: Python " + $pyInfo.Ver); $installed = $true }
            else { WARN 'winget 安装完成但未探测到，继续尝试下载安装包' }
        } catch { WARN ('winget 安装失败，继续尝试下载安装包: ' + $_.Exception.Message) }
    } else {
        WARN 'winget 不可用，尝试下载官方安装包'
    }

    # 方案 B：官方安装包静默安装
    if (-not $installed) {
        $ver = '3.13.1'
        $exe = "python-$ver-amd64.exe"
        $url = "https://www.python.org/ftp/python/$ver/$exe"
        $tmp = Join-Path $env:TEMP $exe
        try {
            INFO "下载 Python $ver 官方安装包 ..."
            [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
            Invoke-WebRequest -Uri $url -OutFile $tmp -UseBasicParsing -TimeoutSec 300
            OK ('下载完成: ' + [math]::Round((Get-Item $tmp).Length / 1MB, 1) + ' MB')
            INFO '静默安装中（约 1 分钟，请勿关闭窗口）...'
            $args = @('/quiet', 'InstallAllUsers=0', 'PrependPath=1', 'Include_pip=1', 'Include_launcher=1', 'AssociateFiles=0', 'Shortcuts=0')
            $proc = Start-Process -FilePath $tmp -ArgumentList $args -Wait -PassThru
            Remove-Item $tmp -Force -ErrorAction SilentlyContinue
            $pyInfo = Find-Python
            if ($pyInfo) { OK ("安装包安装成功: Python " + $pyInfo.Ver); $installed = $true }
            else { WARN '安装完成但未探测到 Python' }
        } catch {
            WARN ('下载/安装失败: ' + $_.Exception.Message)
        }
    }

    if (-not $pyInfo) {
        Die "无法自动安装 Python。请检查网络，或手动安装 https://www.python.org/downloads/ （勾选 Add Python to PATH）后重新运行本脚本。"
    }
}

$pyw = $pyInfo.Path
# 兜底：任务执行器必须是 pythonw.exe（无控制台窗口），否则每次启动弹 cmd 黑框、
# 关掉黑框=杀进程=桌宠退出。同目录找不到 pythonw 时尝试 pythoncore 子目录。
if ($pyw -match 'python\.exe$') {
    $cand = $pyw -replace 'python\.exe$', 'pythonw.exe'
    if (Test-Path $cand) {
        $pyw = $cand
    } else {
        # 官方新版安装把解释器放在 pythoncore-<版本>-<位数>\ 下，版本号各机不同，
        # 这里不能写死目录名，按通配找最新的一个。
        $root = Split-Path -Parent (Split-Path -Parent $pyw)
        $corePyw = Get-ChildItem $root -Directory -Filter 'pythoncore-*' -ErrorAction SilentlyContinue |
                   Sort-Object Name -Descending |
                   ForEach-Object { Join-Path $_.FullName 'pythonw.exe' } |
                   Where-Object { Test-Path $_ } |
                   Select-Object -First 1
        if ($corePyw) { $pyw = $corePyw }
    }
}
$py = $pyw -replace 'pythonw\.exe$', 'python.exe'
if (-not (Test-Path $py)) { $py = $pyw }
INFO ("pythonw (任务执行器，无黑框): " + $pyw)

# ---------- 3. Pillow（自动安装） ----------
Step 3 '检测依赖 Pillow（桌面悬浮窗需要，缺失自动安装）'
$pilOk = $false
try { & $py -c 'import PIL' 2>$null; $pilOk = ($LASTEXITCODE -eq 0) } catch {}
if ($pilOk) {
    OK 'Pillow 已存在'
} else {
    INFO '正在安装 Pillow ...'
    & $py -m pip install --user --disable-pip-version-check --quiet Pillow 2>&1 | Out-Null
    try { & $py -c 'import PIL' 2>$null; $pilOk = ($LASTEXITCODE -eq 0) } catch {}
    if ($pilOk) { OK 'Pillow 安装成功' }
    else { WARN 'Pillow 安装失败：桌面悬浮窗不可用，但网页看板正常' }
}

# ---------- 4. 清理旧任务 ----------
Step 4 '清理旧计划任务（幂等，避免重复注册）'
foreach ($n in @('MiRearPetServer', 'MiRearPetDesktop', 'MiRearPetBridge')) {
    Unregister-ScheduledTask -TaskName $n -Confirm:$false -ErrorAction SilentlyContinue
}
OK '旧任务已清理'

# ---------- 5. 注册计划任务 ----------
Step 5 '注册三个计划任务（登录自启 + 失败重启 3 次）'
$principal = New-ScheduledTaskPrincipal -UserId $env:USERNAME -LogonType Interactive -RunLevel Limited
$settings  = New-ScheduledTaskSettingsSet -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1) `
    -ExecutionTimeLimit (New-TimeSpan -Seconds 0) -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries
$trigger = New-ScheduledTaskTrigger -AtLogOn -User $env:USERNAME
$defs = @(
    @{ N = 'MiRearPetServer';  A = ('"' + (Join-Path $Dir 'server.py') + '" --port 8765') },
    @{ N = 'MiRearPetDesktop'; A = ('"' + (Join-Path $Dir 'octopet_desktop.pyw') + '"') },
    @{ N = 'MiRearPetBridge';  A = ('"' + (Join-Path $Dir 'http_bridge.py') + '"') }
)
foreach ($d in $defs) {
    try {
        $act = New-ScheduledTaskAction -Execute $pyw -Argument $d.A -WorkingDirectory $Dir
        Register-ScheduledTask -TaskName $d.N -Action $act -Trigger $trigger `
            -Principal $principal -Settings $settings -Force -ErrorAction Stop | Out-Null
        OK $d.N
    } catch {
        FAIL ($d.N + ' 注册失败: ' + $_.Exception.Message)
    }
}

# ---------- 6. 防火墙 ----------
Step 6 '放行防火墙 8765（手机连接需要，失败不影响本机）'
try {
    $existing = Get-NetFirewallRule -DisplayName 'AI Pet 8765' -ErrorAction SilentlyContinue
    if (-not $existing) {
        New-NetFirewallRule -DisplayName 'AI Pet 8765' -Direction Inbound -Action Allow `
            -Protocol TCP -LocalPort 8765 -ErrorAction Stop | Out-Null
        OK '防火墙规则已添加'
    } else { OK '规则已存在' }
} catch {
    WARN '非管理员运行，跳过防火墙；手机连不上时请右键管理员重跑本脚本。'
}

# ---------- 7. 启动并验证 ----------
Step 7 '启动服务并验证可用性'
foreach ($d in $defs) { Start-ScheduledTask -TaskName $d.N -ErrorAction SilentlyContinue }
$started = $false
for ($i = 1; $i -le 10; $i++) {
    Start-Sleep -Seconds 1
    try {
        $resp = Invoke-RestMethod -Uri 'http://127.0.0.1:8765/api/status' -TimeoutSec 3 -ErrorAction Stop
        $started = $true
        OK ("服务端在线（等待 " + $i + " 秒），combined=" + $resp.combined)
        break
    } catch {}
}
if (-not $started) {
    WARN '服务端 10 秒内未响应，请检查杀毒软件是否拦截，或查看 DEPLOY.md 常见问题。'
}

# 汇总
Write-Host "`n============================================================"
if ($started) { Write-Host "  部署完成！环境已就绪。" -ForegroundColor Green }
else { Write-Host "  部署已完成，但服务端待确认。" -ForegroundColor Yellow }
Write-Host ""
Write-Host ("  Python : " + $pyInfo.Ver + " (" + $pyInfo.Path + ")")
Write-Host ("  Pillow : " + $(if ($pilOk) { 'OK' } else { '未安装' }))
Write-Host ("  服务   : " + $(if ($started) { '在线' } else { '待确认' }))
Write-Host ""
Write-Host "  本机控制台: http://127.0.0.1:8765/?preview=1"
Write-Host "  局域网访问: http://<本机IP>:8765/?preview=1"
Write-Host ""
Write-Host "  下一步："
Write-Host "   1. 打开控制台，Agent 列表点「一键接入」你的 AI 软件"
Write-Host "   2. 完全退出并重启该 AI 软件生效"
Write-Host "   3. 手机连同一 Wi-Fi，用小米/Via 浏览器扫二维码装 App"
Write-Host "  服务已设为开机自启。卸载请双击「一键卸载_Windows.bat」"
Write-Host "============================================================"
