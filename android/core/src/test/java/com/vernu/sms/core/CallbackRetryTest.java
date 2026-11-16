package com.vernu.sms.core;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** spec/auth.md#revocation: a refused key ends the callback; anything else may still succeed later. */
public class CallbackRetryTest {
    @Test public void refusedKeysAreFinal() {
        assertTrue(CallbackRetry.isFinal(401));
        assertTrue(CallbackRetry.isFinal(403));
    }

    @Test public void otherAnswersStillRetry() {
        for (int status : new int[] {400, 404, 408, 409, 429, 500, 502, 503})
            assertFalse("HTTP " + status, CallbackRetry.isFinal(status));
    }
}
