package com.anytech.simp.providers.voice
import com.anytech.simp.providers.voice.vendor.rtp.*
import org.junit.Test
import org.junit.Assert.*

class MediaContractTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun keys() = SrtpKeys(SrtpCryptoSuite.AES_CM_128_HMAC_SHA1_80, hex("e1f97a0d3e018be0d64fa32c06de4139"), hex("0ec675ad498afeebb6960b3aabe6"))
    @Test fun srtpMatchesIndependentLibsrtpVector() {
        // https://github.com/cisco/libsrtp/blob/main/test/srtp_driver.c srtp_validate
        val plain = hex("800f1234decafbadcafebabe" + "ab".repeat(16))
        val encrypted = hex("800f1234decafbadcafebabe4e55dc4ce79978d88ca4d215949d2402b78d6acc99ea179b8dbb")
        assertArrayEquals(encrypted, SrtpContext(keys()).protect(plain))
        val receiver = SrtpContext(keys())
        assertArrayEquals(plain, receiver.unprotect(encrypted))
        assertNull(receiver.unprotect(encrypted))
        val tampered = encrypted.copyOf(); tampered[15] = (tampered[15].toInt() xor 1).toByte()
        assertNull(SrtpContext(keys()).unprotect(tampered))
    }
    @Test fun srtpHandlesSequenceRolloverAndRejectsOldReplay() {
        val sender = SrtpContext(keys()); val receiver = SrtpContext(keys())
        var first: ByteArray? = null
        for (seq in listOf(65534, 65535, 0, 1)) {
            val plain = RtpPacket(8, seq, 160L, 7L, byteArrayOf(1,2,3)).encode()
            val packet = sender.protect(plain)!!
            if (first == null) first = packet
            assertArrayEquals(plain, receiver.unprotect(packet))
        }
        assertNull(receiver.unprotect(first!!))
    }
    @Test fun authenticatesClearRtpExtensionsAndRejectsTruncation() {
        val plain = hex("91080001000000010000000200000003bede000112345678d555")
        val encrypted = SrtpContext(keys()).protect(plain)!!
        assertArrayEquals(plain.copyOfRange(0,24), encrypted.copyOfRange(0,24))
        assertArrayEquals(plain, SrtpContext(keys()).unprotect(encrypted))
        assertArrayEquals(hex("d555"), RtpPacket.decode(plain)!!.payload)
        assertNull(SrtpContext(keys()).protect(plain.copyOf(20)))
        assertNull(RtpPacket.decode(plain.copyOf(20)))
    }
    @Test fun g711ALawDecoderMatchesIndependentFfmpegValues() {
        // All 256 G.711 codes decoded independently with FFmpeg pcm_alaw to
        // s16le, mono 8 kHz. Includes signs, quiet samples and every segment.
        val expected = hex(
            "80ea80eb80e880e980ee80ef80ec80ed80e280e380e080e180e680e780e480e540f5c0f540f4c0f440f7c0f740f6c0f640f1c0f140f0c0f040f3c0f340f2c0f2" +
            "00aa00ae00a200a600ba00be00b200b6008a008e00820086009a009e0092009600d500d700d100d300dd00df00d900db00c500c700c100c300cd00cf00c900cb" +
            "a8feb8fe88fe98fee8fef8fec8fed8fe28fe38fe08fe18fe68fe78fe48fe58fea8ffb8ff88ff98ffe8fff8ffc8ffd8ff28ff38ff08ff18ff68ff78ff48ff58ff" +
            "a0fae0fa20fa60faa0fbe0fb20fb60fba0f8e0f820f860f8a0f9e0f920f960f950fd70fd10fd30fdd0fdf0fd90fdb0fd50fc70fc10fc30fcd0fcf0fc90fcb0fc" +
            "80158014801780168011801080138012801d801c801f801e80198018801b801ac00a400ac00b400bc0084008c0094009c00e400ec00f400fc00c400cc00d400d" +
            "00560052005e005a00460042004e004a00760072007e007a00660062006e006a002b0029002f002d0023002100270025003b0039003f003d0033003100370035" +
            "58014801780168011801080138012801d801c801f801e80198018801b801a80158004800780068001800080038002800d800c800f800e80098008800b800a800" +
            "60052005e005a00560042004e004a00460072007e007a00760062006e006a006b0029002f002d0023002100270025002b0039003f003d0033003100370035003"
        )
        assertArrayEquals(expected, PcmaCodec.decode8k(ByteArray(256) { it.toByte() }))
    }
    @Test fun g711MuLawKnownSamples() {
        assertArrayEquals(hex("ffff7e8000"), Pcmu.encode(hex("00000100f8ff7d7d8382")))
        assertArrayEquals(hex("00000000f8ff7c7d8482"), Pcmu.decode(hex("ffff7e8000")))
    }

    @Test fun rawAudioEnforces10sInitialConsumerAttachTimeout30sIdleTimeoutAndGracefulWsClose() {
        val t0 = 1_000_000_000L
        // Unattached raw audio times out right after 10s when receivedFrames == 0.
        assertNull(CallMedia.checkRawOrRemoteTimeout(true, rawMode = true, receivedFrames = 0, attachedAtNs = t0, lastAudioNs = t0, nowNs = t0 + 9_900_000_000L))
        assertEquals(
            "No audio consumer attached within 10 seconds",
            CallMedia.checkRawOrRemoteTimeout(true, rawMode = true, receivedFrames = 0, attachedAtNs = t0, lastAudioNs = t0, nowNs = t0 + 10_000_000_001L),
        )
        // Once at least 1 remote PCM frame has arrived, the 30s mid-call remote audio timeout applies.
        assertNull(CallMedia.checkRawOrRemoteTimeout(true, rawMode = true, receivedFrames = 1, attachedAtNs = t0, lastAudioNs = t0, nowNs = t0 + 25_000_000_000L))
        assertEquals(
            "No remote audio for 30 seconds",
            CallMedia.checkRawOrRemoteTimeout(true, rawMode = true, receivedFrames = 1, attachedAtNs = t0, lastAudioNs = t0, nowNs = t0 + 30_000_000_001L),
        )

        val events = ArrayList<String>()
        val fakeWs = java.lang.reflect.Proxy.newProxyInstance(
            okhttp3.WebSocket::class.java.classLoader,
            arrayOf(okhttp3.WebSocket::class.java),
        ) { _, method, args ->
            when (method.name) {
                "close" -> {
                    events.add("close:${args[0]}:${args[1]}")
                    true
                }
                "cancel" -> {
                    events.add("cancel")
                    null
                }
                else -> null
            }
        } as okhttp3.WebSocket
        CallMedia.closeWebSocketGracefully(fakeWs, cancelDelayMs = 0L)
        assertEquals(listOf("close:1000:Call ended", "cancel"), events)
    }
}
