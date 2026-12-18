package com.anytech.simp.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * spec/auth.md#revocation: a refused key ends the callback at once. spec/data-model.md: anything else is
 * retried until the summed backoff passes the 24-hour command lifetime.
 */
public class CallbackRetryTest {
    private static final long HOUR = 3_600_000L;

    @Test public void refusedKeysAreFinal() {
        assertTrue(CallbackRetry.isFinal(401));
        assertTrue(CallbackRetry.isFinal(403));
    }

    @Test public void otherAnswersStillRetry() {
        for (int status : new int[] {400, 404, 408, 409, 429, 500, 502, 503})
            assertFalse("HTTP " + status, CallbackRetry.isFinal(status));
    }

    /** WorkManager 2.9: 10 s doubled per retry, capped at 5 hours. */
    @Test public void backoffDoublesUpToWorkManagersCap() {
        assertEquals(10_000L, CallbackRetry.backoffBefore(1, CallbackRetry.INITIAL_BACKOFF_MS));
        assertEquals(20_000L, CallbackRetry.backoffBefore(2, CallbackRetry.INITIAL_BACKOFF_MS));
        assertEquals(10_240_000L, CallbackRetry.backoffBefore(11, CallbackRetry.INITIAL_BACKOFF_MS));
        assertEquals(5 * HOUR, CallbackRetry.backoffBefore(12, CallbackRetry.INITIAL_BACKOFF_MS));
        assertEquals(5 * HOUR, CallbackRetry.backoffBefore(40, CallbackRetry.INITIAL_BACKOFF_MS));
    }

    @Test public void retriesOutlastTheCommandLifetime() {
        assertEquals(24 * HOUR, CallbackRetry.RETRY_WINDOW_MS);
        assertEquals(15, CallbackRetry.MAX_RETRIES);
        long waited = 0;
        for (int retry = 1; retry < CallbackRetry.MAX_RETRIES; retry++)
            waited += CallbackRetry.backoffBefore(retry, CallbackRetry.INITIAL_BACKOFF_MS);
        // One retry fewer still ends inside the window; the last one starts after it.
        assertTrue("14 retries end at " + waited + " ms", waited <= CallbackRetry.RETRY_WINDOW_MS);
        waited += CallbackRetry.backoffBefore(CallbackRetry.MAX_RETRIES, CallbackRetry.INITIAL_BACKOFF_MS);
        assertTrue("15 retries end at " + waited + " ms", waited > CallbackRetry.RETRY_WINDOW_MS);
        assertEquals(92_470_000L, waited);
    }

    @Test public void theWindowSetsTheCountAtItsBoundary() {
        long fourteenRetries = 74_470_000L;
        assertEquals(14, CallbackRetry.retriesToOutlast(fourteenRetries - 1, CallbackRetry.INITIAL_BACKOFF_MS));
        assertEquals(15, CallbackRetry.retriesToOutlast(fourteenRetries, CallbackRetry.INITIAL_BACKOFF_MS));
    }

    /** WorkManager's getRunAttemptCount(): 0 on the first run, then one more per retry. */
    @Test public void transientFailuresRetryUntilTheLimitThenStop() {
        for (int runAttemptCount = 0; runAttemptCount < 15; runAttemptCount++)
            assertTrue("run attempt " + runAttemptCount, CallbackRetry.mayRetry(runAttemptCount));
        for (int runAttemptCount = 15; runAttemptCount < 40; runAttemptCount++)
            assertFalse("run attempt " + runAttemptCount, CallbackRetry.mayRetry(runAttemptCount));
    }
}
