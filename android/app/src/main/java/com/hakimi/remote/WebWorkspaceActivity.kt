package com.hakimi.remote

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.abs

class WebWorkspaceActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PORT = "extra_local_port"
    }

    private lateinit var rootWorkspace: View
    private lateinit var webView: WebView
    private lateinit var store: ConfigStore
    private var localPort: Int = 0
    private var hideStatusBar: Boolean = true
    private var isDisconnectingByUser: Boolean = false
    private var autoReconnectPending: Boolean = false
    private var sawConnectingForReconnect: Boolean = false
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    private val tunnelListener: (TunnelSnapshot) -> Unit = { snap ->
        runOnUiThread { handleTunnelSnapshot(snap) }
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
        webView.loadUrl("http://127.0.0.1:$localPort/")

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
        if (newPort > 0 && newPort != localPort) {
            localPort = newPort
            webView.loadUrl("http://127.0.0.1:$localPort/")
        }
    }

    override fun onStart() {
        super.onStart()
        SshTunnelService.addListener(tunnelListener)
    }

    override fun onStop() {
        SshTunnelService.removeListener(tunnelListener)
        super.onStop()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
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
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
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
        val defaultUa = WebSettings.getDefaultUserAgent(this)
        when (preset) {
            1 -> {
                // 平板宽屏 (780px 布局视口)
                webView.settings.userAgentString = defaultUa.replace("Mobile", "")
                webView.setInitialScale(0)
            }
            2 -> {
                // 桌面全景 (1180px 布局视口)
                webView.settings.userAgentString =
                    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
                webView.setInitialScale(0)
            }
            else -> {
                // 自适应
                webView.settings.userAgentString = defaultUa
                webView.setInitialScale(0)
            }
        }
        if (reload) {
            injectViewportForPreset(preset)
            webView.reload()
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
        applySystemBarMode(store.load().hideStatusBar)
        AppUpdater.resumePendingInstallIfPermitted(this)
        ensureTunnelAliveOnResume()
    }

    private fun ensureTunnelAliveOnResume() {
        if (isDisconnectingByUser) return
        val snap = SshTunnelService.snapshot
        when {
            snap.phase == TunnelPhase.CONNECTED && snap.localPort > 0 -> {
                autoReconnectPending = false
                sawConnectingForReconnect = false
                if (snap.localPort != localPort) {
                    localPort = snap.localPort
                    webView.loadUrl("http://127.0.0.1:$localPort/")
                }
            }
            snap.phase == TunnelPhase.CONNECTING -> {
                autoReconnectPending = true
                sawConnectingForReconnect = true
            }
            snap.phase == TunnelPhase.DISCONNECTED || snap.phase == TunnelPhase.ERROR -> {
                if (!SshTunnelService.lastDisconnectWasManual && store.load().isReadyForAutoConnect()) {
                    if (!autoReconnectPending) {
                        autoReconnectPending = true
                        sawConnectingForReconnect = false
                        Toast.makeText(this, "SSH 隧道已断开，正在自动重连…", Toast.LENGTH_SHORT).show()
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
                    autoReconnectPending = false
                    sawConnectingForReconnect = false
                    if (snap.localPort != localPort) {
                        localPort = snap.localPort
                        webView.loadUrl("http://127.0.0.1:$localPort/")
                        if (wasReconnecting) {
                            Toast.makeText(this, "SSH 隧道已恢复连接", Toast.LENGTH_SHORT).show()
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
        val curPreset = curCfg.zoomPreset
        val curHideBar = curCfg.hideStatusBar
        val presetLabels = arrayOf("自适应视图", "平板宽屏 (780px)", "桌面全景 (1180px)")
        val items = arrayOf(
            "切换视图（当前：${presetLabels[curPreset.coerceIn(0, 2)]}）",
            "隐藏顶部状态栏（当前：${if (curHideBar) "已隐藏" else "显示中"}）",
            "刷新页面",
            "检查应用更新 (v${BuildConfig.VERSION_NAME})",
            "返回配置页（保持后台隧道）",
            "断开 SSH 隧道并退出"
        )
        AlertDialog.Builder(this)
            .setTitle("哈基米远程 · ${SshTunnelService.snapshot.remoteHostLabel}")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        val next = (curPreset + 1) % 3
                        applyZoomPreset(next, reload = true)
                        Toast.makeText(this, "已切换为：${presetLabels[next]}", Toast.LENGTH_SHORT).show()
                    }
                    1 -> {
                        val nextHide = !curHideBar
                        store.saveHideStatusBar(nextHide)
                        applySystemBarMode(nextHide)
                        Toast.makeText(
                            this,
                            if (nextHide) "已隐藏顶部状态栏（顶部下拉可临时查看）" else "已恢复显示顶部状态栏",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    2 -> webView.reload()
                    3 -> AppUpdater.checkAndPrompt(this, silent = false)
                    4 -> openConfigPage(finishWorkspace = false)
                    5 -> {
                        isDisconnectingByUser = true
                        SshTunnelService.stopTunnel(this)
                        openConfigPage(finishWorkspace = true)
                    }
                }
            }
            .show()
    }

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }
}
