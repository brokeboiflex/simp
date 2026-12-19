package com.anytech.simp.core;
import com.google.gson.*;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.Test;
import static org.junit.Assert.*;
public class CommandVerifierTest {
    private static final String DEVICE_ID = "6af4dfea-6ee9-4714-b8c0-e843845adabc";
    private static final String API_KEY = "sk_test_device_key_not_a_real_credential";

    private JsonObject fixture() { return JsonParser.parseReader(new InputStreamReader(getClass().getResourceAsStream("/signed-command.json"))).getAsJsonObject(); }

    private static JsonObject signRawPayload(String payload, String apiKey) throws Exception {
        String hash = CommandVerifier.hex(MessageDigest.getInstance("SHA-256").digest(apiKey.getBytes(StandardCharsets.UTF_8)));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(hash.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = CommandVerifier.hex(mac.doFinal(payload.getBytes(StandardCharsets.US_ASCII)));
        JsonObject delivery = new JsonObject();
        delivery.addProperty("kind", "command");
        delivery.addProperty("payload", payload);
        delivery.addProperty("signature", signature);
        return delivery;
    }

    private static JsonObject signUtf8(String rawText, String apiKey) throws Exception {
        String payload = android.util.Base64.encodeToString(
                rawText.getBytes(StandardCharsets.UTF_8),
                android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
        return signRawPayload(payload, apiKey);
    }

    private static JsonObject signDelivery(JsonObject command, String apiKey) throws Exception {
        return signUtf8(command.toString(), apiKey);
    }

    private static JsonObject commandEnvelope(String deviceId, String type, String scope) {
        JsonObject cmd = new JsonObject();
        cmd.addProperty("version", 1);
        cmd.addProperty("id", "b7ceac64-de1d-42fc-bddb-e8f659676987");
        cmd.addProperty("deviceId", deviceId);
        if (type != null) cmd.addProperty("type", type);
        if (scope != null) cmd.addProperty("scope", scope);
        cmd.add("params", new JsonObject());
        cmd.addProperty("idempotencyKey", "test-key");
        cmd.addProperty("createdAt", 1_000_000L);
        cmd.addProperty("expiresAt", 1_060_000L);
        return cmd;
    }

    @Test public void acceptsSpecHmacOverBase64UrlBytes() throws Exception {
        JsonObject f = fixture();
        assertEquals("voice.preflight", CommandVerifier.verify(f.getAsJsonObject("delivery"), f.get("deviceId").getAsString(), f.get("apiKey").getAsString()).get("type").getAsString());
    }

    @Test public void acceptsCaseInsensitiveDeviceIdUuid() throws Exception {
        JsonObject upperTarget = signDelivery(commandEnvelope(DEVICE_ID.toUpperCase(java.util.Locale.ROOT), "signals.status", "signals"), API_KEY);
        assertEquals("signals.status", CommandVerifier.verify(upperTarget, DEVICE_ID.toLowerCase(java.util.Locale.ROOT), API_KEY).get("type").getAsString());
        JsonObject lowerTarget = signDelivery(commandEnvelope(DEVICE_ID.toLowerCase(java.util.Locale.ROOT), "notifications.list", "notifications"), API_KEY);
        assertEquals("notifications.list", CommandVerifier.verify(lowerTarget, DEVICE_ID.toUpperCase(java.util.Locale.ROOT), API_KEY).get("type").getAsString());
    }

    @Test public void scopeFollowsTheCommandFamily() {
        assertEquals("sms", CommandVerifier.scopeOf("sms.send"));
        assertEquals("sms", CommandVerifier.scopeOf("mms.send"));
        assertEquals("voice", CommandVerifier.scopeOf("voice.dial"));
        assertEquals("notifications", CommandVerifier.scopeOf("notifications.list"));
        assertEquals("notifications", CommandVerifier.scopeOf("notifications.dismiss"));
        assertEquals("notifications", CommandVerifier.scopeOf("notifications.configure"));
        assertEquals("notifications", CommandVerifier.scopeOf("notifications.posted"));
        assertEquals("notifications", CommandVerifier.scopeOf("notifications.removed"));
        assertEquals("signals", CommandVerifier.scopeOf("signals.status"));
        assertEquals("signals", CommandVerifier.scopeOf("signals.call_log"));
        assertEquals("signals", CommandVerifier.scopeOf("signals.sms_log"));
        assertEquals("ui", CommandVerifier.scopeOf("ui.tree"));
        assertEquals("ui", CommandVerifier.scopeOf("ui.find"));
        assertEquals("ui", CommandVerifier.scopeOf("ui.tap"));
        assertEquals("ui", CommandVerifier.scopeOf("ui.type"));
        assertEquals("ui", CommandVerifier.scopeOf("ui.scroll"));
        assertEquals("ui", CommandVerifier.scopeOf("ui.gesture"));
        assertEquals("ui", CommandVerifier.scopeOf("ui.global"));
        assertEquals("ui", CommandVerifier.scopeOf("ui.wait"));
        assertEquals("ui", CommandVerifier.scopeOf("ui.screenshot"));
        assertEquals("screen", CommandVerifier.scopeOf("screen.start"));
        assertEquals("screen", CommandVerifier.scopeOf("screen.stop"));
        assertEquals("data", CommandVerifier.scopeOf("data.contacts.list"));
        assertEquals("data", CommandVerifier.scopeOf("data.contacts.upsert"));
        assertEquals("data", CommandVerifier.scopeOf("data.contacts.delete"));
        assertEquals("data", CommandVerifier.scopeOf("data.clipboard.get"));
        assertEquals("data", CommandVerifier.scopeOf("data.clipboard.set"));
        assertEquals("data", CommandVerifier.scopeOf("data.files.list"));
        assertEquals("data", CommandVerifier.scopeOf("data.files.stat"));
        assertEquals("data", CommandVerifier.scopeOf("data.files.mkdir"));
        assertEquals("data", CommandVerifier.scopeOf("data.files.delete"));
        assertEquals("data", CommandVerifier.scopeOf("data.files.pull"));
        assertEquals("data", CommandVerifier.scopeOf("data.files.push"));
        assertEquals("data", CommandVerifier.scopeOf("data.apps.list"));
        assertEquals("data", CommandVerifier.scopeOf("data.apps.launch"));
        assertEquals("data", CommandVerifier.scopeOf("data.apps.install"));
        assertEquals("data", CommandVerifier.scopeOf("data.apps.uninstall"));
        assertNull(CommandVerifier.scopeOf("smsx.send"));
        assertNull(CommandVerifier.scopeOf("notification.list"));
        assertNull(CommandVerifier.scopeOf("notificationsx.list"));
        assertNull(CommandVerifier.scopeOf("signal.status"));
        assertNull(CommandVerifier.scopeOf("signalsx.status"));
        assertNull(CommandVerifier.scopeOf("uix.tree"));
        assertNull(CommandVerifier.scopeOf("screenx.start"));
        assertNull(CommandVerifier.scopeOf("datax.files.list"));
        assertNull(CommandVerifier.scopeOf("send"));
        assertNull(CommandVerifier.scopeOf("sms."));
        assertNull(CommandVerifier.scopeOf("voice."));
        assertNull(CommandVerifier.scopeOf("notifications."));
        assertNull(CommandVerifier.scopeOf("signals."));
        assertNull(CommandVerifier.scopeOf("ui."));
        assertNull(CommandVerifier.scopeOf("screen."));
        assertNull(CommandVerifier.scopeOf("data."));
        assertNull(CommandVerifier.scopeOf(""));
        assertNull(CommandVerifier.scopeOf(null));
    }

    @Test public void verifiesNotificationsAndSignalsAndUiCommands() throws Exception {
        JsonObject notif = signDelivery(commandEnvelope(DEVICE_ID, "notifications.list", "notifications"), API_KEY);
        assertEquals("notifications.list", CommandVerifier.verify(notif, DEVICE_ID, API_KEY).get("type").getAsString());
        JsonObject sig = signDelivery(commandEnvelope(DEVICE_ID, "signals.status", "signals"), API_KEY);
        assertEquals("signals.status", CommandVerifier.verify(sig, DEVICE_ID, API_KEY).get("type").getAsString());
        JsonObject ui = signDelivery(commandEnvelope(DEVICE_ID, "ui.tree", "ui"), API_KEY);
        assertEquals("ui.tree", CommandVerifier.verify(ui, DEVICE_ID, API_KEY).get("type").getAsString());
        JsonObject uiShot = signDelivery(commandEnvelope(DEVICE_ID, "ui.screenshot", "ui"), API_KEY);
        assertEquals("ui.screenshot", CommandVerifier.verify(uiShot, DEVICE_ID, API_KEY).get("type").getAsString());
        JsonObject screenStart = signDelivery(commandEnvelope(DEVICE_ID, "screen.start", "screen"), API_KEY);
        assertEquals("screen.start", CommandVerifier.verify(screenStart, DEVICE_ID, API_KEY).get("type").getAsString());
        JsonObject dataPull = signDelivery(commandEnvelope(DEVICE_ID, "data.files.pull", "data"), API_KEY);
        assertEquals("data.files.pull", CommandVerifier.verify(dataPull, DEVICE_ID, API_KEY).get("type").getAsString());
    }

    @Test public void rejectsNullOrEmptyArgumentsWithSecurityException() {
        JsonObject valid = fixture().getAsJsonObject("delivery");
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(null, DEVICE_ID, API_KEY));
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(valid, null, API_KEY));
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(valid, "", API_KEY));
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(valid, DEVICE_ID, null));
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(valid, DEVICE_ID, ""));
    }

    @Test public void rejectsMissingOrWrongTypeDeliveryFieldsWithSecurityException() {
        String zeroSig = "0000000000000000000000000000000000000000000000000000000000000000";
        JsonObject missingPayload = new JsonObject();
        missingPayload.addProperty("signature", zeroSig);
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(missingPayload, DEVICE_ID, API_KEY));

        JsonObject numericPayload = new JsonObject();
        numericPayload.addProperty("payload", 12345);
        numericPayload.addProperty("signature", zeroSig);
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(numericPayload, DEVICE_ID, API_KEY));

        JsonObject objectSignature = new JsonObject();
        objectSignature.addProperty("payload", "e30");
        objectSignature.add("signature", new JsonObject());
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(objectSignature, DEVICE_ID, API_KEY));

        JsonObject nullFields = new JsonObject();
        nullFields.add("payload", JsonNull.INSTANCE);
        nullFields.add("signature", JsonNull.INSTANCE);
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(nullFields, DEVICE_ID, API_KEY));
    }

    @Test public void rejectsInvalidBase64AndNonObjectPayloadsWithSecurityException() throws Exception {
        JsonObject badChars = signRawPayload("not!valid!base64!!", API_KEY);
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(badChars, DEVICE_ID, API_KEY));

        JsonObject badLength = signRawPayload("A", API_KEY);
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(badLength, DEVICE_ID, API_KEY));

        JsonObject badJson = signUtf8("{not valid json", API_KEY);
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(badJson, DEVICE_ID, API_KEY));

        JsonObject jsonArray = signUtf8("[1,2,3]", API_KEY);
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(jsonArray, DEVICE_ID, API_KEY));

        JsonObject jsonString = signUtf8("\"hello\"", API_KEY);
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(jsonString, DEVICE_ID, API_KEY));

        JsonObject jsonNull = signUtf8("null", API_KEY);
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(jsonNull, DEVICE_ID, API_KEY));
    }

    @Test public void rejectsMalformedVersionAndDeviceIdWithSecurityException() throws Exception {
        JsonObject missingVersion = commandEnvelope(DEVICE_ID, "signals.status", "signals");
        missingVersion.remove("version");
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(signDelivery(missingVersion, API_KEY), DEVICE_ID, API_KEY));

        JsonObject stringVersion = commandEnvelope(DEVICE_ID, "signals.status", "signals");
        stringVersion.addProperty("version", "1");
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(signDelivery(stringVersion, API_KEY), DEVICE_ID, API_KEY));

        JsonObject floatVersion = commandEnvelope(DEVICE_ID, "signals.status", "signals");
        floatVersion.addProperty("version", 1.5);
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(signDelivery(floatVersion, API_KEY), DEVICE_ID, API_KEY));

        JsonObject wrongVersion = commandEnvelope(DEVICE_ID, "signals.status", "signals");
        wrongVersion.addProperty("version", 2);
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(signDelivery(wrongVersion, API_KEY), DEVICE_ID, API_KEY));

        JsonObject missingDevice = commandEnvelope(DEVICE_ID, "signals.status", "signals");
        missingDevice.remove("deviceId");
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(signDelivery(missingDevice, API_KEY), DEVICE_ID, API_KEY));

        JsonObject nonStringDevice = commandEnvelope(DEVICE_ID, "signals.status", "signals");
        nonStringDevice.addProperty("deviceId", 123);
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(signDelivery(nonStringDevice, API_KEY), DEVICE_ID, API_KEY));
    }

    @Test public void rejectsInvalidIdExpiryAndParamsWithSecurityException() throws Exception {
        JsonObject badUuid = commandEnvelope(DEVICE_ID, "signals.status", "signals");
        badUuid.addProperty("id", "not-a-uuid");
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(signDelivery(badUuid, API_KEY), DEVICE_ID, API_KEY));

        JsonObject shortUuid = commandEnvelope(DEVICE_ID, "signals.status", "signals");
        shortUuid.addProperty("id", "1-2-3-4-5");
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(signDelivery(shortUuid, API_KEY), DEVICE_ID, API_KEY));

        JsonObject trailingNewlineUuid = commandEnvelope(DEVICE_ID, "signals.status", "signals");
        trailingNewlineUuid.addProperty("id", "b7ceac64-de1d-42fc-bddb-e8f659676987\n");
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(signDelivery(trailingNewlineUuid, API_KEY), DEVICE_ID, API_KEY));

        JsonObject missingId = commandEnvelope(DEVICE_ID, "signals.status", "signals");
        missingId.remove("id");
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(signDelivery(missingId, API_KEY), DEVICE_ID, API_KEY));

        JsonObject missingExpiry = commandEnvelope(DEVICE_ID, "signals.status", "signals");
        missingExpiry.remove("expiresAt");
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(signDelivery(missingExpiry, API_KEY), DEVICE_ID, API_KEY));

        JsonObject stringExpiry = commandEnvelope(DEVICE_ID, "signals.status", "signals");
        stringExpiry.addProperty("expiresAt", "1060000");
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(signDelivery(stringExpiry, API_KEY), DEVICE_ID, API_KEY));

        JsonObject floatExpiry = commandEnvelope(DEVICE_ID, "signals.status", "signals");
        floatExpiry.addProperty("expiresAt", 1060000.25);
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(signDelivery(floatExpiry, API_KEY), DEVICE_ID, API_KEY));

        JsonObject negativeExpiry = commandEnvelope(DEVICE_ID, "signals.status", "signals");
        negativeExpiry.addProperty("expiresAt", -1L);
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(signDelivery(negativeExpiry, API_KEY), DEVICE_ID, API_KEY));

        JsonObject overflowExpiry = commandEnvelope(DEVICE_ID, "signals.status", "signals");
        overflowExpiry.addProperty("expiresAt", new java.math.BigInteger("99999999999999999999"));
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(signDelivery(overflowExpiry, API_KEY), DEVICE_ID, API_KEY));

        JsonObject missingParams = commandEnvelope(DEVICE_ID, "signals.status", "signals");
        missingParams.remove("params");
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(signDelivery(missingParams, API_KEY), DEVICE_ID, API_KEY));

        JsonObject arrayParams = commandEnvelope(DEVICE_ID, "signals.status", "signals");
        arrayParams.add("params", new JsonArray());
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(signDelivery(arrayParams, API_KEY), DEVICE_ID, API_KEY));

        JsonObject nullParams = commandEnvelope(DEVICE_ID, "signals.status", "signals");
        nullParams.add("params", JsonNull.INSTANCE);
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(signDelivery(nullParams, API_KEY), DEVICE_ID, API_KEY));
    }

    @Test public void rejectsUnknownOrMissingScopeWithoutNpe() throws Exception {
        JsonObject unknownType = signDelivery(commandEnvelope(DEVICE_ID, "notification.list", "notifications"), API_KEY);
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(unknownType, DEVICE_ID, API_KEY));
        JsonObject missingType = signDelivery(commandEnvelope(DEVICE_ID, null, "signals"), API_KEY);
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(missingType, DEVICE_ID, API_KEY));
        JsonObject missingScope = signDelivery(commandEnvelope(DEVICE_ID, "signals.status", null), API_KEY);
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(missingScope, DEVICE_ID, API_KEY));
        JsonObject mismatchedScope = signDelivery(commandEnvelope(DEVICE_ID, "signals.status", "notifications"), API_KEY);
        assertThrows(SecurityException.class, () -> CommandVerifier.verify(mismatchedScope, DEVICE_ID, API_KEY));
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
