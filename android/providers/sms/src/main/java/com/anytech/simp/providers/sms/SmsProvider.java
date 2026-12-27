package com.anytech.simp.providers.sms;

import android.content.Context;
import android.app.*;
import android.content.Intent;
import android.os.Build;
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

    private volatile Context context;
    private ExecutorService mmsExecutor;
    private ScheduledExecutorService reconcileExecutor;
    private final MmsTask mmsTask;

    public SmsProvider() {
        this.mmsTask = params -> execute("mms.send", params);
    }

    SmsProvider(MmsTask mmsTask) {
        this.mmsTask = mmsTask != null ? mmsTask : (params -> execute("mms.send", params));
    }
    @Override public String name() { return "sms"; }
    @Override public void start(Context context, GatewayRuntime host) {
        this.context = context;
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
        if (context != null) result.addProperty("mmsReceivePermission", SimpUtils.isPermissionGranted(context, android.Manifest.permission.RECEIVE_MMS));
        return result;
    }
    @Override public JsonObject execute(String type, JsonObject params) {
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

    @Override
    public void executeAsync(String type, JsonObject params, ResultCallback callback) {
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

    @Override
    public void stop() {
        ExecutorService exec;
        ScheduledExecutorService recon;
        synchronized (this) {
            exec = mmsExecutor;
            mmsExecutor = null;
            recon = reconcileExecutor;
            reconcileExecutor = null;
        }
        if (exec != null) {
            exec.shutdownNow();
        }
        if (recon != null) {
            recon.shutdownNow();
        }
    }
}
