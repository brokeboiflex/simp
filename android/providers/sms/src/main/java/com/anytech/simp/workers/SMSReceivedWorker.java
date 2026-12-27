package com.anytech.simp.workers;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.anytech.simp.ApiManager;
import com.anytech.simp.AppConstants;
import com.anytech.simp.core.CallbackRetry;
import com.anytech.simp.dtos.SMSDTO;
import com.anytech.simp.dtos.SMSForwardResponseDTO;
import com.anytech.simp.helpers.SharedPreferenceHelper;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import retrofit2.Call;
import retrofit2.Response;

public class SMSReceivedWorker extends Worker {
    private static final String TAG = "SMSReceivedWorker";
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    /** Keep inline WorkManager Data well under WorkManager's 10,240-byte hard ceiling; spill larger SMS payloads to no-backup files. */
    static final int INLINE_JSON_LIMIT_BYTES = 4096;
    private static final long STALE_PAYLOAD_FILE_AGE_MS = TimeUnit.DAYS.toMillis(7);
    private static final String PAYLOAD_DIR_NAME = "simp_inbound_sms";

    public static final String KEY_DEVICE_ID = "device_id";
    /** Legacy key retained strictly as a read-only fallback for work items queued prior to upgrade. */
    public static final String KEY_API_KEY = "api_key";
    public static final String KEY_SMS_DTO = "sms_dto";
    public static final String KEY_SMS_DTO_FILE = "sms_dto_file";

    public SMSReceivedWorker(@NonNull Context context, @NonNull WorkerParameters workerParams) {
        super(context, workerParams);
    }

    @NonNull
    @Override
    public Result doWork() {
        Context appContext = getApplicationContext();
        Data inputData = getInputData();
        String deviceId = inputData.getString(KEY_DEVICE_ID);
        if (deviceId == null || deviceId.isEmpty()) {
            deviceId = SharedPreferenceHelper.getSharedPreferenceString(
                    appContext, AppConstants.SHARED_PREFS_DEVICE_ID_KEY, "");
        }
        String apiKey = SharedPreferenceHelper.getSharedPreferenceString(
                appContext, AppConstants.SHARED_PREFS_API_KEY_KEY, "");
        if (apiKey == null || apiKey.isEmpty()) {
            apiKey = inputData.getString(KEY_API_KEY);
        }

        SMSDTO smsDTO = loadPayload(appContext, inputData);
        if (deviceId == null || deviceId.isEmpty() || apiKey == null || apiKey.isEmpty() || smsDTO == null) {
            Log.e(TAG, "Missing required parameters");
            deletePayloadFile(appContext, inputData);
            return Result.failure();
        }

        try {
            Call<SMSForwardResponseDTO> call = ApiManager.getApiService(appContext).sendReceivedSMS(deviceId, apiKey, smsDTO);
            Response<SMSForwardResponseDTO> response = call.execute();

            if (response.isSuccessful()) {
                Log.d(TAG, "Received SMS sent to server successfully");
                deletePayloadFile(appContext, inputData);
                return Result.success();
            } else if (CallbackRetry.isFinal(response.code())) {
                Log.e(TAG, "The server refused this device's key (HTTP " + response.code() + "); dropping the received SMS");
                deletePayloadFile(appContext, inputData);
                return Result.failure();
            } else {
                Log.e(TAG, "Failed to send received SMS to server. Response code: " + response.code());
                return retryOrGiveUp(appContext, inputData);
            }
        } catch (IOException e) {
            Log.e(TAG, "API call failed: " + e.getMessage());
            return retryOrGiveUp(appContext, inputData);
        }
    }

    /** Retries a transient failure until {@link CallbackRetry#MAX_RETRIES} retries, past the 24-hour command lifetime, are spent. */
    private Result retryOrGiveUp(Context appContext, Data inputData) {
        if (CallbackRetry.mayRetry(getRunAttemptCount())) return Result.retry();
        Log.e(TAG, "Maximum retry count reached for received SMS");
        deletePayloadFile(appContext, inputData);
        return Result.failure();
    }

    static File payloadDir(Context context) {
        Context appCtx = context != null && context.getApplicationContext() != null
                ? context.getApplicationContext()
                : context;
        File base = appCtx != null ? appCtx.getNoBackupFilesDir() : null;
        if (base == null && appCtx != null) {
            base = appCtx.getFilesDir();
        }
        if (base == null) {
            base = new File(System.getProperty("java.io.tmpdir", "/tmp"));
        }
        File dir = new File(base, PAYLOAD_DIR_NAME);
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    private static void pruneStalePayloadFiles(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        long cutoff = System.currentTimeMillis() - STALE_PAYLOAD_FILE_AGE_MS;
        for (File f : files) {
            long modified = f.lastModified();
            if (f.isFile() && modified > 0 && modified < cutoff) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    public static Data buildWorkInputData(Context context, String deviceId, SMSDTO smsDTO) throws IOException {
        if (smsDTO == null) {
            throw new IllegalArgumentException("smsDTO is required");
        }
        if (smsDTO.getSmsId() == null || smsDTO.getSmsId().trim().isEmpty()) {
            smsDTO.setSmsId(UUID.randomUUID().toString());
        }
        String json = GSON.toJson(smsDTO);
        byte[] utf8 = json.getBytes(StandardCharsets.UTF_8);
        if (utf8.length <= INLINE_JSON_LIMIT_BYTES) {
            return new Data.Builder()
                    .putString(KEY_DEVICE_ID, deviceId)
                    .putString(KEY_SMS_DTO, json)
                    .build();
        }

        File dir = payloadDir(context);
        pruneStalePayloadFiles(dir);
        String safePrefix = smsDTO.getSmsId().replaceAll("[^A-Za-z0-9_-]", "_");
        String fileName = safePrefix + "_" + UUID.randomUUID() + ".json";
        File target = new File(dir, fileName);
        File tmp = new File(dir, fileName + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(utf8);
            out.getFD().sync();
        }
        if (!tmp.renameTo(target)) {
            try (FileOutputStream out = new FileOutputStream(target)) {
                out.write(utf8);
                out.getFD().sync();
            } finally {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
        return new Data.Builder()
                .putString(KEY_DEVICE_ID, deviceId)
                .putString(KEY_SMS_DTO_FILE, fileName)
                .build();
    }

    public static SMSDTO loadPayload(Context context, Data inputData) {
        if (inputData == null) return null;
        String fileName = inputData.getString(KEY_SMS_DTO_FILE);
        if (fileName != null && !fileName.isEmpty()) {
            File file = new File(payloadDir(context), new File(fileName).getName());
            if (file.isFile()) {
                try (FileInputStream in = new FileInputStream(file);
                     ByteArrayOutputStream buf = new ByteArrayOutputStream()) {
                    byte[] chunk = new byte[4096];
                    int n;
                    while ((n = in.read(chunk)) != -1) {
                        buf.write(chunk, 0, n);
                    }
                    String json = new String(buf.toByteArray(), StandardCharsets.UTF_8);
                    return GSON.fromJson(json, SMSDTO.class);
                } catch (Exception e) {
                    Log.e(TAG, "Failed to read spilled inbound SMS payload: " + e.getMessage());
                }
            }
        }
        String inlineJson = inputData.getString(KEY_SMS_DTO);
        if (inlineJson == null) return null;
        try {
            return GSON.fromJson(inlineJson, SMSDTO.class);
        } catch (Exception e) {
            Log.e(TAG, "Failed to parse inline inbound SMS payload: " + e.getMessage());
            return null;
        }
    }

    public static void deletePayloadFile(Context context, Data inputData) {
        if (inputData == null) return;
        String fileName = inputData.getString(KEY_SMS_DTO_FILE);
        if (fileName == null || fileName.isEmpty()) return;
        File file = new File(payloadDir(context), new File(fileName).getName());
        if (file.exists()) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
    }

    public static void enqueueWork(Context context, String deviceId, SMSDTO smsDTO) {
        Data inputData;
        try {
            inputData = buildWorkInputData(context, deviceId, smsDTO);
        } catch (Exception e) {
            Log.e(TAG, "Failed to serialize inbound SMS for WorkManager: " + e.getMessage());
            return;
        }

        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();

        OneTimeWorkRequest workRequest = new OneTimeWorkRequest.Builder(SMSReceivedWorker.class)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, CallbackRetry.INITIAL_BACKOFF_MS, TimeUnit.MILLISECONDS)
                .setInputData(inputData)
                .addTag("sms_received")
                .build();

        String uniqueWorkName = "sms_received_" + System.currentTimeMillis() + "_" + UUID.randomUUID();
        WorkManager.getInstance(context)
                .beginUniqueWork(uniqueWorkName,
                        androidx.work.ExistingWorkPolicy.KEEP,
                        workRequest)
                .enqueue();

        Log.d(TAG, "Work enqueued for received SMS from: " + (smsDTO != null ? smsDTO.getSender() : ""));
    }

    public static void enqueueWork(Context context, String deviceId, String apiKey, SMSDTO smsDTO) {
        enqueueWork(context, deviceId, smsDTO);
    }
}
