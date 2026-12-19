package android.util;

import java.nio.charset.StandardCharsets;

/** JVM substitute for Android's Base64 only; not shipped in the APK. */
public final class Base64 {
    public static final int DEFAULT = 0, NO_PADDING = 1, NO_WRAP = 2, URL_SAFE = 8;

    public static byte[] decode(String text, int flags) {
        return ((flags & URL_SAFE) != 0 ? java.util.Base64.getUrlDecoder() : java.util.Base64.getDecoder()).decode(text);
    }

    public static byte[] decode(byte[] input, int flags) {
        return decode(new String(input, StandardCharsets.ISO_8859_1), flags);
    }

    public static String encodeToString(byte[] bytes, int flags) {
        java.util.Base64.Encoder encoder = (flags & URL_SAFE) != 0 ? java.util.Base64.getUrlEncoder() : java.util.Base64.getEncoder();
        return ((flags & NO_PADDING) != 0 ? encoder.withoutPadding() : encoder).encodeToString(bytes);
    }

    public static byte[] encode(byte[] bytes, int flags) {
        return encodeToString(bytes, flags).getBytes(StandardCharsets.ISO_8859_1);
    }
}
