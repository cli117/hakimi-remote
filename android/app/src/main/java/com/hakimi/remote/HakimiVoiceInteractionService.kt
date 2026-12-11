package com.hakimi.remote

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

class HakimiVoiceInteractionService : VoiceInteractionService() {

    companion object {
        @Volatile
        private var activeInstance: HakimiVoiceInteractionService? = null

        fun isBound(): Boolean = activeInstance != null

        /**
         * Programmatically asks Android System Server to start our VoiceInteractionSession with
         * SHOW_WITH_SCREENSHOT. The OS captures the exact underlying screen BEFORE our assistant
         * UI is shown, guaranteeing zero self-occlusion and working without ADB.
         */
        fun tryTriggerSystemAssistSession(fromWakeWord: Boolean = false): Boolean {
            val svc = activeInstance ?: return false
            return try {
                val flags = VoiceInteractionSession.SHOW_WITH_ASSIST or
                    VoiceInteractionSession.SHOW_WITH_SCREENSHOT
                val args = Bundle().apply {
                    if (fromWakeWord) putBoolean(AssistActivity.EXTRA_FROM_WAKE_WORD, true)
                }
                svc.showSession(args, flags)
                true
            } catch (_: Throwable) {
                false
            }
        }
    }

    override fun onReady() {
        super.onReady()
        activeInstance = this
        // Android automatically binds the active Default Digital Assistant after reboot/unlock,
        // so restoring offline wake-word listening here works reliably on Android 15+/17 without
        // violating BOOT_COMPLETED microphone foreground service restrictions.
        WakeWordManager.syncState(applicationContext, allowFgsStart = false)
    }

    override fun onShutdown() {
        if (activeInstance === this) activeInstance = null
        WakeWordManager.syncState(applicationContext, allowFgsStart = true)
        super.onShutdown()
    }
}

/**
 * Minimal RecognitionService stub required by Android's VoiceInteractionServiceInfo parser so
 * VoiceInteractionManagerService actively binds HakimiVoiceInteractionService as the system
 * Digital Assistant.
 */
class HakimiRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        try {
            listener?.error(SpeechRecognizer.ERROR_NO_MATCH)
        } catch (_: Throwable) {
        }
    }

    override fun onCancel(listener: Callback?) {}
    override fun onStopListening(listener: Callback?) {}
}

class HakimiVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return HakimiVoiceInteractionSession(this)
    }
}

class HakimiVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var launchedForCurrentShow = false
    private var currentShowFromWakeWord = false

    private val launchWithoutScreenshotRunnable = Runnable {
        launchAssistOverlayAndHide(null)
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        launchedForCurrentShow = false
        currentShowFromWakeWord = args?.getBoolean(AssistActivity.EXTRA_FROM_WAKE_WORD, false) == true

        // Remove any stale screenshot before waiting for the fresh OS snapshot
        val screenFile = File(context.cacheDir, "assist_screen.jpg")
        try {
            if (screenFile.exists()) screenFile.delete()
        } catch (_: Throwable) {
        }

        // Wait briefly (up to 260ms) for onHandleScreenshot() BEFORE rendering our floating pill
        // so the screenshot is 100% guaranteed to exclude Hakimi's own overlay UI.
        mainHandler.removeCallbacks(launchWithoutScreenshotRunnable)
        mainHandler.postDelayed(launchWithoutScreenshotRunnable, 260L)
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        super.onHandleScreenshot(screenshot)
        val savedPath = if (screenshot != null && !screenshot.isRecycled) {
            saveScaledScreenshot(screenshot)
        } else {
            null
        }
        if (!launchedForCurrentShow) {
            launchAssistOverlayAndHide(savedPath)
        } else if (!savedPath.isNullOrBlank()) {
            AssistActivity.notifySystemScreenshotReady(savedPath)
        }
    }

    private fun launchAssistOverlayAndHide(screenshotPath: String?) {
        if (launchedForCurrentShow) return
        launchedForCurrentShow = true
        mainHandler.removeCallbacks(launchWithoutScreenshotRunnable)

        if (!screenshotPath.isNullOrBlank()) {
            AssistActivity.notifySystemScreenshotReady(screenshotPath)
        }

        val intent = Intent(context, AssistActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
            putExtra(AssistActivity.EXTRA_FROM_SYSTEM_ASSIST, true)
            if (currentShowFromWakeWord) {
                putExtra(AssistActivity.EXTRA_FROM_WAKE_WORD, true)
            }
        }
        try {
            context.startActivity(intent)
        } catch (_: Throwable) {
        }

        // Hide the invisible VoiceInteractionSession host window right away
        mainHandler.postDelayed({
            try {
                hide()
            } catch (_: Throwable) {
            }
        }, 120L)
    }

    override fun onHide() {
        mainHandler.removeCallbacks(launchWithoutScreenshotRunnable)
        super.onHide()
    }

    private fun saveScaledScreenshot(bitmap: Bitmap): String? {
        return try {
            val maxEdge = 1080
            val w = bitmap.width
            val h = bitmap.height
            val longest = max(w, h)
            val scaled = if (longest > maxEdge) {
                val ratio = maxEdge.toFloat() / longest.toFloat()
                Bitmap.createScaledBitmap(
                    bitmap,
                    (w * ratio).roundToInt().coerceAtLeast(1),
                    (h * ratio).roundToInt().coerceAtLeast(1),
                    true
                )
            } else {
                bitmap
            }
            val outFile = File(context.cacheDir, "assist_screen.jpg")
            FileOutputStream(outFile).use { fos ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 78, fos)
            }
            if (scaled !== bitmap) {
                scaled.recycle()
            }
            outFile.absolutePath
        } catch (_: Throwable) {
            null
        }
    }
}
