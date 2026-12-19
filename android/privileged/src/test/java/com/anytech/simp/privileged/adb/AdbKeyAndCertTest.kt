package com.anytech.simp.privileged.adb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import javax.crypto.KeyGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.SignatureException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

class AdbKeyAndCertTest {
    private class InMemoryKeyStore : AdbKeyStore {
        var blob: ByteArray? = null
        override fun put(bytes: ByteArray) {
            blob = bytes.copyOf()
        }
        override fun get(): ByteArray? = blob?.copyOf()
    }

    @Test
    fun adbPublicKeyStructEncodingMatchesAosp524ByteFormat() {
        val key = AdbKey.generateEphemeral("simp")
        val struct = AdbKey.encodeAdbPublicKeyStruct(key.publicKey)
        assertEquals(524, struct.size)

        val buf = ByteBuffer.wrap(struct).order(ByteOrder.LITTLE_ENDIAN)
        val modulusSizeWords = buf.int
        assertEquals(64, modulusSizeWords)
        val n0invSigned = buf.int
        val n0invUnsigned = BigInteger.valueOf(Integer.toUnsignedLong(n0invSigned))

        val modulusWords = ByteArray(256)
        buf.get(modulusWords)
        val rrWords = ByteArray(256)
        buf.get(rrWords)
        val exponent = buf.int
        assertEquals(65537, exponent)

        // Reconstruct little-endian modulus and verify it matches publicKey.modulus.
        val reconstructedModulus = Spake25519.fromLittleEndianUnsigned(modulusWords)
        assertEquals(key.publicKey.modulus, reconstructedModulus)

        // Verify AOSP libcrypto_utils Montgomery invariant: (1 + n * n0inv) mod 2^32 == 0.
        val r32 = BigInteger.ONE.shiftLeft(32)
        val check = BigInteger.ONE.add(key.publicKey.modulus.multiply(n0invUnsigned)).mod(r32)
        assertEquals(BigInteger.ZERO, check)

        // Verify rr == (2^2048)^2 mod n.
        val expectedRr = BigInteger.ONE.shiftLeft(2048).modPow(BigInteger.valueOf(2), key.publicKey.modulus)
        val reconstructedRr = Spake25519.fromLittleEndianUnsigned(rrWords)
        assertEquals(expectedRr, reconstructedRr)

        // Verify full payload format: "<base64(struct)> simp\0"
        val payloadStr = String(key.adbPublicKey, StandardCharsets.UTF_8)
        assertTrue(payloadStr.endsWith(" simp\u0000"))
        val b64Part = payloadStr.substringBefore(' ')
        assertArrayEquals(struct, Base64.getDecoder().decode(b64Part))
    }

    @Test
    fun selfSignedX509v3CertificateVerifiesAndSignsLegacySha1AuthToken() {
        val key = AdbKey.generateEphemeral("simp")
        val otherKey = AdbKey.generateEphemeral("other")
        val cert: X509Certificate = key.certificate

        assertEquals(3, cert.version)
        assertEquals("1.2.840.113549.1.1.11", cert.sigAlgOID)
        assertEquals(cert.issuerX500Principal, cert.subjectX500Principal)
        cert.checkValidity()
        cert.verify(key.publicKey)

        var rejectedWrongKey = false
        try {
            cert.verify(otherKey.publicKey)
        } catch (_: SignatureException) {
            rejectedWrongKey = true
        }
        assertTrue("Certificate verification must reject an unrelated RSA public key", rejectedWrongKey)

        // Verify AdbKey.sign(20-byte SHA-1 digest) matches standard SHA1withRSA over the original message.
        val message = "adb-auth-challenge".toByteArray(StandardCharsets.UTF_8)
        val sha1Token = MessageDigest.getInstance("SHA-1").digest(message)
        assertEquals(20, sha1Token.size)
        val adbSig = key.sign(sha1Token)
        assertEquals(256, adbSig.size)

        val verifier = Signature.getInstance("SHA1withRSA")
        verifier.initVerify(key.publicKey)
        verifier.update(message)
        assertTrue("AdbKey PKCS#1 v1.5 SHA-1 signature must verify under SHA1withRSA", verifier.verify(adbSig))
    }

    @Test
    fun encryptedKeyStorePersistenceReloadsSameKeyAndTlsHandshakePresentsClientCert() {
        val aesKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = InMemoryKeyStore()

        val first = AdbKey(store, "simp") { aesKey }
        assertNotNull(store.blob)
        val second = AdbKey(store, "simp") { aesKey }
        assertEquals(first.publicKey.modulus, second.publicKey.modulus)
        assertArrayEquals(first.adbPublicKey, second.adbPublicKey)

        // Tampered ciphertext must not crash; it regenerates a fresh RSA-2048 key cleanly.
        store.blob!![store.blob!!.size - 1] = (store.blob!![store.blob!!.size - 1].toInt() xor 0x55).toByte()
        val regenerated = AdbKey(store, "simp") { aesKey }
        assertTrue(regenerated.publicKey.modulus != first.publicKey.modulus)

        // Loopback mutual-TLS handshake using AdbKey.sslContext on both peers.
        val serverKey = AdbKey.generateEphemeral("adbd")
        val exec = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
                val serverFuture = exec.submit<X509Certificate> {
                    listener.accept().use { accepted ->
                        val sslServer = serverKey.sslContext.socketFactory
                            .createSocket(accepted, "127.0.0.1", accepted.port, true) as SSLSocket
                        sslServer.useClientMode = false
                        sslServer.needClientAuth = true
                        sslServer.startHandshake()
                        sslServer.session.peerCertificates.first() as X509Certificate
                    }
                }

                (first.sslContext.socketFactory.createSocket("127.0.0.1", listener.localPort) as SSLSocket).use { client ->
                    client.useClientMode = true
                    client.startHandshake()
                    val presentedServerCert = client.session.peerCertificates.first() as X509Certificate
                    presentedServerCert.verify(serverKey.publicKey)
                }

                val presentedClientCert = serverFuture.get(5, TimeUnit.SECONDS)
                presentedClientCert.verify(first.publicKey)
            }
        } finally {
            exec.shutdownNow()
        }
    }
}
