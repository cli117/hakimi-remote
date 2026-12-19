package com.hakimi.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class T3PortForwardRule(
    val localPort: Int,
    val remoteHost: String = "127.0.0.1",
    val remotePort: Int
)

data class T3SshEndpoint(
    val host: String,
    val port: Int,
    val user: String,
    val sourceLabel: String
)

data class T3TunnelSnapshot(
    val phase: TunnelPhase = TunnelPhase.DISCONNECTED,
    val message: String = "未连接",
    val endpointLabel: String = "",
    val activeRules: List<T3PortForwardRule> = emptyList(),
    val logs: List<String> = emptyList(),
    val needsIntranetVpn: Boolean = false,
    val vpnActiveAtFailure: Boolean = false,
    val waitingForVpn: Boolean = false,
    val waitingVpnLabel: String = ""
)

internal data class T3ProbeFailure(
    val needsIntranetVpn: Boolean,
    val message: String
)

class T3TunnelService : Service() {

    companion object {
        const val T3_PACKAGE_NAME = "com.t3tools.t3code"
        const val ACTION_START = "com.hakimi.remote.T3_ACTION_START"
        const val ACTION_STOP = "com.hakimi.remote.T3_ACTION_STOP"
        const val ACTION_WAIT_VPN = "com.hakimi.remote.T3_ACTION_WAIT_VPN"
        const val EXTRA_VPN_LABEL = "extra_vpn_label"
        const val EXTRA_AUTO_LAUNCH_T3 = "extra_auto_launch_t3"
        private const val EXTRA_COMMAND_SEQ = "extra_command_seq"
        private const val CHANNEL_ID = "hakimi_t3_tunnel_channel"
        private const val NOTIF_ID = 18082
        private const val WATCHDOG_INTERVAL_SEC = 8L
        internal val RECONNECT_DELAYS_SEC = longArrayOf(3L, 6L, 10L, 15L)
        internal const val MAX_RECONNECT_ATTEMPTS = 4
        private const val SSH_CONNECT_TIMEOUT_MS = 12_000
        private const val INTRANET_PROBE_TIMEOUT_MS = 2_500
        private const val VPN_WAIT_PROBE_TIMEOUT_MS = 1_500
        private const val VPN_WAIT_POLL_INTERVAL_SEC = 2L
        private const val VPN_WAIT_TIMEOUT_SEC = 90L

        @Volatile
        var snapshot: T3TunnelSnapshot = T3TunnelSnapshot()
            private set

        @Volatile
        private var manualStopRequested: Boolean = false

        @Volatile
        private var activeInstance: T3TunnelService? = null

        private val commandSeq = AtomicLong(0L)
        private val listeners = CopyOnWriteArrayList<(T3TunnelSnapshot) -> Unit>()
        private val logRing = ArrayDeque<String>(50)

        fun addListener(listener: (T3TunnelSnapshot) -> Unit) {
            listeners.add(listener)
            listener(snapshot)
        }

        fun removeListener(listener: (T3TunnelSnapshot) -> Unit) {
            listeners.remove(listener)
        }

        fun startTunnel(context: Context) {
            val seq = commandSeq.incrementAndGet()
            val intent = Intent(context, T3TunnelService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_COMMAND_SEQ, seq)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopTunnel(context: Context) {
            val appCtx = context.applicationContext
            manualStopRequested = true
            commandSeq.incrementAndGet()
            cancelNotification(appCtx)
            val inst = activeInstance
            if (inst != null) {
                inst.requestImmediateStop("已手动断开 T3 隧道", stopServiceSelf = true)
            } else if (shouldResetSnapshotOnDestroy(snapshot.phase) || snapshot.waitingForVpn) {
                publish(
                    phase = TunnelPhase.DISCONNECTED,
                    message = "已手动断开 T3 隧道",
                    activeRules = emptyList(),
                    logLine = "已手动断开 T3 隧道",
                    needsIntranetVpn = false,
                    vpnActiveAtFailure = false,
                    waitingForVpn = false,
                    waitingVpnLabel = ""
                )
            }
            try {
                appCtx.stopService(Intent(appCtx, T3TunnelService::class.java))
            } catch (_: Throwable) {
            }
        }

        fun startWaitingForVpn(
            context: Context,
            vpnLabel: String,
            autoLaunchT3: Boolean = true
        ) {
            val seq = commandSeq.incrementAndGet()
            val intent = Intent(context, T3TunnelService::class.java).apply {
                action = ACTION_WAIT_VPN
                putExtra(EXTRA_VPN_LABEL, vpnLabel)
                putExtra(EXTRA_AUTO_LAUNCH_T3, autoLaunchT3)
                putExtra(EXTRA_COMMAND_SEQ, seq)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        internal fun cancelNotification(context: Context) {
            try {
                context.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
            } catch (_: Throwable) {
            }
        }

        internal fun computeReconnectDelaySec(attempt: Int): Long? {
            if (attempt < 1 || attempt > MAX_RECONNECT_ATTEMPTS) return null
            return RECONNECT_DELAYS_SEC[attempt - 1]
        }

        internal fun isNonRetryableSshError(err: Throwable?): Boolean {
            if (err == null) return false
            val lower = err.message.orEmpty().lowercase(Locale.US)
            return lower.contains("auth fail") ||
                lower.contains("auth cancel") ||
                lower.contains("userauth") ||
                lower.contains("invalid privatekey") ||
                lower.contains("privatekey")
        }

        internal fun shouldRetryReconnect(attempt: Int, err: Throwable?): Boolean {
            return !isNonRetryableSshError(err) && computeReconnectDelaySec(attempt) != null
        }

        internal fun shouldAcceptCommandSeq(intentSeq: Long, latestSeq: Long): Boolean {
            return intentSeq <= 0L || intentSeq >= latestSeq
        }

        internal fun looksLikeIntranetUnreachable(host: String, err: Throwable?): Boolean {
            if (!VpnHelper.isPrivateOrIntranetHost(host) || err == null) return false
            val errMsg = err.message.orEmpty()
            return err is SocketTimeoutException ||
                err is NoRouteToHostException ||
                err is UnknownHostException ||
                err is ConnectException ||
                errMsg.contains("timed out", ignoreCase = true) ||
                errMsg.contains("timeout", ignoreCase = true) ||
                errMsg.contains("unreachable", ignoreCase = true) ||
                errMsg.contains("no route", ignoreCase = true) ||
                errMsg.contains("connection refused", ignoreCase = true)
        }

        fun isT3Installed(context: Context): Boolean {
            return try {
                context.packageManager.getLaunchIntentForPackage(T3_PACKAGE_NAME) != null
            } catch (_: Throwable) {
                false
            }
        }

        fun launchT3App(context: Context): Boolean {
            return try {
                val intent = context.packageManager.getLaunchIntentForPackage(T3_PACKAGE_NAME)
                    ?: return false
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                context.startActivity(intent)
                true
            } catch (_: Throwable) {
                false
            }
        }

        fun parsePortForwards(raw: String): List<T3PortForwardRule> {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                throw IllegalArgumentException("请至少配置一条端口转发规则，例如 3773:3773")
            }
            val tokens = trimmed.split(Regex("[,;\\s]+")).filter { it.isNotBlank() }
            val result = mutableListOf<T3PortForwardRule>()
            val seenLocalPorts = mutableSetOf<Int>()
            for (token in tokens) {
                val parts = token.split(":")
                val rule = when (parts.size) {
                    2 -> {
                        val lp = parsePort(parts[0], "本地端口", token)
                        val rp = parsePort(parts[1], "远端端口", token)
                        T3PortForwardRule(localPort = lp, remoteHost = "127.0.0.1", remotePort = rp)
                    }
                    3 -> {
                        val lp = parsePort(parts[0], "本地端口", token)
                        val rh = parts[1].trim()
                        if (rh.isEmpty() || rh.any { it.isWhitespace() }) {
                            throw IllegalArgumentException("转发规则远端主机无效：$token")
                        }
                        val rp = parsePort(parts[2], "远端端口", token)
                        T3PortForwardRule(localPort = lp, remoteHost = rh, remotePort = rp)
                    }
                    else -> throw IllegalArgumentException("转发规则格式无效：$token（应为 本地端口:远端端口）")
                }
                if (!seenLocalPorts.add(rule.localPort)) {
                    throw IllegalArgumentException("本地端口 ${rule.localPort} 重复配置")
                }
                result.add(rule)
            }
            if (result.isEmpty()) {
                throw IllegalArgumentException("请至少配置一条端口转发规则")
            }
            return result
        }

        private fun parsePort(value: String, label: String, ruleText: String): Int {
            val port = value.trim().toIntOrNull()
            if (port == null || port !in 1..65535) {
                throw IllegalArgumentException("$label 必须在 1..65535 之间：$ruleText")
            }
            return port
        }

        fun resolveSshEndpoint(cfg: TunnelConfig): T3SshEndpoint? {
            if (cfg.t3SshHost.isNotBlank() && cfg.t3SshUser.isNotBlank()) {
                val port = if (cfg.t3SshPort in 1..65535) cfg.t3SshPort else 22
                return T3SshEndpoint(
                    host = cfg.t3SshHost.trim(),
                    port = port,
                    user = cfg.t3SshUser.trim(),
                    sourceLabel = "T3 独立主机"
                )
            }
            if (cfg.jumpHost.isNotBlank() && cfg.jumpUser.isNotBlank()) {
                return T3SshEndpoint(
                    host = cfg.jumpHost.trim(),
                    port = cfg.jumpPort.coerceIn(1, 65535),
                    user = cfg.jumpUser.trim(),
                    sourceLabel = "复用跳板机"
                )
            }
            if (cfg.targetHost.isNotBlank() && cfg.targetUser.isNotBlank()) {
                return T3SshEndpoint(
                    host = cfg.targetHost.trim(),
                    port = cfg.targetPort.coerceIn(1, 65535),
                    user = cfg.targetUser.trim(),
                    sourceLabel = "复用目标主机"
                )
            }
            return null
        }

        fun formatPortSummary(rules: List<T3PortForwardRule>): String {
            if (rules.isEmpty()) return ""
            return rules.joinToString(" · ") { ":${it.localPort}" }
        }

        fun formatForwardsText(rules: List<T3PortForwardRule>): String {
            return rules.joinToString(",") { r ->
                if (r.remoteHost == "127.0.0.1") "${r.localPort}:${r.remotePort}"
                else "${r.localPort}:${r.remoteHost}:${r.remotePort}"
            }
        }

        internal fun classifyForwardError(localPort: Int, err: Throwable): String {
            val msg = err.message.orEmpty()
            val lower = msg.lowercase(Locale.US)
            return if (lower.contains("address already in use") || lower.contains("bind")) {
                "本地端口 $localPort 已被占用（若 Termux 正运行 t3go，请先停止它）"
            } else {
                "端口 $localPort 转发失败：${msg.ifBlank { err.javaClass.simpleName }}"
            }
        }

        internal fun shouldResetSnapshotOnDestroy(phase: TunnelPhase): Boolean {
            return phase == TunnelPhase.CONNECTED || phase == TunnelPhase.CONNECTING
        }

        internal fun formatWaitForVpnStatus(
            host: String,
            vpnLabel: String,
            autoStoppedFlClash: Boolean
        ): String {
            val header = if (autoStoppedFlClash) {
                "已自动关闭 FlClash，等待${vpnLabel}连通…"
            } else {
                "内网主机 $host 暂不可达，等待${vpnLabel}连通…"
            }
            return "$header\n右上下滑点「${vpnLabel}」快捷开关，或点下方打开${vpnLabel}（连上自动进 T3）"
        }

        internal fun classifyIntranetProbeFailure(
            host: String,
            err: Throwable,
            vpnActive: Boolean
        ): T3ProbeFailure {
            val isPrivate = VpnHelper.isPrivateOrIntranetHost(host)
            val msg = err.message.orEmpty()
            val lower = msg.lowercase(Locale.US)
            val isRefused = err is ConnectException || lower.contains("connection refused") || lower.contains("econnrefused")
            val isReachabilityErr = err is SocketTimeoutException ||
                err is NoRouteToHostException ||
                err is UnknownHostException ||
                lower.contains("timed out") ||
                lower.contains("timeout") ||
                lower.contains("unreachable") ||
                lower.contains("no route") ||
                lower.contains("enetunreach") ||
                lower.contains("ehostunreach")
            if (!isPrivate) {
                return T3ProbeFailure(
                    needsIntranetVpn = false,
                    message = "无法连接 $host：${msg.ifBlank { err.javaClass.simpleName }}"
                )
            }
            return when {
                isRefused && vpnActive -> T3ProbeFailure(
                    needsIntranetVpn = true,
                    message = "内网主机 $host 连接被拒绝（当前可能正连接代理 VPN，与内网 VPN 互斥）"
                )
                isRefused -> T3ProbeFailure(
                    needsIntranetVpn = true,
                    message = "内网主机 $host 连接被拒绝，请确认已开启内网 VPN 且 SSH 服务正常"
                )
                isReachabilityErr && vpnActive -> T3ProbeFailure(
                    needsIntranetVpn = true,
                    message = "内网主机 $host 暂不可达（当前可能正连接代理 VPN，需切至内网 VPN）"
                )
                isReachabilityErr -> T3ProbeFailure(
                    needsIntranetVpn = true,
                    message = "内网主机 $host 暂不可达，请先开启内网 VPN"
                )
                else -> T3ProbeFailure(
                    needsIntranetVpn = true,
                    message = "内网主机 $host 暂不可达（${msg.ifBlank { err.javaClass.simpleName }}），请检查内网 VPN"
                )
            }
        }

        @Synchronized
        private fun publish(
            phase: TunnelPhase? = null,
            message: String? = null,
            endpointLabel: String? = null,
            activeRules: List<T3PortForwardRule>? = null,
            logLine: String? = null,
            needsIntranetVpn: Boolean? = null,
            vpnActiveAtFailure: Boolean? = null,
            waitingForVpn: Boolean? = null,
            waitingVpnLabel: String? = null
        ) {
            if (!logLine.isNullOrBlank()) {
                val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
                if (logRing.size >= 50) logRing.removeFirst()
                logRing.addLast("[$ts] $logLine")
            }
            snapshot = snapshot.copy(
                phase = phase ?: snapshot.phase,
                message = message ?: snapshot.message,
                endpointLabel = endpointLabel ?: snapshot.endpointLabel,
                activeRules = activeRules ?: snapshot.activeRules,
                logs = logRing.toList(),
                needsIntranetVpn = needsIntranetVpn ?: snapshot.needsIntranetVpn,
                vpnActiveAtFailure = vpnActiveAtFailure ?: snapshot.vpnActiveAtFailure,
                waitingForVpn = waitingForVpn ?: snapshot.waitingForVpn,
                waitingVpnLabel = waitingVpnLabel ?: snapshot.waitingVpnLabel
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
    private val probeExecutor = Executors.newSingleThreadExecutor()
    private val teardownExecutor = Executors.newCachedThreadPool()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val ioTracker = TunnelIoTracker()

    @Volatile
    private var sshSession: Session? = null

    @Volatile
    private var currentWorkFuture: Future<*>? = null

    @Volatile
    private var watchdogFuture: ScheduledFuture<*>? = null

    @Volatile
    private var reconnectFuture: ScheduledFuture<*>? = null

    @Volatile
    private var reconnectAttempts: Int = 0

    @Volatile
    private var autoLaunchT3OnConnected: Boolean = false

    @Volatile
    private var isForegroundActive: Boolean = false

    @Volatile
    private var destroyed: Boolean = false

    private val vpnWaitLock = Any()

    @Volatile
    private var vpnWaitCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var vpnWaitPollFuture: ScheduledFuture<*>? = null

    @Volatile
    private var vpnWaitTimeoutFuture: ScheduledFuture<*>? = null

    private val vpnWaitProbeInFlight = AtomicBoolean(false)
    private val vpnWaitConnectTriggered = AtomicBoolean(false)
    private val vpnWaitGeneration = AtomicLong(0L)

    override fun onCreate() {
        super.onCreate()
        destroyed = false
        activeInstance = this
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun isGenerationCurrent(gen: Long): Boolean {
        return !destroyed && !manualStopRequested && ioTracker.isCurrent(gen)
    }

    private fun dispatchTeardownBefore(minKeepGen: Long) {
        try {
            teardownExecutor.execute {
                ioTracker.abortIoBefore(minKeepGen)
            }
        } catch (_: Throwable) {
        }
    }

    private fun submitConnectTask(gen: Long, isReconnect: Boolean) {
        try {
            currentWorkFuture = executor.submit {
                connectFlow(gen = gen, isReconnect = isReconnect)
            }
        } catch (_: Throwable) {
        }
    }

    internal fun requestImmediateStop(reason: String, stopServiceSelf: Boolean = true) {
        manualStopRequested = true
        autoLaunchT3OnConnected = false
        val stopGen = ioTracker.invalidate()
        cancelVpnWait()
        watchdogFuture?.cancel(true)
        watchdogFuture = null
        reconnectFuture?.cancel(true)
        reconnectFuture = null
        currentWorkFuture?.cancel(true)
        currentWorkFuture = null
        sshSession = null
        isForegroundActive = false
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        cancelNotification(this)
        if (snapshot.phase != TunnelPhase.DISCONNECTED || snapshot.message != reason || snapshot.waitingForVpn) {
            publish(
                phase = TunnelPhase.DISCONNECTED,
                message = reason,
                activeRules = emptyList(),
                logLine = reason,
                needsIntranetVpn = false,
                vpnActiveAtFailure = false,
                waitingForVpn = false,
                waitingVpnLabel = ""
            )
        }
        dispatchTeardownBefore(stopGen)
        if (stopServiceSelf) {
            try {
                stopSelf()
            } catch (_: Throwable) {
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                commandSeq.incrementAndGet()
                requestImmediateStop("已手动断开 T3 隧道", stopServiceSelf = true)
            }
            ACTION_WAIT_VPN -> {
                val seq = intent.getLongExtra(EXTRA_COMMAND_SEQ, 0L)
                if (!shouldAcceptCommandSeq(seq, commandSeq.get())) {
                    promoteForeground("正在停止 T3 隧道…")
                    requestImmediateStop("已手动断开 T3 隧道", stopServiceSelf = true)
                    return START_NOT_STICKY
                }
                manualStopRequested = false
                reconnectAttempts = 0
                val vpnLabel = intent.getStringExtra(EXTRA_VPN_LABEL)?.trim().orEmpty().ifEmpty { "内网 VPN" }
                autoLaunchT3OnConnected = intent.getBooleanExtra(EXTRA_AUTO_LAUNCH_T3, true)
                cancelVpnWait()
                watchdogFuture?.cancel(true)
                watchdogFuture = null
                reconnectFuture?.cancel(true)
                reconnectFuture = null
                val gen = ioTracker.beginGeneration()
                currentWorkFuture?.cancel(true)
                sshSession = null
                dispatchTeardownBefore(gen)
                promoteForeground("等待 $vpnLabel 连通后自动建立 T3 隧道…")
                try {
                    currentWorkFuture = executor.submit {
                        beginWaitForVpnFlow(gen = gen, vpnLabel = vpnLabel)
                    }
                } catch (_: Throwable) {
                }
            }
            ACTION_START -> {
                val seq = intent.getLongExtra(EXTRA_COMMAND_SEQ, 0L)
                if (!shouldAcceptCommandSeq(seq, commandSeq.get())) {
                    promoteForeground("正在停止 T3 隧道…")
                    requestImmediateStop("已手动断开 T3 隧道", stopServiceSelf = true)
                    return START_NOT_STICKY
                }
                val existing = sshSession
                if (!manualStopRequested && existing != null && existing.isConnected && snapshot.phase == TunnelPhase.CONNECTED) {
                    promoteForeground("已连接 · ${formatPortSummary(snapshot.activeRules)}")
                    return START_NOT_STICKY
                }
                manualStopRequested = false
                autoLaunchT3OnConnected = false
                reconnectAttempts = 0
                cancelVpnWait()
                watchdogFuture?.cancel(true)
                watchdogFuture = null
                reconnectFuture?.cancel(true)
                reconnectFuture = null
                val gen = ioTracker.beginGeneration()
                currentWorkFuture?.cancel(true)
                sshSession = null
                dispatchTeardownBefore(gen)
                promoteForeground("正在建立 T3 SSH 隧道…")
                submitConnectTask(gen = gen, isReconnect = false)
            }
            else -> {
                if (!isForegroundActive && snapshot.phase != TunnelPhase.CONNECTED) {
                    cancelNotification(this)
                    stopSelf(startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        if (activeInstance === this) {
            activeInstance = null
        }
        manualStopRequested = true
        autoLaunchT3OnConnected = false
        val endGen = ioTracker.invalidate()
        cancelVpnWait()
        watchdogFuture?.cancel(true)
        watchdogFuture = null
        reconnectFuture?.cancel(true)
        reconnectFuture = null
        currentWorkFuture?.cancel(true)
        currentWorkFuture = null
        sshSession = null
        isForegroundActive = false
        cancelNotification(this)
        if (shouldResetSnapshotOnDestroy(snapshot.phase) || snapshot.waitingForVpn) {
            publish(
                phase = TunnelPhase.DISCONNECTED,
                message = "T3 隧道服务已停止",
                activeRules = emptyList(),
                logLine = "T3 隧道服务已停止",
                needsIntranetVpn = false,
                vpnActiveAtFailure = false,
                waitingForVpn = false,
                waitingVpnLabel = ""
            )
        }
        dispatchTeardownBefore(endGen)
        executor.shutdownNow()
        probeExecutor.shutdownNow()
        scheduler.shutdownNow()
        teardownExecutor.shutdown()
        super.onDestroy()
    }

    private fun promoteForeground(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        isForegroundActive = true
    }

    private fun updateNotificationIfCurrent(gen: Long, text: String) {
        if (!isGenerationCurrent(gen) || !isForegroundActive) return
        try {
            val nm = getSystemService(NotificationManager::class.java)
            if (isGenerationCurrent(gen) && isForegroundActive) {
                nm?.notify(NOTIF_ID, buildNotification(text))
            }
        } catch (_: Throwable) {
        }
    }

    private fun finishAndStopService(gen: Long) {
        if (!ioTracker.isCurrent(gen)) return
        isForegroundActive = false
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        cancelNotification(this)
        try {
            stopSelf()
        } catch (_: Throwable) {
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val t3LaunchIntent = try {
            packageManager.getLaunchIntentForPackage(T3_PACKAGE_NAME)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
        } catch (_: Throwable) {
            null
        }
        val mainIntent = Intent(this, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_STAY_ON_CONFIG, true)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val tapIntent = if (snapshot.phase == TunnelPhase.CONNECTED && t3LaunchIntent != null) {
            t3LaunchIntent
        } else {
            mainIntent
        }
        val tapPending = PendingIntent.getActivity(
            this,
            10,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, TunnelActionReceiver::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getBroadcast(
            this,
            11,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("T3 Code · SSH 隧道")
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_hakimi_stat)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(tapPending)
        if (t3LaunchIntent != null) {
            val openT3Pending = PendingIntent.getActivity(
                this,
                12,
                t3LaunchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, "打开 T3", openT3Pending)
        }
        builder.addAction(0, if (snapshot.waitingForVpn) "取消等待" else "断开", stopPending)
        return builder.build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "T3 Code SSH 隧道保活",
                NotificationManager.IMPORTANCE_LOW
            )
            ch.description = "保持 T3 Code 本地端口转发隧道独立运行，点击断开即可彻底关闭"
            nm?.createNotificationChannel(ch)
        }
    }

    private fun cancelVpnWait() {
        synchronized(vpnWaitLock) {
            vpnWaitGeneration.incrementAndGet()
            vpnWaitPollFuture?.cancel(true)
            vpnWaitPollFuture = null
            vpnWaitTimeoutFuture?.cancel(true)
            vpnWaitTimeoutFuture = null
            val cb = vpnWaitCallback
            vpnWaitCallback = null
            if (cb != null) {
                try {
                    getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
                } catch (_: Throwable) {
                }
            }
            vpnWaitProbeInFlight.set(false)
        }
    }

    private fun tcpProbeReachable(gen: Long, host: String, port: Int, timeoutMs: Int): Throwable? {
        if (!isGenerationCurrent(gen)) return IOException("Probe cancelled")
        val sock = Socket()
        if (!ioTracker.trackSocket(gen, sock)) return IOException("Probe cancelled")
        return try {
            sock.connect(InetSocketAddress(host, port), timeoutMs)
            null
        } catch (e: Throwable) {
            e
        } finally {
            ioTracker.untrackSocket(sock)
            TunnelIoTracker.closeQuietly(sock)
        }
    }

    private fun beginWaitForVpnFlow(gen: Long, vpnLabel: String, autoStoppedFlClash: Boolean = false) {
        if (!isGenerationCurrent(gen)) return
        cancelVpnWait()
        watchdogFuture?.cancel(true)
        watchdogFuture = null
        reconnectFuture?.cancel(true)
        reconnectFuture = null
        sshSession = null

        val cfg = ConfigStore(this).load()
        val endpoint = resolveSshEndpoint(cfg)
        if (endpoint == null) {
            disconnectInternal(gen, "请先填写跳板机（或 T3 独立 SSH 主机）地址与用户名", isError = true)
            finishAndStopService(gen)
            return
        }

        val epLabel = "${endpoint.user}@${endpoint.host}:${endpoint.port}"
        val waitMsg = formatWaitForVpnStatus(endpoint.host, vpnLabel, autoStoppedFlClash)
        val notifMsg = if (autoStoppedFlClash) {
            "已关 FlClash，等待 $vpnLabel 连通后自动启动 T3…"
        } else {
            "等待 $vpnLabel 连通后自动启动 T3…"
        }
        publish(
            phase = TunnelPhase.CONNECTING,
            message = waitMsg,
            endpointLabel = epLabel,
            activeRules = emptyList(),
            logLine = "已开启 $vpnLabel 联动监听，等待 ${endpoint.host}:${endpoint.port} 可达…",
            needsIntranetVpn = true,
            vpnActiveAtFailure = false,
            waitingForVpn = true,
            waitingVpnLabel = vpnLabel
        )
        updateNotificationIfCurrent(gen, notifMsg)

        val myGen = synchronized(vpnWaitLock) {
            if (!isGenerationCurrent(gen)) return
            vpnWaitConnectTriggered.set(false)
            vpnWaitProbeInFlight.set(false)
            vpnWaitGeneration.incrementAndGet()
        }

        fun triggerProbe(triggerSource: String) {
            if (!isGenerationCurrent(gen) || vpnWaitGeneration.get() != myGen || vpnWaitConnectTriggered.get()) return
            if (!vpnWaitProbeInFlight.compareAndSet(false, true)) return
            try {
                probeExecutor.execute {
                    try {
                        if (!isGenerationCurrent(gen) || vpnWaitGeneration.get() != myGen || vpnWaitConnectTriggered.get()) {
                            return@execute
                        }
                        val err = tcpProbeReachable(gen, endpoint.host, endpoint.port, VPN_WAIT_PROBE_TIMEOUT_MS)
                        if (err == null &&
                            isGenerationCurrent(gen) &&
                            vpnWaitGeneration.get() == myGen &&
                            vpnWaitConnectTriggered.compareAndSet(false, true)
                        ) {
                            cancelVpnWait()
                            publish(
                                logLine = "检测到 ${endpoint.host}:${endpoint.port} 已可达（$triggerSource），自动建立 T3 隧道…",
                                waitingForVpn = false,
                                waitingVpnLabel = ""
                            )
                            submitConnectTask(gen = gen, isReconnect = false)
                        }
                    } finally {
                        vpnWaitProbeInFlight.set(false)
                    }
                }
            } catch (_: Throwable) {
                vpnWaitProbeInFlight.set(false)
            }
        }

        synchronized(vpnWaitLock) {
            if (!isGenerationCurrent(gen) || vpnWaitGeneration.get() != myGen) return
            try {
                val cm = getSystemService(ConnectivityManager::class.java)
                if (cm != null) {
                    val req = NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                        .build()
                    val cb = object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) {
                            triggerProbe("VPN 上线")
                        }

                        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                            triggerProbe("VPN 路由就绪")
                        }
                    }
                    cm.registerNetworkCallback(req, cb)
                    vpnWaitCallback = cb
                }
            } catch (_: Throwable) {
            }

            vpnWaitPollFuture = scheduler.scheduleWithFixedDelay(
                { triggerProbe("定时探测") },
                VPN_WAIT_POLL_INTERVAL_SEC,
                VPN_WAIT_POLL_INTERVAL_SEC,
                TimeUnit.SECONDS
            )
            vpnWaitTimeoutFuture = scheduler.schedule(
                {
                    if (isGenerationCurrent(gen) && vpnWaitGeneration.get() == myGen && !vpnWaitConnectTriggered.get()) {
                        autoLaunchT3OnConnected = false
                        cancelVpnWait()
                        disconnectInternal(
                            gen = gen,
                            reason = "等待 $vpnLabel 超时，请确认内网 VPN 已连接后重试",
                            isError = true,
                            needsIntranetVpn = true,
                            vpnActiveAtFailure = FlClashAutoStarter.isVpnActive(this)
                        )
                        finishAndStopService(gen)
                    }
                },
                VPN_WAIT_TIMEOUT_SEC,
                TimeUnit.SECONDS
            )
        }
    }

    private fun disconnectInternal(
        gen: Long,
        reason: String,
        isError: Boolean = false,
        needsIntranetVpn: Boolean = false,
        vpnActiveAtFailure: Boolean = false
    ) {
        if (!ioTracker.isCurrent(gen)) return
        watchdogFuture?.cancel(true)
        watchdogFuture = null
        reconnectFuture?.cancel(true)
        reconnectFuture = null
        val s = sshSession
        sshSession = null
        if (s != null) {
            ioTracker.untrackSession(s)
            TunnelIoTracker.disconnectQuietly(s)
        }
        publish(
            phase = if (isError) TunnelPhase.ERROR else TunnelPhase.DISCONNECTED,
            message = reason,
            activeRules = emptyList(),
            logLine = reason,
            needsIntranetVpn = needsIntranetVpn,
            vpnActiveAtFailure = vpnActiveAtFailure,
            waitingForVpn = false,
            waitingVpnLabel = ""
        )
    }

    private fun connectFlow(gen: Long, isReconnect: Boolean) {
        if (!isGenerationCurrent(gen)) return
        cancelVpnWait()
        watchdogFuture?.cancel(true)
        watchdogFuture = null
        reconnectFuture?.cancel(true)
        reconnectFuture = null
        val prev = sshSession
        sshSession = null
        if (prev != null) {
            ioTracker.untrackSession(prev)
            TunnelIoTracker.disconnectQuietly(prev)
        }

        val cfg = ConfigStore(this).load()
        if (cfg.privateKeyPem.isBlank()) {
            disconnectInternal(gen, "请先在「远程 SSH」里生成或导入 Ed25519 私钥", isError = true)
            finishAndStopService(gen)
            return
        }
        val endpoint = resolveSshEndpoint(cfg)
        if (endpoint == null) {
            disconnectInternal(gen, "请先填写跳板机（或 T3 独立 SSH 主机）地址与用户名", isError = true)
            finishAndStopService(gen)
            return
        }
        val rules = try {
            parsePortForwards(cfg.t3Forwards)
        } catch (e: Throwable) {
            disconnectInternal(gen, e.message ?: "T3 端口转发配置无效", isError = true)
            finishAndStopService(gen)
            return
        }

        val epLabel = "${endpoint.user}@${endpoint.host}:${endpoint.port}"
        val connectingMsg = if (isReconnect) {
            "正在重连 $epLabel（$reconnectAttempts/$MAX_RECONNECT_ATTEMPTS）…"
        } else {
            "正在连接 $epLabel…"
        }
        publish(
            phase = TunnelPhase.CONNECTING,
            message = connectingMsg,
            endpointLabel = epLabel,
            activeRules = emptyList(),
            logLine = "${if (isReconnect) "自动重连 ($reconnectAttempts/$MAX_RECONNECT_ATTEMPTS)" else "启动 T3 隧道"} (${endpoint.sourceLabel}) -> $epLabel",
            needsIntranetVpn = false,
            vpnActiveAtFailure = false,
            waitingForVpn = false,
            waitingVpnLabel = ""
        )
        updateNotificationIfCurrent(gen, connectingMsg)

        if (VpnHelper.isPrivateOrIntranetHost(endpoint.host)) {
            if (isReconnect) {
                val probeErr = tcpProbeReachable(gen, endpoint.host, endpoint.port, INTRANET_PROBE_TIMEOUT_MS)
                if (!isGenerationCurrent(gen)) return
                if (probeErr != null) {
                    handleReconnectFailure(gen, endpoint.host, probeErr)
                    return
                }
            } else {
                var probeErr = tcpProbeReachable(gen, endpoint.host, endpoint.port, INTRANET_PROBE_TIMEOUT_MS)
                if (!isGenerationCurrent(gen)) return
                if (probeErr != null) {
                    var stoppedFlClash = false
                    if (FlClashAutoStarter.isVpnActive(this) && FlClashAutoStarter.isFlClashInstalled(this)) {
                        val stopMsg = "内网暂不可达，正在自动关闭 FlClash…"
                        publish(
                            phase = TunnelPhase.CONNECTING,
                            message = stopMsg,
                            logLine = "检测到代理 VPN 占用，自动静默关闭 FlClash"
                        )
                        updateNotificationIfCurrent(gen, stopMsg)
                        stoppedFlClash = FlClashAutoStarter.stopSilentlyAndWaitDown(this, maxWaitMs = 2_000L)
                        if (!isGenerationCurrent(gen)) return
                        if (stoppedFlClash) {
                            publish(logLine = "FlClash 已静默关闭，重新探测 ${endpoint.host}:${endpoint.port}…")
                            probeErr = tcpProbeReachable(gen, endpoint.host, endpoint.port, VPN_WAIT_PROBE_TIMEOUT_MS)
                            if (!isGenerationCurrent(gen)) return
                        }
                    }
                    if (probeErr != null) {
                        val vpnActive = FlClashAutoStarter.isVpnActive(this)
                        val failure = classifyIntranetProbeFailure(endpoint.host, probeErr, vpnActive)
                        val allowAutoWait = !cfg.t3VpnPackage.equals(VpnHelper.VPN_PREF_NONE, ignoreCase = true)
                        if (failure.needsIntranetVpn && allowAutoWait) {
                            val preferredVpn = VpnHelper.resolvePreferredIntranetVpn(this, cfg.t3VpnPackage, endpoint.host)
                            val vpnLabel = preferredVpn?.label ?: "内网 VPN"
                            autoLaunchT3OnConnected = true
                            beginWaitForVpnFlow(gen = gen, vpnLabel = vpnLabel, autoStoppedFlClash = stoppedFlClash)
                            return
                        }
                        autoLaunchT3OnConnected = false
                        disconnectInternal(
                            gen = gen,
                            reason = failure.message,
                            isError = true,
                            needsIntranetVpn = failure.needsIntranetVpn,
                            vpnActiveAtFailure = vpnActive
                        )
                        finishAndStopService(gen)
                        return
                    }
                }
            }
        }

        var localSession: Session? = null
        try {
            KeyGenUtil.ensureBouncyCastleAndJsch()
            val jsch = JSch()
            val privBytes = cfg.privateKeyPem.toByteArray(Charsets.UTF_8)
            val passBytes = if (cfg.passphrase.isNotEmpty()) cfg.passphrase.toByteArray(Charsets.UTF_8) else null
            jsch.addIdentity("hakimi-t3-key", privBytes, null, passBytes)

            val sshProps = Properties().apply {
                put("StrictHostKeyChecking", "no")
                put("PreferredAuthentications", "publickey")
                put("Compression", "none")
            }

            val connectSocketFactory = ioTracker.createConnectSocketFactory(gen, SSH_CONNECT_TIMEOUT_MS)
            val session = jsch.getSession(endpoint.user, endpoint.host, endpoint.port).apply {
                setConfig(sshProps)
                setSocketFactory(connectSocketFactory)
                serverAliveInterval = 20_000
                serverAliveCountMax = 3
            }
            localSession = session
            if (!ioTracker.trackSession(gen, session)) {
                return
            }
            sshSession = session
            try {
                session.connect(SSH_CONNECT_TIMEOUT_MS)
            } finally {
                connectSocketFactory.releaseConnectSockets()
            }
            if (!isGenerationCurrent(gen)) {
                ioTracker.untrackSession(session)
                TunnelIoTracker.disconnectQuietly(session)
                if (sshSession === session) sshSession = null
                return
            }

            for (rule in rules) {
                if (!isGenerationCurrent(gen)) {
                    ioTracker.untrackSession(session)
                    TunnelIoTracker.disconnectQuietly(session)
                    if (sshSession === session) sshSession = null
                    return
                }
                try {
                    session.setPortForwardingL("127.0.0.1", rule.localPort, rule.remoteHost, rule.remotePort)
                    publish(logLine = "转发就绪 127.0.0.1:${rule.localPort} -> ${rule.remoteHost}:${rule.remotePort}")
                } catch (e: Throwable) {
                    val friendly = classifyForwardError(rule.localPort, e)
                    ioTracker.untrackSession(session)
                    TunnelIoTracker.disconnectQuietly(session)
                    if (sshSession === session) sshSession = null
                    disconnectInternal(gen, friendly, isError = true)
                    finishAndStopService(gen)
                    return
                }
            }

            if (!isGenerationCurrent(gen)) {
                ioTracker.untrackSession(session)
                TunnelIoTracker.disconnectQuietly(session)
                if (sshSession === session) sshSession = null
                return
            }

            reconnectAttempts = 0
            val shouldAutoLaunch = autoLaunchT3OnConnected
            autoLaunchT3OnConnected = false
            val summary = formatPortSummary(rules)
            val connectedMsg = "已连接 · $summary"
            publish(
                phase = TunnelPhase.CONNECTED,
                message = connectedMsg,
                endpointLabel = epLabel,
                activeRules = rules,
                logLine = "T3 隧道已连通（${rules.size} 条转发）",
                needsIntranetVpn = false,
                vpnActiveAtFailure = false,
                waitingForVpn = false,
                waitingVpnLabel = ""
            )
            updateNotificationIfCurrent(gen, if (shouldAutoLaunch) "$connectedMsg（点击打开 T3）" else connectedMsg)
            startWatchdog(gen, session, endpoint.host)
            if (shouldAutoLaunch && isGenerationCurrent(gen)) {
                val launched = launchT3App(this)
                publish(logLine = if (launched) "内网已连通，已自动拉起 T3 Code" else "内网已连通，请点通知栏打开 T3 Code")
            }
        } catch (e: Throwable) {
            if (localSession != null) {
                ioTracker.untrackSession(localSession)
                TunnelIoTracker.disconnectQuietly(localSession)
                if (sshSession === localSession) sshSession = null
            }
            if (!isGenerationCurrent(gen)) return
            if (isReconnect) {
                handleReconnectFailure(gen, endpoint.host, e)
            } else {
                autoLaunchT3OnConnected = false
                val errMsg = e.message?.trim().takeUnless { it.isNullOrEmpty() } ?: e.javaClass.simpleName
                val vpnActive = FlClashAutoStarter.isVpnActive(this)
                val looksUnreachable = looksLikeIntranetUnreachable(endpoint.host, e)
                val reason = if (looksUnreachable) {
                    classifyIntranetProbeFailure(endpoint.host, e, vpnActive).message
                } else {
                    "T3 隧道连接失败：$errMsg"
                }
                disconnectInternal(
                    gen = gen,
                    reason = reason,
                    isError = true,
                    needsIntranetVpn = looksUnreachable,
                    vpnActiveAtFailure = vpnActive
                )
                finishAndStopService(gen)
            }
        }
    }

    private fun handleReconnectFailure(gen: Long, endpointHost: String, err: Throwable) {
        if (!isGenerationCurrent(gen)) return
        val errMsg = err.message?.trim().takeUnless { it.isNullOrEmpty() } ?: err.javaClass.simpleName
        if (isNonRetryableSshError(err)) {
            autoLaunchT3OnConnected = false
            disconnectInternal(
                gen = gen,
                reason = "T3 隧道鉴权失败，已停止自动重连：$errMsg",
                isError = true
            )
            finishAndStopService(gen)
            return
        }
        scheduleReconnect(gen, "重连失败：$errMsg", endpointHost = endpointHost, lastError = err)
    }

    private fun startWatchdog(gen: Long, session: Session, endpointHost: String) {
        watchdogFuture?.cancel(true)
        watchdogFuture = scheduler.scheduleWithFixedDelay(
            {
                if (!isGenerationCurrent(gen)) return@scheduleWithFixedDelay
                if (sshSession !== session || !session.isConnected) {
                    watchdogFuture?.cancel(false)
                    watchdogFuture = null
                    scheduleReconnect(gen, "T3 隧道连接已断开", endpointHost = endpointHost, lastError = null)
                }
            },
            WATCHDOG_INTERVAL_SEC,
            WATCHDOG_INTERVAL_SEC,
            TimeUnit.SECONDS
        )
    }

    private fun scheduleReconnect(
        gen: Long,
        reason: String,
        endpointHost: String,
        lastError: Throwable?
    ) {
        if (!isGenerationCurrent(gen)) return
        val nextAttempt = reconnectAttempts + 1
        val delaySec = computeReconnectDelaySec(nextAttempt)
        if (delaySec == null || isNonRetryableSshError(lastError)) {
            autoLaunchT3OnConnected = false
            val vpnActive = FlClashAutoStarter.isVpnActive(this)
            val looksUnreachable = looksLikeIntranetUnreachable(endpointHost, lastError)
            val finalReason = if (looksUnreachable && lastError != null) {
                "T3 隧道已断开且重连失败（已尝试 $MAX_RECONNECT_ATTEMPTS 次），已自动停止：${classifyIntranetProbeFailure(endpointHost, lastError, vpnActive).message}"
            } else {
                "T3 隧道多次重连失败（已尝试 $MAX_RECONNECT_ATTEMPTS 次），已自动停止：$reason"
            }
            disconnectInternal(
                gen = gen,
                reason = finalReason,
                isError = true,
                needsIntranetVpn = looksUnreachable,
                vpnActiveAtFailure = vpnActive
            )
            finishAndStopService(gen)
            return
        }
        reconnectAttempts = nextAttempt
        val msg = "$reason，${delaySec}秒后自动重连（$nextAttempt/$MAX_RECONNECT_ATTEMPTS）…"
        publish(
            phase = TunnelPhase.CONNECTING,
            message = msg,
            activeRules = emptyList(),
            logLine = msg
        )
        updateNotificationIfCurrent(gen, msg)
        reconnectFuture?.cancel(true)
        reconnectFuture = scheduler.schedule(
            {
                if (isGenerationCurrent(gen)) {
                    submitConnectTask(gen = gen, isReconnect = true)
                }
            },
            delaySec,
            TimeUnit.SECONDS
        )
    }
}
