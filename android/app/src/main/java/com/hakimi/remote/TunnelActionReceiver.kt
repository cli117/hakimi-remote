package com.hakimi.remote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Handles tunnel notification stop actions via an explicit non-exported broadcast, remaining safe
 * under Android 12+ (`targetSdk=35`) background service limits and cancelling stale notifications
 * even if the tunnel service is not running.
 */
class TunnelActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            T3TunnelService.ACTION_STOP -> T3TunnelService.stopTunnel(context)
            SshTunnelService.ACTION_STOP -> SshTunnelService.stopTunnel(context)
        }
    }
}
