package com.vernu.sms.core;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Signs exact payload bytes; no cross-language JSON canonicalization. */
public final class CommandVerifier {
    public static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder();
        for (byte b : bytes) out.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        return out.toString();
    }
    public static JsonObject verify(JsonObject delivery, String deviceId, String apiKey) throws Exception {
        String payload = delivery.get("payload").getAsString();
        String signature = delivery.get("signature").getAsString();
        if (payload.length() > 65536 || !signature.matches("[a-f0-9]{64}")) throw new SecurityException("Invalid command signature");
        String hash = hex(MessageDigest.getInstance("SHA-256").digest(apiKey.getBytes(StandardCharsets.UTF_8)));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(hash.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] actual = hex(mac.doFinal(payload.getBytes(StandardCharsets.US_ASCII))).getBytes(StandardCharsets.US_ASCII);
        if (!MessageDigest.isEqual(actual, signature.getBytes(StandardCharsets.US_ASCII))) throw new SecurityException("Invalid command signature");
        byte[] decoded = android.util.Base64.decode(payload, android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
        JsonObject command = JsonParser.parseString(new String(decoded, StandardCharsets.UTF_8)).getAsJsonObject();
        if (command.get("version").getAsInt() != 1 || !deviceId.equals(command.get("deviceId").getAsString())) throw new SecurityException("Wrong command target/version");
        java.util.UUID.fromString(command.get("id").getAsString());
        if (!command.get("scope").getAsString().equals(scopeOf(command.get("type").getAsString()))) throw new SecurityException("Wrong command scope");
        return command;
    }
    /** spec/core/transport.md: voice.* needs the voice grant; sms.* and mms.* need sms. */
    static String scopeOf(String type) {
        if (type.startsWith("voice.")) return "voice";
        return type.startsWith("sms.") || type.startsWith("mms.") ? "sms" : null;
    }
}
