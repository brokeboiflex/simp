package com.anytech.simp.mms;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.util.Base64;
import android.util.Log;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Reads inbound MMS from Android's MMS store after the default SMS app downloads them
 * (spec/modules/sms/README.md, MMS). Only MMS newer than the stored marker are read.
 */
public final class MmsInbox {
    private static final String TAG = "SIMP-MMS";
    static final Uri MMS = Uri.parse("content://mms"), PARTS = Uri.parse("content://mms/part");
    // X-Mms-Message-Type values in the provider's m_type column, and the From address type.
    static final int NOTIFICATION_IND = 130, RETRIEVE_CONF = 132, ADDRESS_FROM = 137, INBOX = 1;
    static final int MAX_ATTACHMENTS = 20, MAX_BYTES = 5 * 1024 * 1024;
    private static final Pattern CONTENT_TYPE = Pattern.compile("^[a-z0-9][a-z0-9!#$&^_.+-]*/[a-z0-9][a-z0-9!#$&^_.+-]*$");
    private static final String PREFS = "simp_mms", LAST = "lastForwardedId";

    interface PartStreamOpener {
        InputStream open(long partId) throws IOException;
    }

    private MmsInbox() {}

    static SharedPreferences prefs(Context context) { return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    /** The first call marks every MMS already on the phone as seen; later MMS are forwarded. */
    public static void startForwarding(Context context) {
        SharedPreferences prefs = prefs(context);
        if (!prefs.contains(LAST)) prefs.edit().putLong(LAST, newestId(context.getContentResolver())).apply();
    }
    static long lastForwarded(Context context) { return prefs(context).getLong(LAST, Long.MAX_VALUE); }
    static void markForwarded(Context context, long id) { prefs(context).edit().putLong(LAST, id).apply(); }

    private static long newestId(ContentResolver resolver) {
        try (Cursor cursor = resolver.query(MMS, new String[]{"_id"}, null, null, "_id DESC")) {
            return cursor != null && cursor.moveToFirst() ? cursor.getLong(0) : 0;
        }
    }

    /** Deterministic UUID for an inbound MMS so WorkManager retries deduplicate on the server without colliding across devices. */
    public static String inboundMmsId(String deviceId, long mmsRowId, long dateSeconds) {
        String seed = "simp-inbound-mms:" + (deviceId == null ? "" : deviceId.trim().toLowerCase(Locale.ROOT)) + ":" + mmsRowId + ":" + dateSeconds;
        return UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8)).toString();
    }

    /** The receive-sms body for one downloaded MMS. */
    static JsonObject read(Context context, String deviceId, long id, long dateSeconds, String subject, int subjectCharset) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        try (Cursor part = resolver.query(PARTS, new String[]{"_id", "ct", "name", "fn", "cl", "text"}, "mid = ?", new String[]{String.valueOf(id)}, "_id ASC")) {
            return readParts(
                    deviceId,
                    id,
                    dateSeconds,
                    sender(resolver, id),
                    subject,
                    subjectCharset,
                    part,
                    partId -> resolver.openInputStream(Uri.parse("content://mms/part/" + partId)));
        }
    }

    static JsonObject readParts(
            String deviceId,
            long id,
            long dateSeconds,
            String senderAddress,
            String subject,
            int subjectCharset,
            Cursor part,
            PartStreamOpener opener) throws IOException {
        JsonObject body = new JsonObject();
        body.addProperty("smsId", inboundMmsId(deviceId, id, dateSeconds));
        String cleanSender = senderAddress == null ? "" : senderAddress.replace("\u0000", "");
        body.addProperty("sender", cleanSender.isEmpty() ? "unknown" : cleanSender);
        body.addProperty("receivedAtInMillis", dateSeconds * 1000);
        String rawDecoded = decodeSubject(subject, subjectCharset);
        String decoded = rawDecoded == null ? null : rawDecoded.replace("\u0000", "").trim();
        if (decoded != null && !decoded.isEmpty()) body.addProperty("subject", decoded.length() > 256 ? decoded.substring(0, 256) : decoded);
        StringBuilder text = new StringBuilder();
        JsonArray attachments = new JsonArray();
        int bytes = 0, omitted = 0, unreadable = 0;
        while (part != null && part.moveToNext()) {
            String type = contentType(part.getString(1));
            if (type.equals("application/smil")) continue;
            if (type.equals("text/plain") && part.getString(5) != null) {
                String cleanPartText = part.getString(5).replace("\u0000", "");
                if (text.length() > 0) text.append('\n');
                text.append(cleanPartText);
                continue;
            }
            long partId = part.getLong(0);
            byte[] data;
            try {
                data = readAll(opener, partId);
            } catch (FileNotFoundException | SecurityException e) {
                Log.w(TAG, "Skipping unreadable MMS part " + partId + ": " + e.getClass().getSimpleName());
                omitted++;
                unreadable++;
                continue;
            }
            if (data.length == 0) continue;
            if (attachments.size() >= MAX_ATTACHMENTS || bytes + data.length > MAX_BYTES) { omitted++; continue; }
            bytes += data.length;
            JsonObject attachment = new JsonObject();
            attachment.addProperty("contentType", type);
            String name = name(part.getString(2), part.getString(3), part.getString(4));
            if (name != null) attachment.addProperty("name", name);
            attachment.addProperty("data", Base64.encodeToString(data, Base64.NO_WRAP));
            attachments.add(attachment);
        }
        if (omitted > 0) {
            String reason = unreadable == 0
                    ? "over 20 items or 5 MiB"
                    : (unreadable == omitted ? "unreadable part" : "over 20 items, 5 MiB, or unreadable part");
            text.append(text.length() > 0 ? "\n" : "")
                    .append("[SIMP: ").append(omitted).append(" attachment(s) omitted: ").append(reason).append("]");
        }
        body.addProperty("message", text.toString());
        body.add("attachments", attachments);
        return body;
    }

    private static String sender(ContentResolver resolver, long id) {
        try (Cursor address = resolver.query(Uri.parse("content://mms/" + id + "/addr"), new String[]{"address"}, "type = " + ADDRESS_FROM, null, null)) {
            String value = address != null && address.moveToFirst() ? address.getString(0) : null;
            if (value == null || value.isEmpty()) return "unknown";
            int type = value.indexOf("/TYPE=");
            return type > 0 ? value.substring(0, type) : value;
        }
    }

    private static byte[] readAll(PartStreamOpener opener, long partId) throws IOException {
        try (InputStream in = opener.open(partId)) {
            if (in == null) return new byte[0];
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16384];
            for (int n; (n = in.read(buffer)) != -1; ) {
                out.write(buffer, 0, n);
                if (out.size() > MAX_BYTES) break;
            }
            return out.toByteArray();
        }
    }

    /** Lowercase type without parameters; anything the API would reject becomes application/octet-stream. */
    static String contentType(String raw) {
        String type = raw == null ? "" : raw.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        return CONTENT_TYPE.matcher(type).matches() && type.length() <= 127 ? type : "application/octet-stream";
    }

    /** A name the API accepts: no slashes or control characters, at most 128 characters. */
    static String name(String... candidates) {
        for (String candidate : candidates) {
            if (candidate == null) continue;
            String name = candidate.replaceAll("[/\\\\\\x00-\\x1f\\x7f]", "_").trim();
            if (name.startsWith("<") && name.endsWith(">")) name = name.substring(1, name.length() - 1);
            if (name.length() > 128) name = name.substring(name.length() - 128);
            if (!name.isEmpty()) return name;
        }
        return null;
    }

    /** The MMS store keeps subjects as ISO-8859-1 strings of the raw bytes plus the charset's MIBenum. */
    static String decodeSubject(String subject, int mibEnum) {
        if (subject == null || mibEnum == 0 || mibEnum == 4) return subject;
        for (int i = 0; i < subject.length(); i++) if (subject.charAt(i) > 0xFF) return subject;
        String charset;
        switch (mibEnum) {
            case 3: charset = "US-ASCII"; break;
            case 106: charset = "UTF-8"; break;
            case 1000: charset = "UTF-16BE"; break;
            case 1015: charset = "UTF-16"; break;
            case 17: charset = "Shift_JIS"; break;
            case 2025: charset = "GB2312"; break;
            case 2026: charset = "Big5"; break;
            default: return subject;
        }
        return new String(subject.getBytes(StandardCharsets.ISO_8859_1), Charset.forName(charset));
    }
}
