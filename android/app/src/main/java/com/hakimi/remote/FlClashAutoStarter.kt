package com.hakimi.remote

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import java.util.concurrent.atomic.AtomicLong

/**
 * Zero-root, zero-ADB automatic VPN / FlClash detector and starter.
 *
 * Uses Android's native [ConnectivityManager] `TRANSPORT_VPN` check to see whether any VPN
 * is already active, and if not (and FlClash is installed + user enabled auto-start), sends
 * FlClash's exported transparent `com.follow.clash.action.START` QuickActionActivity intent.
 */
object FlClashAutoStarter {

    const val FLCLASH_PACKAGE = "com.follow.clash"
    const val ACTION_FLCLASH_START = "com.follow.clash.action.START"
    const val FLCLASH_QUICK_ACTION_ACTIVITY = "com.follow.clash.QuickActionActivity"
    const val MIN_TRIGGER_COOLDOWN_MS = 4_000L

    private val lastTriggerAtMs = AtomicLong(0L)

    fun isFlClashInstalled(context: Context): Boolean {
        return try {
            context.packageManager.getPackageInfo(FLCLASH_PACKAGE, 0)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun isVpnActive(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                @Suppress("DEPRECATION")
                val networks = cm.allNetworks
                for (net in networks) {
                    val caps = cm.getNetworkCapabilities(net) ?: continue
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        return true
                    }
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    internal fun shouldTriggerAutoStart(
        enabled: Boolean,
        vpnActive: Boolean,
        flClashInstalled: Boolean,
        nowMs: Long,
        lastAttemptMs: Long,
        cooldownMs: Long = MIN_TRIGGER_COOLDOWN_MS
    ): Boolean {
        if (!enabled || vpnActive || !flClashInstalled) return false
        if (lastAttemptMs > 0L && (nowMs - lastAttemptMs) in 0 until cooldownMs) return false
        return true
    }

    /**
     * Fires FlClash's silent QuickActionActivity START intent if enabled, VPN is currently off,
     * and FlClash is installed. Safe to call from any thread (including background services).
     *
     * @return true if a START intent was dispatched, false if skipped or failed.
     */
    fun ensureStartedAsync(context: Context): Boolean {
        val appCtx = context.applicationContext
        val cfg = try {
            ConfigStore(appCtx).load()
        } catch (_: Throwable) {
            return false
        }
        val now = System.currentTimeMillis()
        val prev = lastTriggerAtMs.get()
        if (!shouldTriggerAutoStart(
                enabled = cfg.autoStartFlClash,
                vpnActive = isVpnActive(appCtx),
                flClashInstalled = isFlClashInstalled(appCtx),
                nowMs = now,
                lastAttemptMs = prev
            )
        ) {
            return false
        }
        if (!lastTriggerAtMs.compareAndSet(prev, now)) {
            return false
        }

        val intents = listOf(
            Intent(ACTION_FLCLASH_START).apply {
                setPackage(FLCLASH_PACKAGE)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )
            },
            Intent(ACTION_FLCLASH_START).apply {
                component = ComponentName(FLCLASH_PACKAGE, FLCLASH_QUICK_ACTION_ACTIVITY)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )
            }
        )
        for (intent in intents) {
            try {
                appCtx.startActivity(intent)
                return true
            } catch (_: Throwable) {
            }
        }
        return false
    }

    /**
     * Blocking helper for background worker threads: if VPN is down and auto-start is enabled,
     * triggers FlClash and waits up to [maxWaitMs] for Android's `TRANSPORT_VPN` interface
     * (`tun0`) to become active, plus a brief settle delay for routing rules to apply.
     *
     * @return true if VPN is active (already up or became active), false if still down or disabled.
     */
    fun ensureStartedAndWaitReady(
        context: Context,
        maxWaitMs: Long = 5_000L,
        onStarting: (() -> Unit)? = null
    ): Boolean {
        val appCtx = context.applicationContext
        if (isVpnActive(appCtx)) return true
        val cfg = try {
            ConfigStore(appCtx).load()
        } catch (_: Throwable) {
            return false
        }
        if (!cfg.autoStartFlClash || !isFlClashInstalled(appCtx)) return false

        onStarting?.invoke()
        ensureStartedAsync(appCtx)
        val deadline = System.currentTimeMillis() + maxWaitMs.coerceAtLeast(500L)
        while (System.currentTimeMillis() < deadline) {
            if (isVpnActive(appCtx)) {
                try {
                    Thread.sleep(300L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                return true
            }
            try {
                Thread.sleep(150L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return isVpnActive(appCtx)
            }
        }
        return isVpnActive(appCtx)
    }
}
