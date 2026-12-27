package com.anytech.simp.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import com.anytech.simp.AppConstants;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;
import org.junit.Test;

/**
 * End-to-end JVM unit tests for {@link GatewayRuntime}'s pre-{@code ready} WebSocket command buffering,
 * post-{@code ready} grant application + journal deduplication, session-reset clearing, and HTTP {@code pullPending}
 * passthrough.
 */
public class GatewayHandshakeBufferTest {
    private static final String DEVICE_ID = "6af4dfea-6ee9-4714-b8c0-e843845adabc";
    private static final String API_KEY = "sk_test_handshake_race_device_credential";
    private static final String BASE_URL = "https://gateway.simp.test/api/v1/sender/";

    private static String commandId(int index) {
        return String.format(Locale.ROOT, "00000000-0000-4000-8000-%012d", index);
    }

    private static JsonObject signedCommandFrame(String id, String type, String scope, String text) throws Exception {
        return signedCommandFrameForKey(DEVICE_ID, API_KEY, id, type, scope, text);
    }

    private static JsonObject signedCommandFrameForKey(
            String deviceId,
            String apiKey,
            String id,
            String type,
            String scope,
            String text) throws Exception {
        JsonObject params = new JsonObject();
        params.addProperty("message", text);
        JsonObject envelope = new JsonObject();
        envelope.addProperty("version", 1);
        envelope.addProperty("id", id);
        envelope.addProperty("deviceId", deviceId);
        envelope.addProperty("type", type);
        envelope.addProperty("scope", scope);
        envelope.add("params", params);
        envelope.addProperty("idempotencyKey", "idem-" + id);
        long now = System.currentTimeMillis();
        envelope.addProperty("createdAt", now);
        envelope.addProperty("expiresAt", now + 120_000L);

        String payload = android.util.Base64.encodeToString(
                envelope.toString().getBytes(StandardCharsets.UTF_8),
                android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
        String keyHash = CommandVerifier.hex(
                MessageDigest.getInstance("SHA-256").digest(apiKey.getBytes(StandardCharsets.UTF_8)));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(keyHash.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = CommandVerifier.hex(mac.doFinal(payload.getBytes(StandardCharsets.US_ASCII)));

        JsonObject delivery = new JsonObject();
        delivery.addProperty("kind", "command");
        delivery.addProperty("payload", payload);
        delivery.addProperty("signature", signature);
        return delivery;
    }

    private static JsonObject readyFrame(String... grants) {
        JsonObject ready = new JsonObject();
        ready.addProperty("kind", "ready");
        JsonArray arr = new JsonArray();
        for (String grant : grants) arr.add(grant);
        ready.add("grants", arr);
        return ready;
    }

    @Test
    public void buffersPreReadySocketCommandsDispatchesAfterReadyGrantsAndDeduplicatesPostReadyReplay() throws Exception {
        Harness h = new Harness();
        h.runtime.connect();
        h.work.drain();

        FakeWebSocket ws = h.latestSocket();
        assertNotNull("Expected WebSocket connection attempt", ws);
        ws.open();
        h.work.drain();

        assertEquals("Expected hello frame on open", "hello", ws.lastSentOfKind("hello").get("kind").getAsString());
        assertFalse("sms grant must still be absent before ready", h.runtime.hasGrant("sms"));

        // Arrive BEFORE {kind:"ready"} — previously this journaled and permanently failed with SecurityException!
        String id1 = commandId(1);
        String id2 = commandId(2);
        JsonObject cmd1 = signedCommandFrame(id1, "sms.send", "sms", "first pre-ready");
        JsonObject cmd2 = signedCommandFrame(id2, "sms.send", "sms", "second pre-ready");
        ws.deliverText(cmd1.toString());
        // Also deliver a pre-ready duplicate of cmd1 and a malformed command before cmd2 to verify resilience.
        ws.deliverText(cmd1.toString());
        JsonObject forged = cmd1.deepCopy();
        forged.addProperty("signature", "0000000000000000000000000000000000000000000000000000000000000000");
        ws.deliverText(forged.toString());
        ws.deliverText(cmd2.toString());
        h.work.drain();

        assertEquals("Pre-ready frames must be buffered without executing", 0, h.executedMessages.size());
        assertEquals(4, h.runtime.preReadyCommandCount());
        assertFalse("Pre-ready command must NOT write premature failure to journal",
                h.journalPrefs.contains("device:" + DEVICE_ID + ":command:" + id1));
        assertTrue("No result frame may be sent before ready", ws.sentFramesOfKind("result").isEmpty());

        // Now deliver {kind:"ready", grants:["sms"]}.
        ws.deliverText(readyFrame("sms").toString());
        h.work.drain();

        assertEquals(0, h.runtime.preReadyCommandCount());
        assertTrue(h.runtime.hasGrant("sms"));
        assertEquals(Arrays.asList("first pre-ready", "second pre-ready"), h.executedMessages);

        JsonObject res1 = ws.resultForCommand(id1);
        JsonObject res2 = ws.resultForCommand(id2);
        assertNotNull(res1);
        assertNotNull(res2);
        assertEquals("succeeded", res1.get("status").getAsString());
        assertEquals("succeeded", res2.get("status").getAsString());

        // Server ALSO replays cmd1 after ready before processing result: journal deduplicates without re-executing!
        int resultsBeforeReplay = ws.resultsCountForCommand(id1);
        ws.deliverText(cmd1.toString());
        h.work.drain();

        assertEquals("Duplicate post-ready replay must not execute provider twice",
                Arrays.asList("first pre-ready", "second pre-ready"), h.executedMessages);
        assertEquals("Duplicate post-ready replay resends cached result idempotently",
                resultsBeforeReplay + 1, ws.resultsCountForCommand(id1));
    }

    @Test
    public void capsPreReadySocketBufferAtSixtyFourWithoutJournalingOverflow() throws Exception {
        Harness h = new Harness();
        h.runtime.connect();
        h.work.drain();

        FakeWebSocket ws = h.latestSocket();
        ws.open();
        h.work.drain();

        for (int i = 1; i <= 70; i++) {
            ws.deliverText(signedCommandFrame(commandId(i), "sms.send", "sms", "msg-" + i).toString());
        }
        h.work.drain();

        assertEquals(ControlChannel.MAX_PRE_READY_SOCKET_COMMANDS, h.runtime.preReadyCommandCount());
        assertEquals(0, h.executedMessages.size());
        assertFalse("Overflow command 65 must not be journaled",
                h.journalPrefs.contains("device:" + DEVICE_ID + ":command:" + commandId(65)));

        ws.deliverText(readyFrame("sms").toString());
        h.work.drain();

        assertEquals(0, h.runtime.preReadyCommandCount());
        assertEquals(64, h.executedMessages.size());
        assertEquals("msg-1", h.executedMessages.get(0));
        assertEquals("msg-64", h.executedMessages.get(63));
        assertFalse("Dropped overflow command 65 remains unjournaled so server replay executes it cleanly",
                h.journalPrefs.contains("device:" + DEVICE_ID + ":command:" + commandId(65)));

        // When the server replays command 65 post-ready, it executes cleanly.
        ws.deliverText(signedCommandFrame(commandId(65), "sms.send", "sms", "msg-65").toString());
        h.work.drain();
        assertEquals(65, h.executedMessages.size());
        assertEquals("msg-65", h.executedMessages.get(64));
    }

    @Test
    public void disconnectClearsPreReadyBufferAndHttpPullPendingDispatchesImmediatelyWhileSocketNotReady() throws Exception {
        Harness h = new Harness();
        h.httpGrants = Collections.singletonList("sms");
        String staleBufferedId = commandId(101);
        String httpPulledId = commandId(102);
        h.httpCommands = Collections.singletonList(
                signedCommandFrame(httpPulledId, "sms.send", "sms", "pulled-over-http"));

        h.runtime.connect();
        h.work.drain();

        FakeWebSocket ws1 = h.latestSocket();
        ws1.open();
        h.work.drain();

        // Buffer a command pre-ready on ws1, then drop ws1 before ready arrives.
        ws1.deliverText(signedCommandFrame(staleBufferedId, "sms.send", "sms", "buffered-on-dropped-ws1").toString());
        h.work.drain();
        assertEquals(1, h.runtime.preReadyCommandCount());
        assertEquals(0, h.executedMessages.size());

        // Disconnect ws1 -> lost() clears preReadySocketCommands AND runs pullPending() over HTTP while socket == null && !socketReady!
        ws1.closeFromPeer(1001, "Going away");
        h.work.drain();

        assertEquals("Disconnect must clear buffered pre-ready socket commands", 0, h.runtime.preReadyCommandCount());
        assertTrue("HTTP pullPending must apply /capabilities grants", h.runtime.hasGrant("sms"));
        assertEquals("HTTP pullPending must dispatch immediately despite !socketReady, and dropped ws1 buffer must not run",
                Collections.singletonList("pulled-over-http"), h.executedMessages);
        assertTrue("HTTP /results must not reject payload with 400", h.httpRejectedResults.isEmpty());
        assertEquals("HTTP result POST must deliver result for pulled command",
                1, h.httpPostedResults.size());
        assertFalse("HTTP /results payload must NOT contain kind", h.httpPostedResults.get(0).has("kind"));
        assertEquals(httpPulledId, h.httpPostedResults.get(0).get("commandId").getAsString());
        assertEquals("succeeded", h.httpPostedResults.get(0).get("status").getAsString());

        JsonObject compacted = JsonParser.parseString(
                h.journalPrefs.getString("device:" + DEVICE_ID + ":command:" + httpPulledId, "{}")).getAsJsonObject();
        assertTrue("200 HTTP result delivery must mark journal record ack:true",
                compacted.has("ack") && compacted.get("ack").getAsBoolean());
        assertFalse("Compacted ack record must strip frame", compacted.has("frame"));

        // Reconnect ws2: ensure staleBufferedId never leaked across reconnects even after ws2 becomes ready.
        h.httpCommands = Collections.emptyList();
        h.work.runNextScheduled();
        h.work.drain();
        FakeWebSocket ws2 = h.latestSocket();
        assertTrue(ws2 != ws1);
        ws2.open();
        h.work.drain();
        ws2.deliverText(readyFrame("sms").toString());
        h.work.drain();
        assertEquals(Collections.singletonList("pulled-over-http"), h.executedMessages);
        assertTrue("HTTP-acknowledged result must not replay over reconnected WebSocket",
                ws2.sentFramesOfKind("result").isEmpty());
    }

    @Test
    public void socketlessHostPostsHttpResultsAndEventsWithoutKindCompactsJournalAndSkipsReconnectReplay() throws Exception {
        Harness h = new Harness();
        h.httpGrants = Arrays.asList("sms", "signals");
        String okCmdId = commandId(301);
        String failCmdId = commandId(302);
        h.httpCommands = Arrays.asList(
                signedCommandFrame(okCmdId, "sms.send", "sms", "socketless-ok"),
                signedCommandFrame(failCmdId, "sms.send", "sms", "FAIL:SIM_NOT_AVAILABLE"));

        h.runtime.connect();
        h.work.drain();

        // Host refuses WebSocket upgrade with 404 -> enters socketless HTTP mode and pulls /capabilities + /commands.
        FakeWebSocket ws1 = h.latestSocket();
        assertNotNull(ws1);
        ws1.failWithHttpStatus(404);
        h.work.drain();

        assertEquals(Collections.singletonList("socketless-ok"), h.executedMessages);
        assertTrue("Strict /results validator must accept all HTTP result bodies without 400",
                h.httpRejectedResults.isEmpty());
        assertEquals(2, h.httpPostedResults.size());

        JsonObject okBody = h.httpPostedResults.get(0);
        assertEquals(new HashSet<>(Arrays.asList("commandId", "status", "result")), okBody.keySet());
        assertFalse(okBody.has("kind"));
        assertEquals(okCmdId, okBody.get("commandId").getAsString());
        assertEquals("succeeded", okBody.get("status").getAsString());
        assertTrue(okBody.getAsJsonObject("result").get("dispatched").getAsBoolean());

        JsonObject failBody = h.httpPostedResults.get(1);
        assertEquals(new HashSet<>(Arrays.asList("commandId", "status", "error")), failBody.keySet());
        assertFalse(failBody.has("kind"));
        assertEquals(failCmdId, failBody.get("commandId").getAsString());
        assertEquals("failed", failBody.get("status").getAsString());
        assertEquals("SIM_NOT_AVAILABLE", failBody.get("error").getAsString());

        for (String id : Arrays.asList(okCmdId, failCmdId)) {
            JsonObject record = JsonParser.parseString(
                    h.journalPrefs.getString("device:" + DEVICE_ID + ":command:" + id, "{}")).getAsJsonObject();
            assertTrue(record.get("ack").getAsBoolean());
            assertFalse(record.has("frame"));
        }

        // Emit a device event while socketless -> posts {id, type, data} without kind or order to POST /events.
        JsonObject sigData = new JsonObject();
        sigData.addProperty("collectedAt", 1700000000000L);
        sigData.addProperty("reason", "manual");
        h.runtime.event("signals.status", sigData);
        h.work.drain();

        assertTrue("Strict /events validator must accept HTTP event body without 400",
                h.httpRejectedEvents.isEmpty());
        assertEquals(1, h.httpPostedEvents.size());
        JsonObject evBody = h.httpPostedEvents.get(0);
        assertEquals(new HashSet<>(Arrays.asList("id", "type", "data")), evBody.keySet());
        assertFalse(evBody.has("kind"));
        assertFalse(evBody.has("order"));
        assertEquals("signals.status", evBody.get("type").getAsString());
        assertFalse("Acked HTTP event must be removed from journal",
                h.journalPrefs.contains("device:" + DEVICE_ID + ":event:" + evBody.get("id").getAsString()));

        // Restart gateway connection onto a host that now supports WebSocket (preserving the same device journal).
        h.httpCommands = Collections.emptyList();
        h.runtime.stop();
        h.work.drain();
        h.runtime.connect();
        h.work.drain();

        FakeWebSocket ws2 = h.latestSocket();
        assertTrue(ws2 != ws1);
        ws2.open();
        h.work.drain();
        ws2.deliverText(readyFrame("sms", "signals").toString());
        h.work.drain();

        assertTrue("Already HTTP-acked command results must NOT replay on WebSocket reconnect",
                ws2.sentFramesOfKind("result").isEmpty());
        assertTrue("Already HTTP-acked events must NOT replay on WebSocket reconnect",
                ws2.sentFramesOfKind("event").isEmpty());
        assertEquals(2, h.httpPostedResults.size());
    }

    @Test
    public void socketClosedMidExecutionFallsBackToHttpResultsWithoutKindAndDoesNotReplayOnReconnect() throws Exception {
        Harness h = new Harness();
        h.httpGrants = Collections.singletonList("sms");
        h.runtime.connect();
        h.work.drain();

        FakeWebSocket ws1 = h.latestSocket();
        ws1.open();
        h.work.drain();
        ws1.deliverText(readyFrame("sms").toString());
        h.work.drain();

        // Dispatch an async command over WebSocket, then drop WebSocket mid-execution.
        h.holdNextAsync = true;
        String asyncId = commandId(401);
        ws1.deliverText(signedCommandFrame(asyncId, "sms.send", "sms", "mid-execution-ws-drop").toString());
        h.work.drain();

        assertNotNull("Async command callback must be in flight", h.pendingAsyncCallback);
        assertEquals(Collections.singletonList("mid-execution-ws-drop"), h.executedMessages);
        assertEquals(0, h.httpPostedResults.size());

        // Drop ws1 while command is still in flight -> lost() pulls HTTP queue and schedules reconnect without marking indeterminate.
        ws1.closeFromPeer(1006, "Abnormal closure");
        h.work.drain();
        assertEquals(0, h.httpPostedResults.size());

        // Async command finishes while socket is closed -> falls back to HTTP POST /devices/{id}/results.
        JsonObject asyncOut = new JsonObject();
        asyncOut.addProperty("dispatched", true);
        h.pendingAsyncCallback.succeeded(asyncOut);
        h.work.drain();

        assertTrue("Strict /results validator must not reject fallback POST", h.httpRejectedResults.isEmpty());
        assertEquals(1, h.httpPostedResults.size());
        JsonObject posted = h.httpPostedResults.get(0);
        assertEquals(new HashSet<>(Arrays.asList("commandId", "status", "result")), posted.keySet());
        assertFalse("Fallback HTTP result must strip kind", posted.has("kind"));
        assertEquals(asyncId, posted.get("commandId").getAsString());
        assertEquals("succeeded", posted.get("status").getAsString());

        JsonObject compacted = JsonParser.parseString(
                h.journalPrefs.getString("device:" + DEVICE_ID + ":command:" + asyncId, "{}")).getAsJsonObject();
        assertTrue(compacted.get("ack").getAsBoolean());
        assertFalse(compacted.has("frame"));

        // Reconnect ws2 -> verify WebSocket frame format still uses kind:"result" for live WS commands,
        // and asyncId is NOT replayed on reconnect.
        h.work.runNextScheduled();
        h.work.drain();
        FakeWebSocket ws2 = h.latestSocket();
        assertTrue(ws2 != ws1);
        ws2.open();
        h.work.drain();
        ws2.deliverText(readyFrame("sms").toString());
        h.work.drain();

        assertTrue("Compacted HTTP-delivered result must not replay on ws2 ready",
                ws2.sentFramesOfKind("result").isEmpty());
        assertEquals(1, h.httpPostedResults.size());

        String liveWsId = commandId(402);
        ws2.deliverText(signedCommandFrame(liveWsId, "sms.send", "sms", "live-ws-command").toString());
        h.work.drain();
        JsonObject wsResult = ws2.resultForCommand(liveWsId);
        assertNotNull("Live WebSocket command must still emit kind:result over WS", wsResult);
        assertEquals("result", wsResult.get("kind").getAsString());
        assertEquals("succeeded", wsResult.get("status").getAsString());
    }

    @Test
    public void clearsPreReadyBufferAcrossRefusedGrantTimeoutZombieWakeIdentityChangeAndStop() throws Exception {
        Harness h = new Harness();
        h.httpGrants = Collections.singletonList("sms");
        h.runtime.connect();
        h.work.drain();

        // 1. 75s controlTimedOut clears pre-ready commands and expires grants, then re-buffers until next ready.
        FakeWebSocket ws1 = h.latestSocket();
        ws1.open();
        h.work.drain();
        ws1.deliverText(readyFrame("sms").toString());
        h.work.drain();
        assertTrue(h.runtime.hasGrant("sms"));

        long expiredNow = System.currentTimeMillis() + ControlChannel.SOCKET_GRANT_TIMEOUT_MS + 1_000L;
        h.runtime.heartbeatTick(expiredNow);
        assertFalse("75s timeout must clear local grants until next ready", h.runtime.hasGrant("sms"));

        // Command arriving right after 75s grant timeout is buffered (not failed!) until heartbeat's ready arrives.
        String postTimeoutId = commandId(201);
        ws1.deliverText(signedCommandFrame(postTimeoutId, "sms.send", "sms", "after-75s-timeout").toString());
        h.work.drain();
        assertEquals(1, h.runtime.preReadyCommandCount());
        assertEquals(0, h.executedMessages.size());

        // Another timeout tick before ready clears stale pre-ready buffer.
        h.runtime.heartbeatTick(expiredNow + ControlChannel.SOCKET_GRANT_TIMEOUT_MS + 1_000L);
        assertEquals(0, h.runtime.preReadyCommandCount());

        // 2. Zombie socket recovery on wake() clears pre-ready buffer.
        ws1.deliverText(signedCommandFrame(commandId(202), "sms.send", "sms", "zombie-buffered").toString());
        h.work.drain();
        assertEquals(1, h.runtime.preReadyCommandCount());
        ws1.acceptSends = false; // forces recoverZombieSocket(ws1) inside wake()
        h.runtime.wake();
        h.work.drain();
        assertEquals(0, h.runtime.preReadyCommandCount());

        // 3. Identity change clears pre-ready buffer.
        FakeWebSocket ws2 = h.latestSocket();
        ws2.open();
        h.work.drain();
        ws2.deliverText(signedCommandFrame(commandId(203), "sms.send", "sms", "old-identity").toString());
        h.work.drain();
        assertEquals(1, h.runtime.preReadyCommandCount());

        String secondKey = "sk_test_second_identity_credential";
        h.appPrefs.edit().putString(AppConstants.SHARED_PREFS_API_KEY_KEY, secondKey).commit();
        h.runtime.connect();
        h.work.drain();
        assertEquals(0, h.runtime.preReadyCommandCount());

        // 4. Socket upgrade HTTP 404 (refused -> socketless) clears pre-ready buffer.
        FakeWebSocket ws3 = h.latestSocket();
        ws3.failWithHttpStatus(404);
        h.work.drain();
        assertEquals(0, h.runtime.preReadyCommandCount());

        // 5. stop() clears pre-ready buffer.
        String thirdKey = "sk_test_third_identity_credential";
        h.appPrefs.edit().putString(AppConstants.SHARED_PREFS_API_KEY_KEY, thirdKey).commit();
        h.runtime.connect();
        h.work.drain();
        FakeWebSocket ws4 = h.latestSocket();
        ws4.open();
        h.work.drain();
        ws4.deliverText(signedCommandFrameForKey(
                DEVICE_ID, thirdKey, commandId(204), "sms.send", "sms", "before-stop").toString());
        h.work.drain();
        assertEquals(1, h.runtime.preReadyCommandCount());

        h.runtime.stop();
        h.work.drain();
        assertEquals(0, h.runtime.preReadyCommandCount());
        assertEquals(0, h.executedMessages.size());
    }

    @Test
    public void repeatedOpenCloseBeforeReadyEscalatesExponentialBackoffUntilReadyResetsFailures() throws Exception {
        Harness h = new Harness();
        h.runtime.connect();
        h.work.drain();

        long[] expectedDelaysSec = {1L, 2L, 4L, 8L, 16L, 30L, 30L};
        for (int i = 0; i < expectedDelaysSec.length; i++) {
            FakeWebSocket ws = h.latestSocket();
            ws.open();
            h.work.drain();
            // Proxy or host upgrades (101) then closes immediately with 1008 before sending ready.
            ws.closeFromPeer(1008, "Unauthorized");
            h.work.drain();

            Long scheduledMs = h.work.peekNextScheduledDelayMillis();
            assertNotNull("Expected reconnect scheduled on attempt " + i, scheduledMs);
            assertEquals("Expected exponential delay on pre-ready close #" + i,
                    expectedDelaysSec[i] * 1000L, scheduledMs.longValue());
            h.work.runNextScheduled();
            h.work.drain();
        }

        // Now complete handshake with ready -> failures resets to 0 so a later disconnect starts at 1s again.
        FakeWebSocket readyWs = h.latestSocket();
        readyWs.open();
        h.work.drain();
        readyWs.deliverText(readyFrame("sms").toString());
        h.work.drain();

        readyWs.closeFromPeer(1001, "Going away");
        h.work.drain();
        Long afterReadyMs = h.work.peekNextScheduledDelayMillis();
        assertNotNull(afterReadyMs);
        assertEquals(1000L, afterReadyMs.longValue());

        h.runtime.stop();
        h.work.drain();
    }

    private static final class Harness {
        private static final Set<String> ALLOWED_RESULT_KEYS =
                new HashSet<>(Arrays.asList("commandId", "status", "result", "error"));
        private static final Set<String> ALLOWED_RESULT_STATUSES =
                new HashSet<>(Arrays.asList("succeeded", "failed", "indeterminate"));
        private static final Set<String> ALLOWED_EVENT_KEYS =
                new HashSet<>(Arrays.asList("id", "type", "data"));

        final InMemorySharedPreferences appPrefs = new InMemorySharedPreferences();
        final InMemorySharedPreferences journalPrefs = new InMemorySharedPreferences();
        final ManualScheduledExecutor work = new ManualScheduledExecutor();
        final List<FakeWebSocket> sockets = new ArrayList<>();
        final List<String> executedMessages = new ArrayList<>();
        final List<JsonObject> httpPostedResults = new ArrayList<>();
        final List<String> httpRejectedResults = new ArrayList<>();
        final List<JsonObject> httpPostedEvents = new ArrayList<>();
        final List<String> httpRejectedEvents = new ArrayList<>();
        List<String> httpGrants = Collections.emptyList();
        List<JsonObject> httpCommands = Collections.emptyList();
        boolean holdNextAsync = false;
        CapabilityProvider.ResultCallback pendingAsyncCallback = null;
        final GatewayRuntime runtime;

        Harness() {
            appPrefs.edit()
                    .putString(AppConstants.SHARED_PREFS_API_BASE_URL_KEY, BASE_URL)
                    .putString(AppConstants.SHARED_PREFS_DEVICE_ID_KEY, DEVICE_ID)
                    .putString(AppConstants.SHARED_PREFS_API_KEY_KEY, API_KEY)
                    .putBoolean(AppConstants.SHARED_PREFS_GATEWAY_ENABLED_KEY, true)
                    .commit();

            ContextWrapper context = new ContextWrapper(null) {
                @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                    if ("simp_journal".equals(name)) return journalPrefs;
                    return appPrefs;
                }
                @Override public ApplicationInfo getApplicationInfo() {
                    ApplicationInfo info = new ApplicationInfo();
                    info.flags = ApplicationInfo.FLAG_DEBUGGABLE;
                    return info;
                }
                @Override public Object getSystemService(String name) {
                    return null;
                }
            };

            OkHttpClient http = new OkHttpClient.Builder()
                    .addInterceptor(chain -> {
                        Request req = chain.request();
                        String path = req.url().encodedPath();
                        if ("GET".equals(req.method()) && path.endsWith("/capabilities")) {
                            JsonObject data = new JsonObject();
                            JsonArray arr = new JsonArray();
                            for (String g : httpGrants) arr.add(g);
                            data.add("grants", arr);
                            JsonObject root = new JsonObject();
                            root.add("data", data);
                            return jsonResponse(req, 200, root.toString());
                        }
                        if ("GET".equals(req.method()) && path.endsWith("/commands")) {
                            JsonArray arr = new JsonArray();
                            for (JsonObject cmd : httpCommands) arr.add(cmd);
                            JsonObject root = new JsonObject();
                            root.add("data", arr);
                            return jsonResponse(req, 200, root.toString());
                        }
                        if ("POST".equals(req.method()) && path.endsWith("/results")) {
                            okio.Buffer buf = new okio.Buffer();
                            if (req.body() != null) req.body().writeTo(buf);
                            JsonObject body = JsonParser.parseString(buf.readUtf8()).getAsJsonObject();
                            for (String key : body.keySet()) {
                                if (!ALLOWED_RESULT_KEYS.contains(key)) {
                                    String err = "Unknown result parameter: " + key;
                                    httpRejectedResults.add(err);
                                    JsonObject errBody = new JsonObject();
                                    errBody.addProperty("error", err);
                                    return jsonResponse(req, 400, errBody.toString());
                                }
                            }
                            String cmdId = JournalRecords.stringField(body, "commandId");
                            String status = JournalRecords.stringField(body, "status");
                            if (!CommandVerifier.isUuid(cmdId) || status == null || !ALLOWED_RESULT_STATUSES.contains(status)) {
                                httpRejectedResults.add("Invalid command result");
                                return jsonResponse(req, 400, "{\"error\":\"Invalid command result\"}");
                            }
                            httpPostedResults.add(body);
                            JsonObject completed = new JsonObject();
                            completed.addProperty("id", cmdId);
                            completed.addProperty("status", status);
                            JsonObject root = new JsonObject();
                            root.add("data", completed);
                            return jsonResponse(req, 200, root.toString());
                        }
                        if ("POST".equals(req.method()) && path.endsWith("/events")) {
                            okio.Buffer buf = new okio.Buffer();
                            if (req.body() != null) req.body().writeTo(buf);
                            JsonObject body = JsonParser.parseString(buf.readUtf8()).getAsJsonObject();
                            for (String key : body.keySet()) {
                                if (!ALLOWED_EVENT_KEYS.contains(key)) {
                                    String err = "Unknown event parameter: " + key;
                                    httpRejectedEvents.add(err);
                                    JsonObject errBody = new JsonObject();
                                    errBody.addProperty("error", err);
                                    return jsonResponse(req, 400, errBody.toString());
                                }
                            }
                            String evId = JournalRecords.stringField(body, "id");
                            String evType = JournalRecords.stringField(body, "type");
                            if (!CommandVerifier.isUuid(evId)
                                    || EventJournal.eventScope(evType) == null
                                    || !body.has("data")
                                    || !body.get("data").isJsonObject()) {
                                httpRejectedEvents.add("Invalid event");
                                return jsonResponse(req, 400, "{\"error\":\"Invalid event\"}");
                            }
                            httpPostedEvents.add(body);
                            JsonObject stored = new JsonObject();
                            stored.addProperty("id", evId);
                            stored.addProperty("sequence", httpPostedEvents.size());
                            stored.addProperty("type", evType);
                            stored.add("data", body.get("data").deepCopy());
                            stored.addProperty("createdAt", System.currentTimeMillis());
                            JsonObject root = new JsonObject();
                            root.add("data", stored);
                            return jsonResponse(req, 200, root.toString());
                        }
                        return jsonResponse(req, 404, "{\"error\":\"not_found\"}");
                    })
                    .build();

            WebSocket.Factory wsFactory = (request, listener) -> {
                FakeWebSocket ws = new FakeWebSocket(request, listener);
                sockets.add(ws);
                return ws;
            };

            CapabilityProvider smsProvider = new CapabilityProvider() {
                @Override public String name() { return "sms"; }
                @Override public void start(android.content.Context ctx, GatewayRuntime host) {}
                @Override public void executeAsync(String type, JsonObject params, ResultCallback callback) {
                    String msg = params.get("message").getAsString();
                    if (msg.startsWith("FAIL:")) {
                        callback.failed(msg.substring("FAIL:".length()));
                        return;
                    }
                    executedMessages.add(msg);
                    if (holdNextAsync) {
                        holdNextAsync = false;
                        pendingAsyncCallback = callback;
                        return;
                    }
                    JsonObject out = new JsonObject();
                    out.addProperty("dispatched", true);
                    callback.succeeded(out);
                }
                @Override public JsonObject execute(String type, JsonObject params) {
                    throw new UnsupportedOperationException("Handled by executeAsync");
                }
                @Override public JsonObject health() {
                    JsonObject h = new JsonObject();
                    h.addProperty("status", "ready");
                    return h;
                }
                @Override public void stop() {}
            };

            CapabilityProvider signalsProvider = new CapabilityProvider() {
                @Override public String name() { return "signals"; }
                @Override public void start(android.content.Context ctx, GatewayRuntime host) {}
                @Override public JsonObject execute(String type, JsonObject params) { return new JsonObject(); }
                @Override public JsonObject health() { return new JsonObject(); }
                @Override public void stop() {}
            };

            this.runtime = new GatewayRuntime(
                    context,
                    work,
                    http,
                    wsFactory,
                    Arrays.asList(smsProvider, signalsProvider),
                    false);
        }

        FakeWebSocket latestSocket() {
            return sockets.isEmpty() ? null : sockets.get(sockets.size() - 1);
        }

        private static Response jsonResponse(Request req, int code, String body) {
            return new Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("OK")
                    .body(ResponseBody.create(body, MediaType.get("application/json")))
                    .build();
        }
    }

    private static final class FakeWebSocket implements WebSocket {
        private final Request request;
        private final WebSocketListener listener;
        private final List<JsonObject> sentFrames = new ArrayList<>();
        boolean acceptSends = true;

        FakeWebSocket(Request request, WebSocketListener listener) {
            this.request = request;
            this.listener = listener;
        }

        void open() {
            Response resp = new Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(101)
                    .message("Switching Protocols")
                    .build();
            listener.onOpen(this, resp);
        }

        void deliverText(String json) {
            listener.onMessage(this, json);
        }

        void closeFromPeer(int code, String reason) {
            listener.onClosed(this, code, reason);
        }

        void failWithHttpStatus(int code) {
            Response resp = new Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("Error")
                    .body(ResponseBody.create("", MediaType.get("text/plain")))
                    .build();
            listener.onFailure(this, new RuntimeException("HTTP " + code), resp);
        }

        List<JsonObject> sentFramesOfKind(String kind) {
            List<JsonObject> out = new ArrayList<>();
            for (JsonObject f : sentFrames) {
                if (f.has("kind") && kind.equals(f.get("kind").getAsString())) out.add(f);
            }
            return out;
        }

        JsonObject lastSentOfKind(String kind) {
            List<JsonObject> matching = sentFramesOfKind(kind);
            return matching.isEmpty() ? null : matching.get(matching.size() - 1);
        }

        JsonObject resultForCommand(String commandId) {
            for (JsonObject f : sentFramesOfKind("result")) {
                if (commandId.equals(f.get("commandId").getAsString())) return f;
            }
            return null;
        }

        int resultsCountForCommand(String commandId) {
            int count = 0;
            for (JsonObject f : sentFramesOfKind("result")) {
                if (commandId.equals(f.get("commandId").getAsString())) count++;
            }
            return count;
        }

        @Override public Request request() { return request; }
        @Override public long queueSize() { return 0L; }
        @Override public boolean send(String text) {
            if (!acceptSends) return false;
            sentFrames.add(JsonParser.parseString(text).getAsJsonObject());
            return true;
        }
        @Override public boolean send(ByteString bytes) { return acceptSends; }
        @Override public boolean close(int code, String reason) { return true; }
        @Override public void cancel() {}
    }

    private static final class ManualScheduledExecutor extends AbstractExecutorService implements ScheduledExecutorService {
        private final ArrayDeque<Runnable> immediate = new ArrayDeque<>();
        private final ArrayDeque<ScheduledTask<?>> scheduled = new ArrayDeque<>();
        private boolean shutdown = false;

        void drain() {
            Runnable next;
            while ((next = immediate.pollFirst()) != null) {
                next.run();
            }
        }

        void runNextScheduled() {
            ScheduledTask<?> task = scheduled.pollFirst();
            if (task != null && !task.cancelled) {
                task.done = true;
                immediate.addLast(task.runnable);
            }
        }

        Long peekNextScheduledDelayMillis() {
            ScheduledTask<?> task = scheduled.peekFirst();
            return task == null ? null : task.delayMillis;
        }

        @Override public void execute(Runnable command) {
            immediate.addLast(command);
        }

        @Override public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            ScheduledTask<Void> task = new ScheduledTask<>(command, unit.toMillis(delay));
            scheduled.addLast(task);
            return task;
        }

        @Override public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
            return new ScheduledTask<Void>(command, 0L);
        }

        @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay, TimeUnit unit) {
            return new ScheduledTask<Void>(command, 0L);
        }

        @Override public void shutdown() { shutdown = true; }
        @Override public List<Runnable> shutdownNow() { shutdown = true; return Collections.emptyList(); }
        @Override public boolean isShutdown() { return shutdown; }
        @Override public boolean isTerminated() { return shutdown && immediate.isEmpty(); }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return isTerminated(); }

        private static final class ScheduledTask<V> implements ScheduledFuture<V> {
            final Runnable runnable;
            final long delayMillis;
            boolean cancelled = false;
            boolean done = false;

            ScheduledTask(Runnable runnable, long delayMillis) {
                this.runnable = runnable;
                this.delayMillis = delayMillis;
            }

            @Override public long getDelay(TimeUnit unit) { return unit.convert(delayMillis, TimeUnit.MILLISECONDS); }
            @Override public int compareTo(Delayed o) { return 0; }
            @Override public boolean cancel(boolean mayInterruptIfRunning) {
                if (done) return false;
                cancelled = true;
                return true;
            }
            @Override public boolean isCancelled() { return cancelled; }
            @Override public boolean isDone() { return done || cancelled; }
            @Override public V get() { return null; }
            @Override public V get(long timeout, TimeUnit unit) { return null; }
        }
    }

    private static final class InMemorySharedPreferences implements SharedPreferences {
        private final Map<String, Object> data = new LinkedHashMap<>();
        private final AtomicInteger commits = new AtomicInteger();

        @Override public Map<String, ?> getAll() { return new LinkedHashMap<>(data); }
        @Override public String getString(String key, String defValue) {
            Object v = data.get(key);
            return v instanceof String ? (String) v : defValue;
        }
        @SuppressWarnings("unchecked")
        @Override public Set<String> getStringSet(String key, Set<String> defValues) {
            Object v = data.get(key);
            return v instanceof Set ? (Set<String>) v : defValues;
        }
        @Override public int getInt(String key, int defValue) {
            Object v = data.get(key);
            return v instanceof Integer ? (Integer) v : defValue;
        }
        @Override public long getLong(String key, long defValue) {
            Object v = data.get(key);
            return v instanceof Long ? (Long) v : defValue;
        }
        @Override public float getFloat(String key, float defValue) {
            Object v = data.get(key);
            return v instanceof Float ? (Float) v : defValue;
        }
        @Override public boolean getBoolean(String key, boolean defValue) {
            Object v = data.get(key);
            return v instanceof Boolean ? (Boolean) v : defValue;
        }
        @Override public boolean contains(String key) { return data.containsKey(key); }
        @Override public Editor edit() { return new InMemoryEditor(); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {}

        private final class InMemoryEditor implements Editor {
            private final Map<String, Object> mutations = new HashMap<>();
            private final List<String> removals = new ArrayList<>();
            private boolean clear = false;

            @Override public Editor putString(String key, String value) {
                if (value == null) removals.add(key); else mutations.put(key, value);
                return this;
            }
            @Override public Editor putStringSet(String key, Set<String> values) {
                if (values == null) removals.add(key); else mutations.put(key, values);
                return this;
            }
            @Override public Editor putInt(String key, int value) { mutations.put(key, value); return this; }
            @Override public Editor putLong(String key, long value) { mutations.put(key, value); return this; }
            @Override public Editor putFloat(String key, float value) { mutations.put(key, value); return this; }
            @Override public Editor putBoolean(String key, boolean value) { mutations.put(key, value); return this; }
            @Override public Editor remove(String key) { removals.add(key); mutations.remove(key); return this; }
            @Override public Editor clear() { clear = true; return this; }
            @Override public boolean commit() {
                if (clear) data.clear();
                for (String key : removals) data.remove(key);
                data.putAll(mutations);
                commits.incrementAndGet();
                return true;
            }
            @Override public void apply() { commit(); }
        }
    }
}
