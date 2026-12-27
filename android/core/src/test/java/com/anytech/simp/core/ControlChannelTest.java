package com.anytech.simp.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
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

    @Test public void boundHealthObjectReplacesOnlyOversizedProvidersUnderSixteenKiBCap() {
        com.google.gson.JsonObject health = new com.google.gson.JsonObject();
        com.google.gson.JsonObject sms = new com.google.gson.JsonObject();
        sms.addProperty("status", "ready");
        health.add("sms", sms);

        com.google.gson.JsonObject signals = new com.google.gson.JsonObject();
        signals.addProperty("status", "ready");
        signals.addProperty("hugeBlob", new String(new char[20_000]).replace('\0', 'S'));
        health.add("signals", signals);

        com.google.gson.JsonObject bounded = ControlChannel.boundHealthObject(health);
        assertTrue(EventJournal.utf8ByteLength(bounded) <= ControlChannel.MAX_HEALTH_BYTES);
        assertEquals("ready", bounded.getAsJsonObject("sms").get("status").getAsString());
        assertEquals("health_truncated", bounded.getAsJsonObject("signals").get("status").getAsString());
        assertFalse(bounded.getAsJsonObject("signals").has("hugeBlob"));
    }

    @Test public void preReadyBufferingGatesOnlyUnreadySocketFramesAndPassesHttpPullsThrough() {
        assertTrue(ControlChannel.shouldBufferPreReadyCommand(true, false));
        assertFalse(ControlChannel.shouldBufferPreReadyCommand(true, true));
        assertFalse(ControlChannel.shouldBufferPreReadyCommand(false, false));
        assertFalse(ControlChannel.shouldBufferPreReadyCommand(false, true));
    }

    @Test public void preReadyCommandBufferDeepCopiesCapsAtSixtyFourDrainsFifoAndClearsOnReset() {
        assertEquals(64, ControlChannel.MAX_PRE_READY_SOCKET_COMMANDS);
        List<JsonObject> buffer = new ArrayList<>();

        for (int i = 0; i < ControlChannel.MAX_PRE_READY_SOCKET_COMMANDS; i++) {
            JsonObject frame = new JsonObject();
            frame.addProperty("kind", "command");
            frame.addProperty("seq", i);
            assertTrue("Expected frame " + i + " to buffer", ControlChannel.bufferPreReadyCommand(buffer, frame));
            frame.addProperty("seq", -1); // mutate caller object to verify deepCopy isolation
        }
        assertEquals(64, buffer.size());

        JsonObject overflow = new JsonObject();
        overflow.addProperty("kind", "command");
        overflow.addProperty("seq", 64);
        assertFalse("65th frame must drop at 64-cap", ControlChannel.bufferPreReadyCommand(buffer, overflow));
        assertFalse(ControlChannel.bufferPreReadyCommand(buffer, null));
        assertFalse(ControlChannel.bufferPreReadyCommand(null, overflow));
        assertEquals(64, buffer.size());

        List<JsonObject> drained = ControlChannel.drainPreReadyCommands(buffer);
        assertEquals(64, drained.size());
        assertTrue("Drain must clear underlying buffer", buffer.isEmpty());
        for (int i = 0; i < 64; i++) {
            assertEquals(i, drained.get(i).get("seq").getAsInt());
        }
        assertTrue(ControlChannel.drainPreReadyCommands(buffer).isEmpty());

        // Disconnect/reset clear drops buffered pre-ready frames cleanly.
        JsonObject pending = new JsonObject();
        pending.addProperty("kind", "command");
        assertTrue(ControlChannel.bufferPreReadyCommand(buffer, pending));
        assertEquals(1, buffer.size());
        buffer.clear();
        assertTrue(ControlChannel.drainPreReadyCommands(buffer).isEmpty());
    }
}
