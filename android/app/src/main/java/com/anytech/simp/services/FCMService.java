package com.anytech.simp.services;
import android.util.Log;
import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;
import com.anytech.simp.ApiManager;
import com.anytech.simp.AppConstants;
import com.anytech.simp.helpers.SharedPreferenceHelper;
import com.anytech.simp.dtos.RegisterDeviceInputDTO;
import com.anytech.simp.dtos.RegisterDeviceResponseDTO;
import com.anytech.simp.core.GatewayRuntime;
import com.anytech.simp.SimpUtils;
import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;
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
            runtime.connect();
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
        if (!SimpUtils.isUserUnlocked(this)) {
            Log.w(TAG, "Deferring FCM token refresh while device is locked");
            return;
        }
        sendRegistrationToServer(token);
    }

    private void sendRegistrationToServer(String token) {
        // Check if device ID and API key are saved in shared preferences
        String deviceId = SharedPreferenceHelper.getSharedPreferenceString(this, AppConstants.SHARED_PREFS_DEVICE_ID_KEY, "");
        String apiKey = SharedPreferenceHelper.getSharedPreferenceString(this, AppConstants.SHARED_PREFS_API_KEY_KEY, "");

        // Only proceed if both device ID and API key are available
        if (deviceId.isEmpty() || apiKey.isEmpty()) {
            Log.d(TAG, "Device ID or API key not available, skipping FCM token update");
            return;
        }

        // Create update payload with new FCM token
        RegisterDeviceInputDTO updateInput = new RegisterDeviceInputDTO();
        updateInput.setFcmToken(token);

        // Call API to update the device with new token
        Log.d(TAG, "Updating FCM token for device: " + deviceId);
        ApiManager.getApiService(this)
            .updateDevice(deviceId, apiKey, updateInput)
            .enqueue(new Callback<RegisterDeviceResponseDTO>() {
                @Override
                public void onResponse(Call<RegisterDeviceResponseDTO> call, Response<RegisterDeviceResponseDTO> response) {
                    if (response.isSuccessful()) {
                        Log.d(TAG, "FCM token updated successfully");
                    } else {
                        Log.e(TAG, "Failed to update FCM token. Response code: " + response.code());
                    }
                }

                @Override
                public void onFailure(Call<RegisterDeviceResponseDTO> call, Throwable t) {
                    Log.e(TAG, "Error updating FCM token: " + t.getMessage());
                }
            });
    }

}
