# AGENTS.md — `hakimi-remote` (`哈基米远程`)

面向在本仓库工作的 AI Agent 与开发者的工程约束、架构说明与调试指南。

---

## 1. 项目定位与架构原则

- **定位**：独立于 `antigravity-hakimi` 主仓的移动端远程伴侣项目，用于在 Android 手机 / 平板上通过加密 SSH 隧道（支持直连或双跳 `ProxyJump`）直连目标 Mac 上运行中的 `哈基米.app`。
- **与主仓零耦合**：本仓库不依赖 `antigravity-hakimi` 源码目录。目标 Mac 上的网关脚本在运行时以**严格只读**方式，直接从 `/Applications/哈基米.app/Contents/Resources/app.asar` 提取汉化词典、Context Meter、Markdown 单波浪线修复与额度采集模块。
- **单源维护与桌面端零配置**：
  - `gateway/gateway.js` 是伴侣网关的唯一源文件。
  - Android Gradle 构建任务 `syncGatewayAssets` 会在编译时自动将 `gateway/gateway.js` 及其 SHA-256 哈希写入 APK 的 `assets/gateway.js` 与 `assets/gateway.sha256`。
  - 客户端 `SshTunnelService.kt` 连上目标 Mac 后，对比远端 `/__hakimi__/health` 返回的 `gatewayHash` 与 APK 内置哈希；若网关未运行或版本不一致，自动经 SSH stdin 原子写入 `~/.hakimi-remote/gateway.js` 并重启后台网关进程，目标 Mac 无需 clone 本仓库或手工部署。

---

## 2. 硬性安全与工程红线（不可违背）

1. **严禁修改任何 macOS `.app` 应用包，严禁触碰官方原版应用**
   - 任何时候都**不得**写入、修补、替换、停止或重签名 `/Applications/Antigravity.app`、`/Applications/Antigravity.app.orig` 或 `/Applications/哈基米.app`。
   - `gateway/gateway.js` 中的 `assertNotOfficialAntigravityPath()` 连**只读访问**官方原版 `Antigravity.app` / `.orig`（含符号链接目标）都严格拒绝；只允许以只读描述符（`fs.openSync(..., 'r')`）读取 `/Applications/哈基米.app/Contents/Resources/app.asar`。
   - 若 Agent 运行在 `哈基米.app` 会话内，**禁止**杀掉或重启 `哈基米.app` 或其 `language_server` 进程。
2. **严格回环绑定与凭证零泄露**
   - 伴侣网关必须仅绑定 `127.0.0.1`（绝不监听 `0.0.0.0` 或局域网网卡），并通过 `isLoopbackHostHeader()` 拒绝所有非 loopback `Host` 请求（HTTP `403`）与 WebSocket Upgrade。
   - `/__hakimi__/health`、应用日志及配置文件严禁输出或泄露 `csrfToken`、OAuth Token 或 SSH 私钥原文。
3. **零提示词修改与零外发请求拦截**
   - 严禁修改任何系统提示词、子代理提示词或工具定义，严禁挂接 `fetch` / `WebSocket` / `XMLHttpRequest` 拦截或改写发往远端模型的请求载荷。
   - `patchMeterRendererForCompanion()` 的纯内存兼容修补必须严格限定于本地浏览器 UI（仅在 `globalThis.__HAKIMI_COMPANION__ === true && location.protocol === 'http:'` 且 `location.hostname === '127.0.0.1'` 时放行 Context Meter，以及窄屏移动端弹窗定位修正）。
4. **网关保持单文件、零外部 npm 依赖**
   - `gateway/gateway.js` 必须只依赖 Node.js 内置模块（`fs`、`os`、`path`、`http`、`net`、`crypto`、`child_process`），不得引入第三方 npm 包，确保单文件同步到目标 Mac 后可直接由 `node >= 22.4.0` 运行。
5. **SSH 同步与进程清理边界**
   - `SshTunnelService.kt` 写入 `~/.hakimi-remote/gateway.js` 必须使用同目录临时文件 + `chmod 600` + `mv -f` 原子替换。
   - 重启旧网关仅允许精确匹配 `\.hakimi-remote/gateway\.js`（及历史遗留 `scripts/companion-gateway\.js`），绝不允许模糊 `pkill node` 或触碰 `哈基米.app` / `language_server`。
6. **仓库脱敏红线**
   - 禁止在代码、文档、测试或默认配置中写入任何真实内网 IP、员工账号、主机名或密钥内容；示例统一使用 `<MAC_IP_OR_HOSTNAME>`、`<JUMP_HOST>`、`<JUMP_USER>`、`<MAC_USER>` 等占位符。

---

## 3. 仓库结构与核心模块

```text
hakimi-remote/
├── AGENTS.md                        # 本工程指南
├── README.md                        # 用户配置与使用文档
├── package.json                     # Node 测试与网关本地运行脚本
├── scripts/
│   └── build-release-manifest.js    # 生成 GitHub Release latest.json（含 SHA-256）
├── .github/workflows/
│   └── release.yml                  # 打 v* tag 自动测试、签名构建 APK 并发布 Release
├── gateway/
│   ├── gateway.js                   # 独立单文件只读回环伴侣网关（唯一源文件）
│   └── gateway.test.js              # 基于 node:test 的网关单元测试
└── android/
    ├── gradlew / gradle/            # Gradle 8.9 Wrapper
    ├── settings.gradle.kts
    ├── build.gradle.kts             # AGP 8.7.3 + Kotlin 2.0.21
    └── app/
        ├── build.gradle.kts         # 含 syncGatewayAssets 自动打包网关与 SHA-256
        └── src/
            ├── main/
            │   ├── AndroidManifest.xml
            │   ├── res/xml/network_security_config.xml  # 仅允许 127.0.0.1/localhost 明文
            │   ├── res/xml/shortcuts.xml                # 长按应用图标与桌面固定的轻量「启动 T3」快捷方式
            │   ├── res/layout/activity_main.xml         # 配置、密钥管理与底部「更多工具」扩展入口
            │   ├── res/layout/activity_web_workspace.xml # 全屏 WebView + 可拖动「哈」悬浮球
            │   └── java/com/hakimi/remote/
            │       ├── ConfigStore.kt                   # SharedPreferences 配置、JSON 导入与更新源仓库
            │       ├── KeyGenUtil.kt                    # BouncyCastle Ed25519 密钥生成与 JSch 算法覆盖
            │       ├── AppUpdater.kt                    # 零 api.github.com 限流的 GitHub Releases 检测、SHA-256 校验与安装
            │       ├── SshTunnelService.kt              # 前台保活服务、双跳 SSH、网关自动同步与探活
            │       ├── VpnHelper.kt                     # 通用私网/内网主机识别与 Android VpnService 动态发现
            │       ├── T3TunnelService.kt               # 可选的独立 T3 Code SSH 端口转发前台服务（不依赖 Termux，含内网探活与 VPN 联动）
            │       ├── T3LauncherActivity.kt            # 轻量透明快捷启动器与桌面固定快捷方式封装
            │       ├── MainActivity.kt                  # 主配置界面、更新横幅与状态日志
            │       └── WebWorkspaceActivity.kt          # WebView 容器、缩放视口预设、文件选择与 Insets 适配
            └── test/java/com/hakimi/remote/
                ├── KeyGenUtilTest.kt                    # Ed25519 密钥生成、重载与 JSch 签名单元测试
                ├── AppUpdaterTest.kt                    # 更新源校验、版本号比较、重定向与 manifest 解析单测
                └── T3TunnelConfigTest.kt                # T3 端口转发规则解析、SSH 入口回退与错误分类单测
```

---

## 4. 常用开发、测试与调试命令

```bash
# 1. 运行伴侣网关单元测试（零依赖，Node >= 22.4.0）
npm test

# 2. 本机调试运行网关（默认监听 127.0.0.1:18080）
npm run gateway
# 指定端口或 ASAR 路径：node gateway/gateway.js --port 18080 --asar /Applications/哈基米.app/Contents/Resources/app.asar

# 3. 运行 Android 单元测试并编译 Debug APK（需 JDK 17 与 Android SDK 35）
cd android
JAVA_HOME=/path/to/jdk17 ./gradlew testDebugUnitTest assembleDebug --no-daemon

# 4. 校验 APK 内置网关与源文件 SHA-256 一致性
shasum -a 256 gateway/gateway.js
unzip -p android/app/build/outputs/apk/debug/app-debug.apk assets/gateway.sha256

# 5. 覆盖安装到已连接的 Android 设备（保留已保存密钥与连接配置）
adb install -r android/app/build/outputs/apk/debug/app-debug.apk

# 6. 实机 UI 抓屏与 WebView DevTools 调试（Debug 包已开启 WebView 远程调试）
adb exec-out screencap -p > /tmp/hakimi-phone.png
adb shell cat /proc/net/unix | grep webview_devtools_remote
```

---

## 5. 关键不变量与常见踩坑

1. **JSch + BouncyCastle Ed25519 兼容陷阱**
   - `com.github.mwiede:jsch:0.2.23` 的 `KeyPairEdDSA.getPrivateKey()` 会抛出 `UnsupportedOperationException`，因此**不能**调用 `KeyPair.genKeyPair(jsch, KeyPair.ED25519)` + `kp.writePrivateKey()` 生成私钥；必须通过 BouncyCastle 的 `Ed25519PrivateKeyParameters` + `OpenSSHPrivateKeyUtil.encodePrivateKey()` / `OpenSSHPublicKeyUtil.encodePublicKey()` 生成标准 OpenSSH 格式密钥，再用 JSch 回读交叉校验。
   - Android 原生 `Conscrypt` 在部分机型上缺少 JCA `EdDSA`/`XDH`，`KeyGenUtil.ensureBouncyCastleAndJsch()` 必须显式将 `ssh-ed25519`、`ssh-ed448`、`keypairgen.eddsa`、`keypairgen_fromprivate.eddsa`、`xdh`、`chacha20-poly1305@openssh.com` 全部指向 `com.jcraft.jsch.bc.*`。
2. **JSch `ChannelExec` 上传 EOF 行为**
   - `SshTunnelService.kt` 通过 `ChannelExec` stdin 流式写入 `gateway.js` 时，必须在 `outStream.flush()` 后调用 `outStream.close()` 触发 `Channel.eof()`，远端 `cat > "$TMP"` 才会正常退出并执行原子 `mv -f`。
3. **Android 15（`targetSdk = 35`）Edge-to-Edge 双重安全区陷阱**
   - `MainActivity` 与 `WebWorkspaceActivity` 通过 `ViewCompat.setOnApplyWindowInsetsListener` 给根容器加上 `systemBars() | displayCutout() | ime()` 的内边距后，**必须返回 `WindowInsetsCompat.CONSUMED`**。
   - `gateway/gateway.js` 的 `buildCompanionMobileCss()` **禁止**再给 `body` 添加 `padding-top: env(safe-area-inset-top)` / `padding-bottom: env(safe-area-inset-bottom)`；否则会与原生 Insets 及宿主 `h-[100dvh]` 叠加，把底部输入栏挤出屏幕外。
4. **简体中文汉化全局键名**
   - 宿主 `i18n-runtime.js` 读取的是 `window.__AGY_I18N_DATA__` 与 `window.__AGY_I18N_CONFIG__`；网关注入 `/__hakimi__/bridge.js` 与 `/__hakimi__/i18n.js` 时必须同步赋值这两个全局变量。
5. **移动端窄屏（`<= 768px`）顶栏与弹窗布局约束**
   - 手机窄屏没有桌面 `pane-titlebar` 与左侧固定导航栏，`#ag-context-meter[data-dock="fixed"]` 与 `#ag-model-quota-host[data-dock="fixed"]` 通过 `mobile.css` 收纳在移动端顶栏右侧（同时给 `[data-testid="mobile-title-bar"] > :first-child` 预留 `60px` 右边距，确保对话标题自动省略号截断、绝不被圆环遮挡）。
   - 展开的额度卡片位于顶栏下方，因此 `patchMeterRendererForCompanion()` 将快捷键弹窗的窄屏定位修正为优先**向下展开**并限制 `maxHeight`，避免沿桌面逻辑向上弹出导致顶部被裁切。
6. **Gradle `syncGatewayAssets` 任务挂接防循环依赖**
   - `android/app/build.gradle.kts` 中为 `*Assets` 任务声明 `dependsOn(syncGatewayAssets)` 时，必须排除 `it.name != "syncGatewayAssets"`，避免自我循环依赖。
7. **ASAR 缓存自清理与版本跟随**
   - 网关按 `app.asar` 的 `${size}-${mtimeMs}` 切分 `~/.hakimi-remote/asar-cache/<sig>/`，并在新缓存就绪后自动删除旧缓存目录；目标 Mac 升级 `哈基米.app` 后网关会自动加载新版汉化词典与渲染模块，不会囤积磁盘。
8. **应用内更新安全与零限流约束**
   - `AppUpdater.kt` 禁止调用 `api.github.com`（易触发共享 IP 60 次/小时限流），必须仅请求 GitHub Releases 公开静态端点（`releases/latest/download/latest.json` 及 `releases/latest` `302 Location` 回退）。
   - 下载与重定向每一跳都必须通过 `isAllowedDownloadUrl()` 校验为 HTTPS 且命中 GitHub 官方白名单域名；若 manifest 提供 `sha256`，下载完成后必须强校验通过才允许调起 `FileProvider` 安装，失败立即删除临时文件；每次启动通过 `cleanupCachedApks()` 清理旧安装包缓存。
9. **可选扩展（T3 Code 独立 SSH 隧道）克制与去个人化约束**
   - **UI 低存在感**：并非所有用户都使用 T3 Code，入口必须收在主界面底部「更多工具」的紧凑单行设置项内，绝不占用首屏高权重卡片位；重度用户通过「固定到桌面」创建轻量 `ShortcutManagerCompat` 快捷方式直达 `T3LauncherActivity`。
   - **零个人化硬编码**：`ConfigStore.DEFAULT_T3_FORWARDS` 必须保持通用单机默认值 `"3773:3773"`，禁止在代码、资源、测试或文档中写入任何个人多机端口默认值或真实内网 IP/账号；`t3SshHost`/`t3SshUser` 留空时按「独立覆盖 → `jumpHost` → `targetHost`」顺序回退复用已有 SSH 配置。
   - **彻底隔离与零 Termux 依赖**：`T3TunnelService` 使用独立前台服务与通知 ID（`18082`）、仅绑定 `127.0.0.1` 回环端口、不持有全局 Termux wake-lock，开关与 `SshTunnelService`（远程/本机模式）完全互不干扰。
   - **代理与内网 VPN 防互斥约束**：`FlClashAutoStarter` 仅在平板本机模式（`MODE_LOCAL`）与本机引擎管家生效，绝不在打开主界面 `MainActivity.onCreate()`、远程 SSH 模式或 T3 隧道时自动抢占 Android 唯一 `VpnService` 槽位；当 `T3TunnelService` 探测到私网/内网主机不可达时，若当前代理 VPN（FlClash）占用槽位则先静默调用 `com.follow.clash.action.STOP` 关闭并复探，随后自动进入内网 VPN 联动等待态（支持用户直接下拉系统控制中心点内网 VPN 快捷开关零跳页续连，或经 `VpnHelper` 零厂商硬编码动态发现并一键打开已安装的内网 VPN），并在 `ConnectivityManager.NetworkCallback` 探测到内网连通后自动建隧道拉起 T3 Code。
   - **AI Agent 协助其他用户配置指引**：协助新用户（尤其是禁用 `cloudflared`、需经中转机/Devbox 对接 1~2 台电脑的企业内网用户）配置时，参照 `README.md` 的「T3 Code 独立 SSH 隧道」6 步流程：确认中转机 `PubkeyAuthentication yes` 并授权电脑与手机公钥；规避同一台电脑 `t3 service` 与桌面端共享默认 `T3CODE_HOME` 互斥，必要时在 `launchd` plist 补齐本地代理环境变量；在每台目标电脑配置 `launchd`/`systemd` 常驻反向隧道 `ssh -N -R 127.0.0.1:<REMOTE_PORT>:127.0.0.1:3773`（仅绑定 loopback）；最后在移动端配置 `t3Forwards`（如单机中转 `3773:13773` 或双机 `3773:13773,3774:13774`）并在 T3 Code App 中配对 `http://127.0.0.1:3773`、`http://127.0.0.1:3774`（如需另一台 Mac 也连第二台电脑，额外补一条 `ssh -L 127.0.0.1:3774:127.0.0.1:13774` 即可）。
