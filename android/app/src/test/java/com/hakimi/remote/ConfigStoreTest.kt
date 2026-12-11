package com.hakimi.remote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigStoreTest {

    @Test
    fun directConfigIsReadyOnlyWhenKeyHostAndUserPresent() {
        val empty = TunnelConfig()
        assertFalse(empty.isReadyForAutoConnect())

        val missingKey = TunnelConfig(
            useJumpHost = false,
            targetHost = "192.168.1.10",
            targetUser = "alice"
        )
        assertFalse(missingKey.isReadyForAutoConnect())

        val readyDirect = missingKey.copy(privateKeyPem = "-----BEGIN OPENSSH PRIVATE KEY-----")
        assertTrue(readyDirect.isReadyForAutoConnect())
    }

    @Test
    fun jumpHostConfigRequiresJumpHostAndJumpUser() {
        val incompleteJump = TunnelConfig(
            useJumpHost = true,
            jumpHost = "10.0.0.10",
            jumpUser = "",
            targetHost = "127.0.0.1",
            targetPort = 2222,
            targetUser = "bob",
            privateKeyPem = "-----BEGIN OPENSSH PRIVATE KEY-----"
        )
        assertFalse(incompleteJump.isReadyForAutoConnect())

        val readyJump = incompleteJump.copy(jumpUser = "jumpuser")
        assertTrue(readyJump.isReadyForAutoConnect())
    }
}
