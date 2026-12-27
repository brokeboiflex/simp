package com.anytech.simp.workers;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.anytech.simp.AppConstants;
import com.anytech.simp.SimpUtils;
import com.anytech.simp.core.GatewayRuntime;
import com.anytech.simp.helpers.SharedPreferenceHelper;

import java.util.concurrent.TimeUnit;

/** Periodic safety net that revives an offline gateway runtime after process kills or OEM restrictions. */
public class GatewayWatchdogWorker extends Worker {
    private static final String TAG = "GatewayWatchdogWorker";
    public static final String UNIQUE_WORK_NAME = "simp_gateway_watchdog";
    static final long INTERVAL_MINUTES = 15L;

    public GatewayWatchdogWorker(@NonNull Context context, @NonNull WorkerParameters workerParams) {
        super(context, workerParams);
    }

    static boolean shouldRecover(boolean userUnlocked, boolean gatewayEnabled, String deviceId, String apiKey, boolean online) {
        return userUnlocked
                && gatewayEnabled
                && deviceId != null && !deviceId.isEmpty()
                && apiKey != null && !apiKey.isEmpty()
                && !online;
    }

    static boolean hasPendingFcmTokenToSync(boolean userUnlocked, String deviceId, String apiKey, String pendingFcmToken) {
        return userUnlocked
                && deviceId != null && !deviceId.isEmpty()
                && apiKey != null && !apiKey.isEmpty()
                && pendingFcmToken != null && !pendingFcmToken.isEmpty();
    }

    @NonNull
    @Override
    public Result doWork() {
        Context ctx = getApplicationContext();
        if (!SimpUtils.isUserUnlocked(ctx)) {
            Log.w(TAG, "Skipping watchdog check while device is locked");
            return Result.success();
        }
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
        if (hasPendingFcmTokenToSync(true, deviceId, apiKey, pendingToken)) {
            DeviceBootSyncWorker.enqueuePendingTokenIfNeeded(ctx);
        }
        boolean gatewayEnabled = SharedPreferenceHelper.getSharedPreferenceBoolean(
                ctx,
                AppConstants.SHARED_PREFS_GATEWAY_ENABLED_KEY,
                false
        );
        if (!gatewayEnabled || deviceId == null || deviceId.isEmpty() || apiKey == null || apiKey.isEmpty()) {
            return Result.success();
        }
        GatewayRuntime runtime = GatewayRuntime.get(ctx);
        if (shouldRecover(true, gatewayEnabled, deviceId, apiKey, runtime.isOnline())) {
            Log.i(TAG, "Gateway offline during watchdog check; attempting recovery");
            try {
                SimpUtils.startStickyNotificationService(ctx);
            } catch (IllegalStateException | SecurityException e) {
                Log.w(TAG, "Foreground service start deferred during watchdog check: " + e.getClass().getSimpleName());
            }
            runtime.connect();
        }
        return Result.success();
    }

    public static void schedule(Context context) {
        PeriodicWorkRequest request = new PeriodicWorkRequest.Builder(
                GatewayWatchdogWorker.class,
                INTERVAL_MINUTES,
                TimeUnit.MINUTES
        )
                .addTag(UNIQUE_WORK_NAME)
                .build();
        WorkManager.getInstance(context.getApplicationContext()).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
        );
    }

    public static void cancel(Context context) {
        WorkManager.getInstance(context.getApplicationContext()).cancelUniqueWork(UNIQUE_WORK_NAME);
    }
}
