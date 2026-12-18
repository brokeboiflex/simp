package com.anytech.simp.core;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** A scanned setup code. Format: spec/core/transport.md, "Setup link". */
public final class SetupLink {
    private static final String PREFIX = "simp://setup";

    /** API base URL, or null to keep the phone's configured one. */
    public final String url;
    /** Enrollment token for a new device, or null when the link attaches an existing device. */
    public final String token;
    public final String deviceId, apiKey;

    private SetupLink(String url, String token, String deviceId, String apiKey) {
        this.url = url; this.token = token; this.deviceId = deviceId; this.apiKey = apiKey;
    }

    /** Reads a setup link, or a bare enrollment token from an older QR code. */
    public static SetupLink parse(String text) {
        String value = text == null ? "" : text.trim();
        if (value.isEmpty()) throw new IllegalArgumentException("Enter a setup code");
        if (!value.toLowerCase(Locale.ROOT).startsWith("simp:")) {
            if (value.contains("://") || value.matches(".*\\s.*")) throw notSetupCode();
            return new SetupLink(null, value, null, null);
        }
        String rest = value.substring(Math.min(value.length(), PREFIX.length()));
        if (!value.regionMatches(true, 0, PREFIX, 0, PREFIX.length()) || !(rest.isEmpty() || rest.startsWith("?"))) throw notSetupCode();

        Map<String, String> query = new HashMap<>();
        for (String pair : rest.isEmpty() ? new String[0] : rest.substring(1).split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String key = decode(pair.substring(0, eq));
            if (!query.containsKey(key)) query.put(key, decode(pair.substring(eq + 1)));
        }
        String url = blankToNull(query.get("url")), token = blankToNull(query.get("token"));
        String device = blankToNull(query.get("device")), key = blankToNull(query.get("key"));
        if (url != null && !url.matches("(?i)https?://.+")) throw notSetupCode();
        boolean attaches = device != null && key != null;
        if ((token == null) == !attaches || (token != null && (device != null || key != null))) throw notSetupCode();
        return new SetupLink(url, token, device, key);
    }

    private static String decode(String value) {
        // URLDecoder is a form decoder; a setup link's + is a literal plus.
        try { return URLDecoder.decode(value.replace("+", "%2B"), "UTF-8"); }
        catch (UnsupportedEncodingException | IllegalArgumentException e) { throw notSetupCode(); }
    }

    private static String blankToNull(String value) { return value == null || value.trim().isEmpty() ? null : value.trim(); }

    private static IllegalArgumentException notSetupCode() { return new IllegalArgumentException("This is not a setup code"); }
}
