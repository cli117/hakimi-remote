package com.hakimi.remote

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.LayoutTransition
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.text.Editable
import android.text.TextWatcher
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Shared Liquid Glass assistant capsule controller used by BOTH the zero-zoom
 * `TYPE_APPLICATION_OVERLAY` Dialog ([AssistOverlayManager]) and the no-overlay fallback
 * [AssistActivity].
 *
 * Key smoothness guarantees:
 * - Zero home-screen zoom when hosted in [AssistOverlayManager] (no Activity transition).
 * - Smooth 60/120fps Apple ease-out window glide-in/glide-out synchronized with blur radius.
 * - Pre-captured background screenshot so the capsule NEVER disappears or blinks after speaking.
 * - Continuous in-place height expansion (`ValueAnimator` + `LayoutTransition.CHANGING`) from the
 *   compact listening pill directly into the thinking/reply glass card.
 */
class AssistPanelController(
    private val uiContext: Context,
    private val window: Window,
    private val rootView: View,
    private val fromWakeWord: Boolean,
    private val fromSystemAssist: Boolean,
    private val isOverlayDialogHost: Boolean,
    initialSystemScreenshotPath: String?,
    private val preCaptureFuture: Future<Pair<String, String>?>?,
    private val requestMicPermission: (() -> Unit)?,
    private val onFallbackToActivityForMic: (() -> Unit)?,
    private val onDismissFinished: () -> Unit
) : TextToSpeech.OnInitListener {

    data class ModelEffortOption(
        val effort: String,
        val modelId: String,
        val label: String,
        val supportsAudio: Boolean
    )

    data class ModelFamilyGroup(
        val name: String,
        val shortName: String,
        val supportsAudio: Boolean,
        val efforts: List<ModelEffortOption>
    )

    companion object {
        private val APPLE_EASE_OUT = PathInterpolator(0.22f, 1f, 0.36f, 1f)
        private val APPLE_EXPAND = PathInterpolator(0.20f, 0.90f, 0.25f, 1f)
        private val APPLE_DISMISS = PathInterpolator(0.40f, 0f, 1f, 1f)
        private const val TARGET_BLUR_RADIUS = 56
        private const val REST_BOTTOM_MARGIN_DP = 32f
        private const val ENTRY_DURATION_MS = 250L
        private const val DISMISS_DURATION_MS = 175L
        private const val SECTION_EXPAND_MS = 280L
        private const val SECTION_COLLAPSE_MS = 210L
    }

    private val appContext = uiContext.applicationContext
    private val store = ConfigStore(appContext)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerExec = Executors.newSingleThreadExecutor()
    private val modelExec = Executors.newSingleThreadExecutor()
    private val destroyed = AtomicBoolean(false)
    private val dismissing = AtomicBoolean(false)

    private lateinit var assistGlassRoot: ViewGroup
    private lateinit var assistPillBar: View
    private lateinit var assistReplyContainer: View
    private lateinit var tvAssistUserPrompt: TextView
    private lateinit var btnAssistTtsToggle: ImageButton
    private lateinit var btnAssistStop: TextView
    private lateinit var btnAssistExpand: TextView
    private lateinit var assistReplyScroll: ScrollView
    private lateinit var tvAssistReply: TextView
    private lateinit var assistModelPickerPanel: View
    private lateinit var assistFamilyRow: LinearLayout
    private lateinit var assistEffortRow: LinearLayout
    private lateinit var tvAssistModelHint: TextView
    private lateinit var etAssistInput: EditText
    private lateinit var assistVolumeBar: ProgressBar
    private lateinit var btnAssistModelChip: TextView
    private lateinit var btnAssistScreenToggle: ImageButton
    private lateinit var btnAssistSend: ImageButton
    private lateinit var btnAssistMic: ImageButton
    private lateinit var btnAssistClose: ImageButton

    private var includeScreen: Boolean = true
    private var ttsEnabled: Boolean = true
    private var systemScreenshotFile: File? = null
    private var cachedFallbackImageBase64: String = ""
    private var cachedFallbackImageMime: String = "image/png"
    private var activeCascadeId: String = ""
    private var activePort: Int = 0
    private var isRequestBusy: Boolean = false
    private var pollGeneration: Int = 0
    private var crossWindowBlurActive: Boolean = false
    private var blurListener: Consumer<Boolean>? = null
    private var promotedToWorkspace: Boolean = false
    private var cleanedUpCascadeId: String = ""
    private var windowAnimator: ValueAnimator? = null
    private var replyHeightAnimator: ValueAnimator? = null
    private var modelPickerHeightAnimator: ValueAnimator? = null

    private var modelFamilies: List<ModelFamilyGroup> = emptyList()
    private var selectedModelId: String = ""
    private var selectedModelLabel: String = ""
    private var selectedFamilyIndex: Int = 0
    private var modelPickerOpen: Boolean = false

    private var mediaRecorder: MediaRecorder? = null
    private var recordingFile: File? = null
    private var isRecording: Boolean = false
    private var micStartPending: Boolean = false
    private var recordingStartedAtMs: Long = 0L
    private var speechDetected: Boolean = false
    private var lastLoudAtMs: Long = 0L
    private var silencedFallbackTriggered: Boolean = false

    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false
    private var lastSpokenReply: String = ""

    private val amplitudeTick = object : Runnable {
        override fun run() {
            if (!isRecording || destroyed.get()) return
            val rec = mediaRecorder ?: return
            val now = System.currentTimeMillis()
            val elapsedMs = now - recordingStartedAtMs
            val amp = try {
                rec.maxAmplitude
            } catch (_: Throwable) {
                0
            }
            val pct = min(100, 8 + (amp * 92 / 12000))
            assistVolumeBar.progress = pct

            if (amp > 1400) {
                speechDetected = true
                lastLoudAtMs = now
            }

            // Safeguard: if Android AudioPolicyService ever silences mic in overlay mode, never
            // stall for 45s — immediately fall back to foreground AssistActivity for live audio.
            if (isOverlayDialogHost && !speechDetected && !silencedFallbackTriggered &&
                elapsedMs in 450L..2500L && amp == 0 && isMicSilencedBySystem()
            ) {
                silencedFallbackTriggered = true
                cancelVoiceRecording(resumeWakeWord = false)
                onFallbackToActivityForMic?.invoke()
                return
            }

            val silenceMs = if (speechDetected) now - lastLoudAtMs else 0L
            if ((speechDetected && elapsedMs >= 1200L && silenceMs >= 1800L) || elapsedMs >= 45_000L) {
                stopRecordingAndSend()
                return
            }
            mainHandler.postDelayed(this, 120L)
        }
    }

    init {
        val cfg = store.load()
        includeScreen = cfg.assistIncludeScreen
        ttsEnabled = cfg.assistTtsEnabled
        selectedModelId = cfg.assistModelId
        selectedModelLabel = cfg.assistModelLabel

        bindViews()
        setupSmoothLayoutTransitions()
        configureCompactFloatingWindow(startHiddenForEntry = true)
        setupNativeBlurWithFallback(initialBlurAlpha = 0f)
        setupListeners()
        initTts()

        applyInitialScreenshot(initialSystemScreenshotPath)
        renderToggleIcons()
        renderModelChipText()
        loadAvailableModelsAsync()
        observePreCaptureResultAsync()

        animateWindowIn()

        if (cfg.assistAutoListen || fromWakeWord) {
            if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                mainHandler.postDelayed({
                    if (!destroyed.get() && !dismissing.get() && !isRecording && !isRequestBusy && etAssistInput.text.isNullOrBlank()) {
                        startVoiceRecording()
                    }
                }, 120L)
            } else {
                updateCompactHint("点麦克风说话，或直接打字…")
            }
        }
    }

    fun onPermissionGrantedForMic() {
        if (!destroyed.get() && !dismissing.get()) {
            startVoiceRecording()
        }
    }

    fun onSystemScreenshotArrived(path: String) {
        mainHandler.post {
            if (destroyed.get()) return@post
            val f = File(path)
            if (f.isFile && f.length() > 512) {
                systemScreenshotFile = f
                cachedFallbackImageBase64 = ""
                renderToggleIcons()
            }
        }
    }

    fun onReSummoned(triggerWakeWord: Boolean) {
        if (destroyed.get() || dismissing.get()) return
        WakeWordManager.pauseForAssist()
        FlClashAutoStarter.ensureStartedAsync(appContext)
        if (!triggerWakeWord) return
        if (isRecording || micStartPending) return
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        // Hands-free multi-turn follow-up & TTS barge-in: immediately interrupt ongoing speech or
        // in-flight streaming while keeping `activeCascadeId` intact to preserve full context.
        stopSpeaking()
        if (isRequestBusy) {
            cancelActiveTurn(updateHint = false)
        }
        updateCompactHint("正在聆听追问…")
        mainHandler.postDelayed({
            if (!destroyed.get() && !dismissing.get() && !isRecording && !micStartPending) {
                startVoiceRecording()
            }
        }, 120L)
    }

    fun onConfigurationChanged() {
        if (!destroyed.get() && !dismissing.get()) {
            configureCompactFloatingWindow(startHiddenForEntry = false)
            renderToggleIcons()
        }
    }

    private fun applyInitialScreenshot(path: String?) {
        if (!path.isNullOrBlank()) {
            val f = File(path)
            if (f.isFile && f.length() > 512) {
                systemScreenshotFile = f
                cachedFallbackImageBase64 = ""
                return
            }
        }
        if (fromSystemAssist) {
            val cached = File(appContext.cacheDir, "assist_screen.jpg")
            if (cached.isFile && cached.length() > 512 && System.currentTimeMillis() - cached.lastModified() < 5000L) {
                systemScreenshotFile = cached
                cachedFallbackImageBase64 = ""
            }
        }
    }

    private fun observePreCaptureResultAsync() {
        val fut = preCaptureFuture ?: return
        modelExec.execute {
            try {
                val res = fut.get(4_500L, TimeUnit.MILLISECONDS)
                if (res != null && res.first.isNotBlank() && !destroyed.get()) {
                    cachedFallbackImageBase64 = res.first
                    cachedFallbackImageMime = res.second
                    mainHandler.post {
                        if (!destroyed.get()) renderToggleIcons()
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun bindViews() {
        assistGlassRoot = rootView.findViewById(R.id.assistGlassRoot)
        assistPillBar = rootView.findViewById(R.id.assistPillBar)
        assistReplyContainer = rootView.findViewById(R.id.assistReplyContainer)
        tvAssistUserPrompt = rootView.findViewById(R.id.tvAssistUserPrompt)
        btnAssistTtsToggle = rootView.findViewById(R.id.btnAssistTtsToggle)
        btnAssistStop = rootView.findViewById(R.id.btnAssistStop)
        btnAssistExpand = rootView.findViewById(R.id.btnAssistExpand)
        assistReplyScroll = rootView.findViewById(R.id.assistReplyScroll)
        tvAssistReply = rootView.findViewById(R.id.tvAssistReply)
        assistModelPickerPanel = rootView.findViewById(R.id.assistModelPickerPanel)
        assistFamilyRow = rootView.findViewById(R.id.assistFamilyRow)
        assistEffortRow = rootView.findViewById(R.id.assistEffortRow)
        tvAssistModelHint = rootView.findViewById(R.id.tvAssistModelHint)
        etAssistInput = rootView.findViewById(R.id.etAssistInput)
        assistVolumeBar = rootView.findViewById(R.id.assistVolumeBar)
        btnAssistModelChip = rootView.findViewById(R.id.btnAssistModelChip)
        btnAssistScreenToggle = rootView.findViewById(R.id.btnAssistScreenToggle)
        btnAssistSend = rootView.findViewById(R.id.btnAssistSend)
        btnAssistMic = rootView.findViewById(R.id.btnAssistMic)
        btnAssistClose = rootView.findViewById(R.id.btnAssistClose)
    }

    private fun setupSmoothLayoutTransitions() {
        val lt = LayoutTransition().apply {
            enableTransitionType(LayoutTransition.CHANGING)
            setDuration(LayoutTransition.CHANGING, 200L)
            setInterpolator(LayoutTransition.CHANGING, APPLE_EASE_OUT)
            // Keep APPEAR/DISAPPEAR driven by our explicit height ValueAnimators so there's no double pop
            setAnimator(LayoutTransition.APPEARING, null)
            setAnimator(LayoutTransition.DISAPPEARING, null)
        }
        assistGlassRoot.layoutTransition = lt
    }

    private fun configureCompactFloatingWindow(startHiddenForEntry: Boolean) {
        val dm = uiContext.resources.displayMetrics
        val density = dm.density
        val compactWidth = min((430f * density).toInt(), dm.widthPixels - (32f * density).toInt())
        window.setLayout(compactWidth, WindowManager.LayoutParams.WRAP_CONTENT)
        window.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
        )

        val attrs = window.attributes
        attrs.windowAnimations = 0
        attrs.y = if (startHiddenForEntry) (4f * density).toInt() else (REST_BOTTOM_MARGIN_DP * density).toInt()
        attrs.alpha = if (startHiddenForEntry) 0f else 1f
        attrs.dimAmount = 0f
        attrs.flags = attrs.flags or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        attrs.flags = attrs.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND.inv()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            attrs.flags = attrs.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
            attrs.blurBehindRadius = 0
        }
        window.attributes = attrs
    }

    private fun animateWindowIn() {
        val density = uiContext.resources.displayMetrics.density
        val startY = (4f * density).toInt()
        val endY = (REST_BOTTOM_MARGIN_DP * density).toInt()
        windowAnimator?.cancel()
        windowAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ENTRY_DURATION_MS
            interpolator = APPLE_EASE_OUT
            addUpdateListener { anim ->
                if (destroyed.get()) return@addUpdateListener
                val f = anim.animatedValue as Float
                applyWindowFrame(
                    yPx = (startY + (endY - startY) * f).roundToInt(),
                    alpha = f.coerceIn(0f, 1f),
                    blurFraction = f
                )
            }
            start()
        }
    }

    private fun animateWindowOutAndFinish() {
        if (!dismissing.compareAndSet(false, true)) return
        val density = uiContext.resources.displayMetrics.density
        val startY = window.attributes.y
        val endY = (2f * density).toInt()
        val startAlpha = window.attributes.alpha.coerceIn(0f, 1f)
        windowAnimator?.cancel()
        windowAnimator = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = DISMISS_DURATION_MS
            interpolator = APPLE_DISMISS
            addUpdateListener { anim ->
                if (destroyed.get()) return@addUpdateListener
                val f = anim.animatedValue as Float
                applyWindowFrame(
                    yPx = (endY + (startY - endY) * f).roundToInt(),
                    alpha = (startAlpha * f).coerceIn(0f, 1f),
                    blurFraction = f
                )
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!destroyed.get()) {
                        onDismissFinished()
                    }
                }
            })
            start()
        }
    }

    private fun applyWindowFrame(yPx: Int, alpha: Float, blurFraction: Float) {
        try {
            val attrs = window.attributes
            attrs.y = yPx
            attrs.alpha = alpha
            window.attributes = attrs
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && crossWindowBlurActive) {
                window.setBackgroundBlurRadius((TARGET_BLUR_RADIUS * blurFraction).roundToInt().coerceIn(0, TARGET_BLUR_RADIUS))
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * Smoothly expands or collapses an upper panel (reply card or model picker) in place so the
     * bottom-anchored Liquid Glass capsule grows/shrinks continuously without ever blinking out.
     */
    private fun animatePanelVisibility(panel: View, show: Boolean, isReplyPanel: Boolean) {
        val prevAnim = if (isReplyPanel) replyHeightAnimator else modelPickerHeightAnimator
        prevAnim?.cancel()

        val density = uiContext.resources.displayMetrics.density
        if (show) {
            if (panel.visibility == View.VISIBLE && panel.layoutParams.height == ViewGroup.LayoutParams.WRAP_CONTENT && panel.alpha >= 0.99f) {
                return
            }
            val startH = if (panel.visibility == View.VISIBLE && panel.height > 0) panel.height else 0
            val widthSpec = View.MeasureSpec.makeMeasureSpec(
                assistGlassRoot.width.takeIf { it > 0 }
                    ?: min((430f * density).toInt(), uiContext.resources.displayMetrics.widthPixels - (32f * density).toInt()),
                View.MeasureSpec.EXACTLY
            )
            val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            panel.visibility = View.VISIBLE
            panel.measure(widthSpec, heightSpec)
            val targetH = panel.measuredHeight.coerceAtLeast((44f * density).toInt())

            panel.layoutParams = panel.layoutParams.apply { height = startH }
            panel.alpha = if (startH == 0) 0f else panel.alpha
            panel.translationY = if (startH == 0) 10f * density else 0f

            val anim = ValueAnimator.ofInt(startH, targetH).apply {
                duration = SECTION_EXPAND_MS
                interpolator = APPLE_EXPAND
                addUpdateListener { va ->
                    if (destroyed.get()) return@addUpdateListener
                    val h = va.animatedValue as Int
                    val frac = va.animatedFraction
                    panel.layoutParams = panel.layoutParams.apply { height = h }
                    panel.alpha = (frac * 1.25f).coerceIn(0f, 1f)
                    panel.translationY = (10f * density) * (1f - frac)
                    panel.requestLayout()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (destroyed.get()) return
                        panel.layoutParams = panel.layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
                        panel.alpha = 1f
                        panel.translationY = 0f
                        panel.requestLayout()
                    }
                })
            }
            if (isReplyPanel) replyHeightAnimator = anim else modelPickerHeightAnimator = anim
            anim.start()
        } else {
            if (panel.visibility != View.VISIBLE) return
            val startH = panel.height.takeIf { it > 0 } ?: run {
                panel.visibility = View.GONE
                return
            }
            val anim = ValueAnimator.ofInt(startH, 0).apply {
                duration = SECTION_COLLAPSE_MS
                interpolator = APPLE_DISMISS
                addUpdateListener { va ->
                    if (destroyed.get()) return@addUpdateListener
                    val h = va.animatedValue as Int
                    val frac = va.animatedFraction
                    panel.layoutParams = panel.layoutParams.apply { height = h }
                    panel.alpha = (1f - frac).coerceIn(0f, 1f)
                    panel.requestLayout()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (destroyed.get()) return
                        panel.visibility = View.GONE
                        panel.layoutParams = panel.layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
                        panel.alpha = 1f
                    }
                })
            }
            if (isReplyPanel) replyHeightAnimator = anim else modelPickerHeightAnimator = anim
            anim.start()
        }
    }

    private fun setupNativeBlurWithFallback(initialBlurAlpha: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val wm = uiContext.getSystemService(WindowManager::class.java)
            val listener = Consumer<Boolean> { enabled ->
                mainHandler.post {
                    if (!destroyed.get()) applyGlassSurfaceStyle(enabled, blurFraction = window.attributes.alpha)
                }
            }
            blurListener = listener
            try {
                wm?.addCrossWindowBlurEnabledListener(listener)
                applyGlassSurfaceStyle(wm?.isCrossWindowBlurEnabled == true, blurFraction = initialBlurAlpha)
            } catch (_: Throwable) {
                applyGlassSurfaceStyle(false, blurFraction = 0f)
            }
        } else {
            applyGlassSurfaceStyle(false, blurFraction = 0f)
        }
    }

    private fun applyGlassSurfaceStyle(blurEnabled: Boolean, blurFraction: Float = 1f) {
        crossWindowBlurActive = blurEnabled
        window.setBackgroundDrawableResource(
            if (blurEnabled) R.drawable.bg_apple_glass_blur else R.drawable.bg_apple_glass_fallback
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                window.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                val attrs = window.attributes
                attrs.blurBehindRadius = 0
                window.attributes = attrs
                window.setBackgroundBlurRadius(
                    if (blurEnabled) (TARGET_BLUR_RADIUS * blurFraction).roundToInt().coerceIn(0, TARGET_BLUR_RADIUS) else 0
                )
            } catch (_: Throwable) {
                crossWindowBlurActive = false
                window.setBackgroundDrawableResource(R.drawable.bg_apple_glass_fallback)
            }
        }
        refreshActiveRim()
    }

    private fun refreshActiveRim() {
        val active = isRecording || isRequestBusy
        if (active) {
            assistGlassRoot.setBackgroundResource(R.drawable.bg_apple_siri_rim_only)
        } else {
            assistGlassRoot.background = null
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupListeners() {
        btnAssistClose.setOnClickListener { cancelAndDismiss() }

        var downY = 0f
        val dismissThresholdPx = 36f * uiContext.resources.displayMetrics.density
        assistPillBar.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = ev.rawY
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (ev.rawY - downY > dismissThresholdPx) {
                        cancelAndDismiss()
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }

        btnAssistScreenToggle.setOnClickListener {
            includeScreen = !includeScreen
            store.saveAssistPrefs(includeScreen = includeScreen)
            renderToggleIcons()
            Toast.makeText(
                appContext,
                if (includeScreen) "已开启识屏（自动排除浮窗自身）" else "已关闭识屏",
                Toast.LENGTH_SHORT
            ).show()
        }

        btnAssistTtsToggle.setOnClickListener {
            ttsEnabled = !ttsEnabled
            store.saveAssistPrefs(ttsEnabled = ttsEnabled)
            if (!ttsEnabled) stopSpeaking()
            renderToggleIcons()
        }

        btnAssistExpand.setOnClickListener { openFullWorkspace() }
        btnAssistStop.setOnClickListener { cancelActiveTurn() }

        btnAssistModelChip.setOnClickListener {
            modelPickerOpen = !modelPickerOpen
            if (modelPickerOpen && modelFamilies.isEmpty()) {
                loadAvailableModelsAsync()
            } else if (modelPickerOpen) {
                renderModelPickerUi()
            }
            animatePanelVisibility(assistModelPickerPanel, show = modelPickerOpen, isReplyPanel = false)
        }

        etAssistInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val hasText = !s.isNullOrBlank()
                btnAssistSend.visibility = if (hasText) View.VISIBLE else View.GONE
                if (hasText && isRecording) cancelVoiceRecording()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        etAssistInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitTypedInput()
                true
            } else {
                false
            }
        }

        btnAssistSend.setOnClickListener { submitTypedInput() }

        btnAssistMic.setOnClickListener {
            if (isRecording) {
                stopRecordingAndSend()
                return@setOnClickListener
            }
            stopSpeaking()
            if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                startVoiceRecording()
            } else if (requestMicPermission != null) {
                requestMicPermission.invoke()
            } else {
                Toast.makeText(appContext, "请先在哈基米设置中授予麦克风权限", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun loadAvailableModelsAsync() {
        modelExec.execute {
            try {
                val port = findAliveGatewayPortQuick() ?: return@execute
                val res = SshTunnelService.postLocalGatewayApi(port, "assist-models", "{}", 8_000)
                if (!res.optBoolean("ok", false)) return@execute
                val defaultId = res.optString("defaultModelId", "")
                val arr = res.optJSONArray("families") ?: return@execute
                val parsed = mutableListOf<ModelFamilyGroup>()
                for (i in 0 until arr.length()) {
                    val fObj = arr.optJSONObject(i) ?: continue
                    val effortsArr = fObj.optJSONArray("efforts") ?: continue
                    val efforts = mutableListOf<ModelEffortOption>()
                    for (j in 0 until effortsArr.length()) {
                        val eObj = effortsArr.optJSONObject(j) ?: continue
                        efforts.add(
                            ModelEffortOption(
                                effort = eObj.optString("effort", "Default"),
                                modelId = eObj.optString("modelId", ""),
                                label = eObj.optString("label", ""),
                                supportsAudio = eObj.optBoolean("supportsAudio", false)
                            )
                        )
                    }
                    if (efforts.isNotEmpty()) {
                        parsed.add(
                            ModelFamilyGroup(
                                name = fObj.optString("name", ""),
                                shortName = fObj.optString("shortName", fObj.optString("name", "")),
                                supportsAudio = fObj.optBoolean("supportsAudio", false),
                                efforts = efforts
                            )
                        )
                    }
                }
                if (parsed.isEmpty()) return@execute

                mainHandler.post {
                    if (destroyed.get()) return@post
                    modelFamilies = parsed
                    syncSelectedModelWithCatalog(defaultId)
                    renderModelChipText()
                    if (modelPickerOpen) renderModelPickerUi()
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun syncSelectedModelWithCatalog(defaultModelId: String) {
        val targetId = selectedModelId.ifBlank { defaultModelId }
        for (i in modelFamilies.indices) {
            val match = modelFamilies[i].efforts.firstOrNull { it.modelId == targetId }
            if (match != null) {
                selectedFamilyIndex = i
                selectedModelId = match.modelId
                selectedModelLabel = formatCompactModelChip(modelFamilies[i].shortName, match.effort)
                store.saveAssistPrefs(modelId = selectedModelId, modelLabel = selectedModelLabel)
                return
            }
        }
        val firstFam = modelFamilies.firstOrNull() ?: return
        val firstEff = firstFam.efforts.firstOrNull() ?: return
        selectedFamilyIndex = 0
        if (selectedModelId.isBlank()) {
            selectedModelId = firstEff.modelId
            selectedModelLabel = formatCompactModelChip(firstFam.shortName, firstEff.effort)
            store.saveAssistPrefs(modelId = selectedModelId, modelLabel = selectedModelLabel)
        }
    }

    private fun formatCompactModelChip(shortName: String, effort: String): String {
        val effShort = when {
            effort.equals("Default", ignoreCase = true) || effort.isBlank() -> ""
            effort.equals("Medium", ignoreCase = true) -> "Med"
            else -> effort
        }
        return if (effShort.isEmpty()) shortName else "$shortName·$effShort"
    }

    private fun renderModelChipText() {
        val display = selectedModelLabel.ifBlank { "模型" }
        btnAssistModelChip.text = "$display ▾"
    }

    private fun renderModelPickerUi() {
        assistFamilyRow.removeAllViews()
        assistEffortRow.removeAllViews()
        if (modelFamilies.isEmpty()) {
            tvAssistModelHint.visibility = View.VISIBLE
            tvAssistModelHint.text = "正在加载可用模型…"
            return
        }
        val density = uiContext.resources.displayMetrics.density
        val padH = (11f * density).toInt()
        val marginEnd = (6f * density).toInt()
        val blueColor = ContextCompat.getColor(uiContext, R.color.apple_blue)
        val labelColor = ContextCompat.getColor(uiContext, R.color.apple_label)
        val secondaryColor = ContextCompat.getColor(uiContext, R.color.apple_label_secondary)
        val pillBg = ContextCompat.getColor(uiContext, R.color.glass_pill_fill)
        val segActiveBg = ContextCompat.getColor(uiContext, R.color.apple_segment_active)

        modelFamilies.forEachIndexed { idx, fam ->
            val selected = idx == selectedFamilyIndex
            val pill = TextView(uiContext).apply {
                text = if (fam.supportsAudio) fam.shortName else "${fam.shortName}·字"
                textSize = 12f
                setTextColor(if (selected) Color.WHITE else secondaryColor)
                gravity = Gravity.CENTER
                setPadding(padH, (5f * density).toInt(), padH, (5f * density).toInt())
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 999f * density
                    setColor(if (selected) blueColor else pillBg)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = marginEnd }
                setOnClickListener {
                    selectedFamilyIndex = idx
                    val curEffort = findCurrentEffortName()
                    val picked = fam.efforts.firstOrNull { it.effort.equals(curEffort, ignoreCase = true) }
                        ?: fam.efforts.firstOrNull { it.effort.equals("High", ignoreCase = true) }
                        ?: fam.efforts.first()
                    selectModelOption(fam, picked, closeAfter = false)
                }
            }
            assistFamilyRow.addView(pill)
        }

        val activeFam = modelFamilies.getOrNull(selectedFamilyIndex) ?: return
        activeFam.efforts.forEach { eff ->
            val selected = eff.modelId == selectedModelId
            val seg = TextView(uiContext).apply {
                text = eff.effort
                textSize = 12f
                setTextColor(if (selected) labelColor else secondaryColor)
                gravity = Gravity.CENTER
                setPadding((6f * density).toInt(), (6f * density).toInt(), (6f * density).toInt(), (6f * density).toInt())
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 9f * density
                    setColor(if (selected) segActiveBg else Color.TRANSPARENT)
                }
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    selectModelOption(activeFam, eff, closeAfter = true)
                }
            }
            assistEffortRow.addView(seg)
        }
    }

    private fun findCurrentEffortName(): String {
        for (f in modelFamilies) {
            val found = f.efforts.firstOrNull { it.modelId == selectedModelId }
            if (found != null) return found.effort
        }
        return "High"
    }

    private fun selectModelOption(fam: ModelFamilyGroup, eff: ModelEffortOption, closeAfter: Boolean) {
        selectedModelId = eff.modelId
        selectedModelLabel = formatCompactModelChip(fam.shortName, eff.effort)
        store.saveAssistPrefs(modelId = selectedModelId, modelLabel = selectedModelLabel)
        renderModelChipText()
        renderModelPickerUi()
        if (!eff.supportsAudio) {
            tvAssistModelHint.visibility = View.VISIBLE
            tvAssistModelHint.text = "此模型仅支持打字（语音将自动回落至支持语音的模型）"
        } else {
            tvAssistModelHint.visibility = View.GONE
        }
        if (closeAfter) {
            modelPickerOpen = false
            animatePanelVisibility(assistModelPickerPanel, show = false, isReplyPanel = false)
        }
    }

    private fun initTts() {
        try {
            tts = TextToSpeech(appContext, this)
        } catch (_: Throwable) {
            ttsReady = false
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            try {
                val res = tts?.setLanguage(Locale.SIMPLIFIED_CHINESE)
                ttsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
                if (!ttsReady) {
                    tts?.setLanguage(Locale.getDefault())
                    ttsReady = true
                }
            } catch (_: Throwable) {
                ttsReady = false
            }
        }
    }

    private fun speakIfEnabled(replyText: String) {
        if (!ttsEnabled || !ttsReady || replyText.isBlank()) return
        if (replyText == lastSpokenReply) return
        val clean = AssistUtils.cleanReplyForSpeech(replyText)
        if (clean.isBlank()) return
        lastSpokenReply = replyText
        try {
            tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "hakimi_assist_${System.currentTimeMillis()}")
        } catch (_: Throwable) {
        }
    }

    private fun stopSpeaking() {
        try {
            tts?.stop()
        } catch (_: Throwable) {
        }
    }

    private fun renderToggleIcons() {
        val hasScreen = systemScreenshotFile?.isFile == true || cachedFallbackImageBase64.isNotBlank()
        val eyeTint = when {
            !includeScreen -> ContextCompat.getColor(uiContext, R.color.apple_label_tertiary)
            hasScreen -> ContextCompat.getColor(uiContext, R.color.apple_green)
            else -> ContextCompat.getColor(uiContext, R.color.apple_blue)
        }
        btnAssistScreenToggle.imageTintList = ColorStateList.valueOf(eyeTint)

        val ttsTint = if (ttsEnabled) {
            ContextCompat.getColor(uiContext, R.color.apple_blue)
        } else {
            ContextCompat.getColor(uiContext, R.color.apple_label_tertiary)
        }
        btnAssistTtsToggle.imageTintList = ColorStateList.valueOf(ttsTint)

        btnAssistMic.imageTintList = ColorStateList.valueOf(
            if (isRecording) Color.WHITE else ContextCompat.getColor(uiContext, R.color.glass_mic_idle_icon)
        )

        btnAssistClose.imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(uiContext, R.color.glass_close_icon)
        )
    }

    private fun updateCompactHint(msg: String) {
        if (destroyed.get()) return
        mainHandler.post {
            if (!destroyed.get()) {
                etAssistInput.hint = msg
            }
        }
    }

    private fun isMicSilencedBySystem(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return try {
            val am = appContext.getSystemService(AudioManager::class.java) ?: return false
            am.activeRecordingConfigurations.any { it.isClientSilenced }
        } catch (_: Throwable) {
            false
        }
    }

    private fun startVoiceRecording() {
        if (isRecording || micStartPending || destroyed.get() || dismissing.get()) return
        // Always pause wake-word AudioRecord before opening MediaRecorder so there is zero mic contention
        WakeWordManager.pauseForAssist()
        stopSpeaking()
        if (isOverlayDialogHost && !WakeWordService.isForegroundActive && !HakimiVoiceInteractionService.isBound()) {
            micStartPending = true
            updateCompactHint("正在启动麦克风…")
            val requested = WakeWordService.acquireAssistMicLease(appContext)
            if (!requested) {
                micStartPending = false
                if (onFallbackToActivityForMic != null) {
                    onFallbackToActivityForMic.invoke()
                } else {
                    beginMediaRecorderNow()
                }
                return
            }
            waitForMicFgsThenRecord(attempt = 0)
            return
        }
        beginMediaRecorderNow()
    }

    private fun waitForMicFgsThenRecord(attempt: Int) {
        if (destroyed.get() || dismissing.get() || !micStartPending) {
            micStartPending = false
            return
        }
        if (WakeWordService.isForegroundActive || HakimiVoiceInteractionService.isBound()) {
            micStartPending = false
            beginMediaRecorderNow()
            return
        }
        if (attempt >= 12) { // ~360ms
            micStartPending = false
            if (onFallbackToActivityForMic != null) {
                WakeWordService.releaseAssistMicLease(appContext)
                onFallbackToActivityForMic.invoke()
            } else {
                beginMediaRecorderNow()
            }
            return
        }
        mainHandler.postDelayed({ waitForMicFgsThenRecord(attempt + 1) }, 30L)
    }

    private fun beginMediaRecorderNow() {
        if (isRecording || destroyed.get() || dismissing.get()) return
        stopSpeaking()
        silencedFallbackTriggered = false
        val outFile = File(appContext.cacheDir, "assist_voice_${System.currentTimeMillis()}.m4a")
        try {
            val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(appContext)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            rec.setAudioSource(MediaRecorder.AudioSource.MIC)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            rec.setAudioSamplingRate(16_000)
            rec.setAudioEncodingBitRate(32_000)
            rec.setAudioChannels(1)
            rec.setOutputFile(outFile.absolutePath)
            rec.prepare()
            rec.start()

            mediaRecorder = rec
            recordingFile = outFile
            isRecording = true
            recordingStartedAtMs = System.currentTimeMillis()
            speechDetected = false
            lastLoudAtMs = recordingStartedAtMs

            btnAssistMic.setBackgroundResource(R.drawable.bg_apple_mic_listening)
            btnAssistMic.setImageResource(R.drawable.ic_stop_sf)
            renderToggleIcons()
            assistVolumeBar.visibility = View.VISIBLE
            assistVolumeBar.progress = 10
            refreshActiveRim()
            updateCompactHint("正在聆听…")
            mainHandler.removeCallbacks(amplitudeTick)
            mainHandler.postDelayed(amplitudeTick, 120L)
        } catch (e: Throwable) {
            cancelVoiceRecording()
            Toast.makeText(appContext, "启动录音失败：${e.message}", Toast.LENGTH_SHORT).show()
            updateCompactHint("问哈基米…")
        }
    }

    private fun cancelVoiceRecording(resumeWakeWord: Boolean = true) {
        micStartPending = false
        mainHandler.removeCallbacks(amplitudeTick)
        isRecording = false
        try {
            mediaRecorder?.stop()
        } catch (_: Throwable) {
        }
        try {
            mediaRecorder?.release()
        } catch (_: Throwable) {
        }
        mediaRecorder = null
        try {
            recordingFile?.delete()
        } catch (_: Throwable) {
        }
        recordingFile = null
        if (isOverlayDialogHost) {
            WakeWordService.releaseAssistMicLease(appContext)
        }
        btnAssistMic.setBackgroundResource(R.drawable.bg_apple_mic_idle)
        btnAssistMic.setImageResource(R.drawable.ic_mic_sf)
        renderToggleIcons()
        assistVolumeBar.visibility = View.GONE
        refreshActiveRim()
        updateCompactHint("问哈基米…")
        if (resumeWakeWord && !destroyed.get() && !dismissing.get()) {
            WakeWordManager.resumeForFollowUp(appContext)
        }
    }

    private fun stopRecordingAndSend() {
        if (!isRecording) return
        micStartPending = false
        mainHandler.removeCallbacks(amplitudeTick)
        isRecording = false
        val durationMs = System.currentTimeMillis() - recordingStartedAtMs
        val file = recordingFile
        try {
            mediaRecorder?.stop()
        } catch (_: Throwable) {
        }
        try {
            mediaRecorder?.release()
        } catch (_: Throwable) {
        }
        mediaRecorder = null
        recordingFile = null
        if (isOverlayDialogHost) {
            WakeWordService.releaseAssistMicLease(appContext)
        }

        btnAssistMic.setBackgroundResource(R.drawable.bg_apple_mic_idle)
        btnAssistMic.setImageResource(R.drawable.ic_mic_sf)
        renderToggleIcons()
        assistVolumeBar.visibility = View.GONE
        refreshActiveRim()

        // Immediately re-arm offline wake-word listening so the user can hands-free barge in
        // ("嘿 Gemini") during thinking, streaming, or TTS playback to ask a follow-up question.
        if (!destroyed.get() && !dismissing.get()) {
            WakeWordManager.resumeForFollowUp(appContext)
        }

        if (file == null || !file.isFile || file.length() < 400 || durationMs < 350L) {
            try {
                file?.delete()
            } catch (_: Throwable) {
            }
            updateCompactHint("说话时间太短，点麦克风重试…")
            return
        }

        val typedText = etAssistInput.text.toString().trim()
        etAssistInput.setText("")
        val displayPrompt = if (typedText.isNotBlank()) "语音 · $typedText" else "语音提问"
        dispatchAssistQuery(typedText, file, displayPrompt)
    }

    private fun submitTypedInput() {
        val text = etAssistInput.text.toString().trim()
        if (text.isBlank()) return
        if (isRecording) cancelVoiceRecording()
        stopSpeaking()
        etAssistInput.setText("")
        hideKeyboard()
        dispatchAssistQuery(text, null, text)
    }

    private fun hideKeyboard() {
        try {
            val imm = appContext.getSystemService(InputMethodManager::class.java)
            imm?.hideSoftInputFromWindow(etAssistInput.windowToken, 0)
            etAssistInput.clearFocus()
        } catch (_: Throwable) {
        }
    }

    /**
     * Resolves the pre-captured screenshot without EVER hiding or blinking the glass capsule.
     * Priority: (1) Native OS VoiceInteractionSession screenshot -> (2) Already-finished pre-capture
     * -> (3) In-flight pre-capture Future started right before the capsule glided onto screen.
     */
    private fun resolvePreCapturedScreen(): Pair<String, String>? {
        val sysFile = systemScreenshotFile
        if (sysFile != null && sysFile.isFile && sysFile.length() > 512) {
            return try {
                Base64.encodeToString(sysFile.readBytes(), Base64.NO_WRAP) to "image/jpeg"
            } catch (_: Throwable) {
                null
            }
        }
        if (cachedFallbackImageBase64.isNotBlank()) {
            return cachedFallbackImageBase64 to cachedFallbackImageMime
        }
        val fut = preCaptureFuture ?: return null
        return try {
            val res = fut.get(3_500L, TimeUnit.MILLISECONDS)
            if (res != null && res.first.isNotBlank()) {
                cachedFallbackImageBase64 = res.first
                cachedFallbackImageMime = res.second
                res
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun dispatchAssistQuery(text: String, audioFile: File?, displayPrompt: String) {
        if (isRequestBusy) {
            Toast.makeText(appContext, "正在思考中，请稍候或点停止", Toast.LENGTH_SHORT).show()
            try {
                audioFile?.delete()
            } catch (_: Throwable) {
            }
            return
        }
        isRequestBusy = true
        if (modelPickerOpen) {
            modelPickerOpen = false
            animatePanelVisibility(assistModelPickerPanel, show = false, isReplyPanel = false)
        }
        refreshActiveRim()
        lastSpokenReply = ""
        val currentGen = ++pollGeneration

        tvAssistUserPrompt.text = displayPrompt
        tvAssistReply.text = "正在思考…"
        btnAssistStop.visibility = View.VISIBLE
        updateCompactHint("正在思考…")
        // Smoothly expand the glass capsule IN PLACE (never hide/re-appear!)
        animatePanelVisibility(assistReplyContainer, show = true, isReplyPanel = true)
        capReplyScrollHeight()

        val captureScreenSnapshot = includeScreen
        val prevCascadeId = activeCascadeId
        val requestedModelSnapshot = selectedModelId

        workerExec.execute {
            try {
                FlClashAutoStarter.ensureStartedAndWaitReady(
                    context = appContext,
                    maxWaitMs = 5_000L,
                    onStarting = {
                        mainHandler.post {
                            if (!destroyed.get() && currentGen == pollGeneration) {
                                updateCompactHint("正在自动开启 FlClash 代理…")
                                tvAssistReply.text = "正在自动开启 FlClash 代理…"
                            }
                        }
                    }
                )
                if (destroyed.get() || currentGen != pollGeneration) return@execute

                val port = resolveOrStartGatewayPort()
                activePort = port
                if (destroyed.get() || currentGen != pollGeneration) return@execute

                var imageB64 = ""
                var imageMime = "image/jpeg"
                if (captureScreenSnapshot) {
                    val shot = resolvePreCapturedScreen()
                    if (shot != null) {
                        imageB64 = shot.first
                        imageMime = shot.second
                    }
                }
                if (destroyed.get() || currentGen != pollGeneration) return@execute

                val payload = JSONObject().apply {
                    if (prevCascadeId.isNotBlank()) put("cascadeId", prevCascadeId)
                    if (requestedModelSnapshot.isNotBlank()) put("modelId", requestedModelSnapshot)
                    if (text.isNotBlank()) put("text", text)
                    if (audioFile != null && audioFile.isFile) {
                        val audioBytes = audioFile.readBytes()
                        put("audioBase64", Base64.encodeToString(audioBytes, Base64.NO_WRAP))
                        put("audioMimeType", "audio/mp4")
                    }
                    if (imageB64.isNotBlank()) {
                        put("imageBase64", imageB64)
                        put("imageMimeType", imageMime)
                    }
                    put("captureLocalScreen", false)
                }
                try {
                    audioFile?.delete()
                } catch (_: Throwable) {
                }

                val askRes = SshTunnelService.postLocalGatewayApi(port, "assist-ask", payload.toString(), 45_000)
                if (!askRes.optBoolean("ok", false)) {
                    throw IllegalStateException(askRes.optString("error", "发送失败"))
                }
                val cid = askRes.optString("cascadeId", "")
                val initialStepCount = askRes.optInt("initialStepCount", 0)

                if (destroyed.get() || currentGen != pollGeneration) {
                    if (cid.isNotBlank() && !promotedToWorkspace) {
                        cleanupEphemeralCascadeAsync(port, cid)
                    }
                    return@execute
                }
                activeCascadeId = cid

                val fallbackNote = askRes.optString("fallbackNote", "")
                mainHandler.post {
                    if (destroyed.get() || currentGen != pollGeneration) return@post
                    renderToggleIcons()
                    if (fallbackNote.isNotBlank()) {
                        Toast.makeText(appContext, fallbackNote, Toast.LENGTH_SHORT).show()
                    }
                }

                pollLoop(port, cid, initialStepCount, currentGen)
            } catch (e: Throwable) {
                try {
                    audioFile?.delete()
                } catch (_: Throwable) {
                }
                mainHandler.post {
                    if (destroyed.get() || currentGen != pollGeneration) return@post
                    isRequestBusy = false
                    refreshActiveRim()
                    btnAssistStop.visibility = View.GONE
                    val msg = e.message ?: e.javaClass.simpleName
                    tvAssistReply.text = "出错了：$msg"
                    updateCompactHint("继续提问…")
                }
            }
        }
    }

    private fun pollLoop(port: Int, cascadeId: String, afterStepIndex: Int, generation: Int) {
        val startedAt = System.currentTimeMillis()
        var sawRunning = false
        var lastReply = ""
        while (!destroyed.get() && generation == pollGeneration) {
            Thread.sleep(650L)
            if (destroyed.get() || generation != pollGeneration) return
            val elapsed = System.currentTimeMillis() - startedAt
            if (elapsed > 180_000L) {
                mainHandler.post {
                    if (destroyed.get() || generation != pollGeneration) return@post
                    isRequestBusy = false
                    refreshActiveRim()
                    btnAssistStop.visibility = View.GONE
                    updateCompactHint("可点「继续 ↗」查看完整回复")
                }
                return
            }

            val pollPayload = JSONObject().apply {
                put("cascadeId", cascadeId)
                put("afterStepIndex", afterStepIndex)
            }
            val pollRes = try {
                SshTunnelService.postLocalGatewayApi(port, "assist-poll", pollPayload.toString(), 15_000)
            } catch (_: Throwable) {
                continue
            }
            if (!pollRes.optBoolean("ok", false)) continue

            val running = pollRes.optBoolean("running", false)
            val waitingForUser = pollRes.optBoolean("waitingForUser", false)
            val replyText = pollRes.optString("replyText", "")
            val activityText = pollRes.optString("activityText", "")
            if (running) sawRunning = true
            if (replyText.isNotBlank()) lastReply = replyText

            mainHandler.post {
                if (destroyed.get() || generation != pollGeneration) return@post
                if (activityText.isNotBlank()) updateCompactHint(activityText)
                if (lastReply.isNotBlank()) {
                    tvAssistReply.text = lastReply
                    capReplyScrollHeight()
                    assistReplyScroll.post { assistReplyScroll.fullScroll(View.FOCUS_DOWN) }
                } else if (activityText.isNotBlank()) {
                    tvAssistReply.text = activityText
                }
            }

            val finished = !running && (lastReply.isNotBlank() || waitingForUser || sawRunning || elapsed >= 4_000L)
            if (finished) {
                mainHandler.post {
                    if (destroyed.get() || generation != pollGeneration) return@post
                    isRequestBusy = false
                    refreshActiveRim()
                    btnAssistStop.visibility = View.GONE
                    updateCompactHint("继续追问…")
                    if (lastReply.isNotBlank()) {
                        tvAssistReply.text = lastReply
                        capReplyScrollHeight()
                        speakIfEnabled(lastReply)
                    } else if (waitingForUser) {
                        tvAssistReply.text = "任务等待确认，请点上方「继续 ↗」在哈基米中处理。"
                    } else {
                        tvAssistReply.text = "已完成，可点上方「继续 ↗」查看详情。"
                    }
                }
                return
            }
        }
    }

    private fun cancelActiveTurn(updateHint: Boolean = true) {
        val cid = activeCascadeId
        val port = activePort
        pollGeneration++
        isRequestBusy = false
        refreshActiveRim()
        btnAssistStop.visibility = View.GONE
        stopSpeaking()
        if (updateHint) {
            updateCompactHint("已停止，可继续提问…")
        }
        if (cid.isNotBlank() && port > 0) {
            Thread {
                try {
                    val payload = JSONObject().put("cascadeId", cid).toString()
                    SshTunnelService.postLocalGatewayApi(port, "assist-cancel", payload, 4_000)
                } catch (_: Throwable) {
                }
            }.start()
        }
    }

    private fun findAliveGatewayPortQuick(): Int? {
        val snap = SshTunnelService.snapshot
        if (snap.phase == TunnelPhase.CONNECTED && snap.localPort > 0) return snap.localPort
        val cfg = store.load()
        if (cfg.isLocalMode()) {
            val port = cfg.localGatewayPort.coerceIn(1, 65535)
            if (probeLocalGatewayAlive(port)) return port
        }
        return null
    }

    private fun resolveOrStartGatewayPort(): Int {
        val quick = findAliveGatewayPortQuick()
        if (quick != null) return quick
        val cfg = store.load()
        if (cfg.isLocalMode()) {
            val port = cfg.localGatewayPort.coerceIn(1, 65535)
            updateCompactHint("正在唤醒本机引擎…")
            SshTunnelService.startTunnel(appContext)
            for (i in 1..25) {
                Thread.sleep(600L)
                if (probeLocalGatewayAlive(port)) return port
            }
            throw IllegalStateException("平板本机引擎未能及时响应，请先打开「哈基米」")
        }
        if (cfg.isReadyForAutoConnect()) {
            updateCompactHint("正在连接远程主机…")
            SshTunnelService.startTunnel(appContext)
            for (i in 1..25) {
                Thread.sleep(600L)
                val cur = SshTunnelService.snapshot
                if (cur.phase == TunnelPhase.CONNECTED && cur.localPort > 0) return cur.localPort
                if (cur.phase == TunnelPhase.ERROR) throw IllegalStateException(cur.message)
            }
        }
        throw IllegalStateException("请先在「哈基米」中启动平板本机模式或连接远程主机")
    }

    private fun probeLocalGatewayAlive(port: Int): Boolean {
        return try {
            val conn = (URL("http://127.0.0.1:$port/__hakimi__/health").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 1500
                readTimeout = 1500
                useCaches = false
            }
            try {
                conn.responseCode == 200
            } finally {
                conn.disconnect()
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun capReplyScrollHeight() {
        val maxH = (uiContext.resources.displayMetrics.heightPixels * 0.28f).toInt().coerceAtLeast(180)
        assistReplyScroll.post {
            if (!destroyed.get() && assistReplyScroll.height > maxH) {
                val lp = assistReplyScroll.layoutParams
                lp.height = maxH
                assistReplyScroll.layoutParams = lp
            }
        }
    }

    private fun openFullWorkspace() {
        promotedToWorkspace = true
        stopSpeaking()
        if (isRecording) cancelVoiceRecording()
        val cid = activeCascadeId
        val cfg = store.load()
        val snap = SshTunnelService.snapshot
        val targetPort = when {
            activePort > 0 -> activePort
            snap.phase == TunnelPhase.CONNECTED && snap.localPort > 0 -> snap.localPort
            cfg.isLocalMode() -> cfg.localGatewayPort
            else -> 0
        }
        if (cid.isNotBlank() && targetPort > 0) {
            Thread {
                try {
                    val payload = JSONObject().put("cascadeId", cid).toString()
                    SshTunnelService.postLocalGatewayApi(targetPort, "assist-keep", payload, 3_000)
                } catch (_: Throwable) {
                }
            }.start()
        }
        if (targetPort > 0) {
            if (cfg.isLocalMode() && snap.phase != TunnelPhase.CONNECTED && snap.phase != TunnelPhase.CONNECTING) {
                SshTunnelService.startTunnel(appContext)
            }
            val intent = Intent(appContext, WebWorkspaceActivity::class.java).apply {
                putExtra(WebWorkspaceActivity.EXTRA_PORT, targetPort)
                if (cid.isNotBlank()) {
                    putExtra(WebWorkspaceActivity.EXTRA_CASCADE_ID, cid)
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            appContext.startActivity(intent)
        } else {
            val intent = Intent(appContext, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            appContext.startActivity(intent)
        }
        animateWindowOutAndFinish()
    }

    fun cancelAndDismiss() {
        pollGeneration++
        isRequestBusy = false
        stopSpeaking()
        if (isRecording) cancelVoiceRecording()
        if (!promotedToWorkspace) {
            cleanupEphemeralCascadeAsync(activePort, activeCascadeId)
        }
        animateWindowOutAndFinish()
    }

    private fun cleanupEphemeralCascadeAsync(port: Int, cascadeId: String) {
        if (cascadeId.isBlank() || port <= 0) return
        if (cleanedUpCascadeId == cascadeId) return
        cleanedUpCascadeId = cascadeId
        Thread {
            try {
                val payload = JSONObject().put("cascadeId", cascadeId).toString()
                SshTunnelService.postLocalGatewayApi(port, "assist-cleanup", payload, 4_000)
            } catch (_: Throwable) {
            }
        }.start()
    }

    fun destroy() {
        if (!destroyed.compareAndSet(false, true)) return
        pollGeneration++
        windowAnimator?.cancel()
        replyHeightAnimator?.cancel()
        modelPickerHeightAnimator?.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            blurListener?.let { l ->
                try {
                    uiContext.getSystemService(WindowManager::class.java)?.removeCrossWindowBlurEnabledListener(l)
                } catch (_: Throwable) {
                }
            }
        }
        blurListener = null
        cancelVoiceRecording(resumeWakeWord = false)
        stopSpeaking()
        if (!promotedToWorkspace) {
            cleanupEphemeralCascadeAsync(activePort, activeCascadeId)
        }
        try {
            tts?.shutdown()
        } catch (_: Throwable) {
        }
        tts = null
        try {
            systemScreenshotFile?.delete()
        } catch (_: Throwable) {
        }
        workerExec.shutdownNow()
        modelExec.shutdownNow()
        if (isOverlayDialogHost) {
            WakeWordService.releaseAssistMicLease(appContext)
        }
        WakeWordManager.resumeAfterAssist(appContext)
    }
}
