package com.anytech.simp.privileged.adb

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal class AdbInvalidPairingCodeException : IOException("Invalid Wireless Debugging pairing code")

/**
 * Pure-JVM implementation of AOSP `adbd` pairing cryptography and packet framing
 * (`SPAKE2` -> `HKDF-SHA256` -> `AES-128-GCM` `PeerInfo` exchange).
 */
internal object AdbPairingCrypto {
    const val PAIRING_PACKET_HEADER_SIZE = 6
    const val CURRENT_HEADER_VERSION: Byte = 1
    const val MAX_PEER_INFO_SIZE = 8192
    const val MAX_PAYLOAD_SIZE = MAX_PEER_INFO_SIZE * 2
    const val EXPORTED_KEY_LABEL = "adb-label\u0000"
    const val EXPORTED_KEY_SIZE = 64

    const val PACKET_TYPE_SPAKE2_MSG: Byte = 0
    const val PACKET_TYPE_PEER_INFO: Byte = 1
    const val PEER_INFO_TYPE_RSA_PUB_KEY: Byte = 0

    // Note: in AOSP / Shizuku adb_pairing.cpp, sizeof("adb pair client") == 16 (includes trailing NUL).
    val CLIENT_NAME: ByteArray = "adb pair client\u0000".toByteArray(StandardCharsets.US_ASCII)
    val SERVER_NAME: ByteArray = "adb pair server\u0000".toByteArray(StandardCharsets.US_ASCII)

    // In adb_pairing.cpp: sizeof(info) - 1 == 32 (NO trailing NUL).
    private val HKDF_INFO: ByteArray = "adb pairing_auth aes-128-gcm key".toByteArray(StandardCharsets.US_ASCII)
    private const val AES_KEY_BYTES = 16
    private const val GCM_NONCE_BYTES = 12
    private const val GCM_TAG_BITS = 128

    internal data class PairingPacketHeader(
        val version: Byte,
        val type: Byte,
        val payloadSize: Int,
    ) {
        fun encode(): ByteArray = ByteBuffer.allocate(PAIRING_PACKET_HEADER_SIZE)
            .order(ByteOrder.BIG_ENDIAN)
            .put(version)
            .put(type)
            .putInt(payloadSize)
            .array()

        companion object {
            fun decode(bytes: ByteArray): PairingPacketHeader? {
                if (bytes.size != PAIRING_PACKET_HEADER_SIZE) return null
                val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
                val version = buf.get()
                val type = buf.get()
                val payload = buf.int
                if (version != CURRENT_HEADER_VERSION) return null
                if (type != PACKET_TYPE_SPAKE2_MSG && type != PACKET_TYPE_PEER_INFO) return null
                if (payload <= 0 || payload > MAX_PAYLOAD_SIZE) return null
                return PairingPacketHeader(version, type, payload)
            }
        }
    }

    internal data class PeerInfo(
        val type: Byte,
        val data: ByteArray,
    ) {
        fun encode(): ByteArray {
            val out = ByteArray(MAX_PEER_INFO_SIZE)
            out[0] = type
            data.copyInto(out, destinationOffset = 1, startIndex = 0, endIndex = minOf(data.size, MAX_PEER_INFO_SIZE - 1))
            return out
        }

        companion object {
            fun decode(bytes: ByteArray): PeerInfo? {
                if (bytes.size != MAX_PEER_INFO_SIZE) return null
                return PeerInfo(bytes[0], bytes.copyOfRange(1, MAX_PEER_INFO_SIZE))
            }
        }
    }

    /** RFC 5869 HKDF-SHA256 extract-and-expand. */
    internal fun hkdfSha256(
        ikm: ByteArray,
        salt: ByteArray? = null,
        info: ByteArray = HKDF_INFO,
        outLen: Int = AES_KEY_BYTES,
    ): ByteArray {
        require(outLen in 1..(255 * 32)) { "Invalid HKDF output length: $outLen" }
        val actualSalt = if (salt == null || salt.isEmpty()) ByteArray(32) else salt
        val extractMac = Mac.getInstance("HmacSHA256")
        extractMac.init(SecretKeySpec(actualSalt, "HmacSHA256"))
        val prk = extractMac.doFinal(ikm)

        val expandMac = Mac.getInstance("HmacSHA256")
        expandMac.init(SecretKeySpec(prk, "HmacSHA256"))

        val okm = ByteArray(outLen)
        var prev = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < outLen) {
            expandMac.reset()
            expandMac.update(prev)
            expandMac.update(info)
            expandMac.update(counter.toByte())
            prev = expandMac.doFinal()
            val copyLen = minOf(prev.size, outLen - offset)
            prev.copyInto(okm, destinationOffset = offset, startIndex = 0, endIndex = copyLen)
            offset += copyLen
            counter++
        }
        return okm
    }

    internal class PairingSession(
        isClient: Boolean,
        passwordMaterial: ByteArray,
    ) {
        private val spake = Spake25519(
            role = if (isClient) Spake25519.Role.ALICE else Spake25519.Role.BOB,
            myName = if (isClient) CLIENT_NAME else SERVER_NAME,
            theirName = if (isClient) SERVER_NAME else CLIENT_NAME,
        )
        val ourMessage: ByteArray = spake.generateMessage(passwordMaterial)

        private var aesKey: SecretKeySpec? = null
        private var encSequence: Long = 0L
        private var decSequence: Long = 0L

        fun initCipher(theirMessage: ByteArray): Boolean {
            val sharedSecret = spake.processMessage(theirMessage) ?: return false
            val derivedKey = hkdfSha256(ikm = sharedSecret, salt = null, info = HKDF_INFO, outLen = AES_KEY_BYTES)
            aesKey = SecretKeySpec(derivedKey, "AES")
            return true
        }

        fun encrypt(plaintext: ByteArray): ByteArray? {
            val key = aesKey ?: return null
            return try {
                val nonce = buildSequenceNonce(encSequence)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
                val out = cipher.doFinal(plaintext)
                encSequence++
                out
            } catch (_: Exception) {
                null
            }
        }

        fun decrypt(ciphertext: ByteArray): ByteArray? {
            val key = aesKey ?: return null
            return try {
                val nonce = buildSequenceNonce(decSequence)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, nonce))
                val out = cipher.doFinal(ciphertext)
                decSequence++
                out
            } catch (_: Exception) {
                null
            }
        }

        private fun buildSequenceNonce(seq: Long): ByteArray {
            val nonce = ByteArray(GCM_NONCE_BYTES)
            ByteBuffer.wrap(nonce).order(ByteOrder.LITTLE_ENDIAN).putLong(seq)
            return nonce
        }
    }

    /**
     * Runs the SPAKE2 + encrypted PeerInfo pairing exchange over an established stream.
     * Returns the decrypted server [PeerInfo] on success, or throws [AdbInvalidPairingCodeException]
     * if peer authentication fails.
     */
    internal fun exchangeOverStreams(
        input: DataInputStream,
        output: DataOutputStream,
        passwordMaterial: ByteArray,
        adbPublicKeyPayload: ByteArray,
        isClient: Boolean = true,
    ): PeerInfo {
        val session = PairingSession(isClient = isClient, passwordMaterial = passwordMaterial)

        // 1. Exchange 32-byte SPAKE2 messages
        writePacket(output, PACKET_TYPE_SPAKE2_MSG, session.ourMessage)
        val (spakeHeader, theirSpakeMsg) = readPacket(input)
        if (spakeHeader.type != PACKET_TYPE_SPAKE2_MSG) {
            throw IOException("Expected SPAKE2_MSG packet, got type=${spakeHeader.type}")
        }
        if (!session.initCipher(theirSpakeMsg)) {
            throw AdbInvalidPairingCodeException()
        }

        // 2. Exchange AES-128-GCM encrypted 8192-byte PeerInfo structs
        val ourPeerBytes = PeerInfo(PEER_INFO_TYPE_RSA_PUB_KEY, adbPublicKeyPayload).encode()
        val encryptedOurPeer = session.encrypt(ourPeerBytes)
            ?: throw IOException("Failed to encrypt PeerInfo")
        writePacket(output, PACKET_TYPE_PEER_INFO, encryptedOurPeer)

        val (peerHeader, encryptedTheirPeer) = readPacket(input)
        if (peerHeader.type != PACKET_TYPE_PEER_INFO) {
            throw IOException("Expected PEER_INFO packet, got type=${peerHeader.type}")
        }
        val decryptedTheirPeer = session.decrypt(encryptedTheirPeer)
            ?: throw AdbInvalidPairingCodeException()
        return PeerInfo.decode(decryptedTheirPeer)
            ?: throw IOException("Invalid PeerInfo payload length: ${decryptedTheirPeer.size}")
    }

    private fun writePacket(output: DataOutputStream, type: Byte, payload: ByteArray) {
        val header = PairingPacketHeader(CURRENT_HEADER_VERSION, type, payload.size)
        output.write(header.encode())
        output.write(payload)
        output.flush()
    }

    private fun readPacket(input: DataInputStream): Pair<PairingPacketHeader, ByteArray> {
        val headerBytes = ByteArray(PAIRING_PACKET_HEADER_SIZE)
        input.readFully(headerBytes)
        val header = PairingPacketHeader.decode(headerBytes)
            ?: throw IOException("Malformed pairing packet header")
        val payload = ByteArray(header.payloadSize)
        input.readFully(payload)
        return header to payload
    }
}
