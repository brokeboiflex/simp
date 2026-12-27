package com.anytech.simp.helpers;

import android.content.Context;
import android.content.SharedPreferences;

public class SharedPreferenceHelper {
    private final static String PREF_FILE = "PREF";


    public static void setSharedPreferenceString(Context context, String key, String value) {
        SharedPreferences settings = context.getSharedPreferences(PREF_FILE, 0);
        SharedPreferences.Editor editor = settings.edit();
        editor.putString(key, value);
        editor.apply();
    }

    public static void setSharedPreferenceInt(Context context, String key, int value) {
        SharedPreferences settings = context.getSharedPreferences(PREF_FILE, 0);
        SharedPreferences.Editor editor = settings.edit();
        editor.putInt(key, value);
        editor.apply();
    }

    public static void setSharedPreferenceBoolean(Context context, String key, boolean value) {
        SharedPreferences settings = context.getSharedPreferences(PREF_FILE, 0);
        SharedPreferences.Editor editor = settings.edit();
        editor.putBoolean(key, value);
        editor.apply();
    }

    public static String getSharedPreferenceString(Context context, String key, String defValue) {
        SharedPreferences settings = context.getSharedPreferences(PREF_FILE, 0);
        return settings.getString(key, defValue);
    }


    public static int getSharedPreferenceInt(Context context, String key, int defValue) {
        SharedPreferences settings = context.getSharedPreferences(PREF_FILE, 0);
        return settings.getInt(key, defValue);
    }


    public static boolean getSharedPreferenceBoolean(Context context, String key, boolean defValue) {
        SharedPreferences settings = context.getSharedPreferences(PREF_FILE, 0);
        return settings.getBoolean(key, defValue);
    }

    public static void clearSharedPreference(Context context, String key) {
        SharedPreferences settings = context.getSharedPreferences(PREF_FILE, 0);
        SharedPreferences.Editor editor = settings.edit();
        editor.remove(key);
        editor.apply();
    }

    /**
     * Persists one-time registration credentials synchronously via {@code commit()} so an unexpected
     * process death right after enrollment cannot lose the single-delivery device API key.
     */
    public static boolean saveRegistrationCredentialsSync(
            Context context,
            String deviceId,
            String apiKey,
            boolean gatewayEnabled
    ) {
        SharedPreferences settings = context.getSharedPreferences(PREF_FILE, 0);
        return settings.edit()
                .putString(com.anytech.simp.AppConstants.SHARED_PREFS_DEVICE_ID_KEY, deviceId)
                .putString(com.anytech.simp.AppConstants.SHARED_PREFS_API_KEY_KEY, apiKey)
                .putBoolean(com.anytech.simp.AppConstants.SHARED_PREFS_GATEWAY_ENABLED_KEY, gatewayEnabled)
                .commit();
    }
}