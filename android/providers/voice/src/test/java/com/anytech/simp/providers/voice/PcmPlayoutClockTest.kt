package com.anytech.simp.providers.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class PcmPlayoutClockTest {
    private fun ms(value: Long) = value * 1_000_000L

    @Test fun twentyMillisecondAudioKeepsItsCadenceThroughSchedulingJitter() {
        // PJSIP's device-quality guide: uneven frame delivery must still
        // consume exactly 20 ms of audio per frame, without inserting silence.
        val clock = PcmPlayoutClock(8000, 0)
        assertEquals(ms(60), clock.nanosUntil(0))
        clock.advance(320, ms(62))
        assertEquals(ms(18), clock.nanosUntil(ms(62)))
        clock.advance(320, ms(81))
        assertEquals(ms(19), clock.nanosUntil(ms(81)))
        clock.advance(320, ms(103))
        assertEquals(ms(17), clock.nanosUntil(ms(103)))
    }

    @Test fun stalledPlaybackResumesWithoutDrainingPacketsInABurst() {
        val clock = PcmPlayoutClock(8000, 0)
        assertEquals(0L, clock.nanosUntil(ms(250)))
        clock.advance(320, ms(250))
        assertEquals(ms(20), clock.nanosUntil(ms(250)))
        clock.advance(320, ms(270))
        assertEquals(ms(20), clock.nanosUntil(ms(270)))
    }

    @Test fun packetDurationFollowsDecodedSamplesIncludingWideband() {
        // RFC 3551 section 4.2 permits packet durations other than 20 ms.
        for (rate in listOf(8000, 16000)) {
            val clock = PcmPlayoutClock(rate, 0)
            var now = ms(60)
            for (duration in listOf(10L, 20L, 40L, 200L)) {
                clock.advance((rate * 2 * duration / 1000).toInt(), now)
                assertEquals(ms(duration), clock.nanosUntil(now))
                now += ms(duration)
            }
        }
    }
}
