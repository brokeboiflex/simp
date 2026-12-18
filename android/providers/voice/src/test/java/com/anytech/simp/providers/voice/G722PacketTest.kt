package com.anytech.simp.providers.voice

import com.anytech.simp.providers.voice.vendor.rtp.G722Codec
import org.junit.Assert.*
import org.junit.Test

class G722PacketTest {
    private fun fixture(name: String) = requireNotNull(javaClass.getResourceAsStream("/g722/$name"))
        .use { it.readBytes() }

    @Test fun queuedPacketsKeepTheirAudioWhenLaterPacketsAreDecoded() {
        val encoded = fixture("three-tones.g722")
        val decoder = G722Codec()
        // The playback queue can retain several packets before consuming any.
        // Expected PCM comes from FFmpeg, not from this decoder's own output.
        val queued = (encoded.indices step 160).map { offset ->
            decoder.decodeToBytes(encoded.copyOfRange(offset, offset + 160))
        }
        assertArrayEquals(fixture("three-tones.pcm"), queued.fold(byteArrayOf()) { a, b -> a + b })
    }

    @Test fun shorterPacketsDoNotRetainAudioFromAnEarlierLongerPacket() {
        val encoded = fixture("three-tones.g722")
        val decoder = G722Codec()
        var offset = 0
        // RFC 3551 permits varying packet duration. Each G.722 octet yields
        // two PCM16 samples, so these packets contain 40, 10 and 10 ms.
        val queued = listOf(320, 80, 80).map { bytes ->
            val pcm = decoder.decodeToBytes(encoded.copyOfRange(offset, offset + bytes))
            offset += bytes
            assertEquals(bytes * 4, pcm.size)
            pcm
        }
        assertArrayEquals(fixture("three-tones.pcm"), queued.fold(byteArrayOf()) { a, b -> a + b })
    }
}
