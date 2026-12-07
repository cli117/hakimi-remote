# Hakimi Remote (`哈基米远程`)

独立于 `antigravity-hakimi` 主仓的移动端远程伴侣项目，用于在手机 / 平板上通过加密双跳 SSH 直连公司 Mac 上运行中的 `哈基米.app`。

## 目录结构

- `gateway/gateway.js`：零外部 npm 依赖的单文件 Node.js 本机回环网关（仅绑定 `127.0.0.1`），运行时**只读**从 `/Applications/哈基米.app/Contents/Resources/app.asar` 提取汉化词典、Context Meter 与额度采集模块，绝不修改任何 `.app` 包。
- `gateway/gateway.test.js`：网关单元测试（基于 `node:test`）。
- `android/`：Android 客户端工程（`com.hakimi.remote`），内置 BouncyCastle + JSch 双跳 Ed25519 SSH 隧道与前台保活服务；构建时自动将 `gateway/gateway.js` 及其 SHA-256 打包进 APK `assets/`，连接公司 Mac 时自动同步更新并启动 `~/.hakimi-remote/gateway.js`（公司 Mac 端零配置、无需 clone 本仓）。

## 常用命令

```bash
# 运行网关单元测试
npm test

# 手动在 Mac 上调试启动网关（通常由 Android App 自动同步并拉起）
npm run gateway

# 编译 Android Debug APK 并运行单元测试
cd android && ./gradlew testDebugUnitTest assembleDebug
```
