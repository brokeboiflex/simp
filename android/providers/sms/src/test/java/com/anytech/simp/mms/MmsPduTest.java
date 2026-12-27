package com.anytech.simp.mms;

import static org.junit.Assert.*;

import com.anytech.simp.mms.aosp.GenericPdu;
import com.anytech.simp.mms.aosp.PduBody;
import com.anytech.simp.mms.aosp.PduHeaders;
import com.anytech.simp.mms.aosp.PduParser;
import com.anytech.simp.mms.aosp.PduPart;
import com.anytech.simp.mms.aosp.SendConf;
import com.anytech.simp.mms.aosp.SendReq;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.Random;
import org.junit.Test;

/** Decodes SIMP's PDUs with AOSP's own MMS parser (test copy in the aosp package). */
public class MmsPduTest {
    private static String text(byte[] bytes) { return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8); }

    @Test public void sendRequestDecodesWithAospParser() {
        byte[] jpeg = new byte[70_000];
        new Random(7).nextBytes(jpeg);
        byte[] vcard = "BEGIN:VCARD\r\nEND:VCARD\r\n".getBytes(StandardCharsets.US_ASCII);
        byte[] pdu = MmsPdu.sendRequest("T0123abcd", "+48123456789", "Zażółć gęślą jaźń", "Cześć 👋\nline two",
            Arrays.asList(new MmsPdu.Part("image/jpeg", "zdjęcie wakacje.jpg", jpeg), new MmsPdu.Part("text/x-vcard", null, vcard)));

        GenericPdu parsed = new PduParser(pdu, true).parse();
        assertNotNull("AOSP parser rejected the PDU", parsed);
        assertTrue(parsed instanceof SendReq);
        SendReq request = (SendReq) parsed;
        assertEquals(PduHeaders.MESSAGE_TYPE_SEND_REQ, request.getMessageType());
        assertEquals("T0123abcd", text(request.getTransactionId()));
        assertEquals(PduHeaders.MMS_VERSION_1_2, request.getMmsVersion());
        // The parser strips the address type; the wire carries it (OMA-WAP-MMS-ENC 8: Address = PLMN).
        assertEquals("+48123456789", request.getTo()[0].getString());
        assertTrue(new String(pdu, StandardCharsets.ISO_8859_1).contains("\u0097+48123456789/TYPE=PLMN\u0000"));
        assertEquals("Zażółć gęślą jaźń", request.getSubject().getString());
        assertEquals("application/vnd.wap.multipart.related", text(request.getContentType()));
        assertEquals(PduHeaders.VALUE_NO, request.getDeliveryReport());

        PduBody body = request.getBody();
        assertEquals(4, body.getPartsNum());
        PduPart smil = body.getPart(0);
        assertEquals("application/smil", text(smil.getContentType()));
        assertEquals("<smil>", text(smil.getContentId()));
        String presentation = text(smil.getData());
        assertTrue(presentation, presentation.contains("<text src=\"text_0.txt\" region=\"Text\"/>"));
        assertTrue(presentation, presentation.contains("<img src=\"zdj_cie_wakacje.jpg\" region=\"Image\"/>"));
        assertTrue(presentation, presentation.contains("<ref src=\"part1.bin\"/>") || presentation.contains("<text src=\"part1.vcf\""));

        PduPart message = body.getPart(1);
        assertEquals("text/plain", text(message.getContentType()));
        assertEquals(106, message.getCharset());
        assertEquals("Cześć 👋\nline two", text(message.getData()));

        PduPart image = body.getPart(2);
        assertEquals("image/jpeg", text(image.getContentType()));
        assertEquals("zdj_cie_wakacje.jpg", text(image.getContentLocation()));
        assertEquals("zdj_cie_wakacje.jpg", text(image.getName()));
        assertEquals("<zdj_cie_wakacje.jpg>", text(image.getContentId()));
        assertArrayEquals(jpeg, image.getData());

        PduPart card = body.getPart(3);
        assertEquals("text/x-vcard", text(card.getContentType()));
        assertEquals("part1.vcf", text(card.getContentLocation()));
        assertArrayEquals(vcard, card.getData());
    }

    @Test public void attachmentOnlyMessageHasNoTextOrSubject() {
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', 1, 2, 3};
        SendReq request = (SendReq) new PduParser(MmsPdu.sendRequest("T1", "600700800", null, "",
            Collections.singletonList(new MmsPdu.Part("image/png", "a.png", png))), true).parse();
        assertNotNull(request);
        assertNull(request.getSubject());
        assertEquals(2, request.getBody().getPartsNum());
        assertEquals("image/png", text(request.getBody().getPart(1).getContentType()));
        assertArrayEquals(png, request.getBody().getPart(1).getData());
    }

    @Test public void duplicateAndHostileNamesBecomeUniqueAscii() {
        byte[] a = {1}, b = {2};
        SendReq request = (SendReq) new PduParser(MmsPdu.sendRequest("T2", "+1", null, null,
            Arrays.asList(new MmsPdu.Part("image/gif", "x\".gif", a), new MmsPdu.Part("image/gif", "x\".gif", b))), true).parse();
        assertNotNull(request);
        assertEquals("x_.gif", text(request.getBody().getPart(1).getContentLocation()));
        assertEquals("1_x_.gif", text(request.getBody().getPart(2).getContentLocation()));
        String presentation = text(request.getBody().getPart(0).getData());
        assertFalse(presentation, presentation.contains("x\""));
    }

    @Test public void uintvarMatchesWspExamples() {
        assertArrayEquals(new byte[]{0x00}, uintvar(0));
        assertArrayEquals(new byte[]{0x7F}, uintvar(127));
        assertArrayEquals(new byte[]{(byte) 0x81, 0x00}, uintvar(128));
        assertArrayEquals(new byte[]{(byte) 0x84, (byte) 0xA2, 0x70}, uintvar(70_000)); // 4*128^2 + 34*128 + 112
    }
    private static byte[] uintvar(long value) { ByteArrayOutputStream out = new ByteArrayOutputStream(); MmsPdu.uintvar(out, value); return out.toByteArray(); }

    // m-send-conf written by hand from OMA-WAP-MMS-ENC 1.2, checked against AOSP's parser too.
    private static byte[] sendConf(int status) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x8C); out.write(0x81);                                  // X-Mms-Message-Type: m-send-conf
        out.write(0x98); out.write('T'); out.write('1'); out.write(0);     // X-Mms-Transaction-ID
        out.write(0x8D); out.write(0x92);                                  // X-Mms-MMS-Version 1.2
        out.write(0x93); out.write(5); out.write(0xEA);                    // X-Mms-Response-Text, value-length form, UTF-8
        out.write('n'); out.write('o'); out.write('p'); out.write(0);
        out.write(0x92); out.write(status);                                // X-Mms-Response-Status
        out.write(0x8B); out.write('m'); out.write('1'); out.write(0);     // Message-ID
        return out.toByteArray();
    }

    @Test public void readsSendConfirmationStatus() {
        for (int status : new int[]{0x80, 0xC0, 0xE2}) {
            byte[] pdu = sendConf(status);
            assertEquals(Integer.valueOf(status), MmsPdu.sendConfirmationStatus(pdu));
            SendConf parsed = (SendConf) new PduParser(pdu, true).parse();
            assertNotNull(parsed);
            assertEquals(status, parsed.getResponseStatus());
        }
    }

    @Test public void rejectsBytesThatAreNotASendConfirmation() {
        assertNull(MmsPdu.sendConfirmationStatus(null));
        assertNull(MmsPdu.sendConfirmationStatus(new byte[0]));
        assertNull(MmsPdu.sendConfirmationStatus(new byte[]{(byte) 0x8C, (byte) 0x80, (byte) 0x92, (byte) 0x80}));
        assertNull(MmsPdu.sendConfirmationStatus(new byte[]{(byte) 0x8C, (byte) 0x81, (byte) 0x98, 'T'}));
    }

    @Test(timeout = 1_000L)
    public void rejectsCrafted32BitIntegerOverflowAndOverlongUintvarWithoutInfiniteLoop() {
        // i=2 + 5-octet uintvar 0xFFFFFFFE (with i advancing to 7 -> 7 + 0xFFFFFFF9 == 0x1_0000_0000 -> int 0!)
        byte[] wrapToZeroPdu = new byte[]{
            (byte) 0x84, 0x1F, (byte) 0x8F, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x79
        };
        assertNull(MmsPdu.sendConfirmationStatus(wrapToZeroPdu));

        // 6-octet overlong uintvar (> 5 octets per WAP-230 8.1.2)
        byte[] overlongUintvar = new byte[]{
            (byte) 0x8C, (byte) 0x81,
            (byte) 0x84, 0x1F, (byte) 0x81, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 0x01,
            (byte) 0x92, (byte) 0x80
        };
        assertNull(MmsPdu.sendConfirmationStatus(overlongUintvar));

        // Declared uintvar length exceeds remaining PDU bytes
        byte[] outOfBoundsLength = new byte[]{
            (byte) 0x8C, (byte) 0x81, (byte) 0x84, 0x1F, 0x40, (byte) 0x92, (byte) 0x80
        };
        assertNull(MmsPdu.sendConfirmationStatus(outOfBoundsLength));

        // Truncated 0x1F length-quote at end of array & truncated extension header (< 0x80)
        assertNull(MmsPdu.sendConfirmationStatus(new byte[]{(byte) 0x8C, (byte) 0x81, (byte) 0x84, 0x1F}));
        assertNull(MmsPdu.sendConfirmationStatus(new byte[]{'X', '-', 'E', 'x', 't', 0}));
    }

    @Test public void validatesMmsSmsIdsSweepsStalePdusAndAggregatesMultipartSentCallbacks() throws Exception {
        assertTrue(MmsSender.isValidSmsId("sms_123-ABC_def"));
        assertFalse(MmsSender.isValidSmsId(null));
        assertFalse(MmsSender.isValidSmsId(""));
        assertFalse(MmsSender.isValidSmsId("../PREF"));
        assertFalse(MmsSender.isValidSmsId("id/with/slash"));
        assertFalse(MmsSender.isValidSmsId(new String(new char[129]).replace('\0', 'a')));

        try {
            MmsSender.decodeBoundedMediaData("att1", null, null);
            fail("Expected failure on null base64 media data");
        } catch (MmsSender.Failure expected) {
            assertEquals("MEDIA_UNAVAILABLE", expected.code);
        }
        try {
            MmsSender.decodeBoundedMediaData("att2", "AAAA", (long) MmsSender.MAX_ATTACHMENT_BYTES + 1L);
            fail("Expected failure on oversized attachment");
        } catch (MmsSender.Failure expected) {
            assertEquals("MMS_TOO_LARGE", expected.code);
        }

        java.io.File tmpCache = java.nio.file.Files.createTempDirectory("simp-mms-sweep-").toFile();
        try {
            java.io.File mmsDir = new java.io.File(tmpCache, "mms");
            assertTrue(mmsDir.mkdirs());
            long now = System.currentTimeMillis();
            java.io.File stalePdu = new java.io.File(mmsDir, "stale_1.pdu");
            java.io.File freshPdu = new java.io.File(mmsDir, "fresh_2.pdu");
            assertTrue(stalePdu.createNewFile());
            assertTrue(freshPdu.createNewFile());
            assertTrue(stalePdu.setLastModified(now - MmsSender.STALE_PDU_MAX_AGE_MS - 10_000L));
            assertTrue(freshPdu.setLastModified(now - 5_000L));

            assertEquals(1, MmsSender.sweepStalePduFiles(tmpCache, now));
            assertFalse(stalePdu.exists());
            assertTrue(freshPdu.exists());
        } finally {
            for (java.io.File child : new java.io.File(tmpCache, "mms").listFiles() != null
                    ? new java.io.File(tmpCache, "mms").listFiles() : new java.io.File[0]) {
                child.delete();
            }
            new java.io.File(tmpCache, "mms").delete();
            tmpCache.delete();
        }

        com.anytech.simp.receivers.SMSStatusReceiver.MultipartSentAggregator agg =
                new com.anytech.simp.receivers.SMSStatusReceiver.MultipartSentAggregator();
        assertEquals(
                com.anytech.simp.receivers.SMSStatusReceiver.PartDecision.WAIT_FOR_MORE_PARTS,
                agg.onPartResult("sms-mp-1", "+15550101", 0, 3, true, 1_000L));
        assertEquals(
                com.anytech.simp.receivers.SMSStatusReceiver.PartDecision.WAIT_FOR_MORE_PARTS,
                agg.onPartResult("sms-mp-1", "+15550101", 2, 3, true, 1_010L));
        assertEquals(
                com.anytech.simp.receivers.SMSStatusReceiver.PartDecision.REPORT_ALL_SENT,
                agg.onPartResult("sms-mp-1", "+15550101", 1, 3, true, 1_020L));

        assertEquals(
                com.anytech.simp.receivers.SMSStatusReceiver.PartDecision.WAIT_FOR_MORE_PARTS,
                agg.onPartResult("sms-mp-fail", "+15550102", 0, 3, true, 2_000L));
        assertEquals(
                com.anytech.simp.receivers.SMSStatusReceiver.PartDecision.REPORT_FAILED_ONCE,
                agg.onPartResult("sms-mp-fail", "+15550102", 1, 3, false, 2_010L));
        assertEquals(
                com.anytech.simp.receivers.SMSStatusReceiver.PartDecision.ALREADY_TERMINATED,
                agg.onPartResult("sms-mp-fail", "+15550102", 2, 3, false, 2_020L));
    }
}
