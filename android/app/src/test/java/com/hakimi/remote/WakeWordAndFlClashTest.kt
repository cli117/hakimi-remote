package com.hakimi.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin

class WakeWordAndFlClashTest {

    @Test
    fun flClashAutoStartTriggersOnlyWhenEnabledInstalledAndVpnDownOutsideCooldown() {
        assertTrue(
            FlClashAutoStarter.shouldTriggerAutoStart(
                enabled = true,
                vpnActive = false,
                flClashInstalled = true,
                nowMs = 10_000L,
                lastAttemptMs = 0L
            )
        )
        // Disabled -> never trigger
        assertFalse(
            FlClashAutoStarter.shouldTriggerAutoStart(
                enabled = false,
                vpnActive = false,
                flClashInstalled = true,
                nowMs = 10_000L,
                lastAttemptMs = 0L
            )
        )
        // VPN already active -> skip
        assertFalse(
            FlClashAutoStarter.shouldTriggerAutoStart(
                enabled = true,
                vpnActive = true,
                flClashInstalled = true,
                nowMs = 10_000L,
                lastAttemptMs = 0L
            )
        )
        // FlClash not installed -> skip
        assertFalse(
            FlClashAutoStarter.shouldTriggerAutoStart(
                enabled = true,
                vpnActive = false,
                flClashInstalled = false,
                nowMs = 10_000L,
                lastAttemptMs = 0L
            )
        )
        // Within 4s cooldown -> skip
        assertFalse(
            FlClashAutoStarter.shouldTriggerAutoStart(
                enabled = true,
                vpnActive = false,
                flClashInstalled = true,
                nowMs = 12_000L,
                lastAttemptMs = 10_000L
            )
        )
        // After cooldown -> allow again
        assertTrue(
            FlClashAutoStarter.shouldTriggerAutoStart(
                enabled = true,
                vpnActive = false,
                flClashInstalled = true,
                nowMs = 14_500L,
                lastAttemptMs = 10_000L
            )
        )
    }

    @Test
    fun wakeWordAudioLoopRespectsTogglePermissionAssistPauseAndScreenOnlyPowerSaving() {
        // Active when enabled, mic granted, not paused, screen on
        assertTrue(
            WakeWordManager.shouldRunAudioLoop(
                wakeWordEnabled = true,
                hasMicPermission = true,
                pausedForAssist = false,
                screenOnlyMode = true,
                screenInteractive = true
            )
        )
        // Paused during screen-off when screenOnlyMode=true (overnight zero battery)
        assertFalse(
            WakeWordManager.shouldRunAudioLoop(
                wakeWordEnabled = true,
                hasMicPermission = true,
                pausedForAssist = false,
                screenOnlyMode = true,
                screenInteractive = false
            )
        )
        // Allowed during screen-off when screenOnlyMode=false
        assertTrue(
            WakeWordManager.shouldRunAudioLoop(
                wakeWordEnabled = true,
                hasMicPermission = true,
                pausedForAssist = false,
                screenOnlyMode = false,
                screenInteractive = false
            )
        )
        // Must pause when AssistActivity holds microphone
        assertFalse(
            WakeWordManager.shouldRunAudioLoop(
                wakeWordEnabled = true,
                hasMicPermission = true,
                pausedForAssist = true,
                screenOnlyMode = false,
                screenInteractive = true
            )
        )
        // Must stop when toggle disabled or mic missing
        assertFalse(
            WakeWordManager.shouldRunAudioLoop(
                wakeWordEnabled = false,
                hasMicPermission = true,
                pausedForAssist = false,
                screenOnlyMode = false,
                screenInteractive = true
            )
        )
        assertFalse(
            WakeWordManager.shouldRunAudioLoop(
                wakeWordEnabled = true,
                hasMicPermission = false,
                pausedForAssist = false,
                screenOnlyMode = false,
                screenInteractive = true
            )
        )
    }

    @Test
    fun assistOverlayPreCaptureDelayOnlyAppliesWhenLocalFallbackCaptureNeeded() {
        // Screen vision on, no OS screenshot yet, local gateway available -> brief 140ms head start
        assertEquals(
            140L,
            AssistOverlayManager.computePreCaptureDelayMs(
                includeScreen = true,
                hasSystemScreenshot = false,
                canUseLocalPreCapture = true
            )
        )
        // OS screenshot already delivered -> 0ms delay
        assertEquals(
            0L,
            AssistOverlayManager.computePreCaptureDelayMs(
                includeScreen = true,
                hasSystemScreenshot = true,
                canUseLocalPreCapture = true
            )
        )
        // Screen vision disabled -> 0ms delay
        assertEquals(
            0L,
            AssistOverlayManager.computePreCaptureDelayMs(
                includeScreen = false,
                hasSystemScreenshot = false,
                canUseLocalPreCapture = true
            )
        )
        // Remote mode without local pre-capture -> 0ms delay
        assertEquals(
            0L,
            AssistOverlayManager.computePreCaptureDelayMs(
                includeScreen = true,
                hasSystemScreenshot = false,
                canUseLocalPreCapture = false
            )
        )
    }

    @Test
    fun wakeWordServiceKeepsRunningForWakeWordOrTemporaryAssistMicLease() {
        assertTrue(WakeWordService.shouldKeepRunning(wakeWordEnabled = true, hasMicPermission = true, assistMicLease = false))
        assertTrue(WakeWordService.shouldKeepRunning(wakeWordEnabled = false, hasMicPermission = true, assistMicLease = true))
        assertFalse(WakeWordService.shouldKeepRunning(wakeWordEnabled = false, hasMicPermission = true, assistMicLease = false))
        assertFalse(WakeWordService.shouldKeepRunning(wakeWordEnabled = true, hasMicPermission = false, assistMicLease = true))
    }

    @Test
    fun sensitivityPresetsScaleFromConservativeToFarField() {
        val low = WakeWordAudioProcessor.presetForLevel(WakeWordAudioProcessor.SENSITIVITY_LOW)
        val std = WakeWordAudioProcessor.presetForLevel(WakeWordAudioProcessor.SENSITIVITY_STANDARD)
        val high = WakeWordAudioProcessor.presetForLevel(WakeWordAudioProcessor.SENSITIVITY_HIGH)
        val fallback = WakeWordAudioProcessor.presetForLevel(99)

        assertEquals(std, fallback)
        assertTrue(low.keywordsThreshold > std.keywordsThreshold)
        assertTrue(std.keywordsThreshold > high.keywordsThreshold)
        assertTrue(low.keywordsScore < std.keywordsScore)
        assertTrue(std.keywordsScore < high.keywordsScore)
        assertEquals(8, std.maxActivePaths)
        assertEquals(8, high.maxActivePaths)
    }

    @Test
    fun streamResetTrackerResetsAfterPostSpeechSilenceOrQuietAgeNeverMidSpeech() {
        val tracker = WakeWordAudioProcessor.StreamResetTracker(
            postSpeechSilenceMs = 1_100L,
            maxQuietStreamAgeMs = 10_000L
        )
        tracker.resetClock(1_000L)

        // 1. Quiet frames under 10s must NOT reset
        assertFalse(tracker.onFrame(5_000L, isSpeech = false))
        assertFalse(tracker.onFrame(10_900L, isSpeech = false))
        // At 10s continuous silence -> clean reset
        assertTrue(tracker.onFrame(11_000L, isSpeech = false))

        // 2. Active continuous speech > 12s must NEVER reset mid-speech
        for (t in 11_100L..24_000L step 100L) {
            assertFalse("Must never reset while user is speaking at t=$t", tracker.onFrame(t, isSpeech = true))
        }

        // 3. Short 600ms pause between words must NOT reset yet
        assertFalse(tracker.onFrame(24_600L, isSpeech = false))
        // Once silence reaches >= 1100ms after last speech -> clean reset
        assertTrue(tracker.onFrame(25_100L, isSpeech = false))
        // Immediately after reset, next quiet frame should NOT trigger another reset
        assertFalse(tracker.onFrame(25_200L, isSpeech = false))
    }

    @Test
    fun frameGainAndVadLiftsFarFieldSpeechLeavesQuietFloorUntouchedAndSoftClipsPeaks() {
        val dsp = WakeWordAudioProcessor.FrameGainAndVad()
        val n = 1_600
        val out = FloatArray(n)

        // 1. Quiet ambient hiss (amplitude ~180 => rms ~0.004) should NOT trigger speech or high gain
        val quietPcm = ShortArray(n) { i -> (180.0 * sin(2.0 * Math.PI * 300.0 * i / 16000.0)).toInt().toShort() }
        var quietRes = dsp.processInPlace(quietPcm, n, out)
        repeat(5) { quietRes = dsp.processInPlace(quietPcm, n, out) }
        assertFalse(quietRes.isSpeech)
        assertTrue("Quiet noise floor gain should stay near 1.0 (was ${quietRes.appliedGain})", quietRes.appliedGain <= 1.15f)

        // 2. Far-field quiet speech (amplitude ~1600 => rms ~0.035) should trigger speech & AGC boost
        val farSpeechPcm = ShortArray(n) { i -> (1600.0 * sin(2.0 * Math.PI * 500.0 * i / 16000.0)).toInt().toShort() }
        var farRes = dsp.processInPlace(farSpeechPcm, n, out)
        repeat(4) { farRes = dsp.processInPlace(farSpeechPcm, n, out) }
        assertTrue(farRes.isSpeech)
        assertTrue("Far-field speech should receive software AGC boost (was ${farRes.appliedGain})", farRes.appliedGain >= 2.0f)

        // 3. Sudden loud close-range peak while gain is elevated must be soft-clipped below 0.98
        val loudPcm = ShortArray(n) { i -> (28000.0 * sin(2.0 * Math.PI * 440.0 * i / 16000.0)).toInt().toShort() }
        dsp.processInPlace(loudPcm, n, out)
        val maxAbs = out.maxOf { abs(it) }
        assertTrue("Soft limiter must cap peak below 0.98 (was $maxAbs)", maxAbs <= 0.981f)
    }

    @Test
    fun calibratedTokenValidatorAndMergerAcceptValidPronunciationsAndRejectNoise() {
        val validEnZh = WakeWordAudioProcessor.validateAndFormatCalibratedTokens(
            arrayOf("h", "ēi", "JH", "EH1", "M", "AH0", "N", "AY2")
        )
        assertEquals("h ēi JH EH1 M AH0 N AY2 @嘿Gemini", validEnZh)

        val validZh = WakeWordAudioProcessor.validateAndFormatCalibratedTokens(
            arrayOf("h", "ei", "j", "ié", "m", "ǐ", "n", "ài")
        )
        assertNotNull(validZh)

        // Too short (< 4 tokens) -> reject
        assertNull(WakeWordAudioProcessor.validateAndFormatCalibratedTokens(arrayOf("h", "ēi", "m")))
        // Unrelated sentence (no anchor phonemes) -> reject
        assertNull(WakeWordAudioProcessor.validateAndFormatCalibratedTokens(arrayOf("b", "ù", "sh", "ì", "zh", "è", "g", "è")))
        // Repeated single token -> reject
        assertNull(WakeWordAudioProcessor.validateAndFormatCalibratedTokens(arrayOf("h", "h", "h", "h", "h")))

        // Merging deduplicates & drops comments/malformed lines
        val merged = WakeWordAudioProcessor.mergeKeywordsContent(
            defaultKeywordsText = "# header\nh ēi JH EH1 M AH0 N AY2 @嘿Gemini\n\nHH EY1 JH EH1 M AH0 N AY2 @HeyGemini\n",
            customKeywordLines = listOf(
                "h ēi JH EH1 M AH0 N AY2 @嘿Gemini",
                "h éi j ié m ǐ n ài @嘿Gemini",
                "bad line without at sign"
            )
        )
        val lines = merged.trim().lines()
        assertEquals(3, lines.size)
        assertTrue(lines.contains("h éi j ié m ǐ n ài @嘿Gemini"))
    }

    @Test
    fun cornerSwipeDetectorMatchesAllFourCornersAndRejectsStraightEdgeSwipes() {
        val d = 2.0f // 2px per dp
        // Bottom-left: swipe up-right (dx > 0, dy < 0)
        assertTrue(
            AssistEdgeGestureService.isCornerDiagonalTrigger(
                AssistEdgeGestureService.CORNER_BOTTOM_LEFT,
                downX = 10f, downY = 1000f, curX = 120f, curY = 890f, density = d
            )
        )
        // Reject straight horizontal back swipe from bottom-left
        assertFalse(
            AssistEdgeGestureService.isCornerDiagonalTrigger(
                AssistEdgeGestureService.CORNER_BOTTOM_LEFT,
                downX = 10f, downY = 1000f, curX = 180f, curY = 990f, density = d
            )
        )
        // Reject straight vertical swipe from bottom-left
        assertFalse(
            AssistEdgeGestureService.isCornerDiagonalTrigger(
                AssistEdgeGestureService.CORNER_BOTTOM_LEFT,
                downX = 10f, downY = 1000f, curX = 20f, curY = 820f, density = d
            )
        )
        // Top-left: swipe down-right (dx > 0, dy > 0)
        assertTrue(
            AssistEdgeGestureService.isCornerDiagonalTrigger(
                AssistEdgeGestureService.CORNER_TOP_LEFT,
                downX = 10f, downY = 10f, curX = 120f, curY = 120f, density = d
            )
        )
        assertFalse(
            AssistEdgeGestureService.isCornerDiagonalTrigger(
                AssistEdgeGestureService.CORNER_TOP_LEFT,
                downX = 10f, downY = 10f, curX = 120f, curY = 20f, density = d
            )
        )
        // Top-right: swipe down-left (dx < 0, dy > 0)
        assertTrue(
            AssistEdgeGestureService.isCornerDiagonalTrigger(
                AssistEdgeGestureService.CORNER_TOP_RIGHT,
                downX = 1000f, downY = 10f, curX = 890f, curY = 120f, density = d
            )
        )
        // Bottom-right: swipe up-left (dx < 0, dy < 0)
        assertTrue(
            AssistEdgeGestureService.isCornerDiagonalTrigger(
                AssistEdgeGestureService.CORNER_BOTTOM_RIGHT,
                downX = 1000f, downY = 1000f, curX = 890f, curY = 890f, density = d
            )
        )
        // Reject short accidental corner tap
        assertFalse(
            AssistEdgeGestureService.isCornerDiagonalTrigger(
                AssistEdgeGestureService.CORNER_BOTTOM_RIGHT,
                downX = 1000f, downY = 1000f, curX = 960f, curY = 960f, density = d
            )
        )
    }
}
