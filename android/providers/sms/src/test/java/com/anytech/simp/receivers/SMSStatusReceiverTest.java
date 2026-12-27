package com.anytech.simp.receivers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.provider.Telephony;

import com.anytech.simp.dtos.SMSDTO;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;

public class SMSStatusReceiverTest {

    /**
     * Builds a real 3GPP TS 23.040 §9.2.2.3 {@code SMS-STATUS-REPORT} PDU with optional SMSC (SCA)
     * header and an odd-digit international recipient address ({@code +48123456789}, 11 digits = 6 BCD bytes).
     */
    private static byte[] build3gppStatusReportPdu(boolean includeSmsc, int tpStatus) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (includeSmsc) {
            // 7-octet SMSC: TOA 0x91 + 6 BCD octets (+48601000310)
            out.write(0x07);
            out.write(0x91);
            out.write(new byte[]{(byte) 0x84, 0x06, 0x01, 0x00, 0x30, 0x01}, 0, 6);
        } else {
            out.write(0x00);
        }
        // First octet: TP-MTI = 0x02 (SMS-STATUS-REPORT), TP-MMS = 1 (0x04) => 0x06
        out.write(0x06);
        // TP-MR
        out.write(0x2A);
        // TP-RA: 11 semi-octets (digits), TOA 0x91, 6 BCD octets (+48123456789)
        out.write(11);
        out.write(0x91);
        out.write(new byte[]{(byte) 0x84, 0x21, 0x43, 0x65, (byte) 0x87, (byte) 0xF9}, 0, 6);
        // TP-SCTS (7 octets)
        out.write(new byte[]{0x62, 0x21, 0x52, 0x12, 0x00, 0x00, 0x04}, 0, 7);
        // TP-DT (7 octets)
        out.write(new byte[]{0x62, 0x21, 0x52, 0x12, 0x00, 0x10, 0x04}, 0, 7);
        // TP-Status
        out.write(tpStatus & 0xFF);
        return out.toByteArray();
    }

    /**
     * Builds Android's serialized 3GPP2 {@code SmsEnvelope} delivery-report PDU carrying
     * 3GPP2 C.S0015-B §4.5.21 {@code SUBPARAM_MESSAGE_STATUS (0x14)}.
     */
    private static byte[] build3gpp2StatusReportPdu(int errorClass, int statusCode) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(out)) {
            dos.writeInt(0x1002); // TELESERVICE_WMT
            dos.writeInt(0); // servicePresent
            dos.writeInt(0); // serviceCategory
            dos.writeByte(0); // digitMode
            dos.writeByte(0); // numberMode
            dos.writeByte(0); // numberType
            dos.writeByte(0); // numberPlan
            dos.writeByte(4); // 4 address digits
            dos.write(new byte[]{1, 2, 3, 4});
            dos.writeInt(0); // bearerReply
            dos.writeByte(0); // replySeqNo
            dos.writeByte(0); // envelope errorClass
            dos.writeByte(0); // causeCode

            // Bearer data TLV: Message Identifier (0x00, 3B) + Message Status (0x14, 1B)
            byte statusOctet = (byte) (((errorClass & 0x03) << 6) | (statusCode & 0x3F));
            byte[] bearer = new byte[]{
                    0x00, 0x03, 0x20, 0x00, 0x10,
                    0x14, 0x01, statusOctet
            };
            dos.writeInt(bearer.length);
            dos.write(bearer);
        }
        return out.toByteArray();
    }

    @Test
    public void gsmStatusReportDelivered0x00AndForwarded0x01ReportDelivered() {
        long now = 1_700_000_123_456L;
        for (int tpStatus : new int[]{0x00, 0x01, 0x1F}) {
            for (boolean withSmsc : new boolean[]{true, false}) {
                SMSDTO dto = new SMSDTO();
                dto.setSmsId("sms-" + tpStatus);
                byte[] pdu = build3gppStatusReportPdu(withSmsc, tpStatus);
                assertEquals(Integer.valueOf(tpStatus), SMSStatusReceiver.parse3gppStatusReportTpStatus(pdu));
                assertTrue(SMSStatusReceiver.applyDeliveredStatus(Activity.RESULT_OK, dto, pdu, "3gpp", now));
                assertEquals("DELIVERED", dto.getStatus());
                assertEquals(now, dto.getDeliveredAtInMillis());
                assertNull(dto.getErrorCode());
            }
        }
    }

    @Test
    public void gsmStatusReportInterimPending0x20To0x3fIsIgnoredWithoutTerminalUpdate() {
        long now = 1_700_000_200_000L;
        for (int tpStatus : new int[]{0x20, 0x25, 0x3F}) {
            SMSDTO dto = new SMSDTO();
            dto.setSmsId("sms-pending-" + tpStatus);
            byte[] pdu = build3gppStatusReportPdu(true, tpStatus);
            assertFalse(
                    "Interim pending TP-Status 0x" + Integer.toHexString(tpStatus) + " must not enqueue update",
                    SMSStatusReceiver.applyDeliveredStatus(Activity.RESULT_OK, dto, pdu, "3gpp", now)
            );
            assertNull(dto.getStatus());
            assertEquals(0L, dto.getDeliveredAtInMillis());
        }
    }

    private static final java.util.Set<String> SPEC_VALID_STATUSES = new java.util.HashSet<>(
            java.util.Arrays.asList("pending", "sent", "delivered", "failed")
    );

    private static void assertValidWireStatus(String status) {
        org.junit.Assert.assertNotNull("status must not be null", status);
        assertTrue(
                "status '" + status + "' must match spec/schemas/update-sms-status-input.json enum",
                SPEC_VALID_STATUSES.contains(status.toLowerCase(java.util.Locale.ROOT))
        );
    }

    @Test
    public void gsmStatusReportPermanentAndAbortedTemporaryFailuresReportFailed() {
        long now = 1_700_000_300_000L;
        for (int tpStatus : new int[]{0x40, 0x46, 0x60, 0x80}) {
            SMSDTO dto = new SMSDTO();
            dto.setSmsId("sms-fail-" + tpStatus);
            byte[] pdu = build3gppStatusReportPdu(true, tpStatus);
            assertTrue(SMSStatusReceiver.applyDeliveredStatus(Activity.RESULT_OK, dto, pdu, "3gpp", now));
            assertValidWireStatus(dto.getStatus());
            assertEquals("FAILED", dto.getStatus());
            assertEquals(now, dto.getFailedAtInMillis());
            assertEquals("TP_STATUS_" + tpStatus, dto.getErrorCode());
            assertTrue(dto.getErrorMessage().contains("0x" + Integer.toHexString(tpStatus)));
        }
    }

    @Test
    public void corruptOrNonStatusReportPduIsIgnoredAndEmptyPduPreservesResultOk() {
        long now = 1_700_000_400_000L;

        // Non-status PDU (TP-MTI == 0x01 SMS-SUBMIT instead of 0x02 SMS-STATUS-REPORT)
        byte[] nonStatusPdu = build3gppStatusReportPdu(true, 0x00);
        nonStatusPdu[8] = 0x01;
        SMSDTO nonStatusDto = new SMSDTO();
        assertNull(SMSStatusReceiver.parse3gppStatusReportTpStatus(nonStatusPdu));
        assertFalse(SMSStatusReceiver.applyDeliveredStatus(Activity.RESULT_OK, nonStatusDto, nonStatusPdu, "3gpp", now));
        assertNull(nonStatusDto.getStatus());

        // Truncated corrupt PDU bytes
        SMSDTO truncatedDto = new SMSDTO();
        assertFalse(SMSStatusReceiver.applyDeliveredStatus(Activity.RESULT_OK, truncatedDto, new byte[]{0x07, 0x02, 0x03}, "3gpp", now));
        assertNull(truncatedDto.getStatus());

        // Corrupt 3GPP2 PDU bytes
        SMSDTO corruptCdmaDto = new SMSDTO();
        assertFalse(SMSStatusReceiver.applyDeliveredStatus(Activity.RESULT_OK, corruptCdmaDto, new byte[]{0x01, 0x02, 0x03}, "3gpp2", now));
        assertNull(corruptCdmaDto.getStatus());

        // Null / empty PDU with RESULT_OK preserves DELIVERED
        SMSDTO emptyPduDto = new SMSDTO();
        assertTrue(SMSStatusReceiver.applyDeliveredStatus(Activity.RESULT_OK, emptyPduDto, null, null, now));
        assertEquals("DELIVERED", emptyPduDto.getStatus());

        // STATUS_NONE (-1) treated as DELIVERED
        SMSDTO statusNoneDto = new SMSDTO();
        assertTrue(SMSStatusReceiver.applyParsedTpStatus(statusNoneDto, Telephony.Sms.STATUS_NONE, false, now));
        assertEquals("DELIVERED", statusNoneDto.getStatus());
    }

    @Test
    public void cdma3gpp2DeliveredPendingAndFailedAreClassifiedAccurately() throws Exception {
        long now = 1_700_000_500_000L;

        // errorClass=0, statusCode=2 -> DELIVERED
        SMSDTO deliveredDto = new SMSDTO();
        byte[] deliveredPdu = build3gpp2StatusReportPdu(0, 2);
        assertTrue(SMSStatusReceiver.applyDeliveredStatus(Activity.RESULT_OK, deliveredDto, deliveredPdu, "3gpp2", now));
        assertEquals("DELIVERED", deliveredDto.getStatus());
        assertEquals(now, deliveredDto.getDeliveredAtInMillis());

        // errorClass=0, statusCode=0 (accepted) & statusCode=1 (deposited), and errorClass=2 (temporary) -> PENDING
        for (int[] pending : new int[][]{{0, 0}, {0, 1}, {2, 4}}) {
            SMSDTO pendingDto = new SMSDTO();
            byte[] pendingPdu = build3gpp2StatusReportPdu(pending[0], pending[1]);
            assertFalse(SMSStatusReceiver.applyDeliveredStatus(Activity.RESULT_OK, pendingDto, pendingPdu, "3gpp2", now));
            assertNull(pendingDto.getStatus());
        }

        // errorClass=3, statusCode=5 -> permanent FAILED
        SMSDTO failedDto = new SMSDTO();
        byte[] failedPdu = build3gpp2StatusReportPdu(3, 5);
        int expectedShifted = (3 << 24) | (5 << 16);
        assertTrue(SMSStatusReceiver.applyDeliveredStatus(Activity.RESULT_OK, failedDto, failedPdu, "3gpp2", now));
        assertValidWireStatus(failedDto.getStatus());
        assertEquals("FAILED", failedDto.getStatus());
        assertEquals("CDMA_STATUS_" + expectedShifted, failedDto.getErrorCode());
        assertTrue(failedDto.getErrorMessage().contains("class 3, code 5"));
    }

    @Test
    public void resultCanceledReportsFailed() {
        long now = 1_700_000_600_000L;
        SMSDTO canceledDto = new SMSDTO();
        canceledDto.setSmsId("sms-canceled");
        assertTrue(SMSStatusReceiver.applyDeliveredStatus(Activity.RESULT_CANCELED, canceledDto, null, "3gpp", now));
        assertValidWireStatus(canceledDto.getStatus());
        assertEquals("FAILED", canceledDto.getStatus());
        assertEquals(String.valueOf(Activity.RESULT_CANCELED), canceledDto.getErrorCode());
        assertEquals("Delivery canceled", canceledDto.getErrorMessage());
        assertEquals(now, canceledDto.getFailedAtInMillis());
    }
}
