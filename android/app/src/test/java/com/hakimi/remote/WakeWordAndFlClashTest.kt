package com.hakimi.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
