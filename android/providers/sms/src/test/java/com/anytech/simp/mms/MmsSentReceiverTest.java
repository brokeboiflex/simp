package com.anytech.simp.mms;

import static org.junit.Assert.*;

import android.app.Activity;
import org.junit.Test;

/** spec/modules/sms/README.md, MMS step 4. */
public class MmsSentReceiverTest {
    // m-send-conf: message type, transaction ID, version 1.2, response status.
    private static byte[] confirmation(int status) {
        return new byte[]{(byte) 0x8C, (byte) 0x81, (byte) 0x98, 'T', 0, (byte) 0x8D, (byte) 0x92, (byte) 0x92, (byte) status};
    }

    @Test public void acceptedByTheMmsCenterIsSent() {
        MmsSentReceiver.Outcome outcome = MmsSentReceiver.outcome(Activity.RESULT_OK, confirmation(0x80));
        assertTrue(outcome.sent);
        assertNull(outcome.errorCode);
    }

    @Test public void androidSuccessWithoutAConfirmationIsSent() {
        assertTrue(MmsSentReceiver.outcome(Activity.RESULT_OK, null).sent);
    }

    @Test public void carrierRejectionFailsWithItsDecimalStatus() {
        MmsSentReceiver.Outcome outcome = MmsSentReceiver.outcome(Activity.RESULT_OK, confirmation(0xE3));
        assertFalse(outcome.sent);
        assertEquals("mms-response-227", outcome.errorCode);
        assertTrue(outcome.errorMessage, outcome.errorMessage.contains("0xe3"));
        assertFalse(outcome.needsMobileData);
    }

    @Test public void androidErrorsUseTheirNamesAndFlagMobileData() {
        MmsSentReceiver.Outcome disabled = MmsSentReceiver.outcome(11, null);
        assertEquals("MMS_ERROR_DATA_DISABLED", disabled.errorCode);
        assertTrue(disabled.needsMobileData);
        assertTrue(MmsSentReceiver.outcome(8, null).needsMobileData);
        MmsSentReceiver.Outcome http = MmsSentReceiver.outcome(4, null);
        assertEquals("MMS_ERROR_HTTP_FAILURE", http.errorCode);
        assertFalse(http.needsMobileData);
        assertEquals("MMS_ERROR_TOO_LARGE_FOR_TRANSPORT", MmsSentReceiver.outcome(13, null).errorCode);
        assertEquals("MMS_ERROR_99", MmsSentReceiver.outcome(99, null).errorCode);
    }
}
