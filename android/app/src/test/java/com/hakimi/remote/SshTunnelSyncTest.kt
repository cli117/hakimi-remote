package com.hakimi.remote

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SshTunnelSyncTest {

    @Test
    fun needsLocalGatewaySyncChecksBothGatewayAndLocalRuntimeHashes() {
        val gwHash = "a".repeat(64)
        val lrHash = "b".repeat(64)

        // Missing health -> must sync
        assertTrue(SshTunnelService.needsLocalGatewaySync(null, gwHash, lrHash))

        // gatewayHash mismatch -> must sync
        val wrongGw = JSONObject().put("gatewayHash", "c".repeat(64)).put("localRuntimeHash", lrHash)
        assertTrue(SshTunnelService.needsLocalGatewaySync(wrongGw, gwHash, lrHash))

        // Old gateway that did not report localRuntimeHash -> must sync
        val missingLr = JSONObject().put("gatewayHash", gwHash)
        assertTrue(SshTunnelService.needsLocalGatewaySync(missingLr, gwHash, lrHash))

        // localRuntimeHash mismatch even when gatewayHash matches -> must sync
        val wrongLr = JSONObject().put("gatewayHash", gwHash).put("localRuntimeHash", "d".repeat(64))
        assertTrue(SshTunnelService.needsLocalGatewaySync(wrongLr, gwHash, lrHash))

        // Both hashes match -> up to date
        val bothMatch = JSONObject().put("gatewayHash", gwHash).put("localRuntimeHash", lrHash)
        assertFalse(SshTunnelService.needsLocalGatewaySync(bothMatch, gwHash, lrHash))

        // Empty expected gateway hash -> skip sync
        assertFalse(SshTunnelService.needsLocalGatewaySync(null, "", lrHash))
    }
}
