package com.hakimi.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat

/**
 * Foreground service (`foregroundServiceType="microphone"`) that serves two roles:
 * 1. Keeps offline "嘿 Gemini" wake-word listening unsilenced when enabled by the user.
 * 2. Holds a short-lived Assist Mic Lease while the zero-zoom `TYPE_APPLICATION_OVERLAY` Dialog
 *    records voice input, ensuring Android 11–17's AudioPolicyService delivers live (unsilenced)
 *    microphone audio without launching a foreground Activity.
 */
class WakeWordService : Service() {

    companion object {
        private const val TAG = "HakimiWakeWord"
        private const val CHANNEL_ID = "hakimi_wake_word_channel"
        private const val NOTIF_ID = 18082

        const val ACTION_START_WAKE_WORD = "com.hakimi.remote.ACTION_START_WAKE_WORD"
        const val ACTION_ACQUIRE_ASSIST_MIC = "com.hakimi.remote.ACTION_ACQUIRE_ASSIST_MIC"
        const val ACTION_RELEASE_ASSIST_MIC = "com.hakimi.remote.ACTION_RELEASE_ASSIST_MIC"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var isForegroundActive: Boolean = false
            private set

        @Volatile
        var assistMicLeaseActive: Boolean = false
            private set

        fun startSafely(context: Context): Boolean {
            if (!WakeWordManager.hasRecordAudioPermission(context)) return false
            val intent = Intent(context, WakeWordService::class.java).apply {
                action = ACTION_START_WAKE_WORD
            }
            return launchForeground(context, intent)
        }

        /**
         * Requests a temporary `FOREGROUND_SERVICE_TYPE_MICROPHONE` lease while the visible
         * `TYPE_APPLICATION_OVERLAY` assistant dialog is recording voice.
         */
        fun acquireAssistMicLease(context: Context): Boolean {
            if (!WakeWordManager.hasRecordAudioPermission(context)) return false
            assistMicLeaseActive = true
            if (isForegroundActive) return true
            val intent = Intent(context, WakeWordService::class.java).apply {
                action = ACTION_ACQUIRE_ASSIST_MIC
            }
            val started = launchForeground(context, intent)
            if (!started) {
                assistMicLeaseActive = false
            }
            return started
        }

        /**
         * Releases the temporary assistant recording mic lease. If continuous wake-word listening
         * is disabled, stops the foreground service immediately so the mic indicator disappears.
         */
        fun releaseAssistMicLease(context: Context) {
            assistMicLeaseActive = false
            if (!isRunning) return
            val cfg = try {
                ConfigStore(context.applicationContext).load()
            } catch (_: Throwable) {
                TunnelConfig()
            }
            if (!cfg.assistWakeWordEnabled || HakimiVoiceInteractionService.isBound()) {
                stop(context)
            } else {
                try {
                    val intent = Intent(context, WakeWordService::class.java).apply {
                        action = ACTION_RELEASE_ASSIST_MIC
                    }
                    context.startService(intent)
                } catch (_: Throwable) {
                }
            }
        }

        fun stop(context: Context) {
            assistMicLeaseActive = false
            try {
                context.stopService(Intent(context, WakeWordService::class.java))
            } catch (_: Throwable) {
            }
        }

        internal fun shouldKeepRunning(
            wakeWordEnabled: Boolean,
            hasMicPermission: Boolean,
            assistMicLease: Boolean
        ): Boolean {
            if (!hasMicPermission) return false
            return assistMicLease || wakeWordEnabled
        }

        private fun launchForeground(context: Context, intent: Intent): Boolean {
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (e: Throwable) {
                Log.w(TAG, "Unable to start microphone FGS (${intent.action}): ${e.javaClass.simpleName}: ${e.message}")
                false
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createChannel()
        promoteForegroundIfPossible()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_ACQUIRE_ASSIST_MIC -> assistMicLeaseActive = true
            ACTION_RELEASE_ASSIST_MIC -> assistMicLeaseActive = false
        }

        val cfg = try {
            ConfigStore(this).load()
        } catch (_: Throwable) {
            TunnelConfig()
        }
        val hasMic = WakeWordManager.hasRecordAudioPermission(this)
        if (!shouldKeepRunning(cfg.assistWakeWordEnabled, hasMic, assistMicLeaseActive)) {
            stopSelfCleanly()
            return START_NOT_STICKY
        }

        if (!isForegroundActive) {
            if (!promoteForegroundIfPossible()) {
                stopSelfCleanly()
                return START_NOT_STICKY
            }
        } else {
            updateNotification()
        }

        if (cfg.assistWakeWordEnabled && !assistMicLeaseActive) {
            WakeWordManager.syncState(this, allowFgsStart = false)
        }
        return if (cfg.assistWakeWordEnabled) START_STICKY else START_NOT_STICKY
    }

    override fun onDestroy() {
        isForegroundActive = false
        isRunning = false
        super.onDestroy()
    }

    private fun promoteForegroundIfPossible(): Boolean {
        val notif = buildNotification()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            isForegroundActive = true
            true
        } catch (e: Throwable) {
            Log.w(TAG, "startForeground(MICROPHONE) blocked: ${e.javaClass.simpleName}: ${e.message}")
            isForegroundActive = false
            false
        }
    }

    private fun stopSelfCleanly() {
        isForegroundActive = false
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        stopSelf()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "哈基米语音唤醒",
                NotificationManager.IMPORTANCE_MIN
            )
            ch.description = "保持离线「嘿 Gemini」语音唤醒及悬浮胶囊麦克风正常工作"
            nm?.createNotificationChannel(ch)
        }
    }

    private fun updateNotification() {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIF_ID, buildNotification())
        } catch (_: Throwable) {
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_STAY_ON_CONFIG, true)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            2,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val title = if (assistMicLeaseActive) "哈基米管家 · 正在聆听" else "哈基米管家 · 语音唤醒待命中"
        val sub = if (assistMicLeaseActive) "正在通过悬浮胶囊收音…" else "离线监听「嘿 Gemini」（可在设置中随时关闭）"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(sub)
            .setSmallIcon(R.drawable.ic_hakimi_stat)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(pi)
            .build()
    }
}
