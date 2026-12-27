package com.anytech.simp.workers;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class GatewayWatchdogWorkerTest {
    @Test
    public void recoversOnlyWhenUnlockedEnabledRegisteredAndOffline() {
        assertTrue(GatewayWatchdogWorker.shouldRecover(true, true, "dev-1", "key-1", false));
        assertFalse(GatewayWatchdogWorker.shouldRecover(false, true, "dev-1", "key-1", false));
        assertFalse(GatewayWatchdogWorker.shouldRecover(true, false, "dev-1", "key-1", false));
        assertFalse(GatewayWatchdogWorker.shouldRecover(true, true, "", "key-1", false));
        assertFalse(GatewayWatchdogWorker.shouldRecover(true, true, null, "key-1", false));
        assertFalse(GatewayWatchdogWorker.shouldRecover(true, true, "dev-1", "", false));
        assertFalse(GatewayWatchdogWorker.shouldRecover(true, true, "dev-1", null, false));
        assertFalse(GatewayWatchdogWorker.shouldRecover(true, true, "dev-1", "key-1", true));
    }

    @Test
    public void syncsPendingFcmTokenWheneverUnlockedRegisteredAndPendingTokenPresent() {
        assertTrue(GatewayWatchdogWorker.hasPendingFcmTokenToSync(true, "dev-1", "key-1", "tok-1"));
        assertFalse(GatewayWatchdogWorker.hasPendingFcmTokenToSync(false, "dev-1", "key-1", "tok-1"));
        assertFalse(GatewayWatchdogWorker.hasPendingFcmTokenToSync(true, "", "key-1", "tok-1"));
        assertFalse(GatewayWatchdogWorker.hasPendingFcmTokenToSync(true, null, "key-1", "tok-1"));
        assertFalse(GatewayWatchdogWorker.hasPendingFcmTokenToSync(true, "dev-1", "", "tok-1"));
        assertFalse(GatewayWatchdogWorker.hasPendingFcmTokenToSync(true, "dev-1", null, "tok-1"));
        assertFalse(GatewayWatchdogWorker.hasPendingFcmTokenToSync(true, "dev-1", "key-1", ""));
        assertFalse(GatewayWatchdogWorker.hasPendingFcmTokenToSync(true, "dev-1", "key-1", null));
    }
}
