package com.hakimi.remote

import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.util.OpenSSHPrivateKeyUtil
import org.bouncycastle.crypto.util.OpenSSHPublicKeyUtil
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.util.encoders.Base64
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.security.Security

object KeyGenUtil {
    @Volatile
    private var cryptoReady = false

    fun ensureBouncyCastleAndJsch() {
        if (cryptoReady) return
        synchronized(this) {
            if (cryptoReady) return
            try {
                Security.removeProvider("BC")
                Security.addProvider(BouncyCastleProvider())
            } catch (_: Throwable) {
            }
            // Prefer mwiede/jsch BouncyCastle implementations on Android (Conscrypt may lack EdDSA/XDH)
            val bcOverrides = mapOf(
                "ssh-ed25519" to "com.jcraft.jsch.bc.SignatureEd25519",
                "ssh-ed448" to "com.jcraft.jsch.bc.SignatureEd448",
                "keypairgen.eddsa" to "com.jcraft.jsch.bc.KeyPairGenEdDSA",
                "keypairgen_fromprivate.eddsa" to "com.jcraft.jsch.bc.KeyPairGenEdDSA",
                "xdh" to "com.jcraft.jsch.bc.XDH",
                "chacha20-poly1305@openssh.com" to "com.jcraft.jsch.bc.ChaCha20Poly1305"
            )
            for ((key, className) in bcOverrides) {
                try {
                    Class.forName(className)
                    JSch.setConfig(key, className)
                } catch (_: Throwable) {
                }
            }
            cryptoReady = true
        }
    }

    data class GeneratedKeyPair(
        val privateKeyPem: String,
        val publicKeyOpenSsh: String,
        val fingerprint: String
    )

    fun generateEd25519(comment: String = "hakimi-android"): GeneratedKeyPair {
        ensureBouncyCastleAndJsch()
        val privParams = Ed25519PrivateKeyParameters(SecureRandom())
        val pubParams = privParams.generatePublicKey()
        val privEncoded = OpenSSHPrivateKeyUtil.encodePrivateKey(privParams)
        val pubEncoded = OpenSSHPublicKeyUtil.encodePublicKey(pubParams)

        val b64Priv = Base64.toBase64String(privEncoded).chunked(70).joinToString("\n")
        val privateKeyPem = "-----BEGIN OPENSSH PRIVATE KEY-----\n$b64Priv\n-----END OPENSSH PRIVATE KEY-----"
        val publicKeyOpenSsh = "ssh-ed25519 ${Base64.toBase64String(pubEncoded)} $comment"

        // Cross-verify with JSch loader and obtain standard SHA-256 fingerprint
        val (_, fp) = inspectPrivateKey(privateKeyPem)
        return GeneratedKeyPair(
            privateKeyPem = privateKeyPem,
            publicKeyOpenSsh = publicKeyOpenSsh,
            fingerprint = fp
        )
    }

    fun inspectPrivateKey(privateKeyPem: String, passphrase: String = ""): Pair<String, String> {
        ensureBouncyCastleAndJsch()
        val jsch = JSch()
        val kp = KeyPair.load(jsch, privateKeyPem.trim().toByteArray(Charsets.UTF_8), null)
        try {
            if (kp.isEncrypted) {
                if (passphrase.isEmpty() || !kp.decrypt(passphrase)) {
                    throw IllegalArgumentException("私钥已加密，请提供正确的 Passphrase")
                }
            }
            val pubOut = ByteArrayOutputStream()
            kp.writePublicKey(pubOut, "hakimi-android")
            val pubStr = pubOut.toString("UTF-8").trim()
            val fp = kp.fingerPrint ?: ""
            return Pair(pubStr, fp)
        } finally {
            kp.dispose()
        }
    }
}
