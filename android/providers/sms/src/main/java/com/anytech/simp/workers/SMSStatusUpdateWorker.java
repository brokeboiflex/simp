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
import com.anytech.simp.ApiManager;
import com.anytech.simp.core.CallbackRetry;
import com.anytech.simp.dtos.SMSDTO;
import com.anytech.simp.dtos.SMSForwardResponseDTO;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

import retrofit2.Call;
import retrofit2.Response;

public class SMSStatusUpdateWorker extends Worker {
    private static final String TAG = "SMSStatusUpdateWorker";

    public static final String KEY_DEVICE_ID = "device_id";
    public static final String KEY_API_KEY = "api_key";
    public static final String KEY_SMS_DTO = "sms_dto";

    public SMSStatusUpdateWorker(@NonNull Context context, @NonNull WorkerParameters workerParams) {
        super(context, workerParams);
    }

    @NonNull
    @Override
    public Result doWork() {
        String deviceId = getInputData().getString(KEY_DEVICE_ID);
        String apiKey = getInputData().getString(KEY_API_KEY);
        String smsDtoJson = getInputData().getString(KEY_SMS_DTO);

        if (deviceId == null || apiKey == null || smsDtoJson == null) {
            Log.e(TAG, "Missing required parameters");
            return Result.failure();
        }

        SMSDTO smsDTO = new Gson().fromJson(smsDtoJson, SMSDTO.class);

        try {
            Call<SMSForwardResponseDTO> call = ApiManager.getApiService(getApplicationContext()).updateSMSStatus(deviceId, apiKey, smsDTO);
            Response<SMSForwardResponseDTO> response = call.execute();

            if (response.isSuccessful()) {
                Log.d(TAG, "SMS status updated successfully - ID: " + smsDTO.getSmsId() + ", Status: " + smsDTO.getStatus());
                return Result.success();
            } else if (CallbackRetry.isFinal(response.code())) {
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

    public static void enqueueWork(Context context, String deviceId, String apiKey, SMSDTO smsDTO) {
        Data inputData = new Data.Builder()
                .putString(KEY_DEVICE_ID, deviceId)
                .putString(KEY_API_KEY, apiKey)
                .putString(KEY_SMS_DTO, new Gson().toJson(smsDTO))
                .build();

        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();

        OneTimeWorkRequest workRequest = new OneTimeWorkRequest.Builder(SMSStatusUpdateWorker.class)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, CallbackRetry.INITIAL_BACKOFF_MS, TimeUnit.MILLISECONDS)
                .setInputData(inputData)
                .build();

        String uniqueWorkName = "sms_status_" + smsDTO.getStatus() + "_" + System.currentTimeMillis();
        WorkManager.getInstance(context)
                .beginUniqueWork(uniqueWorkName,
                        androidx.work.ExistingWorkPolicy.REPLACE,
                        workRequest)
                .enqueue();

        Log.d(TAG, "Work enqueued for SMS status update - ID: " + smsDTO.getSmsId());
    }
}
