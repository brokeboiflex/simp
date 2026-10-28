/**
 * Mirrors `android/core/src/main/java/com/vernu/sms/AppConstants.java`.
 * Key names must stay in lockstep so a SharedPreferences dump from the
 * Android app can be replayed here and vice-versa.
 */

export const DEFAULT_API_BASE_URL = "http://10.0.2.2:3000/api/v1/sender/";

export const PREF_DEVICE_ID = "DEVICE_ID";
export const PREF_API_KEY = "API_KEY";
export const PREF_GATEWAY_ENABLED = "GATEWAY_ENABLED";
export const PREF_PREFERRED_SIM = "PREFERRED_SIM";
export const PREF_RECEIVE_SMS_ENABLED = "RECEIVE_SMS_ENABLED";
export const PREF_TRACK_SENT_SMS_STATUS = "TRACK_SENT_SMS_STATUS";
export const PREF_LAST_VERSION_CODE = "LAST_VERSION_CODE";
export const PREF_LAST_VERSION_NAME = "LAST_VERSION_NAME";
export const PREF_STICKY_NOTIFICATION_ENABLED = "STICKY_NOTIFICATION_ENABLED";
export const PREF_API_BASE_URL = "API_BASE_URL";

/**
 * Mirrors `Manifest.permission.*` for the four permissions the Android
 * app requests on first launch.
 */
export const REQUIRED_PERMISSIONS = [
  "android.permission.SEND_SMS",
  "android.permission.READ_SMS",
  "android.permission.RECEIVE_SMS",
  "android.permission.READ_PHONE_STATE",
] as const;

/** Reported to the backend alongside registration. */
export const APP_VERSION_CODE = 1;
export const APP_VERSION_NAME = "1.0.0-web";
