# AI 状态萌宠 · 一键部署指南

> 把项目整个文件夹拷到任意电脑，双击一个脚本即可运行。电脑端**零第三方依赖（除 Pillow，脚本自动装）**，服务端口 `8765`、桥接端口 `8798`。

---

## 一、包里有什么

| 文件 | 作用 |
|---|---|
| `server.py` | 主服务（8765），看板 + 状态聚合 + 手机连接 |
| `http_bridge.py` | WorkBuddy HTTP 桥接（8798），把 hook 转成桌宠状态 |
| `octopet_desktop.pyw` | Windows 桌面悬浮窗（需 Pillow） |
| `hook_manager.py` | Agent 一键接入/卸载后端 |
| `plugins/mi-rear-pet-sync/` | Octop 原生插件模板（一键导入用） |
| `web/` | 网页看板（PWA，手机扫码用） |
| `一键部署_Windows.bat` / `deploy_windows.ps1` | **Windows 一键部署入口**（装环境 + 注册开机自启） |
| `一键启动_Windows.bat` | **一键启动**：拉起服务端 + 桌宠 + 桥接并打开控制台，不依赖部署 |
| `一键停止_Windows.bat` | 一键停止三个进程（不删自启） |
| `一键卸载_Windows.bat` | Windows 一键卸载（停自启 + 删防火墙规则） |
| `deploy_macos_linux.sh` | macOS / Linux 部署 |
| `启动背屏桌宠_Windows.bat` / `.command` | 旧名字，Windows 版现在等同「一键启动」 |

---

## 二、Windows 一键部署（3 步）

### 前置：无需任何手动安装
部署脚本会**自动检测并安装全部环境**（Python 3.9+、Pillow）。目标电脑只要能上网即可；已装 Python 的电脑会直接复用。

### 部署（全自动，7 步引导）
1. 把整个项目文件夹拷到目标电脑任意位置（**路径不要有中文/空格更保险**）。
2. 双击 **`一键部署_Windows.bat`**。
3. 脚本自动完成 7 步，每步都有 `[OK]` / `[!]` 提示：
   1. **检测系统环境**（系统版本、架构、权限）
   2. **检测 Python 3.9+**：缺失时先试 `winget` 静默安装，失败则下载官方安装包静默安装（约 1 分钟）
   3. **检测 Pillow**：缺失自动 `pip install`
   4. **清理旧计划任务**（幂等，重复运行不会残留）
   5. **注册 3 个计划任务**（`MiRearPetServer` / `MiRearPetDesktop` / `MiRearPetBridge`），**登录自启 + 崩溃自动重启 3 次**
   6. **防火墙放行 8765**（非管理员会跳过，不影响本机访问）
   7. **启动服务并验证**：轮询最多 10 秒，确认服务端在线后输出完整汇总

看到 `部署完成！` 和 `[OK] 服务在线` 即成功。

> **幂等**：重复运行会先清理旧任务再重建，不会重复注册。

### 验证
浏览器打开：<http://127.0.0.1:8765/?preview=1>

局域网其他设备：`http://<这台电脑的IP>:8765/?preview=1`

---

## 三、接入 AI 软件

打开控制台，在 **Agent 列表**找到你用的工具点 **「一键接入」**，然后**完全退出并重启该 AI 软件**生效：

| AI | 方式 | 备注 |
|---|---|---|
| **WorkBuddy** | 自动写入 HTTP hook（→8798 桥接） | 无需额外操作 |
| **Octop** | 点「一键导入」插件 → 重启 Octop | 原生插件，非 hook |
| Codex / Claude / Cursor / DSH / Antigravity | 一键接入 hook | Codex 需在设置→Hooks 信任 `AI Status Pet status` |

> 接入后状态会实时显示在看板和桌面悬浮窗，格式如 **`WorkBuddy 运行中`**、**`Octop 已完成`**。

---

## 四、手机连接（可选）

1. 手机与电脑连**同一 Wi-Fi**（手机关 VPN）。
2. 用**小米自带浏览器**或 **Via 浏览器**扫控制台二维码，安装 `MiRearPet.apk`。
3. 打开 App 自动搜电脑；小米妙享背屏用户可按 App 内指引用 Shizuku 投到背屏。
4. 普通安卓/iPad 可直接用网页版全屏。

⚠️ 手机扫不到电脑时：右键管理员运行一次 `Windows放行防火墙8765端口.bat`。

---

## 五、卸载

双击 **`一键卸载_Windows.bat`**：移除 3 个计划任务和防火墙规则，**保留项目文件**。
再双击部署脚本即可恢复。各 AI 软件里的钩子需用控制台 Agent 列表的「已接入 · 卸载」单独移除。

---

## 六、常见问题

| 现象 | 原因 / 解决 |
|---|---|
| 部署脚本一闪而过 | 用管理员权限运行，或在 cmd 里手动执行看报错 |
| 自动安装 Python 失败 | 检查网络；或手动装 <https://www.python.org/downloads/>（勾选 Add to PATH）后重跑 |
| 悬浮窗没出现但看板正常 | Pillow 没装上：`python -m pip install --user Pillow` |
| 手机扫不到电脑 | 防火墙没放行；管理员运行部署脚本或放行 8765 |
| `https://` 打不开 | 服务是纯 HTTP，地址必须用 `http://` 开头 |
| 状态一直“运行中” | 某 AI 会话异常残留；重启对应 AI 软件或服务端 |
| Codex 不触发 | 需在 Codex 设置 → Hooks 信任 `AI Status Pet status` |

---

## 七、端口与自启

- **8765**：主服务（看板、API、手机连接）
- **8798**：HTTP 桥接（仅 WorkBuddy 用）
- 两个端口都可通过环境变量改：`MI_REAR_PET_PORT` / `MI_REAR_BRIDGE_PORT`

Windows 自启用**计划任务**（登录触发），macOS 用 **launchd**，Linux 用 **systemd user**。
