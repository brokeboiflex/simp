package com.anytech.simp.core;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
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

    /** Maximum serialized UTF-8 byte length of a result wire frame per {@code spec/core/transport.md}. */
    public static final int MAX_RESULT_BYTES = 131_072;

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
