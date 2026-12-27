package com.anytech.simp.workers;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.Data;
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

/** Syncs FCM token and app version after boot, app update, or FCM token rotation once network connectivity is available. */
public class DeviceBootSyncWorker extends Worker {
    private static final String TAG = "DeviceBootSyncWorker";
    public static final String UNIQUE_WORK_NAME = "simp_boot_device_sync";
    public static final String TOKEN_REFRESH_WORK_NAME = "simp_fcm_token_sync";
    public static final String KEY_TOKEN_REFRESH = "token_refresh";
    public static final String KEY_FCM_TOKEN = "fcm_token";
    /** Retries after the initial run (runAttemptCount 0..MAX_RETRIES-1 retry; runAttemptCount >= MAX_RETRIES fails, spanning > 24 hours). */
    static final int MAX_RETRIES = CallbackRetry.MAX_RETRIES;
    private static final long TOKEN_TIMEOUT_SECONDS = 15L;

    enum Outcome { SUCCESS, RETRY, FAILURE }

    public DeviceBootSyncWorker(@NonNull Context context, @NonNull WorkerParameters workerParams) {
        super(context, workerParams);
    }

    static boolean shouldRetry(int runAttemptCount) {
        return runAttemptCount < MAX_RETRIES;
    }

    static boolean isTransientHttpStatus(int statusCode) {
        return statusCode == 408 || statusCode == 429 || statusCode >= 500;
    }

    static Outcome classifyHttpStatus(int statusCode, int runAttemptCount) {
        if (statusCode >= 200 && statusCode < 300) return Outcome.SUCCESS;
        if (isTransientHttpStatus(statusCode)) {
            return shouldRetry(runAttemptCount) ? Outcome.RETRY : Outcome.FAILURE;
        }
        return Outcome.FAILURE;
    }

    static boolean shouldSync(
            boolean gatewayEnabled,
            boolean isTokenRefresh,
            String pendingToken,
            String inputToken,
            String deviceId,
            String apiKey
    ) {
        if (deviceId == null || deviceId.isEmpty() || apiKey == null || apiKey.isEmpty()) {
            return false;
        }
        boolean hasTokenRefresh = isTokenRefresh
                || (pendingToken != null && !pendingToken.isEmpty())
                || (inputToken != null && !inputToken.isEmpty());
        return gatewayEnabled || hasTokenRefresh;
    }

    static String selectEffectiveToken(String liveToken, String pendingPrefToken, String inputDataToken) {
        if (liveToken != null && !liveToken.isEmpty()) return liveToken;
        if (pendingPrefToken != null && !pendingPrefToken.isEmpty()) return pendingPrefToken;
        if (inputDataToken != null && !inputDataToken.isEmpty()) return inputDataToken;
        return null;
    }

    static boolean shouldClearPendingToken(int statusCode) {
        return (statusCode >= 200 && statusCode < 300)
                || (statusCode >= 400 && statusCode < 500 && !isTransientHttpStatus(statusCode));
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
        String pendingToken = SharedPreferenceHelper.getSharedPreferenceString(
                ctx,
                AppConstants.SHARED_PREFS_PENDING_FCM_TOKEN_KEY,
                ""
        );
        boolean isTokenRefresh = getInputData().getBoolean(KEY_TOKEN_REFRESH, false);
        String inputToken = getInputData().getString(KEY_FCM_TOKEN);
        if (!shouldSync(gatewayEnabled, isTokenRefresh, pendingToken, inputToken, deviceId, apiKey)) {
            return Result.success();
        }

        boolean firebaseReady = !FirebaseApp.getApps(ctx).isEmpty();
        boolean hasFallbackToken = (pendingToken != null && !pendingToken.isEmpty())
                || (inputToken != null && !inputToken.isEmpty());
        if (!firebaseReady && !hasFallbackToken) {
            Log.d(TAG, "Firebase not initialized; skipping post-boot device sync");
            return Result.success();
        }

        String liveToken = null;
        if (firebaseReady) {
            try {
                liveToken = Tasks.await(
                        FirebaseMessaging.getInstance().getToken(),
                        TOKEN_TIMEOUT_SECONDS,
                        TimeUnit.SECONDS
                );
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return retryOrFail();
            } catch (ExecutionException | TimeoutException | RuntimeException e) {
                Log.w(TAG, "Failed to obtain live FCM token during sync: " + e.getMessage());
            }
        }

        String token = selectEffectiveToken(liveToken, pendingToken, inputToken);
        if (token == null || token.isEmpty()) {
            Log.w(TAG, "Empty FCM token during device sync");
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
            int code = response.code();
            Outcome outcome = classifyHttpStatus(code, getRunAttemptCount());
            if (shouldClearPendingToken(code)) {
                clearPendingTokenIfNotSuperseded(ctx, token, pendingToken);
            }
            if (outcome == Outcome.SUCCESS) {
                Log.d(TAG, "Device info synced successfully");
                VersionTracker.updateStoredVersion(ctx);
                return Result.success();
            } else if (outcome == Outcome.RETRY) {
                Log.w(TAG, "Transient failure syncing device info (HTTP " + code + "); retrying");
                return Result.retry();
            } else {
                Log.e(TAG, "Failed to sync device info (HTTP " + code + ")");
                return Result.failure();
            }
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Error syncing device info: " + e.getMessage());
            return retryOrFail();
        }
    }

    private static void clearPendingTokenIfNotSuperseded(Context ctx, String syncedToken, String initialPending) {
        String latestPending = SharedPreferenceHelper.getSharedPreferenceString(
                ctx,
                AppConstants.SHARED_PREFS_PENDING_FCM_TOKEN_KEY,
                ""
        );
        if (latestPending == null
                || latestPending.isEmpty()
                || latestPending.equals(syncedToken)
                || latestPending.equals(initialPending)) {
            SharedPreferenceHelper.clearSharedPreference(ctx, AppConstants.SHARED_PREFS_PENDING_FCM_TOKEN_KEY);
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

    public static void enqueueTokenRefresh(Context context, String token) {
        WorkManager.getInstance(context.getApplicationContext())
                .enqueueUniqueWork(
                        TOKEN_REFRESH_WORK_NAME,
                        ExistingWorkPolicy.REPLACE,
                        buildTokenRefreshRequest(token)
                );
    }

    public static void enqueuePendingTokenIfNeeded(Context context) {
        Context appContext = context.getApplicationContext();
        if (!SimpUtils.isUserUnlocked(appContext)) {
            return;
        }
        String pendingToken = SharedPreferenceHelper.getSharedPreferenceString(
                appContext,
                AppConstants.SHARED_PREFS_PENDING_FCM_TOKEN_KEY,
                ""
        );
        if (pendingToken == null || pendingToken.isEmpty()) {
            return;
        }
        WorkManager.getInstance(appContext)
                .enqueueUniqueWork(
                        TOKEN_REFRESH_WORK_NAME,
                        ExistingWorkPolicy.KEEP,
                        buildTokenRefreshRequest(pendingToken)
                );
    }

    private static OneTimeWorkRequest buildTokenRefreshRequest(String token) {
        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();

        Data input = new Data.Builder()
                .putBoolean(KEY_TOKEN_REFRESH, true)
                .putString(KEY_FCM_TOKEN, token != null ? token : "")
                .build();

        return new OneTimeWorkRequest.Builder(DeviceBootSyncWorker.class)
                .setConstraints(constraints)
                .setInputData(input)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, CallbackRetry.INITIAL_BACKOFF_MS, TimeUnit.MILLISECONDS)
                .addTag(TOKEN_REFRESH_WORK_NAME)
                .build();
    }
}
