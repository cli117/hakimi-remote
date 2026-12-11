package com.hakimi.remote

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_STAY_ON_CONFIG = "extra_stay_on_config"
        const val EXTRA_PREFER_WORKSPACE = "extra_prefer_workspace"
    }

    private lateinit var store: ConfigStore
    private lateinit var tvConnectionState: TextView
    private lateinit var tvLog: TextView
    private lateinit var tvKeyStatus: TextView
    private lateinit var btnConnect: MaterialButton
    private lateinit var btnDisconnect: MaterialButton
    private lateinit var swUseJump: MaterialSwitch
    private lateinit var swAutoStartGw: MaterialSwitch
    private lateinit var layoutJumpSection: LinearLayout
    private lateinit var etJumpHost: EditText
    private lateinit var etJumpPort: EditText
    private lateinit var etJumpUser: EditText
    private lateinit var etTargetHost: EditText
    private lateinit var etTargetPort: EditText
    private lateinit var etTargetUser: EditText
    private lateinit var etGatewayPort: EditText
    private lateinit var cardUpdateBanner: View
    private lateinit var tvUpdateBannerText: TextView

    private var autoOpenOnConnect = false
    private var stayOnConfig = false
    private var didAttemptColdReconnect = false
    private var availableRelease: ReleaseInfo? = null

    private val tunnelListener: (TunnelSnapshot) -> Unit = { snap ->
        runOnUiThread { renderSnapshot(snap) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = false
        val rootScroll = findViewById<View>(R.id.rootScroll)
        ViewCompat.setOnApplyWindowInsetsListener(rootScroll) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        store = ConfigStore(this)

        tvConnectionState = findViewById(R.id.tvConnectionState)
        tvLog = findViewById(R.id.tvLog)
        tvKeyStatus = findViewById(R.id.tvKeyStatus)
        btnConnect = findViewById(R.id.btnConnect)
        btnDisconnect = findViewById(R.id.btnDisconnect)
        swUseJump = findViewById(R.id.swUseJump)
        swAutoStartGw = findViewById(R.id.swAutoStartGw)
        layoutJumpSection = findViewById(R.id.layoutJumpSection)
        etJumpHost = findViewById(R.id.etJumpHost)
        etJumpPort = findViewById(R.id.etJumpPort)
        etJumpUser = findViewById(R.id.etJumpUser)
        etTargetHost = findViewById(R.id.etTargetHost)
        etTargetPort = findViewById(R.id.etTargetPort)
        etTargetUser = findViewById(R.id.etTargetUser)
        etGatewayPort = findViewById(R.id.etGatewayPort)
        cardUpdateBanner = findViewById(R.id.cardUpdateBanner)
        tvUpdateBannerText = findViewById(R.id.tvUpdateBannerText)
        val tvStatusSub = findViewById<TextView>(R.id.tvStatusSub)
        tvStatusSub.text = "v${BuildConfig.VERSION_NAME} · SSH 远程直连目标 Mac 哈基米.app"

        AppUpdater.cleanupCachedApks(this)

        val btnCheckUpdate = findViewById<MaterialButton>(R.id.btnCheckUpdate)
        btnCheckUpdate.setOnClickListener {
            AppUpdater.checkAndPrompt(this, silent = false)
        }
        btnCheckUpdate.setOnLongClickListener {
            showEditUpdateRepoDialog()
            true
        }
        cardUpdateBanner.setOnClickListener {
            val rel = availableRelease
            if (rel != null) {
                AppUpdater.showUpdatePromptDialog(this, rel)
            } else {
                AppUpdater.checkAndPrompt(this, silent = false)
            }
        }

        swUseJump.setOnCheckedChangeListener { _, checked ->
            layoutJumpSection.visibility = if (checked) View.VISIBLE else View.GONE
        }

        findViewById<MaterialButton>(R.id.btnGenKey).setOnClickListener { generateNewKey() }
        findViewById<MaterialButton>(R.id.btnCopyPubKey).setOnClickListener { copyPublicKey() }
        findViewById<MaterialButton>(R.id.btnImportKey).setOnClickListener { showImportKeyDialog() }
        findViewById<MaterialButton>(R.id.btnImportJson).setOnClickListener { showImportJsonDialog() }
        findViewById<MaterialButton>(R.id.btnSaveConfig).setOnClickListener {
            saveFormToStore()
            Toast.makeText(this, "配置已保存", Toast.LENGTH_SHORT).show()
        }

        btnConnect.setOnClickListener {
            stayOnConfig = false
            val curSnap = SshTunnelService.snapshot
            if (curSnap.phase == TunnelPhase.CONNECTED && curSnap.localPort > 0) {
                openWorkspace(curSnap.localPort)
                return@setOnClickListener
            }
            saveFormToStore()
            requestNotificationPermissionIfNeeded()
            autoOpenOnConnect = true
            SshTunnelService.startTunnel(this)
        }

        btnDisconnect.setOnClickListener {
            stayOnConfig = true
            autoOpenOnConnect = false
            SshTunnelService.stopTunnel(this)
        }

        stayOnConfig = intent.getBooleanExtra(EXTRA_STAY_ON_CONFIG, false)
        val initialCfg = store.load()
        populateForm(initialCfg)
        runSilentStartupUpdateCheck()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        when {
            intent.getBooleanExtra(EXTRA_STAY_ON_CONFIG, false) -> {
                stayOnConfig = true
                autoOpenOnConnect = false
            }
            intent.getBooleanExtra(EXTRA_PREFER_WORKSPACE, false) -> {
                stayOnConfig = false
            }
            intent.action == Intent.ACTION_MAIN -> {
                // Re-tapping launcher icon while already connected should resume workspace
                if (SshTunnelService.snapshot.phase == TunnelPhase.CONNECTED) {
                    stayOnConfig = false
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        AppUpdater.resumePendingInstallIfPermitted(this)
        val allowCold = !didAttemptColdReconnect
        didAttemptColdReconnect = true
        maybeAutoResumeOrConnect(store.load(), allowColdReconnect = allowCold)
    }

    private fun maybeAutoResumeOrConnect(cfg: TunnelConfig, allowColdReconnect: Boolean) {
        if (stayOnConfig) return
        val snap = SshTunnelService.snapshot
        when {
            snap.phase == TunnelPhase.CONNECTED && snap.localPort > 0 -> {
                openWorkspace(snap.localPort)
            }
            snap.phase == TunnelPhase.CONNECTING -> {
                autoOpenOnConnect = true
            }
            allowColdReconnect &&
                snap.phase == TunnelPhase.DISCONNECTED &&
                !SshTunnelService.lastDisconnectWasManual &&
                cfg.isReadyForAutoConnect() -> {
                autoOpenOnConnect = true
                SshTunnelService.startTunnel(this)
            }
        }
    }

    private fun runSilentStartupUpdateCheck() {
        AppUpdater.checkAsync(applicationContext) { result ->
            if (result is UpdateCheckResult.UpdateAvailable) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    availableRelease = result.release
                    tvUpdateBannerText.text = "发现新版本 v${result.release.versionName}（当前 v${BuildConfig.VERSION_NAME}）"
                    cardUpdateBanner.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun showEditUpdateRepoDialog() {
        val curRepo = store.load().updateRepo
        val et = EditText(this).apply {
            hint = "owner/repo（如 cli117/hakimi-remote）"
            setText(curRepo)
            isSingleLine = true
        }
        val wrap = LinearLayout(this).apply {
            setPadding(48, 24, 48, 8)
            addView(et)
        }
        AlertDialog.Builder(this)
            .setTitle("GitHub Release 更新源")
            .setView(wrap)
            .setPositiveButton("保存") { _, _ ->
                try {
                    val norm = AppUpdater.normalizeRepo(et.text.toString())
                    store.saveUpdateRepo(norm)
                    Toast.makeText(this, "已更新仓库源：$norm", Toast.LENGTH_SHORT).show()
                } catch (e: Throwable) {
                    Toast.makeText(this, e.message ?: "格式无效", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    override fun onStart() {
        super.onStart()
        SshTunnelService.addListener(tunnelListener)
    }

    override fun onStop() {
        SshTunnelService.removeListener(tunnelListener)
        super.onStop()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        }
    }

    private fun populateForm(cfg: TunnelConfig) {
        swUseJump.isChecked = cfg.useJumpHost
        layoutJumpSection.visibility = if (cfg.useJumpHost) View.VISIBLE else View.GONE
        etJumpHost.setText(cfg.jumpHost)
        etJumpPort.setText(cfg.jumpPort.toString())
        etJumpUser.setText(cfg.jumpUser)
        etTargetHost.setText(cfg.targetHost)
        etTargetPort.setText(cfg.targetPort.toString())
        etTargetUser.setText(cfg.targetUser)
        etGatewayPort.setText(cfg.remoteGatewayPort.toString())
        swAutoStartGw.isChecked = cfg.autoStartGateway
        refreshKeyStatus(cfg)
    }

    private fun refreshKeyStatus(cfg: TunnelConfig) {
        if (cfg.privateKeyPem.isBlank()) {
            tvKeyStatus.text = "尚未配置密钥：请点「生成专属密钥」或「导入私钥」"
        } else {
            val preview = cfg.publicKeyOpenSsh.take(56).ifBlank { "已保存私钥（长度 ${cfg.privateKeyPem.length}）" }
            tvKeyStatus.text = "已就绪：$preview…"
        }
    }

    private fun saveFormToStore(): TunnelConfig {
        val prev = store.load()
        val useJump = swUseJump.isChecked
        val updated = prev.copy(
            useJumpHost = useJump,
            jumpHost = etJumpHost.text.toString().trim(),
            jumpPort = etJumpPort.text.toString().toIntOrNull() ?: 22,
            jumpUser = etJumpUser.text.toString().trim(),
            targetHost = etTargetHost.text.toString().trim().ifEmpty { if (useJump) "127.0.0.1" else "" },
            targetPort = etTargetPort.text.toString().toIntOrNull() ?: (if (useJump) 2222 else 22),
            targetUser = etTargetUser.text.toString().trim(),
            remoteGatewayPort = etGatewayPort.text.toString().toIntOrNull() ?: 18080,
            autoStartGateway = swAutoStartGw.isChecked
        )
        store.save(updated)
        return updated
    }

    private fun generateNewKey() {
        val prev = store.load()
        val doGen = {
            try {
                val kp = KeyGenUtil.generateEd25519("hakimi-android")
                val updated = saveFormToStore().copy(
                    privateKeyPem = kp.privateKeyPem,
                    publicKeyOpenSsh = kp.publicKeyOpenSsh,
                    passphrase = ""
                )
                store.save(updated)
                refreshKeyStatus(updated)
                copyToClipboard("Hakimi Public Key", kp.publicKeyOpenSsh)
                Toast.makeText(this, "已生成 Ed25519 密钥并自动复制公钥！", Toast.LENGTH_LONG).show()
            } catch (e: Throwable) {
                Toast.makeText(this, "生成密钥失败：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        if (prev.privateKeyPem.isNotBlank()) {
            AlertDialog.Builder(this)
                .setTitle("覆盖已有密钥？")
                .setMessage("当前已保存密钥，重新生成后需要把新公钥重新写入目标 Mac（以及已启用的中转机）。")
                .setPositiveButton("重新生成") { _, _ -> doGen() }
                .setNegativeButton("取消", null)
                .show()
        } else {
            doGen()
        }
    }

    private fun copyPublicKey() {
        val pub = store.load().publicKeyOpenSsh
        if (pub.isBlank()) {
            Toast.makeText(this, "请先生成或导入密钥", Toast.LENGTH_SHORT).show()
            return
        }
        copyToClipboard("Hakimi Public Key", pub)
        Toast.makeText(this, "公钥已复制到剪贴板", Toast.LENGTH_SHORT).show()
    }

    private fun showImportKeyDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val etPriv = EditText(this).apply {
            hint = "粘贴 OpenSSH 私钥（-----BEGIN OPENSSH PRIVATE KEY-----）"
            minLines = 5
            maxLines = 8
        }
        val etPass = EditText(this).apply {
            hint = "私钥密码 Passphrase（无密码留空）"
            isSingleLine = true
        }
        container.addView(etPriv)
        container.addView(etPass)

        AlertDialog.Builder(this)
            .setTitle("导入 SSH 私钥")
            .setView(container)
            .setPositiveButton("导入") { _, _ ->
                val raw = etPriv.text.toString().trim()
                val pass = etPass.text.toString()
                if (raw.isBlank()) return@setPositiveButton
                try {
                    val (pub, _) = KeyGenUtil.inspectPrivateKey(raw, pass)
                    val updated = saveFormToStore().copy(
                        privateKeyPem = raw,
                        publicKeyOpenSsh = pub,
                        passphrase = pass
                    )
                    store.save(updated)
                    refreshKeyStatus(updated)
                    Toast.makeText(this, "私钥导入并校验通过", Toast.LENGTH_SHORT).show()
                } catch (e: Throwable) {
                    Toast.makeText(this, "私钥无效：${e.message}", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showImportJsonDialog() {
        val et = EditText(this).apply {
            hint = "{\"useJumpHost\":false,\"targetHost\":\"192.168.1.10\",\"targetPort\":22,\"targetUser\":\"...\"}"
            minLines = 4
            maxLines = 8
        }
        val wrap = LinearLayout(this).apply {
            setPadding(48, 24, 48, 8)
            addView(et)
        }
        AlertDialog.Builder(this)
            .setTitle("粘贴 JSON 一键导入配置")
            .setView(wrap)
            .setPositiveButton("导入") { _, _ ->
                try {
                    val cfg = store.importJson(et.text.toString())
                    populateForm(cfg)
                    Toast.makeText(this, "配置导入成功", Toast.LENGTH_SHORT).show()
                } catch (e: Throwable) {
                    Toast.makeText(this, "JSON 格式无效：${e.message}", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun renderSnapshot(snap: TunnelSnapshot) {
        tvConnectionState.text = when (snap.phase) {
            TunnelPhase.DISCONNECTED -> "状态：未连接"
            TunnelPhase.CONNECTING -> "状态：连接中 — ${snap.message}"
            TunnelPhase.CONNECTED -> "状态：● ${snap.message}"
            TunnelPhase.ERROR -> "状态：✕ ${snap.message}"
        }
        tvLog.text = if (snap.logs.isEmpty()) "等待连接…" else snap.logs.takeLast(8).joinToString("\n")

        when (snap.phase) {
            TunnelPhase.CONNECTED -> {
                btnConnect.isEnabled = true
                btnConnect.text = "进入 哈基米 工作区"
                btnDisconnect.visibility = View.VISIBLE
                if (autoOpenOnConnect && snap.localPort > 0) {
                    autoOpenOnConnect = false
                    openWorkspace(snap.localPort)
                }
            }
            TunnelPhase.CONNECTING -> {
                btnConnect.isEnabled = false
                btnConnect.text = "正在建立隧道…"
                btnDisconnect.visibility = View.VISIBLE
            }
            else -> {
                btnConnect.isEnabled = true
                btnConnect.text = "连接并打开 哈基米"
                btnDisconnect.visibility = View.GONE
            }
        }
    }

    private fun openWorkspace(localPort: Int) {
        stayOnConfig = false
        val intent = Intent(this, WebWorkspaceActivity::class.java).apply {
            putExtra(WebWorkspaceActivity.EXTRA_PORT, localPort)
            addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(intent)
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
    }
}
