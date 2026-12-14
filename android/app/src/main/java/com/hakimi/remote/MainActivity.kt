package com.hakimi.remote

import android.Manifest
import android.app.role.RoleManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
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
    private lateinit var tvStatusSub: TextView
    private lateinit var vStatusDot: View
    private lateinit var tvConnectionState: TextView
    private lateinit var tvToggleLog: TextView
    private lateinit var tvLog: TextView
    private lateinit var tvKeyStatus: TextView
    private lateinit var btnModeLocal: MaterialButton
    private lateinit var btnModeSsh: MaterialButton
    private lateinit var cardLocalConfig: View
    private lateinit var cardSshSection: View
    private lateinit var tvTermuxPermStatus: TextView
    private lateinit var tvLocalUpdateAction: TextView
    private lateinit var tvLocalPortSummary: TextView
    private lateinit var layoutLocalAdvanced: View
    private lateinit var etLocalPort: EditText
    private lateinit var etLocalWorkspace: EditText
    private lateinit var tvAssistDefaultStatus: TextView
    private lateinit var swAssistAutoListen: MaterialSwitch
    private lateinit var tvAssistEdgeGestureSub: TextView
    private lateinit var swAssistEdgeGesture: MaterialSwitch
    private lateinit var layoutAssistEdgeCorner: View
    private lateinit var tvAssistEdgeCornerValue: TextView
    private lateinit var tvWakeWordSub: TextView
    private lateinit var swAssistWakeWord: MaterialSwitch
    private lateinit var layoutWakeWordScreenOnly: View
    private lateinit var swAssistWakeWordScreenOnly: MaterialSwitch
    private lateinit var tvWakeWordSensitivityValue: TextView
    private lateinit var tvWakeWordCalibrateStatus: TextView
    private lateinit var tvAutoFlClashSub: TextView
    private lateinit var swAutoStartFlClash: MaterialSwitch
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
    private lateinit var vT3StatusDot: View
    private lateinit var tvT3State: TextView
    private lateinit var tvT3RowAction: TextView

    private var selectedMode: String = ConfigStore.MODE_SSH
    private var autoOpenOnConnect = false
    private var autoLaunchT3OnConnect = false
    private var stayOnConfig = false
    private var isFreshCreateLaunch = true
    private var pendingPreferWorkspace = false
    private var pendingLauncherMainReentry = false
    private var availableRelease: ReleaseInfo? = null
    private var logExpanded = false
    private var localAdvancedExpanded = false
    private var checkingLocalUpdate = false
    private var t3Dialog: AlertDialog? = null
    private var t3DialogStatusView: TextView? = null
    private var t3DialogLogView: TextView? = null
    private var t3DialogVpnBtn: MaterialButton? = null
    private var t3DialogLaunchBtn: MaterialButton? = null
    private var t3DialogStopBtn: MaterialButton? = null
    private var t3DialogPendingVpnApp: VpnAppInfo? = null

    private val tunnelListener: (TunnelSnapshot) -> Unit = { snap ->
        runOnUiThread { renderSnapshot(snap) }
    }

    private val t3TunnelListener: (T3TunnelSnapshot) -> Unit = { snap ->
        runOnUiThread { renderT3Snapshot(snap) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val insetsCtrl = WindowInsetsControllerCompat(window, window.decorView)
        insetsCtrl.isAppearanceLightStatusBars = !isNight
        insetsCtrl.isAppearanceLightNavigationBars = !isNight

        val rootScroll = findViewById<View>(R.id.rootScroll)
        val mainColumn = findViewById<View>(R.id.mainContentColumn)
        val dm = resources.displayMetrics
        val maxColPx = (540f * dm.density).toInt()
        if (dm.widthPixels > maxColPx) {
            mainColumn.layoutParams = mainColumn.layoutParams.apply { width = maxColPx }
        }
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

        tvStatusSub = findViewById(R.id.tvStatusSub)
        vStatusDot = findViewById(R.id.vStatusDot)
        tvConnectionState = findViewById(R.id.tvConnectionState)
        tvToggleLog = findViewById(R.id.tvToggleLog)
        tvLog = findViewById(R.id.tvLog)
        tvKeyStatus = findViewById(R.id.tvKeyStatus)
        btnModeLocal = findViewById(R.id.btnModeLocal)
        btnModeSsh = findViewById(R.id.btnModeSsh)
        cardLocalConfig = findViewById(R.id.cardLocalConfig)
        cardSshSection = findViewById(R.id.cardSshSection)
        tvTermuxPermStatus = findViewById(R.id.tvTermuxPermStatus)
        tvLocalUpdateAction = findViewById(R.id.tvLocalUpdateAction)
        tvLocalPortSummary = findViewById(R.id.tvLocalPortSummary)
        layoutLocalAdvanced = findViewById(R.id.layoutLocalAdvanced)
        etLocalPort = findViewById(R.id.etLocalPort)
        etLocalWorkspace = findViewById(R.id.etLocalWorkspace)
        tvAssistDefaultStatus = findViewById(R.id.tvAssistDefaultStatus)
        swAssistAutoListen = findViewById(R.id.swAssistAutoListen)
        tvAssistEdgeGestureSub = findViewById(R.id.tvAssistEdgeGestureSub)
        swAssistEdgeGesture = findViewById(R.id.swAssistEdgeGesture)
        layoutAssistEdgeCorner = findViewById(R.id.layoutAssistEdgeCorner)
        tvAssistEdgeCornerValue = findViewById(R.id.tvAssistEdgeCornerValue)
        tvWakeWordSub = findViewById(R.id.tvWakeWordSub)
        swAssistWakeWord = findViewById(R.id.swAssistWakeWord)
        layoutWakeWordScreenOnly = findViewById(R.id.layoutWakeWordScreenOnly)
        swAssistWakeWordScreenOnly = findViewById(R.id.swAssistWakeWordScreenOnly)
        tvWakeWordSensitivityValue = findViewById(R.id.tvWakeWordSensitivityValue)
        tvWakeWordCalibrateStatus = findViewById(R.id.tvWakeWordCalibrateStatus)
        tvAutoFlClashSub = findViewById(R.id.tvAutoFlClashSub)
        swAutoStartFlClash = findViewById(R.id.swAutoStartFlClash)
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
        vT3StatusDot = findViewById(R.id.vT3StatusDot)
        tvT3State = findViewById(R.id.tvT3State)
        tvT3RowAction = findViewById(R.id.tvT3RowAction)

        findViewById<View>(R.id.rowT3Tunnel).setOnClickListener {
            showT3TunnelPanelDialog()
        }

        tvToggleLog.setOnClickListener {
            logExpanded = !logExpanded
            tvLog.visibility = if (logExpanded) View.VISIBLE else View.GONE
            tvToggleLog.text = if (logExpanded) "收起" else "日志"
        }

        btnModeLocal.setOnClickListener { switchModeUi(ConfigStore.MODE_LOCAL, persist = true) }
        btnModeSsh.setOnClickListener { switchModeUi(ConfigStore.MODE_SSH, persist = true) }

        findViewById<View>(R.id.rowTermuxPerm).setOnClickListener {
            if (SshTunnelService.isTermuxInstalled(this) &&
                !SshTunnelService.hasTermuxRunCommandPermission(this)
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(SshTunnelService.TERMUX_RUN_COMMAND_PERMISSION),
                    1002
                )
            } else {
                refreshTermuxPermissionUi()
            }
        }
        findViewById<View>(R.id.rowLocalUpdate).setOnClickListener {
            if (!checkingLocalUpdate) checkAndPromptLocalEngineUpdate()
        }
        findViewById<View>(R.id.rowLocalAdvanced).setOnClickListener {
            localAdvancedExpanded = !localAdvancedExpanded
            layoutLocalAdvanced.visibility = if (localAdvancedExpanded) View.VISIBLE else View.GONE
        }

        swAssistAutoListen.setOnCheckedChangeListener { _, checked ->
            store.saveAssistPrefs(autoListen = checked)
        }
        swAssistEdgeGesture.setOnCheckedChangeListener { buttonView, checked ->
            if (!buttonView.isPressed) return@setOnCheckedChangeListener
            if (checked) {
                if (Settings.canDrawOverlays(this)) {
                    store.saveAssistPrefs(edgeGestureEnabled = true)
                    AssistEdgeGestureService.start(this, showHint = true)
                    syncAssistEdgeGestureUi()
                    Toast.makeText(this, "已开启：${AssistEdgeGestureService.formatSummary(store.load())}", Toast.LENGTH_LONG).show()
                } else {
                    store.saveAssistPrefs(edgeGestureEnabled = true)
                    Toast.makeText(this, "请授予「显示在其他应用上层」权限后返回", Toast.LENGTH_LONG).show()
                    try {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (_: Throwable) {
                        swAssistEdgeGesture.isChecked = false
                        store.saveAssistPrefs(edgeGestureEnabled = false)
                    }
                }
            } else {
                store.saveAssistPrefs(edgeGestureEnabled = false)
                AssistEdgeGestureService.stop(this)
                syncAssistEdgeGestureUi()
            }
        }
        findViewById<View>(R.id.rowAssistEdgeCorner).setOnClickListener {
            showEdgeCornerPickerDialog()
        }
        swAssistWakeWord.setOnCheckedChangeListener { buttonView, checked ->
            if (!buttonView.isPressed) return@setOnCheckedChangeListener
            if (checked) {
                if (WakeWordManager.hasRecordAudioPermission(this)) {
                    store.saveAssistPrefs(wakeWordEnabled = true)
                    layoutWakeWordScreenOnly.visibility = View.VISIBLE
                    WakeWordManager.syncState(this, allowFgsStart = true)
                    refreshWakeWordUi()
                    Toast.makeText(this, "已开启离线语音唤醒：直接喊「嘿 Gemini」即可", Toast.LENGTH_LONG).show()
                } else {
                    store.saveAssistPrefs(wakeWordEnabled = true)
                    ActivityCompat.requestPermissions(
                        this,
                        arrayOf(Manifest.permission.RECORD_AUDIO),
                        1003
                    )
                }
            } else {
                store.saveAssistPrefs(wakeWordEnabled = false)
                layoutWakeWordScreenOnly.visibility = View.GONE
                WakeWordManager.stopAll(this, releaseSpotter = true)
                refreshWakeWordUi()
            }
        }
        swAssistWakeWordScreenOnly.setOnCheckedChangeListener { buttonView, checked ->
            if (!buttonView.isPressed) return@setOnCheckedChangeListener
            store.saveAssistPrefs(wakeWordScreenOnly = checked)
            WakeWordManager.syncState(this, allowFgsStart = true)
            refreshWakeWordUi()
        }
        findViewById<View>(R.id.rowWakeWordSensitivity).setOnClickListener {
            showWakeWordSensitivityDialog()
        }
        findViewById<View>(R.id.rowWakeWordCalibrate).setOnClickListener {
            WakeWordCalibrator.showCalibrationDialog(this) {
                refreshWakeWordUi()
            }
        }
        swAutoStartFlClash.setOnCheckedChangeListener { buttonView, checked ->
            if (!buttonView.isPressed) return@setOnCheckedChangeListener
            store.saveAssistPrefs(autoStartFlClash = checked)
            refreshAutoFlClashUi()
        }
        findViewById<View>(R.id.rowSetDefaultAssist).setOnClickListener {
            openDefaultAssistantSettings()
        }
        findViewById<View>(R.id.rowTryAssistOverlay).setOnClickListener {
            if (!HakimiVoiceInteractionService.tryTriggerSystemAssistSession()) {
                AssistOverlayManager.summon(this, fromWakeWord = false)
            }
        }
        findViewById<MaterialButton>(R.id.btnSaveLocalConfig).setOnClickListener {
            val saved = saveFormToStore()
            tvLocalPortSummary.text = saved.localGatewayPort.toString()
            Toast.makeText(this, "本机配置已保存", Toast.LENGTH_SHORT).show()
        }

        AppUpdater.cleanupCachedApks(this)

        val btnCheckUpdate = findViewById<View>(R.id.btnCheckUpdate)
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
        findViewById<View>(R.id.btnImportJson).setOnClickListener { showImportJsonDialog() }
        findViewById<MaterialButton>(R.id.btnSaveConfig).setOnClickListener {
            saveFormToStore()
            Toast.makeText(this, "配置已保存", Toast.LENGTH_SHORT).show()
        }

        btnConnect.setOnClickListener {
            stayOnConfig = false
            if (selectedMode == ConfigStore.MODE_LOCAL) {
                FlClashAutoStarter.ensureStartedAsync(this, modeOverride = ConfigStore.MODE_LOCAL)
            }
            val curSnap = SshTunnelService.snapshot
            if (curSnap.phase == TunnelPhase.CONNECTED &&
                curSnap.connectionMode == selectedMode &&
                curSnap.localPort > 0
            ) {
                openWorkspace(curSnap.localPort)
                return@setOnClickListener
            }
            saveFormToStore()
            requestNotificationPermissionIfNeeded()
            if (selectedMode == ConfigStore.MODE_LOCAL && !SshTunnelService.hasTermuxRunCommandPermission(this)) {
                ActivityCompat.requestPermissions(this, arrayOf(SshTunnelService.TERMUX_RUN_COMMAND_PERMISSION), 1002)
            }
            autoOpenOnConnect = true
            SshTunnelService.startTunnel(this)
        }

        btnDisconnect.setOnClickListener {
            stayOnConfig = true
            autoOpenOnConnect = false
            SshTunnelService.stopTunnel(this)
        }

        stayOnConfig = intent.getBooleanExtra(EXTRA_STAY_ON_CONFIG, false)
        pendingPreferWorkspace = intent.getBooleanExtra(EXTRA_PREFER_WORKSPACE, false)
        isFreshCreateLaunch = true
        pendingLauncherMainReentry = false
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
                pendingPreferWorkspace = false
                pendingLauncherMainReentry = false
            }
            intent.getBooleanExtra(EXTRA_PREFER_WORKSPACE, false) -> {
                stayOnConfig = false
                pendingPreferWorkspace = true
                pendingLauncherMainReentry = false
            }
            intent.action == Intent.ACTION_MAIN -> {
                pendingLauncherMainReentry = true
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshTermuxPermissionUi()
        refreshDefaultAssistantStatusUi()
        syncAssistEdgeGestureUi()
        refreshWakeWordUi()
        refreshAutoFlClashUi()
        AppUpdater.resumePendingInstallIfPermitted(this)

        val fresh = isFreshCreateLaunch
        val preferWs = pendingPreferWorkspace
        val launcherReentry = pendingLauncherMainReentry
        isFreshCreateLaunch = false
        pendingPreferWorkspace = false
        pendingLauncherMainReentry = false

        val snap = SshTunnelService.snapshot
        val connectedPort = if (snap.phase == TunnelPhase.CONNECTED && snap.localPort > 0) snap.localPort else 0
        if (WorkspaceNavPolicy.shouldAutoOpenWorkspaceFromMain(
                isFreshCreate = fresh,
                explicitStayOnConfig = stayOnConfig,
                explicitPreferWorkspace = preferWs,
                isLauncherMainReentry = launcherReentry,
                workspaceAlive = WebWorkspaceActivity.isInstanceAlive,
                lastForegroundWasWorkspace = WorkspaceNavPolicy.lastForegroundWasWorkspace,
                connectedPort = connectedPort
            )
        ) {
            openWorkspace(connectedPort)
            return
        }
        WorkspaceNavPolicy.markConfigForeground()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1002) {
            refreshTermuxPermissionUi()
        } else if (requestCode == 1003) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (granted) {
                WakeWordManager.syncState(this, allowFgsStart = true)
                Toast.makeText(this, "已开启离线语音唤醒：直接喊「嘿 Gemini」即可", Toast.LENGTH_LONG).show()
            } else {
                store.saveAssistPrefs(wakeWordEnabled = false)
                Toast.makeText(this, "未授予麦克风权限，无法开启「嘿 Gemini」语音唤醒", Toast.LENGTH_LONG).show()
            }
            refreshWakeWordUi()
        }
    }

    private fun runSilentStartupUpdateCheck() {
        AppUpdater.checkAsync(applicationContext) { result ->
            if (result is UpdateCheckResult.UpdateAvailable) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    availableRelease = result.release
                    tvUpdateBannerText.text = "发现新版本 v${result.release.versionName}"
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
        T3TunnelService.addListener(t3TunnelListener)
    }

    override fun onStop() {
        SshTunnelService.removeListener(tunnelListener)
        T3TunnelService.removeListener(t3TunnelListener)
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
        selectedMode = cfg.connectionMode
        etLocalPort.setText(cfg.localGatewayPort.toString())
        tvLocalPortSummary.text = cfg.localGatewayPort.toString()
        etLocalWorkspace.setText(cfg.localWorkspaceDir)
        swAssistAutoListen.isChecked = cfg.assistAutoListen
        swAssistEdgeGesture.isChecked = cfg.assistEdgeGestureEnabled && Settings.canDrawOverlays(this)
        layoutAssistEdgeCorner.visibility = if (swAssistEdgeGesture.isChecked) View.VISIBLE else View.GONE
        tvAssistEdgeGestureSub.text = AssistEdgeGestureService.formatSummary(cfg)
        tvAssistEdgeCornerValue.text = "自定义 ›"
        swAssistWakeWord.isChecked = cfg.assistWakeWordEnabled && WakeWordManager.hasRecordAudioPermission(this)
        swAssistWakeWordScreenOnly.isChecked = cfg.assistWakeWordScreenOnly
        layoutWakeWordScreenOnly.visibility = if (swAssistWakeWord.isChecked) View.VISIBLE else View.GONE
        swAutoStartFlClash.isChecked = cfg.autoStartFlClash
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
        switchModeUi(selectedMode, persist = false)
        renderT3Snapshot(T3TunnelService.snapshot)
    }

    private fun switchModeUi(mode: String, persist: Boolean) {
        selectedMode = if (mode == ConfigStore.MODE_LOCAL) ConfigStore.MODE_LOCAL else ConfigStore.MODE_SSH
        if (persist) {
            store.saveConnectionMode(selectedMode)
        }
        val isLocal = selectedMode == ConfigStore.MODE_LOCAL
        val activeBg = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.apple_segment_active))
        val inactiveBg = ColorStateList.valueOf(Color.TRANSPARENT)
        val activeText = ContextCompat.getColor(this, R.color.apple_label)
        val inactiveText = ContextCompat.getColor(this, R.color.apple_label_secondary)
        val activeElev = 2f * resources.displayMetrics.density

        btnModeLocal.backgroundTintList = if (isLocal) activeBg else inactiveBg
        btnModeLocal.setTextColor(if (isLocal) activeText else inactiveText)
        btnModeLocal.elevation = if (isLocal) activeElev else 0f

        btnModeSsh.backgroundTintList = if (!isLocal) activeBg else inactiveBg
        btnModeSsh.setTextColor(if (!isLocal) activeText else inactiveText)
        btnModeSsh.elevation = if (!isLocal) activeElev else 0f

        cardLocalConfig.visibility = if (isLocal) View.VISIBLE else View.GONE
        cardSshSection.visibility = if (isLocal) View.GONE else View.VISIBLE
        tvStatusSub.text = if (isLocal) {
            "v${BuildConfig.VERSION_NAME} · 平板本机"
        } else {
            "v${BuildConfig.VERSION_NAME} · 远程 SSH"
        }
        refreshTermuxPermissionUi()
        renderSnapshot(SshTunnelService.snapshot)
    }

    private fun refreshTermuxPermissionUi() {
        if (!::tvTermuxPermStatus.isInitialized) return
        val installed = SshTunnelService.isTermuxInstalled(this)
        val granted = SshTunnelService.hasTermuxRunCommandPermission(this)
        when {
            !installed -> {
                tvTermuxPermStatus.text = "未安装"
                tvTermuxPermStatus.setTextColor(ContextCompat.getColor(this, R.color.apple_red))
            }
            !granted -> {
                tvTermuxPermStatus.text = "去授权 ›"
                tvTermuxPermStatus.setTextColor(ContextCompat.getColor(this, R.color.apple_orange))
            }
            else -> {
                tvTermuxPermStatus.text = "已就绪"
                tvTermuxPermStatus.setTextColor(ContextCompat.getColor(this, R.color.apple_green))
            }
        }
    }

    private fun refreshDefaultAssistantStatusUi() {
        if (!::tvAssistDefaultStatus.isInitialized) return
        val heldByRole = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true
            } catch (_: Throwable) {
                false
            }
        } else {
            false
        }
        val curAssist = try {
            Settings.Secure.getString(contentResolver, "assistant")
        } catch (_: Throwable) {
            null
        }
        val isDefault = heldByRole || AssistUtils.isAppDefaultAssistant(curAssist, packageName)
        if (isDefault) {
            tvAssistDefaultStatus.text = "已开启"
            tvAssistDefaultStatus.setTextColor(ContextCompat.getColor(this, R.color.apple_green))
        } else {
            tvAssistDefaultStatus.text = "未设置"
            tvAssistDefaultStatus.setTextColor(ContextCompat.getColor(this, R.color.apple_label_secondary))
        }
    }

    private fun syncAssistEdgeGestureUi() {
        if (!::swAssistEdgeGesture.isInitialized) return
        val cfg = store.load()
        val canOverlay = Settings.canDrawOverlays(this)
        tvAssistEdgeGestureSub.text = AssistEdgeGestureService.formatSummary(cfg)
        tvAssistEdgeCornerValue.text = "自定义 ›"
        if (cfg.assistEdgeGestureEnabled && canOverlay) {
            val wasRunning = AssistEdgeGestureService.isRunning
            if (!wasRunning) {
                AssistEdgeGestureService.start(this, showHint = true)
            }
            swAssistEdgeGesture.isChecked = true
            layoutAssistEdgeCorner.visibility = View.VISIBLE
        } else {
            swAssistEdgeGesture.isChecked = false
            layoutAssistEdgeCorner.visibility = View.GONE
            if (AssistEdgeGestureService.isRunning) {
                AssistEdgeGestureService.stop(this)
            }
        }
    }

    private fun showEdgeCornerPickerDialog() {
        val initial = store.load()
        var side = initial.assistEdgeCorner.coerceIn(
            AssistEdgeGestureService.SIDE_LEFT_UPPER,
            AssistEdgeGestureService.SIDE_RIGHT_UPPER
        )
        var posPct = initial.assistEdgePositionPct
        var lengthDp = initial.assistEdgeLengthDp
        var widthDp = initial.assistEdgeWidthDp
        var dirMask = AssistEdgeGestureService.normalizeDirections(initial.assistEdgeDirections)

        val d = resources.displayMetrics.density
        val cardColor = ContextCompat.getColor(this, R.color.apple_card)
        val strokeColor = ContextCompat.getColor(this, R.color.apple_card_stroke)
        val labelColor = ContextCompat.getColor(this, R.color.apple_label)
        val secColor = ContextCompat.getColor(this, R.color.apple_label_secondary)
        val blueColor = ContextCompat.getColor(this, R.color.apple_blue)
        val blueSoft = ContextCompat.getColor(this, R.color.apple_blue_soft)
        val segTrackColor = ContextCompat.getColor(this, R.color.apple_segment_track)
        val segActiveColor = ContextCompat.getColor(this, R.color.apple_segment_active)
        val subtleBg = ContextCompat.getColor(this, R.color.apple_surface_subtle)
        val sepColor = ContextCompat.getColor(this, R.color.apple_separator)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((22f * d).toInt(), (20f * d).toInt(), (22f * d).toInt(), (18f * d).toInt())
        }

        // Apple-style Header
        root.addView(TextView(this).apply {
            text = "隐形侧边热区与手势"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(labelColor)
        })
        root.addView(TextView(this).apply {
            text = "调节时屏幕边缘会实时显示蓝色热区，关闭后自动隐形"
            textSize = 12.5f
            setTextColor(secColor)
            setPadding(0, (4f * d).toInt(), 0, (16f * d).toInt())
        })

        // 1. iOS Segmented Control for Left / Right side
        root.addView(TextView(this).apply {
            text = "触发侧边"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(labelColor)
            setPadding(0, 0, 0, (8f * d).toInt())
        })

        val segWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding((3f * d).toInt(), (3f * d).toInt(), (3f * d).toInt(), (3f * d).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 11f * d
                setColor(segTrackColor)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (16f * d).toInt() }
        }
        val btnLeftSide = TextView(this).apply {
            text = "左侧（推荐）"
            textSize = 13.5f
            gravity = Gravity.CENTER
            setPadding(0, (8f * d).toInt(), 0, (8f * d).toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnRightSide = TextView(this).apply {
            text = "右侧"
            textSize = 13.5f
            gravity = Gravity.CENTER
            setPadding(0, (8f * d).toInt(), 0, (8f * d).toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        segWrap.addView(btnLeftSide)
        segWrap.addView(btnRightSide)
        root.addView(segWrap)

        fun renderSideSegment() {
            val isLeft = side != AssistEdgeGestureService.SIDE_RIGHT_UPPER
            btnLeftSide.apply {
                setTextColor(if (isLeft) labelColor else secColor)
                typeface = if (isLeft) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                elevation = if (isLeft) 2f * d else 0f
                background = if (isLeft) GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 8.5f * d
                    setColor(segActiveColor)
                } else null
            }
            btnRightSide.apply {
                setTextColor(if (!isLeft) labelColor else secColor)
                typeface = if (!isLeft) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                elevation = if (!isLeft) 2f * d else 0f
                background = if (!isLeft) GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 8.5f * d
                    setColor(segActiveColor)
                } else null
            }
        }
        renderSideSegment()

        // Helper for crisp Apple-Blue SeekBar rows
        fun addSliderRow(
            title: String,
            minVal: Int,
            maxVal: Int,
            currentVal: Int,
            unitFormatter: (Int) -> String,
            onChanged: (Int) -> Unit
        ): Pair<SeekBar, TextView> {
            val header = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (2f * d).toInt(), 0, (4f * d).toInt())
            }
            val tvTitle = TextView(this).apply {
                text = title
                textSize = 13.5f
                setTextColor(labelColor)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvVal = TextView(this).apply {
                text = unitFormatter(currentVal)
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(blueColor)
                setPadding((8f * d).toInt(), (2f * d).toInt(), (8f * d).toInt(), (2f * d).toInt())
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 999f * d
                    setColor(blueSoft)
                }
            }
            header.addView(tvTitle)
            header.addView(tvVal)
            root.addView(header)

            val sb = SeekBar(this).apply {
                max = maxVal - minVal
                progress = (currentVal - minVal).coerceIn(0, maxVal - minVal)
                progressTintList = ColorStateList.valueOf(blueColor)
                progressBackgroundTintList = ColorStateList.valueOf(sepColor)
                thumbTintList = ColorStateList.valueOf(blueColor)
                splitTrack = false
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        val v = minVal + progress
                        tvVal.text = unitFormatter(v)
                        if (fromUser) onChanged(v)
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }
            root.addView(sb, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (12f * d).toInt() })
            return sb to tvVal
        }

        fun persistAndPreview() {
            store.saveAssistPrefs(
                edgeCorner = side,
                edgePositionPct = posPct,
                edgeLengthDp = lengthDp,
                edgeWidthDp = widthDp,
                edgeDirections = dirMask
            )
            AssistEdgeGestureService.updateLivePreview(this, previewVisible = true)
            tvAssistEdgeGestureSub.text = AssistEdgeGestureService.formatSummary(store.load())
        }

        val (sbPos, tvPosVal) = addSliderRow(
            title = "垂直位置（从上到下）",
            minVal = AssistEdgeGestureService.MIN_POSITION_PCT,
            maxVal = AssistEdgeGestureService.MAX_POSITION_PCT,
            currentVal = posPct,
            unitFormatter = { "$it%" },
            onChanged = { v -> posPct = v; persistAndPreview() }
        )
        val (sbLen, tvLenVal) = addSliderRow(
            title = "热区长度",
            minVal = AssistEdgeGestureService.MIN_LENGTH_DP,
            maxVal = AssistEdgeGestureService.MAX_LENGTH_DP,
            currentVal = lengthDp,
            unitFormatter = { "$it dp" },
            onChanged = { v -> lengthDp = v; persistAndPreview() }
        )
        val (sbWid, tvWidVal) = addSliderRow(
            title = "热区宽度（贴边灵敏宽度）",
            minVal = AssistEdgeGestureService.MIN_WIDTH_DP,
            maxVal = AssistEdgeGestureService.MAX_WIDTH_DP,
            currentVal = widthDp,
            unitFormatter = { "$it dp" },
            onChanged = { v -> widthDp = v; persistAndPreview() }
        )

        // 5. Apple-style selectable Pill Chips for swipe directions
        root.addView(TextView(this).apply {
            text = "触发手势方向（可多选）"
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(labelColor)
            setPadding(0, (4f * d).toInt(), 0, (10f * d).toInt())
        })
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (20f * d).toInt() }
        }
        fun makeDirChip(addEndMargin: Boolean): TextView = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding((6f * d).toInt(), (10f * d).toInt(), (6f * d).toInt(), (10f * d).toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (addEndMargin) marginEnd = (8f * d).toInt()
            }
        }
        val chipStraight = makeDirChip(addEndMargin = true)
        val chipUp = makeDirChip(addEndMargin = true)
        val chipDown = makeDirChip(addEndMargin = false)
        chipRow.addView(chipStraight)
        chipRow.addView(chipUp)
        chipRow.addView(chipDown)
        root.addView(chipRow)

        fun styleDirChip(tv: TextView, label: String, selected: Boolean) {
            tv.text = if (selected) "✓ $label" else label
            tv.setTextColor(if (selected) Color.WHITE else secColor)
            tv.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            tv.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 11f * d
                setColor(if (selected) blueColor else subtleBg)
            }
        }

        fun refreshDirectionChips() {
            val isLeft = side != AssistEdgeGestureService.SIDE_RIGHT_UPPER
            styleDirChip(
                chipStraight,
                if (isLeft) "横滑 →" else "横滑 ←",
                (dirMask and AssistEdgeGestureService.DIR_STRAIGHT) != 0
            )
            styleDirChip(
                chipUp,
                if (isLeft) "斜上 ↗" else "斜上 ↖",
                (dirMask and AssistEdgeGestureService.DIR_UP) != 0
            )
            styleDirChip(
                chipDown,
                if (isLeft) "斜下 ↘" else "斜下 ↙",
                (dirMask and AssistEdgeGestureService.DIR_DOWN) != 0
            )
        }
        refreshDirectionChips()

        fun toggleDirFlag(flag: Int) {
            val isOn = (dirMask and flag) != 0
            val candidate = if (isOn) (dirMask and flag.inv()) else (dirMask or flag)
            if (candidate == 0) {
                Toast.makeText(this, "至少保留一种滑动方向", Toast.LENGTH_SHORT).show()
                return
            }
            dirMask = candidate
            refreshDirectionChips()
            persistAndPreview()
        }
        chipStraight.setOnClickListener { toggleDirFlag(AssistEdgeGestureService.DIR_STRAIGHT) }
        chipUp.setOnClickListener { toggleDirFlag(AssistEdgeGestureService.DIR_UP) }
        chipDown.setOnClickListener { toggleDirFlag(AssistEdgeGestureService.DIR_DOWN) }

        btnLeftSide.setOnClickListener {
            if (side != AssistEdgeGestureService.SIDE_LEFT_UPPER) {
                side = AssistEdgeGestureService.SIDE_LEFT_UPPER
                renderSideSegment()
                refreshDirectionChips()
                persistAndPreview()
            }
        }
        btnRightSide.setOnClickListener {
            if (side != AssistEdgeGestureService.SIDE_RIGHT_UPPER) {
                side = AssistEdgeGestureService.SIDE_RIGHT_UPPER
                renderSideSegment()
                refreshDirectionChips()
                persistAndPreview()
            }
        }

        // Bottom Apple-style action buttons
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnReset = TextView(this).apply {
            text = "恢复默认"
            textSize = 14.5f
            gravity = Gravity.CENTER
            setTextColor(secColor)
            setPadding((14f * d).toInt(), (11f * d).toInt(), (14f * d).toInt(), (11f * d).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * d
                setColor(subtleBg)
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (10f * d).toInt()
            }
        }
        val btnDone = TextView(this).apply {
            text = "完成"
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding((14f * d).toInt(), (11f * d).toInt(), (14f * d).toInt(), (11f * d).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * d
                setColor(blueColor)
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.35f)
        }
        btnRow.addView(btnReset)
        btnRow.addView(btnDone)
        root.addView(btnRow)

        val scroll = ScrollView(this).apply {
            addView(root)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 22f * d
                setColor(cardColor)
                setStroke((1f * d).toInt().coerceAtLeast(1), strokeColor)
            }
        }

        val dialog = AlertDialog.Builder(this)
            .setView(scroll)
            .create()

        btnReset.setOnClickListener {
            side = AssistEdgeGestureService.SIDE_LEFT_UPPER
            posPct = AssistEdgeGestureService.DEFAULT_POSITION_PCT
            lengthDp = AssistEdgeGestureService.DEFAULT_LENGTH_DP
            widthDp = AssistEdgeGestureService.DEFAULT_WIDTH_DP
            dirMask = AssistEdgeGestureService.DIR_ALL
            renderSideSegment()
            sbPos.progress = posPct - AssistEdgeGestureService.MIN_POSITION_PCT
            tvPosVal.text = "$posPct%"
            sbLen.progress = lengthDp - AssistEdgeGestureService.MIN_LENGTH_DP
            tvLenVal.text = "$lengthDp dp"
            sbWid.progress = widthDp - AssistEdgeGestureService.MIN_WIDTH_DP
            tvWidVal.text = "$widthDp dp"
            refreshDirectionChips()
            persistAndPreview()
            Toast.makeText(this, "已恢复默认（左侧偏上 · 120dp · 横滑/斜上/斜下）", Toast.LENGTH_SHORT).show()
        }
        btnDone.setOnClickListener { dialog.dismiss() }

        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
            AssistEdgeGestureService.updateLivePreview(this, previewVisible = true)
        }

        dialog.setOnDismissListener {
            AssistEdgeGestureService.updateLivePreview(this, previewVisible = false)
            syncAssistEdgeGestureUi()
        }

        dialog.show()
    }

    private fun refreshWakeWordUi() {
        if (!::swAssistWakeWord.isInitialized) return
        val cfg = store.load()
        val hasMic = WakeWordManager.hasRecordAudioPermission(this)
        val active = cfg.assistWakeWordEnabled && hasMic
        swAssistWakeWord.isChecked = active
        swAssistWakeWordScreenOnly.isChecked = cfg.assistWakeWordScreenOnly
        layoutWakeWordScreenOnly.visibility = if (active) View.VISIBLE else View.GONE
        val preset = WakeWordAudioProcessor.presetForLevel(cfg.assistWakeWordSensitivity)
        tvWakeWordSensitivityValue.text = "${preset.label} ›"
        val customCount = cfg.assistCustomWakePhonemes.size
        if (customCount > 0) {
            tvWakeWordCalibrateStatus.text = "已校准 $customCount 条 ›"
            tvWakeWordCalibrateStatus.setTextColor(ContextCompat.getColor(this, R.color.apple_green))
        } else {
            tvWakeWordCalibrateStatus.text = "未校准 ›"
            tvWakeWordCalibrateStatus.setTextColor(ContextCompat.getColor(this, R.color.apple_blue))
        }
        if (active) {
            WakeWordManager.syncState(this, allowFgsStart = true)
            val err = WakeWordManager.lastError
            tvWakeWordSub.text = when {
                err.isNotBlank() -> err
                cfg.assistWakeWordScreenOnly -> "监听中（亮屏生效，息屏省电暂停）· 重启自动恢复"
                else -> "全天候离线监听中 · 重启后自动恢复"
            }
        } else {
            tvWakeWordSub.text = "纯本地离线检测，重启后自动生效"
        }
    }

    private fun showWakeWordSensitivityDialog() {
        val cfg = store.load()
        val presets = arrayOf(
            WakeWordAudioProcessor.presetForLevel(WakeWordAudioProcessor.SENSITIVITY_LOW),
            WakeWordAudioProcessor.presetForLevel(WakeWordAudioProcessor.SENSITIVITY_STANDARD),
            WakeWordAudioProcessor.presetForLevel(WakeWordAudioProcessor.SENSITIVITY_HIGH)
        )
        val labels = arrayOf(
            "低（防误触）· 嘈杂环境推荐",
            "标准（推荐）· 均衡准确与远场灵敏度",
            "高（远场）· 1.5~2 米或小声唤醒更灵敏"
        )
        val currentIdx = presets.indexOfFirst { it.level == cfg.assistWakeWordSensitivity }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("「嘿 Gemini」唤醒灵敏度")
            .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                val chosen = presets[which]
                store.saveAssistPrefs(wakeWordSensitivity = chosen.level)
                WakeWordManager.reloadModelAndResume(this)
                refreshWakeWordUi()
                Toast.makeText(this, "已切换为「${chosen.label}」灵敏度并实时生效", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun refreshAutoFlClashUi() {
        if (!::swAutoStartFlClash.isInitialized) return
        val cfg = store.load()
        swAutoStartFlClash.isChecked = cfg.autoStartFlClash
        val installed = FlClashAutoStarter.isFlClashInstalled(this)
        tvAutoFlClashSub.text = if (installed) {
            "仅平板本机模式与本机管家生效（不干扰远程 SSH 与 T3 隧道）"
        } else {
            "未检测到 FlClash（安装后将仅对本机模式生效）"
        }
    }

    private fun openDefaultAssistantSettings() {
        val intents = listOf(
            Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
            Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (i in intents) {
            try {
                startActivity(i)
                return
            } catch (_: Throwable) {
            }
        }
        Toast.makeText(this, "请前往系统设置 → 应用 → 默认应用 → 数字助理应用", Toast.LENGTH_LONG).show()
    }

    private fun checkAndPromptLocalEngineUpdate() {
        val port = etLocalPort.text.toString().toIntOrNull()?.coerceIn(1, 65535) ?: ConfigStore.DEFAULT_LOCAL_PORT
        val workspaceDir = etLocalWorkspace.text.toString().trim().ifEmpty { ConfigStore.DEFAULT_LOCAL_WORKSPACE }
        checkingLocalUpdate = true
        tvLocalUpdateAction.text = "检查中…"
        Thread {
            try {
                SshTunnelService.ensureLocalGatewaySynced(this, port, workspaceDir)
                val res = SshTunnelService.postLocalGatewayApi(port, "upgrade-sync", "{}", 25_000)
                runOnUiThread {
                    checkingLocalUpdate = false
                    tvLocalUpdateAction.text = "检查"
                    if (!res.optBoolean("ok", false) || res.optString("status") == "error") {
                        val err = res.optString("lastError").ifBlank { res.optString("error", "检查失败") }
                        Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                        return@runOnUiThread
                    }
                    val hasUpdate = res.optBoolean("hasAnyUpdate", false)
                    val off = res.optJSONObject("official")
                    val hak = res.optJSONObject("hakimi")
                    val offCur = off?.optString("installedVersion", "?") ?: "?"
                    val offNew = off?.optString("latestVersion", offCur) ?: offCur
                    val hakCur = hak?.optString("installedSha", "").orEmpty().take(7).ifEmpty { "local" }
                    val hakNew = hak?.optString("latestSha", "").orEmpty().take(7).ifEmpty { hakCur }
                    val detail = "官方引擎：$offCur → $offNew\n哈基米主仓：$hakCur → $hakNew"
                    if (!hasUpdate) {
                        AlertDialog.Builder(this)
                            .setTitle("本机引擎已是最新")
                            .setMessage("$detail\n\n官方反重力内核与哈基米主仓均已是最新版本。")
                            .setPositiveButton("知道了", null)
                            .show()
                    } else {
                        AlertDialog.Builder(this)
                            .setTitle("发现本机内核 / 哈基米更新")
                            .setMessage("$detail\n\n将自动拉取最新版官方 Linux ARM64 引擎与哈基米主仓、完成地区解锁并重启本机引擎。")
                            .setPositiveButton("立即更新") { _, _ -> runLocalEngineUpgrade(port, workspaceDir) }
                            .setNegativeButton("稍后", null)
                            .show()
                    }
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    checkingLocalUpdate = false
                    tvLocalUpdateAction.text = "检查"
                    AlertDialog.Builder(this)
                        .setTitle("本机网关未运行")
                        .setMessage("当前 127.0.0.1:$port 尚未启动。是否通过 Termux 后台执行一次完整更新与启动？")
                        .setPositiveButton("通过 Termux 更新") { _, _ ->
                            val (ok, msg) = SshTunnelService.triggerTermuxLocalCommand(
                                this,
                                SshTunnelService.TERMUX_LOCAL_UPDATE_SCRIPT
                            )
                            Toast.makeText(
                                this,
                                if (ok) "已在 Termux 后台触发更新，请稍候点击打开哈基米" else "触发失败：$msg",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
        }.start()
    }

    private fun runLocalEngineUpgrade(port: Int, workspaceDir: String = ConfigStore.DEFAULT_LOCAL_WORKSPACE) {
        checkingLocalUpdate = true
        tvLocalUpdateAction.text = "更新中…"
        Toast.makeText(this, "正在更新本机官方引擎与哈基米，请保持联网…", Toast.LENGTH_LONG).show()
        Thread {
            try {
                SshTunnelService.ensureLocalGatewaySynced(this, port, workspaceDir)
                val res = SshTunnelService.postLocalGatewayApi(port, "upgrade-install", "{}", 420_000)
                runOnUiThread {
                    checkingLocalUpdate = false
                    tvLocalUpdateAction.text = "检查"
                    if (res.optBoolean("ok", false)) {
                        val inst = res.optJSONObject("installed")
                        val v = inst?.optString("antigravityVersion", "") ?: ""
                        val sha = inst?.optString("hakimiCommitShort", "") ?: ""
                        Toast.makeText(this, "更新完成：官方 v$v + 哈基米 $sha", Toast.LENGTH_LONG).show()
                    } else {
                        val err = res.optString("error").ifBlank { res.optString("lastError", "未知错误") }
                        AlertDialog.Builder(this)
                            .setTitle("本机引擎更新失败")
                            .setMessage(err)
                            .setPositiveButton("重试") { _, _ -> runLocalEngineUpgrade(port, workspaceDir) }
                            .setNegativeButton("关闭", null)
                            .show()
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    checkingLocalUpdate = false
                    tvLocalUpdateAction.text = "检查"
                    val err = e.message ?: e.javaClass.simpleName
                    AlertDialog.Builder(this)
                        .setTitle("本机引擎更新出错")
                        .setMessage(err)
                        .setPositiveButton("重试") { _, _ -> runLocalEngineUpgrade(port, workspaceDir) }
                        .setNegativeButton("关闭", null)
                        .show()
                }
            }
        }.start()
    }

    private fun refreshKeyStatus(cfg: TunnelConfig) {
        if (cfg.privateKeyPem.isBlank()) {
            tvKeyStatus.text = "尚未配置密钥"
        } else {
            val preview = cfg.publicKeyOpenSsh.take(44).ifBlank { "已保存私钥（${cfg.privateKeyPem.length} 字节）" }
            tvKeyStatus.text = "$preview…"
        }
    }

    private fun saveFormToStore(): TunnelConfig {
        val prev = store.load()
        val useJump = swUseJump.isChecked
        val updated = prev.copy(
            connectionMode = selectedMode,
            localGatewayPort = etLocalPort.text.toString().toIntOrNull()?.coerceIn(1, 65535)
                ?: ConfigStore.DEFAULT_LOCAL_PORT,
            localWorkspaceDir = etLocalWorkspace.text.toString().trim()
                .ifEmpty { ConfigStore.DEFAULT_LOCAL_WORKSPACE },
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
                Toast.makeText(this, "已生成 Ed25519 密钥并自动复制公钥", Toast.LENGTH_LONG).show()
            } catch (e: Throwable) {
                Toast.makeText(this, "生成密钥失败：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        if (prev.privateKeyPem.isNotBlank()) {
            AlertDialog.Builder(this)
                .setTitle("覆盖已有密钥？")
                .setMessage("重新生成后需要把新公钥重新写入目标主机。")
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
        val dotColor = when (snap.phase) {
            TunnelPhase.CONNECTED -> ContextCompat.getColor(this, R.color.apple_green)
            TunnelPhase.CONNECTING -> ContextCompat.getColor(this, R.color.apple_blue)
            TunnelPhase.ERROR -> ContextCompat.getColor(this, R.color.apple_red)
            TunnelPhase.DISCONNECTED -> ContextCompat.getColor(this, R.color.apple_label_tertiary)
        }
        vStatusDot.backgroundTintList = ColorStateList.valueOf(dotColor)

        val isLocalSelected = selectedMode == ConfigStore.MODE_LOCAL
        tvConnectionState.text = when (snap.phase) {
            TunnelPhase.DISCONNECTED -> if (isLocalSelected) "平板本机待启动" else "未连接远程主机"
            TunnelPhase.CONNECTING -> snap.message.ifBlank { "正在连接…" }
            TunnelPhase.CONNECTED -> snap.message.ifBlank { "已连接" }
            TunnelPhase.ERROR -> snap.message.ifBlank { "连接出错" }
        }

        val hasLogs = snap.logs.isNotEmpty()
        tvToggleLog.visibility = if (hasLogs) View.VISIBLE else View.GONE
        if (hasLogs) {
            tvLog.text = snap.logs.takeLast(8).joinToString("\n")
            if (snap.phase == TunnelPhase.ERROR && !logExpanded) {
                logExpanded = true
            }
            tvLog.visibility = if (logExpanded) View.VISIBLE else View.GONE
            tvToggleLog.text = if (logExpanded) "收起" else "日志"
        } else {
            tvLog.visibility = View.GONE
        }

        when (snap.phase) {
            TunnelPhase.CONNECTED -> {
                btnConnect.isEnabled = true
                btnConnect.text = if (snap.connectionMode == selectedMode) {
                    if (isLocalSelected) "进入 哈基米" else "进入远程 哈基米"
                } else {
                    if (isLocalSelected) "切换到平板本机" else "切换到远程 SSH"
                }
                btnDisconnect.visibility = View.VISIBLE
                if (autoOpenOnConnect && snap.localPort > 0) {
                    autoOpenOnConnect = false
                    openWorkspace(snap.localPort)
                }
            }
            TunnelPhase.CONNECTING -> {
                btnConnect.isEnabled = false
                btnConnect.text = if (snap.connectionMode == ConfigStore.MODE_LOCAL) "正在启动本机引擎…" else "正在建立连接…"
                btnDisconnect.visibility = View.VISIBLE
            }
            else -> {
                btnConnect.isEnabled = true
                btnConnect.text = if (isLocalSelected) "启动 哈基米" else "连接 哈基米"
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

    private fun launchT3FromMain() {
        if (!T3TunnelService.launchT3App(this)) {
            Toast.makeText(this, "T3 隧道已连通，但未检测到 T3 Code App", Toast.LENGTH_LONG).show()
        }
    }

    private fun showT3TunnelPanelDialog() {
        val d = resources.displayMetrics.density
        val labelColor = ContextCompat.getColor(this, R.color.apple_label)
        val subColor = ContextCompat.getColor(this, R.color.apple_label_secondary)
        val blueColor = ContextCompat.getColor(this, R.color.apple_blue)
        val redColor = ContextCompat.getColor(this, R.color.apple_red)
        val redSoft = ContextCompat.getColor(this, R.color.apple_red_soft)
        val subtleBg = ContextCompat.getColor(this, R.color.apple_surface_subtle)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((22f * d).toInt(), (14f * d).toInt(), (22f * d).toInt(), (6f * d).toInt())
        }

        val tvStatus = TextView(this).apply {
            textSize = 13.5f
            setTextColor(subColor)
            setPadding(0, 0, 0, (12f * d).toInt())
        }
        root.addView(tvStatus)

        val tvLogBox = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(subColor)
            setBackgroundResource(R.drawable.bg_apple_field)
            setPadding((10f * d).toInt(), (8f * d).toInt(), (10f * d).toInt(), (8f * d).toInt())
            maxLines = 6
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (12f * d).toInt() }
        }
        root.addView(tvLogBox)

        val btnOpenVpn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = "打开内网 VPN 并自动连接"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, R.color.apple_orange))
            cornerRadius = (12f * d).toInt()
            insetTop = 0
            insetBottom = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (44f * d).toInt()
            ).apply { bottomMargin = (8f * d).toInt() }
            setOnClickListener {
                val vpnApp = t3DialogPendingVpnApp ?: return@setOnClickListener
                requestNotificationPermissionIfNeeded()
                autoLaunchT3OnConnect = false
                if (FlClashAutoStarter.isVpnActive(this@MainActivity)) {
                    FlClashAutoStarter.stopSilentlyAsync(this@MainActivity)
                }
                if (!T3TunnelService.snapshot.waitingForVpn) {
                    T3TunnelService.startWaitingForVpn(
                        context = this@MainActivity,
                        vpnLabel = vpnApp.label,
                        autoLaunchT3 = true
                    )
                }
                val ok = VpnHelper.launchVpnApp(this@MainActivity, vpnApp.packageName)
                if (!ok) {
                    T3TunnelService.stopTunnel(this@MainActivity)
                    Toast.makeText(this@MainActivity, "无法打开 ${vpnApp.label}", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                t3Dialog?.dismiss()
                Toast.makeText(
                    this@MainActivity,
                    "请在 ${vpnApp.label} 中连接内网，连通后将自动建立 T3 隧道",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        root.addView(btnOpenVpn)

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (10f * d).toInt() }
        }
        val btnLaunch = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = "启动 T3"
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(blueColor)
            cornerRadius = (12f * d).toInt()
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(0, (44f * d).toInt(), 1f)
            setOnClickListener {
                val cur = T3TunnelService.snapshot
                if (cur.phase == TunnelPhase.CONNECTED) {
                    t3Dialog?.dismiss()
                    launchT3FromMain()
                    return@setOnClickListener
                }
                if (selectedMode == ConfigStore.MODE_SSH) {
                    saveFormToStore()
                }
                requestNotificationPermissionIfNeeded()
                autoLaunchT3OnConnect = true
                T3TunnelService.startTunnel(this@MainActivity)
            }
        }
        val btnStop = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = "断开"
            textSize = 14f
            setTextColor(redColor)
            backgroundTintList = ColorStateList.valueOf(redSoft)
            cornerRadius = (12f * d).toInt()
            insetTop = 0
            insetBottom = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                (44f * d).toInt()
            ).apply { marginStart = (8f * d).toInt() }
            setOnClickListener {
                autoLaunchT3OnConnect = false
                T3TunnelService.stopTunnel(this@MainActivity)
            }
        }
        actionRow.addView(btnLaunch)
        actionRow.addView(btnStop)
        root.addView(actionRow)

        val toolsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val btnPin = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = "固定到桌面"
            textSize = 13f
            setTextColor(labelColor)
            backgroundTintList = ColorStateList.valueOf(subtleBg)
            cornerRadius = (10f * d).toInt()
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(0, (40f * d).toInt(), 1f)
            setOnClickListener {
                val (_, msg) = T3LauncherActivity.requestPinDesktopShortcut(this@MainActivity)
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
            }
        }
        val btnCfg = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = "端口与主机配置"
            textSize = 13f
            setTextColor(labelColor)
            backgroundTintList = ColorStateList.valueOf(subtleBg)
            cornerRadius = (10f * d).toInt()
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(0, (40f * d).toInt(), 1f).apply {
                marginStart = (8f * d).toInt()
            }
            setOnClickListener {
                t3Dialog?.dismiss()
                showT3ConfigDialog()
            }
        }
        toolsRow.addView(btnPin)
        toolsRow.addView(btnCfg)
        root.addView(toolsRow)

        t3DialogStatusView = tvStatus
        t3DialogLogView = tvLogBox
        t3DialogVpnBtn = btnOpenVpn
        t3DialogLaunchBtn = btnLaunch
        t3DialogStopBtn = btnStop

        val dlg = AlertDialog.Builder(this)
            .setTitle("T3 Code 快捷隧道")
            .setView(root)
            .setNegativeButton("关闭", null)
            .create()
        dlg.setOnDismissListener {
            t3Dialog = null
            t3DialogStatusView = null
            t3DialogLogView = null
            t3DialogVpnBtn = null
            t3DialogLaunchBtn = null
            t3DialogStopBtn = null
            t3DialogPendingVpnApp = null
        }
        t3Dialog = dlg
        dlg.show()
        renderT3Snapshot(T3TunnelService.snapshot)
    }

    private fun renderT3Snapshot(snap: T3TunnelSnapshot) {
        if (!::vT3StatusDot.isInitialized) return
        val dotColor = when (snap.phase) {
            TunnelPhase.CONNECTED -> ContextCompat.getColor(this, R.color.apple_green)
            TunnelPhase.CONNECTING -> ContextCompat.getColor(this, R.color.apple_blue)
            TunnelPhase.ERROR -> ContextCompat.getColor(this, R.color.apple_red)
            TunnelPhase.DISCONNECTED -> ContextCompat.getColor(this, R.color.apple_label_tertiary)
        }
        vT3StatusDot.backgroundTintList = ColorStateList.valueOf(dotColor)

        val cfg = store.load()
        val endpoint = T3TunnelService.resolveSshEndpoint(cfg)
        val idleSummary = if (endpoint != null) {
            "未连接 · ${cfg.t3Forwards}"
        } else {
            "可选 · 复用 SSH 密钥转发端口"
        }
        val stateText = when (snap.phase) {
            TunnelPhase.DISCONNECTED -> idleSummary
            TunnelPhase.CONNECTING -> snap.message.ifBlank { "正在建立 T3 隧道…" }
            TunnelPhase.CONNECTED -> snap.message.ifBlank { "已连接" }
            TunnelPhase.ERROR -> snap.message.ifBlank { "连接失败" }
        }
        tvT3State.text = stateText.lineSequence().firstOrNull().orEmpty()

        tvT3RowAction.text = when {
            snap.phase == TunnelPhase.CONNECTED -> "已连 ›"
            snap.waitingForVpn -> "等 VPN ›"
            snap.phase == TunnelPhase.CONNECTING -> "连接中 ›"
            snap.phase == TunnelPhase.ERROR -> "异常 ›"
            else -> "管理 ›"
        }
        tvT3RowAction.setTextColor(
            ContextCompat.getColor(
                this,
                when (snap.phase) {
                    TunnelPhase.CONNECTED -> R.color.apple_green
                    TunnelPhase.CONNECTING -> R.color.apple_blue
                    TunnelPhase.ERROR -> R.color.apple_red
                    TunnelPhase.DISCONNECTED -> R.color.apple_label_secondary
                }
            )
        )

        // Sync open panel dialog if visible
        t3DialogStatusView?.text = buildString {
            append(stateText)
            if (snap.phase == TunnelPhase.DISCONNECTED && endpoint != null) {
                append("\nSSH 入口：${endpoint.sourceLabel}（${endpoint.user}@${endpoint.host}:${endpoint.port}）")
            }
        }
        val hasLogs = snap.logs.isNotEmpty()
        t3DialogLogView?.apply {
            visibility = if (hasLogs) View.VISIBLE else View.GONE
            if (hasLogs) text = snap.logs.takeLast(6).joinToString("\n")
        }
        val suggestedVpn = if (
            endpoint != null &&
            (snap.waitingForVpn || (snap.phase == TunnelPhase.ERROR && snap.needsIntranetVpn))
        ) {
            VpnHelper.resolvePreferredIntranetVpn(this, cfg.t3VpnPackage, endpoint.host)
        } else {
            null
        }
        t3DialogPendingVpnApp = suggestedVpn
        t3DialogVpnBtn?.apply {
            if (suggestedVpn != null) {
                visibility = View.VISIBLE
                text = "打开${suggestedVpn.label}（连通后自动进 T3）"
            } else {
                visibility = View.GONE
            }
        }
        when (snap.phase) {
            TunnelPhase.CONNECTED -> {
                t3DialogLaunchBtn?.apply { isEnabled = true; text = "打开 T3" }
                t3DialogStopBtn?.apply { visibility = View.VISIBLE; text = "断开" }
                if (autoLaunchT3OnConnect) {
                    autoLaunchT3OnConnect = false
                    t3Dialog?.dismiss()
                    launchT3FromMain()
                }
            }
            TunnelPhase.CONNECTING -> {
                if (snap.waitingForVpn) {
                    t3DialogLaunchBtn?.apply { isEnabled = true; text = "立即重试" }
                    t3DialogStopBtn?.apply { visibility = View.VISIBLE; text = "取消等待" }
                } else {
                    t3DialogLaunchBtn?.apply { isEnabled = false; text = "连接中…" }
                    t3DialogStopBtn?.apply { visibility = View.VISIBLE; text = "断开" }
                }
            }
            else -> {
                t3DialogLaunchBtn?.apply {
                    isEnabled = true
                    text = if (snap.phase == TunnelPhase.ERROR) "重试启动 T3" else "启动 T3"
                }
                t3DialogStopBtn?.visibility = View.GONE
                if (snap.phase == TunnelPhase.ERROR) {
                    autoLaunchT3OnConnect = false
                }
            }
        }
    }

    private fun showT3ConfigDialog() {
        val cfg = store.load()
        val d = resources.displayMetrics.density
        val scroll = android.widget.ScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((22f * d).toInt(), (14f * d).toInt(), (22f * d).toInt(), (4f * d).toInt())
        }
        scroll.addView(container)
        val endpoint = T3TunnelService.resolveSshEndpoint(cfg)
        val tvHint = TextView(this).apply {
            text = if (endpoint != null) {
                "当前 SSH 入口：${endpoint.sourceLabel}（${endpoint.user}@${endpoint.host}:${endpoint.port}）\n下方独立主机留空则自动复用已有配置与私钥；多台电脑可用逗号分隔多条端口规则（如 3773:13773,3774:13774）。"
            } else {
                "尚未检测到跳板机/目标机配置，请在下方填写或先在「远程 SSH」页保存。"
            }
            textSize = 12.5f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.apple_label_secondary))
            setPadding(0, 0, 0, (12f * d).toInt())
        }
        container.addView(tvHint)

        fun addField(label: String, hint: String, initial: String, numeric: Boolean = false): EditText {
            container.addView(TextView(this).apply {
                text = label
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.apple_label))
                setPadding(0, (4f * d).toInt(), 0, (4f * d).toInt())
            })
            val et = EditText(this).apply {
                this.hint = hint
                setText(initial)
                isSingleLine = true
                if (numeric) {
                    inputType = android.text.InputType.TYPE_CLASS_NUMBER
                }
            }
            container.addView(et)
            return et
        }

        val etForwards = addField(
            "端口转发规则（本地端口:远端端口，多台用逗号分隔）",
            "3773:3773 或 3773:13773,3774:13774",
            cfg.t3Forwards
        )
        val etHost = addField(
            "独立 SSH 主机（可选，留空复用跳板机）",
            "<JUMP_HOST>",
            cfg.t3SshHost
        )
        val etPort = addField(
            "独立 SSH 端口（可选，留空默认 22）",
            "22",
            if (cfg.t3SshPort > 0) cfg.t3SshPort.toString() else "",
            numeric = true
        )
        val etUser = addField(
            "独立 SSH 用户名（可选，留空复用跳板机）",
            "<JUMP_USER>",
            cfg.t3SshUser
        )

        val discoveredVpns = VpnHelper.discoverIntranetVpnApps(this)
        var selectedVpnPkg = cfg.t3VpnPackage

        fun formatVpnSelectionLabel(pkg: String): String {
            if (pkg.equals(VpnHelper.VPN_PREF_NONE, ignoreCase = true)) return "不联动（仅手动连接）"
            if (pkg.isBlank()) {
                val targetHost = etHost.text?.toString()?.trim().orEmpty().ifEmpty { endpoint?.host.orEmpty() }
                val autoApp = VpnHelper.resolvePreferredIntranetVpn(discoveredVpns, VpnHelper.VPN_PREF_AUTO, targetHost)
                return if (autoApp != null) "自动识别（当前：${autoApp.label}）" else "自动识别（未检测到其他 VPN）"
            }
            val matched = discoveredVpns.firstOrNull { it.packageName == pkg }
            return matched?.label ?: pkg
        }

        container.addView(TextView(this).apply {
            text = "前置内网 VPN（内网不可达时一键跳转并自动续连）"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.apple_label))
            setPadding(0, (10f * d).toInt(), 0, (4f * d).toInt())
        })
        val btnVpnPicker = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = formatVpnSelectionLabel(selectedVpnPkg)
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.apple_label))
            backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, R.color.apple_surface_subtle))
            cornerRadius = (10f * d).toInt()
            insetTop = 0
            insetBottom = 0
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (40f * d).toInt()
            )
            setOnClickListener {
                val labels = mutableListOf<String>()
                val values = mutableListOf<String>()
                val curHost = etHost.text?.toString()?.trim().orEmpty().ifEmpty { endpoint?.host.orEmpty() }
                val autoApp = VpnHelper.resolvePreferredIntranetVpn(discoveredVpns, VpnHelper.VPN_PREF_AUTO, curHost)
                labels.add(if (autoApp != null) "自动识别（${autoApp.label}）" else "自动识别")
                values.add(VpnHelper.VPN_PREF_AUTO)
                for (app in discoveredVpns) {
                    labels.add("${app.label}（${app.packageName}）")
                    values.add(app.packageName)
                }
                labels.add("不联动（仅手动连接）")
                values.add(VpnHelper.VPN_PREF_NONE)
                val checkedIdx = values.indexOfFirst { it.equals(selectedVpnPkg, ignoreCase = true) }.coerceAtLeast(0)
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("选择 T3 前置内网 VPN")
                    .setSingleChoiceItems(labels.toTypedArray(), checkedIdx) { dialog, which ->
                        selectedVpnPkg = values[which]
                        this.text = formatVpnSelectionLabel(selectedVpnPkg)
                        dialog.dismiss()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
        container.addView(btnVpnPicker)

        AlertDialog.Builder(this)
            .setTitle("T3 Code 隧道配置")
            .setView(scroll)
            .setPositiveButton("保存") { _, _ ->
                val rawFw = etForwards.text.toString().trim().ifEmpty { ConfigStore.DEFAULT_T3_FORWARDS }
                try {
                    val parsed = T3TunnelService.parsePortForwards(rawFw)
                    val normFw = T3TunnelService.formatForwardsText(parsed)
                    val portVal = etPort.text.toString().trim().toIntOrNull()?.coerceIn(1, 65535) ?: 0
                    store.saveT3Prefs(
                        forwards = normFw,
                        sshHost = etHost.text.toString().trim(),
                        sshPort = portVal,
                        sshUser = etUser.text.toString().trim(),
                        vpnPackage = selectedVpnPkg
                    )
                    renderT3Snapshot(T3TunnelService.snapshot)
                    val tip = if (T3TunnelService.snapshot.phase == TunnelPhase.CONNECTED) {
                        "已保存，断开后重新启动 T3 生效"
                    } else {
                        "T3 隧道配置已保存"
                    }
                    Toast.makeText(this, tip, Toast.LENGTH_SHORT).show()
                } catch (e: Throwable) {
                    Toast.makeText(this, e.message ?: "配置无效", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
    }
}
