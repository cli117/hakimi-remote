package com.hakimi.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException

class T3TunnelConfigTest {

    @Test
    fun parsePortForwards_parsesDefaultSingleHostRule() {
        val rules = T3TunnelService.parsePortForwards(ConfigStore.DEFAULT_T3_FORWARDS)
        assertEquals(1, rules.size)
        assertEquals(T3PortForwardRule(3773, "127.0.0.1", 3773), rules[0])
        assertEquals(":3773", T3TunnelService.formatPortSummary(rules))
    }

    @Test
    fun parsePortForwards_parsesMultiHostReverseTunnelRules() {
        val rules = T3TunnelService.parsePortForwards("3773:13773,3774:13774")
        assertEquals(2, rules.size)
        assertEquals(T3PortForwardRule(3773, "127.0.0.1", 13773), rules[0])
        assertEquals(T3PortForwardRule(3774, "127.0.0.1", 13774), rules[1])
        assertEquals(":3773 · :3774", T3TunnelService.formatPortSummary(rules))
    }

    @Test
    fun parsePortForwards_supportsExplicitRemoteHostAndWhitespaceSeparators() {
        val rules = T3TunnelService.parsePortForwards("3773:127.0.0.1:13773\n3774:localhost:13774; 3775:13775")
        assertEquals(3, rules.size)
        assertEquals("127.0.0.1", rules[0].remoteHost)
        assertEquals("localhost", rules[1].remoteHost)
        assertEquals(13775, rules[2].remotePort)
        assertEquals("3773:13773,3774:localhost:13774,3775:13775", T3TunnelService.formatForwardsText(rules))
    }

    @Test(expected = IllegalArgumentException::class)
    fun parsePortForwards_rejectsDuplicateLocalPorts() {
        T3TunnelService.parsePortForwards("3773:13773,3773:13774")
    }

    @Test(expected = IllegalArgumentException::class)
    fun parsePortForwards_rejectsOutOfRangePorts() {
        T3TunnelService.parsePortForwards("70000:13773")
    }

    @Test(expected = IllegalArgumentException::class)
    fun parsePortForwards_rejectsMalformedRule() {
        T3TunnelService.parsePortForwards("3773")
    }

    @Test
    fun resolveSshEndpoint_prefersExplicitOverrideThenJumpHostThenTargetHost() {
        val explicitCfg = TunnelConfig(
            jumpHost = "<JUMP_HOST>",
            jumpPort = 22,
            jumpUser = "<JUMP_USER>",
            targetHost = "<MAC_IP_OR_HOSTNAME>",
            targetUser = "<MAC_USER>",
            t3SshHost = "<T3_SSH_HOST>",
            t3SshPort = 2222,
            t3SshUser = "<T3_SSH_USER>"
        )
        val ep1 = T3TunnelService.resolveSshEndpoint(explicitCfg)
        assertNotNull(ep1)
        assertEquals("<T3_SSH_HOST>", ep1!!.host)
        assertEquals(2222, ep1.port)
        assertEquals("<T3_SSH_USER>", ep1.user)

        val jumpFallbackCfg = explicitCfg.copy(t3SshHost = "", t3SshPort = 0, t3SshUser = "")
        val ep2 = T3TunnelService.resolveSshEndpoint(jumpFallbackCfg)
        assertNotNull(ep2)
        assertEquals("<JUMP_HOST>", ep2!!.host)
        assertEquals(22, ep2.port)
        assertEquals("<JUMP_USER>", ep2.user)

        val targetFallbackCfg = jumpFallbackCfg.copy(jumpHost = "", jumpUser = "")
        val ep3 = T3TunnelService.resolveSshEndpoint(targetFallbackCfg)
        assertNotNull(ep3)
        assertEquals("<MAC_IP_OR_HOSTNAME>", ep3!!.host)
        assertEquals("<MAC_USER>", ep3.user)

        val emptyCfg = targetFallbackCfg.copy(targetHost = "", targetUser = "")
        assertNull(T3TunnelService.resolveSshEndpoint(emptyCfg))
    }

    @Test
    fun classifyForwardError_explainsPortConflictClearly() {
        val msg = T3TunnelService.classifyForwardError(3773, RuntimeException("Address already in use"))
        assertTrue(msg.contains("3773"))
        assertTrue(msg.contains("占用"))
    }

    @Test
    fun vpnHelper_classifiesPrivateIntranetAndPublicHostsAccurately() {
        assertTrue(VpnHelper.isPrivateOrIntranetHost("10.0.0.1"))
        assertTrue(VpnHelper.isPrivateOrIntranetHost("172.16.8.9"))
        assertTrue(VpnHelper.isPrivateOrIntranetHost("172.31.255.254"))
        assertTrue(VpnHelper.isPrivateOrIntranetHost("192.168.1.100"))
        assertTrue(VpnHelper.isPrivateOrIntranetHost("100.64.1.2"))
        assertTrue(VpnHelper.isPrivateOrIntranetHost("100.127.255.1"))
        assertTrue(VpnHelper.isPrivateOrIntranetHost("fd12::1"))
        assertTrue(VpnHelper.isPrivateOrIntranetHost("fe80::1"))
        assertTrue(VpnHelper.isPrivateOrIntranetHost("devbox.internal"))
        assertTrue(VpnHelper.isPrivateOrIntranetHost("jump-host"))

        assertFalse(VpnHelper.isPrivateOrIntranetHost("127.0.0.1"))
        assertFalse(VpnHelper.isPrivateOrIntranetHost("localhost"))
        assertFalse(VpnHelper.isPrivateOrIntranetHost("::1"))
        assertFalse(VpnHelper.isPrivateOrIntranetHost("8.8.8.8"))
        assertFalse(VpnHelper.isPrivateOrIntranetHost("172.32.0.1"))
        assertFalse(VpnHelper.isPrivateOrIntranetHost("100.63.0.1"))
        assertFalse(VpnHelper.isPrivateOrIntranetHost("relay.example.com"))

        assertTrue(VpnHelper.isTailscaleCgnatHost("100.100.1.2"))
        assertFalse(VpnHelper.isTailscaleCgnatHost("10.0.0.1"))
    }

    @Test
    fun vpnHelper_resolvesPreferredIntranetVpnWithoutHardcodingVendors() {
        val apps = listOf(
            VpnAppInfo("com.example.proxy.clash", "Clash Meta"),
            VpnAppInfo("com.example.corp.vpn", "Corp VPN"),
            VpnAppInfo("com.tailscale.ipn", "Tailscale")
        )
        // RFC1918 host -> prefers non-proxy, non-Tailscale enterprise VPN
        val pickedCorp = VpnHelper.resolvePreferredIntranetVpn(apps, VpnHelper.VPN_PREF_AUTO, "10.1.2.3")
        assertEquals("com.example.corp.vpn", pickedCorp?.packageName)

        // Tailscale 100.64/10 host -> prefers Tailscale
        val pickedTs = VpnHelper.resolvePreferredIntranetVpn(apps, VpnHelper.VPN_PREF_AUTO, "100.88.1.5")
        assertEquals("com.tailscale.ipn", pickedTs?.packageName)

        // Explicit package override wins regardless of host
        val pickedExplicit = VpnHelper.resolvePreferredIntranetVpn(apps, "com.tailscale.ipn", "10.1.2.3")
        assertEquals("com.tailscale.ipn", pickedExplicit?.packageName)

        // Explicit "none" disables VPN quick-launch
        assertNull(VpnHelper.resolvePreferredIntranetVpn(apps, VpnHelper.VPN_PREF_NONE, "10.1.2.3"))

        // Proxy-only apps are never chosen automatically as intranet VPN
        val onlyProxy = listOf(VpnAppInfo("com.example.v2ray", "v2rayNG"))
        assertNull(VpnHelper.resolvePreferredIntranetVpn(onlyProxy, VpnHelper.VPN_PREF_AUTO, "10.1.2.3"))
    }

    @Test
    fun classifyIntranetProbeFailure_distinguishesVpnConflictNoVpnAndPublicHost() {
        val conflict = T3TunnelService.classifyIntranetProbeFailure(
            host = "10.1.2.3",
            err = SocketTimeoutException("connect timed out"),
            vpnActive = true
        )
        assertTrue(conflict.needsIntranetVpn)
        assertTrue(conflict.message.contains("代理 VPN"))

        val noVpn = T3TunnelService.classifyIntranetProbeFailure(
            host = "10.1.2.3",
            err = NoRouteToHostException("No route to host"),
            vpnActive = false
        )
        assertTrue(noVpn.needsIntranetVpn)
        assertTrue(noVpn.message.contains("先开启内网 VPN"))

        val refusedWithVpn = T3TunnelService.classifyIntranetProbeFailure(
            host = "10.1.2.3",
            err = ConnectException("Connection refused"),
            vpnActive = true
        )
        assertTrue(refusedWithVpn.needsIntranetVpn)
        assertTrue(refusedWithVpn.message.contains("互斥"))

        val publicHost = T3TunnelService.classifyIntranetProbeFailure(
            host = "relay.example.com",
            err = SocketTimeoutException("connect timed out"),
            vpnActive = false
        )
        assertFalse(publicHost.needsIntranetVpn)
    }

    @Test
    fun onDestroySnapshotReset_preservesErrorAndDisconnectedStates() {
        assertTrue(T3TunnelService.shouldResetSnapshotOnDestroy(TunnelPhase.CONNECTED))
        assertTrue(T3TunnelService.shouldResetSnapshotOnDestroy(TunnelPhase.CONNECTING))
        assertFalse(T3TunnelService.shouldResetSnapshotOnDestroy(TunnelPhase.ERROR))
        assertFalse(T3TunnelService.shouldResetSnapshotOnDestroy(TunnelPhase.DISCONNECTED))
    }

    @Test
    fun formatWaitForVpnStatus_explainsQuickTileAndAutoStopFlClash() {
        val afterStop = T3TunnelService.formatWaitForVpnStatus("10.1.2.3", "CorpVPN", autoStoppedFlClash = true)
        assertTrue(afterStop.contains("已自动关闭 FlClash"))
        assertTrue(afterStop.contains("CorpVPN"))
        assertTrue(afterStop.contains("右上下滑"))

        val withoutStop = T3TunnelService.formatWaitForVpnStatus("10.1.2.3", "CorpVPN", autoStoppedFlClash = false)
        assertTrue(withoutStop.contains("10.1.2.3"))
        assertFalse(withoutStop.contains("已自动关闭 FlClash"))
        assertTrue(withoutStop.contains("右上下滑"))
    }

    @Test
    fun reconnectBackoff_isStrictlyBoundedAndStopsAfterMaxAttempts() {
        assertNull(T3TunnelService.computeReconnectDelaySec(0))
        assertEquals(3L, T3TunnelService.computeReconnectDelaySec(1))
        assertEquals(6L, T3TunnelService.computeReconnectDelaySec(2))
        assertEquals(10L, T3TunnelService.computeReconnectDelaySec(3))
        assertEquals(15L, T3TunnelService.computeReconnectDelaySec(4))
        assertNull(T3TunnelService.computeReconnectDelaySec(T3TunnelService.MAX_RECONNECT_ATTEMPTS + 1))
        assertNull(T3TunnelService.computeReconnectDelaySec(99))
    }

    @Test
    fun shouldRetryReconnect_stopsImmediatelyOnAuthFailureAndAtLimit() {
        val timeoutErr = SocketTimeoutException("connect timed out")
        assertTrue(T3TunnelService.shouldRetryReconnect(1, timeoutErr))
        assertTrue(T3TunnelService.shouldRetryReconnect(T3TunnelService.MAX_RECONNECT_ATTEMPTS, timeoutErr))
        assertFalse(T3TunnelService.shouldRetryReconnect(T3TunnelService.MAX_RECONNECT_ATTEMPTS + 1, timeoutErr))

        assertTrue(T3TunnelService.isNonRetryableSshError(RuntimeException("Auth fail for methods 'publickey'")))
        assertTrue(T3TunnelService.isNonRetryableSshError(RuntimeException("USERAUTH fail")))
        assertTrue(T3TunnelService.isNonRetryableSshError(RuntimeException("invalid privatekey")))
        assertFalse(T3TunnelService.shouldRetryReconnect(1, RuntimeException("Auth fail")))
        assertFalse(T3TunnelService.isNonRetryableSshError(timeoutErr))
    }

    @Test
    fun shouldAcceptCommandSeq_rejectsStaleStartSupersededByStop() {
        assertTrue(T3TunnelService.shouldAcceptCommandSeq(intentSeq = 0L, latestSeq = 5L))
        assertTrue(T3TunnelService.shouldAcceptCommandSeq(intentSeq = 5L, latestSeq = 5L))
        assertTrue(T3TunnelService.shouldAcceptCommandSeq(intentSeq = 6L, latestSeq = 5L))
        assertFalse(T3TunnelService.shouldAcceptCommandSeq(intentSeq = 4L, latestSeq = 5L))
    }

    @Test
    fun looksLikeIntranetUnreachable_classifiesNetworkVsAuthAndPublicHosts() {
        assertTrue(T3TunnelService.looksLikeIntranetUnreachable("10.1.2.3", SocketTimeoutException("connect timed out")))
        assertTrue(T3TunnelService.looksLikeIntranetUnreachable("10.1.2.3", NoRouteToHostException("No route to host")))
        assertTrue(T3TunnelService.looksLikeIntranetUnreachable("10.1.2.3", ConnectException("Connection refused")))
        assertFalse(T3TunnelService.looksLikeIntranetUnreachable("10.1.2.3", RuntimeException("Auth fail")))
        assertFalse(T3TunnelService.looksLikeIntranetUnreachable("relay.example.com", SocketTimeoutException("connect timed out")))
        assertFalse(T3TunnelService.looksLikeIntranetUnreachable("10.1.2.3", null))
    }
}
