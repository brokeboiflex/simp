package com.anytech.simp.receivers;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.anytech.simp.AppConstants;
import com.anytech.simp.SimpUtils;
import com.anytech.simp.core.GatewayRuntime;
import com.anytech.simp.helpers.SharedPreferenceHelper;
import com.anytech.simp.workers.DeviceBootSyncWorker;
import com.anytech.simp.workers.GatewayWatchdogWorker;

public class BootCompletedReceiver extends BroadcastReceiver {
    private static final String TAG = "BootCompletedReceiver";
    public static final String ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON";

    public static boolean isHandledAction(String action) {
        return Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                || ACTION_QUICKBOOT_POWERON.equals(action);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (!isHandledAction(action)) {
            return;
        }
        if (!SimpUtils.isUserUnlocked(context)) {
            Log.w(TAG, "Ignoring " + action + " while device is locked");
            return;
        }

        boolean gatewayEnabled = SharedPreferenceHelper.getSharedPreferenceBoolean(
                context,
                AppConstants.SHARED_PREFS_GATEWAY_ENABLED_KEY,
                false
        );
        if (!gatewayEnabled) {
            Log.i(TAG, "Gateway disabled, skipping startup for " + action);
            return;
        }

        boolean stickyNotificationEnabled = SharedPreferenceHelper.getSharedPreferenceBoolean(
                context,
                AppConstants.SHARED_PREFS_STICKY_NOTIFICATION_ENABLED_KEY,
                true
        );

        if (stickyNotificationEnabled) {
            Log.i(TAG, "Starting sticky notification service after " + action);
            try {
                SimpUtils.startStickyNotificationService(context);
            } catch (IllegalStateException | SecurityException e) {
                Log.w(TAG, "Foreground service start blocked after " + action + "; connecting runtime directly", e);
                GatewayRuntime.get(context).connect();
            }
        } else {
            Log.i(TAG, "Sticky notification disabled; connecting gateway runtime directly after " + action);
            GatewayRuntime.get(context).connect();
        }

        GatewayWatchdogWorker.schedule(context);

        String deviceId = SharedPreferenceHelper.getSharedPreferenceString(
                context,
                AppConstants.SHARED_PREFS_DEVICE_ID_KEY,
                ""
        );
        String apiKey = SharedPreferenceHelper.getSharedPreferenceString(
                context,
                AppConstants.SHARED_PREFS_API_KEY_KEY,
                ""
        );
        if (deviceId != null && !deviceId.isEmpty() && apiKey != null && !apiKey.isEmpty()) {
            DeviceBootSyncWorker.enqueue(context);
        }
    }
}
