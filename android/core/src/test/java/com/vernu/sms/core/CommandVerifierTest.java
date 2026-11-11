package com.vernu.sms.core;
import com.google.gson.*;
import java.io.InputStreamReader;
import org.junit.Test;
import static org.junit.Assert.*;
public class CommandVerifierTest {
    private JsonObject fixture() { return JsonParser.parseReader(new InputStreamReader(getClass().getResourceAsStream("/signed-command.json"))).getAsJsonObject(); }
    @Test public void acceptsSpecHmacOverBase64UrlBytes() throws Exception {
        JsonObject f = fixture();
        assertEquals("voice.preflight", CommandVerifier.verify(f.getAsJsonObject("delivery"), f.get("deviceId").getAsString(), f.get("apiKey").getAsString()).get("type").getAsString());
    }
    @Test public void scopeFollowsTheCommandFamily() {
        assertEquals("sms", CommandVerifier.scopeOf("sms.send"));
        assertEquals("sms", CommandVerifier.scopeOf("mms.send"));
        assertEquals("voice", CommandVerifier.scopeOf("voice.dial"));
        assertNull(CommandVerifier.scopeOf("smsx.send"));
        assertNull(CommandVerifier.scopeOf("send"));
    }
    @Test public void rejectsWrongOwningKey() {
        JsonObject f = fixture();
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(f.getAsJsonObject("delivery"), f.get("deviceId").getAsString(), "other-key"));
    }
    @Test public void rejectsDifferentTargetEvenWithValidSignature() {
        JsonObject f = fixture();
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(f.getAsJsonObject("delivery"), "another-device", f.get("apiKey").getAsString()));
    }
    @Test public void rejectsPayloadTampering() {
        JsonObject f = fixture(), d = f.getAsJsonObject("delivery"); d.addProperty("payload", d.get("payload").getAsString() + "A");
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(d, f.get("deviceId").getAsString(), f.get("apiKey").getAsString()));
    }
}
