package com.anytech.simp.core;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** How the phone reaches a host with or without the control socket. Contract: spec/core/transport.md, "Hosts without a socket". */
public final class ControlChannel {
    private ControlChannel() {}

    /** A socketless host is pulled this often, besides on every FCM wake. */
    public static final long PULL_INTERVAL_MS = 5 * 60_000L;
    /** A socketless host is offered the socket again this often. */
    public static final long SOCKET_RETRY_MS = 60 * 60_000L;
    /** A successful HTTP control exchange keeps the phone online for this long. */
    public static final long HTTP_ONLINE_MS = 10 * 60_000L;
    /** A live control socket loses its grants after this long without ready/heartbeat confirmation. */
    public static final long SOCKET_GRANT_TIMEOUT_MS = 75_000L;
    /** Maximum serialized UTF-8 byte length of the {@code health} object in {@code hello}/{@code heartbeat} frames (spec/core/transport.md). */
    public static final int MAX_HEALTH_BYTES = 16_384;
    /** Maximum number of inbound WebSocket {@code command} frames buffered before {@code ready} delivers session grants. */
    public static final int MAX_PRE_READY_SOCKET_COMMANDS = 64;

    /**
     * Whether an inbound {@code command} frame must wait for {@code ready} before verification and dispatch.
     * WebSocket frames arriving while {@code !socketReady} are buffered so they cannot fail permanently against
     * empty pre-handshake grants; HTTP-pulled commands ({@code fromSocket == false}) execute immediately after
     * {@code GET /capabilities} refreshes grants.
     */
    public static boolean shouldBufferPreReadyCommand(boolean fromSocket, boolean socketReady) {
        return fromSocket && !socketReady;
    }

    /**
     * Buffers a deep copy of a pre-{@code ready} WebSocket {@code command} frame up to
     * {@link #MAX_PRE_READY_SOCKET_COMMANDS}. Overflow frames are dropped without journaling so the server
     * replays still-pending deliveries after {@code ready}/{@code heartbeat}.
     */
    public static boolean bufferPreReadyCommand(List<JsonObject> buffer, JsonObject frame) {
        if (buffer == null || frame == null || buffer.size() >= MAX_PRE_READY_SOCKET_COMMANDS) {
            return false;
        }
        buffer.add(frame.deepCopy());
        return true;
    }

    /** Returns a FIFO copy of all buffered pre-{@code ready} commands and clears {@code buffer}. */
    public static List<JsonObject> drainPreReadyCommands(List<JsonObject> buffer) {
        if (buffer == null || buffer.isEmpty()) {
            return Collections.emptyList();
        }
        List<JsonObject> deferred = new ArrayList<>(buffer);
        buffer.clear();
        return deferred;
    }

    /** Maximum age of the last successful control confirmation before locally cached grants expire. */
    public static long grantTimeoutMs(boolean socketless) {
        return socketless ? HTTP_ONLINE_MS : SOCKET_GRANT_TIMEOUT_MS;
    }

    /**
     * Whether the HTTP answer to the socket upgrade means the host serves no socket. Not reaching the host,
     * a 5xx, 408 and 429 do not: they keep the ordinary reconnect loop.
     */
    public static boolean refusesSocket(int httpStatus) {
        return httpStatus >= 400 && httpStatus < 500 && httpStatus != 408 && httpStatus != 429;
    }

    /**
     * Whether the phone shows itself online: its socket is open, or its latest HTTP control exchange
     * succeeded at most {@link #HTTP_ONLINE_MS} ago. Timestamps are epoch milliseconds, 0 for never.
     */
    public static boolean online(boolean socketOpen, long lastHttpSuccess, long lastHttpFailure, long now) {
        if (socketOpen) return true;
        return lastHttpSuccess > 0 && lastHttpSuccess >= lastHttpFailure && now - lastHttpSuccess <= HTTP_ONLINE_MS;
    }

    /** Exponential WebSocket reconnect delay in seconds: 1, 2, 4, 8, 16, capped at 30. */
    public static long reconnectDelaySeconds(int failures) {
        int clamped = Math.max(0, Math.min(5, failures));
        return Math.min(30L, 1L << clamped);
    }

    /**
     * Enforces the {@link #MAX_HEALTH_BYTES} (16 KiB) UTF-8 serialized limit on {@code health},
     * replacing oversized provider entries (largest first) with {@code {"status":"health_truncated"}}.
     */
    public static JsonObject boundHealthObject(JsonObject health) {
        if (health == null) return new JsonObject();
        if (EventJournal.utf8ByteLength(health) <= MAX_HEALTH_BYTES) return health;

        JsonObject bounded = health.deepCopy();
        List<Map.Entry<String, JsonElement>> candidates = new ArrayList<>(bounded.entrySet());
        candidates.sort(
                Comparator.comparingInt((Map.Entry<String, JsonElement> e) -> utf8Length(e.getValue()))
                        .reversed()
                        .thenComparing(Map.Entry::getKey)
        );
        for (Map.Entry<String, JsonElement> candidate : candidates) {
            JsonObject truncated = new JsonObject();
            truncated.addProperty("status", "health_truncated");
            bounded.add(candidate.getKey(), truncated);
            if (EventJournal.utf8ByteLength(bounded) <= MAX_HEALTH_BYTES) {
                return bounded;
            }
        }
        // Defensive fallback if synthetic health contained hundreds of keys.
        for (Map.Entry<String, JsonElement> candidate : candidates) {
            bounded.remove(candidate.getKey());
            if (EventJournal.utf8ByteLength(bounded) <= MAX_HEALTH_BYTES) {
                return bounded;
            }
        }
        return new JsonObject();
    }

    private static int utf8Length(JsonElement element) {
        if (element == null) return 0;
        return element.toString().getBytes(StandardCharsets.UTF_8).length;
    }
}
