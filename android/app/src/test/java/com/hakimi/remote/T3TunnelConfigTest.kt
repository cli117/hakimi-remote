package com.hakimi.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
