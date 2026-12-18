package com.anytech.simp.providers.voice

/** Monotonic PCM playout deadlines, independent of packet arrival and socket buffering. */
internal class PcmPlayoutClock(private val sampleRate: Int, startedAtNanos: Long) {
    private var deadline = startedAtNanos + 60_000_000L

    fun nanosUntil(nowNanos: Long): Long = (deadline - nowNanos).coerceAtLeast(0L)

    fun advance(pcmBytes: Int, nowNanos: Long) {
        // PCM16 mono. RTP packet duration can differ from the usual 20 ms.
        val duration = pcmBytes.toLong() * 1_000_000_000L / (sampleRate * 2)
        val next = deadline + duration
        // Keep the original cadence through small scheduling jitter, but never
        // drain buffered audio in a burst after a stalled writer.
        deadline = if (nowNanos >= next) nowNanos + duration else next
    }
}
