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
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 100% invisible, compact corner diagonal-inward swipe detector (`36dp x 36dp` tucked cleanly into
 * a screen corner) for summoning Hakimi Assist without ever blocking middle-edge System Back
 * swipes, top notification/Control Center pull-downs, or OEM bottom-right corner gestures.
 *
 * Defaults to **Bottom-Left (swipe up-right ↗)** — matching standard Android Assistant ergonomics
 * while keeping 100% of the right edge and >95% of the left edge completely native. Users can also
 * choose any of the 4 corners in Settings.
 */
class AssistEdgeGestureService : Service() {

    data class CornerSpec(
        val id: Int,
        val shortLabel: String,
        val swipeHint: String,
        val dialogLabel: String,
        val isLeft: Boolean,
        val isTop: Boolean
    )

    companion object {
        const val EXTRA_SHOW_HINT = "extra_show_hint"

        const val CORNER_BOTTOM_LEFT = 0
        const val CORNER_TOP_LEFT = 1
        const val CORNER_TOP_RIGHT = 2
        const val CORNER_BOTTOM_RIGHT = 3

        private const val HOTSPOT_SIZE_DP = 36f
        private const val MIN_AXIS_DP = 34f
        private const val MIN_DIST_DP = 50f
        private const val MIN_DIAGONAL_RATIO = 0.40f

        val ALL_CORNERS = listOf(
            CornerSpec(
                id = CORNER_BOTTOM_LEFT,
                shortLabel = "左下角（推荐）",
                swipeHint = "左下角向右上斜滑，不挡侧边返回与原子工作台",
                dialogLabel = "左下角 · 向右上斜滑（推荐，不挡返回与原子工作台）",
                isLeft = true,
                isTop = false
            ),
            CornerSpec(
                id = CORNER_TOP_LEFT,
                shortLabel = "左上角",
                swipeHint = "左上角向右下斜滑，任意界面即呼即用",
                dialogLabel = "左上角 · 向右下斜滑",
                isLeft = true,
                isTop = true
            ),
            CornerSpec(
                id = CORNER_TOP_RIGHT,
                shortLabel = "右上角",
                swipeHint = "右上角向左下斜滑，任意界面即呼即用",
                dialogLabel = "右上角 · 向左下斜滑",
                isLeft = false,
                isTop = true
            ),
            CornerSpec(
                id = CORNER_BOTTOM_RIGHT,
                shortLabel = "右下角",
                swipeHint = "右下角向左上斜滑，任意界面即呼即用",
                dialogLabel = "右下角 · 向左上斜滑",
                isLeft = false,
                isTop = false
            )
        )

        fun cornerSpecFor(cornerId: Int): CornerSpec {
            return ALL_CORNERS.firstOrNull { it.id == cornerId } ?: ALL_CORNERS[0]
        }

        /**
         * Pure JVM-testable diagonal inward swipe detector for all 4 screen corners.
         * Rejects straight horizontal Back swipes, straight vertical edge swipes, outward drags,
         * and short accidental touches.
         */
        internal fun isCornerDiagonalTrigger(
            cornerId: Int,
            downX: Float,
            downY: Float,
            curX: Float,
            curY: Float,
            density: Float
        ): Boolean {
            if (density <= 0f) return false
            val spec = cornerSpecFor(cornerId)
            val inwardX = if (spec.isLeft) (curX - downX) else (downX - curX)
            val inwardY = if (spec.isTop) (curY - downY) else (downY - curY)
            val minAxisPx = MIN_AXIS_DP * density
            if (inwardX < minAxisPx || inwardY < minAxisPx) return false
            val shorter = min(inwardX, inwardY)
            val longer = max(inwardX, inwardY)
            if (longer <= 0f || shorter / longer < MIN_DIAGONAL_RATIO) return false
            return hypot(inwardX.toDouble(), inwardY.toDouble()) >= (MIN_DIST_DP * density)
        }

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
    private var activeCorner: Int = CORNER_BOTTOM_LEFT
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val hideHintRunnable = Runnable {
        sensorView?.setBackgroundColor(Color.argb(1, 0, 0, 0))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val desiredCorner = loadConfiguredCorner()
        if (desiredCorner != activeCorner) {
            activeCorner = desiredCorner
            applyCornerLayout()
        }
        if (intent?.getBooleanExtra(EXTRA_SHOW_HINT, false) == true) {
            flashTemporaryCornerHint()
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
        activeCorner = loadConfiguredCorner()
        val wm = getSystemService(WindowManager::class.java)
        windowManager = wm
        val density = resources.displayMetrics.density
        val sizePx = (HOTSPOT_SIZE_DP * density).toInt()

        val view = object : View(this) {
            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                super.onLayout(changed, left, top, right, bottom)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val w = right - left
                    val h = bottom - top
                    if (w > 0 && h > 0) {
                        // Exclude only this tiny 36dp corner square so >95% of side edges stay native Back
                        systemGestureExclusionRects = listOf(Rect(0, 0, w, h))
                    }
                }
            }
        }.apply {
            // 1/255 alpha is 100% invisible to the eye while ensuring SurfaceFlinger counts this
            // TYPE_APPLICATION_OVERLAY window as actively visible for Android 15+ FGS exemptions.
            setBackgroundColor(Color.argb(1, 0, 0, 0))
            isHapticFeedbackEnabled = true
        }

        val params = createCornerParams(activeCorner, sizePx)
        layoutParams = params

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
                        if (isCornerDiagonalTrigger(
                                cornerId = activeCorner,
                                downX = downRawX,
                                downY = downRawY,
                                curX = event.rawX,
                                curY = event.rawY,
                                density = resources.displayMetrics.density
                            )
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
            // Wait briefly for SurfaceFlinger to commit the visible TYPE_APPLICATION_OVERLAY frame
            // before starting WakeWordService (Android 15+/17 requires the overlay to be drawn).
            mainHandler.postDelayed({
                if (isRunning && sensorView != null) {
                    WakeWordManager.syncState(applicationContext, allowFgsStart = true)
                }
            }, 450L)
        } catch (_: Throwable) {
            isRunning = false
            stopSelf()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyCornerLayout()
        AssistOverlayManager.onConfigurationChanged()
    }

    private fun loadConfiguredCorner(): Int {
        return try {
            ConfigStore(applicationContext).load().assistEdgeCorner
        } catch (_: Throwable) {
            CORNER_BOTTOM_LEFT
        }
    }

    private fun applyCornerLayout() {
        val view = sensorView ?: return
        val wm = windowManager ?: return
        val sizePx = (HOTSPOT_SIZE_DP * resources.displayMetrics.density).toInt()
        val updated = createCornerParams(activeCorner, sizePx)
        layoutParams = updated
        try {
            wm.updateViewLayout(view, updated)
        } catch (_: Throwable) {
        }
    }

    private fun createCornerParams(cornerId: Int, sizePx: Int): WindowManager.LayoutParams {
        val spec = cornerSpecFor(cornerId)
        val horiz = if (spec.isLeft) Gravity.START else Gravity.END
        val vert = if (spec.isTop) Gravity.TOP else Gravity.BOTTOM
        return WindowManager.LayoutParams(
            sizePx,
            sizePx,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = vert or horiz
            x = 0
            y = 0
        }
    }

    /**
     * Briefly shows a crisp quarter-rounded translucent indicator in the active corner for 1.6s
     * when toggled on or switched, then fades back to 100% invisible.
     */
    private fun flashTemporaryCornerHint() {
        val v = sensorView ?: return
        val density = resources.displayMetrics.density
        val r = 20f * density
        val spec = cornerSpecFor(activeCorner)
        // Round only the inward-facing corner so the glow hugs the physical bevel naturally
        val radii = when {
            spec.isLeft && !spec.isTop -> floatArrayOf(0f, 0f, r, r, 0f, 0f, 0f, 0f) // bottom-left -> round top-right
            spec.isLeft && spec.isTop -> floatArrayOf(0f, 0f, 0f, 0f, r, r, 0f, 0f)  // top-left -> round bottom-right
            !spec.isLeft && spec.isTop -> floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, r, r) // top-right -> round bottom-left
            else -> floatArrayOf(r, r, 0f, 0f, 0f, 0f, 0f, 0f)                       // bottom-right -> round top-left
        }
        val glow = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = radii
            setColor(Color.parseColor("#88007AFF"))
        }
        v.background = glow
        mainHandler.removeCallbacks(hideHintRunnable)
        mainHandler.postDelayed(hideHintRunnable, 1600L)
    }

    private fun launchAssistOverlay() {
        // Prefer Android's native VoiceInteractionSession when bound for zero-ADB OS screenshot
        if (HakimiVoiceInteractionService.tryTriggerSystemAssistSession()) {
            FlClashAutoStarter.ensureStartedAsync(this)
            return
        }
        // Summon directly into zero-zoom TYPE_APPLICATION_OVERLAY Dialog (with clean pre-capture)
        AssistOverlayManager.summon(this, fromWakeWord = false)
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
