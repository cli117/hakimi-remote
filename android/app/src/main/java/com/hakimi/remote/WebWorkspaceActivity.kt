package com.hakimi.remote

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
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
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.abs

class WebWorkspaceActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PORT = "extra_local_port"
    }

    private lateinit var webView: WebView
    private lateinit var store: ConfigStore
    private var localPort: Int = 0
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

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
        setContentView(R.layout.activity_web_workspace)
        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = false
        val rootWorkspace = findViewById<View>(R.id.rootWorkspace)
        ViewCompat.setOnApplyWindowInsetsListener(rootWorkspace) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        store = ConfigStore(this)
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
                    finish()
                }
            }
        })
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

    override fun onResume() {
        super.onResume()
        AppUpdater.resumePendingInstallIfPermitted(this)
    }

    private fun showQuickMenu() {
        val curPreset = store.load().zoomPreset
        val presetLabels = arrayOf("自适应视图", "平板宽屏 (780px)", "桌面全景 (1180px)")
        val items = arrayOf(
            "切换视图（当前：${presetLabels[curPreset.coerceIn(0, 2)]}）",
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
                    1 -> webView.reload()
                    2 -> AppUpdater.checkAndPrompt(this, silent = false)
                    3 -> finish()
                    4 -> {
                        SshTunnelService.stopTunnel(this)
                        finish()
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
