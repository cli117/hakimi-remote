package com.hakimi.remote

import com.jcraft.jsch.JSch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyGenUtilTest {

    @Test
    fun generateAndReloadEd25519WithBouncyCastle() {
        val kp = KeyGenUtil.generateEd25519("hakimi-android-test")
        assertTrue(kp.privateKeyPem.startsWith("-----BEGIN OPENSSH PRIVATE KEY-----"))
        assertTrue(kp.publicKeyOpenSsh.startsWith("ssh-ed25519 "))
        assertTrue(kp.publicKeyOpenSsh.endsWith(" hakimi-android-test"))
        assertTrue(kp.fingerprint.isNotBlank())

        // Verify BC overrides are active
        assertEquals("com.jcraft.jsch.bc.SignatureEd25519", JSch.getConfig("ssh-ed25519"))
        assertEquals("com.jcraft.jsch.bc.KeyPairGenEdDSA", JSch.getConfig("keypairgen.eddsa"))
        assertEquals("com.jcraft.jsch.bc.KeyPairGenEdDSA", JSch.getConfig("keypairgen_fromprivate.eddsa"))
        assertEquals("com.jcraft.jsch.bc.XDH", JSch.getConfig("xdh"))

        // Verify reloading private key yields identical key body and fingerprint
        val (reloadedPub, reloadedFp) = KeyGenUtil.inspectPrivateKey(kp.privateKeyPem)
        val origKeyPart = kp.publicKeyOpenSsh.split(" ").take(2).joinToString(" ")
        val reloadedKeyPart = reloadedPub.split(" ").take(2).joinToString(" ")
        assertEquals(origKeyPart, reloadedKeyPart)
        assertEquals(kp.fingerprint, reloadedFp)

        // Verify JSch accepts the identity cleanly and can sign with Ed25519
        val jsch = JSch()
        jsch.addIdentity("hakimi-key", kp.privateKeyPem.toByteArray(Charsets.UTF_8), null, null)
        assertEquals(1, jsch.identityNames.size)

        val loadedKp = com.jcraft.jsch.KeyPair.load(jsch, kp.privateKeyPem.toByteArray(Charsets.UTF_8), null)
        try {
            val sig = loadedKp.getSignature("hakimi-auth-challenge".toByteArray(Charsets.UTF_8), "ssh-ed25519")
            assertTrue(sig != null && sig.size > 32)
        } finally {
            loadedKp.dispose()
        }
    }
}
