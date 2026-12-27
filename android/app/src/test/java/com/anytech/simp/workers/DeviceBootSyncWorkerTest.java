package com.anytech.simp.workers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.anytech.simp.core.CallbackRetry;

import org.junit.Test;

public class DeviceBootSyncWorkerTest {
    @Test
    public void maxRetriesMatchesCallbackRetry24HourWindow() {
        assertEquals(15, CallbackRetry.MAX_RETRIES);
        assertEquals(CallbackRetry.MAX_RETRIES, DeviceBootSyncWorker.MAX_RETRIES);
    }

    @Test
    public void twoXxResponsesSucceedAtAnyAttemptAndClearPendingToken() {
        for (int status : new int[] {200, 201, 202, 204}) {
            assertFalse("HTTP " + status, DeviceBootSyncWorker.isTransientHttpStatus(status));
            assertEquals(DeviceBootSyncWorker.Outcome.SUCCESS, DeviceBootSyncWorker.classifyHttpStatus(status, 0));
            assertEquals(DeviceBootSyncWorker.Outcome.SUCCESS, DeviceBootSyncWorker.classifyHttpStatus(status, 5));
            assertEquals(
                    DeviceBootSyncWorker.Outcome.SUCCESS,
                    DeviceBootSyncWorker.classifyHttpStatus(status, CallbackRetry.MAX_RETRIES)
            );
            assertTrue("HTTP " + status, DeviceBootSyncWorker.shouldClearPendingToken(status));
        }
    }

    @Test
    public void permanentFourXxResponsesFailImmediatelyAndClearPendingToken() {
        for (int status : new int[] {400, 401, 403, 404, 422}) {
            assertFalse("HTTP " + status, DeviceBootSyncWorker.isTransientHttpStatus(status));
            assertEquals(DeviceBootSyncWorker.Outcome.FAILURE, DeviceBootSyncWorker.classifyHttpStatus(status, 0));
            assertTrue("HTTP " + status, DeviceBootSyncWorker.shouldClearPendingToken(status));
        }
    }

    @Test
    public void transientHttpResponsesRetryAcross24HourWindowAndNeverClearPendingToken() {
        int[] transientStatuses = new int[] {408, 429, 500, 502, 503, 504};
        for (int attempt = 0; attempt < CallbackRetry.MAX_RETRIES; attempt++) {
            assertTrue("attempt " + attempt, DeviceBootSyncWorker.shouldRetry(attempt));
            for (int status : transientStatuses) {
                assertTrue("HTTP " + status, DeviceBootSyncWorker.isTransientHttpStatus(status));
                assertEquals(
                        "HTTP " + status + " attempt " + attempt,
                        DeviceBootSyncWorker.Outcome.RETRY,
                        DeviceBootSyncWorker.classifyHttpStatus(status, attempt)
                );
                assertFalse("HTTP " + status, DeviceBootSyncWorker.shouldClearPendingToken(status));
            }
        }
        assertFalse(DeviceBootSyncWorker.shouldRetry(CallbackRetry.MAX_RETRIES));
        assertFalse(DeviceBootSyncWorker.shouldRetry(CallbackRetry.MAX_RETRIES + 1));
        for (int status : transientStatuses) {
            assertEquals(
                    "HTTP " + status + " exhausted",
                    DeviceBootSyncWorker.Outcome.FAILURE,
                    DeviceBootSyncWorker.classifyHttpStatus(status, CallbackRetry.MAX_RETRIES)
            );
            assertEquals(
                    "HTTP " + status + " past exhausted",
                    DeviceBootSyncWorker.Outcome.FAILURE,
                    DeviceBootSyncWorker.classifyHttpStatus(status, CallbackRetry.MAX_RETRIES + 1)
            );
            assertFalse("HTTP " + status, DeviceBootSyncWorker.shouldClearPendingToken(status));
        }
    }

    @Test
    public void tokenRefreshSyncsWheneverRegisteredAndSelectsNewestFallbackToken() {
        // Unregistered phone never syncs even on token refresh.
        assertFalse(DeviceBootSyncWorker.shouldSync(true, true, "tok-1", "tok-1", "", "key"));
        assertFalse(DeviceBootSyncWorker.shouldSync(true, true, "tok-1", "tok-1", "dev", ""));

        // Plain boot sync honors gatewayEnabled, whereas rotated token refresh syncs whenever registered.
        assertFalse(DeviceBootSyncWorker.shouldSync(false, false, "", null, "dev-1", "key-1"));
        assertTrue(DeviceBootSyncWorker.shouldSync(true, false, "", null, "dev-1", "key-1"));
        assertTrue(DeviceBootSyncWorker.shouldSync(false, true, "", "tok-in", "dev-1", "key-1"));
        assertTrue(DeviceBootSyncWorker.shouldSync(false, false, "tok-pref", null, "dev-1", "key-1"));

        // Token resolution prefers live token, falling back to persisted pending token, then inputData token.
        assertEquals("live-tok", DeviceBootSyncWorker.selectEffectiveToken("live-tok", "pref-tok", "input-tok"));
        assertEquals("pref-tok", DeviceBootSyncWorker.selectEffectiveToken("", "pref-tok", "input-tok"));
        assertEquals("pref-tok", DeviceBootSyncWorker.selectEffectiveToken(null, "pref-tok", "input-tok"));
        assertEquals("input-tok", DeviceBootSyncWorker.selectEffectiveToken(null, "", "input-tok"));
        assertNull(DeviceBootSyncWorker.selectEffectiveToken(null, "", ""));
    }
}
