package com.anytech.simp.core;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/** Pure helpers for command journal records, acked-payload compaction, and result sizing. */
public final class JournalRecords {
    private JournalRecords() {}

    /** Storage seam for {@link #dispatchClaimed}. */
    public interface ClaimCommitter {
        boolean commit(String key, String serializedRecord);
    }

    /** Callback receiving a bounded terminal frame ready to send after journaling succeeds. */
    public interface FrameSender {
        void send(JsonObject boundedFrame);
    }

    /** Invocation hook executing a claimed command after pre-dispatch checks pass. */
    public interface CommandInvoker {
        void invoke(CapabilityProvider.ResultCallback callback) throws Exception;
    }

    /** Outcome of attempting to deliver a command result over HTTP {@code POST /devices/{id}/results}. */
    public enum ResultSendOutcome {
        DELIVERED,
        REJECTED_PERMANENT,
        FAILED_TRANSIENT
    }

    /** Maximum serialized UTF-8 byte length of a result wire frame per {@code spec/core/transport.md}. */
    public static final int MAX_RESULT_BYTES = 131_072;

    /** Maximum grace window after {@code expiresAt} before an unacknowledged command record is pruned as stale. */
    public static final long MAX_UNACKED_RETENTION_PAST_EXPIRY_MS = 24L * 60L * 60L * 1000L;

    /** Retention window (48 hours, 2x max SMS command TTL) for legacy FCM {@code smsData} deduplication keys. */
    public static final long LEGACY_RETENTION_MS = 48L * 60L * 60L * 1000L;

    /** Maximum number of {@code legacy:*} deduplication keys retained in {@code simp_journal}. */
    public static final int MAX_LEGACY_KEYS = 500;

    /**
     * Classifies an HTTP {@code POST /devices/{id}/results} response status code.
     * Permanent 4xx schema/not-found/conflict rejections ({@code 400, 404, 409, 410, 422}) are
     * marked acknowledged/compacted so they do not replay forever; auth ({@code 401, 403}),
     * timeout/rate-limit ({@code 408, 429}), and {@code 5xx} errors remain transient.
     */
    public static ResultSendOutcome classifyHttpResultStatus(int httpStatus) {
        if (httpStatus >= 200 && httpStatus < 300) return ResultSendOutcome.DELIVERED;
        if (httpStatus == 400 || httpStatus == 404 || httpStatus == 409 || httpStatus == 410 || httpStatus == 422) {
            return ResultSendOutcome.REJECTED_PERMANENT;
        }
        return ResultSendOutcome.FAILED_TRANSIENT;
    }

    /**
     * Claims a command in {@code inFlightIds} before persisting its initial unclaimed journal
     * record, and completes synchronous pre-dispatch failures or synchronous provider results
     * immediately on {@code workThread} so a subsequent {@code replay()} in the same task
     * never mistakes them for crashed {@code indeterminate} commands.
     */
    public static void dispatchClaimed(
            String id,
            String key,
            long expiresAt,
            Set<String> inFlightIds,
            Executor workExecutor,
            ClaimCommitter committer,
            FrameSender sender,
            CommandInvoker invoker) {
        final Thread workThread = Thread.currentThread();
        final JsonObject record = new JsonObject();
        record.addProperty("id", id);
        record.addProperty("expiresAt", expiresAt);
        inFlightIds.add(id);
        if (!committer.commit(key, record.toString())) {
            inFlightIds.remove(id);
            return;
        }
        final AtomicBoolean finished = new AtomicBoolean(false);
        final CapabilityProvider.ResultCallback callback = new CapabilityProvider.ResultCallback() {
            private void complete(JsonObject outcome) {
                if (!finished.compareAndSet(false, true)) return;
                Runnable persistAndSend = () -> {
                    inFlightIds.remove(id);
                    JsonObject updated = record.deepCopy();
                    updated.add("frame", outcome);
                    if (committer.commit(key, updated.toString())) {
                        sender.send(outcome);
                    }
                };
                if (Thread.currentThread() == workThread) {
                    persistAndSend.run();
                } else {
                    workExecutor.execute(persistAndSend);
                }
            }

            @Override public void succeeded(JsonObject output) {
                complete(boundResultFrame(id, buildResult(id, "succeeded", null, output)));
            }

            @Override public void failed(String error) {
                complete(boundResultFrame(id, buildResult(id, "failed",
                        error == null || error.isEmpty() ? "Command failed" : error, null)));
            }
        };
        try {
            invoker.invoke(callback);
        } catch (Exception e) {
            callback.failed(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    /** Builds a {@code {kind:"result", commandId, status, error?, result?}} wire frame. */
    public static JsonObject buildResult(String id, String status, String error, JsonObject output) {
        JsonObject result = new JsonObject();
        result.addProperty("kind", "result");
        result.addProperty("commandId", id);
        result.addProperty("status", status);
        if (error != null) result.addProperty("error", error);
        if (output != null) result.add("result", output);
        return result;
    }

    /**
     * Builds the HTTP {@code POST /devices/{id}/results} body strictly matching
     * {@code spec/schemas/control.json#/$defs/Result}: {@code {commandId, status, error?, result?}}.
     */
    public static JsonObject httpResultBody(JsonObject frame) {
        JsonObject body = new JsonObject();
        if (frame == null) return body;
        if (frame.has("commandId") && !frame.get("commandId").isJsonNull()) {
            body.add("commandId", frame.get("commandId").deepCopy());
        }
        if (frame.has("status") && !frame.get("status").isJsonNull()) {
            body.add("status", frame.get("status").deepCopy());
        }
        if (frame.has("error") && !frame.get("error").isJsonNull()) {
            body.add("error", frame.get("error").deepCopy());
        }
        if (frame.has("result") && !frame.get("result").isJsonNull()) {
            body.add("result", frame.get("result").deepCopy());
        }
        return body;
    }

    /** Ensures a result frame fits inside {@link #MAX_RESULT_BYTES}; otherwise converts it to a failed frame. */
    public static JsonObject boundResultFrame(String id, JsonObject frame) {
        if (EventJournal.utf8ByteLength(frame) <= MAX_RESULT_BYTES) return frame;
        return buildResult(id, "failed", "Command result exceeded " + MAX_RESULT_BYTES + "-byte limit", null);
    }

    /**
     * Marks a command record acknowledged and strips its {@code frame} payload so large
     * results (such as base64 screenshots) do not bloat {@code simp_journal} SharedPreferences.
     */
    public static JsonObject markAcknowledged(JsonObject record) {
        JsonObject compact = record == null ? new JsonObject() : record.deepCopy();
        compact.addProperty("ack", true);
        compact.remove("frame");
        return compact;
    }

    /** Returns true when an acknowledged record is past {@code expiresAt} and safe to remove completely. */
    public static boolean isExpiredAck(JsonObject record, long nowMs) {
        if (record == null || !record.has("ack")) return false;
        Long expiresAt = longField(record, "expiresAt");
        return expiresAt != null && expiresAt < nowMs;
    }

    /**
     * Returns true when an unacknowledged command record is no longer in flight and has aged past
     * {@code expiresAt + MAX_UNACKED_RETENTION_PAST_EXPIRY_MS}, so permanently rejected or orphaned
     * WebSocket command results cannot bloat {@code simp_journal} indefinitely.
     */
    public static boolean isStaleUnackedCommand(String id, JsonObject record, long nowMs, Set<String> inFlightIds) {
        if (record == null || record.has("ack")) return false;
        if (id != null && inFlightIds != null && inFlightIds.contains(id)) return false;
        Long expiresAt = longField(record, "expiresAt");
        if (expiresAt == null) return true;
        long cutoff = expiresAt > Long.MAX_VALUE - MAX_UNACKED_RETENTION_PAST_EXPIRY_MS
                ? Long.MAX_VALUE
                : expiresAt + MAX_UNACKED_RETENTION_PAST_EXPIRY_MS;
        return cutoff < nowMs;
    }

    /** Plan of mutations for migrating and pruning {@code legacy:*} deduplication keys. */
    public static final class LegacyPrunePlan {
        public final Map<String, Long> migratedTimestamps;
        public final List<String> keysToRemove;

        LegacyPrunePlan(Map<String, Long> migratedTimestamps, List<String> keysToRemove) {
            this.migratedTimestamps = migratedTimestamps;
            this.keysToRemove = keysToRemove;
        }

        public boolean isEmpty() {
            return migratedTimestamps.isEmpty() && keysToRemove.isEmpty();
        }
    }

    /**
     * Computes which {@code *:legacy:*} keys in {@code all} should be timestamp-migrated (from legacy
     * {@code Boolean} entries) or removed due to exceeding {@link #LEGACY_RETENTION_MS} or {@link #MAX_LEGACY_KEYS}.
     */
    public static LegacyPrunePlan planLegacyPrune(Map<String, ?> all, long nowMs) {
        Map<String, Long> migrated = new LinkedHashMap<>();
        List<String> removals = new ArrayList<>();
        if (all == null || all.isEmpty()) {
            return new LegacyPrunePlan(migrated, removals);
        }
        List<Map.Entry<String, Long>> surviving = new ArrayList<>();
        for (Map.Entry<String, ?> entry : all.entrySet()) {
            String key = entry.getKey();
            if (key == null || !key.contains(":legacy:")) continue;
            Object raw = entry.getValue();
            if (raw instanceof Boolean) {
                migrated.put(key, nowMs);
                surviving.add(new java.util.AbstractMap.SimpleImmutableEntry<>(key, nowMs));
            } else if (raw instanceof Number) {
                long ts = ((Number) raw).longValue();
                if (ts <= 0L || nowMs - ts > LEGACY_RETENTION_MS) {
                    removals.add(key);
                } else {
                    surviving.add(new java.util.AbstractMap.SimpleImmutableEntry<>(key, ts));
                }
            } else {
                removals.add(key);
            }
        }
        if (surviving.size() > MAX_LEGACY_KEYS) {
            surviving.sort(Comparator
                    .comparingLong((Map.Entry<String, Long> e) -> e.getValue())
                    .thenComparing(Map.Entry::getKey));
            int excess = surviving.size() - MAX_LEGACY_KEYS;
            for (int i = 0; i < excess; i++) {
                String victim = surviving.get(i).getKey();
                migrated.remove(victim);
                removals.add(victim);
            }
        }
        return new LegacyPrunePlan(migrated, removals);
    }

    /**
     * Returns true when a journaled command record represents a crash during execution rather
     * than an already-acknowledged entry, a completed entry waiting for ack, or an active
     * in-flight async command in this process.
     */
    public static boolean needsCrashRecovery(String id, JsonObject record, Set<String> inFlightIds) {
        if (id == null || record == null) return false;
        if (record.has("ack") || record.has("frame")) return false;
        return inFlightIds == null || !inFlightIds.contains(id);
    }

    /** Extracts a string field strictly, or returns {@code null}. */
    public static String stringField(JsonObject obj, String key) {
        if (obj == null || key == null) return null;
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString() ? el.getAsString() : null;
    }

    /** Extracts a numeric long field strictly, or returns {@code null}. */
    public static Long longField(JsonObject obj, String key) {
        if (obj == null || key == null) return null;
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) return null;
        try {
            return el.getAsLong();
        } catch (RuntimeException e) {
            return null;
        }
    }
}
