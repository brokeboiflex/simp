package com.anytech.simp.mms;

import androidx.work.Data;

import com.anytech.simp.dtos.SMSDTO;
import com.anytech.simp.workers.SMSReceivedWorker;

import org.junit.Test;

import java.util.UUID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class InboundSmsIdempotencyTest {
    @Test
    public void inboundMmsIdIsDeterministicPerDeviceAndRow() {
        String devA = "11111111-2222-4333-8444-555555555555";
        String devB = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";

        String first = MmsInbox.inboundMmsId(devA, 42L, 1700000000L);
        String retryUpper = MmsInbox.inboundMmsId(devA.toUpperCase(), 42L, 1700000000L);
        String otherDevice = MmsInbox.inboundMmsId(devB, 42L, 1700000000L);
        String otherRow = MmsInbox.inboundMmsId(devA, 43L, 1700000000L);

        assertEquals(UUID.fromString(first).toString(), first);
        assertEquals(first, retryUpper);
        assertNotEquals(first, otherDevice);
        assertNotEquals(first, otherRow);
    }

    @Test
    public void multiPartAngleBracketAndChineseSmsFitWorkManagerDataAndRoundTripIntact() throws Exception {
        String devId = "11111111-2222-4333-8444-555555555555";

        // Case 1: 15 SMS segments of '<' characters (previously HTML-escaped 6x to >14 KB, crashing Data.Builder.build()).
        StringBuilder angleBody = new StringBuilder();
        for (int i = 0; i < 15 * 153; i++) {
            angleBody.append('<');
        }
        SMSDTO angleDto = new SMSDTO();
        angleDto.setSmsId(UUID.randomUUID().toString());
        angleDto.setSender("+15551230001");
        angleDto.setMessage(angleBody.toString());
        angleDto.setReceivedAtInMillis(1700000123456L);

        Data angleData = SMSReceivedWorker.buildWorkInputData(null, devId, angleDto);
        assertTrue(angleData.toByteArray().length < Data.MAX_DATA_BYTES);
        SMSDTO loadedAngle = SMSReceivedWorker.loadPayload(null, angleData);
        assertNotNull(loadedAngle);
        assertEquals(angleDto.getSmsId(), loadedAngle.getSmsId());
        assertEquals(angleDto.getSender(), loadedAngle.getSender());
        assertEquals(angleDto.getMessage(), loadedAngle.getMessage());
        assertEquals(angleDto.getReceivedAtInMillis(), loadedAngle.getReceivedAtInMillis());
        SMSReceivedWorker.deletePayloadFile(null, angleData);

        // Case 2: 60 SMS segments of Chinese characters (~4,020 chars = >12 KB UTF-8, spilling to file cleanly).
        StringBuilder cjkBody = new StringBuilder();
        for (int i = 0; i < 60 * 67; i++) {
            cjkBody.append('中');
        }
        SMSDTO cjkDto = new SMSDTO();
        cjkDto.setSmsId(UUID.randomUUID().toString());
        cjkDto.setSender("+8613800138000");
        cjkDto.setMessage(cjkBody.toString());
        cjkDto.setReceivedAtInMillis(1700000789012L);

        Data cjkData = SMSReceivedWorker.buildWorkInputData(null, devId, cjkDto);
        assertNotNull(cjkData.getString(SMSReceivedWorker.KEY_SMS_DTO_FILE));
        assertNull(cjkData.getString(SMSReceivedWorker.KEY_SMS_DTO));
        assertTrue(cjkData.toByteArray().length < 512);

        // Payload remains readable across retries until deletePayloadFile is called on terminal outcome.
        SMSDTO retry1 = SMSReceivedWorker.loadPayload(null, cjkData);
        SMSDTO retry2 = SMSReceivedWorker.loadPayload(null, cjkData);
        assertNotNull(retry1);
        assertNotNull(retry2);
        assertEquals(cjkDto.getSmsId(), retry1.getSmsId());
        assertEquals(cjkDto.getMessage(), retry1.getMessage());
        assertEquals(cjkDto.getMessage(), retry2.getMessage());

        SMSReceivedWorker.deletePayloadFile(null, cjkData);
        assertNull(SMSReceivedWorker.loadPayload(null, cjkData));
    }
}
