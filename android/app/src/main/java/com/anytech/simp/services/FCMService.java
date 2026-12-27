package com.anytech.simp.services;
import android.util.Log;
import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;
import com.anytech.simp.AppConstants;
import com.anytech.simp.helpers.SharedPreferenceHelper;
import com.anytech.simp.core.GatewayRuntime;
import com.anytech.simp.SimpUtils;
import com.anytech.simp.workers.DeviceBootSyncWorker;
public class FCMService extends FirebaseMessagingService {
    private static final String TAG = "SIMP-FCM";
    @Override public void onMessageReceived(RemoteMessage message) {
        if (!SimpUtils.isUserUnlocked(this)) {
            Log.w(TAG, "Ignoring FCM message while device is locked");
            return;
        }
        GatewayRuntime runtime = GatewayRuntime.get(this);
        if ("1".equals(message.getData().get("simpWake"))) {
            keepAlive();
            runtime.wake();
        } else if (message.getData().containsKey("smsData")) {
            keepAlive();
            runtime.legacySms(message.getData().get("smsData"));
        }
    }
    private void keepAlive() {
        try { SimpUtils.startStickyNotificationService(this); }
        catch (IllegalStateException | SecurityException error) { Log.w(TAG, "Android deferred foreground startup; attempting pending delivery"); }
    }
    @Override
    public void onNewToken(String token) {
        if (token == null || token.trim().isEmpty()) {
            return;
        }
        if (!SimpUtils.isUserUnlocked(this)) {
            Log.w(TAG, "Deferring FCM token refresh while device is locked");
            return;
        }
        SharedPreferenceHelper.setSharedPreferenceString(
                this,
                AppConstants.SHARED_PREFS_PENDING_FCM_TOKEN_KEY,
                token
        );
        DeviceBootSyncWorker.enqueueTokenRefresh(this, token);
    }
}
