package com.anytech.simp.workers;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.work.Data;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.anytech.simp.ApiManager;
import com.anytech.simp.AppConstants;
import com.anytech.simp.core.CallbackRetry;
import com.anytech.simp.dtos.SMSDTO;
import com.anytech.simp.dtos.SMSForwardResponseDTO;
import com.anytech.simp.helpers.InflightSmsTracker;
import com.anytech.simp.helpers.SharedPreferenceHelper;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import retrofit2.Call;
import retrofit2.Response;

public class SMSStatusUpdateWorker extends Worker {
    private static final String TAG = "SMSStatusUpdateWorker";
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final int MAX_STATUS_ERROR_MESSAGE_CHARS = 2048;

    private static String serializeStatusDto(SMSDTO smsDTO) {
        if (smsDTO != null && smsDTO.getErrorMessage() != null
                && smsDTO.getErrorMessage().length() > MAX_STATUS_ERROR_MESSAGE_CHARS) {
            smsDTO.setErrorMessage(smsDTO.getErrorMessage().substring(0, MAX_STATUS_ERROR_MESSAGE_CHARS));
        }
        return GSON.toJson(smsDTO);
    }

    public static final String KEY_DEVICE_ID = "device_id";
    /** Legacy key retained strictly as a read-only fallback for work items queued prior to upgrade. */
    public static final String KEY_API_KEY = "api_key";
    public static final String KEY_SMS_DTO = "sms_dto";

    public SMSStatusUpdateWorker(@NonNull Context context, @NonNull WorkerParameters workerParams) {
        super(context, workerParams);
    }

    @NonNull
    @Override
    public Result doWork() {
        Context appContext = getApplicationContext();
        String deviceId = getInputData().getString(KEY_DEVICE_ID);
        if (deviceId == null || deviceId.isEmpty()) {
            deviceId = SharedPreferenceHelper.getSharedPreferenceString(
                    appContext, AppConstants.SHARED_PREFS_DEVICE_ID_KEY, "");
        }
        String apiKey = SharedPreferenceHelper.getSharedPreferenceString(
                appContext, AppConstants.SHARED_PREFS_API_KEY_KEY, "");
        if (apiKey == null || apiKey.isEmpty()) {
            apiKey = getInputData().getString(KEY_API_KEY);
        }
        String smsDtoJson = getInputData().getString(KEY_SMS_DTO);

        if (deviceId == null || deviceId.isEmpty() || apiKey == null || apiKey.isEmpty() || smsDtoJson == null) {
            Log.e(TAG, "Missing required parameters");
            return Result.failure();
        }

        SMSDTO smsDTO = new Gson().fromJson(smsDtoJson, SMSDTO.class);

        try {
            Call<SMSForwardResponseDTO> call = ApiManager.getApiService(getApplicationContext()).updateSMSStatus(deviceId, apiKey, smsDTO);
            Response<SMSForwardResponseDTO> response = call.execute();

            if (response.isSuccessful()) {
                InflightSmsTracker.acknowledgeServerSynced(appContext, smsDTO.getSmsId(), smsDTO.getStatus());
                Log.d(TAG, "SMS status updated successfully - ID: " + smsDTO.getSmsId() + ", Status: " + smsDTO.getStatus());
                return Result.success();
            } else if (CallbackRetry.isFinal(response.code())) {
                InflightSmsTracker.acknowledgeServerSynced(appContext, smsDTO.getSmsId(), smsDTO.getStatus());
                Log.e(TAG, "The server refused this device's key (HTTP " + response.code() + "); dropping the SMS status update");
                return Result.failure();
            } else {
                Log.e(TAG, "Failed to update SMS status. Response code: " + response.code());
                return retryOrGiveUp();
            }
        } catch (IOException e) {
            Log.e(TAG, "API call failed: " + e.getMessage());
            return retryOrGiveUp();
        }
    }

    /** Retries a transient failure until {@link CallbackRetry#MAX_RETRIES} retries, past the 24-hour command lifetime, are spent. */
    private Result retryOrGiveUp() {
        if (CallbackRetry.mayRetry(getRunAttemptCount())) return Result.retry();
        Log.e(TAG, "Maximum retry count reached for SMS status update");
        return Result.failure();
    }

    public static void enqueueWork(Context context, String deviceId, SMSDTO smsDTO) {
        Data inputData = new Data.Builder()
                .putString(KEY_DEVICE_ID, deviceId)
                .putString(KEY_SMS_DTO, serializeStatusDto(smsDTO))
                .build();

        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();

        OneTimeWorkRequest workRequest = new OneTimeWorkRequest.Builder(SMSStatusUpdateWorker.class)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, CallbackRetry.INITIAL_BACKOFF_MS, TimeUnit.MILLISECONDS)
                .setInputData(inputData)
                .build();

        String safeSmsId = smsDTO != null && smsDTO.getSmsId() != null ? smsDTO.getSmsId() : "unknown";
        String safeStatus = smsDTO != null && smsDTO.getStatus() != null ? smsDTO.getStatus() : "UNKNOWN";
        String uniqueWorkName = "sms_status_" + safeSmsId + "_" + safeStatus + "_" + UUID.randomUUID();
        WorkManager.getInstance(context)
                .beginUniqueWork(uniqueWorkName,
                        androidx.work.ExistingWorkPolicy.KEEP,
                        workRequest)
                .enqueue();

        Log.d(TAG, "Work enqueued for SMS status update - ID: " + safeSmsId);
    }

    public static void enqueueRecoveryWork(Context context, String deviceId, SMSDTO smsDTO) {
        Data inputData = new Data.Builder()
                .putString(KEY_DEVICE_ID, deviceId)
                .putString(KEY_SMS_DTO, serializeStatusDto(smsDTO))
                .build();

        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();

        OneTimeWorkRequest workRequest = new OneTimeWorkRequest.Builder(SMSStatusUpdateWorker.class)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, CallbackRetry.INITIAL_BACKOFF_MS, TimeUnit.MILLISECONDS)
                .setInputData(inputData)
                .build();

        String safeSmsId = smsDTO != null && smsDTO.getSmsId() != null ? smsDTO.getSmsId() : "unknown";
        String safeStatus = smsDTO != null && smsDTO.getStatus() != null ? smsDTO.getStatus() : "UNKNOWN";
        String uniqueWorkName = "sms_status_recover_" + safeSmsId + "_" + safeStatus;
        WorkManager.getInstance(context)
                .beginUniqueWork(uniqueWorkName,
                        androidx.work.ExistingWorkPolicy.KEEP,
                        workRequest)
                .enqueue();

        Log.d(TAG, "Recovery work enqueued for SMS status update - ID: " + safeSmsId + ", Status: " + safeStatus);
    }

    public static void enqueueWork(Context context, String deviceId, String apiKey, SMSDTO smsDTO) {
        enqueueWork(context, deviceId, smsDTO);
    }
}
