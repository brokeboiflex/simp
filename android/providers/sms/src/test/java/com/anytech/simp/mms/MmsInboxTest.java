package com.anytech.simp.mms;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.ContentResolver;
import android.database.CharArrayBuffer;
import android.database.ContentObserver;
import android.database.Cursor;
import android.database.DataSetObserver;
import android.net.Uri;
import android.os.Bundle;
import android.util.Base64;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

/** Unit tests for {@link MmsInbox} attachment resilience when MMS parts are missing, unreadable, or corrupt. */
public class MmsInboxTest {
    private static final String DEVICE_ID = "11111111-2222-4333-8444-555555555555";

    private static final class PartRow {
        final long id;
        final String ct;
        final String name;
        final String fn;
        final String cl;
        final String text;

        PartRow(long id, String ct, String name, String fn, String cl, String text) {
            this.id = id;
            this.ct = ct;
            this.name = name;
            this.fn = fn;
            this.cl = cl;
            this.text = text;
        }
    }

    /** Minimal in-memory {@link Cursor} over MMS {@code (_id, ct, name, fn, cl, text)} rows. */
    private static final class FakePartCursor implements Cursor {
        private final List<PartRow> rows;
        private int index = -1;
        private boolean closed = false;

        FakePartCursor(List<PartRow> rows) {
            this.rows = rows;
        }

        @Override public int getCount() { return rows.size(); }
        @Override public int getPosition() { return index; }
        @Override public boolean move(int offset) { return moveToPosition(index + offset); }
        @Override public boolean moveToPosition(int position) {
            if (position < -1 || position >= rows.size()) {
                index = position < -1 ? -1 : rows.size();
                return false;
            }
            index = position;
            return index >= 0;
        }
        @Override public boolean moveToFirst() { return moveToPosition(0); }
        @Override public boolean moveToLast() { return moveToPosition(rows.size() - 1); }
        @Override public boolean moveToNext() { return moveToPosition(index + 1); }
        @Override public boolean moveToPrevious() { return moveToPosition(index - 1); }
        @Override public boolean isFirst() { return index == 0 && !rows.isEmpty(); }
        @Override public boolean isLast() { return index == rows.size() - 1 && !rows.isEmpty(); }
        @Override public boolean isBeforeFirst() { return index < 0 || rows.isEmpty(); }
        @Override public boolean isAfterLast() { return index >= rows.size() || rows.isEmpty(); }
        @Override public int getColumnIndex(String columnName) {
            String[] cols = getColumnNames();
            for (int i = 0; i < cols.length; i++) if (cols[i].equals(columnName)) return i;
            return -1;
        }
        @Override public int getColumnIndexOrThrow(String columnName) {
            int idx = getColumnIndex(columnName);
            if (idx < 0) throw new IllegalArgumentException(columnName);
            return idx;
        }
        @Override public String getColumnName(int columnIndex) { return getColumnNames()[columnIndex]; }
        @Override public String[] getColumnNames() { return new String[]{"_id", "ct", "name", "fn", "cl", "text"}; }
        @Override public int getColumnCount() { return 6; }
        @Override public byte[] getBlob(int columnIndex) { return null; }
        @Override public String getString(int columnIndex) {
            PartRow row = rows.get(index);
            switch (columnIndex) {
                case 0: return String.valueOf(row.id);
                case 1: return row.ct;
                case 2: return row.name;
                case 3: return row.fn;
                case 4: return row.cl;
                case 5: return row.text;
                default: throw new IndexOutOfBoundsException(String.valueOf(columnIndex));
            }
        }
        @Override public void copyStringToBuffer(int columnIndex, CharArrayBuffer buffer) {}
        @Override public short getShort(int columnIndex) { return (short) getLong(columnIndex); }
        @Override public int getInt(int columnIndex) { return (int) getLong(columnIndex); }
        @Override public long getLong(int columnIndex) {
            if (columnIndex == 0) return rows.get(index).id;
            throw new UnsupportedOperationException();
        }
        @Override public float getFloat(int columnIndex) { return 0f; }
        @Override public double getDouble(int columnIndex) { return 0d; }
        @Override public int getType(int columnIndex) {
            return columnIndex == 0 ? FIELD_TYPE_INTEGER : (isNull(columnIndex) ? FIELD_TYPE_NULL : FIELD_TYPE_STRING);
        }
        @Override public boolean isNull(int columnIndex) {
            return columnIndex != 0 && getString(columnIndex) == null;
        }
        @Override public void deactivate() {}
        @Override public boolean requery() { return false; }
        @Override public void close() { closed = true; }
        @Override public boolean isClosed() { return closed; }
        @Override public void registerContentObserver(ContentObserver observer) {}
        @Override public void unregisterContentObserver(ContentObserver observer) {}
        @Override public void registerDataSetObserver(DataSetObserver observer) {}
        @Override public void unregisterDataSetObserver(DataSetObserver observer) {}
        @Override public void setNotificationUri(ContentResolver cr, Uri uri) {}
        @Override public Uri getNotificationUri() { return null; }
        @Override public boolean getWantsAllOnMoveCalls() { return false; }
        @Override public void setExtras(Bundle extras) {}
        @Override public Bundle getExtras() { return Bundle.EMPTY; }
        @Override public Bundle respond(Bundle extras) { return Bundle.EMPTY; }
    }

    @Test
    public void skipsMissingAndSecurityProtectedPartsWhilePreservingHealthyTextAndAttachments() throws Exception {
        List<PartRow> rows = new ArrayList<>();
        rows.add(new PartRow(1L, "application/smil", "smil.xml", null, null, "<smil/>"));
        rows.add(new PartRow(2L, "text/plain", null, null, "text_0.txt", "Hello from MMS"));
        rows.add(new PartRow(3L, "image/jpeg", "deleted.jpg", null, null, null));
        rows.add(new PartRow(4L, "image/png", null, "healthy.png", null, null));
        rows.add(new PartRow(5L, "video/mp4", null, null, "denied.mp4", null));

        byte[] pngBytes = new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
        Map<Long, byte[]> blobs = new HashMap<>();
        blobs.put(4L, pngBytes);

        MmsInbox.PartStreamOpener opener = partId -> {
            if (partId == 3L) throw new FileNotFoundException("No entry for content://mms/part/3");
            if (partId == 5L) throw new SecurityException("Permission denial reading content://mms/part/5");
            byte[] data = blobs.get(partId);
            return data == null ? null : new ByteArrayInputStream(data);
        };

        String isoSubject = new String("Photo & Video".getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
        JsonObject body = MmsInbox.readParts(
                DEVICE_ID,
                77L,
                1700000500L,
                "+15551234567",
                isoSubject,
                106,
                new FakePartCursor(rows),
                opener);

        assertEquals(MmsInbox.inboundMmsId(DEVICE_ID, 77L, 1700000500L), body.get("smsId").getAsString());
        assertEquals("+15551234567", body.get("sender").getAsString());
        assertEquals(1700000500000L, body.get("receivedAtInMillis").getAsLong());
        assertEquals("Photo & Video", body.get("subject").getAsString());

        JsonArray attachments = body.getAsJsonArray("attachments");
        assertEquals(1, attachments.size());
        JsonObject healthy = attachments.get(0).getAsJsonObject();
        assertEquals("image/png", healthy.get("contentType").getAsString());
        assertEquals("healthy.png", healthy.get("name").getAsString());
        assertArrayEquals(pngBytes, Base64.decode(healthy.get("data").getAsString(), Base64.NO_WRAP));

        assertEquals(
                "Hello from MMS\n[SIMP: 2 attachment(s) omitted: unreadable part]",
                body.get("message").getAsString());
    }

    @Test
    public void attachmentOnlyMmsWithCorruptPartEmitsNonEmptyOmissionNotice() throws Exception {
        List<PartRow> rows = new ArrayList<>();
        rows.add(new PartRow(10L, "image/jpeg", "corrupt.jpg", null, null, null));

        JsonObject body = MmsInbox.readParts(
                DEVICE_ID,
                88L,
                1700000600L,
                "+15559876543",
                null,
                0,
                new FakePartCursor(rows),
                partId -> { throw new FileNotFoundException("Part file missing"); });

        assertEquals(0, body.getAsJsonArray("attachments").size());
        String message = body.get("message").getAsString();
        assertTrue("Non-empty omission notice required so receive-sms does not reject empty MMS", !message.isEmpty());
        assertEquals("[SIMP: 1 attachment(s) omitted: unreadable part]", message);
    }

    @Test
    public void combinesOversizedAndUnreadableOmissionsAndPreservesPureSizeNotice() throws Exception {
        byte[] oversized = new byte[MmsInbox.MAX_BYTES + 16];
        List<PartRow> sizeOnlyRows = new ArrayList<>();
        sizeOnlyRows.add(new PartRow(20L, "application/pdf", "huge.pdf", null, null, null));
        JsonObject sizeOnly = MmsInbox.readParts(
                DEVICE_ID,
                89L,
                1700000700L,
                "+15550001111",
                null,
                0,
                new FakePartCursor(sizeOnlyRows),
                partId -> new ByteArrayInputStream(oversized));
        assertEquals("[SIMP: 1 attachment(s) omitted: over 20 items or 5 MiB]", sizeOnly.get("message").getAsString());

        List<PartRow> mixedRows = new ArrayList<>();
        mixedRows.add(new PartRow(21L, "image/jpeg", "missing.jpg", null, null, null));
        mixedRows.add(new PartRow(22L, "application/pdf", "huge.pdf", null, null, null));
        JsonObject mixed = MmsInbox.readParts(
                DEVICE_ID,
                90L,
                1700000800L,
                "+15550001111",
                null,
                0,
                new FakePartCursor(mixedRows),
                partId -> {
                    if (partId == 21L) throw new FileNotFoundException("Missing");
                    return new ByteArrayInputStream(oversized);
                });
        assertEquals(
                "[SIMP: 2 attachment(s) omitted: over 20 items, 5 MiB, or unreadable part]",
                mixed.get("message").getAsString());
    }

    @Test
    public void propagatesMidStreamIoExceptionSoTransientReadFailuresStillRetry() {
        List<PartRow> rows = new ArrayList<>();
        rows.add(new PartRow(30L, "image/jpeg", "partial.jpg", null, null, null));

        InputStream failingStream = new InputStream() {
            private int readCount = 0;
            @Override public int read() throws IOException {
                if (readCount++ < 4) return 0x42;
                throw new IOException("Transient mid-stream disk read failure");
            }
        };

        try {
            MmsInbox.readParts(
                    DEVICE_ID,
                    91L,
                    1700000900L,
                    "+15550002222",
                    null,
                    0,
                    new FakePartCursor(rows),
                    partId -> failingStream);
            fail("Expected mid-stream IOException to propagate");
        } catch (IOException expected) {
            assertEquals("Transient mid-stream disk read failure", expected.getMessage());
        }
    }
}
