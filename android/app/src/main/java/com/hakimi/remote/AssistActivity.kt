package com.hakimi.remote

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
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
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer
import kotlin.math.min

class AssistActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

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
        const val EXTRA_FROM_SYSTEM_ASSIST = "extra_from_system_assist"
        const val EXTRA_FROM_TILE = "extra_from_tile"
        const val EXTRA_FROM_WAKE_WORD = "extra_from_wake_word"

        @Volatile
        private var activeRef: WeakReference<AssistActivity>? = null

        @Volatile
        private var pendingScreenshotPath: String? = null

        fun notifySystemScreenshotReady(filePath: String) {
            pendingScreenshotPath = filePath
            activeRef?.get()?.onSystemScreenshotArrived(filePath)
        }
    }

    private lateinit var store: ConfigStore
    private lateinit var assistGlassRoot: View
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

    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerExec = Executors.newSingleThreadExecutor()
    private val modelExec = Executors.newSingleThreadExecutor()
    private val destroyed = AtomicBoolean(false)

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

    // Dynamic Model & Effort catalog state
    private var modelFamilies: List<ModelFamilyGroup> = emptyList()
    private var selectedModelId: String = ""
    private var selectedModelLabel: String = ""
    private var selectedFamilyIndex: Int = 0
    private var modelPickerOpen: Boolean = false

    // Voice recording state
    private var mediaRecorder: MediaRecorder? = null
    private var recordingFile: File? = null
    private var isRecording: Boolean = false
    private var recordingStartedAtMs: Long = 0L
    private var speechDetected: Boolean = false
    private var lastLoudAtMs: Long = 0L

    // Android Text-to-Speech
    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false
    private var lastSpokenReply: String = ""

    private val recordPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startVoiceRecording()
        } else {
            Toast.makeText(this, "未授予麦克风权限，可直接打字提问", Toast.LENGTH_SHORT).show()
            updateCompactHint("问哈基米…")
        }
    }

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

            val silenceMs = if (speechDetected) now - lastLoudAtMs else 0L
            if ((speechDetected && elapsedMs >= 1200L && silenceMs >= 1800L) || elapsedMs >= 45_000L) {
                stopRecordingAndSend()
                return
            }
            mainHandler.postDelayed(this, 120L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Synchronously release wake-word AudioRecord BEFORE MediaRecorder opens the microphone
        WakeWordManager.pauseForAssist()
        FlClashAutoStarter.ensureStartedAsync(this)

        setContentView(R.layout.activity_assist_overlay)
        activeRef = WeakReference(this)

        store = ConfigStore(this)
        val cfg = store.load()
        includeScreen = cfg.assistIncludeScreen
        ttsEnabled = cfg.assistTtsEnabled
        selectedModelId = cfg.assistModelId
        selectedModelLabel = cfg.assistModelLabel

        bindViews()
        configureCompactFloatingWindow()
        setupNativeBlurWithFallback()
        setupListeners()
        initTts()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                cancelAndDismiss()
            }
        })

        consumePendingScreenshotIfFresh()
        renderToggleIcons()
        renderModelChipText()
        loadAvailableModelsAsync()

        val triggeredByWakeWord = intent.getBooleanExtra(EXTRA_FROM_WAKE_WORD, false)
        if (cfg.assistAutoListen || triggeredByWakeWord) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                mainHandler.postDelayed({
                    if (!destroyed.get() && !isRecording && !isRequestBusy && etAssistInput.text.isNullOrBlank()) {
                        startVoiceRecording()
                    }
                }, 140L)
            } else {
                updateCompactHint("点麦克风说话，或直接打字…")
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        WakeWordManager.pauseForAssist()
        FlClashAutoStarter.ensureStartedAsync(this)
        consumePendingScreenshotIfFresh()
        renderToggleIcons()
        if (intent.getBooleanExtra(EXTRA_FROM_WAKE_WORD, false) &&
            !isRecording &&
            !isRequestBusy &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            mainHandler.postDelayed({
                if (!destroyed.get() && !isRecording && !isRequestBusy) {
                    startVoiceRecording()
                }
            }, 120L)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        configureCompactFloatingWindow()
    }

    override fun onTouchEvent(event: MotionEvent?): Boolean {
        if (event?.action == MotionEvent.ACTION_OUTSIDE) {
            cancelAndDismiss()
            return true
        }
        return super.onTouchEvent(event)
    }

    private fun consumePendingScreenshotIfFresh() {
        val candidatePath = pendingScreenshotPath
        pendingScreenshotPath = null
        if (!candidatePath.isNullOrBlank()) {
            val f = File(candidatePath)
            if (f.isFile && f.length() > 512) {
                systemScreenshotFile = f
                cachedFallbackImageBase64 = ""
                return
            }
        }
        if (intent.getBooleanExtra(EXTRA_FROM_SYSTEM_ASSIST, false)) {
            val cached = File(cacheDir, "assist_screen.jpg")
            if (cached.isFile && cached.length() > 512 && System.currentTimeMillis() - cached.lastModified() < 5000L) {
                systemScreenshotFile = cached
                cachedFallbackImageBase64 = ""
            }
        }
    }

    private fun onSystemScreenshotArrived(path: String) {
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

    private fun bindViews() {
        assistGlassRoot = findViewById(R.id.assistGlassRoot)
        assistPillBar = findViewById(R.id.assistPillBar)
        assistReplyContainer = findViewById(R.id.assistReplyContainer)
        tvAssistUserPrompt = findViewById(R.id.tvAssistUserPrompt)
        btnAssistTtsToggle = findViewById(R.id.btnAssistTtsToggle)
        btnAssistStop = findViewById(R.id.btnAssistStop)
        btnAssistExpand = findViewById(R.id.btnAssistExpand)
        assistReplyScroll = findViewById(R.id.assistReplyScroll)
        tvAssistReply = findViewById(R.id.tvAssistReply)
        assistModelPickerPanel = findViewById(R.id.assistModelPickerPanel)
        assistFamilyRow = findViewById(R.id.assistFamilyRow)
        assistEffortRow = findViewById(R.id.assistEffortRow)
        tvAssistModelHint = findViewById(R.id.tvAssistModelHint)
        etAssistInput = findViewById(R.id.etAssistInput)
        assistVolumeBar = findViewById(R.id.assistVolumeBar)
        btnAssistModelChip = findViewById(R.id.btnAssistModelChip)
        btnAssistScreenToggle = findViewById(R.id.btnAssistScreenToggle)
        btnAssistSend = findViewById(R.id.btnAssistSend)
        btnAssistMic = findViewById(R.id.btnAssistMic)
        btnAssistClose = findViewById(R.id.btnAssistClose)
    }

    /**
     * Sizes the Activity window strictly to the compact floating capsule (never fullscreen!),
     * keeps the underlying screen 100% sharp and un-dimmed, and enables instant dismiss when
     * tapping anywhere outside the capsule.
     */
    private fun configureCompactFloatingWindow() {
        val dm = resources.displayMetrics
        val density = dm.density
        val compactWidth = min((430f * density).toInt(), dm.widthPixels - (32f * density).toInt())
        window.setLayout(compactWidth, WindowManager.LayoutParams.WRAP_CONTENT)
        window.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)

        val attrs = window.attributes
        attrs.y = (32f * density).toInt()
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
        setFinishOnTouchOutside(true)
    }

    /**
     * Uses Android 12+ (API 31+) window.setBackgroundBlurRadius() ONLY (no FLAG_BLUR_BEHIND!),
     * clipping native frosted-glass blur strictly to the compact rounded capsule while keeping
     * 100% of the underlying desktop sharp and legible. Automatically degrades cleanly on
     * Android < 12 or when cross-window blur is disabled by the system.
     */
    private fun setupNativeBlurWithFallback() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val wm = windowManager
            val listener = Consumer<Boolean> { enabled ->
                runOnUiThread { applyGlassSurfaceStyle(enabled) }
            }
            blurListener = listener
            try {
                wm.addCrossWindowBlurEnabledListener(listener)
                applyGlassSurfaceStyle(wm.isCrossWindowBlurEnabled)
            } catch (_: Throwable) {
                applyGlassSurfaceStyle(false)
            }
        } else {
            applyGlassSurfaceStyle(false)
        }
    }

    private fun applyGlassSurfaceStyle(blurEnabled: Boolean) {
        crossWindowBlurActive = blurEnabled
        // Window background MUST be a single rounded <shape> drawable so SurfaceFlinger clips the
        // local GPU blur cleanly to the capsule's 26dp corners without touching outside content.
        window.setBackgroundDrawableResource(
            if (blurEnabled) R.drawable.bg_apple_glass_blur else R.drawable.bg_apple_glass_fallback
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                window.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                val attrs = window.attributes
                attrs.blurBehindRadius = 0
                window.attributes = attrs
                window.setBackgroundBlurRadius(if (blurEnabled) 56 else 0)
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

        // Swipe downward on the compact pill bar to quickly dismiss
        var downY = 0f
        val dismissThresholdPx = 36f * resources.displayMetrics.density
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
                this,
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
            assistModelPickerPanel.visibility = if (modelPickerOpen) View.VISIBLE else View.GONE
            if (modelPickerOpen && modelFamilies.isEmpty()) {
                loadAvailableModelsAsync()
            } else if (modelPickerOpen) {
                renderModelPickerUi()
            }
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
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                startVoiceRecording()
            } else {
                recordPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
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

                runOnUiThread {
                    if (destroyed.get()) return@runOnUiThread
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
        val density = resources.displayMetrics.density
        val padH = (11f * density).toInt()
        val marginEnd = (6f * density).toInt()
        val blueColor = ContextCompat.getColor(this, R.color.apple_blue)
        val labelColor = ContextCompat.getColor(this, R.color.apple_label)
        val secondaryColor = ContextCompat.getColor(this, R.color.apple_label_secondary)
        val pillBg = ContextCompat.getColor(this, R.color.glass_pill_fill)
        val segActiveBg = ContextCompat.getColor(this, R.color.apple_segment_active)

        modelFamilies.forEachIndexed { idx, fam ->
            val selected = idx == selectedFamilyIndex
            val pill = TextView(this).apply {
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
            val seg = TextView(this).apply {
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
            assistModelPickerPanel.visibility = View.GONE
        }
    }

    private fun initTts() {
        try {
            tts = TextToSpeech(applicationContext, this)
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
        val hasSysScreen = systemScreenshotFile?.isFile == true || cachedFallbackImageBase64.isNotBlank()
        val eyeTint = when {
            !includeScreen -> ContextCompat.getColor(this, R.color.apple_label_tertiary)
            hasSysScreen -> ContextCompat.getColor(this, R.color.apple_green)
            else -> ContextCompat.getColor(this, R.color.apple_blue)
        }
        btnAssistScreenToggle.imageTintList = ColorStateList.valueOf(eyeTint)

        val ttsTint = if (ttsEnabled) {
            ContextCompat.getColor(this, R.color.apple_blue)
        } else {
            ContextCompat.getColor(this, R.color.apple_label_tertiary)
        }
        btnAssistTtsToggle.imageTintList = ColorStateList.valueOf(ttsTint)

        if (!isRecording) {
            btnAssistMic.imageTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.glass_mic_idle_icon)
            )
        } else {
            btnAssistMic.imageTintList = ColorStateList.valueOf(Color.WHITE)
        }
    }

    private fun updateCompactHint(msg: String) {
        if (destroyed.get()) return
        runOnUiThread {
            if (!destroyed.get()) {
                etAssistInput.hint = msg
            }
        }
    }

    private fun startVoiceRecording() {
        if (isRecording || destroyed.get()) return
        stopSpeaking()
        val outFile = File(cacheDir, "assist_voice_${System.currentTimeMillis()}.m4a")
        try {
            val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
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
            Toast.makeText(this, "启动录音失败：${e.message}", Toast.LENGTH_SHORT).show()
            updateCompactHint("问哈基米…")
        }
    }

    private fun cancelVoiceRecording() {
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
        btnAssistMic.setBackgroundResource(R.drawable.bg_apple_mic_idle)
        btnAssistMic.setImageResource(R.drawable.ic_mic_sf)
        renderToggleIcons()
        assistVolumeBar.visibility = View.GONE
        refreshActiveRim()
        updateCompactHint("问哈基米…")
    }

    private fun stopRecordingAndSend() {
        if (!isRecording) return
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

        btnAssistMic.setBackgroundResource(R.drawable.bg_apple_mic_idle)
        btnAssistMic.setImageResource(R.drawable.ic_mic_sf)
        renderToggleIcons()
        assistVolumeBar.visibility = View.GONE
        refreshActiveRim()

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
        dispatchAssistQuery(text, null, text)
    }

    /**
     * When the OS VoiceInteractionSession screenshot is unavailable (e.g. non-default assistant
     * launch), hides this compact floating window cleanly before triggering local ADB screencap
     * so Hakimi NEVER occludes or captures itself in the screenshot.
     */
    private fun captureCleanFallbackScreenIfNeeded(port: Int): Pair<String, String>? {
        if (cachedFallbackImageBase64.isNotBlank()) {
            return cachedFallbackImageBase64 to cachedFallbackImageMime
        }
        val hideLatch = CountDownLatch(1)
        runOnUiThread {
            if (!destroyed.get()) {
                assistGlassRoot.visibility = View.INVISIBLE
                val lp = window.attributes
                lp.alpha = 0f
                window.attributes = lp
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    try {
                        window.setBackgroundBlurRadius(0)
                    } catch (_: Throwable) {
                    }
                }
            }
            hideLatch.countDown()
        }
        hideLatch.await(300L, TimeUnit.MILLISECONDS)
        // Allow SurfaceFlinger to commit 2 frames with the capsule completely absent
        Thread.sleep(95L)

        var result: Pair<String, String>? = null
        try {
            val capRes = SshTunnelService.postLocalGatewayApi(port, "assist-capture", "{}", 5_000)
            if (capRes.optBoolean("ok", false)) {
                val b64 = capRes.optString("imageBase64", "")
                val mime = capRes.optString("imageMimeType", "image/png")
                if (b64.isNotBlank()) {
                    cachedFallbackImageBase64 = b64
                    cachedFallbackImageMime = mime
                    result = b64 to mime
                }
            }
        } catch (_: Throwable) {
        } finally {
            runOnUiThread {
                if (!destroyed.get()) {
                    assistGlassRoot.visibility = View.VISIBLE
                    val lp = window.attributes
                    lp.alpha = 1f
                    window.attributes = lp
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && crossWindowBlurActive) {
                        try {
                            window.setBackgroundBlurRadius(56)
                        } catch (_: Throwable) {
                        }
                    }
                    renderToggleIcons()
                }
            }
        }
        return result
    }

    private fun dispatchAssistQuery(text: String, audioFile: File?, displayPrompt: String) {
        if (isRequestBusy) {
            Toast.makeText(this, "正在思考中，请稍候或点停止", Toast.LENGTH_SHORT).show()
            try {
                audioFile?.delete()
            } catch (_: Throwable) {
            }
            return
        }
        isRequestBusy = true
        modelPickerOpen = false
        assistModelPickerPanel.visibility = View.GONE
        refreshActiveRim()
        lastSpokenReply = ""
        val currentGen = ++pollGeneration

        assistReplyContainer.visibility = View.VISIBLE
        tvAssistUserPrompt.text = displayPrompt
        tvAssistReply.text = "正在思考…"
        btnAssistStop.visibility = View.VISIBLE
        updateCompactHint("正在思考…")
        capReplyScrollHeight()

        val captureScreenSnapshot = includeScreen
        val screenFileSnapshot = if (captureScreenSnapshot) systemScreenshotFile else null
        val prevCascadeId = activeCascadeId
        val requestedModelSnapshot = selectedModelId

        workerExec.execute {
            try {
                // Ensure FlClash VPN is active before making cloud RPC calls via language_server
                FlClashAutoStarter.ensureStartedAndWaitReady(
                    context = applicationContext,
                    maxWaitMs = 5_000L,
                    onStarting = {
                        runOnUiThread {
                            if (!destroyed.get() && currentGen == pollGeneration) {
                                updateCompactHint("正在自动开启 FlClash 代理…")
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
                    if (screenFileSnapshot != null && screenFileSnapshot.isFile && screenFileSnapshot.length() > 512) {
                        imageB64 = Base64.encodeToString(screenFileSnapshot.readBytes(), Base64.NO_WRAP)
                        imageMime = "image/jpeg"
                    } else {
                        val cleanCap = captureCleanFallbackScreenIfNeeded(port)
                        if (cleanCap != null) {
                            imageB64 = cleanCap.first
                            imageMime = cleanCap.second
                        }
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
                    // Never capture screen inside assist-ask while our overlay is visible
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

                // If user cancelled/dismissed while assist-ask was in flight, delete the orphan immediately
                if (destroyed.get() || currentGen != pollGeneration) {
                    if (cid.isNotBlank() && !promotedToWorkspace) {
                        cleanupEphemeralCascadeAsync(port, cid)
                    }
                    return@execute
                }
                activeCascadeId = cid

                val fallbackNote = askRes.optString("fallbackNote", "")
                runOnUiThread {
                    if (destroyed.get() || currentGen != pollGeneration) return@runOnUiThread
                    renderToggleIcons()
                    if (fallbackNote.isNotBlank()) {
                        Toast.makeText(this, fallbackNote, Toast.LENGTH_SHORT).show()
                    }
                }

                pollLoop(port, cid, initialStepCount, currentGen)
            } catch (e: Throwable) {
                try {
                    audioFile?.delete()
                } catch (_: Throwable) {
                }
                runOnUiThread {
                    if (destroyed.get() || currentGen != pollGeneration) return@runOnUiThread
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
                runOnUiThread {
                    if (destroyed.get() || generation != pollGeneration) return@runOnUiThread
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

            runOnUiThread {
                if (destroyed.get() || generation != pollGeneration) return@runOnUiThread
                if (activityText.isNotBlank()) updateCompactHint(activityText)
                if (lastReply.isNotBlank()) {
                    tvAssistReply.text = lastReply
                    assistReplyScroll.post { assistReplyScroll.fullScroll(View.FOCUS_DOWN) }
                } else if (activityText.isNotBlank()) {
                    tvAssistReply.text = activityText
                }
            }

            val finished = !running && (lastReply.isNotBlank() || waitingForUser || sawRunning || elapsed >= 4_000L)
            if (finished) {
                runOnUiThread {
                    if (destroyed.get() || generation != pollGeneration) return@runOnUiThread
                    isRequestBusy = false
                    refreshActiveRim()
                    btnAssistStop.visibility = View.GONE
                    updateCompactHint("继续追问…")
                    if (lastReply.isNotBlank()) {
                        tvAssistReply.text = lastReply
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

    private fun cancelActiveTurn() {
        val cid = activeCascadeId
        val port = activePort
        pollGeneration++
        isRequestBusy = false
        refreshActiveRim()
        btnAssistStop.visibility = View.GONE
        stopSpeaking()
        updateCompactHint("已停止，可继续提问…")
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
            SshTunnelService.startTunnel(applicationContext)
            for (i in 1..25) {
                Thread.sleep(600L)
                if (probeLocalGatewayAlive(port)) return port
            }
            throw IllegalStateException("平板本机引擎未能及时响应，请先打开「哈基米」")
        }
        if (cfg.isReadyForAutoConnect()) {
            updateCompactHint("正在连接远程主机…")
            SshTunnelService.startTunnel(applicationContext)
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
        val maxH = (resources.displayMetrics.heightPixels * 0.28f).toInt().coerceAtLeast(180)
        assistReplyScroll.post {
            if (assistReplyScroll.height > maxH) {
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
                SshTunnelService.startTunnel(applicationContext)
            }
            val intent = Intent(this, WebWorkspaceActivity::class.java).apply {
                putExtra(WebWorkspaceActivity.EXTRA_PORT, targetPort)
                if (cid.isNotBlank()) {
                    putExtra(WebWorkspaceActivity.EXTRA_CASCADE_ID, cid)
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
        } else {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
        }
        finish()
    }

    /**
     * Immediately cancels recording / in-flight generation / TTS, schedules ephemeral cascade
     * deletion so assistant questions never pollute the main Hakimi sidebar, and closes the pill.
     */
    private fun cancelAndDismiss() {
        pollGeneration++
        isRequestBusy = false
        stopSpeaking()
        if (isRecording) cancelVoiceRecording()
        if (!promotedToWorkspace) {
            cleanupEphemeralCascadeAsync(activePort, activeCascadeId)
        }
        finish()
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

    override fun onDestroy() {
        destroyed.set(true)
        pollGeneration++
        if (activeRef?.get() === this) activeRef = null
        mainHandler.removeCallbacks(amplitudeTick)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            blurListener?.let { l ->
                try {
                    windowManager.removeCrossWindowBlurEnabledListener(l)
                } catch (_: Throwable) {
                }
            }
        }
        blurListener = null
        cancelVoiceRecording()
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
        WakeWordManager.resumeAfterAssist(applicationContext)
        super.onDestroy()
    }
}
