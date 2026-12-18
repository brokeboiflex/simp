package com.anytech.simp.providers.voice

import com.anytech.simp.providers.voice.vendor.rtp.G722Codec
import com.anytech.simp.providers.voice.vendor.rtp.PcmaCodec
import org.junit.Assert.*
import org.junit.Test

class PcmRateConverterTest {
    private fun pcm(vararg samples: Int) = ByteArray(samples.size * 2).also { bytes ->
        samples.forEachIndexed { i, sample -> bytes[2 * i] = sample.toByte(); bytes[2 * i + 1] = (sample shr 8).toByte() }
    }

    @Test fun conversionPreservesConstantAmplitudeAndSignedExtremes() {
        for (sample in listOf(-32768, -1000, 0, 1000, 32767)) {
            val wide = pcm(sample, sample, sample, sample)
            val narrow = pcm(sample, sample)
            assertArrayEquals(narrow, PcmRateConverter(16000, 8000).convert(wide))
            assertArrayEquals(wide, PcmRateConverter(8000, 16000).convert(narrow))
            assertArrayEquals(wide, PcmRateConverter(16000, 16000).convert(wide))
        }
    }

    @Test fun interpolationIsContinuousAcrossPacketBoundaries() {
        val converter = PcmRateConverter(8000, 16000)
        val split = converter.convert(pcm(0, 1000)) + converter.convert(pcm(2000, 3000))
        assertArrayEquals(pcm(0, 0, 500, 1000, 1500, 2000, 2500, 3000), split)
        assertArrayEquals(PcmRateConverter(8000, 16000).convert(pcm(0, 1000, 2000, 3000)), split)
    }

    @Test fun averagingBeforeDecimationRejectsAlternatingSamples() {
        assertArrayEquals(pcm(0, 0), PcmRateConverter(16000, 8000).convert(pcm(-1000, 1000, -1000, 1000)))
    }

    @Test fun negotiatedCodecsKeepTwentyMillisecondPacketsAtEitherHardwareRate() {
        // RFC 3551: G.722 has 16 kHz PCM but an 8 kHz RTP clock. These three
        // 64 kbit/s codecs must each carry 160 octets per 20-ms packet.
        for (hardwareRate in listOf(8000, 16000)) {
            for (payloadType in listOf(0, 8, 9)) {
                val codecRate = if (payloadType == 9) 16000 else 8000
                val frame = pcm(*IntArray(hardwareRate / 50) { if (it % 16 < 8) 1000 else -1000 })
                val codecPcm = PcmRateConverter(hardwareRate, codecRate).convert(frame)
                val encoded = when (payloadType) {
                    9 -> G722Codec().encode(codecPcm)
                    8 -> PcmaCodec.encode8k(codecPcm)
                    else -> Pcmu.encode(codecPcm)
                }
                assertEquals(160, encoded.size)
                val decoded = when (payloadType) {
                    9 -> G722Codec().decodeToBytes(encoded)
                    8 -> PcmaCodec.decode8k(encoded)
                    else -> Pcmu.decode(encoded)
                }
                assertEquals(frame.size, PcmRateConverter(codecRate, hardwareRate).convert(decoded).size)
            }
        }
    }
}
