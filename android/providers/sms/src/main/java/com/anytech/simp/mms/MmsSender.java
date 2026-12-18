package com.anytech.simp.mms;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.telephony.SmsManager;
import android.util.Base64;
import androidx.core.content.FileProvider;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.anytech.simp.ApiManager;
import com.anytech.simp.AppConstants;
import com.anytech.simp.dtos.ApiResponse;
import com.anytech.simp.helpers.SMSHelper;
import com.anytech.simp.helpers.SharedPreferenceHelper;
import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Executes `mms.send` (spec/modules/sms/README.md, MMS). */
public final class MmsSender {
    private MmsSender() {}

    static final class Failure extends IllegalStateException {
        final String code;
        Failure(String code, String message) { super(message); this.code = code; }
    }

    /** Submits one MMS; the carrier's answer arrives later in {@link MmsSentReceiver}. */
    public static void send(Context context, JsonObject params, int subscription) {
        String smsId = string(params, "smsId"), batchId = string(params, "smsBatchId");
        try {
            JsonArray recipients = params.has("recipients") && params.get("recipients").isJsonArray() ? params.getAsJsonArray("recipients") : new JsonArray();
            if (smsId == null || recipients.size() != 1) throw new Failure("INVALID_COMMAND", "mms.send needs an smsId and exactly one recipient");
            JsonArray attachments = params.has("attachments") && params.get("attachments").isJsonArray() ? params.getAsJsonArray("attachments") : new JsonArray();
            if (attachments.size() == 0) throw new Failure("INVALID_COMMAND", "mms.send needs at least one attachment");

            SmsManager manager = subscription == -1 ? SmsManager.getDefault() : SmsManager.getSmsManagerForSubscriptionId(subscription);
            Bundle carrier = manager.getCarrierConfigValues();
            if (carrier != null && !carrier.getBoolean(SmsManager.MMS_CONFIG_MMS_ENABLED, true))
                throw new Failure("MMS_DISABLED", "This carrier has MMS disabled for the SIM");

            List<MmsPdu.Part> parts = new ArrayList<>();
            for (JsonElement item : attachments) parts.add(download(context, item.getAsJsonObject()));
            String transaction = "T" + smsId.replace("-", ""), recipient = recipients.get(0).getAsString();
            String subject = string(params, "subject"), message = string(params, "message");
            int limit = carrier == null ? 0 : carrier.getInt(SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE, 0);
            byte[] pdu = MmsImages.fit(parts, limit, fitted -> MmsPdu.sendRequest(transaction, recipient, subject, message, fitted));
            if (limit > 0 && pdu.length > limit)
                throw new Failure("MMS_TOO_LARGE", "The MMS is " + pdu.length + " bytes even with images shrunk; this carrier accepts at most " + limit);

            File directory = new File(context.getCacheDir(), "mms");
            if (!directory.isDirectory() && !directory.mkdirs()) throw new Failure("SENDING_EXCEPTION", "Cannot create the MMS cache directory");
            File file = new File(directory, smsId + ".pdu");
            try (FileOutputStream out = new FileOutputStream(file)) { out.write(pdu); }
            Uri uri = FileProvider.getUriForFile(context, context.getPackageName() + ".mms", file);
            Intent sent = new Intent(context, MmsSentReceiver.class).setAction(MmsSentReceiver.ACTION)
                .putExtra(MmsSentReceiver.EXTRA_SMS_ID, smsId).putExtra(MmsSentReceiver.EXTRA_BATCH_ID, batchId)
                .putExtra(MmsSentReceiver.EXTRA_FILE, file.getAbsolutePath());
            // Mutable: Android adds the carrier's m-send-conf as SmsManager.EXTRA_MMS_DATA.
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            manager.sendMultimediaMessage(context, uri, null, null, PendingIntent.getBroadcast(context, smsId.hashCode(), sent, flags));
        } catch (Failure failure) {
            SMSHelper.reportError(context, smsId, batchId, failure.code, failure.getMessage());
            throw failure;
        } catch (Exception error) {
            String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            SMSHelper.reportError(context, smsId, batchId, "SENDING_EXCEPTION", message);
            throw new IllegalStateException(message, error);
        }
    }

    private static MmsPdu.Part download(Context context, JsonObject attachment) throws Exception {
        String id = string(attachment, "id"), contentType = string(attachment, "contentType");
        if (id == null || contentType == null) throw new Failure("INVALID_COMMAND", "Attachment needs an id and contentType");
        String deviceId = SharedPreferenceHelper.getSharedPreferenceString(context, AppConstants.SHARED_PREFS_DEVICE_ID_KEY, "");
        String apiKey = SharedPreferenceHelper.getSharedPreferenceString(context, AppConstants.SHARED_PREFS_API_KEY_KEY, "");
        retrofit2.Response<ApiResponse<JsonObject>> response = ApiManager.getApiService(context).getMedia(deviceId, id, apiKey).execute();
        if (!response.isSuccessful() || response.body() == null || response.body().data == null)
            throw new Failure("MEDIA_UNAVAILABLE", "Could not download attachment " + id + " (HTTP " + response.code() + ")");
        JsonObject media = response.body().data;
        byte[] data = Base64.decode(string(media, "data"), Base64.DEFAULT);
        if (data.length == 0 || (attachment.has("size") && attachment.get("size").getAsLong() != data.length))
            throw new Failure("MEDIA_UNAVAILABLE", "Attachment " + id + " has the wrong size");
        return new MmsPdu.Part(contentType.toLowerCase(Locale.ROOT), string(attachment, "name"), data);
    }

    private static String string(JsonObject object, String key) {
        return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsString() : null;
    }
}
