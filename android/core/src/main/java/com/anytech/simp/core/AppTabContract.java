package com.anytech.simp.core;

import android.view.View;
import androidx.annotation.Nullable;

/**
 * Modular host contract allowing feature providers (:providers:voice, :providers:sms) to supply
 * optional top-level tabs inside MainActivity without creating compile-time dependencies from
 * :app to any feature provider.
 */
public final class AppTabContract {
    private AppTabContract() {}

    public static final String TAB_CALLS = "calls";
    public static final String TAB_MESSAGES = "messages";
    public static final String TAB_CONTACTS = "contacts";
    public static final String TAB_SETTINGS = "settings";

    public static final String ACTION_DIAL = "dial";
    public static final String ACTION_FILTER_MISSED = "filter_missed";
    public static final String ACTION_OPEN_THREAD = "open_thread";

    public static final String EXTRA_OPEN_TAB = "com.anytech.simp.extra.OPEN_TAB";
    public static final String EXTRA_OPEN_ACTION = "com.anytech.simp.extra.OPEN_ACTION";
    public static final String EXTRA_OPEN_VALUE = "com.anytech.simp.extra.OPEN_VALUE";
    public static final String EXTRA_OPEN_LABEL = "com.anytech.simp.extra.OPEN_LABEL";

    public interface Navigator {
        boolean hasTab(String tabId);
        void openDialer(@Nullable String number);
        void openMessages(@Nullable String address, @Nullable String displayName);
        void placeCall(String number);
        void openSettingsTab();
        void requestTabPermissions(String tabId, String[] permissions, int requestCode);
    }

    public interface TabController {
        View getView();
        default void onTabSelected() {}
        default void onTabUnselected() {}
        default void onResume() {}
        default void onPause() {}
        default void onDestroy() {}
        default void onPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {}
        default void handleAction(String action, @Nullable String value, @Nullable String label) {}
        default @Nullable String headerBadge() { return null; }
        default boolean onBackPressed() { return false; }
    }
}
