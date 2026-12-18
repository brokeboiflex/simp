package com.anytech.simp.workers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class DeviceBootSyncWorkerTest {
    @Test
    public void twoXxResponsesSucceedAtAnyAttempt() {
        for (int status : new int[] {200, 201, 202, 204}) {
            assertEquals(DeviceBootSyncWorker.Outcome.SUCCESS, DeviceBootSyncWorker.classifyHttpStatus(status, 0));
            assertEquals(DeviceBootSyncWorker.Outcome.SUCCESS, DeviceBootSyncWorker.classifyHttpStatus(status, 5));
        }
    }

    @Test
    public void fourXxResponsesFailImmediatelyWithoutRetrying() {
        for (int status : new int[] {400, 401, 403, 404, 422, 429}) {
            assertEquals(DeviceBootSyncWorker.Outcome.FAILURE, DeviceBootSyncWorker.classifyHttpStatus(status, 0));
        }
    }

    @Test
    public void fiveXxResponsesRetryUpToSixTotalAttemptsThenFail() {
        for (int attempt = 0; attempt < 5; attempt++) {
            assertTrue("attempt " + attempt, DeviceBootSyncWorker.shouldRetry(attempt));
            assertEquals(DeviceBootSyncWorker.Outcome.RETRY, DeviceBootSyncWorker.classifyHttpStatus(500, attempt));
            assertEquals(DeviceBootSyncWorker.Outcome.RETRY, DeviceBootSyncWorker.classifyHttpStatus(503, attempt));
        }
        assertFalse(DeviceBootSyncWorker.shouldRetry(5));
        assertFalse(DeviceBootSyncWorker.shouldRetry(6));
        assertEquals(DeviceBootSyncWorker.Outcome.FAILURE, DeviceBootSyncWorker.classifyHttpStatus(500, 5));
        assertEquals(DeviceBootSyncWorker.Outcome.FAILURE, DeviceBootSyncWorker.classifyHttpStatus(503, 6));
    }
}
