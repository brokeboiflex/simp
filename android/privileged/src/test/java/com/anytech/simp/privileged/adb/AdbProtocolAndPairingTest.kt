package com.anytech.simp.privileged.adb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.Signature
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

class AdbProtocolAndPairingTest {
    @Test
    fun adbMessageFramingAndChecksumValidation() {
        val msg = AdbMessage(AdbProtocol.A_OPEN, 1, 0, "shell:id")
        assertTrue(msg.validate())
        val wire = msg.toByteArray()
        assertEquals(AdbMessage.HEADER_LENGTH + "shell:id\u0000".length, wire.size)

        val buf = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(AdbProtocol.A_OPEN, buf.int)
        assertEquals(1, buf.int)
        assertEquals(0, buf.int)
        val len = buf.int
        val checksum = buf.int
        val magic = buf.int
        val data = ByteArray(len).also { buf.get(it) }
        val decoded = AdbMessage(AdbProtocol.A_OPEN, 1, 0, len, checksum, magic, data)
        assertEquals(msg, decoded)

        // Bad magic, bad checksum, and oversized payload must fail validation.
        assertFalse(AdbMessage(AdbProtocol.A_OPEN, 1, 0, len, checksum, 0, data).validate())
        assertFalse(AdbMessage(AdbProtocol.A_OPEN, 1, 0, len, checksum + 1, magic, data).validate())
        assertFalse(AdbMessage(AdbProtocol.A_OPEN, 1, 0, AdbProtocol.MAX_ACCEPTABLE_PAYLOAD + 1, 0, magic, null).validate())
    }

    @Test
    fun hkdfSha256MatchesRfc5869VectorAndPairingExchangeRoundTripsPeerInfo() {
        // RFC 5869 Appendix A.1 Test Case 1
        val ikm = ByteArray(22) { 0x0b }
        val salt = ByteArray(13) { it.toByte() }
        val info = ByteArray(10) { (0xf0 + it).toByte() }
        val okm = AdbPairingCrypto.hkdfSha256(ikm = ikm, salt = salt, info = info, outLen = 42)
        val expectedOkm = Spake25519.hexToBytes(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
        )
        assertArrayEquals(expectedOkm, okm)

        // Packet header bounds checks
        val hdr = AdbPairingCrypto.PairingPacketHeader(1, AdbPairingCrypto.PACKET_TYPE_SPAKE2_MSG, 32)
        assertEquals(hdr, AdbPairingCrypto.PairingPacketHeader.decode(hdr.encode()))
        assertNull(AdbPairingCrypto.PairingPacketHeader(2, AdbPairingCrypto.PACKET_TYPE_SPAKE2_MSG, 32).let {
            AdbPairingCrypto.PairingPacketHeader.decode(it.encode())
        })
        assertNull(
            AdbPairingCrypto.PairingPacketHeader(
                1,
                AdbPairingCrypto.PACKET_TYPE_PEER_INFO,
                AdbPairingCrypto.MAX_PAYLOAD_SIZE + 1,
            ).let { AdbPairingCrypto.PairingPacketHeader.decode(it.encode()) },
        )

        // Full SPAKE2 + HKDF + AES-128-GCM PeerInfo exchange over piped streams
        val clientKey = AdbKey.generateEphemeral("simp-client")
        val serverGuidPayload = "adb-device-guid\u0000".toByteArray(StandardCharsets.UTF_8)
        val exportedTlsMaterial = ByteArray(64) { (it * 13 + 7).toByte() }
        val goodPassword = "739204".toByteArray(StandardCharsets.UTF_8) + exportedTlsMaterial

        val exec = Executors.newSingleThreadExecutor()
        try {
            val cToSOut = PipedOutputStream()
            val cToSIn = PipedInputStream(cToSOut, 32_768)
            val sToCOut = PipedOutputStream()
            val sToCIn = PipedInputStream(sToCOut, 32_768)

            val serverFuture = exec.submit<AdbPairingCrypto.PeerInfo> {
                AdbPairingCrypto.exchangeOverStreams(
                    input = DataInputStream(cToSIn),
                    output = DataOutputStream(sToCOut),
                    passwordMaterial = goodPassword,
                    adbPublicKeyPayload = serverGuidPayload,
                    isClient = false,
                )
            }

            val clientReceived = AdbPairingCrypto.exchangeOverStreams(
                input = DataInputStream(sToCIn),
                output = DataOutputStream(cToSOut),
                passwordMaterial = goodPassword,
                adbPublicKeyPayload = clientKey.adbPublicKey,
                isClient = true,
            )
            val serverReceived = serverFuture.get(5, TimeUnit.SECONDS)

            assertEquals(AdbPairingCrypto.PEER_INFO_TYPE_RSA_PUB_KEY, clientReceived.type)
            assertArrayEquals(
                serverGuidPayload,
                clientReceived.data.copyOfRange(0, serverGuidPayload.size),
            )
            assertArrayEquals(
                clientKey.adbPublicKey,
                serverReceived.data.copyOfRange(0, clientKey.adbPublicKey.size),
            )

            // Wrong pairing code must fail with AdbInvalidPairingCodeException
            val badCToSOut = PipedOutputStream()
            val badCToSIn = PipedInputStream(badCToSOut, 32_768)
            val badSToCOut = PipedOutputStream()
            val badSToCIn = PipedInputStream(badSToCOut, 32_768)

            val badServer = exec.submit {
                try {
                    AdbPairingCrypto.exchangeOverStreams(
                        input = DataInputStream(badCToSIn),
                        output = DataOutputStream(badSToCOut),
                        passwordMaterial = goodPassword,
                        adbPublicKeyPayload = serverGuidPayload,
                        isClient = false,
                    )
                } catch (_: AdbInvalidPairingCodeException) {
                    // expected
                }
            }

            var threwInvalidCode = false
            try {
                val wrongPassword = "000000".toByteArray(StandardCharsets.UTF_8) + exportedTlsMaterial
                AdbPairingCrypto.exchangeOverStreams(
                    input = DataInputStream(badSToCIn),
                    output = DataOutputStream(badCToSOut),
                    passwordMaterial = wrongPassword,
                    adbPublicKeyPayload = clientKey.adbPublicKey,
                    isClient = true,
                )
            } catch (_: AdbInvalidPairingCodeException) {
                threwInvalidCode = true
            }
            badServer.get(5, TimeUnit.SECONDS)
            assertTrue("Mismatched pairing code must throw AdbInvalidPairingCodeException", threwInvalidCode)
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun loopbackAdbClientCompletesStlsAndLegacyAuthAndRunsShellCommand() {
        val clientKey = AdbKey.generateEphemeral("simp")
        val serverKey = AdbKey.generateEphemeral("adbd")
        val exec = Executors.newCachedThreadPool()
        try {
            // 1. Wireless-ADB A_STLS TLS upgrade + shell: command round-trip
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                val serverTask = exec.submit<String> {
                    server.accept().use { sock ->
                        val rawIn = DataInputStream(sock.getInputStream())
                        val rawOut = DataOutputStream(sock.getOutputStream())
                        val cnxn = readFrame(rawIn)
                        assertEquals(AdbProtocol.A_CNXN, cnxn.command)

                        writeFrame(rawOut, AdbMessage(AdbProtocol.A_STLS, AdbProtocol.A_STLS_VERSION, 0, null as ByteArray?))
                        val clientStls = readFrame(rawIn)
                        assertEquals(AdbProtocol.A_STLS, clientStls.command)

                        val tls = serverKey.sslContext.socketFactory
                            .createSocket(sock, "127.0.0.1", sock.port, true) as SSLSocket
                        tls.useClientMode = false
                        tls.needClientAuth = true
                        tls.startHandshake()

                        val tlsIn = DataInputStream(tls.inputStream)
                        val tlsOut = DataOutputStream(tls.outputStream)
                        writeFrame(tlsOut, AdbMessage(AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, AdbProtocol.A_MAXDATA, "device::"))

                        val open = readFrame(tlsIn)
                        assertEquals(AdbProtocol.A_OPEN, open.command)
                        val openBytes = requireNotNull(open.data)
                        val spec = String(openBytes, 0, openBytes.size - 1, StandardCharsets.UTF_8)

                        val remoteId = 42
                        writeFrame(tlsOut, AdbMessage(AdbProtocol.A_OKAY, remoteId, open.arg0, null as ByteArray?))
                        writeFrame(
                            tlsOut,
                            AdbMessage(
                                AdbProtocol.A_WRTE,
                                remoteId,
                                open.arg0,
                                "SIMP_BROKER_SPAWNED\n".toByteArray(StandardCharsets.UTF_8),
                            ),
                        )
                        val ack = readFrame(tlsIn)
                        assertEquals(AdbProtocol.A_OKAY, ack.command)

                        writeFrame(tlsOut, AdbMessage(AdbProtocol.A_CLSE, remoteId, open.arg0, null as ByteArray?))
                        val clseAck = readFrame(tlsIn)
                        assertEquals(AdbProtocol.A_CLSE, clseAck.command)
                        spec
                    }
                }

                val output = AdbClient(
                    host = "127.0.0.1",
                    port = server.localPort,
                    key = clientKey,
                    allowTlsBelowApi29ForTest = true,
                ).use { client ->
                    client.connect()
                    client.runShellCommand("echo SIMP_BROKER_SPAWNED")
                }
                assertEquals("SIMP_BROKER_SPAWNED\n", output)
                assertEquals("shell:echo SIMP_BROKER_SPAWNED", serverTask.get(5, TimeUnit.SECONDS))
            }

            // 2. Legacy A_AUTH (token -> RSA signature verification -> A_CNXN)
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                val token = ByteArray(20) { (it + 1).toByte() }
                val serverTask = exec.submit<Boolean> {
                    server.accept().use { sock ->
                        val din = DataInputStream(sock.getInputStream())
                        val dout = DataOutputStream(sock.getOutputStream())
                        assertEquals(AdbProtocol.A_CNXN, readFrame(din).command)
                        writeFrame(dout, AdbMessage(AdbProtocol.A_AUTH, AdbProtocol.ADB_AUTH_TOKEN, 0, token))

                        val sigMsg = readFrame(din)
                        assertEquals(AdbProtocol.A_AUTH, sigMsg.command)
                        assertEquals(AdbProtocol.ADB_AUTH_SIGNATURE, sigMsg.arg0)
                        assertNotNull(sigMsg.data)

                        // Verify PKCS#1 v1.5 DigestInfo SHA-1 signature via NONEwithRSA
                        val expectedDigestInfo = byteArrayOf(
                            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
                        ) + token
                        val verifier = Signature.getInstance("NONEwithRSA").apply {
                            initVerify(clientKey.publicKey)
                            update(expectedDigestInfo)
                        }
                        assertTrue(verifier.verify(sigMsg.data))

                        writeFrame(dout, AdbMessage(AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, AdbProtocol.A_MAXDATA, "device::"))
                        val open = readFrame(din)
                        writeFrame(dout, AdbMessage(AdbProtocol.A_OKAY, 7, open.arg0, null as ByteArray?))
                        writeFrame(dout, AdbMessage(AdbProtocol.A_WRTE, 7, open.arg0, "uid=2000(shell)".toByteArray()))
                        readFrame(din)
                        writeFrame(dout, AdbMessage(AdbProtocol.A_CLSE, 7, open.arg0, null as ByteArray?))
                        readFrame(din)
                        true
                    }
                }

                val out = AdbClient("127.0.0.1", server.localPort, clientKey).use { client ->
                    client.connect()
                    client.runShellCommand("id")
                }
                assertEquals("uid=2000(shell)", out)
                assertTrue(serverTask.get(5, TimeUnit.SECONDS))
            }
        } finally {
            exec.shutdownNow()
        }
    }

    private fun writeFrame(out: DataOutputStream, msg: AdbMessage) {
        out.write(msg.toByteArray())
        out.flush()
    }

    private fun readFrame(input: DataInputStream): AdbMessage {
        val header = ByteArray(AdbMessage.HEADER_LENGTH)
        input.readFully(header)
        val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val command = buf.int
        val arg0 = buf.int
        val arg1 = buf.int
        val len = buf.int
        val checksum = buf.int
        val magic = buf.int
        val payload = if (len > 0) ByteArray(len).also { input.readFully(it) } else null
        return AdbMessage(command, arg0, arg1, len, checksum, magic, payload).also { it.validateOrThrow() }
    }
}
