package com.hakimi.remote

import android.Manifest
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.MotionEvent
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.lang.ref.WeakReference

/**
 * Thin Activity entry point for system intents (`ACTION_ASSIST`, `ACTION_VOICE_COMMAND`, Quick
 * Settings tile) and devices without overlay permission.
 *
 * When `SYSTEM_ALERT_WINDOW` is granted, immediately hands off to [AssistOverlayManager] (which
 * renders inside a true `TYPE_APPLICATION_OVERLAY` Dialog so OEM launchers never zoom/shrink the
 * desktop) and finishes with zero transition animation. Otherwise hosts [AssistPanelController]
 * directly inside this transparent window.
 */
class AssistActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_FROM_SYSTEM_ASSIST = "extra_from_system_assist"
        const val EXTRA_FROM_TILE = "extra_from_tile"
        const val EXTRA_FROM_WAKE_WORD = "extra_from_wake_word"
        const val EXTRA_FORCE_ACTIVITY = "extra_force_activity"

        @Volatile
        private var activeRef: WeakReference<AssistActivity>? = null

        @Volatile
        private var pendingScreenshotPath: String? = null

        fun notifySystemScreenshotReady(filePath: String) {
            pendingScreenshotPath = filePath
            AssistOverlayManager.notifySystemScreenshotReady(filePath)
            activeRef?.get()?.controller?.onSystemScreenshotArrived(filePath)
        }

        fun reSummonIfShowing(fromWakeWord: Boolean): Boolean {
            val act = activeRef?.get() ?: return false
            if (act.isFinishing || act.isDestroyed) return false
            act.runOnUiThread {
                if (!act.isFinishing && !act.isDestroyed) {
                    act.controller?.onReSummoned(triggerWakeWord = fromWakeWord)
                }
            }
            return true
        }
    }

    private var controller: AssistPanelController? = null

    private val recordPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            controller?.onPermissionGrantedForMic()
        } else {
            Toast.makeText(this, "未授予麦克风权限，可直接打字提问", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        disableActivityTransitions()
        super.onCreate(savedInstanceState)

        val fromWakeWord = intent.getBooleanExtra(EXTRA_FROM_WAKE_WORD, false)
        val fromSystemAssist = intent.getBooleanExtra(EXTRA_FROM_SYSTEM_ASSIST, false)
        val forceActivity = intent.getBooleanExtra(EXTRA_FORCE_ACTIVITY, false)
        val shotPath = pendingScreenshotPath
        pendingScreenshotPath = null

        if (!forceActivity && Settings.canDrawOverlays(this)) {
            AssistOverlayManager.summon(
                context = applicationContext,
                fromWakeWord = fromWakeWord,
                fromSystemAssist = fromSystemAssist,
                systemScreenshotPath = shotPath
            )
            finishWithoutAnimation()
            return
        }

        WakeWordManager.pauseForAssist()
        FlClashAutoStarter.ensureStartedAsync(this)
        setContentView(R.layout.activity_assist_overlay)
        activeRef = WeakReference(this)

        val rootView = findViewById<android.view.View>(R.id.assistGlassRoot)
        controller = AssistPanelController(
            uiContext = this,
            window = window,
            rootView = rootView,
            fromWakeWord = fromWakeWord,
            fromSystemAssist = fromSystemAssist,
            isOverlayDialogHost = false,
            initialSystemScreenshotPath = shotPath,
            preCaptureFuture = null,
            requestMicPermission = { recordPermLauncher.launch(Manifest.permission.RECORD_AUDIO) },
            onFallbackToActivityForMic = null,
            onDismissFinished = { finishWithoutAnimation() }
        )

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                controller?.cancelAndDismiss() ?: finishWithoutAnimation()
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val fromWakeWord = intent.getBooleanExtra(EXTRA_FROM_WAKE_WORD, false)
        controller?.onReSummoned(triggerWakeWord = fromWakeWord)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        controller?.onConfigurationChanged()
    }

    override fun onTouchEvent(event: MotionEvent?): Boolean {
        if (event?.action == MotionEvent.ACTION_OUTSIDE) {
            controller?.cancelAndDismiss()
            return true
        }
        return super.onTouchEvent(event)
    }

    override fun onDestroy() {
        if (activeRef?.get() === this) activeRef = null
        controller?.destroy()
        controller = null
        super.onDestroy()
    }

    private fun disableActivityTransitions() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
                overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
            } else {
                @Suppress("DEPRECATION")
                overridePendingTransition(0, 0)
            }
        } catch (_: Throwable) {
        }
    }

    private fun finishWithoutAnimation() {
        finish()
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION")
                overridePendingTransition(0, 0)
            }
        } catch (_: Throwable) {
        }
    }
}
