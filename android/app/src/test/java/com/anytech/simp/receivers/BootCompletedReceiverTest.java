package com.anytech.simp.receivers;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Intent;

import org.junit.Test;

public class BootCompletedReceiverTest {
    @Test
    public void handlesBootPackageReplacedAndQuickBootActions() {
        assertTrue(BootCompletedReceiver.isHandledAction(Intent.ACTION_BOOT_COMPLETED));
        assertTrue(BootCompletedReceiver.isHandledAction(Intent.ACTION_MY_PACKAGE_REPLACED));
        assertTrue(BootCompletedReceiver.isHandledAction(BootCompletedReceiver.ACTION_QUICKBOOT_POWERON));
        assertTrue(BootCompletedReceiver.isHandledAction("android.intent.action.QUICKBOOT_POWERON"));
    }

    @Test
    public void rejectsNullUnrelatedAndLockedBootActions() {
        assertFalse(BootCompletedReceiver.isHandledAction(null));
        assertFalse(BootCompletedReceiver.isHandledAction(""));
        assertFalse(BootCompletedReceiver.isHandledAction(Intent.ACTION_LOCKED_BOOT_COMPLETED));
        assertFalse(BootCompletedReceiver.isHandledAction(Intent.ACTION_PACKAGE_REPLACED));
        assertFalse(BootCompletedReceiver.isHandledAction("com.example.OTHER"));
    }
}
