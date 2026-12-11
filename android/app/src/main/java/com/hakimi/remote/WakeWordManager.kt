package com.hakimi.remote

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 100% offline, zero-network, zero-API-key on-device wake word engine for "嘿 Gemini / Hey Gemini",
 * powered by Sherpa-ONNX bilingual zh-en-3M quantized Zipformer transducer KWS.
 *
 * Host strategy (Android 15+/17 compliant):
 * - Primary: Runs inside the system-bound [HakimiVoiceInteractionService] when Hakimi Assist is set
 *   as the Default Digital Assistant, so reboot + unlock automatically restores wake-word listening
 *   with zero extra notification and without hitting Android 15's BOOT_COMPLETED microphone FGS ban.
 * - Fallback: Starts [WakeWordService] (microphone FGS) when Default Digital Assistant is not set.
 * - Audio handoff: Synchronously stops & releases [AudioRecord] BEFORE [AssistActivity] opens
 *   [MediaRecorder] so there is zero microphone contention, then auto-resumes when Assist closes.
 */
object WakeWordManager {

    private const val TAG = "HakimiWakeWord"
    private const val SAMPLE_RATE = 16_000
    private const val READ_CHUNK_SAMPLES = 1_600 // 100ms chunks
    private const val TRIGGER_COOLDOWN_MS = 2_600L

    private const val MODEL_ENCODER = "kws/encoder-epoch-13-avg-2-chunk-16-left-64.int8.onnx"
    private const val MODEL_DECODER = "kws/decoder-epoch-13-avg-2-chunk-16-left-64.onnx"
    private const val MODEL_JOINER = "kws/joiner-epoch-13-avg-2-chunk-16-left-64.int8.onnx"
    private const val MODEL_TOKENS = "kws/tokens.txt"
    private const val MODEL_KEYWORDS = "kws/keywords.txt"

    private val lock = Any()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val assistPaused = AtomicBoolean(false)
    private val lastTriggerAtMs = AtomicLong(0L)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var spotter: KeywordSpotter? = null

    @Volatile
    private var audioThread: Thread? = null

    @Volatile
    private var audioRecord: AudioRecord? = null

    @Volatile
    private var loopShouldRun: Boolean = false

    @Volatile
    private var screenReceiverRegistered: Boolean = false

    @Volatile
    private var lastErrorMessage: String = ""

    private var resumeRunnable: Runnable? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    val cfg = try {
                        ConfigStore(context.applicationContext).load()
                    } catch (_: Throwable) {
                        return
                    }
                    if (cfg.assistWakeWordScreenOnly) {
                        stopAudioLoopOnly()
                    }
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    syncState(context.applicationContext, allowFgsStart = false)
                }
            }
        }
    }

    val isActivelyListening: Boolean
        get() = loopShouldRun && audioThread?.isAlive == true

    val lastError: String
        get() = lastErrorMessage

    fun hasRecordAudioPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun isScreenInteractive(context: Context): Boolean {
        return try {
            val pm = context.getSystemService(PowerManager::class.java)
            pm?.isInteractive ?: true
        } catch (_: Throwable) {
            true
        }
    }

    internal fun shouldRunAudioLoop(
        wakeWordEnabled: Boolean,
        hasMicPermission: Boolean,
        pausedForAssist: Boolean,
        screenOnlyMode: Boolean,
        screenInteractive: Boolean
    ): Boolean {
        if (!wakeWordEnabled || !hasMicPermission || pausedForAssist) return false
        if (screenOnlyMode && !screenInteractive) return false
        return true
    }

    /**
     * Reconciles the offline wake-word engine, screen state receiver, and fallback [WakeWordService]
     * against current [ConfigStore] preferences and permissions.
     */
    fun syncState(context: Context, allowFgsStart: Boolean = true) {
        val ctx = context.applicationContext
        appContext = ctx
        val cfg = try {
            ConfigStore(ctx).load()
        } catch (_: Throwable) {
            return
        }

        if (!cfg.assistWakeWordEnabled || !hasRecordAudioPermission(ctx)) {
            stopAll(ctx, releaseSpotter = true)
            return
        }

        registerScreenReceiverIfNeeded(ctx)

        val hostedByAssistant = HakimiVoiceInteractionService.isBound()
        if (hostedByAssistant) {
            // System-bound VoiceInteractionService already hosts our process with assistant privileges;
            // stop redundant FGS notification if no assist mic lease is active.
            if (WakeWordService.isRunning && !WakeWordService.assistMicLeaseActive) {
                WakeWordService.stop(ctx)
            }
        } else if (allowFgsStart && !WakeWordService.isForegroundActive) {
            WakeWordService.startSafely(ctx)
        }

        val hasMicHost = hostedByAssistant || WakeWordService.isForegroundActive
        val wantsAudio = shouldRunAudioLoop(
            wakeWordEnabled = cfg.assistWakeWordEnabled,
            hasMicPermission = hasRecordAudioPermission(ctx),
            pausedForAssist = assistPaused.get(),
            screenOnlyMode = cfg.assistWakeWordScreenOnly,
            screenInteractive = isScreenInteractive(ctx)
        )
        if (wantsAudio && hasMicHost) {
            ensureAudioLoopRunning(ctx)
        } else if (wantsAudio && !hasMicHost && allowFgsStart) {
            // Wait briefly for WakeWordService.onCreate() -> startForeground(MICROPHONE) to complete
            // instead of opening AudioRecord while AudioPolicyService would silence it.
            mainHandler.postDelayed({
                if (HakimiVoiceInteractionService.isBound() || WakeWordService.isForegroundActive) {
                    syncState(ctx, allowFgsStart = false)
                }
            }, 250L)
        } else {
            stopAudioLoopOnly()
        }
    }

    /**
     * Synchronously stops and releases [AudioRecord] so [AssistActivity] can immediately open
     * [MediaRecorder] with zero microphone conflict.
     */
    fun pauseForAssist() {
        resumeRunnable?.let { mainHandler.removeCallbacks(it) }
        resumeRunnable = null
        assistPaused.set(true)
        stopAudioLoopOnly()
    }

    /**
     * Resumes offline wake-word listening shortly after [AssistActivity] finishes releasing
     * its recorder / TTS audio session.
     */
    fun resumeAfterAssist(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        assistPaused.set(false)
        resumeRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            resumeRunnable = null
            syncState(ctx, allowFgsStart = false)
        }
        resumeRunnable = r
        mainHandler.postDelayed(r, 320L)
    }

    fun stopAll(context: Context, releaseSpotter: Boolean = true) {
        resumeRunnable?.let { mainHandler.removeCallbacks(it) }
        resumeRunnable = null
        stopAudioLoopOnly()
        unregisterScreenReceiver(context.applicationContext)
        if (WakeWordService.isRunning && !WakeWordService.assistMicLeaseActive) {
            WakeWordService.stop(context.applicationContext)
        }
        if (releaseSpotter) {
            synchronized(lock) {
                try {
                    spotter?.release()
                } catch (_: Throwable) {
                }
                spotter = null
            }
        }
    }

    private fun registerScreenReceiverIfNeeded(ctx: Context) {
        synchronized(lock) {
            if (screenReceiverRegistered) return
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    ctx.registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    ctx.registerReceiver(screenReceiver, filter)
                }
                screenReceiverRegistered = true
            } catch (_: Throwable) {
            }
        }
    }

    private fun unregisterScreenReceiver(ctx: Context) {
        synchronized(lock) {
            if (!screenReceiverRegistered) return
            try {
                ctx.unregisterReceiver(screenReceiver)
            } catch (_: Throwable) {
            }
            screenReceiverRegistered = false
        }
    }

    private fun ensureAudioLoopRunning(ctx: Context) {
        synchronized(lock) {
            if (loopShouldRun && audioThread?.isAlive == true) return
            loopShouldRun = true
            lastErrorMessage = ""
            val t = Thread({ runAudioLoop(ctx) }, "HakimiWakeWordLoop").apply {
                priority = Thread.NORM_PRIORITY
                isDaemon = true
            }
            audioThread = t
            t.start()
        }
    }

    private fun stopAudioLoopOnly() {
        val threadToJoin: Thread?
        synchronized(lock) {
            loopShouldRun = false
            val rec = audioRecord
            audioRecord = null
            if (rec != null) {
                try {
                    rec.stop()
                } catch (_: Throwable) {
                }
                try {
                    rec.release()
                } catch (_: Throwable) {
                }
            }
            threadToJoin = audioThread
            audioThread = null
        }
        if (threadToJoin != null && threadToJoin !== Thread.currentThread()) {
            try {
                threadToJoin.interrupt()
                threadToJoin.join(450L)
            } catch (_: Throwable) {
            }
        }
    }

    private fun getOrCreateSpotter(ctx: Context): KeywordSpotter? {
        synchronized(lock) {
            spotter?.let { return it }
            return try {
                val transducer = OnlineTransducerModelConfig(
                    encoder = MODEL_ENCODER,
                    decoder = MODEL_DECODER,
                    joiner = MODEL_JOINER
                )
                val modelCfg = OnlineModelConfig(
                    transducer = transducer,
                    tokens = MODEL_TOKENS,
                    numThreads = 2,
                    debug = false,
                    provider = "cpu"
                )
                val kwsCfg = KeywordSpotterConfig(
                    featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                    modelConfig = modelCfg,
                    maxActivePaths = 4,
                    keywordsFile = MODEL_KEYWORDS,
                    keywordsScore = 1.6f,
                    keywordsThreshold = 0.25f,
                    numTrailingBlanks = 1
                )
                val created = KeywordSpotter(assetManager = ctx.assets, config = kwsCfg)
                spotter = created
                created
            } catch (e: Throwable) {
                lastErrorMessage = "离线唤醒模型初始化失败：${e.message ?: e.javaClass.simpleName}"
                Log.e(TAG, lastErrorMessage, e)
                null
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(READ_CHUNK_SAMPLES * 2)
        val bufBytes = (minBuf * 2).coerceAtLeast(READ_CHUNK_SAMPLES * 4)

        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (src in sources) {
            try {
                val rec = AudioRecord(
                    src,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufBytes
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    return rec
                }
                rec.release()
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun runAudioLoop(ctx: Context) {
        val kws = getOrCreateSpotter(ctx)
        if (kws == null) {
            loopShouldRun = false
            return
        }

        val rec = createAudioRecord()
        if (rec == null) {
            lastErrorMessage = "无法打开麦克风（可能正被其他应用占用）"
            Log.w(TAG, lastErrorMessage)
            loopShouldRun = false
            return
        }

        synchronized(lock) {
            if (!loopShouldRun) {
                try {
                    rec.release()
                } catch (_: Throwable) {
                }
                return
            }
            audioRecord = rec
        }

        val stream = try {
            kws.createStream("")
        } catch (e: Throwable) {
            lastErrorMessage = "创建唤醒流失败：${e.message ?: e.javaClass.simpleName}"
            stopAudioLoopOnly()
            return
        }

        val pcmBuf = ShortArray(READ_CHUNK_SAMPLES)
        val floatBuf = FloatArray(READ_CHUNK_SAMPLES)

        try {
            rec.startRecording()
            Log.i(TAG, "Offline Hey Gemini wake-word listener active (16kHz)")
            while (loopShouldRun && !Thread.currentThread().isInterrupted) {
                val readCount = try {
                    rec.read(pcmBuf, 0, pcmBuf.size)
                } catch (_: Throwable) {
                    break
                }
                if (readCount <= 0) {
                    if (readCount == AudioRecord.ERROR_INVALID_OPERATION ||
                        readCount == AudioRecord.ERROR_BAD_VALUE ||
                        readCount == AudioRecord.ERROR_DEAD_OBJECT
                    ) {
                        break
                    }
                    continue
                }
                for (i in 0 until readCount) {
                    floatBuf[i] = pcmBuf[i] / 32768.0f
                }
                val samples = if (readCount == floatBuf.size) floatBuf else floatBuf.copyOf(readCount)
                stream.acceptWaveform(samples, SAMPLE_RATE)

                while (loopShouldRun && kws.isReady(stream)) {
                    kws.decode(stream)
                    val res = kws.getResult(stream)
                    val kw = res.keyword
                    if (kw.isNotEmpty()) {
                        kws.reset(stream)
                        val now = System.currentTimeMillis()
                        val prev = lastTriggerAtMs.get()
                        if (now - prev >= TRIGGER_COOLDOWN_MS && lastTriggerAtMs.compareAndSet(prev, now)) {
                            Log.i(TAG, "Wake word spotted: $kw")
                            // Immediately exit audio loop & release mic BEFORE launching AssistActivity
                            loopShouldRun = false
                            assistPaused.set(true)
                            mainHandler.post { onWakeWordTriggered(ctx) }
                            break
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            if (loopShouldRun) {
                Log.w(TAG, "Wake-word audio loop exited: ${e.message}")
            }
        } finally {
            try {
                stream.release()
            } catch (_: Throwable) {
            }
            synchronized(lock) {
                if (audioRecord === rec) {
                    audioRecord = null
                }
            }
            try {
                rec.stop()
            } catch (_: Throwable) {
            }
            try {
                rec.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun onWakeWordTriggered(ctx: Context) {
        triggerCrispHaptic(ctx)
        // 1. Prefer Android's native VoiceInteractionSession (zero-ADB clean screenshot) if bound
        if (HakimiVoiceInteractionService.tryTriggerSystemAssistSession(fromWakeWord = true)) {
            FlClashAutoStarter.ensureStartedAsync(ctx)
            return
        }
        // 2. Otherwise summon via zero-zoom TYPE_APPLICATION_OVERLAY Dialog (pre-captures clean screen)
        AssistOverlayManager.summon(ctx, fromWakeWord = true)
    }

    private fun triggerCrispHaptic(ctx: Context) {
        try {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ctx.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                ctx.getSystemService(Vibrator::class.java)
            } ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                vib.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(25L)
            }
        } catch (_: Throwable) {
        }
    }
}
