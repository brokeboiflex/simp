package com.anytech.simp.core;

import android.content.Context;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import static org.junit.Assert.*;

public class JournalRecordsTest {
    @Test public void markAcknowledgedStripsLargeResultFrame() {
        JsonObject screenshot = new JsonObject();
        screenshot.addProperty("data", new String(new char[100_000]).replace('\0', 'A'));
        JsonObject frame = JournalRecords.buildResult("cmd-1", "succeeded", null, screenshot);
        JsonObject record = new JsonObject();
        record.addProperty("id", "cmd-1");
        record.addProperty("expiresAt", 5_000L);
        record.add("frame", frame);

        JsonObject compacted = JournalRecords.markAcknowledged(record);
        assertTrue(compacted.get("ack").getAsBoolean());
        assertFalse("Acked record must drop frame to avoid SharedPreferences bloat", compacted.has("frame"));
        assertEquals("cmd-1", compacted.get("id").getAsString());
        assertEquals(5_000L, compacted.get("expiresAt").getAsLong());
        assertTrue("Original record should remain unmutated", record.has("frame"));
    }

    @Test public void isExpiredAckChecksBothAckAndExpiry() {
        JsonObject unacked = new JsonObject();
        unacked.addProperty("id", "cmd-1");
        unacked.addProperty("expiresAt", 100L);
        assertFalse(JournalRecords.isExpiredAck(unacked, 200L));

        JsonObject ackedFuture = JournalRecords.markAcknowledged(unacked);
        assertFalse(JournalRecords.isExpiredAck(ackedFuture, 50L));
        assertTrue(JournalRecords.isExpiredAck(ackedFuture, 101L));
    }

    @Test public void needsCrashRecoverySkipsInFlightAsyncCommands() {
        JsonObject record = new JsonObject();
        record.addProperty("id", "cmd-async");
        record.addProperty("expiresAt", 9_999L);

        Set<String> inFlight = new HashSet<>(Collections.singletonList("cmd-async"));
        assertFalse("Active async command must not be marked indeterminate", JournalRecords.needsCrashRecovery("cmd-async", record, inFlight));
        assertTrue("Unclaimed record after restart must be marked indeterminate", JournalRecords.needsCrashRecovery("cmd-async", record, Collections.emptySet()));

        JsonObject completed = record.deepCopy();
        completed.add("frame", JournalRecords.buildResult("cmd-async", "succeeded", null, new JsonObject()));
        assertFalse(JournalRecords.needsCrashRecovery("cmd-async", completed, Collections.emptySet()));
        assertFalse(JournalRecords.needsCrashRecovery("cmd-async", JournalRecords.markAcknowledged(completed), Collections.emptySet()));
    }

    @Test public void boundResultFrameRejectsOversizedPayload() {
        JsonObject okPayload = new JsonObject();
        okPayload.addProperty("ok", true);
        JsonObject ok = JournalRecords.buildResult("c1", "succeeded", null, okPayload);
        assertEquals("succeeded", JournalRecords.boundResultFrame("c1", ok).get("status").getAsString());

        JsonObject hugePayload = new JsonObject();
        hugePayload.addProperty("data", new String(new char[JournalRecords.MAX_RESULT_BYTES]).replace('\0', 'x'));
        JsonObject huge = JournalRecords.buildResult("c2", "succeeded", null, hugePayload);
        JsonObject bounded = JournalRecords.boundResultFrame("c2", huge);
        assertEquals("failed", bounded.get("status").getAsString());
        assertFalse(bounded.has("result"));
        assertTrue(EventJournal.utf8ByteLength(bounded) <= JournalRecords.MAX_RESULT_BYTES);
    }

    @Test public void capabilityProviderDefaultExecuteAsyncDelegatesSynchronouslyAndCapturesErrors() throws Exception {
        CapabilityProvider okProvider = new CapabilityProvider() {
            @Override public String name() { return "ok"; }
            @Override public void start(Context context, GatewayRuntime host) {}
            @Override public JsonObject execute(String type, JsonObject params) {
                JsonObject out = new JsonObject();
                out.addProperty("type", type);
                return out;
            }
            @Override public JsonObject health() { return new JsonObject(); }
            @Override public void stop() {}
        };
        AtomicReference<JsonObject> result = new AtomicReference<>();
        okProvider.executeAsync("sms.send", new JsonObject(), new CapabilityProvider.ResultCallback() {
            @Override public void succeeded(JsonObject r) { result.set(r); }
            @Override public void failed(String error) { fail(error); }
        });
        assertEquals("sms.send", result.get().get("type").getAsString());

        CapabilityProvider failProvider = new CapabilityProvider() {
            @Override public String name() { return "fail"; }
            @Override public void start(Context context, GatewayRuntime host) {}
            @Override public JsonObject execute(String type, JsonObject params) {
                throw new IllegalStateException("boom");
            }
            @Override public JsonObject health() { return new JsonObject(); }
            @Override public void stop() {}
        };
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> error = new AtomicReference<>();
        failProvider.executeAsync("sms.send", new JsonObject(), new CapabilityProvider.ResultCallback() {
            @Override public void succeeded(JsonObject r) { fail("Expected failure"); }
            @Override public void failed(String err) { error.set(err); latch.countDown(); }
        });
        assertTrue(latch.await(1, TimeUnit.SECONDS));
        assertEquals("boom", error.get());
    }

    @Test public void dispatchClaimedPreventsFalseIndeterminateOnSyncFailureSyncSuccessAndAsyncFlight() throws Exception {
        Map<String, String> store = new HashMap<>();
        Set<String> inFlight = new HashSet<>();
        List<Runnable> deferredWork = new ArrayList<>();
        Executor deferredExecutor = deferredWork::add;
        List<JsonObject> sent = new ArrayList<>();

        // 1. Synchronous pre-dispatch failure (before deferredWork drains, simulating pullPending -> replay()).
        AtomicBoolean claimedBeforeCommit = new AtomicBoolean(false);
        JournalRecords.dispatchClaimed(
                "cmd-expired",
                "d:command:cmd-expired",
                100L,
                inFlight,
                deferredExecutor,
                (key, value) -> {
                    if (!store.containsKey(key)) claimedBeforeCommit.set(inFlight.contains("cmd-expired"));
                    store.put(key, value);
                    return true;
                },
                sent::add,
                cb -> { throw new IllegalStateException("Command expired"); });
        assertTrue("id must be in inFlight before unclaimed record commits", claimedBeforeCommit.get());
        assertFalse("Sync failure must drain inFlight synchronously", inFlight.contains("cmd-expired"));
        assertTrue("No work.execute hop needed for sync pre-dispatch error", deferredWork.isEmpty());
        JsonObject expiredRecord = JsonParser.parseString(store.get("d:command:cmd-expired")).getAsJsonObject();
        assertFalse(JournalRecords.needsCrashRecovery("cmd-expired", expiredRecord, inFlight));
        assertEquals("failed", expiredRecord.getAsJsonObject("frame").get("status").getAsString());
        assertEquals("failed", sent.get(0).get("status").getAsString());

        // 2. Synchronous provider completion persists immediately before replay().
        JournalRecords.dispatchClaimed(
                "cmd-sync",
                "d:command:cmd-sync",
                9_999L,
                inFlight,
                deferredExecutor,
                (key, value) -> { store.put(key, value); return true; },
                sent::add,
                cb -> {
                    JsonObject out = new JsonObject();
                    out.addProperty("ok", true);
                    cb.succeeded(out);
                });
        assertFalse(inFlight.contains("cmd-sync"));
        assertTrue(deferredWork.isEmpty());
        JsonObject syncRecord = JsonParser.parseString(store.get("d:command:cmd-sync")).getAsJsonObject();
        assertFalse(JournalRecords.needsCrashRecovery("cmd-sync", syncRecord, inFlight));
        assertEquals("succeeded", syncRecord.getAsJsonObject("frame").get("status").getAsString());

        // 3. Async provider running on another thread stays protected in inFlight until deferredWork runs.
        java.util.concurrent.ExecutorService bg = Executors.newSingleThreadExecutor();
        CountDownLatch callbackPosted = new CountDownLatch(1);
        Executor postingExecutor = r -> { deferredWork.add(r); callbackPosted.countDown(); };
        try {
            JournalRecords.dispatchClaimed(
                    "cmd-async",
                    "d:command:cmd-async",
                    9_999L,
                    inFlight,
                    postingExecutor,
                    (key, value) -> { store.put(key, value); return true; },
                    sent::add,
                    cb -> bg.execute(() -> cb.succeeded(new JsonObject())));
            assertTrue("Async command must stay in inFlight before completion runs on work", inFlight.contains("cmd-async"));
            JsonObject asyncBefore = JsonParser.parseString(store.get("d:command:cmd-async")).getAsJsonObject();
            assertFalse("Immediate replay() must NOT mark active async command indeterminate",
                    JournalRecords.needsCrashRecovery("cmd-async", asyncBefore, inFlight));
            assertTrue(callbackPosted.await(1, TimeUnit.SECONDS));
            assertEquals(1, deferredWork.size());
            deferredWork.remove(0).run();
            assertFalse(inFlight.contains("cmd-async"));
            JsonObject asyncAfter = JsonParser.parseString(store.get("d:command:cmd-async")).getAsJsonObject();
            assertEquals("succeeded", asyncAfter.getAsJsonObject("frame").get("status").getAsString());
        } finally {
            bg.shutdownNow();
        }
    }

    @Test public void classifiesPermanentHttpResultRejectionsAndPrunesStaleCommandAndLegacyEntries() {
        assertEquals(JournalRecords.ResultSendOutcome.DELIVERED, JournalRecords.classifyHttpResultStatus(200));
        assertEquals(JournalRecords.ResultSendOutcome.REJECTED_PERMANENT, JournalRecords.classifyHttpResultStatus(400));
        assertEquals(JournalRecords.ResultSendOutcome.REJECTED_PERMANENT, JournalRecords.classifyHttpResultStatus(404));
        assertEquals(JournalRecords.ResultSendOutcome.REJECTED_PERMANENT, JournalRecords.classifyHttpResultStatus(409));
        assertEquals(JournalRecords.ResultSendOutcome.FAILED_TRANSIENT, JournalRecords.classifyHttpResultStatus(401));
        assertEquals(JournalRecords.ResultSendOutcome.FAILED_TRANSIENT, JournalRecords.classifyHttpResultStatus(403));
        assertEquals(JournalRecords.ResultSendOutcome.FAILED_TRANSIENT, JournalRecords.classifyHttpResultStatus(429));
        assertEquals(JournalRecords.ResultSendOutcome.FAILED_TRANSIENT, JournalRecords.classifyHttpResultStatus(503));

        JsonObject unacked = new JsonObject();
        unacked.addProperty("id", "cmd-orphan");
        unacked.addProperty("expiresAt", 1_000L);
        long stillRecent = 1_000L + JournalRecords.MAX_UNACKED_RETENTION_PAST_EXPIRY_MS;
        long staleNow = stillRecent + 1L;
        assertFalse(JournalRecords.isStaleUnackedCommand("cmd-orphan", unacked, stillRecent, Collections.emptySet()));
        assertFalse(JournalRecords.isStaleUnackedCommand("cmd-orphan", unacked, staleNow, Collections.singleton("cmd-orphan")));
        assertTrue(JournalRecords.isStaleUnackedCommand("cmd-orphan", unacked, staleNow, Collections.emptySet()));

        long now = 1_800_000_000_000L;
        Map<String, Object> journalMap = new HashMap<>();
        journalMap.put("device:d1:legacy:bool-old", Boolean.TRUE);
        journalMap.put("device:d1:legacy:fresh", now - 5_000L);
        journalMap.put("device:d1:legacy:expired", now - JournalRecords.LEGACY_RETENTION_MS - 1L);
        journalMap.put("device:d1:command:c1", "{}");

        JournalRecords.LegacyPrunePlan plan = JournalRecords.planLegacyPrune(journalMap, now);
        assertEquals(Long.valueOf(now), plan.migratedTimestamps.get("device:d1:legacy:bool-old"));
        assertEquals(Collections.singletonList("device:d1:legacy:expired"), plan.keysToRemove);
    }

    @Test public void httpResultBodyPreservesCommandIdStatusResultAndErrorWhileStrippingKind() {
        assertEquals(0, JournalRecords.httpResultBody(null).size());

        JsonObject nested = new JsonObject();
        nested.addProperty("count", 2);
        JsonObject output = new JsonObject();
        output.addProperty("dispatched", true);
        output.add("nested", nested);

        JsonObject succeededFrame = JournalRecords.buildResult(
                "00000000-0000-4000-8000-000000000001", "succeeded", null, output);
        JsonObject succeededHttp = JournalRecords.httpResultBody(succeededFrame);
        assertEquals(
                new HashSet<>(java.util.Arrays.asList("commandId", "status", "result")),
                succeededHttp.keySet());
        assertFalse("HTTP result body must never include kind", succeededHttp.has("kind"));
        assertEquals("00000000-0000-4000-8000-000000000001", succeededHttp.get("commandId").getAsString());
        assertEquals("succeeded", succeededHttp.get("status").getAsString());
        assertTrue(succeededHttp.getAsJsonObject("result").get("dispatched").getAsBoolean());
        assertEquals(2, succeededHttp.getAsJsonObject("result").getAsJsonObject("nested").get("count").getAsInt());

        // Deep copy isolation: mutating returned HTTP body must not mutate the cached WS frame.
        succeededHttp.getAsJsonObject("result").getAsJsonObject("nested").addProperty("count", 99);
        assertEquals("result", succeededFrame.get("kind").getAsString());
        assertEquals(2, succeededFrame.getAsJsonObject("result").getAsJsonObject("nested").get("count").getAsInt());

        JsonObject failedFrame = JournalRecords.buildResult(
                "00000000-0000-4000-8000-000000000002", "failed", "SIM_NOT_AVAILABLE", null);
        JsonObject failedHttp = JournalRecords.httpResultBody(failedFrame);
        assertEquals(
                new HashSet<>(java.util.Arrays.asList("commandId", "status", "error")),
                failedHttp.keySet());
        assertFalse(failedHttp.has("kind"));
        assertFalse(failedHttp.has("result"));
        assertEquals("failed", failedHttp.get("status").getAsString());
        assertEquals("SIM_NOT_AVAILABLE", failedHttp.get("error").getAsString());

        JsonObject withExtra = JournalRecords.buildResult(
                "00000000-0000-4000-8000-000000000003", "indeterminate", "App restarted", output);
        withExtra.addProperty("order", 7L);
        withExtra.addProperty("ack", false);
        JsonObject bothHttp = JournalRecords.httpResultBody(withExtra);
        assertEquals(
                new HashSet<>(java.util.Arrays.asList("commandId", "status", "result", "error")),
                bothHttp.keySet());
        assertFalse(bothHttp.has("kind"));
        assertFalse(bothHttp.has("order"));
        assertFalse(bothHttp.has("ack"));
        assertEquals("indeterminate", bothHttp.get("status").getAsString());
        assertEquals("App restarted", bothHttp.get("error").getAsString());
        assertTrue(bothHttp.getAsJsonObject("result").get("dispatched").getAsBoolean());
    }
}
