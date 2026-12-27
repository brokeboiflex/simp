package com.anytech.simp.mms;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Writes an m-send-req and reads an m-send-conf (OMA-WAP-MMS-ENC 1.2 headers,
 * WAP-230 WSP value and multipart encoding). Pure Java so it runs in JVM tests.
 */
public final class MmsPdu {
    public static final class Part {
        public final String contentType, name;
        public final byte[] data;
        public Part(String contentType, String name, byte[] data) { this.contentType = contentType; this.name = name; this.data = data; }
    }

    // MMS header fields (OMA-WAP-MMS-ENC section 7.4), high bit set.
    static final int CONTENT_TYPE = 0x84, DELIVERY_REPORT = 0x86, FROM = 0x89, MESSAGE_CLASS = 0x8A,
        MESSAGE_TYPE = 0x8C, MMS_VERSION = 0x8D, READ_REPORT = 0x90, RESPONSE_STATUS = 0x92,
        SUBJECT = 0x96, TO = 0x97, TRANSACTION_ID = 0x98;
    static final int M_SEND_REQ = 0x80, M_SEND_CONF = 0x81, VERSION_1_2 = 0x92, INSERT_ADDRESS_TOKEN = 0x81,
        CLASS_PERSONAL = 0x80, NO = 0x81;
    public static final int RESPONSE_OK = 0x80;
    // WSP well-known values: application/vnd.wap.multipart.related, UTF-8 (MIBenum 106) as short integers.
    static final int MULTIPART_RELATED = 0xB3, UTF_8 = 0xEA;
    // WSP parameter tokens and part header fields.
    static final int P_CHARSET = 0x81, P_NAME = 0x85, P_TYPE = 0x89, P_START = 0x8A, CONTENT_LOCATION = 0x8E, CONTENT_ID = 0xC0;

    private MmsPdu() {}

    /** One MMS to one recipient: a SMIL presentation, the text if any, then the attachments in order. */
    public static byte[] sendRequest(String transactionId, String recipient, String subject, String text, List<Part> attachments) {
        List<Part> parts = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        Set<String> used = new HashSet<>();
        StringBuilder smil = new StringBuilder("<smil><head><layout><root-layout/>"
            + "<region id=\"Image\" fit=\"meet\" top=\"0\" left=\"0\" height=\"80%\" width=\"100%\"/>"
            + "<region id=\"Text\" top=\"80%\" left=\"0\" height=\"20%\" width=\"100%\"/></layout></head><body>");
        used.add("smil.xml");
        if (text != null && !text.isEmpty()) {
            parts.add(new Part("text/plain", "text_0.txt", text.getBytes(StandardCharsets.UTF_8)));
            used.add("text_0.txt");
            smil.append("<par dur=\"5000ms\"><text src=\"text_0.txt\" region=\"Text\"/></par>");
        }
        for (int i = 0; i < attachments.size(); i++) {
            Part attachment = attachments.get(i);
            String name = uniqueName(attachment.name, attachment.contentType, i, used);
            parts.add(new Part(attachment.contentType, name, attachment.data));
            smil.append("<par dur=\"5000ms\">").append(smilElement(attachment.contentType, name)).append("</par>");
        }
        smil.append("</body></smil>");
        parts.add(0, new Part("application/smil", "smil.xml", smil.toString().getBytes(StandardCharsets.UTF_8)));
        for (Part part : parts) ids.add(part.contentType.equals("application/smil") ? "smil" : part.name);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(MESSAGE_TYPE); out.write(M_SEND_REQ);
        out.write(TRANSACTION_ID); textString(out, ascii(transactionId));
        out.write(MMS_VERSION); out.write(VERSION_1_2);
        out.write(FROM); out.write(1); out.write(INSERT_ADDRESS_TOKEN);
        out.write(TO); textString(out, ascii(recipient + "/TYPE=PLMN"));
        if (subject != null && !subject.isEmpty()) {
            ByteArrayOutputStream value = new ByteArrayOutputStream();
            value.write(UTF_8); textString(value, subject.replace('\0', ' ').getBytes(StandardCharsets.UTF_8));
            out.write(SUBJECT); valueLength(out, value.size()); write(out, value.toByteArray());
        }
        out.write(MESSAGE_CLASS); out.write(CLASS_PERSONAL);
        out.write(DELIVERY_REPORT); out.write(NO);
        out.write(READ_REPORT); out.write(NO);
        // Content-Type is the last header; the multipart body follows it.
        ByteArrayOutputStream type = new ByteArrayOutputStream();
        type.write(MULTIPART_RELATED);
        type.write(P_START); textString(type, ascii("<smil>"));
        type.write(P_TYPE); textString(type, ascii("application/smil"));
        out.write(CONTENT_TYPE); valueLength(out, type.size()); write(out, type.toByteArray());

        uintvar(out, parts.size());
        for (int i = 0; i < parts.size(); i++) {
            Part part = parts.get(i);
            ByteArrayOutputStream headers = new ByteArrayOutputStream();
            ByteArrayOutputStream contentType = new ByteArrayOutputStream();
            textString(contentType, ascii(part.contentType));
            if (part.contentType.equals("text/plain")) { contentType.write(P_CHARSET); contentType.write(UTF_8); }
            contentType.write(P_NAME); textString(contentType, ascii(part.name));
            valueLength(headers, contentType.size()); write(headers, contentType.toByteArray());
            headers.write(CONTENT_ID); headers.write('"'); write(headers, ascii("<" + ids.get(i) + ">")); headers.write(0);
            headers.write(CONTENT_LOCATION); textString(headers, ascii(part.name));
            uintvar(out, headers.size());
            uintvar(out, part.data.length);
            write(out, headers.toByteArray());
            write(out, part.data);
        }
        return out.toByteArray();
    }

    /** The X-Mms-Response-Status of an m-send-conf, or null when the bytes are not one. */
    public static Integer sendConfirmationStatus(byte[] pdu) {
        if (pdu == null) return null;
        boolean confirmation = false;
        Integer status = null;
        int i = 0;
        try {
            while (i < pdu.length) {
                int prev = i;
                int field = pdu[i++] & 0xFF;
                int next;
                if (field < 0x80) {
                    int afterName = skipText(pdu, prev);
                    if (afterName <= prev || afterName >= pdu.length) return null;
                    next = skipValue(pdu, afterName);
                    if (next <= afterName || next > pdu.length) return null;
                } else {
                    if (i >= pdu.length) return null;
                    if (field == MESSAGE_TYPE) confirmation = (pdu[i] & 0xFF) == M_SEND_CONF;
                    else if (field == RESPONSE_STATUS) status = pdu[i] & 0xFF;
                    next = skipValue(pdu, i);
                    if (next <= prev || next > pdu.length) return null;
                }
                i = next;
            }
        } catch (ArrayIndexOutOfBoundsException e) { return null; }
        return confirmation ? status : null;
    }

    // WSP field values: short length, length-quote plus uintvar length (<= 5 octets per WAP-230 8.1.2), text, or a short integer.
    private static int skipValue(byte[] pdu, int i) {
        if (i < 0 || i >= pdu.length) return -1;
        int first = pdu[i] & 0xFF;
        if (first <= 0x1E) {
            if (first > pdu.length - (i + 1)) return -1;
            return i + 1 + first;
        }
        if (first == 0x1F) {
            long length = 0;
            i++;
            int octets = 0;
            int b;
            do {
                if (i >= pdu.length || ++octets > 5) return -1;
                b = pdu[i++] & 0xFF;
                length = (length << 7) | (b & 0x7F);
            } while ((b & 0x80) != 0);
            if (length < 0 || length > pdu.length - i) return -1;
            return i + (int) length;
        }
        if (first < 0x80) return skipText(pdu, i);
        return i + 1;
    }
    private static int skipText(byte[] pdu, int i) {
        while (i < pdu.length && pdu[i] != 0) i++;
        return i < pdu.length ? i + 1 : -1;
    }

    private static String smilElement(String contentType, String name) {
        if (contentType.startsWith("image/")) return "<img src=\"" + name + "\" region=\"Image\"/>";
        if (contentType.startsWith("video/")) return "<video src=\"" + name + "\" region=\"Image\"/>";
        if (contentType.startsWith("audio/")) return "<audio src=\"" + name + "\"/>";
        if (contentType.startsWith("text/")) return "<text src=\"" + name + "\" region=\"Text\"/>";
        return "<ref src=\"" + name + "\"/>";
    }

    /** An ASCII file name that is safe in a header, a SMIL attribute and a Content-ID, and unique in the message. */
    static String uniqueName(String requested, String contentType, int index, Set<String> used) {
        String base = requested == null ? "" : requested.replaceAll("[^A-Za-z0-9._-]", "_").replaceAll("^[._]+", "");
        if (base.length() > 40) base = base.substring(base.length() - 40);
        if (base.isEmpty() || base.replace("_", "").isEmpty()) base = "part" + index + extension(contentType);
        String name = base;
        for (int n = 1; !used.add(name.toLowerCase(Locale.ROOT)); n++) name = n + "_" + base;
        return name;
    }
    private static String extension(String contentType) {
        switch (contentType) {
            case "image/jpeg": return ".jpg";
            case "image/png": return ".png";
            case "image/gif": return ".gif";
            case "image/webp": return ".webp";
            case "video/mp4": return ".mp4";
            case "video/3gpp": return ".3gp";
            case "audio/amr": return ".amr";
            case "audio/mpeg": return ".mp3";
            case "text/vcard": case "text/x-vcard": return ".vcf";
            case "text/plain": return ".txt";
            default: return ".bin";
        }
    }

    private static byte[] ascii(String value) {
        byte[] bytes = new byte[value.length()];
        for (int i = 0; i < bytes.length; i++) {
            char c = value.charAt(i);
            bytes[i] = (byte) (c >= 0x20 && c < 0x7F ? c : '_');
        }
        return bytes;
    }
    // Text-string: a leading byte above 127 is quoted with 0x7F; NUL-terminated.
    private static void textString(ByteArrayOutputStream out, byte[] text) {
        if (text.length > 0 && (text[0] & 0xFF) > 0x7F) out.write(0x7F);
        write(out, text); out.write(0);
    }
    private static void valueLength(ByteArrayOutputStream out, int length) {
        if (length <= 30) out.write(length); else { out.write(0x1F); uintvar(out, length); }
    }
    static void uintvar(ByteArrayOutputStream out, long value) {
        int bytes = 1;
        for (long rest = value >>> 7; rest != 0; rest >>>= 7) bytes++;
        for (int i = bytes - 1; i >= 0; i--) out.write((int) ((value >>> (7 * i)) & 0x7F) | (i > 0 ? 0x80 : 0));
    }
    private static void write(ByteArrayOutputStream out, byte[] bytes) { out.write(bytes, 0, bytes.length); }
}
