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
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 100% invisible, fully customizable side-edge gesture trigger for Hakimi Assist:
 * - Side: Left (default) or Right
 * - Vertical position: 0%..100% along the safe edge track (default 16%, upper side)
 * - Length: 60dp..220dp (default 120dp)
 * - Width: 14dp..36dp (default 22dp)
 * - Direction bitmask: any non-empty combination of Straight inward, Diagonal-up inward, and
 *   Diagonal-down inward (default all 3 enabled for ~99% hit rate).
 *
 * Also supports live persistent translucent preview while the Settings dialog is open so the user
 * can literally watch the hotspot move and resize in real time on the actual screen edge.
 */
class AssistEdgeGestureService : Service() {

    data class EdgeGestureConfig(
        val side: Int = SIDE_LEFT_UPPER,
        val positionPct: Int = DEFAULT_POSITION_PCT,
        val lengthDp: Int = DEFAULT_LENGTH_DP,
        val widthDp: Int = DEFAULT_WIDTH_DP,
        val directions: Int = DIR_ALL
    ) {
        val isLeft: Boolean get() = side != SIDE_RIGHT_UPPER
    }

    companion object {
        const val EXTRA_SHOW_HINT = "extra_show_hint"
        const val EXTRA_PREVIEW_MODE = "extra_preview_mode"

        const val SIDE_LEFT_UPPER = 0
        const val SIDE_RIGHT_UPPER = 1

        const val DIR_STRAIGHT = 1
        const val DIR_UP = 2
        const val DIR_DOWN = 4
        const val DIR_ALL = DIR_STRAIGHT or DIR_UP or DIR_DOWN

        const val MIN_POSITION_PCT = 0
        const val MAX_POSITION_PCT = 100
        const val DEFAULT_POSITION_PCT = 16

        const val MIN_LENGTH_DP = 60
        const val MAX_LENGTH_DP = 220
        const val DEFAULT_LENGTH_DP = 120

        const val MIN_WIDTH_DP = 14
        const val MAX_WIDTH_DP = 36
        const val DEFAULT_WIDTH_DP = 22

        private const val TOP_SAFE_MARGIN_DP = 52f
        private const val BOTTOM_SAFE_MARGIN_DP = 28f
        private const val MIN_INWARD_DP = 22f
        private const val MIN_DIST_DP = 30f
        private const val STRAIGHT_MAX_SLOPE = 0.48f // ~25.6 deg
        private const val DIAG_MIN_SLOPE = 0.38f     // ~20.8 deg (slight overlap -> zero dead gap)
        private const val DIAG_MAX_SLOPE = 2.15f     // ~65 deg (filters pure vertical scroll)

        fun normalizeDirections(mask: Int): Int {
            val clean = mask and DIR_ALL
            return if (clean == 0) DIR_ALL else clean
        }

        fun formatSummary(cfg: TunnelConfig): String {
            val isLeft = cfg.assistEdgeCorner != SIDE_RIGHT_UPPER
            val sideName = if (isLeft) "左侧" else "右侧"
            val posDesc = when {
                cfg.assistEdgePositionPct <= 30 -> "偏上"
                cfg.assistEdgePositionPct >= 70 -> "偏下"
                else -> "中段"
            }
            val dirs = normalizeDirections(cfg.assistEdgeDirections)
            val parts = mutableListOf<String>()
            if ((dirs and DIR_STRAIGHT) != 0) parts.add("横滑")
            if ((dirs and DIR_UP) != 0) parts.add("斜上")
            if ((dirs and DIR_DOWN) != 0) parts.add("斜下")
            return "$sideName$posDesc(${cfg.assistEdgePositionPct}%) · ${cfg.assistEdgeLengthDp}dp · ${parts.joinToString("/")}"
        }

        /**
         * Pure JVM-testable vertical Y placement calculator along the safe edge track.
         */
        internal fun computeZoneTopPx(
            screenHeightPx: Int,
            stripHeightPx: Int,
            positionPct: Int,
            density: Float
        ): Int {
            val safeTop = (TOP_SAFE_MARGIN_DP * density).roundToInt()
            val safeBottom = (BOTTOM_SAFE_MARGIN_DP * density).roundToInt()
            val maxTop = (screenHeightPx - stripHeightPx - safeBottom).coerceAtLeast(safeTop)
            val clampedPct = positionPct.coerceIn(MIN_POSITION_PCT, MAX_POSITION_PCT)
            return safeTop + ((maxTop - safeTop) * (clampedPct / 100f)).roundToInt()
        }

        /**
         * Pure JVM-testable directional inward swipe matcher supporting any non-empty bitmask of
         * [DIR_STRAIGHT], [DIR_UP], and [DIR_DOWN].
         */
        internal fun isEdgeSwipeTrigger(
            side: Int,
            directionsMask: Int,
            downX: Float,
            downY: Float,
            curX: Float,
            curY: Float,
            density: Float
        ): Boolean {
            if (density <= 0f) return false
            val mask = normalizeDirections(directionsMask)
            val isLeft = side != SIDE_RIGHT_UPPER
            val inwardDx = if (isLeft) (curX - downX) else (downX - curX)
            if (inwardDx < MIN_INWARD_DP * density) return false
            val upDy = downY - curY // positive = upward, negative = downward
            if (hypot(inwardDx.toDouble(), upDy.toDouble()) < MIN_DIST_DP * density) return false

            val slope = upDy / inwardDx
            if ((mask and DIR_STRAIGHT) != 0 && abs(slope) <= STRAIGHT_MAX_SLOPE) {
                return true
            }
            if ((mask and DIR_UP) != 0 && slope >= DIAG_MIN_SLOPE && slope <= DIAG_MAX_SLOPE) {
                return true
            }
            if ((mask and DIR_DOWN) != 0 && (-slope) >= DIAG_MIN_SLOPE && (-slope) <= DIAG_MAX_SLOPE) {
                return true
            }
            return false
        }

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var activeInstance: AssistEdgeGestureService? = null

        fun start(context: Context, showHint: Boolean = false) {
            if (!Settings.canDrawOverlays(context)) return
            val intent = Intent(context, AssistEdgeGestureService::class.java).apply {
                putExtra(EXTRA_SHOW_HINT, showHint)
            }
            context.startService(intent)
        }

        fun updateLivePreview(context: Context, previewVisible: Boolean) {
            if (!Settings.canDrawOverlays(context)) return
            val inst = activeInstance
            if (inst != null && isRunning) {
                inst.applyLivePreviewFromUi(previewVisible)
                return
            }
            val intent = Intent(context, AssistEdgeGestureService::class.java).apply {
                putExtra(EXTRA_PREVIEW_MODE, if (previewVisible) 1 else 0)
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
    private var activeConfig: EdgeGestureConfig = EdgeGestureConfig()
    private var persistentPreview: Boolean = false
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val hideHintRunnable = Runnable {
        if (!persistentPreview) {
            sensorView?.setBackgroundColor(Color.argb(1, 0, 0, 0))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        activeConfig = loadConfiguredEdge()
        applyEdgeLayout()

        val previewMode = intent?.getIntExtra(EXTRA_PREVIEW_MODE, -1) ?: -1
        if (previewMode == 1) {
            persistentPreview = true
            mainHandler.removeCallbacks(hideHintRunnable)
            applyPreviewDrawable(strong = true)
        } else if (previewMode == 0) {
            persistentPreview = false
            mainHandler.removeCallbacks(hideHintRunnable)
            sensorView?.setBackgroundColor(Color.argb(1, 0, 0, 0))
        } else if (intent?.getBooleanExtra(EXTRA_SHOW_HINT, false) == true) {
            flashTemporaryEdgeHint()
        } else if (persistentPreview) {
            applyPreviewDrawable(strong = true)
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
        activeInstance = this
        activeConfig = loadConfiguredEdge()
        val wm = getSystemService(WindowManager::class.java)
        windowManager = wm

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
            // 1/255 alpha is 100% invisible to the eye while ensuring SurfaceFlinger counts this
            // TYPE_APPLICATION_OVERLAY window as actively visible for Android 15+ FGS exemptions.
            setBackgroundColor(Color.argb(1, 0, 0, 0))
            isHapticFeedbackEnabled = true
        }

        val params = createEdgeParams(activeConfig)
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
                    if (!triggered && !persistentPreview) {
                        val cfg = activeConfig
                        if (isEdgeSwipeTrigger(
                                side = cfg.side,
                                directionsMask = cfg.directions,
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
        applyEdgeLayout()
        if (persistentPreview) applyPreviewDrawable(strong = true)
        AssistOverlayManager.onConfigurationChanged()
    }

    private fun loadConfiguredEdge(): EdgeGestureConfig {
        return try {
            val cfg = ConfigStore(applicationContext).load()
            EdgeGestureConfig(
                side = cfg.assistEdgeCorner.coerceIn(SIDE_LEFT_UPPER, SIDE_RIGHT_UPPER),
                positionPct = cfg.assistEdgePositionPct.coerceIn(MIN_POSITION_PCT, MAX_POSITION_PCT),
                lengthDp = cfg.assistEdgeLengthDp.coerceIn(MIN_LENGTH_DP, MAX_LENGTH_DP),
                widthDp = cfg.assistEdgeWidthDp.coerceIn(MIN_WIDTH_DP, MAX_WIDTH_DP),
                directions = normalizeDirections(cfg.assistEdgeDirections)
            )
        } catch (_: Throwable) {
            EdgeGestureConfig()
        }
    }

    private fun applyLivePreviewFromUi(previewVisible: Boolean) {
        mainHandler.post {
            if (!isRunning || sensorView == null) return@post
            activeConfig = loadConfiguredEdge()
            applyEdgeLayout()
            persistentPreview = previewVisible
            mainHandler.removeCallbacks(hideHintRunnable)
            if (previewVisible) {
                applyPreviewDrawable(strong = true)
            } else {
                sensorView?.setBackgroundColor(Color.argb(1, 0, 0, 0))
            }
        }
    }

    private fun applyEdgeLayout() {
        val view = sensorView ?: return
        val wm = windowManager ?: return
        val updated = createEdgeParams(activeConfig)
        layoutParams = updated
        try {
            wm.updateViewLayout(view, updated)
        } catch (_: Throwable) {
        }
    }

    private fun createEdgeParams(cfg: EdgeGestureConfig): WindowManager.LayoutParams {
        val dm = resources.displayMetrics
        val density = dm.density
        val widthPx = (cfg.widthDp * density).roundToInt()
        val maxReasonableHeight = (dm.heightPixels * 0.45f).roundToInt().coerceAtLeast((MIN_LENGTH_DP * density).roundToInt())
        val heightPx = (cfg.lengthDp * density).roundToInt().coerceIn((MIN_LENGTH_DP * density).roundToInt(), maxReasonableHeight)
        val yPos = computeZoneTopPx(dm.heightPixels, heightPx, cfg.positionPct, density)
        val horiz = if (cfg.isLeft) Gravity.START else Gravity.END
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
            gravity = Gravity.TOP or horiz
            x = 0
            y = yPos
        }
    }

    private fun applyPreviewDrawable(strong: Boolean) {
        val v = sensorView ?: return
        val density = resources.displayMetrics.density
        val r = 12f * density
        val radii = if (activeConfig.isLeft) {
            floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
        } else {
            floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
        }
        v.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = radii
            setColor(Color.parseColor(if (strong) "#AA007AFF" else "#88007AFF"))
            if (strong) {
                setStroke((1.5f * density).roundToInt().coerceAtLeast(1), Color.parseColor("#DDFFFFFF"))
            }
        }
    }

    private fun flashTemporaryEdgeHint() {
        if (persistentPreview) return
        applyPreviewDrawable(strong = false)
        mainHandler.removeCallbacks(hideHintRunnable)
        mainHandler.postDelayed(hideHintRunnable, 1600L)
    }

    private fun launchAssistOverlay() {
        if (HakimiVoiceInteractionService.tryTriggerSystemAssistSession()) {
            FlClashAutoStarter.ensureStartedAsync(this)
            return
        }
        AssistOverlayManager.summon(this, fromWakeWord = false)
    }

    override fun onDestroy() {
        isRunning = false
        if (activeInstance === this) activeInstance = null
        persistentPreview = false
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
