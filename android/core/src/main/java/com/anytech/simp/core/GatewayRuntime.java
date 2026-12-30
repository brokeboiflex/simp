package com.anytech.simp.core;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.PowerManager;
import android.widget.LinearLayout;
import android.util.Log;
import com.google.gson.*;
import com.anytech.simp.ApiManager;
import com.anytech.simp.AppConstants;
import com.anytech.simp.helpers.SharedPreferenceHelper;
import java.util.*;
import java.util.concurrent.*;
import okhttp3.*;

/** One dispatcher for signed REST/WS commands and legacy FCM SMS payloads. */
public final class GatewayRuntime {
    private static final long WAKE_LOCK_TIMEOUT_MS = 15_000L;
    private static final long WAKE_PROBE_TIMEOUT_MS = 5_000L;
    private static GatewayRuntime instance;
    public static synchronized GatewayRuntime get(Context context) {
        if (instance == null) instance = new GatewayRuntime(context.getApplicationContext());
        return instance;
    }
    private final Context context;
    private final ScheduledExecutorService work;
    private final Map<String, CapabilityProvider> providers = new LinkedHashMap<>();
    private final OkHttpClient http;
    private final WebSocket.Factory webSocketFactory;
    private final SharedPreferences journal;
    private final List<JsonObject> preReadySocketCommands = new ArrayList<>();
    private volatile WebSocket socket;
    private WebSocket pendingSocket;
    private long socketAttempt;
    private boolean socketReady = false;
    private long lastControlOk;
    private long lastSocketFrameAt;
    private ScheduledFuture<?> wakeProbeFuture;
    private Runnable wakeProbeCleanup;
    /** HTTP pulls feed the online state; a socketless host is pulled on a timer (spec/core/transport.md, "Hosts without a socket"). */
    private volatile long lastPullOk, lastPullFailed;
    private boolean socketless;
    private boolean httpEventBackoff = false;
    private long socketRetryAt, nextPullAt;
    private ScheduledFuture<?> retry;
    private boolean stopped = true, connecting = false;
    private boolean networkCallbackRegistered = false;
    private int failures;
    private final ConnectivityManager.NetworkCallback networkCallback = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) {
            work.execute(() -> {
                if (stopped || !enabled()) return;
                failures = 0;
                httpEventBackoff = false;
                nextPullAt = 0L;
                if (retry != null) { retry.cancel(false); retry = null; }
                if (socket == null && !connecting) connectNow();
            });
        }
    };
    private String identity = "";
    private volatile Set<String> grants = Collections.emptySet();
    private final Set<String> started = new HashSet<>();
    private final Set<String> inFlightCommands = new HashSet<>();
    private final Map<String, Runnable> eventCallbacks = new HashMap<>();
    static String providerClassName(String feature) {
        switch (feature) {
            case "sms": return "com.anytech.simp.providers.sms.SmsProvider";
            case "voice": return "com.anytech.simp.providers.voice.VoiceProvider";
            case "notifications": return "com.anytech.simp.providers.notifications.NotificationsProvider";
            case "signals": return "com.anytech.simp.providers.signals.SignalsProvider";
            case "ui": return "com.anytech.simp.providers.ui.UiProvider";
            case "screen": return "com.anytech.simp.providers.screen.ScreenProvider";
            case "data": return "com.anytech.simp.providers.data.DataProvider";
            default: throw new IllegalStateException("Unknown provider " + feature);
        }
    }
    private static OkHttpClient createDefaultHttpClient() {
        return new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .pingInterval(25, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
    }
    private static List<CapabilityProvider> loadCompiledProviders() {
        List<CapabilityProvider> loaded = new ArrayList<>();
        for (String raw : BuildConfig.PROVIDERS.split(",")) {
            String feature = raw.trim();
            if (feature.isEmpty()) continue;
            String cls = providerClassName(feature);
            try {
                loaded.add((CapabilityProvider) Class.forName(cls).getDeclaredConstructor().newInstance());
            } catch (Exception e) { throw new IllegalStateException("Missing compiled provider " + feature, e); }
        }
        return loaded;
    }
    private GatewayRuntime(Context context) {
        this(context, Executors.newSingleThreadScheduledExecutor(), createDefaultHttpClient(), null, loadCompiledProviders(), true);
    }
    GatewayRuntime(
            Context context,
            ScheduledExecutorService work,
            OkHttpClient http,
            WebSocket.Factory webSocketFactory,
            Collection<CapabilityProvider> initialProviders,
            boolean scheduleHeartbeat) {
        this.context = context;
        this.work = work;
        this.http = http;
        this.webSocketFactory = webSocketFactory != null ? webSocketFactory : http;
        this.journal = context.getSharedPreferences("simp_journal", Context.MODE_PRIVATE);
        if (initialProviders != null) {
            for (CapabilityProvider provider : initialProviders) {
                providers.put(provider.name(), provider);
            }
        }
        if (scheduleHeartbeat) {
            this.work.scheduleAtFixedRate(() -> heartbeatTick(System.currentTimeMillis()), 25, 25, TimeUnit.SECONDS);
        }
    }
    void heartbeatTick(long nowMs) {
        try {
            if (stopped) return;
            boolean controlTimedOut = nowMs - lastControlOk > ControlChannel.grantTimeoutMs(socketless);
            if (controlTimedOut) {
                socketReady = false;
                preReadySocketCommands.clear();
                if (!grants.isEmpty()) {
                    grants = Collections.emptySet();
                    notifyProvidersGrantsChanged(false);
                }
            }
            if (socket == null) {
                if (socketless && nowMs >= Math.min(nextPullAt, socketRetryAt)) connectNow();
                return;
            }
            send(hello("heartbeat"));
            if (!controlTimedOut && socketReady) replay();
        } catch (Throwable t) {
            Log.w("SIMP", "Heartbeat failed: " + t.getClass().getSimpleName());
        }
    }
    int preReadyCommandCount() { return preReadySocketCommands.size(); }
    public Context context() { return context; }
    public OkHttpClient http() { return http; }
    public boolean hasControlConnection() { return socket != null; }
    /** Whether the phone shows itself online: an open socket or a recent successful HTTP pull. */
    public boolean isOnline() { return ControlChannel.online(socket != null, lastPullOk, lastPullFailed, System.currentTimeMillis()); }
    public boolean hasGrant(String scope) { return scope != null && grants.contains(scope); }
    public String deviceId() { return pref(AppConstants.SHARED_PREFS_DEVICE_ID_KEY); }
    public String apiKey() { return pref(AppConstants.SHARED_PREFS_API_KEY_KEY); }
    private String pref(String key) { return SharedPreferenceHelper.getSharedPreferenceString(context, key, ""); }
    private boolean enabled() { return SharedPreferenceHelper.getSharedPreferenceBoolean(context, AppConstants.SHARED_PREFS_GATEWAY_ENABLED_KEY, false); }
    public String endpoint(String path) {
        String base = ApiManager.resolveBaseUrl(context);
        if (!base.endsWith("/")) base += "/";
        if (!base.toLowerCase(Locale.ROOT).startsWith("https://")
                && (context.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
            throw new SecurityException("HTTPS is required");
        }
        return base + path;
    }
    public void connect() { work.execute(() -> { stopped = false; registerNetworkCallback(); connectNow(); }); }
    /** Immediately pushes a fresh {@code heartbeat} health snapshot over an active ready control socket. */
    public void refreshHealth() {
        work.execute(() -> {
            if (stopped) return;
            if (socket != null && socketReady) {
                try {
                    send(hello("heartbeat"));
                } catch (Throwable t) {
                    Log.w("SIMP", "Immediate health refresh failed: " + t.getClass().getSimpleName());
                }
            }
        });
    }
    /**
     * Invoked on FCM {@code simpWake:"1"} to immediately probe or revive the control channel
     * under a bounded {@link PowerManager#PARTIAL_WAKE_LOCK} and recover zombie sockets.
     */
    public void wake() {
        final PowerManager.WakeLock wl = acquireWakeLock();
        try {
            work.execute(() -> {
                boolean deferWakeLockRelease = false;
                try {
                    stopped = false;
                    registerNetworkCallback();
                    if (!enabled() || deviceId().isEmpty() || apiKey().isEmpty()) return;
                    failures = 0;
                    httpEventBackoff = false;
                    nextPullAt = 0L;
                    if (retry != null) { retry.cancel(false); retry = null; }
                    final WebSocket ws = socket;
                    if (ws != null) {
                        clearWakeProbe();
                        final long baselineFrameAt = lastSocketFrameAt;
                        final long baselineAttempt = socketAttempt;
                        boolean sent = false;
                        try {
                            sent = ws.send(hello("heartbeat").toString());
                        } catch (Throwable t) {
                            Log.w("SIMP", "Wake heartbeat send failed: " + t.getClass().getSimpleName());
                        }
                        if (!sent) {
                            recoverZombieSocket(ws);
                        } else {
                            deferWakeLockRelease = true;
                            wakeProbeCleanup = () -> releaseWakeLock(wl);
                            wakeProbeFuture = work.schedule(() -> {
                                try {
                                    if (!stopped && socket == ws && socketAttempt == baselineAttempt && lastSocketFrameAt <= baselineFrameAt) {
                                        Log.w("SIMP", "No control frame within 5s of FCM wake; reconnecting zombie socket");
                                        recoverZombieSocket(ws);
                                    }
                                } catch (Throwable t) {
                                    Log.w("SIMP", "Wake zombie recovery failed: " + t.getClass().getSimpleName());
                                } finally {
                                    wakeProbeFuture = null;
                                    wakeProbeCleanup = null;
                                    releaseWakeLock(wl);
                                }
                            }, WAKE_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                        }
                    } else if (!connecting) {
                        boolean willPullInConnectNow = socketless && System.currentTimeMillis() < socketRetryAt;
                        connectNow();
                        if (!willPullInConnectNow) pullPending();
                    } else {
                        startProviders();
                        pullPending();
                    }
                } catch (Throwable t) {
                    Log.w("SIMP", "Gateway wake failed: " + t.getClass().getSimpleName());
                } finally {
                    if (!deferWakeLockRelease) releaseWakeLock(wl);
                }
            });
        } catch (Throwable t) {
            releaseWakeLock(wl);
        }
    }
    private PowerManager.WakeLock acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return null;
            PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "simp:gateway-wake");
            wl.setReferenceCounted(false);
            wl.acquire(WAKE_LOCK_TIMEOUT_MS);
            return wl;
        } catch (Throwable t) {
            Log.w("SIMP", "WakeLock acquire skipped: " + t.getClass().getSimpleName());
            return null;
        }
    }
    private static void releaseWakeLock(PowerManager.WakeLock wl) {
        if (wl == null) return;
        try {
            if (wl.isHeld()) wl.release();
        } catch (Throwable ignored) {
        }
    }
    private void clearWakeProbe() {
        if (wakeProbeFuture != null) {
            wakeProbeFuture.cancel(false);
            wakeProbeFuture = null;
        }
        if (wakeProbeCleanup != null) {
            Runnable cleanup = wakeProbeCleanup;
            wakeProbeCleanup = null;
            cleanup.run();
        }
    }
    private void recoverZombieSocket(WebSocket ws) {
        socketAttempt++;
        if (pendingSocket != null) {
            try { pendingSocket.cancel(); } catch (Throwable ignored) {}
            pendingSocket = null;
        }
        try { ws.cancel(); } catch (Throwable ignored) {}
        if (socket == ws) socket = null;
        socketReady = false;
        preReadySocketCommands.clear();
        connecting = false;
        failures = 0;
        if (retry != null) { retry.cancel(false); retry = null; }
        startProviders();
        pullPending();
        if (!stopped && socket == null && !connecting) connectNow();
    }
    private void registerNetworkCallback() {
        if (networkCallbackRegistered) return;
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            cm.registerDefaultNetworkCallback(networkCallback);
            networkCallbackRegistered = true;
        } catch (SecurityException e) {
            Log.w("SIMP", "Network callback permission unavailable");
        } catch (RuntimeException e) {
            Log.w("SIMP", "Network callback registration unavailable: " + e.getClass().getSimpleName());
        }
    }
    private void unregisterNetworkCallback() {
        if (!networkCallbackRegistered) return;
        networkCallbackRegistered = false;
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) cm.unregisterNetworkCallback(networkCallback);
        } catch (SecurityException e) {
            Log.w("SIMP", "Network callback unregister skipped");
        } catch (RuntimeException e) {
            Log.w("SIMP", "Network callback unregister failed: " + e.getClass().getSimpleName());
        }
    }
    private void startProviders() {
        for (CapabilityProvider p : providers.values()) {
            if (started.add(p.name())) {
                try {
                    p.start(context, this);
                } catch (Throwable t) {
                    Log.w("SIMP", "Provider start failed for " + p.name() + ": " + t.getClass().getSimpleName());
                }
            }
        }
    }
    private void notifyProvidersGrantsChanged(boolean forceAllFalse) {
        for (CapabilityProvider p : providers.values()) {
            try {
                p.grantsChanged(!forceAllFalse && grants.contains(p.name()));
            } catch (Throwable t) {
                Log.w("SIMP", "Provider grantsChanged failed for " + p.name() + ": " + t.getClass().getSimpleName());
            }
        }
    }
    private void connectNow() {
        if (stopped || !enabled() || deviceId().isEmpty() || apiKey().isEmpty()) return;
        String nextIdentity = ApiManager.resolveBaseUrl(context) + "|" + deviceId() + "|" + apiKey();
        if (!identity.equals(nextIdentity)) {
            clearWakeProbe();
            socketAttempt++;
            if (pendingSocket != null) { pendingSocket.cancel(); pendingSocket = null; }
            if (socket != null) socket.cancel();
            socket = null; socketReady = false; preReadySocketCommands.clear(); connecting = false;
            grants = Collections.emptySet(); eventCallbacks.clear();
            identity = nextIdentity; resetChannel();
            notifyProvidersGrantsChanged(true);
        }
        if (socket != null || connecting) return;
        startProviders();
        if (socketless && System.currentTimeMillis() < socketRetryAt) { pullPending(); return; }
        final long attemptId = ++socketAttempt;
        connecting = true;
        try {
            Request request = new Request.Builder().url(endpoint("devices/" + deviceId() + "/socket")).header("x-api-key", apiKey()).build();
            pendingSocket = webSocketFactory.newWebSocket(request, new WebSocketListener() {
                @Override public void onOpen(WebSocket ws, Response response) { work.execute(() -> {
                    try {
                        if (stopped || attemptId != socketAttempt || !nextIdentity.equals(identity)) { ws.close(1000, "Stopped"); return; }
                        pendingSocket = null;
                        socket = ws; socketReady = false; preReadySocketCommands.clear(); connecting = false; socketless = false; httpEventBackoff = false;
                        send(hello("hello"));
                    } catch (Throwable t) {
                        Log.w("SIMP", "Socket open handler failed: " + t.getClass().getSimpleName());
                        lost(ws, attemptId, nextIdentity);
                    }
                }); }
                @Override public void onMessage(WebSocket ws, String text) { work.execute(() -> {
                    if (attemptId != socketAttempt || socket != ws) return;
                    try {
                        JsonObject parsed = JsonParser.parseString(text).getAsJsonObject();
                        lastSocketFrameAt = System.currentTimeMillis();
                        try {
                            receive(parsed, true);
                        } finally {
                            clearWakeProbe();
                        }
                    } catch (Throwable e) {
                        Log.w("SIMP", "Rejected command or invalid frame: " + e.getClass().getSimpleName());
                    }
                }); }
                @Override public void onClosed(WebSocket ws, int code, String reason) { lost(ws, attemptId, nextIdentity); }
                @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code, reason); }
                @Override public void onFailure(WebSocket ws, Throwable t, Response response) {
                    if (response != null && ControlChannel.refusesSocket(response.code())) refused(ws, attemptId, nextIdentity); else lost(ws, attemptId, nextIdentity);
                }
            });
        } catch (Throwable e) { pendingSocket = null; connecting = false; scheduleReconnect(); }
    }
    private void lost(WebSocket ws, long attemptId, String attempt) { work.execute(() -> {
        if (attemptId != socketAttempt || (socket != null && socket != ws) || stopped || !attempt.equals(identity)) return;
        pendingSocket = null; socket = null; socketReady = false; preReadySocketCommands.clear(); connecting = false;
        try {
            pullPending();
            scheduleReconnect();
        } finally {
            clearWakeProbe();
        }
    }); }
    /** The host answered the upgrade with a client error, so it serves no socket: pull over HTTP and retry the socket rarely. */
    private void refused(WebSocket ws, long attemptId, String attempt) { work.execute(() -> {
        if (attemptId != socketAttempt || (socket != null && socket != ws) || stopped || !attempt.equals(identity)) return;
        pendingSocket = null; socket = null; socketReady = false; preReadySocketCommands.clear(); connecting = false;
        socketless = true; failures = 0;
        socketRetryAt = System.currentTimeMillis() + ControlChannel.SOCKET_RETRY_MS;
        try {
            pullPending();
        } finally {
            clearWakeProbe();
        }
    }); }
    private void resetChannel() { socketless = false; httpEventBackoff = false; socketRetryAt = 0; nextPullAt = 0; lastPullOk = 0; lastPullFailed = 0; }
    private void scheduleReconnect() {
        if (stopped || (retry != null && !retry.isDone())) return;
        long delay = ControlChannel.reconnectDelaySeconds(failures++);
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
                JsonElement root = JsonParser.parseString(response.body().string());
                JsonElement dataEl = root.isJsonObject() ? root.getAsJsonObject().get("data") : null;
                JsonElement grantsEl = dataEl != null && dataEl.isJsonObject() ? dataEl.getAsJsonObject().get("grants") : null;
                if (grantsEl == null || !grantsEl.isJsonArray()) { lastPullFailed = System.currentTimeMillis(); return; }
                lastControlOk = System.currentTimeMillis();
                applyGrants(grantsEl.getAsJsonArray());
            }
            Request request = new Request.Builder().url(endpoint("devices/" + deviceId() + "/commands")).header("x-api-key", apiKey()).build();
            JsonArray commands;
            try (Response response = http.newCall(request).execute()) {
                if (!response.isSuccessful() || response.body() == null) { lastPullFailed = System.currentTimeMillis(); return; }
                JsonElement root = JsonParser.parseString(response.body().string());
                JsonElement dataEl = root.isJsonObject() ? root.getAsJsonObject().get("data") : null;
                if (dataEl == null || !dataEl.isJsonArray()) { lastPullFailed = System.currentTimeMillis(); return; }
                commands = dataEl.getAsJsonArray();
            }
            pulled = true; lastPullOk = System.currentTimeMillis(); httpEventBackoff = false;
            for (JsonElement delivery : commands) {
                try {
                    if (delivery != null && delivery.isJsonObject()) receive(delivery.getAsJsonObject(), false);
                } catch (Exception e) { Log.w("SIMP", "Rejected command or invalid frame: " + e.getClass().getSimpleName()); }
            }
            replay();
        } catch (Exception e) {
            if (!pulled) lastPullFailed = System.currentTimeMillis();
            Log.w("SIMP", "HTTP command pull unavailable");
        }
    }
    private JsonObject hello(String kind) {
        JsonObject frame = new JsonObject(); frame.addProperty("kind", kind);
        JsonArray caps = new JsonArray(); JsonObject health = new JsonObject();
        for (CapabilityProvider p : providers.values()) {
            caps.add(p.name());
            JsonObject providerHealth;
            try {
                JsonObject h = p.health();
                providerHealth = h != null ? h : new JsonObject();
            } catch (Throwable t) {
                Log.w("SIMP", "Provider health failed for " + p.name() + ": " + t.getClass().getSimpleName());
                providerHealth = new JsonObject();
                providerHealth.addProperty("status", "error");
            }
            health.add(p.name(), providerHealth);
        }
        frame.add("capabilities", caps);
        frame.add("health", ControlChannel.boundHealthObject(health));
        return frame;
    }
    public void event(String type, JsonObject data) { event(type, data, null); }
    public void event(String type, JsonObject data, Runnable acknowledged) {
        if (type == null || data == null) return;
        JsonObject copy = data.deepCopy();
        work.execute(() -> {
            if (stopped || !enabled() || deviceId().isEmpty() || apiKey().isEmpty()) return;
            String scope = EventJournal.eventScope(type);
            if (scope == null || !grants.contains(scope)) return;
            String id = UUID.randomUUID().toString();
            JsonObject frame = new JsonObject(); frame.addProperty("kind", "event"); frame.addProperty("id", id);
            frame.addProperty("type", type); frame.add("data", copy);
            if (!EventJournal.isValidEvent(frame)) {
                Log.w("SIMP", "Rejected invalid or oversized event: " + type);
                return;
            }
            long order = journal.getLong("eventOrder", 0) + 1;
            frame.addProperty("order", order);
            String prefix = prefix();
            String key = prefix + EventJournal.EVENT_SEGMENT + id;
            List<String> evicted = EventJournal.overflowEventKeys(journal.getAll(), prefix, EventJournal.MAX_QUEUED_EVENTS - 1);
            SharedPreferences.Editor edit = journal.edit().putLong("eventOrder", order).putString(key, frame.toString());
            for (String oldKey : evicted) edit.remove(oldKey);
            if (!edit.commit()) return;
            for (String oldKey : evicted) {
                String oldId = EventJournal.eventIdFromKey(oldKey, prefix);
                if (oldId != null) eventCallbacks.remove(oldId);
            }
            if (acknowledged != null) eventCallbacks.put(id, acknowledged);
            if (socket != null) {
                if (socketReady) sendEvent(frame, key, false);
            } else if (socketless && !httpEventBackoff) {
                if (sendEvent(frame, key, true) == EventJournal.SendOutcome.FAILED_TRANSIENT) httpEventBackoff = true;
            }
        });
    }
    private String prefix() { return "device:" + deviceId() + ":"; }
    private void dropJournalEvent(String journalKey, String prefix) {
        if (journalKey == null) return;
        journal.edit().remove(journalKey).commit();
        String eventId = EventJournal.eventIdFromKey(journalKey, prefix);
        if (eventId == null) eventId = EventJournal.eventIdFromKey(journalKey);
        if (eventId != null) eventCallbacks.remove(eventId);
    }
    private void send(JsonObject frame) {
        String kind = frame.has("kind") && frame.get("kind").isJsonPrimitive() ? frame.get("kind").getAsString() : "";
        WebSocket ws = socket;
        if (ws != null && ws.send(frame.toString())) return;
        if (!"result".equals(kind) || deviceId().isEmpty() || apiKey().isEmpty()) return;
        JsonObject body = JournalRecords.httpResultBody(frame);
        try {
            Request request = new Request.Builder().url(endpoint("devices/" + deviceId() + "/results")).header("x-api-key", apiKey())
                .post(RequestBody.create(body.toString(), MediaType.get("application/json"))).build();
            try (Response response = http.newCall(request).execute()) {
                JournalRecords.ResultSendOutcome outcome = JournalRecords.classifyHttpResultStatus(response.code());
                if (outcome == JournalRecords.ResultSendOutcome.DELIVERED
                        || outcome == JournalRecords.ResultSendOutcome.REJECTED_PERMANENT) {
                    if (outcome == JournalRecords.ResultSendOutcome.REJECTED_PERMANENT) {
                        Log.w("SIMP", "Dropped permanently rejected command result (HTTP " + response.code() + ")");
                    }
                    JsonObject ack = new JsonObject();
                    ack.addProperty("kind", "result.ack");
                    ack.add("commandId", body.get("commandId"));
                    receive(ack, false);
                }
            }
        } catch (Exception e) { Log.w("SIMP", "Result retained for retry"); }
    }
    private EventJournal.SendOutcome sendEvent(JsonObject frame, String journalKey, boolean allowHttpFallback) {
        WebSocket ws = socket;
        if (ws != null) {
            if (!socketReady) return EventJournal.SendOutcome.FAILED_TRANSIENT;
            return ws.send(EventJournal.wsEventFrame(frame).toString())
                    ? EventJournal.SendOutcome.DELIVERED
                    : EventJournal.SendOutcome.FAILED_TRANSIENT;
        }
        if (!allowHttpFallback || stopped || !enabled() || deviceId().isEmpty() || apiKey().isEmpty()) {
            return EventJournal.SendOutcome.FAILED_TRANSIENT;
        }
        JsonObject body = EventJournal.httpEventBody(frame);
        try {
            Request request = new Request.Builder().url(endpoint("devices/" + deviceId() + "/events")).header("x-api-key", apiKey())
                .post(RequestBody.create(body.toString(), MediaType.get("application/json"))).build();
            try (Response response = http.newCall(request).execute()) {
                EventJournal.SendOutcome outcome = EventJournal.classifyHttpEventStatus(response.code());
                if (outcome == EventJournal.SendOutcome.DELIVERED) {
                    if (journalKey != null && journal.contains(journalKey)) journal.edit().remove(journalKey).commit();
                    JsonObject ack = new JsonObject(); ack.addProperty("kind", "event.ack"); ack.add("id", body.get("id")); receive(ack, false);
                } else if (outcome == EventJournal.SendOutcome.DROPPED_INVALID) {
                    dropJournalEvent(journalKey, prefix());
                    Log.w("SIMP", "Dropped invalid event (HTTP 400)");
                }
                return outcome;
            }
        } catch (Exception e) {
            Log.w("SIMP", "Event retained for retry");
            return EventJournal.SendOutcome.FAILED_TRANSIENT;
        }
    }
    private void replay() {
        long now = System.currentTimeMillis();
        Map<String, ?> allSnapshot = journal.getAll();
        JournalRecords.LegacyPrunePlan legacyPlan = JournalRecords.planLegacyPrune(allSnapshot, now);
        if (!legacyPlan.isEmpty()) {
            SharedPreferences.Editor legacyEdit = journal.edit();
            for (Map.Entry<String, Long> migrated : legacyPlan.migratedTimestamps.entrySet()) {
                legacyEdit.putLong(migrated.getKey(), migrated.getValue());
            }
            for (String staleKey : legacyPlan.keysToRemove) {
                legacyEdit.remove(staleKey);
            }
            legacyEdit.commit();
            allSnapshot = journal.getAll();
        }
        String prefix = prefix();
        String eventPrefix = prefix + EventJournal.EVENT_SEGMENT;
        String commandPrefix = prefix + "command:";
        List<Map.Entry<String, ?>> entries = new ArrayList<>(allSnapshot.entrySet());
        entries.sort(java.util.Comparator
                .comparingInt((Map.Entry<String, ?> entry) -> entry.getKey().startsWith(eventPrefix) ? 1 : 0)
                .thenComparingLong(entry -> entry.getKey().startsWith(eventPrefix) ? EventJournal.eventOrder(entry.getValue()) : 0L)
                .thenComparing(Map.Entry::getKey));
        boolean stopEventReplay = false;
        for (Map.Entry<String, ?> entry : entries) {
            String key = entry.getKey();
            if (!key.startsWith(prefix)) continue;
            if (key.startsWith(eventPrefix)) {
                if (stopEventReplay) continue;
                try {
                    if (!(entry.getValue() instanceof String)) {
                        dropJournalEvent(key, prefix);
                        Log.w("SIMP", "Dropped non-string journaled event");
                        continue;
                    }
                    JsonElement parsed = JsonParser.parseString((String) entry.getValue());
                    if (!parsed.isJsonObject()) {
                        dropJournalEvent(key, prefix);
                        Log.w("SIMP", "Dropped malformed journaled event");
                        continue;
                    }
                    JsonObject record = parsed.getAsJsonObject();
                    if (!EventJournal.isValidEvent(record)) {
                        dropJournalEvent(key, prefix);
                        Log.w("SIMP", "Dropped invalid or oversized journaled event");
                        continue;
                    }
                    String scope = EventJournal.eventScope(record.get("type").getAsString());
                    if (scope == null || !grants.contains(scope)) continue;
                    boolean overHttp = socket == null;
                    EventJournal.SendOutcome outcome = sendEvent(record, key, overHttp);
                    if (outcome == EventJournal.SendOutcome.FAILED_TRANSIENT) {
                        if (overHttp && socketless) httpEventBackoff = true;
                        stopEventReplay = true;
                    }
                } catch (Exception e) {
                    dropJournalEvent(key, prefix);
                    Log.w("SIMP", "Dropped malformed journaled event");
                }
                continue;
            }
            if (!key.startsWith(commandPrefix)) continue;
            try {
                if (!(entry.getValue() instanceof String)) {
                    journal.edit().remove(key).commit();
                    Log.w("SIMP", "Dropped malformed journaled command");
                    continue;
                }
                JsonElement parsed = JsonParser.parseString((String) entry.getValue());
                if (!parsed.isJsonObject()) {
                    journal.edit().remove(key).commit();
                    Log.w("SIMP", "Dropped malformed journaled command");
                    continue;
                }
                JsonObject record = parsed.getAsJsonObject();
                String id = JournalRecords.stringField(record, "id");
                Long expiresAt = JournalRecords.longField(record, "expiresAt");
                if (id == null || expiresAt == null) {
                    journal.edit().remove(key).commit();
                    Log.w("SIMP", "Dropped incomplete journaled command");
                    continue;
                }
                if (JournalRecords.isExpiredAck(record, now)
                        || JournalRecords.isStaleUnackedCommand(id, record, now, inFlightCommands)) {
                    journal.edit().remove(key).commit();
                    continue;
                }
                if (record.has("ack")) {
                    if (record.has("frame")) {
                        journal.edit().putString(key, JournalRecords.markAcknowledged(record).toString()).commit();
                    }
                    continue;
                }
                if (JournalRecords.needsCrashRecovery(id, record, inFlightCommands)) {
                    JsonObject result = result(id, "indeterminate", "App restarted during execution; command was not repeated", null);
                    record.add("frame", result); journal.edit().putString(key, record.toString()).commit();
                } else if (!record.has("frame")) {
                    continue;
                } else if (!record.get("frame").isJsonObject()) {
                    journal.edit().remove(key).commit();
                    Log.w("SIMP", "Dropped journaled command with malformed frame");
                    continue;
                }
                send(record.getAsJsonObject("frame"));
            } catch (Exception e) {
                journal.edit().remove(key).commit();
                Log.w("SIMP", "Dropped malformed journaled command");
            }
        }
    }
    private void receive(JsonObject frame, boolean fromSocket) throws Exception {
        JsonElement kindEl = frame.get("kind");
        if (kindEl == null || !kindEl.isJsonPrimitive() || !kindEl.getAsJsonPrimitive().isString()) return;
        String kind = kindEl.getAsString();
        if (kind.equals("ready")) {
            JsonElement grantsEl = frame.get("grants");
            if (grantsEl == null || !grantsEl.isJsonArray()) throw new IllegalArgumentException("Missing grants array");
            lastControlOk = System.currentTimeMillis();
            boolean changed = applyGrants(grantsEl.getAsJsonArray());
            if (fromSocket && socket != null) {
                socketReady = true;
                failures = 0;
            }
            if (socketReady && !preReadySocketCommands.isEmpty()) {
                List<JsonObject> deferred = ControlChannel.drainPreReadyCommands(preReadySocketCommands);
                for (JsonObject cmdFrame : deferred) {
                    if (!socketReady || stopped) break;
                    try {
                        dispatch(CommandVerifier.verify(cmdFrame, deviceId(), apiKey()));
                    } catch (Exception e) {
                        Log.w("SIMP", "Rejected deferred command: " + e.getClass().getSimpleName());
                    }
                }
            }
            replay();
            if (changed && socket != null && socketReady) send(hello("heartbeat"));
        } else if (kind.equals("event.ack")) {
            JsonElement idEl = frame.get("id");
            if (idEl == null || !idEl.isJsonPrimitive() || !idEl.getAsJsonPrimitive().isString()) return;
            String eventId = idEl.getAsString();
            journal.edit().remove(prefix() + EventJournal.EVENT_SEGMENT + eventId).commit();
            Runnable callback = eventCallbacks.remove(eventId);
            if (callback != null) {
                try { callback.run(); } catch (Exception e) { Log.w("SIMP", "Event callback failed"); }
            }
        } else if (kind.equals("result.ack")) {
            JsonElement idEl = frame.get("commandId");
            if (idEl == null || !idEl.isJsonPrimitive() || !idEl.getAsJsonPrimitive().isString()) return;
            String key = prefix() + "command:" + idEl.getAsString();
            if (journal.contains(key)) {
                JsonElement parsed = JsonParser.parseString(journal.getString(key, "{}"));
                if (!parsed.isJsonObject()) {
                    journal.edit().remove(key).commit();
                    return;
                }
                JsonObject acked = JournalRecords.markAcknowledged(parsed.getAsJsonObject());
                if (JournalRecords.isExpiredAck(acked, System.currentTimeMillis())) {
                    journal.edit().remove(key).commit();
                } else {
                    journal.edit().putString(key, acked.toString()).commit();
                }
            }
        } else if (kind.equals("command")) {
            if (ControlChannel.shouldBufferPreReadyCommand(fromSocket, socketReady)) {
                ControlChannel.bufferPreReadyCommand(preReadySocketCommands, frame);
                return;
            }
            dispatch(CommandVerifier.verify(frame, deviceId(), apiKey()));
        }
    }
    private boolean applyGrants(JsonArray values) {
        Set<String> next = new HashSet<>();
        if (values != null) {
            for (JsonElement scope : values) {
                if (scope != null && scope.isJsonPrimitive() && scope.getAsJsonPrimitive().isString()) next.add(scope.getAsString());
            }
        }
        Set<String> previous = grants;
        boolean changed = !previous.equals(next);
        grants = Collections.unmodifiableSet(next);
        notifyProvidersGrantsChanged(false);
        String prefix = prefix();
        List<String> revokedKeys = EventJournal.revokedEventKeys(journal.getAll(), prefix, grants);
        if (!revokedKeys.isEmpty()) {
            SharedPreferences.Editor edit = journal.edit();
            for (String key : revokedKeys) edit.remove(key);
            if (edit.commit()) {
                for (String key : revokedKeys) {
                    String eventId = EventJournal.eventIdFromKey(key, prefix);
                    if (eventId != null) eventCallbacks.remove(eventId);
                }
            }
        }
        return changed;
    }
    private static JsonObject result(String id, String status, String error, JsonObject output) {
        return JournalRecords.boundResultFrame(id, JournalRecords.buildResult(id, status, error, output));
    }
    private void dispatch(JsonObject command) {
        final String id = command.get("id").getAsString();
        final String commandPrefix = prefix();
        final String commandIdentity = identity;
        final String key = commandPrefix + "command:" + id;
        if (journal.contains(key)) {
            JsonObject old = JsonParser.parseString(journal.getString(key, "{}")).getAsJsonObject();
            if (old.has("frame") && old.get("frame").isJsonObject()) send(old.getAsJsonObject("frame"));
            return;
        }
        final long expiresAt = command.get("expiresAt").getAsLong();
        JournalRecords.dispatchClaimed(
                id,
                key,
                expiresAt,
                inFlightCommands,
                work,
                (recordKey, serialized) -> journal.edit().putString(recordKey, serialized).commit(),
                outcome -> {
                    if (!stopped && commandIdentity.equals(identity)) send(outcome);
                },
                callback -> {
                    if (expiresAt <= System.currentTimeMillis()) throw new IllegalStateException("Command expired");
                    if (!enabled()) throw new IllegalStateException("Gateway is disabled");
                    String scope = command.get("scope").getAsString();
                    CapabilityProvider provider = providers.get(scope);
                    if (provider == null || !grants.contains(scope)) {
                        throw new SecurityException("Capability is not available or granted");
                    }
                    provider.executeAsync(command.get("type").getAsString(), command.getAsJsonObject("params"), callback);
                });
    }
    public void legacySms(String payload) { work.execute(() -> {
        if (!enabled() || !providers.containsKey("sms")) return;
        try {
            startProviders(); JsonObject params = JsonParser.parseString(payload).getAsJsonObject();
            String id = params.get("smsId").getAsString(); String key = prefix() + "legacy:" + id;
            if (journal.contains(key)) return;
            long now = System.currentTimeMillis();
            JournalRecords.LegacyPrunePlan plan = JournalRecords.planLegacyPrune(journal.getAll(), now);
            SharedPreferences.Editor edit = journal.edit().putLong(key, now);
            for (Map.Entry<String, Long> migrated : plan.migratedTimestamps.entrySet()) {
                edit.putLong(migrated.getKey(), migrated.getValue());
            }
            for (String staleKey : plan.keysToRemove) {
                edit.remove(staleKey);
            }
            if (!edit.commit()) return;
            providers.get("sms").execute("sms.send", params);
        } catch (Exception e) { Log.w("SIMP", "Legacy SMS command failed: " + e.getClass().getSimpleName()); }
    }); }
    public void attachSettings(Activity activity) {
        android.view.ViewGroup root = activity.findViewById(android.R.id.content);
        LinearLayout box = findContainer(root);
        if (box != null) attachSettings(activity, box);
    }
    public void attachSettings(Activity activity, LinearLayout container) {
        if (container != null) for (CapabilityProvider p : providers.values()) p.attachSettings(activity, container);
    }
    public @androidx.annotation.Nullable CapabilityProvider provider(String name) {
        return providers.get(name);
    }
    public java.util.Collection<CapabilityProvider> allProviders() {
        return java.util.Collections.unmodifiableCollection(providers.values());
    }
    private LinearLayout findContainer(android.view.View view) {
        if (view instanceof android.widget.ScrollView) return (LinearLayout) ((android.widget.ScrollView) view).getChildAt(0);
        if (view instanceof android.view.ViewGroup) for (int i = 0; i < ((android.view.ViewGroup) view).getChildCount(); i++) { LinearLayout found = findContainer(((android.view.ViewGroup) view).getChildAt(i)); if (found != null) return found; }
        return null;
    }
    public void stop() { work.execute(() -> {
        stopped = true; unregisterNetworkCallback();
        clearWakeProbe();
        if (retry != null) retry.cancel(false); retry = null;
        socketAttempt++;
        if (pendingSocket != null) { pendingSocket.cancel(); pendingSocket = null; }
        if (socket != null) socket.close(1000, "Gateway disabled");
        socket = null; socketReady = false; preReadySocketCommands.clear(); connecting = false; resetChannel();
        for (CapabilityProvider p : providers.values()) {
            try { p.stop(); } catch (Throwable t) { Log.w("SIMP", "Provider stop failed for " + p.name()); }
        }
        started.clear(); grants = Collections.emptySet(); eventCallbacks.clear();
    }); }
}
