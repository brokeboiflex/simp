package com.anytech.simp;

import android.Manifest;

public class AppConstants {
    /**
     * Fallback API base URL used the very first time the app is opened,
     * before the user has saved one. This is the Android emulator's
     * loopback to the host machine where the dev backend typically runs.
     * The user can change this from the in-app settings screen and the
     * value they save takes precedence from then on.
     */
    public static final String DEFAULT_API_BASE_URL = com.anytech.simp.core.BuildConfig.DEFAULT_SERVER_URL;

    public static final String[] requiredPermissions = com.anytech.simp.core.BuildConfig.SMS_ENABLED
            ? new String[]{Manifest.permission.SEND_SMS, Manifest.permission.READ_SMS, Manifest.permission.RECEIVE_SMS, Manifest.permission.RECEIVE_MMS, Manifest.permission.READ_PHONE_STATE}
            : com.anytech.simp.core.BuildConfig.PHONE_STATE_ENABLED
            ? new String[]{Manifest.permission.READ_PHONE_STATE}
            : new String[]{};

    public static final String SHARED_PREFS_DEVICE_ID_KEY = "DEVICE_ID";
    public static final String SHARED_PREFS_API_KEY_KEY = "API_KEY";
    public static final String SHARED_PREFS_GATEWAY_ENABLED_KEY = "GATEWAY_ENABLED";
    public static final String SHARED_PREFS_PREFERRED_SIM_KEY = "PREFERRED_SIM";
    public static final String SHARED_PREFS_RECEIVE_SMS_ENABLED_KEY = "RECEIVE_SMS_ENABLED";
    public static final String SHARED_PREFS_TRACK_SENT_SMS_STATUS_KEY = "TRACK_SENT_SMS_STATUS";
    public static final String SHARED_PREFS_LAST_VERSION_CODE_KEY = "LAST_VERSION_CODE";
    public static final String SHARED_PREFS_LAST_VERSION_NAME_KEY = "LAST_VERSION_NAME";
    public static final String SHARED_PREFS_STICKY_NOTIFICATION_ENABLED_KEY = "STICKY_NOTIFICATION_ENABLED";
    public static final String SHARED_PREFS_API_BASE_URL_KEY = "API_BASE_URL";
    public static final String SHARED_PREFS_PENDING_FCM_TOKEN_KEY = "PENDING_FCM_TOKEN";
}
