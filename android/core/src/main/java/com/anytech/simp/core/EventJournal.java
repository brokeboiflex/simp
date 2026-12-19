package com.anytech.simp.core;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Pure helpers for persisted device event journaling, scope-aware revocation, queue bounding, validation, and wire formatting. */
public final class EventJournal {
    private EventJournal() {}

    /** Segment separating device prefix from event ID in journal keys: {@code device:<id>:event:<uuid>}. */
    public static final String EVENT_SEGMENT = "event:";

    /** Maximum number of unacknowledged events retained locally per device while offline. */
    public static final int MAX_QUEUED_EVENTS = 500;

    /** Maximum serialized UTF-8 byte length of {@code {id, type, data}} per {@code spec/core/transport.md}. */
    public static final int MAX_EVENT_BYTES = 8192;

    /** Outcome of attempting to transmit a single queued event. */
    public enum SendOutcome {
        DELIVERED,
        DROPPED_INVALID,
        FAILED_TRANSIENT
    }

    /** Classifies an HTTP {@code POST /devices/{id}/events} response status code. */
    public static SendOutcome classifyHttpEventStatus(int httpStatus) {
        if (httpStatus >= 200 && httpStatus < 300) return SendOutcome.DELIVERED;
        if (httpStatus == 400) return SendOutcome.DROPPED_INVALID;
        return SendOutcome.FAILED_TRANSIENT;
    }

    /** Extracts the event ID from a journal key belonging to {@code prefix}, or {@code null} otherwise. */
    public static String eventIdFromKey(String key, String prefix) {
        if (key == null || prefix == null) return null;
        String eventPrefix = prefix + EVENT_SEGMENT;
        return key.startsWith(eventPrefix) ? key.substring(eventPrefix.length()) : null;
    }

    /** Extracts the event ID from any {@code ...:event:<id>} journal key, or {@code null} otherwise. */
    public static String eventIdFromKey(String key) {
        if (key == null) return null;
        String marker = ":" + EVENT_SEGMENT;
        int idx = key.indexOf(marker);
        return idx >= 0 ? key.substring(idx + marker.length()) : null;
    }

    /** Returns the UTF-8 serialized JSON byte length of {@code obj}. */
    public static int utf8ByteLength(JsonObject obj) {
        if (obj == null) return 0;
        return obj.toString().getBytes(StandardCharsets.UTF_8).length;
    }

    /**
     * Maps strictly the 6 valid device event types in {@code spec/schemas/control.json} to their scope,
     * returning {@code null} for any command type or unknown event type.
     */
    public static String eventScope(String type) {
        if (type == null) return null;
        switch (type) {
            case "voice.call":
            case "voice.health":
                return "voice";
            case "notifications.posted":
            case "notifications.removed":
                return "notifications";
            case "signals.status":
                return "signals";
            case "screen.session":
                return "screen";
            default:
                return null;
        }
    }

    /**
     * Validates an event record against {@code spec/core/transport.md}: UUID {@code id}, valid event {@code type},
     * object {@code data}, and {@code {id, type, data}} serialized UTF-8 length {@code <= 8192} bytes.
     */
    public static boolean isValidEvent(JsonObject record) {
        if (record == null) return false;
        String id = stringField(record, "id");
        if (!CommandVerifier.isUuid(id)) return false;
        String type = stringField(record, "type");
        if (eventScope(type) == null) return false;
        JsonElement data = record.get("data");
        if (data == null || !data.isJsonObject()) return false;
        return utf8ByteLength(httpEventBody(record)) <= MAX_EVENT_BYTES;
    }

    /**
     * Returns journal keys for {@code prefix} events whose scope is unknown, malformed, or absent from {@code grants}.
     * Events belonging to granted scopes, other devices' prefixes, and non-event entries are left untouched.
     */
    public static List<String> revokedEventKeys(Map<String, ?> all, String prefix, Set<String> grants) {
        if (all == null || prefix == null) return Collections.emptyList();
        Set<String> allowed = grants == null ? Collections.emptySet() : grants;
        String eventPrefix = prefix + EVENT_SEGMENT;
        List<String> revoked = new ArrayList<>();
        for (Map.Entry<String, ?> entry : all.entrySet()) {
            String key = entry.getKey();
            if (key == null || !key.startsWith(eventPrefix)) continue;
            String scope = eventScope(entry.getValue());
            if (scope == null || !allowed.contains(scope)) revoked.add(key);
        }
        Collections.sort(revoked);
        return revoked;
    }

    /** Returns the event IDs corresponding to {@link #revokedEventKeys(Map, String, Set)}. */
    public static List<String> revokedEventIds(Map<String, ?> all, String prefix, Set<String> grants) {
        List<String> keys = revokedEventKeys(all, prefix, grants);
        if (keys.isEmpty()) return Collections.emptyList();
        List<String> ids = new ArrayList<>(keys.size());
        for (String key : keys) {
            String id = eventIdFromKey(key, prefix);
            if (id != null) ids.add(id);
        }
        return ids;
    }

    /**
     * Returns the oldest event journal keys for {@code prefix} (by ascending {@code order}) that must be evicted
     * so at most {@code maxEvents} events remain. Malformed entries are evicted first.
     */
    public static List<String> overflowEventKeys(Map<String, ?> all, String prefix, int maxEvents) {
        if (all == null || prefix == null) return Collections.emptyList();
        int cap = Math.max(0, maxEvents);
        String eventPrefix = prefix + EVENT_SEGMENT;
        List<Map.Entry<String, ?>> events = new ArrayList<>();
        for (Map.Entry<String, ?> entry : all.entrySet()) {
            String key = entry.getKey();
            if (key != null && key.startsWith(eventPrefix)) events.add(entry);
        }
        if (events.size() <= cap) return Collections.emptyList();
        events.sort(Comparator
                .comparingLong((Map.Entry<String, ?> e) -> eventOrder(e.getValue()))
                .thenComparing(Map.Entry::getKey));
        int evictCount = events.size() - cap;
        List<String> evicted = new ArrayList<>(evictCount);
        for (int i = 0; i < evictCount; i++) evicted.add(events.get(i).getKey());
        return evicted;
    }

    /**
     * Builds the HTTP {@code POST /devices/{id}/events} body strictly matching
     * {@code spec/schemas/control.json#/$defs/EventInput}: {@code {id, type, data}}.
     */
    public static JsonObject httpEventBody(JsonObject frame) {
        JsonObject body = new JsonObject();
        if (frame == null) return body;
        if (frame.has("id")) body.add("id", frame.get("id").deepCopy());
        if (frame.has("type")) body.add("type", frame.get("type").deepCopy());
        if (frame.has("data")) body.add("data", frame.get("data").deepCopy());
        return body;
    }

    /**
     * Builds the WebSocket {@code {kind:"event", id, type, data}} frame without local journal metadata like {@code order}.
     */
    public static JsonObject wsEventFrame(JsonObject frame) {
        JsonObject wire = new JsonObject();
        wire.addProperty("kind", "event");
        if (frame == null) return wire;
        if (frame.has("id")) wire.add("id", frame.get("id").deepCopy());
        if (frame.has("type")) wire.add("type", frame.get("type").deepCopy());
        if (frame.has("data")) wire.add("data", frame.get("data").deepCopy());
        return wire;
    }

    /** Safely reads local monotonic {@code order} from a journaled event JSON string, returning {@link Long#MIN_VALUE} if malformed. */
    static long eventOrder(Object rawValue) {
        if (!(rawValue instanceof String)) return Long.MIN_VALUE;
        try {
            JsonElement parsed = JsonParser.parseString((String) rawValue);
            if (!parsed.isJsonObject()) return Long.MIN_VALUE;
            JsonObject obj = parsed.getAsJsonObject();
            if (!obj.has("order") || !obj.get("order").isJsonPrimitive() || !obj.getAsJsonPrimitive("order").isNumber()) {
                return 0L;
            }
            return obj.get("order").getAsLong();
        } catch (Exception e) {
            return Long.MIN_VALUE;
        }
    }

    private static String stringField(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString() ? el.getAsString() : null;
    }

    private static String eventScope(Object rawValue) {
        if (!(rawValue instanceof String)) return null;
        try {
            JsonElement parsed = JsonParser.parseString((String) rawValue);
            if (!parsed.isJsonObject()) return null;
            return eventScope(stringField(parsed.getAsJsonObject(), "type"));
        } catch (Exception e) {
            return null;
        }
    }
}
