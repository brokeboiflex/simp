package com.anytech.simp.providers.sms;

import android.content.Context;
import android.app.*;
import android.content.Intent;
import android.os.Build;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.core.app.NotificationCompat;
import android.telephony.SubscriptionInfo;
import com.google.gson.*;
import com.anytech.simp.AppConstants;
import com.anytech.simp.SimpUtils;
import com.anytech.simp.core.*;
import com.anytech.simp.helpers.InflightSmsTracker;
import com.anytech.simp.helpers.SMSHelper;
import com.anytech.simp.helpers.SharedPreferenceHelper;
import com.anytech.simp.mms.MmsInbox;
import com.anytech.simp.mms.MmsInboxWorker;
import com.anytech.simp.mms.MmsSender;
import com.anytech.simp.models.SMSPayload;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class SmsProvider implements CapabilityProvider {
    interface MmsTask {
        JsonObject run(JsonObject params) throws Exception;
    }

    interface AdminTask {
        JsonObject run(JsonObject params) throws Exception;
    }

    private volatile Context context;
    private volatile GatewayRuntime host;
    private volatile boolean smsGranted = true;
    private final AtomicInteger stopEpoch = new AtomicInteger(0);
    private ExecutorService mmsExecutor;
    private ExecutorService adminExecutor;
    private ScheduledExecutorService reconcileExecutor;
    private final MmsTask mmsTask;
    private final AdminTask unsealTask;

    public SmsProvider() {
        this.mmsTask = params -> execute("mms.send", params);
        this.unsealTask = params -> execute("sms.unseal", params);
    }

    SmsProvider(MmsTask mmsTask) {
        this(mmsTask, null);
    }

    SmsProvider(MmsTask mmsTask, AdminTask unsealTask) {
        this.mmsTask = mmsTask != null ? mmsTask : (params -> execute("mms.send", params));
        this.unsealTask = unsealTask != null ? unsealTask : (params -> execute("sms.unseal", params));
    }
    @Override public String name() { return "sms"; }

    @Override
    public String tabId() {
        return com.anytech.simp.core.AppTabContract.TAB_MESSAGES;
    }

    @Override
    public com.anytech.simp.core.AppTabContract.TabController createTab(
            Activity activity,
            com.anytech.simp.core.AppTabContract.Navigator navigator
    ) {
        return new MessagesTabController(activity, navigator);
    }
    @Override public void start(Context context, GatewayRuntime host) {
        this.context = context;
        this.host = host;
        this.smsGranted = host == null || host.hasGrant("sms");
        try {
            SmsRateLimitManager.get(context).recordBootBaselineIfNeeded();
        } catch (Throwable t) {
            android.util.Log.w("SIMP", "SMS rate-limit baseline init failed: " + t.getClass().getSimpleName());
        }
        MmsSender.sweepStalePduFiles(context);
        scheduleInflightReconcile(context);
        // Inbound MMS that arrive from now on are forwarded; older ones stay on the phone.
        if (SimpUtils.isPermissionGranted(context, android.Manifest.permission.READ_SMS)) {
            try { MmsInbox.startForwarding(context); } catch (RuntimeException e) { android.util.Log.w("SIMP-MMS", "Cannot read the MMS store: " + e.getMessage()); }
            // Catch up on MMS downloaded while the app was stopped or offline.
            MmsInboxWorker.enqueue(context, "start", 5);
        }
    }

    private synchronized void scheduleInflightReconcile(Context ctx) {
        if (ctx == null) return;
        final Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        if (reconcileExecutor == null || reconcileExecutor.isShutdown()) {
            reconcileExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread t = new Thread(runnable, "SIMP-sms-inflight-reconcile");
                t.setDaemon(true);
                return t;
            });
        }
        Runnable task = () -> {
            try {
                InflightSmsTracker.reconcile(appCtx);
            } catch (Throwable t) {
                android.util.Log.w("SIMP", "In-flight SMS reconcile failed: " + t.getClass().getSimpleName());
            }
        };
        reconcileExecutor.schedule(task, 1500L, TimeUnit.MILLISECONDS);
        reconcileExecutor.schedule(task, 15_000L, TimeUnit.MILLISECONDS);
    }
    @Override public JsonObject health() {
        JsonObject result = new JsonObject(); result.addProperty("permission", context != null && SimpUtils.isPermissionGranted(context, android.Manifest.permission.SEND_SMS));
        if (context != null) {
            result.addProperty("mmsReceivePermission", SimpUtils.isPermissionGranted(context, android.Manifest.permission.RECEIVE_MMS));
            try {
                SmsRateLimitManager.get(context).populateHealth(result);
            } catch (Throwable ignored) {
            }
        }
        return result;
    }
    private void checkSmsAdminAllowed(int expectedEpoch) {
        if (stopEpoch.get() != expectedEpoch) {
            throw new IllegalStateException("SMS provider stopped");
        }
        GatewayRuntime h = this.host;
        if (!smsGranted || (h != null && !h.hasGrant("sms"))) {
            throw new SecurityException("Capability is not available or granted");
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("SMS command cancelled");
        }
    }

    @Override
    public void grantsChanged(boolean granted) {
        this.smsGranted = granted;
        if (!granted) {
            ExecutorService admin;
            synchronized (this) {
                admin = adminExecutor;
                adminExecutor = null;
            }
            if (admin != null) {
                admin.shutdownNow();
            }
        }
    }

    @Override public JsonObject execute(String type, JsonObject params) {
        if ("sms.unseal".equals(type)) {
            if (context == null) throw new IllegalStateException("SMS provider has not started");
            final int epoch = stopEpoch.get();
            checkSmsAdminAllowed(epoch);
            return SmsRateLimitManager.get(context).executeRemote(params, () -> checkSmsAdminAllowed(epoch));
        }
        if ("mms.send".equals(type)) {
            String smsId = params.has("smsId") ? params.get("smsId").getAsString() : null, batchId = params.has("smsBatchId") ? params.get("smsBatchId").getAsString() : null;
            Integer simNumber = params.has("simNumber") && !params.get("simNumber").isJsonNull() ? params.get("simNumber").getAsInt() : null;
            notifyStatus("MMS Sending", "Sending an MMS");
            MmsSender.send(context, params, subscription(simNumber, smsId, batchId));
            JsonObject result = new JsonObject(); result.addProperty("submitted", true); return result;
        }
        if (!"sms.send".equals(type)) throw new IllegalArgumentException("Unknown SMS command");
        SMSPayload sms = new Gson().fromJson(params, SMSPayload.class);
        if (sms.getRecipients() == null || sms.getRecipients().length == 0) throw new IllegalArgumentException("SMS recipients are required");
        // Preserve the legacy OTP body-fetch contract when handling old FCM payloads.
        if (sms.getMessage() == null || sms.getMessage().isEmpty()) {
            try {
                if (sms.getOtp() == null || sms.getSmsBatchId() == null) throw new IllegalArgumentException("Missing OTP or batch id");
                String key = SharedPreferenceHelper.getSharedPreferenceString(context, AppConstants.SHARED_PREFS_API_KEY_KEY, "");
                retrofit2.Response<com.anytech.simp.dtos.ApiResponse<com.anytech.simp.dtos.SmsBatchMessageResponseDTO>> response = com.anytech.simp.ApiManager.getApiService(context).getSmsBatchMessage(sms.getSmsBatchId(), key, sms.getOtp()).execute();
                if (!response.isSuccessful() || response.body() == null || response.body().data == null) throw new IllegalStateException("Unable to retrieve SMS body");
                sms.setMessage(response.body().data.getMessage());
                if (sms.getMessage() == null || sms.getMessage().isEmpty()) throw new IllegalStateException("SMS body is empty");
            } catch (Exception error) {
                SMSHelper.reportError(context, sms.getSmsId(), sms.getSmsBatchId(), "OTP_FETCH_FAILED", "Unable to retrieve SMS body");
                notifyStatus("SMS Fetch Failed", "Could not retrieve message content.");
                throw new IllegalStateException("Unable to retrieve SMS body", error);
            }
        }
        notifyStatus("SMS Sending", "Sending to " + sms.getRecipients().length + " recipient(s)");
        int subscription = subscription(sms.getSimNumber(), sms.getSmsId(), sms.getSmsBatchId());
        int submitted = 0;
        for (String recipient : sms.getRecipients()) {
            boolean sent = subscription == -1 ? SMSHelper.sendSMS(recipient, sms.getMessage(), sms.getSmsId(), sms.getSmsBatchId(), context)
                : SMSHelper.sendSMSFromSpecificSim(recipient, sms.getMessage(), subscription, sms.getSmsId(), sms.getSmsBatchId(), context);
            if (sent) submitted++;
        }
        notifyStatus(submitted == sms.getRecipients().length ? "SMS Submitted" : submitted > 0 ? "SMS Partially Submitted" : "SMS Failed", submitted + " submitted; " + (sms.getRecipients().length - submitted) + " failed. Delivery updates follow separately.");
        if (submitted != sms.getRecipients().length) throw new IllegalStateException("Android rejected one or more SMS submissions; see SMS status");
        JsonObject result = new JsonObject(); result.addProperty("submitted", true); return result;
    }
    /** The requested 1-based SIM slot's subscription, else the preferred one, else -1 for Android's default. */
    private int subscription(Integer simNumber, String smsId, String batchId) {
        if (simNumber == null) return SharedPreferenceHelper.getSharedPreferenceInt(context, AppConstants.SHARED_PREFS_PREFERRED_SIM_KEY, -1);
        for (SubscriptionInfo sim : SimpUtils.getAvailableSimSlots(context)) if (sim.getSimSlotIndex() == simNumber - 1) return sim.getSubscriptionId();
        SMSHelper.reportError(context, smsId, batchId, "SIM_NOT_AVAILABLE", "Requested SIM is unavailable");
        throw new IllegalStateException("Requested SIM is unavailable");
    }
    private void notifyStatus(String title, String message) {
        if (Build.VERSION.SDK_INT >= 33 && !SimpUtils.isPermissionGranted(context, "android.permission.POST_NOTIFICATIONS")) {
            return;
        }
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(new NotificationChannel("N1", "SMS status", NotificationManager.IMPORTANCE_DEFAULT));
        NotificationCompat.Builder notification = new NotificationCompat.Builder(context, "N1").setSmallIcon(android.R.drawable.stat_notify_chat).setContentTitle(title).setContentText(message).setAutoCancel(true);
        Intent launch = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
        if (launch != null) notification.setContentIntent(PendingIntent.getActivity(context, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        try {
            manager.notify(0, notification.build());
        } catch (SecurityException ignored) {
        }
    }
    private synchronized ExecutorService ensureMmsExecutor() {
        if (mmsExecutor == null || mmsExecutor.isShutdown()) {
            AtomicInteger seq = new AtomicInteger(1);
            mmsExecutor = Executors.newFixedThreadPool(2, runnable -> {
                Thread t = new Thread(runnable, "SIMP-mms-send-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
            });
        }
        return mmsExecutor;
    }

    private synchronized ExecutorService ensureAdminExecutor() {
        if (adminExecutor == null || adminExecutor.isShutdown()) {
            AtomicInteger seq = new AtomicInteger(1);
            adminExecutor = Executors.newSingleThreadExecutor(runnable -> {
                Thread t = new Thread(runnable, "SIMP-sms-admin-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
            });
        }
        return adminExecutor;
    }

    @Override
    public void executeAsync(String type, JsonObject params, ResultCallback callback) {
        if ("sms.unseal".equals(type)) {
            final JsonObject copy = params != null ? params.deepCopy() : new JsonObject();
            final int epoch = stopEpoch.get();
            try {
                checkSmsAdminAllowed(epoch);
                ensureAdminExecutor().execute(() -> {
                    try {
                        checkSmsAdminAllowed(epoch);
                        JsonObject res = unsealTask.run(copy);
                        checkSmsAdminAllowed(epoch);
                        callback.succeeded(res);
                        boolean rebootScheduled = res != null
                                && res.has("rebootScheduled")
                                && !res.get("rebootScheduled").isJsonNull()
                                && res.get("rebootScheduled").getAsBoolean();
                        if (!rebootScheduled && stopEpoch.get() == epoch && smsGranted) {
                            GatewayRuntime h = this.host;
                            if (h != null) h.refreshHealth();
                        }
                    } catch (Throwable t) {
                        callback.failed(t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
                    }
                });
            } catch (Throwable t) {
                callback.failed(t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
            }
            return;
        }
        if ("mms.send".equals(type)) {
            final JsonObject copy = params != null ? params.deepCopy() : new JsonObject();
            try {
                ensureMmsExecutor().execute(() -> {
                    try {
                        JsonObject res = mmsTask.run(copy);
                        callback.succeeded(res);
                    } catch (Throwable t) {
                        callback.failed(t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
                    }
                });
            } catch (Throwable t) {
                callback.failed(t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
            }
            return;
        }
        CapabilityProvider.super.executeAsync(type, params, callback);
    }

    static String formatEntryState(SmsRateLimitManager.Status s) {
        boolean hasCustom = s.getMaxCount() != null || s.getIntervalMs() != null;
        if (s.getUnsealed() && !s.getRebootRequired()) {
            return "Unsealed";
        } else if (s.getUnsealed()) {
            return "Unsealed \u00B7 Reboot needed";
        } else if (hasCustom && !s.getRebootRequired()) {
            return "Custom limit";
        } else if (hasCustom) {
            return "Custom limit \u00B7 Reboot needed";
        } else if (s.getRebootRequired()) {
            return "30 SMS / 30 min \u00B7 Reboot needed";
        } else {
            return "30 SMS / 30 min";
        }
    }

    @Override
    public void attachSettings(Activity activity, LinearLayout container) {
        View section = LayoutInflater.from(activity).inflate(R.layout.sms_settings_entry, container, false);
        TextView state = section.findViewById(R.id.smsEntryState);
        Button button = section.findViewById(R.id.openSmsSetupButton);
        button.setOnClickListener(v -> activity.startActivity(new Intent(activity, SmsSettingsActivity.class)));
        SmsRateLimitManager mgr = SmsRateLimitManager.get(activity);
        Runnable render = () -> {
            SmsRateLimitManager.Status s = mgr.status();
            state.setText(formatEntryState(s));
            boolean hasCustom = s.getMaxCount() != null || s.getIntervalMs() != null;
            button.setText(s.getUnsealed() || hasCustom || s.getCanModifyOnDevice() ? "Open" : "Set up");
        };
        render.run();
        section.getViewTreeObserver().addOnWindowFocusChangeListener(focused -> {
            if (focused) render.run();
        });
        section.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                mgr.addListener(render);
                render.run();
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                mgr.removeListener(render);
            }
        });
        container.addView(section);
    }

    @Override
    public void stop() {
        stopEpoch.incrementAndGet();
        ExecutorService exec;
        ExecutorService admin;
        ScheduledExecutorService recon;
        synchronized (this) {
            exec = mmsExecutor;
            mmsExecutor = null;
            admin = adminExecutor;
            adminExecutor = null;
            recon = reconcileExecutor;
            reconcileExecutor = null;
        }
        if (exec != null) {
            exec.shutdownNow();
        }
        if (admin != null) {
            admin.shutdownNow();
        }
        if (recon != null) {
            recon.shutdownNow();
        }
    }
}
