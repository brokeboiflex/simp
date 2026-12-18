package com.anytech.simp.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** spec/core/transport.md, "Hosts without a socket". */
public class ControlChannelTest {
    private static final long NOW = 1_800_000_000_000L;

    @Test public void clientErrorsMeanTheHostServesNoSocket() {
        for (int status : new int[] {400, 401, 403, 404, 405, 410, 426, 499})
            assertTrue("HTTP " + status, ControlChannel.refusesSocket(status));
    }

    @Test public void unreachableOrBusyHostsKeepTheReconnectLoop() {
        for (int status : new int[] {101, 200, 302, 408, 429, 500, 502, 503, 504})
            assertFalse("HTTP " + status, ControlChannel.refusesSocket(status));
    }

    @Test public void anOpenSocketIsOnline() {
        assertTrue(ControlChannel.online(true, 0, 0, NOW));
        assertTrue(ControlChannel.online(true, 0, NOW, NOW));
    }

    @Test public void connectingBeforeAnyExchangeSucceeded() {
        assertFalse(ControlChannel.online(false, 0, 0, NOW));
        assertFalse(ControlChannel.online(false, 0, NOW - 1_000, NOW));
    }

    @Test public void aRecentSuccessfulExchangeIsOnlineWithoutASocket() {
        assertTrue(ControlChannel.online(false, NOW, 0, NOW));
        assertTrue(ControlChannel.online(false, NOW - ControlChannel.PULL_INTERVAL_MS, 0, NOW));
        assertTrue(ControlChannel.online(false, NOW - ControlChannel.HTTP_ONLINE_MS, 0, NOW));
        // A failure that a later success superseded no longer counts.
        assertTrue(ControlChannel.online(false, NOW - 1_000, NOW - 60_000, NOW));
    }

    @Test public void connectingOnceTheLatestExchangeFails() {
        assertFalse(ControlChannel.online(false, NOW - 60_000, NOW - 1_000, NOW));
    }

    @Test public void connectingOnceTheLastSuccessIsStale() {
        assertFalse(ControlChannel.online(false, NOW - ControlChannel.HTTP_ONLINE_MS - 1, 0, NOW));
    }

    @Test public void theOnlineWindowOutlastsTheSocketlessPullInterval() {
        assertTrue(ControlChannel.HTTP_ONLINE_MS > ControlChannel.PULL_INTERVAL_MS);
        assertTrue(ControlChannel.SOCKET_RETRY_MS > ControlChannel.PULL_INTERVAL_MS);
    }

    @Test public void socketlessGrantTimeoutUsesHttpOnlineWindow() {
        assertEquals(75_000L, ControlChannel.grantTimeoutMs(false));
        assertEquals(ControlChannel.HTTP_ONLINE_MS, ControlChannel.grantTimeoutMs(true));
        assertTrue(ControlChannel.grantTimeoutMs(true) > ControlChannel.PULL_INTERVAL_MS);
    }

    @Test public void reconnectBackoffDoublesAndCapsAtThirtySeconds() {
        assertEquals(1L, ControlChannel.reconnectDelaySeconds(-1));
        assertEquals(1L, ControlChannel.reconnectDelaySeconds(0));
        assertEquals(2L, ControlChannel.reconnectDelaySeconds(1));
        assertEquals(4L, ControlChannel.reconnectDelaySeconds(2));
        assertEquals(8L, ControlChannel.reconnectDelaySeconds(3));
        assertEquals(16L, ControlChannel.reconnectDelaySeconds(4));
        assertEquals(30L, ControlChannel.reconnectDelaySeconds(5));
        assertEquals(30L, ControlChannel.reconnectDelaySeconds(100));
    }
}
