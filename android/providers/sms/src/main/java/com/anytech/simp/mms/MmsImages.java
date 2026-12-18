package com.anytech.simp.mms;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.media.ExifInterface;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/** Shrinks still images until an MMS fits the carrier's size limit, as messaging apps do. */
final class MmsImages {
    private static final Set<String> STILL = new HashSet<>(Arrays.asList("image/jpeg", "image/png", "image/webp", "image/bmp", "image/heic", "image/heif"));
    private static final int[] SIDES = {1600, 1280, 1024, 800, 640, 480, 320};
    private static final int[] QUALITIES = {85, 70, 55, 40};

    private MmsImages() {}

    /** The PDU from {@code compose}, with still images re-encoded as smaller JPEGs while it exceeds {@code limit}. */
    static byte[] fit(List<MmsPdu.Part> parts, int limit, Function<List<MmsPdu.Part>, byte[]> compose) {
        byte[] pdu = compose.apply(parts);
        if (limit <= 0 || pdu.length <= limit) return pdu;
        boolean still = false;
        for (MmsPdu.Part part : parts) still |= STILL.contains(part.contentType);
        if (!still) return pdu;
        for (int side : SIDES) {
            List<Bitmap> bitmaps = new ArrayList<>();
            try {
                for (MmsPdu.Part part : parts) bitmaps.add(STILL.contains(part.contentType) ? decode(part.data, side) : null);
                for (int quality : QUALITIES) {
                    List<MmsPdu.Part> smaller = new ArrayList<>();
                    for (int i = 0; i < parts.size(); i++) {
                        MmsPdu.Part part = parts.get(i);
                        byte[] jpeg = bitmaps.get(i) == null ? null : jpeg(bitmaps.get(i), quality);
                        // A small image can grow as a JPEG; keep the original unless re-encoding saves bytes.
                        smaller.add(jpeg == null || jpeg.length >= part.data.length ? part : new MmsPdu.Part("image/jpeg", jpegName(part.name), jpeg));
                    }
                    pdu = compose.apply(smaller);
                    if (pdu.length <= limit) return pdu;
                }
            } finally {
                for (Bitmap bitmap : bitmaps) if (bitmap != null) bitmap.recycle();
            }
        }
        return pdu;
    }

    /** At most {@code side} pixels on the longer edge, upright, with transparency flattened onto white. */
    private static Bitmap decode(byte[] data, int side) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / (options.inSampleSize * 2) >= side) options.inSampleSize *= 2;
        Bitmap bitmap = BitmapFactory.decodeByteArray(data, 0, data.length, options);
        if (bitmap == null) return null;
        Matrix matrix = new Matrix();
        int longest = Math.max(bitmap.getWidth(), bitmap.getHeight());
        if (longest > side) matrix.postScale(side / (float) longest, side / (float) longest);
        int rotation = rotation(data);
        if (rotation != 0) matrix.postRotate(rotation);
        Bitmap shaped = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
        if (shaped != bitmap) bitmap.recycle();
        if (!shaped.hasAlpha()) return shaped;
        Bitmap flat = Bitmap.createBitmap(shaped.getWidth(), shaped.getHeight(), Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(flat);
        canvas.drawColor(Color.WHITE);
        canvas.drawBitmap(shaped, 0, 0, null);
        shaped.recycle();
        return flat;
    }

    // Decoding drops EXIF, so apply a camera photo's orientation to the pixels.
    private static int rotation(byte[] data) {
        try {
            switch (new ExifInterface(new ByteArrayInputStream(data)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                case ExifInterface.ORIENTATION_ROTATE_90: return 90;
                case ExifInterface.ORIENTATION_ROTATE_180: return 180;
                case ExifInterface.ORIENTATION_ROTATE_270: return 270;
                default: return 0;
            }
        } catch (Exception e) { return 0; }
    }

    private static byte[] jpeg(Bitmap bitmap, int quality) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out);
        return out.toByteArray();
    }

    static String jpegName(String name) {
        if (name == null) return null;
        int dot = name.lastIndexOf('.');
        return (dot > 0 ? name.substring(0, dot) : name) + ".jpg";
    }
}
