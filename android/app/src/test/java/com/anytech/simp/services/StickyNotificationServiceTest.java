package com.anytech.simp.services;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class StickyNotificationServiceTest {
    @Test
    public void stopsRuntimeOnDestroyOnlyWhenUnlockedAndGatewayDisabled() {
        assertTrue(StickyNotificationService.shouldStopRuntimeOnDestroy(true, false));
        assertFalse(StickyNotificationService.shouldStopRuntimeOnDestroy(true, true));
        assertFalse(StickyNotificationService.shouldStopRuntimeOnDestroy(false, false));
        assertFalse(StickyNotificationService.shouldStopRuntimeOnDestroy(false, true));
    }
}
