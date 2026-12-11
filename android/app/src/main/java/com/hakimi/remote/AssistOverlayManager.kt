package com.hakimi.remote

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.WindowManager
import androidx.appcompat.view.ContextThemeWrapper
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Hosts the Liquid Glass assistant capsule inside a true `TYPE_APPLICATION_OVERLAY` [Dialog]
 * whenever overlay permission is granted — completely eliminating Activity/Task launch
 * transitions (so OEM launchers like vivo OriginOS NEVER zoom or shrink the home screen, and
 * background apps/videos never pause).
 *
 * Also kicks off clean background pre-capture (`assist-capture`) right before the overlay glides
 * in (giving `screencap` a brief 140ms head start to snapshot the empty framebuffer) so the
 * capsule NEVER disappears or blinks after the user finishes speaking.
 */
object AssistOverlayManager {

    private const val TAG = "HakimiAssistOverlay"
    private const val PRE_CAPTURE_HEADSTART_MS = 140L

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val preCaptureExec = Executors.newSingleThreadExecutor()

    @Volatile
    private var activeDialog: Dialog? = null

    @Volatile
    private var activeController: AssistPanelController? = null

    @Volatile
    private var pendingSystemScreenshotPath: String? = null

    val isShowing: Boolean
        get() = activeDialog?.isShowing == true

    fun notifySystemScreenshotReady(filePath: String) {
        pendingSystemScreenshotPath = filePath
        activeController?.onSystemScreenshotArrived(filePath)
    }

    fun onConfigurationChanged() {
        mainHandler.post {
            activeController?.onConfigurationChanged()
        }
    }

    internal fun computePreCaptureDelayMs(
        includeScreen: Boolean,
        hasSystemScreenshot: Boolean,
        canUseLocalPreCapture: Boolean
    ): Long {
        if (!includeScreen || hasSystemScreenshot || !canUseLocalPreCapture) return 0L
        return PRE_CAPTURE_HEADSTART_MS
    }

    /**
     * Unified entry point used by wake word, side-edge swipe, quick tile, VoiceInteractionSession,
     * and MainActivity's "呼出哈基米管家" button.
     */
    fun summon(
        context: Context,
        fromWakeWord: Boolean = false,
        fromSystemAssist: Boolean = false,
        systemScreenshotPath: String? = null
    ) {
        val appCtx = context.applicationContext
        // 1. Immediately release wake-word AudioRecord before opening overlay/mic
        WakeWordManager.pauseForAssist()
        // 2. Start FlClash silently in parallel if VPN is currently off
        FlClashAutoStarter.ensureStartedAsync(appCtx)

        val resolvedSysShot = systemScreenshotPath?.takeIf { it.isNotBlank() }
            ?: pendingSystemScreenshotPath?.also { pendingSystemScreenshotPath = null }

        // If already visible, reuse smoothly in place
        if (isShowing) {
            mainHandler.post {
                if (!resolvedSysShot.isNullOrBlank()) {
                    activeController?.onSystemScreenshotArrived(resolvedSysShot)
                }
                activeController?.onReSummoned(triggerWakeWord = fromWakeWord)
            }
            return
        }

        // Prefer true TYPE_APPLICATION_OVERLAY Dialog so NO Activity launches (zero home-screen zoom!)
        if (Settings.canDrawOverlays(appCtx)) {
            val cfg = try {
                ConfigStore(appCtx).load()
            } catch (_: Throwable) {
                TunnelConfig()
            }
            val localPort = resolveLocalGatewayPortIfEnabled(cfg)
            val needsLocalPreCapture = cfg.assistIncludeScreen && resolvedSysShot.isNullOrBlank() && localPort > 0
            val preCaptureFuture: Future<Pair<String, String>?>? = if (needsLocalPreCapture) {
                preCaptureExec.submit(Callable {
                    captureCleanScreenFromLocalGateway(localPort)
                })
            } else {
                null
            }
            val delayMs = computePreCaptureDelayMs(
                includeScreen = cfg.assistIncludeScreen,
                hasSystemScreenshot = !resolvedSysShot.isNullOrBlank(),
                canUseLocalPreCapture = needsLocalPreCapture
            )
            if (delayMs > 0L) {
                mainHandler.postDelayed({
                    showOverlayDialog(appCtx, fromWakeWord, fromSystemAssist, resolvedSysShot, preCaptureFuture)
                }, delayMs)
            } else {
                mainHandler.post {
                    showOverlayDialog(appCtx, fromWakeWord, fromSystemAssist, resolvedSysShot, preCaptureFuture)
                }
            }
            return
        }

        // Fallback when overlay permission has not been granted: launch AssistActivity without transition animation
        if (!resolvedSysShot.isNullOrBlank()) {
            AssistActivity.notifySystemScreenshotReady(resolvedSysShot)
        }
        val intent = Intent(appCtx, AssistActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
            if (fromWakeWord) putExtra(AssistActivity.EXTRA_FROM_WAKE_WORD, true)
            if (fromSystemAssist) putExtra(AssistActivity.EXTRA_FROM_SYSTEM_ASSIST, true)
        }
        try {
            appCtx.startActivity(intent)
        } catch (e: Throwable) {
            Log.e(TAG, "Fallback AssistActivity launch failed: ${e.message}")
            WakeWordManager.resumeAfterAssist(appCtx)
        }
    }

    private fun showOverlayDialog(
        appCtx: Context,
        fromWakeWord: Boolean,
        fromSystemAssist: Boolean,
        systemScreenshotPath: String?,
        preCaptureFuture: Future<Pair<String, String>?>?
    ) {
        if (isShowing) return
        try {
            val themedCtx = ContextThemeWrapper(appCtx, R.style.Theme_HakimiAssistOverlay)
            val contentView = LayoutInflater.from(themedCtx).inflate(R.layout.activity_assist_overlay, null)
            var controllerRef: AssistPanelController? = null

            val dialog = object : Dialog(themedCtx, R.style.Theme_HakimiAssistOverlay) {
                override fun onTouchEvent(event: MotionEvent): Boolean {
                    if (event.action == MotionEvent.ACTION_OUTSIDE) {
                        controllerRef?.cancelAndDismiss()
                        return true
                    }
                    return super.onTouchEvent(event)
                }

                @Suppress("DEPRECATION")
                override fun onBackPressed() {
                    controllerRef?.cancelAndDismiss()
                }
            }

            dialog.setContentView(contentView)
            dialog.setCancelable(false)
            dialog.setCanceledOnTouchOutside(false)

            val win = dialog.window ?: throw IllegalStateException("Overlay dialog has no Window")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                win.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
            } else {
                @Suppress("DEPRECATION")
                win.setType(WindowManager.LayoutParams.TYPE_PHONE)
            }

            val controller = AssistPanelController(
                uiContext = themedCtx,
                window = win,
                rootView = contentView,
                fromWakeWord = fromWakeWord,
                fromSystemAssist = fromSystemAssist,
                isOverlayDialogHost = true,
                initialSystemScreenshotPath = systemScreenshotPath,
                preCaptureFuture = preCaptureFuture,
                requestMicPermission = null,
                onFallbackToActivityForMic = {
                    try {
                        dialog.dismiss()
                    } catch (_: Throwable) {
                    }
                    val fallbackIntent = Intent(appCtx, AssistActivity::class.java).apply {
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                Intent.FLAG_ACTIVITY_NO_ANIMATION
                        )
                        putExtra(AssistActivity.EXTRA_FORCE_ACTIVITY, true)
                        putExtra(AssistActivity.EXTRA_FROM_WAKE_WORD, true)
                        if (fromSystemAssist) putExtra(AssistActivity.EXTRA_FROM_SYSTEM_ASSIST, true)
                    }
                    try {
                        appCtx.startActivity(fallbackIntent)
                    } catch (_: Throwable) {
                    }
                },
                onDismissFinished = {
                    try {
                        dialog.dismiss()
                    } catch (_: Throwable) {
                    }
                }
            )
            controllerRef = controller

            dialog.setOnDismissListener {
                if (activeDialog === dialog) activeDialog = null
                if (activeController === controller) activeController = null
                controller.destroy()
            }

            activeDialog = dialog
            activeController = controller
            dialog.show()
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to show TYPE_APPLICATION_OVERLAY assist dialog: ${e.message}", e)
            activeDialog = null
            activeController = null
            WakeWordManager.resumeAfterAssist(appCtx)
        }
    }

    private fun resolveLocalGatewayPortIfEnabled(cfg: TunnelConfig): Int {
        val snap = SshTunnelService.snapshot
        if (snap.phase == TunnelPhase.CONNECTED && snap.connectionMode == ConfigStore.MODE_LOCAL && snap.localPort > 0) {
            return snap.localPort
        }
        return if (cfg.isLocalMode()) cfg.localGatewayPort.coerceIn(1, 65535) else 0
    }

    private fun captureCleanScreenFromLocalGateway(port: Int): Pair<String, String>? {
        return try {
            val conn = (URL("http://127.0.0.1:$port/__hakimi__/api/assist-capture").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 1_500
                readTimeout = 4_500
                useCaches = false
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            try {
                conn.outputStream.use { it.write("{}".toByteArray(Charsets.UTF_8)) }
                if (conn.responseCode !in 200..299) return null
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val json = org.json.JSONObject(body.ifBlank { "{}" })
                if (!json.optBoolean("ok", false)) return null
                val b64 = json.optString("imageBase64", "")
                val mime = json.optString("imageMimeType", "image/png")
                if (b64.isNotBlank()) b64 to mime else null
            } finally {
                conn.disconnect()
            }
        } catch (_: Throwable) {
            null
        }
    }
}
