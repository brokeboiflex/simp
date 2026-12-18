package com.anytech.simp.providers.voice

/** PCM16 mono conversion between the telephony rates, retaining interpolation state. */
internal class PcmRateConverter(private val from: Int, private val to: Int) {
    private var previous: Int? = null

    init { require(from in listOf(8000, 16000) && to in listOf(8000, 16000)) }

    fun convert(pcm: ByteArray): ByteArray {
        require(pcm.size % 2 == 0)
        if (from == to) return pcm
        fun sample(offset: Int) = (pcm[offset + 1].toInt() shl 8) or (pcm[offset].toInt() and 255)
        val out = ByteArray(if (to > from) pcm.size * 2 else pcm.size / 2)
        fun put(offset: Int, value: Int) {
            out[offset] = value.toByte(); out[offset + 1] = (value shr 8).toByte()
        }
        if (to > from) {
            for (offset in pcm.indices step 2) {
                val value = sample(offset)
                put(offset * 2, ((previous ?: value) + value) / 2)
                put(offset * 2 + 2, value)
                previous = value
            }
        } else {
            // Each 20-ms capture frame and decoded G.722 packet contains whole
            // sample pairs. Average before decimating, as in the G.711 adapter.
            require(pcm.size % 4 == 0)
            for (offset in pcm.indices step 4) put(offset / 2, (sample(offset) + sample(offset + 2)) / 2)
        }
        return out
    }
}
