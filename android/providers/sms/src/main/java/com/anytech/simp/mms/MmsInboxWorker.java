package com.anytech.simp.mms;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import com.google.gson.JsonObject;
import com.anytech.simp.ApiManager;
import com.anytech.simp.AppConstants;
import com.anytech.simp.core.CallbackRetry;
import com.anytech.simp.helpers.SharedPreferenceHelper;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import retrofit2.Response;

/** Forwards downloaded inbox MMS newer than the marker, oldest first, through receive-sms. */
public class MmsInboxWorker extends Worker {
    private static final String TAG = "SIMP-MMS";
    // A notification the default SMS app has not downloaded within this time is skipped.
    private static final long DOWNLOAD_WAIT_SECONDS = 600;

    public MmsInboxWorker(@NonNull Context context, @NonNull WorkerParameters params) { super(context, params); }

    // Scans of every schedule share one marker; the lock keeps two from forwarding the same MMS.
    private static final Object SCAN = new Object();

    /**
     * One scan per name; a newer request with the same name replaces a pending one, so each
     * push gets its own timers instead of queueing behind older, possibly stalled scans.
     */
    public static void enqueue(Context context, String name, long delaySeconds) {
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(MmsInboxWorker.class)
            .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
            .setConstraints(new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag("mms_inbox")
            .build();
        WorkManager.getInstance(context).enqueueUniqueWork("mms_scan_" + name, ExistingWorkPolicy.REPLACE, request);
    }

    /** The default SMS app downloads the MMS after its push; scan a few times while it does. */
    static void afterPush(Context context) { enqueue(context, "15", 15); enqueue(context, "60", 60); enqueue(context, "240", 240); }

    @NonNull @Override public Result doWork() { synchronized (SCAN) { return scan(); } }

    private Result scan() {
        Context context = getApplicationContext();
        String deviceId = SharedPreferenceHelper.getSharedPreferenceString(context, AppConstants.SHARED_PREFS_DEVICE_ID_KEY, "");
        String apiKey = SharedPreferenceHelper.getSharedPreferenceString(context, AppConstants.SHARED_PREFS_API_KEY_KEY, "");
        boolean receive = SharedPreferenceHelper.getSharedPreferenceBoolean(context, AppConstants.SHARED_PREFS_RECEIVE_SMS_ENABLED_KEY, true);
        if (deviceId.isEmpty() || apiKey.isEmpty() || !receive) return Result.success();
        if (context.checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) { Log.w(TAG, "READ_SMS is not granted; inbound MMS are not forwarded"); return Result.success(); }
        MmsInbox.startForwarding(context);
        String[] columns = {"_id", "m_type", "date", "sub", "sub_cs"};
        try (Cursor row = context.getContentResolver().query(MmsInbox.MMS, columns, "_id > ? AND msg_box = " + MmsInbox.INBOX,
                new String[]{String.valueOf(MmsInbox.lastForwarded(context))}, "_id ASC")) {
            while (row != null && row.moveToNext()) {
                long id = row.getLong(0), date = row.getLong(2);
                int type = row.getInt(1);
                if (type == MmsInbox.NOTIFICATION_IND) {
                    if (System.currentTimeMillis() / 1000 - date < DOWNLOAD_WAIT_SECONDS) { enqueue(context, "download", 60); return Result.success(); }
                    Log.w(TAG, "MMS " + id + " was never downloaded by the default SMS app; skipping it");
                    MmsInbox.markForwarded(context, id);
                    continue;
                }
                if (type != MmsInbox.RETRIEVE_CONF) { MmsInbox.markForwarded(context, id); continue; }
                JsonObject body = MmsInbox.read(context, deviceId, id, date, row.getString(3), row.isNull(4) ? 0 : row.getInt(4));
                Response<JsonObject> response = ApiManager.getApiService(context).sendReceivedMms(deviceId, apiKey, body).execute();
                int code = response.code();
                if (!response.isSuccessful() && CallbackRetry.isFinal(code)) {
                    Log.e(TAG, "The server refused this device's key (HTTP " + code + "); stopping MMS forwarding");
                    return Result.failure();
                }
                if (!response.isSuccessful() && (code < 400 || code >= 500 || code == 408 || code == 429)) {
                    return retryOrGiveUp();
                }
                if (!response.isSuccessful()) Log.e(TAG, "The server rejected MMS " + id + " with HTTP " + code + "; skipping it");
                MmsInbox.markForwarded(context, id);
            }
        } catch (IOException e) {
            Log.w(TAG, "Forwarding MMS failed: " + e.getMessage());
            return retryOrGiveUp();
        }
        return Result.success();
    }

    private Result retryOrGiveUp() {
        if (CallbackRetry.mayRetry(getRunAttemptCount())) return Result.retry();
        Log.e(TAG, "Maximum retry count reached for forwarding inbound MMS");
        return Result.failure();
    }
}
