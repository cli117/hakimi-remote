package com.hakimi.remote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings

/**
 * Lightweight receiver that re-attaches the zero-battery invisible right-edge swipe strip
 * and restores offline "嘿 Gemini" wake-word listening after device reboot, unlock, or app update
 * when enabled by the user. Never launches Termux eagerly and never acquires any wake lock.
 */
class AssistBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_USER_UNLOCKED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        try {
            val cfg = ConfigStore(context).load()
            val edgeStarted = if (cfg.assistEdgeGestureEnabled && Settings.canDrawOverlays(context)) {
                AssistEdgeGestureService.start(context, showHint = false)
                true
            } else {
                AssistEdgeGestureService.isRunning
            }
            if (cfg.assistWakeWordEnabled) {
                // If Default Digital Assistant is active, VoiceInteractionService hosts wake-word
                // with zero FGS restriction; otherwise only attempt FGS when overlay is already active.
                WakeWordManager.syncState(context, allowFgsStart = edgeStarted)
            }
        } catch (_: Throwable) {
        }
    }
}
