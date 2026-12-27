package com.anytech.simp;

import android.content.Context;
import android.content.pm.ApplicationInfo;

import com.anytech.simp.helpers.SharedPreferenceHelper;
import com.anytech.simp.services.GatewayApiService;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import retrofit2.Retrofit;
import retrofit2.converter.gson.GsonConverterFactory;

public class ApiManager {
    private static volatile GatewayApiService apiService;
    private static volatile String cachedBaseUrl = "";

    /**
     * Returns the currently cached {@link GatewayApiService}, building a
     * new one if needed. Use {@link #getApiService(Context)} when the
     * saved base URL may have changed.
     */
    public static GatewayApiService getApiService() {
        GatewayApiService local = apiService;
        if (local == null) {
            throw new IllegalStateException(
                    "ApiManager.getApiService(Context) must be called once at app " +
                    "startup before the no-arg variant can be used. After that, " +
                    "call invalidateCache() if the user changed the base URL."
            );
        }
        return local;
    }

    /**
     * Returns (and lazily creates) the Retrofit-backed API service,
     * resolving the base URL from SharedPreferences (falling back to
     * {@link AppConstants#DEFAULT_API_BASE_URL}).
     */
    public static synchronized GatewayApiService getApiService(Context context) {
        String baseUrl = resolveBaseUrl(context);
        enforceTransportPolicy(context, baseUrl);
        if (apiService == null || !baseUrl.equals(cachedBaseUrl)) {
            apiService = buildApiService(context, baseUrl);
            cachedBaseUrl = baseUrl;
        }
        return apiService;
    }

    /**
     * Drop the cached Retrofit instance. Call this after the user saves
     * a new base URL so the next request rebuilds with the new endpoint.
     */
    public static synchronized void invalidateCache() {
        apiService = null;
        cachedBaseUrl = "";
    }

    /**
     * Returns the base URL the app is currently configured to talk to.
     * Useful for diagnostics surfaces.
     */
    public static synchronized String resolveBaseUrl(Context context) {
        String saved = SharedPreferenceHelper.getSharedPreferenceString(
                context, AppConstants.SHARED_PREFS_API_BASE_URL_KEY, "");
        if (saved == null || saved.trim().isEmpty()) {
            return AppConstants.DEFAULT_API_BASE_URL;
        }
        return saved;
    }

    private static void enforceTransportPolicy(Context context, String baseUrl) {
        String normalized = baseUrl == null ? "" : baseUrl.trim().toLowerCase(Locale.ROOT);
        if (!normalized.startsWith("https://")
                && context != null
                && (context.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
            throw new SecurityException("HTTPS is required");
        }
    }

    private static GatewayApiService buildApiService(Context context, String baseUrl) {
        enforceTransportPolicy(context, baseUrl);
        String normalized = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";
        OkHttpClient client = new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .writeTimeout(45, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
        Retrofit retrofit = new Retrofit.Builder()
                .baseUrl(normalized)
                .client(client)
                .addConverterFactory(GsonConverterFactory.create())
                .build();
        return retrofit.create(GatewayApiService.class);
    }
}
