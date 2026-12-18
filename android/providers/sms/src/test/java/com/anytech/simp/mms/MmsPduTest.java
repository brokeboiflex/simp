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
}
