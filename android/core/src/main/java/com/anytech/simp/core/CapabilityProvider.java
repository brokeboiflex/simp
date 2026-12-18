package com.anytech.simp.core;

import android.app.Activity;
import android.content.Context;
import com.google.gson.JsonObject;

public interface CapabilityProvider {
    String name();
    void start(Context context, GatewayRuntime host);
    JsonObject execute(String type, JsonObject params) throws Exception;
    JsonObject health();
    default void grantsChanged(boolean granted) {}
    default void attachSettings(Activity activity, android.widget.LinearLayout container) {}
    void stop();
}
