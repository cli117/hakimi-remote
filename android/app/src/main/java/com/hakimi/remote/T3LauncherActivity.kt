package com.hakimi.remote

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.google.android.material.button.MaterialButton

class T3LauncherActivity : AppCompatActivity() {

    companion object {
        const val ACTION_LAUNCH_T3 = "com.hakimi.remote.action.LAUNCH_T3"
        const val SHORTCUT_ID_LAUNCH_T3 = "launch_t3_tunnel"

        fun requestPinDesktopShortcut(context: Context): Pair<Boolean, String> {
            if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) {
                return Pair(false, "当前桌面不支持固定快捷方式，可长按「哈基米」图标将「启动 T3」拖到桌面")
            }
            val launchIntent = Intent(context, T3LauncherActivity::class.java).apply {
                action = ACTION_LAUNCH_T3
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val info = ShortcutInfoCompat.Builder(context, SHORTCUT_ID_LAUNCH_T3)
                .setShortLabel(context.getString(R.string.shortcut_t3_short))
                .setLongLabel(context.getString(R.string.shortcut_t3_long))
                .setIcon(IconCompat.createWithResource(context, R.drawable.ic_t3_shortcut))
                .setIntent(launchIntent)
                .build()
            val ok = ShortcutManagerCompat.requestPinShortcut(context, info, null)
            return if (ok) {
                Pair(true, "已请求添加「启动 T3」桌面快捷方式，若系统弹窗请点确认")
            } else {
                Pair(false, "系统拒绝添加快捷方式，请检查桌面权限或长按「哈基米」图标拖出")
            }
        }
    }

    private lateinit var tvStatus: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var btnPrimary: MaterialButton
    private lateinit var btnSecondary: MaterialButton
    private lateinit var tvConfigLink: TextView

    private var launchedT3 = false
    private var startedByThisLaunch = false
    private var pendingVpnApp: VpnAppInfo? = null

    private val t3Listener: (T3TunnelSnapshot) -> Unit = { snap ->
        runOnUiThread { handleSnapshot(snap) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Instant jump if T3 tunnel is already connected
        if (T3TunnelService.snapshot.phase == TunnelPhase.CONNECTED) {
            launchT3AndFinish()
            return
        }

        buildOverlayUi()
        startedByThisLaunch = true
        T3TunnelService.addListener(t3Listener)
        T3TunnelService.startTunnel(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val snap = T3TunnelService.snapshot
        if (snap.phase == TunnelPhase.CONNECTED) {
            launchT3AndFinish()
            return
        }
        if (snap.phase != TunnelPhase.CONNECTING || snap.waitingForVpn) {
            startedByThisLaunch = true
            T3TunnelService.startTunnel(this)
        }
    }

    override fun onDestroy() {
        T3TunnelService.removeListener(t3Listener)
        super.onDestroy()
    }

    private fun openMainConfig() {
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_STAY_ON_CONFIG, true)
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        )
        finish()
    }

    private fun buildOverlayUi() {
        val d = resources.displayMetrics.density
        val cardColor = ContextCompat.getColor(this, R.color.apple_card)
        val strokeColor = ContextCompat.getColor(this, R.color.apple_card_stroke)
        val labelColor = ContextCompat.getColor(this, R.color.apple_label)
        val subColor = ContextCompat.getColor(this, R.color.apple_label_secondary)
        val blueColor = ContextCompat.getColor(this, R.color.apple_blue)
        val subtleColor = ContextCompat.getColor(this, R.color.apple_surface_subtle)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding((24f * d).toInt(), (24f * d).toInt(), (24f * d).toInt(), (24f * d).toInt())
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((22f * d).toInt(), (20f * d).toInt(), (22f * d).toInt(), (18f * d).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 22f * d
                setColor(cardColor)
                setStroke((1f * d).toInt().coerceAtLeast(1), strokeColor)
            }
            elevation = 10f * d
            layoutParams = LinearLayout.LayoutParams((320f * d).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
            layoutParams = LinearLayout.LayoutParams((20f * d).toInt(), (20f * d).toInt()).apply {
                marginEnd = (10f * d).toInt()
            }
        }
        val tvTitle = TextView(this).apply {
            text = "启动 T3 Code"
            textSize = 16.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(labelColor)
        }
        titleRow.addView(progressBar)
        titleRow.addView(tvTitle)
        card.addView(titleRow)

        tvStatus = TextView(this).apply {
            text = "正在建立 SSH 隧道…"
            textSize = 13.5f
            setTextColor(subColor)
            setPadding(0, (10f * d).toInt(), 0, (16f * d).toInt())
        }
        card.addView(tvStatus)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btnSecondary = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = "取消"
            textSize = 13.5f
            setTextColor(labelColor)
            backgroundTintList = ColorStateList.valueOf(subtleColor)
            cornerRadius = (12f * d).toInt()
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                (40f * d).toInt()
            )
            setOnClickListener {
                if (startedByThisLaunch && T3TunnelService.snapshot.phase == TunnelPhase.CONNECTING) {
                    T3TunnelService.stopTunnel(this@T3LauncherActivity)
                }
                finish()
            }
        }
        btnPrimary = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = "打开配置"
            textSize = 13.5f
            setTextColor(0xFFFFFFFF.toInt())
            backgroundTintList = ColorStateList.valueOf(blueColor)
            cornerRadius = (12f * d).toInt()
            insetTop = 0
            insetBottom = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                (40f * d).toInt()
            ).apply {
                marginStart = (10f * d).toInt()
            }
            setOnClickListener {
                val vpnApp = pendingVpnApp
                if (vpnApp != null) {
                    if (FlClashAutoStarter.isVpnActive(this@T3LauncherActivity)) {
                        FlClashAutoStarter.stopSilentlyAsync(this@T3LauncherActivity)
                    }
                    if (!T3TunnelService.snapshot.waitingForVpn) {
                        T3TunnelService.startWaitingForVpn(
                            context = this@T3LauncherActivity,
                            vpnLabel = vpnApp.label,
                            autoLaunchT3 = true
                        )
                    }
                    val ok = VpnHelper.launchVpnApp(this@T3LauncherActivity, vpnApp.packageName)
                    if (!ok) {
                        T3TunnelService.stopTunnel(this@T3LauncherActivity)
                        Toast.makeText(this@T3LauncherActivity, "无法打开 ${vpnApp.label}", Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                    Toast.makeText(
                        this@T3LauncherActivity,
                        "请在 ${vpnApp.label} 中连接内网，连通后将自动启动 T3",
                        Toast.LENGTH_LONG
                    ).show()
                    finish()
                } else {
                    openMainConfig()
                }
            }
        }
        btnRow.addView(btnSecondary)
        btnRow.addView(btnPrimary)
        card.addView(btnRow)

        tvConfigLink = TextView(this).apply {
            text = "修改 T3 隧道与前置 VPN 配置"
            textSize = 12.5f
            setTextColor(blueColor)
            gravity = Gravity.END
            visibility = View.GONE
            setPadding(0, (12f * d).toInt(), (2f * d).toInt(), 0)
            setOnClickListener { openMainConfig() }
        }
        card.addView(tvConfigLink)

        root.addView(card)
        setContentView(root)
    }

    private fun handleSnapshot(snap: T3TunnelSnapshot) {
        if (isFinishing || isDestroyed || launchedT3) return
        when (snap.phase) {
            TunnelPhase.CONNECTED -> {
                launchT3AndFinish()
            }
            TunnelPhase.CONNECTING -> {
                progressBar.visibility = View.VISIBLE
                tvStatus.text = snap.message.ifBlank { "正在建立 SSH 隧道…" }
                if (snap.waitingForVpn) {
                    val cfg = ConfigStore(this).load()
                    val endpoint = T3TunnelService.resolveSshEndpoint(cfg)
                    val vpnApp = if (endpoint != null) {
                        VpnHelper.resolvePreferredIntranetVpn(this, cfg.t3VpnPackage, endpoint.host)
                    } else {
                        null
                    }
                    pendingVpnApp = vpnApp
                    if (vpnApp != null) {
                        btnPrimary.text = "打开${vpnApp.label}"
                        btnPrimary.visibility = View.VISIBLE
                        tvConfigLink.visibility = View.VISIBLE
                    } else {
                        btnPrimary.visibility = View.GONE
                        tvConfigLink.visibility = View.VISIBLE
                    }
                } else {
                    pendingVpnApp = null
                    btnPrimary.visibility = View.GONE
                    tvConfigLink.visibility = View.GONE
                }
                btnSecondary.text = "取消"
            }
            TunnelPhase.ERROR -> {
                progressBar.visibility = View.GONE
                tvStatus.text = snap.message.ifBlank { "T3 隧道连接失败" }
                val cfg = ConfigStore(this).load()
                val endpoint = T3TunnelService.resolveSshEndpoint(cfg)
                val vpnApp = if (snap.needsIntranetVpn && endpoint != null) {
                    VpnHelper.resolvePreferredIntranetVpn(this, cfg.t3VpnPackage, endpoint.host)
                } else {
                    null
                }
                pendingVpnApp = vpnApp
                if (vpnApp != null) {
                    btnPrimary.text = "打开${vpnApp.label}"
                    btnPrimary.visibility = View.VISIBLE
                    tvConfigLink.visibility = View.VISIBLE
                } else {
                    btnPrimary.text = "打开配置"
                    btnPrimary.visibility = View.VISIBLE
                    tvConfigLink.visibility = View.GONE
                }
                btnSecondary.text = "关闭"
            }
            TunnelPhase.DISCONNECTED -> {
                // Waiting for startTunnel to enter CONNECTING
            }
        }
    }

    private fun launchT3AndFinish() {
        if (launchedT3) return
        launchedT3 = true
        val ok = T3TunnelService.launchT3App(this)
        if (!ok) {
            Toast.makeText(this, "T3 隧道已连通，但未检测到 T3 Code App", Toast.LENGTH_LONG).show()
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    putExtra(MainActivity.EXTRA_STAY_ON_CONFIG, true)
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
            )
        }
        finish()
    }
}
