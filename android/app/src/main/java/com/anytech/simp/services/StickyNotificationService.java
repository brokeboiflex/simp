package com.anytech.simp.services;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import com.anytech.simp.AppConstants;
import com.anytech.simp.R;
import com.anytech.simp.SimpUtils;
import com.anytech.simp.activities.MainActivity;
import com.anytech.simp.core.GatewayRuntime;
import com.anytech.simp.helpers.SharedPreferenceHelper;
import com.anytech.simp.workers.GatewayWatchdogWorker;

public class StickyNotificationService extends Service {

    private static final String TAG = "StickyNotificationService";
    private static final int NOTIFICATION_ID = 1;

    @Override
    public IBinder onBind(Intent intent) {
        Log.i(TAG, "Service onBind " + (intent == null ? null : intent.getAction()));
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        startForeground(NOTIFICATION_ID, createNotification());
        Log.i(TAG, "Service Started");

        if (!shouldRun()) {
            Log.i(TAG, "Gateway or sticky notification disabled; stopping service");
            stopSelf();
            return;
        }
        GatewayRuntime.get(this).connect();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Log.i(TAG, "Received start id " + startId + ": " + intent);
        startForeground(NOTIFICATION_ID, createNotification());
        if (!shouldRun()) {
            Log.i(TAG, "Gateway or sticky notification disabled; stopping service");
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        GatewayRuntime.get(this).connect();
        GatewayWatchdogWorker.schedule(this);
        return START_STICKY;
    }

    static boolean shouldStopRuntimeOnDestroy(boolean userUnlocked, boolean gatewayEnabled) {
        return userUnlocked && !gatewayEnabled;
    }

    @Override
    public void onDestroy() {
        boolean userUnlocked = SimpUtils.isUserUnlocked(this);
        boolean gatewayEnabled = userUnlocked && SharedPreferenceHelper.getSharedPreferenceBoolean(
                getApplicationContext(),
                AppConstants.SHARED_PREFS_GATEWAY_ENABLED_KEY,
                false
        );
        if (shouldStopRuntimeOnDestroy(userUnlocked, gatewayEnabled)) {
            GatewayRuntime.get(this).stop();
        }
        super.onDestroy();

        Log.i(TAG, "StickyNotificationService destroyed");
    }

    private boolean shouldRun() {
        if (!SimpUtils.isUserUnlocked(this)) {
            return false;
        }
        boolean gatewayEnabled = SharedPreferenceHelper.getSharedPreferenceBoolean(
                getApplicationContext(),
                AppConstants.SHARED_PREFS_GATEWAY_ENABLED_KEY,
                false
        );
        boolean stickyNotificationEnabled = SharedPreferenceHelper.getSharedPreferenceBoolean(
                getApplicationContext(),
                AppConstants.SHARED_PREFS_STICKY_NOTIFICATION_ENABLED_KEY,
                true
        );
        return gatewayEnabled && stickyNotificationEnabled;
    }

    private Notification createNotification() {
        String notificationChannelId = "stickyNotificationChannel";

        NotificationManager notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            if (notificationManager != null) {
                NotificationChannel channel = new NotificationChannel(notificationChannelId, notificationChannelId, NotificationManager.IMPORTANCE_HIGH);
                channel.enableVibration(false);
                channel.setShowBadge(false);
                notificationManager.createNotificationChannel(channel);
            }

            Intent notificationIntent = new Intent(this, MainActivity.class);
            PendingIntent pendingIntent = PendingIntent.getActivity(this, 0, notificationIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

            Notification.Builder builder = new Notification.Builder(this, notificationChannelId);
            return builder.setContentTitle("SIMP active")
                    .setContentText("Phone gateway is running")
                    .setContentIntent(pendingIntent)
                    .setOngoing(true)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .build();
        } else {
            NotificationCompat.Builder builder = new NotificationCompat.Builder(this, notificationChannelId);
            return builder.setContentTitle("SIMP active")
                    .setContentText("Phone gateway is running")
                    .setOngoing(true)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .build();
        }
    }
}
