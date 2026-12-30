package com.anytech.simp.core;

import android.app.Activity;
import android.content.Context;
import com.google.gson.JsonObject;

public interface CapabilityProvider {
    interface ResultCallback {
        void succeeded(JsonObject result);
        void failed(String error);
    }

    String name();
    void start(Context context, GatewayRuntime host);
    JsonObject execute(String type, JsonObject params) throws Exception;

    /**
     * Optional non-blocking execution hook so slow providers (for example UI waits, gestures,
     * and screenshots) never stall GatewayRuntime's single control/heartbeat thread.
     * Existing synchronous providers need no changes.
     */
    default void executeAsync(String type, JsonObject params, ResultCallback callback) {
        try {
            callback.succeeded(execute(type, params));
        } catch (Exception e) {
            callback.failed(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    JsonObject health();
    default void grantsChanged(boolean granted) {}
    default void attachSettings(Activity activity, android.widget.LinearLayout container) {}
    default @androidx.annotation.Nullable String tabId() { return null; }
    default @androidx.annotation.Nullable AppTabContract.TabController createTab(Activity activity, AppTabContract.Navigator navigator) { return null; }
    void stop();
}
