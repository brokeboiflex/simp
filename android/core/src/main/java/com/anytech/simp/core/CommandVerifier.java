package com.anytech.simp.core;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Signs exact payload bytes; no cross-language JSON canonicalization. */
public final class CommandVerifier {
    private static final Pattern HEX_64 = Pattern.compile("\\A[a-f0-9]{64}\\z");
    private static final Pattern BASE64URL = Pattern.compile("\\A[A-Za-z0-9_-]+\\z");
    private static final Pattern UUID_PATTERN = Pattern.compile("\\A[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\z");

    public static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder();
        for (byte b : bytes) out.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        return out.toString();
    }

    public static boolean isUuid(String value) {
        return value != null && value.length() == 36 && UUID_PATTERN.matcher(value).matches();
    }

    public static JsonObject verify(JsonObject delivery, String deviceId, String apiKey) throws Exception {
        if (delivery == null || deviceId == null || deviceId.isEmpty() || apiKey == null || apiKey.isEmpty()) {
            throw new SecurityException("Missing command delivery or credentials");
        }
        String payload = stringField(delivery, "payload");
        String signature = stringField(delivery, "signature");
        if (payload == null || signature == null || payload.isEmpty() || payload.length() > 65536
                || signature.length() != 64 || !HEX_64.matcher(signature).matches()) {
            throw new SecurityException("Invalid command signature");
        }
        String hash = hex(MessageDigest.getInstance("SHA-256").digest(apiKey.getBytes(StandardCharsets.UTF_8)));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(hash.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] actual = hex(mac.doFinal(payload.getBytes(StandardCharsets.US_ASCII))).getBytes(StandardCharsets.US_ASCII);
        if (!MessageDigest.isEqual(actual, signature.getBytes(StandardCharsets.US_ASCII))) {
            throw new SecurityException("Invalid command signature");
        }
        if (!BASE64URL.matcher(payload).matches()) throw new SecurityException("Invalid command payload");
        final JsonObject command;
        try {
            byte[] decoded = android.util.Base64.decode(payload, android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
            JsonElement parsed = JsonParser.parseString(new String(decoded, StandardCharsets.UTF_8));
            if (!parsed.isJsonObject()) throw new SecurityException("Invalid command payload");
            command = parsed.getAsJsonObject();
        } catch (SecurityException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new SecurityException("Invalid command payload", e);
        }
        Long version = exactLong(command, "version");
        String targetDeviceId = stringField(command, "deviceId");
        if (version == null || version != 1L || targetDeviceId == null || !deviceId.equalsIgnoreCase(targetDeviceId)) {
            throw new SecurityException("Wrong command target/version");
        }
        if (!isUuid(stringField(command, "id"))) throw new SecurityException("Invalid command id");
        Long expiresAt = exactLong(command, "expiresAt");
        if (expiresAt == null || expiresAt < 0L) throw new SecurityException("Invalid command expiry");
        JsonElement params = command.get("params");
        if (params == null || !params.isJsonObject()) throw new SecurityException("Invalid command params");
        String expectedScope = scopeOf(stringField(command, "type"));
        String actualScope = stringField(command, "scope");
        if (expectedScope == null || !expectedScope.equals(actualScope)) {
            throw new SecurityException("Wrong command scope");
        }
        return command;
    }

    /** spec/core/transport.md: sms.* / mms.* -> sms, voice.* -> voice, notifications.* -> notifications, signals.* -> signals, ui.* -> ui, screen.* -> screen, data.* -> data. */
    public static String scopeOf(String type) {
        if (type == null) return null;
        if (type.startsWith("sms.") || type.startsWith("mms.")) return type.length() > 4 ? "sms" : null;
        if (type.startsWith("voice.")) return type.length() > 6 ? "voice" : null;
        if (type.startsWith("notifications.")) return type.length() > 14 ? "notifications" : null;
        if (type.startsWith("signals.")) return type.length() > 8 ? "signals" : null;
        if (type.startsWith("ui.")) return type.length() > 3 ? "ui" : null;
        if (type.startsWith("screen.")) return type.length() > 7 ? "screen" : null;
        if (type.startsWith("data.")) return type.length() > 5 ? "data" : null;
        return null;
    }

    private static String stringField(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString() ? el.getAsString() : null;
    }

    private static Long exactLong(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) return null;
        try {
            BigDecimal bd = el.getAsBigDecimal();
            if (bd.stripTrailingZeros().scale() > 0) return null;
            return bd.longValueExact();
        } catch (RuntimeException e) {
            return null;
        }
    }
}
