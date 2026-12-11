package com.hakimi.remote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings

/**
 * Lightweight receiver that ONLY re-attaches the zero-battery invisible right-edge swipe strip
 * after device reboot or app update when the user has enabled it. Never launches Termux, never
 * starts the local gateway/engine eagerly, and never acquires any wake lock.
 */
class AssistBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        try {
            val cfg = ConfigStore(context).load()
            if (cfg.assistEdgeGestureEnabled && Settings.canDrawOverlays(context)) {
                AssistEdgeGestureService.start(context, showHint = false)
            }
        } catch (_: Throwable) {
        }
    }
}
