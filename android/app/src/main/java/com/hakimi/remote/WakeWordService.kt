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
import androidx.core.app.NotificationCompat

/**
 * Fallback foreground service (type `microphone`) that keeps offline "嘿 Gemini" wake-word
 * listening alive when [HakimiVoiceInteractionService] is NOT set as the system Default Digital
 * Assistant. When the system Digital Assistant IS active, [WakeWordManager] runs directly under
 * the system-bound VoiceInteractionService so this fallback service is not needed.
 */
class WakeWordService : Service() {

    companion object {
        private const val CHANNEL_ID = "hakimi_wake_word_channel"
        private const val NOTIF_ID = 18082

        @Volatile
        var isRunning: Boolean = false
            private set

        fun startSafely(context: Context): Boolean {
            if (!WakeWordManager.hasRecordAudioPermission(context)) return false
            val intent = Intent(context, WakeWordService::class.java)
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (_: Throwable) {
                false
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, WakeWordService::class.java))
            } catch (_: Throwable) {
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createChannel()
        val notif = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Throwable) {
            isRunning = false
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val cfg = ConfigStore(this).load()
        if (!cfg.assistWakeWordEnabled || !WakeWordManager.hasRecordAudioPermission(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        WakeWordManager.syncState(this, allowFgsStart = false)
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "哈基米语音唤醒",
                NotificationManager.IMPORTANCE_MIN
            )
            ch.description = "保持离线「嘿 Gemini」语音唤醒监听运行"
            nm?.createNotificationChannel(ch)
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
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("哈基米管家 · 语音唤醒待命中")
            .setContentText("离线监听「嘿 Gemini」（可在设置中随时关闭）")
            .setSmallIcon(R.drawable.ic_hakimi_stat)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(pi)
            .build()
    }
}
