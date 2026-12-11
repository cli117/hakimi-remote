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
            val edgeAlreadyRunning = AssistEdgeGestureService.isRunning
            if (cfg.assistEdgeGestureEnabled && Settings.canDrawOverlays(context)) {
                AssistEdgeGestureService.start(context, showHint = false)
            }
            if (cfg.assistWakeWordEnabled) {
                // If AssistEdgeGestureService was just started, it will invoke WakeWordManager
                // once its visible TYPE_APPLICATION_OVERLAY frame is committed (~450ms). Only sync
                // immediately here when VoiceInteractionService or overlay is already live.
                if (HakimiVoiceInteractionService.isBound() || edgeAlreadyRunning) {
                    WakeWordManager.syncState(context, allowFgsStart = edgeAlreadyRunning)
                }
            }
        } catch (_: Throwable) {
        }
    }
}
