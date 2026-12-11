package com.hakimi.remote

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.hypot

/**
 * 100% invisible right-edge diagonal-up swipe gesture detector for summoning Hakimi Assist
 * with zero visual clutter and zero conflict with bottom-corner OEM gestures (e.g. vivo
 * Atomic Workbench / Small Window) or top-edge Control Center pull-downs.
 */
class AssistEdgeGestureService : Service() {

    companion object {
        const val EXTRA_SHOW_HINT = "extra_show_hint"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context, showHint: Boolean = false) {
            if (!Settings.canDrawOverlays(context)) return
            val intent = Intent(context, AssistEdgeGestureService::class.java).apply {
                putExtra(EXTRA_SHOW_HINT, showHint)
            }
            context.startService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AssistEdgeGestureService::class.java))
        }
    }

    private var windowManager: WindowManager? = null
    private var sensorView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getBooleanExtra(EXTRA_SHOW_HINT, false) == true) {
            flashTemporaryEdgeHint()
        }
        return START_STICKY
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        isRunning = true
        val wm = getSystemService(WindowManager::class.java)
        windowManager = wm
        val density = resources.displayMetrics.density
        val stripWidthPx = (18f * density).toInt()
        val stripHeightPx = (144f * density).toInt()

        val view = object : View(this) {
            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                super.onLayout(changed, left, top, right, bottom)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val w = right - left
                    val h = bottom - top
                    if (w > 0 && h > 0) {
                        systemGestureExclusionRects = listOf(Rect(0, 0, w, h))
                    }
                }
            }
        }.apply {
            setBackgroundColor(Color.TRANSPARENT)
            isHapticFeedbackEnabled = true
        }

        val params = createEdgeParams(stripWidthPx, stripHeightPx)
        layoutParams = params

        val minInwardPx = 42f * density
        val minUpPx = 30f * density
        var downRawX = 0f
        var downRawY = 0f
        var triggered = false

        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    triggered = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!triggered) {
                        val inwardDx = downRawX - event.rawX
                        val upDy = downRawY - event.rawY
                        // Diagonal-up toward top-left: avoids straight horizontal Back swipes
                        // and straight vertical scrolling along the edge.
                        if (inwardDx >= minInwardPx &&
                            upDy >= minUpPx &&
                            upDy >= inwardDx * 0.42f &&
                            hypot(inwardDx.toDouble(), upDy.toDouble()) >= 54.0 * density
                        ) {
                            triggered = true
                            v.performHapticFeedback(
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                    HapticFeedbackConstants.CONFIRM
                                } else {
                                    HapticFeedbackConstants.LONG_PRESS
                                }
                            )
                            launchAssistOverlay()
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    triggered = false
                    true
                }
                else -> false
            }
        }

        try {
            wm.addView(view, params)
            sensorView = view
            // Now that a visible TYPE_APPLICATION_OVERLAY window is attached, reconcile wake-word
            // listening cleanly (also satisfies Android 15's overlay exemption if needed).
            WakeWordManager.syncState(applicationContext, allowFgsStart = true)
        } catch (_: Throwable) {
            isRunning = false
            stopSelf()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val view = sensorView ?: return
        val wm = windowManager ?: return
        val density = resources.displayMetrics.density
        val updated = createEdgeParams((18f * density).toInt(), (144f * density).toInt())
        layoutParams = updated
        try {
            wm.updateViewLayout(view, updated)
        } catch (_: Throwable) {
        }
    }

    private fun createEdgeParams(widthPx: Int, heightPx: Int): WindowManager.LayoutParams {
        val dm = resources.displayMetrics
        // Middle-upper right edge (~34%..48% height), well clear of top Control Center
        // and bottom-right Atomic Workbench / Small Window corner gestures.
        val yPos = ((dm.heightPixels * 0.36f).toInt()).coerceAtLeast((80f * dm.density).toInt())
        return WindowManager.LayoutParams(
            widthPx,
            heightPx,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 0
            y = yPos
        }
    }

    /**
     * Briefly shows a subtle glowing bar for 1.5s right when enabled so the user knows the exact
     * vertical zone on the right edge, then fades back to 100% invisible.
     */
    private fun flashTemporaryEdgeHint() {
        val v = sensorView ?: return
        val density = resources.displayMetrics.density
        val glow = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(12f * density, 12f * density, 0f, 0f, 0f, 0f, 12f * density, 12f * density)
            setColor(Color.parseColor("#99FFFFFF"))
        }
        v.background = glow
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.postDelayed({
            v.setBackgroundColor(Color.TRANSPARENT)
        }, 1600L)
    }

    private fun launchAssistOverlay() {
        // Ensure FlClash VPN is brought up in parallel if currently off
        FlClashAutoStarter.ensureStartedAsync(this)
        // Prefer Android's native VoiceInteractionSession so the OS captures the underlying screen
        // BEFORE our floating capsule appears (zero self-occlusion, zero ADB needed).
        if (HakimiVoiceInteractionService.tryTriggerSystemAssistSession()) {
            return
        }
        val intent = Intent(this, AssistActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
        }
        try {
            startActivity(intent)
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        isRunning = false
        mainHandler.removeCallbacksAndMessages(null)
        sensorView?.let { v ->
            try {
                windowManager?.removeView(v)
            } catch (_: Throwable) {
            }
        }
        sensorView = null
        super.onDestroy()
    }
}
