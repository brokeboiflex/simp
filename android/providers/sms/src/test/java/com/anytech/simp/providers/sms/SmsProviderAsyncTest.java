package com.anytech.simp.providers.sms;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.anytech.simp.core.CapabilityProvider;
import com.google.gson.JsonObject;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class SmsProviderAsyncTest {

    @Test
    public void mmsSendRunsOffCallerThreadIsolatesParamsAndShutsDownOnStop() throws Exception {
        CountDownLatch enteredWorker = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        AtomicReference<String> workerThreadName = new AtomicReference<>();
        AtomicReference<String> seenSmsId = new AtomicReference<>();

        SmsProvider provider = new SmsProvider(params -> {
            workerThreadName.set(Thread.currentThread().getName());
            enteredWorker.countDown();
            assertTrue(releaseWorker.await(2, TimeUnit.SECONDS));
            seenSmsId.set(params.get("smsId").getAsString());
            JsonObject out = new JsonObject();
            out.addProperty("submitted", true);
            return out;
        });

        try {
            JsonObject input = new JsonObject();
            input.addProperty("smsId", "mms-123");

            CountDownLatch completed = new CountDownLatch(1);
            AtomicReference<JsonObject> resultRef = new AtomicReference<>();
            AtomicReference<String> errorRef = new AtomicReference<>();

            String callerThread = Thread.currentThread().getName();
            long startNs = System.nanoTime();
            provider.executeAsync("mms.send", input, new CapabilityProvider.ResultCallback() {
                @Override
                public void succeeded(JsonObject result) {
                    resultRef.set(result);
                    completed.countDown();
                }

                @Override
                public void failed(String error) {
                    errorRef.set(error);
                    completed.countDown();
                }
            });
            long submitElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);

            // Mutate caller's JsonObject right after executeAsync returns to prove deepCopy isolation.
            input.addProperty("smsId", "mutated-after-return");

            assertTrue("executeAsync(mms.send) must return immediately without blocking caller", submitElapsedMs < 500L);
            assertTrue("Background MMS task must start promptly", enteredWorker.await(1, TimeUnit.SECONDS));
            assertEquals("Callback must not fire while worker is blocked", 1L, completed.getCount());
            assertNotEquals(callerThread, workerThreadName.get());
            assertTrue(workerThreadName.get().startsWith("SIMP-mms-send-"));

            releaseWorker.countDown();
            assertTrue(completed.await(2, TimeUnit.SECONDS));
            assertNull(errorRef.get());
            assertTrue(resultRef.get().get("submitted").getAsBoolean());
            assertEquals("mms-123", seenSmsId.get());
        } finally {
            provider.stop();
        }

        // Failure propagation + lazy recreation after stop()
        SmsProvider failingProvider = new SmsProvider(params -> {
            throw new IllegalStateException("MMS carrier HTTP 500");
        });
        try {
            failingProvider.stop(); // stop before use, then verify lazy pool creation
            CountDownLatch failedLatch = new CountDownLatch(1);
            AtomicReference<String> capturedErr = new AtomicReference<>();
            failingProvider.executeAsync("mms.send", new JsonObject(), new CapabilityProvider.ResultCallback() {
                @Override
                public void succeeded(JsonObject result) {
                    failedLatch.countDown();
                }

                @Override
                public void failed(String error) {
                    capturedErr.set(error);
                    failedLatch.countDown();
                }
            });
            assertTrue(failedLatch.await(2, TimeUnit.SECONDS));
            assertEquals("MMS carrier HTTP 500", capturedErr.get());
        } finally {
            failingProvider.stop();
        }
    }

    @Test
    public void smsUnsealRunsOffCallerThreadIsolatesParamsAndShutsDownOnStop() throws Exception {
        CountDownLatch enteredWorker = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        AtomicReference<String> workerThreadName = new AtomicReference<>();
        AtomicReference<Integer> seenMaxCount = new AtomicReference<>();

        SmsProvider provider = new SmsProvider(null, params -> {
            workerThreadName.set(Thread.currentThread().getName());
            enteredWorker.countDown();
            assertTrue(releaseWorker.await(2, TimeUnit.SECONDS));
            seenMaxCount.set(params.get("maxCount").getAsInt());
            JsonObject out = new JsonObject();
            out.addProperty("unsealed", true);
            out.addProperty("maxCount", params.get("maxCount").getAsInt());
            out.addProperty("intervalMs", 1);
            out.addProperty("rebootRequired", true);
            out.addProperty("rebootScheduled", false);
            return out;
        });

        try {
            JsonObject input = new JsonObject();
            input.addProperty("maxCount", 999999);

            CountDownLatch completed = new CountDownLatch(1);
            AtomicReference<JsonObject> resultRef = new AtomicReference<>();
            AtomicReference<String> errorRef = new AtomicReference<>();

            String callerThread = Thread.currentThread().getName();
            provider.executeAsync("sms.unseal", input, new CapabilityProvider.ResultCallback() {
                @Override
                public void succeeded(JsonObject result) {
                    resultRef.set(result);
                    completed.countDown();
                }

                @Override
                public void failed(String error) {
                    errorRef.set(error);
                    completed.countDown();
                }
            });

            input.addProperty("maxCount", 42);

            assertTrue(enteredWorker.await(1, TimeUnit.SECONDS));
            assertNotEquals(callerThread, workerThreadName.get());
            assertTrue(workerThreadName.get().startsWith("SIMP-sms-admin-"));

            releaseWorker.countDown();
            assertTrue(completed.await(2, TimeUnit.SECONDS));
            assertNull(errorRef.get());
            assertEquals(Integer.valueOf(999999), seenMaxCount.get());
            assertTrue(resultRef.get().get("unsealed").getAsBoolean());
        } finally {
            provider.stop();
        }

        // Revoking sms grant (grantsChanged(false)) aborts an in-flight sms.unseal and rejects new ones until re-granted.
        CountDownLatch inFlight = new CountDownLatch(1);
        CountDownLatch neverReleased = new CountDownLatch(1);
        SmsProvider revocable = new SmsProvider(null, params -> {
            inFlight.countDown();
            neverReleased.await(5, TimeUnit.SECONDS);
            return new JsonObject();
        });
        try {
            CountDownLatch revokedDone = new CountDownLatch(1);
            AtomicReference<String> revokedErr = new AtomicReference<>();
            revocable.executeAsync("sms.unseal", new JsonObject(), new CapabilityProvider.ResultCallback() {
                @Override
                public void succeeded(JsonObject result) {
                    revokedDone.countDown();
                }

                @Override
                public void failed(String error) {
                    revokedErr.set(error);
                    revokedDone.countDown();
                }
            });
            assertTrue(inFlight.await(1, TimeUnit.SECONDS));
            revocable.grantsChanged(false);
            assertTrue("In-flight sms.unseal must abort promptly on grantsChanged(false)", revokedDone.await(1, TimeUnit.SECONDS));
            assertTrue(revokedErr.get() != null && !revokedErr.get().isEmpty());

            // Subsequent sms.unseal while revoked fails immediately before touching worker.
            CountDownLatch rejectedDone = new CountDownLatch(1);
            AtomicReference<String> rejectedErr = new AtomicReference<>();
            revocable.executeAsync("sms.unseal", new JsonObject(), new CapabilityProvider.ResultCallback() {
                @Override
                public void succeeded(JsonObject result) {
                    rejectedDone.countDown();
                }

                @Override
                public void failed(String error) {
                    rejectedErr.set(error);
                    rejectedDone.countDown();
                }
            });
            assertTrue(rejectedDone.await(1, TimeUnit.SECONDS));
            assertTrue(rejectedErr.get() != null && rejectedErr.get().contains("not available or granted"));

            // Re-granting restores normal execution.
            revocable.grantsChanged(true);
            neverReleased.countDown();
            CountDownLatch restoredDone = new CountDownLatch(1);
            AtomicReference<String> restoredErr = new AtomicReference<>();
            revocable.executeAsync("sms.unseal", new JsonObject(), new CapabilityProvider.ResultCallback() {
                @Override
                public void succeeded(JsonObject result) {
                    restoredDone.countDown();
                }

                @Override
                public void failed(String error) {
                    restoredErr.set(error);
                    restoredDone.countDown();
                }
            });
            assertTrue(restoredDone.await(1, TimeUnit.SECONDS));
            assertNull(restoredErr.get());
        } finally {
            revocable.stop();
        }
    }
}
