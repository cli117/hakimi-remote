# 哈基米远程（`hakimi-remote`）

用于在 **Android 手机 / 平板** 上远程控制目标 Mac 上运行中的 **`哈基米.app`** 的独立伴侣客户端与零依赖回环网关。

相比远程桌面（VNC / 向日葵等），本方案直接通过加密 SSH 隧道代理 `哈基米.app` 本机前端界面，具备原生触控滚动、输入法原生跟随、文件上传、简体中文汉化、Context Meter 与模型额度面板等体验，且**无需在目标 Mac 上 clone 本仓库或手工维护网关**。

---

## 连接模式 2 选 1（直连优先、中转按需）

| 模式 | 适用场景 | 是否需要中转机 | 目标 Mac 额外配置 |
| --- | --- | --- | --- |
| **模式 A：单跳直连（默认推荐）** | 手机与目标 Mac 在同一局域网、或通过 Tailscale / ZeroTier / WireGuard 等组网工具可直接 SSH 连通 | **不需要**（零中转） | 仅需开启 macOS「远程登录（SSH）」 |
| **模式 B：双跳中转 + 反向隧道（按需）** | 手机无法直接 SSH 目标 Mac（例如公司/办公内网开启终端隔离，或跨网无公网直连路由） | **按需选用**一台可 SSH 的中转机 / Jump Host（如云主机、内网开发机 / Devbox 等，**Devbox 并非必选**） | 开启「远程登录」并在目标 Mac 保持一条到中转机的反向 SSH 隧道 |

---

## 工作原理与架构

```text
模式 A（默认单跳直连）：
  Android 手机 / 平板 ══(Ed25519 SSH -L)══▶ 目标 Mac (127.0.0.1:18080 伴侣网关 ──▶ 哈基米.app)

模式 B（按需双跳中转）：
  Android 手机 / 平板 ══(Hop 1 SSH)══▶ 中转机 / Jump Host (127.0.0.1:2222 反向隧道)
                                               │ (Hop 2 SSH -L)
                                               ▼
                                       目标 Mac (127.0.0.1:18080 伴侣网关 ──▶ 哈基米.app)
```

### 核心特性

- **与 `antigravity-hakimi` 主仓零耦合**：网关运行时仅以**只读**方式从 `/Applications/哈基米.app/Contents/Resources/app.asar` 提取汉化词典、Context Meter、Markdown 单波浪线修复与额度采集模块，绝不改动任何 `.app` 包。
- **目标 Mac 零配置自动部署**：APK 编译时已内置 `gateway/gateway.js` 与其 SHA-256 哈希；手机连上目标 Mac 后若检测到网关未启动或版本过期，自动经 SSH 原子同步到 `~/.hakimi-remote/gateway.js` 并后台拉起。
- **安全边界清晰**：网关仅绑定 `127.0.0.1`（不向局域网/公网暴露端口），强制校验 loopback `Host` 头，通信全程走 Ed25519 加密 SSH 隧道，不修改提示词、不拦截模型外发请求。
- **应用内一键更新（GitHub Releases）**：APK 仅约 9 MB，直接整包更新无需差分；通过 GitHub Releases 公开静态地址（`releases/latest/download/latest.json` 及 `302 Location` 回退，零 `api.github.com` 限流）检测新版本，下载时做 SHA-256 校验后调起系统安装器无缝覆盖安装（保留已保存密钥与配置）。
- **移动端深度适配**：支持 Android 15 全面屏/状态栏/输入法避让、右侧可拖动「**哈**」悬浮球切换 **自适应 / 平板宽屏 (780px) / 桌面全景 (1180px)** 视图、前台服务保活、顶栏圆环防遮挡标题与向下展开的快捷键弹窗。

---

## 前置准备

### 1. 目标 Mac 侧
1. 已安装并正在运行 `/Applications/哈基米.app`。
2. 已安装 `Node.js >= 22.4.0`（支持 `/opt/homebrew/bin/node`、`/usr/local/bin/node` 或 `PATH` 中的 `node`）。
3. 已开启 macOS **系统设置 → 通用 → 共享 → 远程登录（SSH）**。
4. **仅模式 B 需要**：若手机无法直接 SSH 目标 Mac（例如内网终端隔离或跨网无直连路由），在目标 Mac 上保持一条指向任意中转机 / Jump Host（如云主机、内网开发机 / Devbox 等）的反向 SSH 隧道：
   ```bash
   # 在目标 Mac 上执行（将中转机 127.0.0.1:2222 映射回本机 SSH 22 端口）
   ssh -fNTR 127.0.0.1:2222:127.0.0.1:22 \
     -o ServerAliveInterval=30 -o ServerAliveCountMax=3 -o ExitOnForwardFailure=yes \
     <JUMP_USER>@<JUMP_HOST>
   ```
   > **免日常 `kinit` 提示**：如果中转机（如部分内网开发机 / Devbox）默认仅允许 Kerberos 认证而关闭了公钥登录，可在中转机的 `/etc/ssh/sshd_config` 中开启 `PubkeyAuthentication yes` 并重载 `sshd`，配置 Ed25519 公钥后即可彻底免去每日 `kinit`。

### 2. Android 设备侧
- Android 8.0（API 26）及以上，推荐 Android 13–15。
- 已接入能够访问目标 Mac（模式 A）或中转机（模式 B）的网络环境（局域网 Wi-Fi、Tailscale / ZeroTier 或内网 VPN）。

---

## 快速开始

### 第一步：编译并安装 APK

本地构建环境需要 **JDK 17** 与 **Android SDK（API 35）**（或者直接从 GitHub Releases 下载已发布的 APK）。

```bash
# 1. 运行网关单元测试（可选，确认环境正常）
npm test

# 2. 配置 Android SDK 路径（首次构建需要）
echo "sdk.dir=$HOME/Library/Android/sdk" > android/local.properties

# 3. 编译 Debug APK（自动内嵌 gateway/gateway.js 及 SHA-256）
cd android
JAVA_HOME=/path/to/jdk17 ./gradlew testDebugUnitTest assembleDebug --no-daemon

# 4. 通过 USB adb 安装到手机（或手动拷贝 APK 到手机安装）
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

编译产物位于：`android/app/build/outputs/apk/debug/app-debug.apk`。

### 第二步：在手机上生成专属 Ed25519 公钥并授权

1. 在手机上打开「**哈基米远程**」。
2. 点击「**生成专属密钥**」——App 会在本机生成一对专属 Ed25519 密钥（私钥仅保存在 App 私有存储中），并自动把 `ssh-ed25519 ... hakimi-android` 公钥复制到剪贴板。
   > 也可以点「**导入私钥**」导入已有的 OpenSSH 私钥（支持带 Passphrase）。
3. 将这行公钥追加到**目标 Mac**（若使用模式 B，同时追加到**中转机 / Jump Host**）的 `~/.ssh/authorized_keys`：
   ```bash
   mkdir -p ~/.ssh && chmod 700 ~/.ssh
   echo 'ssh-ed25519 AAAA... hakimi-android' >> ~/.ssh/authorized_keys
   chmod 600 ~/.ssh/authorized_keys
   ```

### 第三步：导入连接配置并启动

在 App 中点击「**粘贴 JSON 导入**」（或直接填写表单），按你的网络模式二选一：

#### 模式 A：单跳直连目标 Mac（默认推荐，局域网 / Tailscale / ZeroTier 等，无需中转机）

```json
{"useJumpHost":false,"targetHost":"<MAC_IP_OR_HOSTNAME>","targetPort":22,"targetUser":"<MAC_USER>","remoteGatewayPort":18080,"autoStartGateway":true}
```

#### 模式 B：双跳中转 + 反向隧道（仅在无法直接 SSH 目标 Mac 时启用）

```json
{"useJumpHost":true,"jumpHost":"<JUMP_HOST>","jumpPort":22,"jumpUser":"<JUMP_USER>","targetHost":"127.0.0.1","targetPort":2222,"targetUser":"<MAC_USER>","remoteGatewayPort":18080,"autoStartGateway":true}
```

导入后点击「**连接并打开 哈基米**」：
- 首次连接时，App 会自动把内置网关上传到目标 Mac 的 `~/.hakimi-remote/gateway.js` 并后台启动，随后自动进入完整中文 `哈基米.app` 工作区。
- 后续如果升级了新版 APK，重连时会自动比对 `gatewayHash` 并完成目标 Mac 网关的无缝热升级。

---

## 日常使用技巧

- **右侧「哈」悬浮球**：可按住沿屏幕右边缘上下拖动；轻点可打开快捷菜单：
  - **切换视图**：在「自适应视图 / 平板宽屏 (780px) / 桌面全景 (1180px)」间循环切换（平板或想看多栏桌面视图时非常好用）。
  - **隐藏顶部状态栏**：默认开启沉浸式隐藏顶部系统状态栏（顶部边缘下拉可临时查看时间与电量），可在此一键开关。
  - **刷新页面**：重新加载当前工作区。
  - **检查应用更新**：随时检查最新 GitHub Release。
  - **返回配置页（保持后台隧道）**：切回首页查看连接日志，不中断后台 SSH 隧道。
  - **断开 SSH 隧道并退出**：彻底关闭后台前台服务与 SSH 连接。
- **顶部双圆环**：
  - 紫色同心圆环：模型额度卡片（点击可在顶栏下方展开查看 5h / 周额度、切换 Effort 档位与快捷键）。
  - 上下文占比环：点击打开 Context Meter 面板查看当前会话上下文用量与 Token 历史。
- **上传图片 / 文件**：聊天输入框点 `+` 可直接调用 Android 系统文件选择器上传图片或文件到目标 Mac 会话中。
- **后台保活与无缝返回**：连接建立后会显示一条常驻通知「哈基米远程 SSH 隧道」；侧滑返回或切后台后再点桌面图标 / 通知栏会直接回到原工作区（不重载页面），冷启动时若已保存配置会自动重连直达工作区。如需长时间切后台不掉线，建议在系统设置中将本 App 的电池策略设为「无限制」。

---

## 扩展工具：T3 Code 独立 SSH 隧道（可选）

如果你同时在电脑上使用 [T3 Code](https://github.com/pingdotgg/t3code)，但所处办公/企业网络限制了 `cloudflared`（T3 Connect 无法连通），且电脑之间或手机到电脑存在内网隔离，可以直接用「哈基米远程」最底部 **「更多工具 → T3 Code 快捷隧道」** 替代 `cloudflared`（入口收在最底部，不干扰不用 T3 Code 的用户）。

### 核心特点
- **零 Termux 依赖、独立启停**：直接复用「哈基米远程」已保存的 Ed25519 私钥与 SSH 配置，走独立前台服务（独立通知栏，点 **「断开」** 即彻底退出释放连接，无全局 wake-lock），不影响「哈基米」的远程 SSH 模式或本机模式。
- **一键桌面快捷方式**：在管理弹窗点 **「固定到桌面」**（或长按应用图标拖出 **「启动 T3」**），日常点图标即自动建隧道并拉起 T3 Code App；不需要时直接移出桌面图标即可。
- **多设备、多电脑并发互不干扰**：手机、平板、甚至另一台电脑都可以同时通过同一台中转机连接多台目标电脑，端口完全隔离。

### 网络拓扑（中转机 + 反向隧道方案）

当手机/平板无法直连目标电脑，但能通过公司内网 / VPN 访问一台 SSH 中转机（如内网开发机 / Devbox / 云主机 `<JUMP_HOST>`）时，推荐使用以下拓扑：

```text
  电脑 A（例如主力机 / 家里 Mac）                中转机 / Devbox (<JUMP_HOST>)               Android 手机 / 平板（及电脑 A）
  127.0.0.1:3773 ◀═══(launchd 反向隧道 -R)═══▶ 127.0.0.1:13773 ◀═══┐
                                                                    ├──(单条 SSH -L)═══▶ 哈基米远程 T3 隧道
  电脑 B（例如办公机 / 公司 Mac）                                     │                    ├── 127.0.0.1:3773 (连电脑 A)
  127.0.0.1:3773 ◀═══(launchd 反向隧道 -R)═══▶ 127.0.0.1:13774 ◀═══┘                    └── 127.0.0.1:3774 (连电脑 B)
                                                                                          ↓
                                                                                    T3 Code App 直接配对 127.0.0.1:3773 / :3774
```

- **为什么有 `3773`、`3774` 和 `13773`、`13774`？**
  - 每台目标电脑上的 T3 Code 服务端都默认只监听自己的 `127.0.0.1:3773`。
  - 为了避免多台电脑挂到同一台中转机时端口撞车，在中转机侧分别占用不同回环端口（如电脑 A 用 `13773`，电脑 B 用 `13774`）。
  - 手机/平板本地也用不同回环端口区分目标电脑（`3773 -> 13773` 连电脑 A，`3774 -> 13774` 连电脑 B）；如果只有一台电脑直连（无需中转机），直接用默认 `3773:3773` 即可。

---

### 场景 1：单台电脑直连（默认 `3773:3773`）

适合手机与目标电脑在同一局域网或可通过 Tailscale / ZeroTier 直接 SSH 连通的场景：

1. 目标电脑启动 T3 Code（桌面端或 `t3 service install`），确认监听 `127.0.0.1:3773`。
2. 在「哈基米远程」底部点 **「更多工具 → T3 Code 快捷隧道」**，保持默认规则 `3773:3773`（SSH 主机留空将自动复用已保存的跳板机或目标主机，也可在「端口与主机配置」单独指定）。
3. 点击 **「启动 T3」**，自动跳转进入 T3 Code App 后，手动添加服务器 `http://127.0.0.1:3773` 并输入目标电脑运行 `t3 pair` 得到的配对码即可。

---

### 场景 2：企业内网 / 多台电脑经中转机（Devbox / Jump Host）完整配置

适合 **禁用 `cloudflared`、电脑间存在终端隔离、需通过中转机管理 1 台或多台电脑** 的完整方案：

#### 第 1 步：确认中转机免密 SSH（免每日 `kinit`）
1. 若中转机（如部分内网开发机 / Devbox）默认关闭公钥登录，在中转机 `/etc/ssh/sshd_config` 开启 `PubkeyAuthentication yes` 并重载 `sshd`。
2. 将以下公钥全部写入中转机的 `~/.ssh/authorized_keys`（权限 `600`，`~/.ssh` 权限 `700`）：
   - 每台目标电脑的 SSH 公钥（用于电脑向中转机自动维护反向隧道）；
   - 手机/平板「哈基米远程」生成的 `hakimi-android` 公钥（用于手机连中转机）。

#### 第 2 步：配置目标电脑上的 T3 Code 服务端
- **桌面端与后台服务二选一（避免互斥报错）**：
  - 长期放工位无人值守的电脑，建议安装后台服务：`t3 service install`（开机自启、锁屏不断）；
  - 需要日常在本机用 T3 桌面客户端的电脑，保持桌面端常驻即可；
  - **注意**：同一台电脑不能在同一个默认 `T3CODE_HOME` 下同时运行桌面端和 `t3 service`，否则会弹出 `This T3 home is unavailable`。如需从后台服务切回桌面端，执行 `t3 service uninstall` 后再打开桌面端。
- **本地网络代理（若模型/Provider 需走本机代理）**：
  - 若目标电脑需要经本机代理（如 `http://127.0.0.1:<PROXY_PORT>`）访问模型 API，请确保 T3 进程拿到 `HTTP_PROXY`、`HTTPS_PROXY`、`ALL_PROXY` 与 `NO_PROXY=127.0.0.1,localhost` 环境变量；使用 `t3 service`（`launchd` 托管）时，由于 `launchd` 不读取 `~/.zshrc`，需在其 LaunchAgent plist 的 `EnvironmentVariables` 中显式补充代理变量后重启服务，否则可能出现 `User location is not supported for the API use` 或请求超时。
- **Provider CLI 版本**：如 T3 设置中提示某个 Agent CLI（如 Codex）为 `Unsupported` 或版本过旧，统一安装最新版本并确保其路径在 `PATH` 最前，随后重启 T3 服务。

#### 第 3 步：在每台目标电脑配置常驻反向隧道（推荐 macOS `launchd` 自动重连）

单次调试可先手工运行确认连通：

```bash
# 电脑 A（映射到中转机 127.0.0.1:13773）
ssh -N -o BatchMode=yes -o ExitOnForwardFailure=yes \
  -o ServerAliveInterval=30 -o ServerAliveCountMax=3 \
  -R 127.0.0.1:13773:127.0.0.1:3773 <JUMP_USER>@<JUMP_HOST>

# 电脑 B（映射到中转机 127.0.0.1:13774；若仅 1 台电脑经中转机可忽略本条）
ssh -N -o BatchMode=yes -o ExitOnForwardFailure=yes \
  -o ServerAliveInterval=30 -o ServerAliveCountMax=3 \
  -R 127.0.0.1:13774:127.0.0.1:3773 <JUMP_USER>@<JUMP_HOST>
```

日常长期使用建议写成 macOS `launchd` 服务（休眠唤醒或网络波动后自动拉起，避免手动重连）。以电脑 A（端口 `13773`）为例，保存为 `~/Library/LaunchAgents/com.user.t3-reverse-tunnel.plist`（电脑 B 将 `13773` 改为 `13774`）：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key>
  <string>com.user.t3-reverse-tunnel</string>
  <key>ProgramArguments</key>
  <array>
    <string>/usr/bin/ssh</string>
    <string>-N</string>
    <string>-i</string>
    <string>/Users/<MAC_USER>/.ssh/<SSH_KEY_FILE></string>
    <string>-o</string><string>BatchMode=yes</string>
    <string>-o</string><string>ExitOnForwardFailure=yes</string>
    <string>-o</string><string>ServerAliveInterval=30</string>
    <string>-o</string><string>ServerAliveCountMax=3</string>
    <string>-R</string><string>127.0.0.1:13773:127.0.0.1:3773</string>
    <string><JUMP_USER>@<JUMP_HOST></string>
  </array>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><true/>
  <key>ThrottleInterval</key><integer>5</integer>
  <key>StandardOutPath</key><string>/tmp/t3-reverse-tunnel.log</string>
  <key>StandardErrorPath</key><string>/tmp/t3-reverse-tunnel.log</string>
</dict>
</plist>
```

加载并检查隧道状态：

```bash
launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/com.user.t3-reverse-tunnel.plist

# 登录中转机确认端口已监听（应看到 127.0.0.1:13773 / :13774 LISTEN）
ssh <JUMP_USER>@<JUMP_HOST> "ss -ltn | grep -E '13773|13774'"
```

#### 第 4 步：在手机 / 平板「哈基米远程」配置转发规则
1. 打开「哈基米远程」，滚到最底部点击 **「更多工具 → T3 Code 快捷隧道 → 端口与主机配置」**。
2. 填写端口规则后保存（保存后持久化在设备本地，升级 APK 不丢失）：
   - 仅连 1 台经中转机的电脑：`3773:13773`
   - 同时连 2 台电脑（A + B）：`3773:13773,3774:13774`
   - **SSH 主机 / 端口 / 用户**：如果已在首页配过中转机（`jumpHost`），**直接留空自动复用**；否则单独填写 `<JUMP_HOST>` / `22` / `<JUMP_USER>`。
   - **前置内网 VPN（自动识别 / 可选指定）**：App 会自动通过 Android 系统发现本机已安装的非代理类 VPN 应用（如企业内网 VPN / Tailscale / WireGuard 等）。打开「哈基米远程」主界面、远程 SSH 模式和 T3 隧道均**不会**自动抢占 FlClash；若点击「启动 T3」时内网主机暂不可达且 FlClash 正在运行，会自动静默关闭 FlClash 并复探（如在公司内网 Wi-Fi 下可直接连通）；若仍需内网 VPN，会自动进入等待态，**直接右上下滑系统控制中心点内网 VPN 快捷开关**（或点弹窗「打开内网 VPN」）即可在连通后自动建好 T3 隧道并拉起 T3 Code。
3. 也可以直接在首页点击 **「粘贴 JSON 导入」** 一次性写入 T3 配置（同样可把 `t3SshHost`/`t3SshUser` 省略以复用 `jumpHost`）：
   ```json
   {"t3Forwards":"3773:13773,3774:13774","t3SshHost":"<JUMP_HOST>","t3SshPort":22,"t3SshUser":"<JUMP_USER>"}
   ```
4. 建议点弹窗中的 **「固定到桌面」** 添加「启动 T3」图标，之后无需打开「哈基米远程」首页即可一键建隧道并跳转 T3 Code App。

#### 第 5 步：在 T3 Code App 中配对各台电脑
1. 先点 **「启动 T3」** 确认通知栏显示隧道已连接。
2. 分别在电脑 A、电脑 B 的终端执行 `t3 pair` 获取配对码。
3. 在手机 / 平板 T3 Code App 中选择手动添加服务器（**不要填 `trycloudflare.com` 或局域网 IP**）：
   - 电脑 A 地址：`http://127.0.0.1:3773` + 电脑 A 配对码
   - 电脑 B 地址：`http://127.0.0.1:3774` + 电脑 B 配对码
4. 配对只需做一次；之后只要在能访问 `<JUMP_HOST>` 的网络（公司内网或已连公司 VPN）下，点「启动 T3」即可自动重连两台电脑。用完后下拉系统通知栏点击 **「断开」** 即可彻底退出后台隧道服务。

#### 第 6 步（可选）：从电脑 A 桌面端直接远程管理电脑 B
如果你想在电脑 A（例如家里 Mac）的 T3 桌面端里同时切换管理电脑 B（例如公司 Mac），只需在电脑 A 上再挂一条到中转机的正向转发（同样可用 `launchd` 保活）：

```bash
ssh -fNT -o BatchMode=yes -o ExitOnForwardFailure=yes \
  -o ServerAliveInterval=30 -o ServerAliveCountMax=3 \
  -L 127.0.0.1:3774:127.0.0.1:13774 <JUMP_USER>@<JUMP_HOST>
```

随后在电脑 A 的 T3 桌面端添加远端服务器 `http://127.0.0.1:3774` 并输入电脑 B 的 `t3 pair` 配对码，即可与手机/平板共享同一套中转链路。

#### 让 AI Agent 自动帮你配好（快捷提示词）
如果你平时使用 AI 编程助手（Antigravity / Codex / Claude Code），可以直接把本仓库 README 的这一节交给它，并告诉它你的中转机地址与要对接的电脑数量，例如：

> 请阅读 `hakimi-remote` 的 `README.md` 中「扩展工具：T3 Code 独立 SSH 隧道」章节，帮我把当前电脑的 T3 Code（端口 3773）通过 `launchd` 反向隧道常驻挂载到我的中转机 `<JUMP_HOST>` 的 `13773` 端口（另一台电脑挂 `13774`），验证监听正常后，生成一段可直接粘贴到「哈基米远程」App 导入的 JSON 配置。

#### T3 隧道排查速查

| 现象 | 排查方式 |
| --- | --- |
| 日志提示 `本地端口 127.0.0.1:3773 已被占用` | 检查是否还有旧的 Termux 或其他 SSH 隧道进程占用了 `3773`，关闭旧进程（如 Termux 通知栏点 `Exit`）或更换本地端口。 |
| 隧道显示已连接，但 T3 App 一直重连 / `Connection refused` | 登录中转机执行 `ss -ltn \| grep 1377` 确认目标电脑的反向隧道仍在线，并在目标电脑确认 T3 服务端正在监听 `127.0.0.1:3773`。 |
| 目标电脑弹窗 `This T3 home is unavailable` | 同一台电脑不能同时对默认目录运行 `t3 service` 与桌面端；若改用桌面端请先执行 `t3 service uninstall`。 |
| T3 调用模型报 `User location is not supported` 或网络超时 | 检查目标电脑 T3 进程是否继承了本地代理环境变量（`HTTP_PROXY` / `HTTPS_PROXY` / `ALL_PROXY` / `NO_PROXY=127.0.0.1,localhost`），`launchd` 服务需写入 plist。 |
| 点击「启动 T3」提示内网不可达 / 与代理 VPN 互斥 | Android 同一时刻仅允许一个 VPN 激活；若开着 FlClash，App 会自动静默关闭 FlClash 并进入等待态，此时直接右上下滑控制中心点内网 VPN 开关（或点弹窗的「打开 \<内网 VPN\>」），连上后后台会自动建好 T3 隧道并拉起 T3 Code（也可在「端口与主机配置」里手动指定前置内网 VPN 应用）。 |
| 手机切后台后隧道断开 / 用完想彻底释放 | 长连建议在系统设置将「哈基米远程」电池策略设为「无限制」；用完后在通知栏点「断开」即可彻底退出前台服务。 |

---

## 应用内更新与发布新版本

### 手机端更新
- **自动提示**：打开「哈基米远程」首页时后台静默检查最新 GitHub Release，发现新版本会在顶部展示更新提示条。
- **手动检查**：点击首页右上角「**检查更新**」（或工作区右侧「**哈**」悬浮球 →「检查应用更新」），确认后即带进度条下载、自动校验 SHA-256 并调起系统安装器覆盖安装（**密钥与连接配置全部保留**）。
- **切换更新源仓库**：长按首页右上角「**检查更新**」（或在导入 JSON 中添加 `"updateRepo": "owner/repo"`）即可修改对应的 GitHub 仓库。
- **首次安装权限**：首次在 App 内安装新版本时，系统会引导开启一次「允许来自此来源的应用」，授权返回后自动继续安装。

### 仓库发版（GitHub Actions 自动构建）
仓库已内置 [.github/workflows/release.yml](./.github/workflows/release.yml) 与 [scripts/build-release-manifest.js](./scripts/build-release-manifest.js)：

1. **配置固定签名证书（推荐，确保后续覆盖安装不报签名冲突）**：
   ```bash
   # 仅首次执行：生成一把本地 Release Keystore（切勿提交到 git！）
   keytool -genkeypair -v -keystore hakimi-release.jks \
     -alias hakimi -keyalg RSA -keysize 2048 -validity 10000
   base64 -i hakimi-release.jks | pbcopy
   ```
   在 GitHub 仓库 **Settings → Secrets and variables → Actions** 中新增 4 个 Secret：
   - `HAKIMI_KEYSTORE_BASE64`（上一步复制的 base64）
   - `HAKIMI_KEYSTORE_PASSWORD`
   - `HAKIMI_KEY_ALIAS`（例如 `hakimi`）
   - `HAKIMI_KEY_PASSWORD`
2. **打 Tag 自动发版**：
   ```bash
   git tag v1.0.0
   git push origin v1.0.0
   ```
   Actions 会自动跑通网关与 Android 单测、编译签名 APK、生成含 SHA-256 的 `latest.json` 并发布到 GitHub Releases；用户打开手机 App 即可收到更新提示并一键更新。

---

## 常见问题排查

| 现象 | 排查方式 |
| --- | --- |
| 提示 `Auth fail` / 公钥鉴权失败 | 确认已将 App 生成的 `hakimi-android` 公钥写入**目标 Mac**（以及模式 B 中的**中转机**）的 `~/.ssh/authorized_keys`，且权限为 `600`（`~/.ssh` 为 `700`）；中转机若禁用了公钥登录需开启 `PubkeyAuthentication yes`。 |
| 直连超时 / `Connection reset` | 确认手机与目标 Mac 在同一网络（或已开启 Tailscale / ZeroTier / VPN）且目标 Mac 已开启「远程登录」；若所在网络存在终端隔离，请改用**模式 B（中转机 + 反向隧道）**。 |
| 模式 B 第 1 跳连接超时 | 确认手机可访问 `<JUMP_HOST>` 及端口（如已连接对应 VPN / 公网可达）。 |
| 模式 B 第 2 跳 `Connection refused` | 确认目标 Mac 到中转机的反向隧道（`127.0.0.1:2222 -> 127.0.0.1:22`）仍在线，且目标 Mac 已开启「远程登录」。 |
| 提示「未检测到运行中的 哈基米.app」 | 目标 Mac 上尚未启动 `/Applications/哈基米.app`，打开桌面端后在手机端刷新即可自动挂载。 |
| 提示网关无响应 | 登录目标 Mac 查看网关日志：`cat /tmp/hakimi-remote-gateway.log`，并确认已安装 `Node.js >= 22.4.0`。 |

---

## 开发与测试

```bash
# 运行独立伴侣网关测试
npm test

# 手工在目标 Mac 上前台调试网关
node gateway/gateway.js --port 18080

# 运行 Android 单元测试并构建 Debug APK
cd android && JAVA_HOME=/path/to/jdk17 ./gradlew testDebugUnitTest assembleDebug --no-daemon
```

贡献代码或使用 AI Agent 协助迭代前，请先阅读 [AGENTS.md](./AGENTS.md)。
