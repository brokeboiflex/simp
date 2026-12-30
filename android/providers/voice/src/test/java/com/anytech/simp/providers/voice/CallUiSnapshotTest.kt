package com.anytech.simp.providers.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallUiSnapshotTest {
    @Test
    fun callUiSnapshotRetainsGatewayOwnershipAndAudioState() {
        val snap = VoiceEngine.CallUiSnapshot(
            active = true,
            state = "active",
            direction = "outgoing",
            number = "+15550101234",
            connectedAtMs = 1_700_000_000_000L,
            isMuted = true,
            audioRoute = 8,
            supportedRouteMask = 9,
            isOnHold = false,
            isGatewayOwned = true,
            mode = "raw",
            canHold = true,
        )
        assertTrue(snap.active)
        assertTrue(snap.isMuted)
        assertTrue(snap.isGatewayOwned)
        assertEquals("raw", snap.mode)
        assertFalse(snap.isOnHold)
    }

    @Test
    fun localAnswerDetachedSnapshotClearsGatewayOwnership() {
        val incomingOwned = VoiceEngine.CallUiSnapshot(
            active = true,
            state = "ringing",
            direction = "incoming",
            number = "+15550101234",
            connectedAtMs = 0L,
            isMuted = false,
            audioRoute = 1,
            supportedRouteMask = 9,
            isOnHold = false,
            isGatewayOwned = true,
            mode = "sip",
            canHold = false,
        )
        val localAnswered = incomingOwned.copy(
            state = "active",
            isGatewayOwned = false,
            mode = "local",
        )
        assertFalse(localAnswered.isGatewayOwned)
        assertEquals("local", localAnswered.mode)
        assertEquals("active", localAnswered.state)
    }
}
