package com.anytech.simp.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Test;

/** Unit tests for scope-aware event revocation, queue bounding, validation, wire formatting, and provider lookup. */
public class EventJournalTest {
    private static final String PREFIX = "device:dev-1:";
    private static final String OTHER_PREFIX = "device:dev-2:";
    private static final String VALID_UUID = "550e8400-e29b-41d4-a716-446655440000";

    private static String eventJson(String id, String type, long order) {
        JsonObject data = new JsonObject();
        data.addProperty("k", "v");
        JsonObject frame = new JsonObject();
        frame.addProperty("kind", "event");
        frame.addProperty("id", id);
        frame.addProperty("type", type);
        frame.add("data", data);
        frame.addProperty("order", order);
        return frame.toString();
    }

    private static JsonObject validEventFrame(String text) {
        JsonObject data = new JsonObject();
        data.addProperty("text", text);
        JsonObject frame = new JsonObject();
        frame.addProperty("kind", "event");
        frame.addProperty("id", VALID_UUID);
        frame.addProperty("type", "notifications.posted");
        frame.add("data", data);
        frame.addProperty("order", 999999L);
        return frame;
    }

    private static String repeatChar(char c, int count) {
        char[] chars = new char[count];
        Arrays.fill(chars, c);
        return new String(chars);
    }

    private static Set<String> setOf(String... values) {
        return new HashSet<>(Arrays.asList(values));
    }

    private Map<String, Object> mixedJournal() {
        Map<String, Object> all = new LinkedHashMap<>();
        all.put("eventOrder", 10L);
        all.put(PREFIX + "event:v1", eventJson("v1", "voice.call", 1));
        all.put(PREFIX + "event:v2", eventJson("v2", "voice.health", 2));
        all.put(PREFIX + "event:n1", eventJson("n1", "notifications.posted", 3));
        all.put(PREFIX + "event:n2", eventJson("n2", "notifications.removed", 4));
        all.put(PREFIX + "event:s1", eventJson("s1", "signals.status", 5));
        all.put(PREFIX + "command:c1", "{\"id\":\"c1\",\"expiresAt\":9999999999}");
        all.put(PREFIX + "legacy:l1", Boolean.TRUE);
        all.put(OTHER_PREFIX + "event:o1", eventJson("o1", "voice.call", 6));
        all.put(OTHER_PREFIX + "event:o2", eventJson("o2", "notifications.posted", 7));
        return all;
    }

    @Test public void revokingVoicePreservesNotificationsAndSignals() {
        Map<String, Object> all = mixedJournal();
        Set<String> grants = setOf("sms", "notifications", "signals");
        assertEquals(Arrays.asList(PREFIX + "event:v1", PREFIX + "event:v2"),
                EventJournal.revokedEventKeys(all, PREFIX, grants));
        assertEquals(Arrays.asList("v1", "v2"),
                EventJournal.revokedEventIds(all, PREFIX, grants));
    }

    @Test public void revokingNotificationsDropsOnlyNotificationsAndReturnsIds() {
        Map<String, Object> all = mixedJournal();
        Set<String> grants = setOf("sms", "voice", "signals");
        assertEquals(Arrays.asList(PREFIX + "event:n1", PREFIX + "event:n2"),
                EventJournal.revokedEventKeys(all, PREFIX, grants));
        assertEquals(Arrays.asList("n1", "n2"),
                EventJournal.revokedEventIds(all, PREFIX, grants));
    }

    @Test public void revokingSignalsDropsOnlySignals() {
        Map<String, Object> all = mixedJournal();
        Set<String> grants = setOf("voice", "notifications");
        assertEquals(Collections.singletonList(PREFIX + "event:s1"),
                EventJournal.revokedEventKeys(all, PREFIX, grants));
        assertEquals(Collections.singletonList("s1"),
                EventJournal.revokedEventIds(all, PREFIX, grants));
    }

    @Test public void revokingAllDropsAllEventsForPrefixOnly() {
        Map<String, Object> all = mixedJournal();
        List<String> keys = EventJournal.revokedEventKeys(all, PREFIX, Collections.emptySet());
        assertEquals(Arrays.asList(
                PREFIX + "event:n1",
                PREFIX + "event:n2",
                PREFIX + "event:s1",
                PREFIX + "event:v1",
                PREFIX + "event:v2"), keys);
        assertFalse(keys.contains(PREFIX + "command:c1"));
        assertFalse(keys.contains(PREFIX + "legacy:l1"));
        assertFalse(keys.contains(OTHER_PREFIX + "event:o1"));
        assertFalse(keys.contains(OTHER_PREFIX + "event:o2"));
    }

    @Test public void malformedAndUnknownTypeEventsAreRevokedEvenWhenAllScopesGranted() {
        Map<String, Object> all = new LinkedHashMap<>();
        all.put(PREFIX + "event:good", eventJson("good", "signals.status", 1));
        all.put(PREFIX + "event:bad-json", "{not valid json");
        all.put(PREFIX + "event:bad-type", eventJson("bad-type", "notification.posted", 2));
        all.put(PREFIX + "event:non-string", 42);
        Set<String> allScopes = setOf("sms", "voice", "notifications", "signals");
        assertEquals(Arrays.asList(
                PREFIX + "event:bad-json",
                PREFIX + "event:bad-type",
                PREFIX + "event:non-string"), EventJournal.revokedEventKeys(all, PREFIX, allScopes));
        assertEquals(Arrays.asList("bad-json", "bad-type", "non-string"),
                EventJournal.revokedEventIds(all, PREFIX, allScopes));
    }

    @Test public void eventIdFromKeyExtractsOnlyMatchingPrefixEvents() {
        assertEquals("abc-123", EventJournal.eventIdFromKey(PREFIX + "event:abc-123", PREFIX));
        assertNull(EventJournal.eventIdFromKey(OTHER_PREFIX + "event:abc-123", PREFIX));
        assertNull(EventJournal.eventIdFromKey(PREFIX + "command:abc-123", PREFIX));
        assertNull(EventJournal.eventIdFromKey(null, PREFIX));

        assertEquals("abc-123", EventJournal.eventIdFromKey(PREFIX + "event:abc-123"));
        assertNull(EventJournal.eventIdFromKey(PREFIX + "command:abc-123"));
        assertNull(EventJournal.eventIdFromKey(null));
    }

    @Test public void overflowEvictsOldestByOrderAndPreservesNewest() {
        Map<String, Object> all = new LinkedHashMap<>();
        all.put("eventOrder", 10L);
        all.put(PREFIX + "command:c1", "{\"id\":\"c1\"}");
        all.put(OTHER_PREFIX + "event:other1", eventJson("other1", "signals.status", 1));
        // Insert out of order to ensure eviction sorts by `order`, not map order.
        all.put(PREFIX + "event:e10", eventJson("e10", "notifications.posted", 10));
        all.put(PREFIX + "event:e2", eventJson("e2", "notifications.posted", 2));
        all.put(PREFIX + "event:e5", eventJson("e5", "signals.status", 5));
        all.put(PREFIX + "event:e1", eventJson("e1", "voice.call", 1));
        all.put(PREFIX + "event:e8", eventJson("e8", "notifications.removed", 8));

        assertTrue(EventJournal.overflowEventKeys(all, PREFIX, 5).isEmpty());
        assertTrue(EventJournal.overflowEventKeys(all, PREFIX, 10).isEmpty());
        assertEquals(Arrays.asList(PREFIX + "event:e1", PREFIX + "event:e2"),
                EventJournal.overflowEventKeys(all, PREFIX, 3));
        assertEquals(Arrays.asList(PREFIX + "event:e1", PREFIX + "event:e2", PREFIX + "event:e5", PREFIX + "event:e8"),
                EventJournal.overflowEventKeys(all, PREFIX, 1));
    }

    @Test public void overflowEvictsMalformedEntriesBeforeValidOnes() {
        Map<String, Object> all = new LinkedHashMap<>();
        all.put(PREFIX + "event:valid1", eventJson("valid1", "signals.status", 1));
        all.put(PREFIX + "event:valid2", eventJson("valid2", "signals.status", 2));
        all.put(PREFIX + "event:corrupt", "broken");
        assertEquals(Collections.singletonList(PREFIX + "event:corrupt"),
                EventJournal.overflowEventKeys(all, PREFIX, 2));
    }

    @Test public void eventScopeAcceptsStrictlyTheSpecEventTypes() {
        assertEquals("voice", EventJournal.eventScope("voice.call"));
        assertEquals("voice", EventJournal.eventScope("voice.health"));
        assertEquals("notifications", EventJournal.eventScope("notifications.posted"));
        assertEquals("notifications", EventJournal.eventScope("notifications.removed"));
        assertEquals("signals", EventJournal.eventScope("signals.status"));
        assertEquals("screen", EventJournal.eventScope("screen.session"));

        String[] nonEventTypes = {
                null, "", "sms.send", "mms.send", "voice.dial", "voice.preflight",
                "notifications.list", "notifications.dismiss", "notifications.configure",
                "signals.call_log", "signals.sms_log", "signals.battery", "notification.posted",
                "screen.start", "screen.stop", "screen.frame"
        };
        for (String type : nonEventTypes) {
            assertNull("Expected null eventScope for " + type, EventJournal.eventScope(type));
        }
    }

    @Test public void nonEventTypesFailValidationAndAreRevokedEvenWithAllGrants() {
        String[] nonEventTypes = {
                "sms.send", "mms.send", "voice.dial", "notifications.list", "signals.call_log", "signals.battery"
        };
        Map<String, Object> all = new LinkedHashMap<>();
        all.put(PREFIX + "event:valid", eventJson("valid", "signals.status", 1));
        int order = 2;
        for (String type : nonEventTypes) {
            JsonObject frame = validEventFrame("hello");
            frame.addProperty("type", type);
            assertFalse("Expected invalid event for " + type, EventJournal.isValidEvent(frame));
            all.put(PREFIX + "event:bad-" + order, eventJson("bad-" + order, type, order));
            order++;
        }
        Set<String> allScopes = setOf("sms", "voice", "notifications", "signals");
        List<String> revoked = EventJournal.revokedEventKeys(all, PREFIX, allScopes);
        assertEquals(nonEventTypes.length, revoked.size());
        assertFalse(revoked.contains(PREFIX + "event:valid"));
        for (int i = 2; i < 2 + nonEventTypes.length; i++) {
            assertTrue(revoked.contains(PREFIX + "event:bad-" + i));
        }
    }

    @Test public void isValidEventRejectsMalformedFields() {
        assertFalse(EventJournal.isValidEvent(null));
        assertTrue(EventJournal.isValidEvent(validEventFrame("hello")));

        JsonObject badId = validEventFrame("hello");
        badId.addProperty("id", "not-a-uuid");
        assertFalse(EventJournal.isValidEvent(badId));

        JsonObject shortId = validEventFrame("hello");
        shortId.addProperty("id", "1-2-3-4-5");
        assertFalse(EventJournal.isValidEvent(shortId));

        JsonObject numericId = validEventFrame("hello");
        numericId.addProperty("id", 42);
        assertFalse(EventJournal.isValidEvent(numericId));

        JsonObject unknownType = validEventFrame("hello");
        unknownType.addProperty("type", "notification.posted");
        assertFalse(EventJournal.isValidEvent(unknownType));

        JsonObject missingType = validEventFrame("hello");
        missingType.remove("type");
        assertFalse(EventJournal.isValidEvent(missingType));

        JsonObject arrayData = validEventFrame("hello");
        arrayData.add("data", new JsonArray());
        assertFalse(EventJournal.isValidEvent(arrayData));

        JsonObject nullData = validEventFrame("hello");
        nullData.add("data", JsonNull.INSTANCE);
        assertFalse(EventJournal.isValidEvent(nullData));

        JsonObject missingData = validEventFrame("hello");
        missingData.remove("data");
        assertFalse(EventJournal.isValidEvent(missingData));
    }

    @Test public void isValidEventEnforcesExact8192Utf8ByteLimit() {
        int overhead = EventJournal.utf8ByteLength(EventJournal.httpEventBody(validEventFrame("")));
        int remaining = EventJournal.MAX_EVENT_BYTES - overhead;

        JsonObject exactAscii = validEventFrame(repeatChar('a', remaining));
        assertEquals(EventJournal.MAX_EVENT_BYTES, EventJournal.utf8ByteLength(EventJournal.httpEventBody(exactAscii)));
        assertTrue(EventJournal.isValidEvent(exactAscii));

        JsonObject oneByteOverAscii = validEventFrame(repeatChar('a', remaining + 1));
        assertEquals(EventJournal.MAX_EVENT_BYTES + 1, EventJournal.utf8ByteLength(EventJournal.httpEventBody(oneByteOverAscii)));
        assertFalse(EventJournal.isValidEvent(oneByteOverAscii));

        // Multi-byte UTF-8: '\u4e2d' is 1 char (UTF-16) but 3 bytes in UTF-8.
        int cjkFit = remaining / 3;
        int padAscii = remaining % 3;
        JsonObject exactUtf8 = validEventFrame(repeatChar('\u4e2d', cjkFit) + repeatChar('x', padAscii));
        assertEquals(EventJournal.MAX_EVENT_BYTES, EventJournal.utf8ByteLength(EventJournal.httpEventBody(exactUtf8)));
        assertTrue(EventJournal.isValidEvent(exactUtf8));

        JsonObject overUtf8 = validEventFrame(repeatChar('\u4e2d', cjkFit + 1));
        assertTrue(overUtf8.getAsJsonObject("data").get("text").getAsString().length() < remaining);
        assertTrue(EventJournal.utf8ByteLength(EventJournal.httpEventBody(overUtf8)) > EventJournal.MAX_EVENT_BYTES);
        assertFalse(EventJournal.isValidEvent(overUtf8));
    }

    @Test public void classifyHttpEventStatusMaps2xx400AndTransientCodes() {
        for (int status : new int[] {200, 201, 202, 204}) {
            assertEquals("HTTP " + status, EventJournal.SendOutcome.DELIVERED, EventJournal.classifyHttpEventStatus(status));
        }
        assertEquals(EventJournal.SendOutcome.DROPPED_INVALID, EventJournal.classifyHttpEventStatus(400));
        for (int status : new int[] {401, 403, 404, 408, 429, 500, 502, 503, 504}) {
            assertEquals("HTTP " + status, EventJournal.SendOutcome.FAILED_TRANSIENT, EventJournal.classifyHttpEventStatus(status));
        }
    }

    @Test public void httpEventBodyStripsKindAndOrderAndMatchesEventInput() {
        JsonObject data = new JsonObject();
        data.addProperty("packageName", "com.example.chat");
        data.addProperty("postTime", 1700000000000L);
        JsonObject frame = new JsonObject();
        frame.addProperty("kind", "event");
        frame.addProperty("id", VALID_UUID);
        frame.addProperty("type", "notifications.posted");
        frame.add("data", data);
        frame.addProperty("order", 42L);

        JsonObject body = EventJournal.httpEventBody(frame);
        assertEquals(setOf("id", "type", "data"), body.keySet());
        assertFalse(body.has("kind"));
        assertFalse(body.has("order"));
        assertEquals(VALID_UUID, body.get("id").getAsString());
        assertEquals("notifications.posted", body.get("type").getAsString());
        assertEquals("com.example.chat", body.getAsJsonObject("data").get("packageName").getAsString());
        assertEquals(1700000000000L, body.getAsJsonObject("data").get("postTime").getAsLong());

        // Original frame keeps its local metadata and is isolated from mutations on the returned body.
        body.getAsJsonObject("data").addProperty("packageName", "mutated");
        assertTrue(frame.has("order"));
        assertEquals("com.example.chat", frame.getAsJsonObject("data").get("packageName").getAsString());
    }

    @Test public void wsEventFrameStripsOrderAndPreservesWireFields() {
        JsonObject data = new JsonObject();
        data.addProperty("reason", "battery");
        JsonObject frame = new JsonObject();
        frame.addProperty("kind", "event");
        frame.addProperty("id", "550e8400-e29b-41d4-a716-446655440001");
        frame.addProperty("type", "signals.status");
        frame.add("data", data);
        frame.addProperty("order", 99L);

        JsonObject wire = EventJournal.wsEventFrame(frame);
        assertEquals(setOf("kind", "id", "type", "data"), wire.keySet());
        assertFalse(wire.has("order"));
        assertEquals("event", wire.get("kind").getAsString());
        assertEquals("550e8400-e29b-41d4-a716-446655440001", wire.get("id").getAsString());
        assertEquals("signals.status", wire.get("type").getAsString());
        assertEquals("battery", wire.getAsJsonObject("data").get("reason").getAsString());
        assertTrue(frame.has("order"));
    }

    @Test public void revokingScreenDropsOnlyScreenEvents() {
        Map<String, Object> all = mixedJournal();
        all.put(PREFIX + "event:scr1", eventJson("scr1", "screen.session", 8));
        Set<String> grants = setOf("sms", "voice", "notifications", "signals", "ui");
        assertEquals(Collections.singletonList(PREFIX + "event:scr1"),
                EventJournal.revokedEventKeys(all, PREFIX, grants));
        assertEquals(Collections.singletonList("scr1"),
                EventJournal.revokedEventIds(all, PREFIX, grants));
    }

    @Test public void providerClassNameResolvesAllProvidersAndRejectsUnknown() {
        assertEquals("com.anytech.simp.providers.sms.SmsProvider", GatewayRuntime.providerClassName("sms"));
        assertEquals("com.anytech.simp.providers.voice.VoiceProvider", GatewayRuntime.providerClassName("voice"));
        assertEquals("com.anytech.simp.providers.notifications.NotificationsProvider", GatewayRuntime.providerClassName("notifications"));
        assertEquals("com.anytech.simp.providers.signals.SignalsProvider", GatewayRuntime.providerClassName("signals"));
        assertEquals("com.anytech.simp.providers.ui.UiProvider", GatewayRuntime.providerClassName("ui"));
        assertEquals("com.anytech.simp.providers.screen.ScreenProvider", GatewayRuntime.providerClassName("screen"));
        assertEquals("com.anytech.simp.providers.data.DataProvider", GatewayRuntime.providerClassName("data"));
        IllegalStateException err = assertThrows(IllegalStateException.class, () -> GatewayRuntime.providerClassName("camera"));
        assertEquals("Unknown provider camera", err.getMessage());
    }
}
