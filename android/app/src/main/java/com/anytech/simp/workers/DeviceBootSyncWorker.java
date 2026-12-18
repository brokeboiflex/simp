package com.anytech.simp.workers;

import android.content.Context;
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

import com.google.android.gms.tasks.Tasks;
import com.google.firebase.FirebaseApp;
import com.google.firebase.messaging.FirebaseMessaging;
import com.anytech.simp.ApiManager;
import com.anytech.simp.AppConstants;
import com.anytech.simp.BuildConfig;
import com.anytech.simp.SimpUtils;
import com.anytech.simp.core.CallbackRetry;
import com.anytech.simp.dtos.RegisterDeviceInputDTO;
import com.anytech.simp.dtos.RegisterDeviceResponseDTO;
import com.anytech.simp.helpers.SharedPreferenceHelper;
import com.anytech.simp.helpers.VersionTracker;

import java.io.IOException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import retrofit2.Response;

/** Syncs FCM token and app version after boot or app update once network connectivity is available. */
public class DeviceBootSyncWorker extends Worker {
    private static final String TAG = "DeviceBootSyncWorker";
    public static final String UNIQUE_WORK_NAME = "simp_boot_device_sync";
    /** Maximum total attempts is 6 (initial run 0 plus 5 retries: runAttemptCount >= 5 fails). */
    static final int MAX_RETRIES = 5;
    private static final long TOKEN_TIMEOUT_SECONDS = 15L;

    enum Outcome { SUCCESS, RETRY, FAILURE }

    public DeviceBootSyncWorker(@NonNull Context context, @NonNull WorkerParameters workerParams) {
        super(context, workerParams);
    }

    static boolean shouldRetry(int runAttemptCount) {
        return runAttemptCount < MAX_RETRIES;
    }

    static Outcome classifyHttpStatus(int statusCode, int runAttemptCount) {
        if (statusCode >= 200 && statusCode < 300) return Outcome.SUCCESS;
        if (statusCode >= 400 && statusCode < 500) return Outcome.FAILURE;
        return shouldRetry(runAttemptCount) ? Outcome.RETRY : Outcome.FAILURE;
    }

    @NonNull
    @Override
    public Result doWork() {
        Context ctx = getApplicationContext();
        if (!SimpUtils.isUserUnlocked(ctx)) {
            Log.w(TAG, "Skipping post-boot device sync while device is locked");
            return Result.success();
        }
        boolean gatewayEnabled = SharedPreferenceHelper.getSharedPreferenceBoolean(
                ctx,
                AppConstants.SHARED_PREFS_GATEWAY_ENABLED_KEY,
                false
        );
        String deviceId = SharedPreferenceHelper.getSharedPreferenceString(
                ctx,
                AppConstants.SHARED_PREFS_DEVICE_ID_KEY,
                ""
        );
        String apiKey = SharedPreferenceHelper.getSharedPreferenceString(
                ctx,
                AppConstants.SHARED_PREFS_API_KEY_KEY,
                ""
        );
        if (!gatewayEnabled || deviceId == null || deviceId.isEmpty() || apiKey == null || apiKey.isEmpty()) {
            return Result.success();
        }
        if (FirebaseApp.getApps(ctx).isEmpty()) {
            Log.d(TAG, "Firebase not initialized; skipping post-boot device sync");
            return Result.success();
        }

        String token;
        try {
            token = Tasks.await(FirebaseMessaging.getInstance().getToken(), TOKEN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return retryOrFail();
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            Log.w(TAG, "Failed to obtain FCM token during post-boot sync: " + e.getMessage());
            return retryOrFail();
        }
        if (token == null || token.isEmpty()) {
            Log.w(TAG, "Empty FCM token during post-boot sync");
            return retryOrFail();
        }

        RegisterDeviceInputDTO updateInput = new RegisterDeviceInputDTO();
        updateInput.setFcmToken(token);
        updateInput.setAppVersionCode(BuildConfig.VERSION_CODE);
        updateInput.setAppVersionName(BuildConfig.VERSION_NAME);

        try {
            Response<RegisterDeviceResponseDTO> response = ApiManager.getApiService(ctx)
                    .updateDevice(deviceId, apiKey, updateInput)
                    .execute();
            Outcome outcome = classifyHttpStatus(response.code(), getRunAttemptCount());
            if (outcome == Outcome.SUCCESS) {
                Log.d(TAG, "Device info synced successfully after boot");
                VersionTracker.updateStoredVersion(ctx);
                return Result.success();
            } else if (outcome == Outcome.RETRY) {
                Log.w(TAG, "Transient failure syncing device info after boot (HTTP " + response.code() + "); retrying");
                return Result.retry();
            } else {
                Log.e(TAG, "Failed to sync device info after boot (HTTP " + response.code() + ")");
                return Result.failure();
            }
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Error syncing device info after boot: " + e.getMessage());
            return retryOrFail();
        }
    }

    private Result retryOrFail() {
        return shouldRetry(getRunAttemptCount()) ? Result.retry() : Result.failure();
    }

    public static void enqueue(Context context) {
        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();

        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(DeviceBootSyncWorker.class)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, CallbackRetry.INITIAL_BACKOFF_MS, TimeUnit.MILLISECONDS)
                .addTag(UNIQUE_WORK_NAME)
                .build();

        WorkManager.getInstance(context.getApplicationContext())
                .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.REPLACE, request);
    }
}
