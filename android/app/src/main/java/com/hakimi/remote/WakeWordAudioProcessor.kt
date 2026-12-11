package com.hakimi.remote

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Pure Kotlin DSP, VAD stream-reset tracker, sensitivity presets, and on-device voice calibration
 * validator for offline "嘿 Gemini" keyword spotting. Kept Android-free so every branch is
 * directly unit-testable on the JVM.
 */
object WakeWordAudioProcessor {

    const val SENSITIVITY_LOW = 0
    const val SENSITIVITY_STANDARD = 1
    const val SENSITIVITY_HIGH = 2

    data class SensitivityPreset(
        val level: Int,
        val label: String,
        val keywordsScore: Float,
        val keywordsThreshold: Float,
        val maxActivePaths: Int
    )

    fun presetForLevel(level: Int): SensitivityPreset {
        return when (level) {
            SENSITIVITY_LOW -> SensitivityPreset(
                level = SENSITIVITY_LOW,
                label = "低（防误触）",
                keywordsScore = 1.6f,
                keywordsThreshold = 0.24f,
                maxActivePaths = 6
            )
            SENSITIVITY_HIGH -> SensitivityPreset(
                level = SENSITIVITY_HIGH,
                label = "高（远场）",
                keywordsScore = 2.4f,
                keywordsThreshold = 0.15f,
                maxActivePaths = 8
            )
            else -> SensitivityPreset(
                level = SENSITIVITY_STANDARD,
                label = "标准（推荐）",
                keywordsScore = 2.1f,
                keywordsThreshold = 0.18f,
                maxActivePaths = 8
            )
        }
    }

    /**
     * Lightweight frame processor combining adaptive noise-floor tracking, far-field software AGC,
     * and soft-clip peak limiting so quiet distant voices (1–2m) are cleanly lifted without
     * amplifying steady room hiss or clipping close-range speech.
     */
    class FrameGainAndVad(
        private val targetRms: Float = 0.16f,
        private val maxGain: Float = 4.5f,
        private val minSpeechRms: Float = 0.015f
    ) {
        var noiseFloorRms: Float = 0.008f
            private set
        var smoothedGain: Float = 1.0f
            private set

        data class FrameResult(
            val rawRms: Float,
            val isSpeech: Boolean,
            val appliedGain: Float
        )

        fun processInPlace(pcm: ShortArray, count: Int, outFloat: FloatArray): FrameResult {
            if (count <= 0) return FrameResult(0f, false, 1f)
            var sumSq = 0.0
            for (i in 0 until count) {
                val s = pcm[i] / 32768.0f
                outFloat[i] = s
                sumSq += (s * s).toDouble()
            }
            val rms = sqrt(sumSq / count).toFloat()
            val speechThresh = max(minSpeechRms, noiseFloorRms * 2.5f)
            val isSpeech = rms >= speechThresh

            if (!isSpeech) {
                // Track ambient noise floor slowly during silence
                noiseFloorRms = (noiseFloorRms * 0.94f + rms * 0.06f).coerceIn(0.0035f, 0.035f)
            }

            // Only boost frames clearly above ambient noise floor so steady hiss isn't amplified
            val desiredGain = if (rms >= max(0.008f, noiseFloorRms * 1.45f) && rms < targetRms) {
                (targetRms / rms).coerceIn(1.0f, maxGain)
            } else {
                1.0f
            }
            smoothedGain = (smoothedGain * 0.65f + desiredGain * 0.35f).coerceIn(1.0f, maxGain)

            if (smoothedGain > 1.02f) {
                for (i in 0 until count) {
                    val boosted = outFloat[i] * smoothedGain
                    outFloat[i] = softClip(boosted)
                }
            }
            return FrameResult(rawRms = rms, isSpeech = isSpeech, appliedGain = smoothedGain)
        }

        private fun softClip(x: Float): Float {
            val ax = abs(x)
            if (ax <= 0.85f) return x
            // Smooth asymptotic knee approaching +-0.98 without harsh digital clipping
            val excess = ax - 0.85f
            val compressed = 0.85f + (0.13f * excess) / (0.13f + excess)
            return if (x >= 0f) compressed else -compressed
        }
    }

    /**
     * Prevents long-running streaming transducer drift ("gradual deafness") by signalling
     * `kws.reset(stream)` cleanly during silence gaps:
     * 1. After speech activity finishes and silence persists for >= [postSpeechSilenceMs] (~1.1s).
     * 2. After [maxQuietStreamAgeMs] (~10s) of continuous decoding when currently in silence.
     *
     * Never signals a reset while the user is actively speaking.
     */
    class StreamResetTracker(
        private val postSpeechSilenceMs: Long = 1_100L,
        private val maxQuietStreamAgeMs: Long = 10_000L
    ) {
        private var streamStartMs: Long = 0L
        private var lastSpeechMs: Long = 0L
        private var hadSpeechSinceReset: Boolean = false

        fun resetClock(nowMs: Long) {
            streamStartMs = nowMs
            lastSpeechMs = 0L
            hadSpeechSinceReset = false
        }

        fun onFrame(nowMs: Long, isSpeech: Boolean): Boolean {
            if (streamStartMs == 0L) {
                streamStartMs = nowMs
            }
            if (isSpeech) {
                hadSpeechSinceReset = true
                lastSpeechMs = nowMs
                return false
            }
            if (hadSpeechSinceReset && lastSpeechMs > 0L && (nowMs - lastSpeechMs) >= postSpeechSilenceMs) {
                resetClock(nowMs)
                return true
            }
            if (!hadSpeechSinceReset && (nowMs - streamStartMs) >= maxQuietStreamAgeMs) {
                resetClock(nowMs)
                return true
            }
            return false
        }
    }

    private val ANCHOR_PHONEMES = setOf(
        "HH", "EY1", "EY0", "EY2", "JH", "EH1", "EH0", "M", "N", "AY1", "AY2", "IY0", "IY1",
        "h", "ei", "ēi", "éi", "ěi", "èi", "j", "zh", "m", "n", "ié", "iě", "iā", "ǐ", "ài", "ǎi"
    )

    /**
     * Validates and formats a raw phoneme sequence decoded by on-device `OnlineRecognizer` during
     * user voice calibration into a safe `keywords.txt` line (`<tokens> @嘿Gemini`), rejecting
     * empty/too-short noise or full unrelated sentences so calibration never causes false triggers.
     */
    fun validateAndFormatCalibratedTokens(rawTokens: Array<String>): String? {
        val clean = rawTokens
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("<") && !it.endsWith(">") }
        if (clean.size !in 4..14) return null
        val anchorHits = clean.count { it in ANCHOR_PHONEMES }
        if (anchorHits < 3) return null
        if (clean.distinct().size < 3) return null
        return "${clean.joinToString(" ")} @嘿Gemini"
    }

    /**
     * Merges built-in default `keywords.txt` lines with user-calibrated phoneme lines, removing
     * blanks and exact duplicates while keeping order deterministic.
     */
    fun mergeKeywordsContent(defaultKeywordsText: String, customKeywordLines: List<String>): String {
        val seen = LinkedHashSet<String>()
        defaultKeywordsText.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .forEach { seen.add(it) }
        customKeywordLines
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains("@") }
            .forEach { seen.add(it) }
        return seen.joinToString("\n", postfix = "\n")
    }
}
