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
}
