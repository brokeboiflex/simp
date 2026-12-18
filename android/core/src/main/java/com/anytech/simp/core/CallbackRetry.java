package com.anytech.simp.core;

import androidx.work.WorkRequest;
import java.util.concurrent.TimeUnit;

/** How a phone callback (sms-status, receive-sms) treats the server's answer. Contracts: spec/auth.md#revocation, spec/data-model.md. */
public final class CallbackRetry {
    private CallbackRetry() {}

    /** A callback keeps retrying at least as long as a command lives (spec/core/transport.md: 24 hours for SMS). */
    public static final long RETRY_WINDOW_MS = TimeUnit.HOURS.toMillis(24);
    /** The callback workers' first exponential backoff; WorkManager doubles it per retry up to its 5-hour cap. */
    public static final long INITIAL_BACKOFF_MS = TimeUnit.SECONDS.toMillis(10);
    /** Retries after the first run: the fewest whose summed backoff passes {@link #RETRY_WINDOW_MS} (15). */
    public static final int MAX_RETRIES = retriesToOutlast(RETRY_WINDOW_MS, INITIAL_BACKOFF_MS);

    /** 401 and 403 mean the device key is missing, revoked or not this device's: no retry can succeed. */
    public static boolean isFinal(int httpStatus) {
        return httpStatus == 401 || httpStatus == 403;
    }

    /**
     * Whether a callback that failed transiently may run again. {@code runAttemptCount} is WorkManager's
     * {@code getRunAttemptCount()} for the run that failed: 0 on the first run, then 1 per retry. Input data
     * cannot count retries because WorkManager hands every retry the original input unchanged.
     */
    public static boolean mayRetry(int runAttemptCount) {
        return runAttemptCount < MAX_RETRIES;
    }

    /**
     * WorkManager's exponential backoff before retry {@code retry} (1 for the first): the initial backoff
     * doubled {@code retry - 1} times, at most {@link WorkRequest#MAX_BACKOFF_MILLIS}. This mirrors
     * WorkSpec.calculateNextRunTime in work-runtime 2.9.
     */
    static long backoffBefore(int retry, long initialBackoffMs) {
        return Math.min((long) Math.scalb((float) initialBackoffMs, retry - 1), WorkRequest.MAX_BACKOFF_MILLIS);
    }

    /** The fewest retries whose summed backoff exceeds {@code windowMs}. */
    static int retriesToOutlast(long windowMs, long initialBackoffMs) {
        long waited = 0;
        int retries = 0;
        while (waited <= windowMs) waited += backoffBefore(++retries, initialBackoffMs);
        return retries;
    }
}
