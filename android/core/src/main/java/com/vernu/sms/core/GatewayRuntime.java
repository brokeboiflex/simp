package com.vernu.sms.core;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.widget.LinearLayout;
import android.util.Log;
import com.google.gson.*;
import com.vernu.sms.ApiManager;
import com.vernu.sms.AppConstants;
import com.vernu.sms.helpers.SharedPreferenceHelper;
import java.util.*;
import java.util.concurrent.*;
import okhttp3.*;

/** One dispatcher for signed REST/WS commands and legacy FCM SMS payloads. */
public final class GatewayRuntime {
    private static GatewayRuntime instance;
    public static synchronized GatewayRuntime get(Context context) {
        if (instance == null) instance = new GatewayRuntime(context.getApplicationContext());
        return instance;
    }
    private final Context context;
    private final ScheduledExecutorService work = Executors.newSingleThreadScheduledExecutor();
    private final Map<String, CapabilityProvider> providers = new LinkedHashMap<>();
    private final OkHttpClient http = new OkHttpClient.Builder().pingInterval(25, TimeUnit.SECONDS).build();
    private final SharedPreferences journal;
    private volatile WebSocket socket;
    private long lastControlOk;
    /** HTTP pulls feed the online state; a socketless host is pulled on a timer (spec/core/transport.md, "Hosts without a socket"). */
    private volatile long lastPullOk, lastPullFailed;
    private boolean socketless;
    private long socketRetryAt, nextPullAt;
    private ScheduledFuture<?> retry;
    private boolean stopped = true, connecting = false;
    private int failures;
    private String identity = "";
    private Set<String> grants = new HashSet<>();
    private final Set<String> started = new HashSet<>();
    private final Map<String, Runnable> eventCallbacks = new HashMap<>();
    private GatewayRuntime(Context context) {
        this.context = context;
        journal = context.getSharedPreferences("simp_journal", Context.MODE_PRIVATE);
        for (String feature : BuildConfig.PROVIDERS.split(",")) {
            try {
                String cls = feature.equals("sms") ? "com.vernu.sms.providers.sms.SmsProvider" : "com.vernu.sms.providers.voice.VoiceProvider";
                CapabilityProvider provider = (CapabilityProvider) Class.forName(cls).getDeclaredConstructor().newInstance();
                providers.put(provider.name(), provider);
            } catch (Exception e) { throw new IllegalStateException("Missing compiled provider " + feature, e); }
        }
        work.scheduleAtFixedRate(() -> {
            if (stopped) return;
            if (System.currentTimeMillis() - lastControlOk > 75000 && !grants.isEmpty()) {
                grants.clear(); for (CapabilityProvider p : providers.values()) p.grantsChanged(false);
            }
            if (socket == null) {
                if (socketless && System.currentTimeMillis() >= Math.min(nextPullAt, socketRetryAt)) connectNow();
                return;
            }
            try { send(hello("heartbeat")); replay(); } catch (Exception e) { Log.w("SIMP", "Heartbeat failed"); }
        }, 25, 25, TimeUnit.SECONDS);
    }
    public Context context() { return context; }
    public OkHttpClient http() { return http; }
    public boolean hasControlConnection() { return socket != null; }
    /** Whether the phone shows itself online: an open socket or a recent successful HTTP pull. */
    public boolean isOnline() { return ControlChannel.online(socket != null, lastPullOk, lastPullFailed, System.currentTimeMillis()); }
    public String deviceId() { return pref(AppConstants.SHARED_PREFS_DEVICE_ID_KEY); }
    public String apiKey() { return pref(AppConstants.SHARED_PREFS_API_KEY_KEY); }
    private String pref(String key) { return SharedPreferenceHelper.getSharedPreferenceString(context, key, ""); }
    private boolean enabled() { return SharedPreferenceHelper.getSharedPreferenceBoolean(context, AppConstants.SHARED_PREFS_GATEWAY_ENABLED_KEY, false); }
    public String endpoint(String path) {
        String base = ApiManager.resolveBaseUrl(context);
        if (!base.endsWith("/")) base += "/";
        if (!base.startsWith("https://") && (context.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0) throw new SecurityException("HTTPS is required");
        return base + path;
    }
    public void connect() { work.execute(() -> { stopped = false; connectNow(); }); }
    private void startProviders() {
        for (CapabilityProvider p : providers.values()) if (started.add(p.name())) p.start(context, this);
    }
    private void connectNow() {
        if (stopped || !enabled() || deviceId().isEmpty() || apiKey().isEmpty()) return;
        String nextIdentity = ApiManager.resolveBaseUrl(context) + "|" + deviceId() + "|" + apiKey();
        if (!identity.equals(nextIdentity)) {
            if (socket != null) socket.cancel(); socket = null; connecting = false;
            grants.clear(); identity = nextIdentity; resetChannel();
            for (CapabilityProvider p : providers.values()) p.grantsChanged(false);
        }
        if (socket != null || connecting) return;
        startProviders();
        if (socketless && System.currentTimeMillis() < socketRetryAt) { pullPending(); return; }
        connecting = true;
        try {
            Request request = new Request.Builder().url(endpoint("devices/" + deviceId() + "/socket")).header("x-api-key", apiKey()).build();
            http.newWebSocket(request, new WebSocketListener() {
                @Override public void onOpen(WebSocket ws, Response response) { work.execute(() -> {
                    if (stopped || !nextIdentity.equals(identity)) { ws.close(1000, "Stopped"); return; }
                    socket = ws; connecting = false; failures = 0; socketless = false;
                    send(hello("hello"));
                }); }
                @Override public void onMessage(WebSocket ws, String text) { work.execute(() -> {
                    if (socket != ws) return;
                    try { receive(JsonParser.parseString(text).getAsJsonObject()); }
                    catch (Exception e) { Log.w("SIMP", "Rejected command or invalid frame: " + e.getClass().getSimpleName()); }
                }); }
                @Override public void onClosed(WebSocket ws, int code, String reason) { lost(ws); }
                @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }
                @Override public void onFailure(WebSocket ws, Throwable t, Response response) {
                    if (response != null && ControlChannel.refusesSocket(response.code())) refused(ws, nextIdentity); else lost(ws);
                }
            });
        } catch (Exception e) { connecting = false; scheduleReconnect(); }
    }
    private void lost(WebSocket ws) { work.execute(() -> {
        if (socket != null && socket != ws) return;
        socket = null; connecting = false;
        if (!stopped) pullPending();
        scheduleReconnect();
    }); }
    /** The host answered the upgrade with a client error, so it serves no socket: pull over HTTP and retry the socket rarely. */
    private void refused(WebSocket ws, String attempt) { work.execute(() -> {
        if (socket != null && socket != ws) return;
        socket = null; connecting = false;
        if (stopped || !attempt.equals(identity)) return;
        socketless = true; failures = 0;
        socketRetryAt = System.currentTimeMillis() + ControlChannel.SOCKET_RETRY_MS;
        pullPending();
    }); }
    private void resetChannel() { socketless = false; socketRetryAt = 0; nextPullAt = 0; lastPullOk = 0; lastPullFailed = 0; }
    private void scheduleReconnect() {
        if (stopped || (retry != null && !retry.isDone())) return;
        long delay = Math.min(30, 1L << Math.min(5, failures++));
        retry = work.schedule(() -> { retry = null; connectNow(); }, delay, TimeUnit.SECONDS);
    }
    /** FCM wake and reconnect failures use the same durable HTTP queue. */
    private void pullPending() {
        if (!enabled() || deviceId().isEmpty() || apiKey().isEmpty()) return;
        nextPullAt = System.currentTimeMillis() + ControlChannel.PULL_INTERVAL_MS;
        boolean pulled = false;
        try {
            Request capabilities = new Request.Builder().url(endpoint("devices/" + deviceId() + "/capabilities")).header("x-api-key", apiKey()).build();
            try (Response response = http.newCall(capabilities).execute()) {
                if (!response.isSuccessful() || response.body() == null) { lastPullFailed = System.currentTimeMillis(); return; }
                JsonObject data = JsonParser.parseString(response.body().string()).getAsJsonObject().getAsJsonObject("data");
                lastControlOk = System.currentTimeMillis();
                applyGrants(data.getAsJsonArray("grants"));
            }
            Request request = new Request.Builder().url(endpoint("devices/" + deviceId() + "/commands")).header("x-api-key", apiKey()).build();
            JsonArray commands;
            try (Response response = http.newCall(request).execute()) {
                if (!response.isSuccessful() || response.body() == null) { lastPullFailed = System.currentTimeMillis(); return; }
                commands = JsonParser.parseString(response.body().string()).getAsJsonObject().getAsJsonArray("data");
            }
            pulled = true; lastPullOk = System.currentTimeMillis();
            for (JsonElement delivery : commands) receive(delivery.getAsJsonObject());
            replay();
        } catch (Exception e) {
            if (!pulled) lastPullFailed = System.currentTimeMillis();
            Log.w("SIMP", "HTTP command pull unavailable");
        }
    }
    private JsonObject hello(String kind) {
        JsonObject frame = new JsonObject(); frame.addProperty("kind", kind);
        JsonArray caps = new JsonArray(); JsonObject health = new JsonObject();
        for (CapabilityProvider p : providers.values()) { caps.add(p.name()); health.add(p.name(), p.health()); }
        frame.add("capabilities", caps); frame.add("health", health); return frame;
    }
    public void event(String type, JsonObject data) { event(type, data, null); }
    public void event(String type, JsonObject data, Runnable acknowledged) { work.execute(() -> {
        JsonObject frame = new JsonObject(); frame.addProperty("kind", "event"); frame.addProperty("id", UUID.randomUUID().toString());
        frame.addProperty("type", type); frame.add("data", data.deepCopy());
        long order = journal.getLong("eventOrder", 0) + 1;
        frame.addProperty("order", order);
        String key = prefix() + "event:" + frame.get("id").getAsString();
        if (acknowledged != null) eventCallbacks.put(frame.get("id").getAsString(), acknowledged);
        if (journal.edit().putLong("eventOrder", order).putString(key, frame.toString()).commit()) send(frame);
    }); }
    private String prefix() { return "device:" + deviceId() + ":"; }
    private void send(JsonObject frame) {
        if (socket != null && socket.send(frame.toString())) return;
        if (!"result".equals(frame.get("kind").getAsString())) return;
        try {
            Request request = new Request.Builder().url(endpoint("devices/" + deviceId() + "/results")).header("x-api-key", apiKey())
                .post(RequestBody.create(frame.toString(), MediaType.get("application/json"))).build();
            try (Response response = http.newCall(request).execute()) {
                if (response.isSuccessful()) {
                    JsonObject ack = new JsonObject(); ack.addProperty("kind", "result.ack"); ack.add("commandId", frame.get("commandId")); receive(ack);
                }
            }
        } catch (Exception e) { Log.w("SIMP", "Result retained for retry"); }
    }
    private void replay() {
        long now = System.currentTimeMillis();
        List<Map.Entry<String, ?>> entries = new ArrayList<>(journal.getAll().entrySet());
        entries.sort(java.util.Comparator.comparingLong(entry -> {
            if (!(entry.getValue() instanceof String) || !entry.getKey().contains(":event:")) return 0;
            JsonObject item = JsonParser.parseString((String) entry.getValue()).getAsJsonObject();
            return item.has("order") ? item.get("order").getAsLong() : 0;
        }));
        for (Map.Entry<String, ?> entry : entries) {
            if (!entry.getKey().startsWith(prefix()) || !(entry.getValue() instanceof String)) continue;
            JsonObject record = JsonParser.parseString((String) entry.getValue()).getAsJsonObject();
            if (entry.getKey().contains(":event:")) { send(record); continue; }
            if (record.has("ack") && record.get("expiresAt").getAsLong() < now) { journal.edit().remove(entry.getKey()).commit(); continue; }
            if (!record.has("frame")) {
                JsonObject result = result(record.get("id").getAsString(), "indeterminate", "App restarted during execution; command was not repeated", null);
                record.add("frame", result); journal.edit().putString(entry.getKey(), record.toString()).commit();
            }
            if (!record.has("ack")) send(record.getAsJsonObject("frame"));
        }
    }
    private void receive(JsonObject frame) throws Exception {
        String kind = frame.get("kind").getAsString();
        if (kind.equals("ready")) {
            lastControlOk = System.currentTimeMillis();
            applyGrants(frame.getAsJsonArray("grants")); replay();
        } else if (kind.equals("event.ack")) {
            journal.edit().remove(prefix() + "event:" + frame.get("id").getAsString()).commit();
            Runnable callback = eventCallbacks.remove(frame.get("id").getAsString());
            if (callback != null) callback.run();
        } else if (kind.equals("result.ack")) {
            String key = prefix() + "command:" + frame.get("commandId").getAsString();
            if (journal.contains(key)) { JsonObject rec = JsonParser.parseString(journal.getString(key, "{}")).getAsJsonObject(); rec.addProperty("ack", true); journal.edit().putString(key, rec.toString()).commit(); }
        } else if (kind.equals("command")) {
            dispatch(CommandVerifier.verify(frame, deviceId(), apiKey()));
        }
    }
    private void applyGrants(JsonArray values) {
        grants.clear(); for (JsonElement scope : values) grants.add(scope.getAsString());
        for (CapabilityProvider p : providers.values()) p.grantsChanged(grants.contains(p.name()));
        if (!grants.contains("voice")) {
            SharedPreferences.Editor edit = journal.edit();
            for (String key : journal.getAll().keySet()) if (key.startsWith(prefix() + "event:")) edit.remove(key);
            edit.commit(); eventCallbacks.clear();
        }
    }
    private static JsonObject result(String id, String status, String error, JsonObject output) {
        JsonObject result = new JsonObject(); result.addProperty("kind", "result"); result.addProperty("commandId", id); result.addProperty("status", status);
        if (error != null) result.addProperty("error", error); if (output != null) result.add("result", output); return result;
    }
    private void dispatch(JsonObject command) {
        String id = command.get("id").getAsString(); String key = prefix() + "command:" + id;
        if (journal.contains(key)) { JsonObject old = JsonParser.parseString(journal.getString(key, "{}")).getAsJsonObject(); if (old.has("frame")) send(old.getAsJsonObject("frame")); return; }
        long expiresAt = command.get("expiresAt").getAsLong();
        JsonObject record = new JsonObject(); record.addProperty("id", id); record.addProperty("expiresAt", expiresAt);
        if (!journal.edit().putString(key, record.toString()).commit()) return;
        JsonObject outcome;
        try {
            if (expiresAt <= System.currentTimeMillis()) throw new IllegalStateException("Command expired");
            if (!enabled()) throw new IllegalStateException("Gateway is disabled");
            String scope = command.get("scope").getAsString(); CapabilityProvider provider = providers.get(scope);
            if (provider == null || !grants.contains(scope)) throw new SecurityException("Capability is not available or granted");
            JsonObject output = provider.execute(command.get("type").getAsString(), command.getAsJsonObject("params"));
            outcome = result(id, "succeeded", null, output);
        } catch (Exception e) { outcome = result(id, "failed", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), null); }
        record.add("frame", outcome);
        if (journal.edit().putString(key, record.toString()).commit()) send(outcome);
    }
    public void legacySms(String payload) { work.execute(() -> {
        if (!enabled() || !providers.containsKey("sms")) return;
        try {
            startProviders(); JsonObject params = JsonParser.parseString(payload).getAsJsonObject();
            String id = params.get("smsId").getAsString(); String key = prefix() + "legacy:" + id;
            if (journal.contains(key)) return;
            if (!journal.edit().putBoolean(key, true).commit()) return;
            providers.get("sms").execute("sms.send", params);
        } catch (Exception e) { Log.w("SIMP", "Legacy SMS command failed: " + e.getClass().getSimpleName()); }
    }); }
    public void attachSettings(Activity activity) {
        android.view.ViewGroup root = activity.findViewById(android.R.id.content);
        LinearLayout box = findContainer(root);
        if (box != null) for (CapabilityProvider p : providers.values()) p.attachSettings(activity, box);
    }
    private LinearLayout findContainer(android.view.View view) {
        if (view instanceof android.widget.ScrollView) return (LinearLayout) ((android.widget.ScrollView) view).getChildAt(0);
        if (view instanceof android.view.ViewGroup) for (int i = 0; i < ((android.view.ViewGroup) view).getChildCount(); i++) { LinearLayout found = findContainer(((android.view.ViewGroup) view).getChildAt(i)); if (found != null) return found; }
        return null;
    }
    public void stop() { work.execute(() -> {
        stopped = true; if (retry != null) retry.cancel(false); retry = null;
        if (socket != null) socket.close(1000, "Gateway disabled"); socket = null; connecting = false; resetChannel();
        for (CapabilityProvider p : providers.values()) p.stop(); started.clear(); grants.clear();
    }); }
}
