package com.hakimi.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

enum class TunnelPhase {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR
}

data class TunnelSnapshot(
    val phase: TunnelPhase = TunnelPhase.DISCONNECTED,
    val connectionMode: String = ConfigStore.MODE_SSH,
    val message: String = "未连接",
    val localPort: Int = 0,
    val remoteHostLabel: String = "",
    val lsVersion: String = "",
    val logs: List<String> = emptyList()
)

class SshTunnelService : Service() {

    companion object {
        const val ACTION_START = "com.hakimi.remote.ACTION_START"
        const val ACTION_STOP = "com.hakimi.remote.ACTION_STOP"
        const val TERMUX_PACKAGE = "com.termux"
        const val TERMUX_RUN_COMMAND_PERMISSION = "com.termux.permission.RUN_COMMAND"
        const val TERMUX_LOCAL_START_SCRIPT = "/data/data/com.termux/files/home/.hakimi-local/start.sh"
        const val TERMUX_LOCAL_UPDATE_SCRIPT = "/data/data/com.termux/files/home/.hakimi-local/update.sh"
        private const val CHANNEL_ID = "hakimi_ssh_tunnel_channel"
        private const val NOTIF_ID = 18081

        @Volatile
        var snapshot: TunnelSnapshot = TunnelSnapshot()
            private set

        @Volatile
        var lastDisconnectWasManual: Boolean = false
            private set

        private val listeners = CopyOnWriteArrayList<(TunnelSnapshot) -> Unit>()
        private val logRing = ArrayDeque<String>(60)

        fun addListener(listener: (TunnelSnapshot) -> Unit) {
            listeners.add(listener)
            listener(snapshot)
        }

        fun removeListener(listener: (TunnelSnapshot) -> Unit) {
            listeners.remove(listener)
        }

        fun startTunnel(context: Context) {
            val intent = Intent(context, SshTunnelService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopTunnel(context: Context) {
            val intent = Intent(context, SshTunnelService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }

        fun hasTermuxRunCommandPermission(context: Context): Boolean {
            return ContextCompat.checkSelfPermission(context, TERMUX_RUN_COMMAND_PERMISSION) ==
                PackageManager.PERMISSION_GRANTED
        }

        fun isTermuxInstalled(context: Context): Boolean {
            return try {
                context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
                true
            } catch (_: Throwable) {
                false
            }
        }

        fun triggerTermuxLocalCommand(
            context: Context,
            commandPath: String,
            args: Array<String> = emptyArray()
        ): Pair<Boolean, String> {
            if (!isTermuxInstalled(context)) {
                return Pair(false, "未检测到 Termux，请先在平板安装 Termux")
            }
            if (!hasTermuxRunCommandPermission(context)) {
                return Pair(false, "未授予 Termux 后台执行权限 (RUN_COMMAND)")
            }
            return try {
                val intent = Intent("com.termux.RUN_COMMAND").apply {
                    component = ComponentName(TERMUX_PACKAGE, "com.termux.app.RunCommandService")
                    putExtra("com.termux.RUN_COMMAND_PATH", commandPath)
                    if (args.isNotEmpty()) {
                        putExtra("com.termux.RUN_COMMAND_ARGUMENTS", args)
                    }
                    putExtra("com.termux.RUN_COMMAND_WORKDIR", "/data/data/com.termux/files/home")
                    putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                    putExtra("com.termux.RUN_COMMAND_SESSION_ACTION", "0")
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                Pair(true, "ok")
            } catch (e: Throwable) {
                Pair(false, e.message ?: e.javaClass.simpleName)
            }
        }

        internal fun needsLocalGatewaySync(
            health: JSONObject?,
            expectedGatewayHash: String,
            expectedRuntimeHash: String
        ): Boolean {
            if (expectedGatewayHash.isEmpty()) return false
            if (health == null) return true
            val gwHash = health.optString("gatewayHash", "")
            if (gwHash.isBlank() || gwHash != expectedGatewayHash) return true
            if (expectedRuntimeHash.isNotEmpty()) {
                val lrHash = health.optString("localRuntimeHash", "")
                if (lrHash.isBlank() || lrHash != expectedRuntimeHash) return true
            }
            return false
        }

        fun probeGatewayHealth(localPort: Int): JSONObject? {
            return try {
                val conn = (URL("http://127.0.0.1:$localPort/__hakimi__/health").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 2500
                    readTimeout = 2500
                    useCaches = false
                }
                try {
                    if (conn.responseCode != 200) return null
                    val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                    val json = JSONObject(body)
                    if (json.optBoolean("ok", false)) json else null
                } finally {
                    conn.disconnect()
                }
            } catch (_: Throwable) {
                null
            }
        }

        fun loadBundledGateway(context: Context): Pair<ByteArray, String>? {
            return try {
                val bytes = context.assets.open("gateway.js").use { it.readBytes() }
                val hash = context.assets.open("gateway.sha256").bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
                if (bytes.isEmpty()) null else Pair(bytes, hash)
            } catch (_: Throwable) {
                null
            }
        }

        fun loadBundledLocalRuntime(context: Context): Pair<ByteArray, String>? {
            return try {
                val bytes = context.assets.open("local-runtime.js").use { it.readBytes() }
                val hash = context.assets.open("local-runtime.sha256").bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
                if (bytes.isEmpty()) null else Pair(bytes, hash)
            } catch (_: Throwable) {
                null
            }
        }

        fun syncBundledLocalGatewayAndStart(
            context: Context,
            port: Int,
            workspaceDir: String,
            gatewayBytes: ByteArray,
            localRuntimeBytes: ByteArray? = null,
            onLog: ((String) -> Unit)? = null
        ): Boolean {
            if (!isTermuxInstalled(context) || !hasTermuxRunCommandPermission(context)) return false
            val tokenBytes = ByteArray(16)
            SecureRandom().nextBytes(tokenBytes)
            val token = tokenBytes.joinToString("") { "%02x".format(it) }
            val expectedRequests = if (localRuntimeBytes != null) 2 else 1
            val server = try {
                ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).apply {
                    soTimeout = 10_000
                }
            } catch (_: Throwable) {
                return false
            }
            val syncPort = server.localPort
            val serveThread = Thread {
                try {
                    for (i in 0 until expectedRequests) {
                        server.accept().use { sock ->
                            sock.soTimeout = 4_000
                            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                            val reqLine = reader.readLine().orEmpty()
                            val out = sock.getOutputStream()
                            val payload = when {
                                reqLine.startsWith("GET /$token/gateway.js ") || reqLine.startsWith("GET /$token ") -> gatewayBytes
                                localRuntimeBytes != null && reqLine.startsWith("GET /$token/local-runtime.js ") -> localRuntimeBytes
                                else -> null
                            }
                            if (payload != null) {
                                val header = "HTTP/1.1 200 OK\r\n" +
                                    "Content-Type: application/javascript; charset=utf-8\r\n" +
                                    "Content-Length: ${payload.size}\r\n" +
                                    "Connection: close\r\n\r\n"
                                out.write(header.toByteArray(Charsets.UTF_8))
                                out.write(payload)
                            } else {
                                out.write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8))
                            }
                            out.flush()
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    try {
                        server.close()
                    } catch (_: Throwable) {
                    }
                }
            }
            serveThread.isDaemon = true
            serveThread.start()

            val syncRuntimeLine = if (localRuntimeBytes != null) {
                """curl -fsSL "http://127.0.0.1:$syncPort/$token/local-runtime.js" -o "${'$'}HOME/.hakimi-local/local-runtime.js.tmp" && mv -f "${'$'}HOME/.hakimi-local/local-runtime.js.tmp" "${'$'}HOME/.hakimi-local/local-runtime.js""""
            } else {
                ":"
            }

            val bashScript = """
                set -e
                export PREFIX=/data/data/com.termux/files/usr
                export HOME=/data/data/com.termux/files/home
                export PATH="${'$'}PREFIX/bin:${'$'}PATH"
                mkdir -p "${'$'}HOME/.hakimi-local"
                curl -fsSL "http://127.0.0.1:$syncPort/$token/gateway.js" -o "${'$'}HOME/.hakimi-local/gateway.js.tmp"
                mv -f "${'$'}HOME/.hakimi-local/gateway.js.tmp" "${'$'}HOME/.hakimi-local/gateway.js"
                $syncRuntimeLine
                for d in /proc/[0-9]*; do
                  p="${'$'}{d#/proc/}"
                  [ "${'$'}p" = "${'$'}${'$'}" ] && continue
                  if grep -qa "node" "${'$'}d/cmdline" 2>/dev/null && grep -qa "hakimi-local/gateway.js" "${'$'}d/cmdline" 2>/dev/null; then
                    kill -9 "${'$'}p" 2>/dev/null || true
                  fi
                done
                sleep 0.25
                exec bash "${'$'}HOME/.hakimi-local/start.sh" "${'$'}1" "${'$'}2"
            """.trimIndent()
            val (ok, reason) = triggerTermuxLocalCommand(
                context,
                "/data/data/com.termux/files/usr/bin/bash",
                arrayOf("-c", bashScript, "hakimi-sync", port.toString(), workspaceDir)
            )
            if (!ok) {
                try {
                    server.close()
                } catch (_: Throwable) {
                }
                onLog?.invoke("同步内置本机网关失败（$reason），回退常规启动")
                return false
            }
            return true
        }

        /**
         * Ensures the running local gateway & local-runtime.js match the APK's bundled assets
         * before invoking upgrade-sync / upgrade-install from MainActivity.
         * Returns false when the local gateway is not running at all.
         */
        fun ensureLocalGatewaySynced(
            context: Context,
            port: Int,
            workspaceDir: String
        ): Boolean {
            val health = probeGatewayHealth(port) ?: return false
            val bundled = loadBundledGateway(context) ?: return true
            val bundledLr = loadBundledLocalRuntime(context)
            val expectedGw = bundled.second
            val expectedLr = bundledLr?.second.orEmpty()
            if (!needsLocalGatewaySync(health, expectedGw, expectedLr)) {
                return true
            }
            val triggered = syncBundledLocalGatewayAndStart(
                context = context,
                port = port,
                workspaceDir = workspaceDir.ifBlank { ConfigStore.DEFAULT_LOCAL_WORKSPACE },
                gatewayBytes = bundled.first,
                localRuntimeBytes = bundledLr?.first
            )
            if (!triggered) return true
            for (attempt in 1..24) {
                try {
                    Thread.sleep(500)
                } catch (_: InterruptedException) {
                    break
                }
                val probe = probeGatewayHealth(port)
                if (probe != null && !needsLocalGatewaySync(probe, expectedGw, expectedLr)) {
                    return true
                }
            }
            return probeGatewayHealth(port) != null
        }

        fun postLocalGatewayApi(
            port: Int,
            apiName: String,
            payloadJson: String = "{}",
            readTimeoutMs: Int = 30_000
        ): JSONObject {
            val conn = (URL("http://127.0.0.1:$port/__hakimi__/api/$apiName").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4_000
                readTimeout = readTimeoutMs
                useCaches = false
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            return try {
                val bytes = payloadJson.toByteArray(Charsets.UTF_8)
                conn.outputStream.use { it.write(bytes) }
                val stream = if (conn.responseCode in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
                val body = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
                JSONObject(body.ifBlank { "{}" })
            } finally {
                conn.disconnect()
            }
        }

        @Synchronized
        private fun publish(
            phase: TunnelPhase? = null,
            connectionMode: String? = null,
            message: String? = null,
            localPort: Int? = null,
            remoteHostLabel: String? = null,
            lsVersion: String? = null,
            logLine: String? = null
        ) {
            if (!logLine.isNullOrBlank()) {
                val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
                if (logRing.size >= 50) logRing.removeFirst()
                logRing.addLast("[$ts] $logLine")
            }
            snapshot = snapshot.copy(
                phase = phase ?: snapshot.phase,
                connectionMode = connectionMode ?: snapshot.connectionMode,
                message = message ?: snapshot.message,
                localPort = localPort ?: snapshot.localPort,
                remoteHostLabel = remoteHostLabel ?: snapshot.remoteHostLabel,
                lsVersion = lsVersion ?: snapshot.lsVersion,
                logs = logRing.toList()
            )
            val snap = snapshot
            for (cb in listeners) {
                try {
                    cb(snap)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val watchdogExec = Executors.newSingleThreadScheduledExecutor()

    @Volatile
    private var jumpSession: Session? = null

    @Volatile
    private var targetSession: Session? = null

    @Volatile
    private var watchdogFuture: ScheduledFuture<*>? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        try {
            val cfg = ConfigStore(this).load()
            if (cfg.assistEdgeGestureEnabled && !AssistEdgeGestureService.isRunning) {
                AssistEdgeGestureService.start(this, showHint = false)
            }
            if (cfg.assistWakeWordEnabled) {
                WakeWordManager.syncState(applicationContext, allowFgsStart = true)
            }
        } catch (_: Throwable) {
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                lastDisconnectWasManual = true
                executor.execute {
                    disconnectInternal("已手动断开连接")
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
            ACTION_START -> {
                lastDisconnectWasManual = false
                val cfg = ConfigStore(this).load()
                val fgText = if (cfg.isLocalMode()) "正在启动平板本机哈基米引擎…" else "正在建立加密 SSH 隧道…"
                promoteForeground(fgText)
                executor.execute { connectFlow() }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        disconnectInternal("服务已停止")
        executor.shutdownNow()
        watchdogExec.shutdownNow()
        super.onDestroy()
    }

    private fun promoteForeground(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(text: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIF_ID, buildNotification(text))
        } catch (_: Throwable) {
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val snap = snapshot
        val openIntent = if (snap.phase == TunnelPhase.CONNECTED && snap.localPort > 0) {
            Intent(this, WebWorkspaceActivity::class.java).apply {
                putExtra(WebWorkspaceActivity.EXTRA_PORT, snap.localPort)
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            }
        } else {
            Intent(this, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_PREFER_WORKSPACE, true)
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        }
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, SshTunnelService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notifTitle = if (snap.connectionMode == ConfigStore.MODE_LOCAL) {
            "哈基米 · 本机引擎"
        } else {
            "哈基米 · 远程隧道"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(notifTitle)
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_hakimi_stat)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(0, "断开连接", stopPending)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "哈基米 SSH 隧道保活",
                NotificationManager.IMPORTANCE_LOW
            )
            ch.description = "保持远程连接目标 Mac 哈基米.app 的加密 SSH 隧道不断线"
            nm?.createNotificationChannel(ch)
        }
    }

    private fun disconnectInternal(reason: String, isError: Boolean = false) {
        watchdogFuture?.cancel(true)
        watchdogFuture = null
        try { targetSession?.disconnect() } catch (_: Throwable) {}
        try { jumpSession?.disconnect() } catch (_: Throwable) {}
        targetSession = null
        jumpSession = null
        publish(
            phase = if (isError) TunnelPhase.ERROR else TunnelPhase.DISCONNECTED,
            message = reason,
            localPort = 0,
            logLine = reason
        )
    }

    private fun connectFlow() {
        disconnectInternal("正在重置旧连接…")
        val cfg = ConfigStore(this).load()
        if (cfg.isLocalMode()) {
            connectLocalModeFlow(cfg)
            return
        }
        if (cfg.privateKeyPem.isBlank()) {
            disconnectInternal("请先生成或导入 Ed25519 SSH 私钥", isError = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        if (cfg.useJumpHost && (cfg.jumpHost.isBlank() || cfg.jumpUser.isBlank())) {
            disconnectInternal("请填写中转机地址与用户名", isError = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        if (cfg.targetHost.isBlank() || cfg.targetUser.isBlank()) {
            disconnectInternal("请填写目标 Mac 地址与用户名", isError = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        publish(
            phase = TunnelPhase.CONNECTING,
            connectionMode = ConfigStore.MODE_SSH,
            message = "初始化加密引擎…",
            logLine = "启动 SSH 连接流程"
        )
        try {
            KeyGenUtil.ensureBouncyCastleAndJsch()
            val jsch = JSch()
            val privBytes = cfg.privateKeyPem.toByteArray(Charsets.UTF_8)
            val passBytes = if (cfg.passphrase.isNotEmpty()) cfg.passphrase.toByteArray(Charsets.UTF_8) else null
            jsch.addIdentity("hakimi-key", privBytes, null, passBytes)

            val sshProps = Properties().apply {
                put("StrictHostKeyChecking", "no")
                put("PreferredAuthentications", "publickey")
                put("Compression", "none")
            }

            val connectTargetHost: String
            val connectTargetPort: Int

            if (cfg.useJumpHost) {
                publish(
                    phase = TunnelPhase.CONNECTING,
                    message = "第 1 跳：连接中转机 (${cfg.jumpHost}:${cfg.jumpPort})…",
                    logLine = "Hop 1 -> ${cfg.jumpUser}@${cfg.jumpHost}:${cfg.jumpPort}"
                )
                val js = jsch.getSession(cfg.jumpUser, cfg.jumpHost, cfg.jumpPort).apply {
                    setConfig(sshProps)
                    serverAliveInterval = 20_000
                    serverAliveCountMax = 3
                }
                js.connect(12_000)
                jumpSession = js
                val hopPort = js.setPortForwardingL("127.0.0.1", 0, cfg.targetHost, cfg.targetPort)
                publish(logLine = "Hop 1 已连通，中转本地端口 127.0.0.1:$hopPort -> ${cfg.targetHost}:${cfg.targetPort}")
                connectTargetHost = "127.0.0.1"
                connectTargetPort = hopPort
            } else {
                connectTargetHost = cfg.targetHost
                connectTargetPort = cfg.targetPort
            }

            val targetStepMsg = if (cfg.useJumpHost) {
                "第 2 跳：连接目标 Mac (${cfg.targetUser})…"
            } else {
                "正在直连目标 Mac (${cfg.targetUser}@$connectTargetHost:$connectTargetPort)…"
            }
            publish(
                phase = TunnelPhase.CONNECTING,
                message = targetStepMsg,
                logLine = "${if (cfg.useJumpHost) "Hop 2" else "Direct"} -> ${cfg.targetUser}@$connectTargetHost:$connectTargetPort"
            )
            val ts = jsch.getSession(cfg.targetUser, connectTargetHost, connectTargetPort).apply {
                setConfig(sshProps)
                serverAliveInterval = 20_000
                serverAliveCountMax = 3
            }
            ts.connect(12_000)
            targetSession = ts

            val localPort = ts.setPortForwardingL("127.0.0.1", 0, "127.0.0.1", cfg.remoteGatewayPort)
            publish(logLine = "端口映射就绪：127.0.0.1:$localPort -> 目标 Mac 127.0.0.1:${cfg.remoteGatewayPort}")

            var health = probeGatewayHealth(localPort)
            val bundled = loadBundledGateway(this)
            val expectedHash = bundled?.second.orEmpty()
            val remoteHash = health?.optString("gatewayHash", "").orEmpty()
            val needsSync = (health == null) || (expectedHash.isNotEmpty() && remoteHash != expectedHash)

            if (needsSync && cfg.autoStartGateway) {
                if (bundled == null) {
                    throw IllegalStateException("APK 内置伴侣网关缺失，请重新编译安装包")
                }
                val actionLabel = if (health == null) {
                    "目标 Mac 网关未运行，正在自动同步并启动内置网关…"
                } else {
                    "检测到网关更新，正在自动同步并重启目标 Mac 伴侣网关…"
                }
                publish(
                    phase = TunnelPhase.CONNECTING,
                    message = actionLabel,
                    logLine = "$actionLabel (hash=${expectedHash.take(12)}, port=${cfg.remoteGatewayPort})"
                )
                syncAndRestartRemoteGateway(ts, cfg.remoteGatewayPort, bundled.first)
                health = null
                for (attempt in 1..14) {
                    Thread.sleep(500)
                    val probe = probeGatewayHealth(localPort)
                    if (probe != null) {
                        val h = probe.optString("gatewayHash", "")
                        health = probe
                        if (expectedHash.isEmpty() || h == expectedHash) break
                    }
                }
            }

            if (health == null) {
                throw IllegalStateException("SSH 隧道已通，但目标 Mac 127.0.0.1:${cfg.remoteGatewayPort} 伴侣网关无响应，请查看目标 Mac /tmp/hakimi-remote-gateway.log")
            }

            if (!health.optBoolean("asarReady", true)) {
                publish(logLine = "提示：目标 Mac 尚未找到 /Applications/哈基米.app/Contents/Resources/app.asar")
            }

            val hostLabel = health.optString("hostname", "目标 Mac")
            val lsVer = health.optString("lsVersion", "")
            val hubAlive = health.optBoolean("hubAlive", false)
            val statusMsg = if (hubAlive) {
                "已连接 $hostLabel (哈基米 v$lsVer)"
            } else {
                "已连上网关 $hostLabel（等待目标 Mac 启动 哈基米.app）"
            }

            publish(
                phase = TunnelPhase.CONNECTED,
                connectionMode = ConfigStore.MODE_SSH,
                message = statusMsg,
                localPort = localPort,
                remoteHostLabel = hostLabel,
                lsVersion = lsVer,
                logLine = "网关探活成功：$statusMsg (http://127.0.0.1:$localPort/)"
            )
            updateNotification(statusMsg)
            startWatchdog()
        } catch (e: Throwable) {
            val errMsg = "连接失败：${e.message ?: e.javaClass.simpleName}"
            disconnectInternal(errMsg, isError = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun connectLocalModeFlow(cfg: TunnelConfig) {
        if (cfg.autoStartFlClash && !FlClashAutoStarter.isVpnActive(this) && FlClashAutoStarter.isFlClashInstalled(this)) {
            publish(
                phase = TunnelPhase.CONNECTING,
                connectionMode = ConfigStore.MODE_LOCAL,
                message = "检测到未开启代理，正在自动打开 FlClash…",
                logLine = "本机模式自动触发 FlClash (com.follow.clash.action.START)"
            )
            val ready = FlClashAutoStarter.ensureStartedAndWaitReady(
                this,
                maxWaitMs = 4_500L,
                modeOverride = ConfigStore.MODE_LOCAL
            )
            publish(logLine = if (ready) "FlClash VPN 代理已就绪" else "已触发 FlClash，继续建立连接…")
        }
        val port = cfg.localGatewayPort.coerceIn(1, 65535)
        val workspaceDir = cfg.localWorkspaceDir.ifBlank { ConfigStore.DEFAULT_LOCAL_WORKSPACE }
        publish(
            phase = TunnelPhase.CONNECTING,
            connectionMode = ConfigStore.MODE_LOCAL,
            message = "正在检测平板本机引擎 (127.0.0.1:$port)…",
            logLine = "启动平板本机模式 (port=$port, workspace=$workspaceDir)"
        )
        try {
            val bundled = loadBundledGateway(this)
            val bundledLocalRuntime = loadBundledLocalRuntime(this)
            val expectedGatewayHash = bundled?.second.orEmpty()
            val expectedRuntimeHash = bundledLocalRuntime?.second.orEmpty()
            var health = probeGatewayHealth(port)
            val alreadyLive = health != null &&
                health.optString("mode", "") == "local" &&
                health.optBoolean("hubAlive", false)
            val needsGatewaySync = bundled != null && needsLocalGatewaySync(health, expectedGatewayHash, expectedRuntimeHash)

            if (!alreadyLive || needsGatewaySync) {
                val synced = if (needsGatewaySync) {
                    publish(
                        phase = TunnelPhase.CONNECTING,
                        connectionMode = ConfigStore.MODE_LOCAL,
                        message = "正在同步最新版内置网关到平板本机…",
                        logLine = "检测到本机网关/运行时版本差异，自动同步内置 gateway.js (${expectedGatewayHash.take(10)})"
                    )
                    syncBundledLocalGatewayAndStart(
                        context = this,
                        port = port,
                        workspaceDir = workspaceDir,
                        gatewayBytes = bundled.first,
                        localRuntimeBytes = bundledLocalRuntime?.first,
                        onLog = { line -> publish(logLine = line) }
                    )
                } else {
                    false
                }

                if (!synced) {
                    publish(
                        phase = TunnelPhase.CONNECTING,
                        connectionMode = ConfigStore.MODE_LOCAL,
                        message = "本机引擎未运行，正在通过 Termux 后台启动…",
                        logLine = "触发 Termux 后台拉起 $TERMUX_LOCAL_START_SCRIPT"
                    )
                    val (triggered, reason) = triggerTermuxLocalCommand(
                        this,
                        TERMUX_LOCAL_START_SCRIPT,
                        arrayOf(port.toString(), workspaceDir)
                    )
                    if (!triggered) {
                        publish(logLine = "提示：未能自动拉起 Termux（$reason），继续探测本机端口…")
                    }
                }
                for (attempt in 1..30) {
                    Thread.sleep(650)
                    val probe = probeGatewayHealth(port)
                    if (probe != null) {
                        health = probe
                        val syncedUpToDate = !needsLocalGatewaySync(probe, expectedGatewayHash, expectedRuntimeHash)
                        if (probe.optBoolean("hubAlive", false) && (!synced || syncedUpToDate)) break
                    }
                }
            }

            if (health == null) {
                throw IllegalStateException(
                    "平板本机网关 127.0.0.1:$port 未响应。请确认 Termux 已授予 RUN_COMMAND 权限且已配置 ~/.hakimi-local/start.sh"
                )
            }

            val hostLabel = health.optString("hostname", "平板本机").ifBlank { "平板本机" }
            val lsVer = health.optString("lsVersion", "")
            val hubAlive = health.optBoolean("hubAlive", false)
            val statusMsg = if (hubAlive) {
                "已连接 $hostLabel (纯本地 v$lsVer)"
            } else {
                "本机网关已就绪（等待本机引擎启动）"
            }

            publish(
                phase = TunnelPhase.CONNECTED,
                connectionMode = ConfigStore.MODE_LOCAL,
                message = statusMsg,
                localPort = port,
                remoteHostLabel = hostLabel,
                lsVersion = lsVer,
                logLine = "平板本机模式就绪：$statusMsg (http://127.0.0.1:$port/)"
            )
            updateNotification(statusMsg)
            startLocalWatchdog(port)
        } catch (e: Throwable) {
            val errMsg = "本机模式启动失败：${e.message ?: e.javaClass.simpleName}"
            disconnectInternal(errMsg, isError = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun startLocalWatchdog(port: Int) {
        watchdogFuture?.cancel(true)
        var consecutiveFailures = 0
        watchdogFuture = watchdogExec.scheduleWithFixedDelay({
            if (snapshot.phase != TunnelPhase.CONNECTED || snapshot.connectionMode != ConfigStore.MODE_LOCAL) return@scheduleWithFixedDelay
            val probe = probeGatewayHealth(port)
            if (probe != null) {
                consecutiveFailures = 0
            } else {
                consecutiveFailures++
                if (consecutiveFailures >= 3) {
                    disconnectInternal("平板本机网关已停止响应，请重新连接", isError = true)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }, 10, 10, TimeUnit.SECONDS)
    }

    private fun startWatchdog() {
        watchdogFuture?.cancel(true)
        watchdogFuture = watchdogExec.scheduleWithFixedDelay({
            val ts = targetSession
            val js = jumpSession
            val alive = (ts != null && ts.isConnected) && (js == null || js.isConnected)
            if (!alive && snapshot.phase == TunnelPhase.CONNECTED) {
                disconnectInternal("SSH 隧道已断开，请点击重新连接", isError = true)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }, 5, 5, TimeUnit.SECONDS)
    }

    private fun syncAndRestartRemoteGateway(session: Session, port: Int, gatewayBytes: ByteArray) {
        // 1. Atomic upload of bundled single-file gateway.js to ~/.hakimi-remote/gateway.js
        val uploadCmd = """
            mkdir -p "${'$'}HOME/.hakimi-remote" && chmod 700 "${'$'}HOME/.hakimi-remote" && \
            TMP="${'$'}HOME/.hakimi-remote/gateway.js.tmp.${'$'}${'$'}" && \
            cat > "${'$'}TMP" && chmod 600 "${'$'}TMP" && \
            mv -f "${'$'}TMP" "${'$'}HOME/.hakimi-remote/gateway.js" && \
            echo "UPLOAD_OK"
        """.trimIndent()
        var uploadCh: ChannelExec? = null
        try {
            uploadCh = session.openChannel("exec") as ChannelExec
            uploadCh.setCommand(uploadCmd)
            val outStream = uploadCh.outputStream
            val inStream = uploadCh.inputStream
            uploadCh.connect(8000)
            outStream.write(gatewayBytes)
            outStream.flush()
            outStream.close()
            val uploadOut = BufferedReader(InputStreamReader(inStream, Charsets.UTF_8)).use { it.readText().trim() }
            publish(logLine = "网关脚本同步结果：$uploadOut (${gatewayBytes.size} bytes)")
            if (!uploadOut.contains("UPLOAD_OK")) {
                throw IllegalStateException("同步网关脚本到目标 Mac 失败：$uploadOut")
            }
        } finally {
            try { uploadCh?.disconnect() } catch (_: Throwable) {}
        }

        // 2. Stop older gateway instances ONLY (never touching 哈基米.app or language_server) and launch updated gateway
        val startCmd = """
            NODE_BIN=""
            for c in /opt/homebrew/bin/node /usr/local/bin/node "$(command -v node 2>/dev/null || true)"; do
              if [ -n "${'$'}c" ] && [ -x "${'$'}c" ]; then NODE_BIN="${'$'}c"; break; fi
            done
            if [ -z "${'$'}NODE_BIN" ]; then
              echo "MISSING_NODE"
              exit 0
            fi
            pkill -f '\.hakimi-remote/gateway\.js' 2>/dev/null || true
            pkill -f 'scripts/companion-gateway\.js' 2>/dev/null || true
            sleep 0.4
            nohup "${'$'}NODE_BIN" "${'$'}HOME/.hakimi-remote/gateway.js" --port $port >/tmp/hakimi-remote-gateway.log 2>&1 </dev/null &
            echo "STARTED"
        """.trimIndent()
        var startCh: ChannelExec? = null
        try {
            startCh = session.openChannel("exec") as ChannelExec
            startCh.setCommand(startCmd)
            val inStream = startCh.inputStream
            startCh.connect(8000)
            val startOut = BufferedReader(InputStreamReader(inStream, Charsets.UTF_8)).use { it.readText().trim() }
            publish(logLine = "远端网关重启结果：$startOut")
            if (startOut.contains("MISSING_NODE")) {
                throw IllegalStateException("目标 Mac 未检测到 Node.js，请确认已安装 Node >= 22.4")
            }
        } finally {
            try { startCh?.disconnect() } catch (_: Throwable) {}
        }
    }
}
