package com.hakimi.remote

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * In-app Apple-style "Set Up 嘿 Gemini" 3-step on-device voice calibration wizard for all
 * open-source users.
 *
 * Uses the exact same bundled `zh-en-3M chunk-8` ONNX model via Sherpa-ONNX `OnlineRecognizer`
 * (0 extra APK bytes, 100% offline) to decode the user's real pronunciation of "嘿 Gemini" into
 * exact phoneme tokens, validates them against false-positive guardrails, saves them into
 * [ConfigStore], and hot-reloads [WakeWordManager] immediately.
 */
object WakeWordCalibrator {

    private const val TARGET_SAMPLES = 3
    private const val MAX_SAMPLES = 5
    private const val SAMPLE_RATE = WakeWordManager.SAMPLE_RATE
    private const val CHUNK_SAMPLES = 1_600 // 100ms

    private val PROMPTS = arrayOf(
        "第 1 遍 · 正常距离自然喊一声「嘿 Gemini」",
        "第 2 遍 · 稍微放松再自然喊一遍「嘿 Gemini」",
        "第 3 遍 · 稍微隔远一点（1米左右）喊「嘿 Gemini」",
        "补充第 4 遍 · 换个语速再喊一声「嘿 Gemini」",
        "补充第 5 遍 · 远距离再喊一声「嘿 Gemini」"
    )

    fun showCalibrationDialog(activityContext: Context, onChanged: () -> Unit) {
        val appCtx = activityContext.applicationContext
        if (!WakeWordManager.hasRecordAudioPermission(appCtx)) {
            Toast.makeText(activityContext, "请先开启麦克风权限后再校准", Toast.LENGTH_SHORT).show()
            return
        }

        WakeWordManager.pauseForCalibration()

        val store = ConfigStore(appCtx)
        val existingSaved = store.load().assistCustomWakePhonemes.toMutableList()
        val sessionCaptured = mutableListOf<String>()
        var successfulTakes = 0
        var reloadedOnCommit = false
        val mainHandler = Handler(Looper.getMainLooper())
        val exec = Executors.newSingleThreadExecutor()
        val cancelled = AtomicBoolean(false)
        val recordingNow = AtomicBoolean(false)

        val density = activityContext.resources.displayMetrics.density
        val padH = (22f * density).toInt()
        val padV = (18f * density).toInt()
        val labelColor = ContextCompat.getColor(activityContext, R.color.apple_label)
        val secColor = ContextCompat.getColor(activityContext, R.color.apple_label_secondary)
        val blueColor = ContextCompat.getColor(activityContext, R.color.apple_blue)
        val greenColor = ContextCompat.getColor(activityContext, R.color.apple_green)
        val dotOffColor = ContextCompat.getColor(activityContext, R.color.apple_separator)

        val root = LinearLayout(activityContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, (12f * density).toInt())
        }

        // Progress dots row
        val dotsRow = LinearLayout(activityContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, (14f * density).toInt())
        }
        val dotViews = Array(TARGET_SAMPLES) {
            View(activityContext).apply {
                val sz = (11f * density).toInt()
                layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                    marginStart = (6f * density).toInt()
                    marginEnd = (6f * density).toInt()
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(dotOffColor)
                }
            }
        }
        dotViews.forEach { dotsRow.addView(it) }
        root.addView(dotsRow)

        val tvStep = TextView(activityContext).apply {
            text = PROMPTS[0]
            textSize = 15.5f
            setTextColor(labelColor)
            gravity = Gravity.CENTER
        }
        root.addView(tvStep)

        val tvHint = TextView(activityContext).apply {
            text = if (existingSaved.isNotEmpty()) {
                "当前已有 ${existingSaved.size} 条个人发音特征；重新校准将更新并实时生效"
            } else {
                "纯本地端侧解码，不会上传任何音频"
            }
            textSize = 12.5f
            setTextColor(secColor)
            gravity = Gravity.CENTER
            setPadding(0, (6f * density).toInt(), 0, (14f * density).toInt())
        }
        root.addView(tvHint)

        val levelBar = ProgressBar(activityContext, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (5f * density).toInt()
            ).apply {
                bottomMargin = (16f * density).toInt()
            }
        }
        root.addView(levelBar)

        val btnRecord = MaterialButton(activityContext).apply {
            text = "开始录制第 1 遍"
            textSize = 15f
            cornerRadius = (12f * density).toInt()
            setBackgroundColor(blueColor)
            setTextColor(Color.WHITE)
        }
        root.addView(btnRecord)

        fun refreshDotsAndLabels() {
            val count = successfulTakes
            for (i in 0 until TARGET_SAMPLES) {
                val gd = dotViews[i].background as? GradientDrawable
                gd?.setColor(if (i < count) greenColor else dotOffColor)
            }
            when {
                count < TARGET_SAMPLES -> {
                    tvStep.text = PROMPTS[count.coerceAtMost(PROMPTS.lastIndex)]
                    btnRecord.text = "开始录制第 ${count + 1} 遍"
                    btnRecord.isEnabled = !recordingNow.get()
                }
                count < MAX_SAMPLES -> {
                    tvStep.text = "已完成基础校准（$count 遍）✓"
                    btnRecord.text = "再补录 1 遍（可选，最多 $MAX_SAMPLES 遍）"
                    btnRecord.isEnabled = !recordingNow.get()
                }
                else -> {
                    tvStep.text = "已完成全部 $MAX_SAMPLES 遍校准 ✓"
                    btnRecord.text = "已达上限，点「保存生效」即可"
                    btnRecord.isEnabled = false
                }
            }
        }

        val dialog = AlertDialog.Builder(activityContext)
            .setTitle("「嘿 Gemini」声纹口音校准")
            .setView(root)
            .setPositiveButton("保存生效", null)
            .setNeutralButton("清除校准") { _, _ ->
                reloadedOnCommit = true
                store.saveAssistPrefs(customWakePhonemes = emptyList())
                WakeWordManager.reloadModelAndResume(appCtx)
                Toast.makeText(appCtx, "已清除个人校准，恢复通用唤醒词库", Toast.LENGTH_SHORT).show()
                onChanged()
            }
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnShowListener {
            val saveBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            saveBtn.setOnClickListener {
                if (recordingNow.get()) return@setOnClickListener
                if (sessionCaptured.isEmpty()) {
                    Toast.makeText(activityContext, "请先录制至少 1 遍「嘿 Gemini」", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val finalLines = if (successfulTakes >= TARGET_SAMPLES) {
                    sessionCaptured.distinct().takeLast(MAX_SAMPLES)
                } else {
                    (existingSaved + sessionCaptured).distinct().takeLast(MAX_SAMPLES)
                }
                reloadedOnCommit = true
                store.saveAssistPrefs(customWakePhonemes = finalLines)
                WakeWordManager.reloadModelAndResume(appCtx)
                Toast.makeText(
                    appCtx,
                    "校准完成（已保存 ${finalLines.size} 条个人发音特征，已立即生效）",
                    Toast.LENGTH_LONG
                ).show()
                onChanged()
                dialog.dismiss()
            }
        }

        dialog.setOnDismissListener {
            cancelled.set(true)
            recordingNow.set(false)
            exec.shutdownNow()
            if (!reloadedOnCommit) {
                WakeWordManager.resumeAfterCalibration(appCtx)
            }
        }

        btnRecord.setOnClickListener {
            if (recordingNow.get() || successfulTakes >= MAX_SAMPLES) return@setOnClickListener
            recordingNow.set(true)
            btnRecord.isEnabled = false
            btnRecord.text = "请喊「嘿 Gemini」…"
            tvHint.text = "正在聆听，说完自动识别…"
            levelBar.progress = 6

            exec.execute {
                val res = recordAndDecodeSingleUtterance(
                    appCtx = appCtx,
                    cancelled = cancelled,
                    onLevel = { pct ->
                        mainHandler.post {
                            if (!cancelled.get()) levelBar.progress = pct
                        }
                    }
                )
                mainHandler.post {
                    recordingNow.set(false)
                    levelBar.progress = 0
                    if (cancelled.get() || !dialog.isShowing) return@post
                    when (res) {
                        is CalibrationResult.Success -> {
                            successfulTakes++
                            val isNewVariant = !sessionCaptured.contains(res.keywordLine)
                            if (isNewVariant) {
                                sessionCaptured.add(res.keywordLine)
                            }
                            tvHint.text = if (isNewVariant) {
                                "第 $successfulTakes 遍识别成功 ✓（已提取 ${res.tokenCount} 音素）"
                            } else {
                                "第 $successfulTakes 遍识别成功 ✓（发音稳定一致）"
                            }
                            refreshDotsAndLabels()
                        }
                        is CalibrationResult.Failure -> {
                            tvHint.text = res.reason
                            refreshDotsAndLabels()
                        }
                    }
                }
            }
        }

        dialog.show()
    }

    private sealed class CalibrationResult {
        data class Success(val keywordLine: String, val tokenCount: Int) : CalibrationResult()
        data class Failure(val reason: String) : CalibrationResult()
    }

    @SuppressLint("MissingPermission")
    private fun recordAndDecodeSingleUtterance(
        appCtx: Context,
        cancelled: AtomicBoolean,
        onLevel: (Int) -> Unit
    ): CalibrationResult {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_SAMPLES * 2)
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                (minBuf * 2).coerceAtLeast(CHUNK_SAMPLES * 4)
            )
        } catch (e: Throwable) {
            return CalibrationResult.Failure("无法打开麦克风：${e.message}")
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return CalibrationResult.Failure("麦克风初始化失败，请稍后重试")
        }

        val collected = ArrayList<Float>(SAMPLE_RATE * 4)
        val pcmBuf = ShortArray(CHUNK_SAMPLES)
        val floatBuf = FloatArray(CHUNK_SAMPLES)
        val dsp = WakeWordAudioProcessor.FrameGainAndVad()
        var speechStarted = false
        var silenceChunksAfterSpeech = 0
        var totalChunks = 0

        try {
            rec.startRecording()
            while (!cancelled.get() && totalChunks < 42) { // max 4.2s
                val n = rec.read(pcmBuf, 0, pcmBuf.size)
                if (n <= 0) break
                totalChunks++
                val frame = dsp.processInPlace(pcmBuf, n, floatBuf)
                val levelPct = min(100, (frame.rawRms * 520f).toInt().coerceAtLeast(4))
                onLevel(levelPct)

                if (frame.isSpeech) {
                    speechStarted = true
                    silenceChunksAfterSpeech = 0
                } else if (speechStarted) {
                    silenceChunksAfterSpeech++
                }
                for (i in 0 until n) collected.add(floatBuf[i])
                if (speechStarted && silenceChunksAfterSpeech >= 7 && totalChunks >= 10) {
                    break
                }
            }
        } catch (e: Throwable) {
            return CalibrationResult.Failure("录音中断：${e.message}")
        } finally {
            try { rec.stop() } catch (_: Throwable) {}
            try { rec.release() } catch (_: Throwable) {}
        }

        if (cancelled.get()) return CalibrationResult.Failure("已取消")
        if (!speechStarted || collected.size < SAMPLE_RATE / 3) {
            return CalibrationResult.Failure("声音太小或未检测到说话，请再自然喊一遍「嘿 Gemini」")
        }

        // Decode with the EXACT same bundled chunk-8 zh-en model via OnlineRecognizer
        var recognizer: OnlineRecognizer? = null
        try {
            val paths = WakeWordManager.ensureLocalModelFiles(appCtx)
            val transducer = OnlineTransducerModelConfig(
                encoder = paths.encoder,
                decoder = paths.decoder,
                joiner = paths.joiner
            )
            val modelCfg = OnlineModelConfig(
                transducer = transducer,
                tokens = paths.tokens,
                numThreads = 2,
                debug = false,
                provider = "cpu"
            )
            val recCfg = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                modelConfig = modelCfg,
                decodingMethod = "greedy_search"
            )
            recognizer = OnlineRecognizer(assetManager = null, config = recCfg)
            val stream = recognizer.createStream("")
            try {
                val samples = FloatArray(collected.size) { collected[it] }
                stream.acceptWaveform(samples, SAMPLE_RATE)
                // Add 0.6s trailing silence so the transducer flushes the final phoneme cleanly
                stream.acceptWaveform(FloatArray(SAMPLE_RATE * 6 / 10), SAMPLE_RATE)
                stream.inputFinished()
                while (recognizer.isReady(stream)) {
                    recognizer.decode(stream)
                }
                val result = recognizer.getResult(stream)
                val formatted = WakeWordAudioProcessor.validateAndFormatCalibratedTokens(result.tokens)
                    ?: return CalibrationResult.Failure("未识别出清晰的「嘿 Gemini」，请放慢一点再试一遍")
                val tokCount = formatted.substringBefore(" @").split(" ").size
                return CalibrationResult.Success(formatted, tokCount)
            } finally {
                stream.release()
            }
        } catch (e: Throwable) {
            return CalibrationResult.Failure("端侧音素解码失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            try { recognizer?.release() } catch (_: Throwable) {}
        }
    }
}
