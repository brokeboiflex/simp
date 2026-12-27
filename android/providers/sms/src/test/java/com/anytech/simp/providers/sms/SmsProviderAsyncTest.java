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
}
