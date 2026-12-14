package com.hakimi.remote

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.abs

class WebWorkspaceActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PORT = "extra_local_port"
        const val EXTRA_CASCADE_ID = "extra_cascade_id"

        @Volatile
        var isInstanceAlive: Boolean = false
            private set
    }

    private lateinit var rootWorkspace: View
    private lateinit var webView: WebView
    private lateinit var store: ConfigStore
    private var localPort: Int = 0
    private var desiredCascadeId: String = ""
    private var hideStatusBar: Boolean = true
    private var isDisconnectingByUser: Boolean = false
    private var autoReconnectPending: Boolean = false
    private var sawConnectingForReconnect: Boolean = false
    private var initialLoadDeferred: Boolean = false
    private var hasCompletedCleanLoad: Boolean = false
    private var isLoadInFlight: Boolean = false
    private var hadMainLoadError: Boolean = false
    private var subresourceRetryCount: Int = 0
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebPermissionRequest: PermissionRequest? = null

    private val tunnelListener: (TunnelSnapshot) -> Unit = { snap ->
        runOnUiThread { handleTunnelSnapshot(snap) }
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val req = pendingWebPermissionRequest
        pendingWebPermissionRequest = null
        if (req == null) return@registerForActivityResult
        try {
            if (granted) {
                req.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
            } else {
                req.deny()
                Toast.makeText(this, "未授予麦克风权限，无法录制语音", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Throwable) {
        }
    }

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = filePathCallback
        filePathCallback = null
        if (cb == null) return@registerForActivityResult
        val data = result.data
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, data)
        cb.onReceiveValue(uris)
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isInstanceAlive = true
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        setContentView(R.layout.activity_web_workspace)

        store = ConfigStore(this)
        hideStatusBar = store.load().hideStatusBar
        rootWorkspace = findViewById(R.id.rootWorkspace)
        ViewCompat.setOnApplyWindowInsetsListener(rootWorkspace) { v, insets ->
            val mask = if (hideStatusBar) {
                WindowInsetsCompat.Type.navigationBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            } else {
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            }
            val bars = insets.getInsets(mask)
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        applySystemBarMode(hideStatusBar)

        localPort = intent.getIntExtra(EXTRA_PORT, SshTunnelService.snapshot.localPort)
        if (localPort <= 0) {
            Toast.makeText(this, "SSH 隧道尚未就绪", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        webView = findViewById(R.id.webView)
        if ((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        configureWebView()
        applyZoomPreset(store.load().zoomPreset, reload = false)
        desiredCascadeId = intent.getStringExtra(EXTRA_CASCADE_ID)?.trim().orEmpty()
        val snap = SshTunnelService.snapshot
        if (snap.phase == TunnelPhase.CONNECTED && snap.localPort > 0) {
            localPort = snap.localPort
            initialLoadDeferred = false
            loadWorkspaceUrl(localPort, desiredCascadeId)
        } else {
            // Defer initial load until SshTunnelService finishes syncing/connecting so WebView
            // never starts downloading the 14MB /main.js from a gateway that is about to restart.
            initialLoadDeferred = true
            if (snap.phase == TunnelPhase.CONNECTING) {
                autoReconnectPending = true
                sawConnectingForReconnect = true
            }
        }

        val fab = findViewById<TextView>(R.id.fabMenu)
        var dY = 0f
        var downRawY = 0f
        var moved = false
        fab.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    dY = v.y - event.rawY
                    downRawY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(event.rawY - downRawY) > 12f) moved = true
                    val parentH = (v.parent as? View)?.height ?: resources.displayMetrics.heightPixels
                    val maxY = (parentH - v.height - 16).coerceAtLeast(16).toFloat()
                    v.y = (event.rawY + dY).coerceIn(16f, maxY)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) showQuickMenu()
                    true
                }
                else -> false
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    // Keep workspace alive in background so returning via launcher icon resumes seamlessly
                    moveTaskToBack(true)
                }
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val newPort = intent.getIntExtra(EXTRA_PORT, SshTunnelService.snapshot.localPort)
        val cascadeId = intent.getStringExtra(EXTRA_CASCADE_ID)?.trim().orEmpty()
        if (cascadeId.isNotEmpty()) {
            desiredCascadeId = cascadeId
        }
        if (newPort <= 0) return
        val snap = SshTunnelService.snapshot
        if (snap.phase != TunnelPhase.CONNECTED) {
            localPort = newPort
            initialLoadDeferred = true
            return
        }
        if (newPort == localPort && cascadeId.isNotEmpty() && hasCompletedCleanLoad && !initialLoadDeferred && !autoReconnectPending) {
            // Instant (<50ms) client-side SPA switch without cold-reloading the 14MB main bundle.
            val spaJs = WorkspaceNavPolicy.buildSpaNavigateJs(cascadeId)
            webView.evaluateJavascript(spaJs) { result ->
                if (result != "\"spa\"") {
                    loadWorkspaceUrl(localPort, cascadeId)
                }
            }
            return
        }
        if (newPort != localPort || cascadeId.isNotEmpty() || !hasCompletedCleanLoad) {
            localPort = newPort
            loadWorkspaceUrl(localPort, cascadeId)
        }
    }

    private fun loadWorkspaceUrl(port: Int, cascadeId: String) {
        if (port <= 0) return
        localPort = port
        initialLoadDeferred = false
        hadMainLoadError = false
        isLoadInFlight = true
        webView.loadUrl(WorkspaceNavPolicy.buildTargetUrl(port, cascadeId))
    }

    private fun reloadWorkspaceClean() {
        val cur = webView.url?.trim().orEmpty()
        val prefix = "http://127.0.0.1:$localPort/"
        val cleanUrl = if (cur.startsWith(prefix)) {
            WorkspaceNavPolicy.stripUrlHash(cur)
        } else {
            WorkspaceNavPolicy.buildTargetUrl(localPort, desiredCascadeId)
        }
        hadMainLoadError = false
        isLoadInFlight = true
        subresourceRetryCount = 0
        webView.loadUrl(cleanUrl)
    }

    override fun onStart() {
        super.onStart()
        SshTunnelService.addListener(tunnelListener)
    }

    override fun onStop() {
        SshTunnelService.removeListener(tunnelListener)
        super.onStop()
    }

    inner class HakimiAndroidBridge {
        @JavascriptInterface
        fun openExternalUrl(rawUrl: String?) {
            val url = rawUrl?.trim().orEmpty()
            if (!url.startsWith("https://")) return
            runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                } catch (e: Throwable) {
                    Toast.makeText(this@WebWorkspaceActivity, "无法打开浏览器：${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        webView.addJavascriptInterface(HakimiAndroidBridge(), "HakimiAndroid")
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                isLoadInFlight = true
                hadMainLoadError = false
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                val req = request ?: return
                if (req.isForMainFrame) {
                    hadMainLoadError = true
                    hasCompletedCleanLoad = false
                    isLoadInFlight = false
                } else if (WorkspaceNavPolicy.isCriticalAssetPath(req.url?.path)) {
                    hadMainLoadError = true
                    hasCompletedCleanLoad = false
                    if (!autoReconnectPending &&
                        subresourceRetryCount < 1 &&
                        SshTunnelService.snapshot.phase == TunnelPhase.CONNECTED
                    ) {
                        subresourceRetryCount++
                        webView.postDelayed({
                            if (!isFinishing && !isDestroyed && !hasCompletedCleanLoad && !autoReconnectPending) {
                                reloadWorkspaceClean()
                            }
                        }, 800L)
                    }
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                isLoadInFlight = false
                val okOrigin = url?.startsWith("http://127.0.0.1:$localPort") == true
                if (!hadMainLoadError && okOrigin) {
                    hasCompletedCleanLoad = true
                    subresourceRetryCount = 0
                }
                injectViewportForPreset(store.load().zoomPreset)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                val host = uri.host ?: ""
                if (host == "127.0.0.1" || host == "localhost") {
                    return false
                }
                if (uri.scheme == "http" || uri.scheme == "https") {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                    } catch (_: Throwable) {
                    }
                    return true
                }
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                runOnUiThread {
                    val host = request.origin?.host?.lowercase().orEmpty()
                    val isLoopback = host == "127.0.0.1" || host == "localhost"
                    val wantsAudio = request.resources?.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE) == true
                    if (!isLoopback || !wantsAudio) {
                        request.deny()
                        return@runOnUiThread
                    }
                    val hasRecordAudio = ContextCompat.checkSelfPermission(
                        this@WebWorkspaceActivity,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                    if (hasRecordAudio) {
                        request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                    } else {
                        try {
                            pendingWebPermissionRequest?.deny()
                        } catch (_: Throwable) {
                        }
                        pendingWebPermissionRequest = request
                        audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest?) {
                if (request != null && pendingWebPermissionRequest === request) {
                    pendingWebPermissionRequest = null
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                return try {
                    val intent = params?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                    filePickerLauncher.launch(intent)
                    true
                } catch (_: Throwable) {
                    filePathCallback = null
                    false
                }
            }
        }
    }

    private fun injectViewportForPreset(preset: Int) {
        val viewportContent = when (preset) {
            1 -> "width=780, viewport-fit=cover, interactive-widget=resizes-content"
            2 -> "width=1180, viewport-fit=cover, interactive-widget=resizes-content"
            else -> "width=device-width, initial-scale=1.0, viewport-fit=cover, interactive-widget=resizes-content"
        }
        val js = """
            (function(){
              var m = document.querySelector('meta[name="viewport"]');
              if (!m) {
                m = document.createElement('meta');
                m.name = 'viewport';
                document.head && document.head.appendChild(m);
              }
              if (m) m.setAttribute('content', '$viewportContent');
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun applyZoomPreset(preset: Int, reload: Boolean) {
        store.saveZoomPreset(preset)
        // Always use a Linux desktop Chrome UA so Antigravity web UI classifies the host as
        // Web.Desktop (not Web.Mobile via Android / Macintosh+maxTouchPoints), unlocking desktop
        // composer controls like the Turbo/Auto permissions preset selector even on 576dp tablets,
        // while viewport width still drives responsive narrow/wide layout cleanly.
        val desktopLinuxUa =
            "Mozilla/5.0 (X11; Linux aarch64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
        webView.settings.userAgentString = desktopLinuxUa
        webView.setInitialScale(0)
        if (reload) {
            injectViewportForPreset(preset)
            reloadWorkspaceClean()
        }
    }

    private fun applySystemBarMode(hide: Boolean) {
        hideStatusBar = hide
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = false
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (hide) {
            controller.hide(WindowInsetsCompat.Type.statusBars())
        } else {
            controller.show(WindowInsetsCompat.Type.statusBars())
        }
        ViewCompat.requestApplyInsets(rootWorkspace)
    }

    override fun onResume() {
        super.onResume()
        WorkspaceNavPolicy.markWorkspaceForeground()
        val cfg = store.load()
        applySystemBarMode(cfg.hideStatusBar)
        val snap = SshTunnelService.snapshot
        val activeMode = FlClashAutoStarter.resolveEffectiveMode(
            configuredMode = cfg.connectionMode,
            activeTunnelPhase = snap.phase,
            activeTunnelMode = snap.connectionMode
        )
        if (activeMode == ConfigStore.MODE_LOCAL) {
            FlClashAutoStarter.ensureStartedAsync(this, modeOverride = activeMode)
        }
        AppUpdater.resumePendingInstallIfPermitted(this)
        ensureTunnelAliveOnResume()
    }

    private fun ensureTunnelAliveOnResume() {
        if (isDisconnectingByUser) return
        val snap = SshTunnelService.snapshot
        when {
            snap.phase == TunnelPhase.CONNECTED && snap.localPort > 0 -> {
                val wasReconnecting = autoReconnectPending
                autoReconnectPending = false
                sawConnectingForReconnect = false
                if (WorkspaceNavPolicy.shouldLoadOnConnected(
                        initialLoadDeferred = initialLoadDeferred,
                        wasReconnecting = wasReconnecting,
                        currentPort = localPort,
                        newPort = snap.localPort,
                        hasCompletedCleanLoad = hasCompletedCleanLoad,
                        isLoadInFlight = isLoadInFlight
                    )
                ) {
                    loadWorkspaceUrl(snap.localPort, desiredCascadeId)
                }
            }
            snap.phase == TunnelPhase.CONNECTING -> {
                autoReconnectPending = true
                sawConnectingForReconnect = true
            }
            snap.phase == TunnelPhase.DISCONNECTED || snap.phase == TunnelPhase.ERROR -> {
                val cfg = store.load()
                if (!SshTunnelService.lastDisconnectWasManual && cfg.isReadyForAutoConnect()) {
                    if (!autoReconnectPending) {
                        autoReconnectPending = true
                        sawConnectingForReconnect = false
                        val reconnectMsg = if (cfg.isLocalMode()) {
                            "本机引擎连接已断开，正在自动恢复…"
                        } else {
                            "SSH 隧道已断开，正在自动重连…"
                        }
                        Toast.makeText(this, reconnectMsg, Toast.LENGTH_SHORT).show()
                        SshTunnelService.startTunnel(this)
                    }
                } else {
                    openConfigPage(finishWorkspace = true)
                }
            }
        }
    }

    private fun handleTunnelSnapshot(snap: TunnelSnapshot) {
        if (isDisconnectingByUser || isFinishing || isDestroyed) return
        when (snap.phase) {
            TunnelPhase.CONNECTING -> {
                if (autoReconnectPending) {
                    sawConnectingForReconnect = true
                }
            }
            TunnelPhase.CONNECTED -> {
                if (snap.localPort > 0) {
                    val wasReconnecting = autoReconnectPending
                    val wasDeferred = initialLoadDeferred
                    autoReconnectPending = false
                    sawConnectingForReconnect = false
                    if (WorkspaceNavPolicy.shouldLoadOnConnected(
                            initialLoadDeferred = wasDeferred,
                            wasReconnecting = wasReconnecting,
                            currentPort = localPort,
                            newPort = snap.localPort,
                            hasCompletedCleanLoad = hasCompletedCleanLoad,
                            isLoadInFlight = isLoadInFlight
                        )
                    ) {
                        loadWorkspaceUrl(snap.localPort, desiredCascadeId)
                        if (wasReconnecting && !wasDeferred) {
                            val msg = if (snap.connectionMode == ConfigStore.MODE_LOCAL) {
                                "本机引擎已恢复连接"
                            } else {
                                "SSH 隧道已恢复连接"
                            }
                            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            TunnelPhase.ERROR -> {
                if (autoReconnectPending && sawConnectingForReconnect) {
                    autoReconnectPending = false
                    sawConnectingForReconnect = false
                    Toast.makeText(this, snap.message, Toast.LENGTH_LONG).show()
                    openConfigPage(finishWorkspace = true)
                }
            }
            TunnelPhase.DISCONNECTED -> {
                if (SshTunnelService.lastDisconnectWasManual) {
                    openConfigPage(finishWorkspace = true)
                }
            }
        }
    }

    private fun openConfigPage(finishWorkspace: Boolean) {
        val intent = Intent(this, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_STAY_ON_CONFIG, true)
            addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(intent)
        if (finishWorkspace) {
            finish()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applySystemBarMode(hideStatusBar)
        }
    }

    private fun showQuickMenu() {
        val curCfg = store.load()
        val snap = SshTunnelService.snapshot
        val isLocal = snap.connectionMode == ConfigStore.MODE_LOCAL
        val curPreset = curCfg.zoomPreset
        val curHideBar = curCfg.hideStatusBar
        val presetLabels = arrayOf("自适应视图", "平板宽屏 (780px)", "桌面全景 (1180px)")
        val itemsList = mutableListOf(
            "切换视图（当前：${presetLabels[curPreset.coerceIn(0, 2)]}）",
            "隐藏顶部状态栏（当前：${if (curHideBar) "已隐藏" else "显示中"}）",
            "刷新页面"
        )
        if (isLocal) {
            itemsList.add("重启平板本机引擎")
        }
        itemsList.add("检查应用更新 (v${BuildConfig.VERSION_NAME})")
        itemsList.add(if (isLocal) "返回配置页 / 切换远程 Mac" else "返回配置页 / 切换平板本机")
        itemsList.add(if (isLocal) "停止本机连接并返回配置" else "断开 SSH 隧道并退出")

        val titlePrefix = if (isLocal) "哈基米本机" else "哈基米远程"
        AlertDialog.Builder(this)
            .setTitle("$titlePrefix · ${snap.remoteHostLabel.ifBlank { if (isLocal) "平板本机" else "Mac" }}")
            .setItems(itemsList.toTypedArray()) { _, which ->
                val offset = if (isLocal) 1 else 0
                when {
                    which == 0 -> {
                        val next = (curPreset + 1) % 3
                        applyZoomPreset(next, reload = true)
                        Toast.makeText(this, "已切换为：${presetLabels[next]}", Toast.LENGTH_SHORT).show()
                    }
                    which == 1 -> {
                        val nextHide = !curHideBar
                        store.saveHideStatusBar(nextHide)
                        applySystemBarMode(nextHide)
                        Toast.makeText(
                            this,
                            if (nextHide) "已隐藏顶部状态栏（顶部下拉可临时查看）" else "已恢复显示顶部状态栏",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    which == 2 -> reloadWorkspaceClean()
                    isLocal && which == 3 -> restartLocalEngineAndReload()
                    which == 3 + offset -> AppUpdater.checkAndPrompt(this, silent = false)
                    which == 4 + offset -> openConfigPage(finishWorkspace = false)
                    which == 5 + offset -> {
                        isDisconnectingByUser = true
                        SshTunnelService.stopTunnel(this)
                        openConfigPage(finishWorkspace = true)
                    }
                }
            }
            .show()
    }

    private fun restartLocalEngineAndReload() {
        val port = localPort
        if (port <= 0) return
        Toast.makeText(this, "正在重启平板本机引擎…", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val res = SshTunnelService.postLocalGatewayApi(port, "restart-ls", "{}", 30_000)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (res.optBoolean("ok", false)) {
                        Toast.makeText(this, "本机引擎已重启，正在刷新…", Toast.LENGTH_SHORT).show()
                        reloadWorkspaceClean()
                    } else {
                        Toast.makeText(this, "重启失败：${res.optString("error", "未知错误")}", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(this, "重启失败：${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    override fun onDestroy() {
        isInstanceAlive = false
        WorkspaceNavPolicy.clearWorkspaceIfDestroyed()
        try {
            pendingWebPermissionRequest?.deny()
        } catch (_: Throwable) {
        }
        pendingWebPermissionRequest = null
        webView.destroy()
        super.onDestroy()
    }
}
