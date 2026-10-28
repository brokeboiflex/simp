package com.vernu.sms.providers.sms;

import android.content.Context;
import android.app.*;
import android.content.Intent;
import android.os.Build;
import androidx.core.app.NotificationCompat;
import android.telephony.SubscriptionInfo;
import com.google.gson.*;
import com.vernu.sms.AppConstants;
import com.vernu.sms.TextBeeUtils;
import com.vernu.sms.core.*;
import com.vernu.sms.helpers.SMSHelper;
import com.vernu.sms.helpers.SharedPreferenceHelper;
import com.vernu.sms.models.SMSPayload;

public final class SmsProvider implements CapabilityProvider {
    private Context context;
    @Override public String name() { return "sms"; }
    @Override public void start(Context context, GatewayRuntime host) { this.context = context; }
    @Override public JsonObject health() {
        JsonObject result = new JsonObject(); result.addProperty("permission", context != null && TextBeeUtils.isPermissionGranted(context, android.Manifest.permission.SEND_SMS)); return result;
    }
    @Override public JsonObject execute(String type, JsonObject params) {
        if (!"sms.send".equals(type)) throw new IllegalArgumentException("Unknown SMS command");
        SMSPayload sms = new Gson().fromJson(params, SMSPayload.class);
        if (sms.getRecipients() == null || sms.getRecipients().length == 0) throw new IllegalArgumentException("SMS recipients are required");
        // Preserve the legacy OTP body-fetch contract when handling old FCM payloads.
        if (sms.getMessage() == null || sms.getMessage().isEmpty()) {
            try {
                if (sms.getOtp() == null || sms.getSmsBatchId() == null) throw new IllegalArgumentException("Missing OTP or batch id");
                String key = SharedPreferenceHelper.getSharedPreferenceString(context, AppConstants.SHARED_PREFS_API_KEY_KEY, "");
                retrofit2.Response<com.vernu.sms.dtos.ApiResponse<com.vernu.sms.dtos.SmsBatchMessageResponseDTO>> response = com.vernu.sms.ApiManager.getApiService(context).getSmsBatchMessage(sms.getSmsBatchId(), key, sms.getOtp()).execute();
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
        int subscription = SharedPreferenceHelper.getSharedPreferenceInt(context, AppConstants.SHARED_PREFS_PREFERRED_SIM_KEY, -1);
        if (sms.getSimNumber() != null) {
            subscription = -1;
            for (SubscriptionInfo sim : TextBeeUtils.getAvailableSimSlots(context)) if (sim.getSimSlotIndex() == sms.getSimNumber() - 1) subscription = sim.getSubscriptionId();
            if (subscription == -1) { SMSHelper.reportError(context, sms.getSmsId(), sms.getSmsBatchId(), "SIM_NOT_AVAILABLE", "Requested SIM is unavailable"); throw new IllegalStateException("Requested SIM is unavailable"); }
        }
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
    private void notifyStatus(String title, String message) {
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(new NotificationChannel("N1", "SMS status", NotificationManager.IMPORTANCE_DEFAULT));
        NotificationCompat.Builder notification = new NotificationCompat.Builder(context, "N1").setSmallIcon(android.R.drawable.stat_notify_chat).setContentTitle(title).setContentText(message).setAutoCancel(true);
        Intent launch = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
        if (launch != null) notification.setContentIntent(PendingIntent.getActivity(context, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        manager.notify(0, notification.build());
    }
    @Override public void stop() {}
}
