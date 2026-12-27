package com.anytech.simp.mms;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.telephony.SmsManager;
import android.util.Base64;
import android.util.Log;
import androidx.core.content.FileProvider;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.anytech.simp.ApiManager;
import com.anytech.simp.AppConstants;
import com.anytech.simp.dtos.ApiResponse;
import com.anytech.simp.helpers.InflightSmsTracker;
import com.anytech.simp.helpers.SMSHelper;
import com.anytech.simp.helpers.SharedPreferenceHelper;
import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Executes `mms.send` (spec/modules/sms/README.md, MMS). */
public final class MmsSender {
    private static final Pattern SAFE_SMS_ID = Pattern.compile("^[A-Za-z0-9_-]{1,128}$");
    static final int MAX_ATTACHMENT_BYTES = 5 * 1024 * 1024;
    // 5 MiB binary encoded as base64 is ~6.67M chars; 8 MiB char cap allows whitespace while blocking OOM.
    static final int MAX_BASE64_CHARS = 8 * 1024 * 1024;
    static final long STALE_PDU_MAX_AGE_MS = 60L * 60L * 1000L;

    private MmsSender() {}

    static final class Failure extends IllegalStateException {
        final String code;
        Failure(String code, String message) { super(message); this.code = code; }
    }

    static boolean isValidSmsId(String smsId) {
        return smsId != null && SAFE_SMS_ID.matcher(smsId).matches();
    }

    public static void sweepStalePduFiles(Context context) {
        if (context == null) return;
        sweepStalePduFiles(context.getCacheDir(), System.currentTimeMillis());
    }

    static int sweepStalePduFiles(File cacheDir, long nowMs) {
        if (cacheDir == null) return 0;
        File directory = new File(cacheDir, "mms");
        File[] files = directory.listFiles();
        if (files == null) return 0;
        int removed = 0;
        for (File f : files) {
            if (f != null && f.isFile() && f.getName().endsWith(".pdu")) {
                if (nowMs - f.lastModified() > STALE_PDU_MAX_AGE_MS && f.delete()) {
                    removed++;
                }
            }
        }
        return removed;
    }

    /** Submits one MMS; the carrier's answer arrives later in {@link MmsSentReceiver}. */
    public static void send(Context context, JsonObject params, int subscription) {
        String smsId = string(params, "smsId"), batchId = string(params, "smsBatchId");
        File pduFile = null;
        boolean submittedToSystem = false;
        try {
            JsonArray recipients = params.has("recipients") && params.get("recipients").isJsonArray() ? params.getAsJsonArray("recipients") : new JsonArray();
            if (!isValidSmsId(smsId) || recipients.size() != 1) {
                throw new Failure("INVALID_COMMAND", "mms.send needs a valid smsId (^[A-Za-z0-9_-]{1,128}$) and exactly one recipient");
            }
            JsonArray attachments = params.has("attachments") && params.get("attachments").isJsonArray() ? params.getAsJsonArray("attachments") : new JsonArray();
            if (attachments.size() == 0) throw new Failure("INVALID_COMMAND", "mms.send needs at least one attachment");

            SmsManager manager = subscription == -1 ? SmsManager.getDefault() : SmsManager.getSmsManagerForSubscriptionId(subscription);
            Bundle carrier = manager.getCarrierConfigValues();
            if (carrier != null && !carrier.getBoolean(SmsManager.MMS_CONFIG_MMS_ENABLED, true))
                throw new Failure("MMS_DISABLED", "This carrier has MMS disabled for the SIM");

            List<MmsPdu.Part> parts = new ArrayList<>();
            long totalAttachmentBytes = 0L;
            for (JsonElement item : attachments) {
                MmsPdu.Part part = download(context, item.getAsJsonObject());
                totalAttachmentBytes += part.data.length;
                if (totalAttachmentBytes > MAX_ATTACHMENT_BYTES) {
                    throw new Failure("MMS_TOO_LARGE", "MMS attachments exceed 5 MiB limit");
                }
                parts.add(part);
            }
            String transaction = "T" + smsId.replace("-", ""), recipient = recipients.get(0).getAsString();
            String subject = string(params, "subject"), message = string(params, "message");
            int limit = carrier == null ? 0 : carrier.getInt(SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE, 0);
            byte[] pdu = MmsImages.fit(parts, limit, fitted -> MmsPdu.sendRequest(transaction, recipient, subject, message, fitted));
            if (limit > 0 && pdu.length > limit)
                throw new Failure("MMS_TOO_LARGE", "The MMS is " + pdu.length + " bytes even with images shrunk; this carrier accepts at most " + limit);

            File directory = new File(context.getCacheDir(), "mms");
            if (!directory.isDirectory() && !directory.mkdirs()) throw new Failure("SENDING_EXCEPTION", "Cannot create the MMS cache directory");
            File file = new File(directory, smsId + ".pdu");
            pduFile = file;
            try (FileOutputStream out = new FileOutputStream(file)) { out.write(pdu); }
            Uri uri = FileProvider.getUriForFile(context, context.getPackageName() + ".mms", file);
            Intent sent = new Intent(context, MmsSentReceiver.class).setAction(MmsSentReceiver.ACTION)
                .putExtra(MmsSentReceiver.EXTRA_SMS_ID, smsId).putExtra(MmsSentReceiver.EXTRA_BATCH_ID, batchId)
                .putExtra(MmsSentReceiver.EXTRA_FILE, file.getAbsolutePath());
            // Mutable: Android adds the carrier's m-send-conf as SmsManager.EXTRA_MMS_DATA.
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_ONE_SHOT
                    | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            InflightSmsTracker.recordMmsSubmitted(context, smsId, batchId);
            manager.sendMultimediaMessage(context, uri, null, null, PendingIntent.getBroadcast(context, smsId.hashCode(), sent, flags));
            submittedToSystem = true;
        } catch (Failure failure) {
            if (isValidSmsId(smsId)) {
                SMSHelper.reportError(context, smsId, batchId, failure.code, failure.getMessage());
            }
            throw failure;
        } catch (Exception error) {
            String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            if (isValidSmsId(smsId)) {
                SMSHelper.reportError(context, smsId, batchId, "SENDING_EXCEPTION", message);
            }
            throw new IllegalStateException(message, error);
        } finally {
            if (!submittedToSystem && pduFile != null && pduFile.exists() && !pduFile.delete()) {
                Log.w("SIMP-MMS", "Could not delete failed PDU file: " + pduFile.getName());
            }
        }
    }

    static byte[] decodeBoundedMediaData(String id, String encodedBase64, Long expectedSize) {
        if (encodedBase64 == null || encodedBase64.isEmpty()) {
            throw new Failure("MEDIA_UNAVAILABLE", "Attachment " + id + " is missing base64 data");
        }
        if (encodedBase64.length() > MAX_BASE64_CHARS) {
            throw new Failure("MMS_TOO_LARGE", "Attachment " + id + " exceeds 5 MiB limit");
        }
        if (expectedSize != null && (expectedSize <= 0L || expectedSize > MAX_ATTACHMENT_BYTES)) {
            throw new Failure("MMS_TOO_LARGE", "Attachment " + id + " has invalid or oversized declared size");
        }
        final byte[] data;
        try {
            data = Base64.decode(encodedBase64, Base64.DEFAULT);
        } catch (IllegalArgumentException badB64) {
            throw new Failure("MEDIA_UNAVAILABLE", "Attachment " + id + " has malformed base64 data");
        }
        if (data == null || data.length == 0 || data.length > MAX_ATTACHMENT_BYTES) {
            throw new Failure(
                data != null && data.length > MAX_ATTACHMENT_BYTES ? "MMS_TOO_LARGE" : "MEDIA_UNAVAILABLE",
                "Attachment " + id + " size is invalid or exceeds 5 MiB"
            );
        }
        if (expectedSize != null && expectedSize != data.length) {
            throw new Failure("MEDIA_UNAVAILABLE", "Attachment " + id + " has the wrong size");
        }
        return data;
    }

    private static MmsPdu.Part download(Context context, JsonObject attachment) throws Exception {
        String id = string(attachment, "id"), contentType = string(attachment, "contentType");
        if (id == null || contentType == null) throw new Failure("INVALID_COMMAND", "Attachment needs an id and contentType");
        Long expectedSize = attachment.has("size") && !attachment.get("size").isJsonNull() ? attachment.get("size").getAsLong() : null;
        if (expectedSize != null && (expectedSize <= 0L || expectedSize > MAX_ATTACHMENT_BYTES)) {
            throw new Failure("MMS_TOO_LARGE", "Attachment " + id + " exceeds 5 MiB limit");
        }
        String deviceId = SharedPreferenceHelper.getSharedPreferenceString(context, AppConstants.SHARED_PREFS_DEVICE_ID_KEY, "");
        String apiKey = SharedPreferenceHelper.getSharedPreferenceString(context, AppConstants.SHARED_PREFS_API_KEY_KEY, "");
        retrofit2.Response<ApiResponse<JsonObject>> response = ApiManager.getApiService(context).getMedia(deviceId, id, apiKey).execute();
        if (!response.isSuccessful() || response.body() == null || response.body().data == null)
            throw new Failure("MEDIA_UNAVAILABLE", "Could not download attachment " + id + " (HTTP " + response.code() + ")");
        JsonObject media = response.body().data;
        byte[] data = decodeBoundedMediaData(id, string(media, "data"), expectedSize);
        return new MmsPdu.Part(contentType.toLowerCase(Locale.ROOT), string(attachment, "name"), data);
    }

    private static String string(JsonObject object, String key) {
        return object != null && object.has(key) && !object.get(key).isJsonNull() && object.get(key).isJsonPrimitive()
                ? object.get(key).getAsString()
                : null;
    }
}
