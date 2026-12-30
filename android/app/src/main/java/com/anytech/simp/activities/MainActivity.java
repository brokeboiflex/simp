package com.anytech.simp.activities;

import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import androidx.annotation.DrawableRes;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import com.anytech.simp.ApiManager;
import com.anytech.simp.AppConstants;
import com.anytech.simp.BuildConfig;
import com.anytech.simp.R;
import com.anytech.simp.SimpUtils;
import com.anytech.simp.core.AppTabContract;
import com.anytech.simp.core.CapabilityProvider;
import com.anytech.simp.core.GatewayRuntime;
import com.anytech.simp.core.SetupAlerts;
import com.anytech.simp.core.SetupLink;
import com.anytech.simp.core.SetupStep;
import com.anytech.simp.core.SimpUiTokens;
import com.anytech.simp.dtos.RegisterDeviceInputDTO;
import com.anytech.simp.dtos.RegisterDeviceResponseDTO;
import com.anytech.simp.helpers.SharedPreferenceHelper;
import com.anytech.simp.helpers.VersionTracker;
import com.anytech.simp.workers.GatewayWatchdogWorker;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.snackbar.Snackbar;
import com.google.firebase.crashlytics.FirebaseCrashlytics;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.gson.JsonParser;
import com.google.zxing.integration.android.IntentIntegrator;
import com.google.zxing.integration.android.IntentResult;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;

/**
 * Unified SIMP host activity with persistent top status & requires-attention chrome,
 * feature-driven bottom navigation (Calls, Messages, Contacts, Settings), and unified Settings tab.
 */
public class MainActivity extends AppCompatActivity {

    /** Set by SettingsActivity to scan a new setup code. */
    public static final String EXTRA_SCAN = "com.anytech.simp.extra.SCAN";
    private static final String PREF_BACKGROUND_SKIPPED = "BACKGROUND_STEP_SKIPPED";
    private static final int SCAN_QR_REQUEST_CODE = 49374;
    private static final int PERMISSION_REQUEST_CODE = 0;
    private static final int BACKGROUND_REQUEST_CODE = 1;
    private static final String TAG = "MainActivity";

    private Context mContext;
    private SimpUiTokens.Palette palette;

    // Persistent top chrome
    private TextView statusTitleTxt, statusServerTxt, headerBadgeTxt;
    private View statusDot;
    private LinearLayout setupAlertsBox;
    private boolean alertsExpanded = false;

    // Tab host & bottom navigation
    private FrameLayout tabContainer;
    private View settingsScrollView;
    private LinearLayout bottomNavBar;
    private View bottomNavDivider;
    private final Map<String, AppTabContract.TabController> dynamicTabs = new LinkedHashMap<>();
    private final Map<String, NavSlot> navSlots = new LinkedHashMap<>();
    private final List<String> tabOrder = new ArrayList<>();
    private String activeTabId = AppTabContract.TAB_SETTINGS;
    private boolean userPickedTab = false;
    private @Nullable String pendingPermissionTabId = null;

    // Onboarding & unified Settings tab views
    private SwitchCompat gatewaySwitch, receiveSMSSwitch, stickyNotificationSwitch;
    private TextView setupProgressTxt, currentApiBaseUrlTxt, deviceIdTxt, appVersionTxt;
    private View setupSection, readySection, simSection, capabilitiesHeader, apiBaseUrlEditor;
    private View connectStep, accessStep, backgroundStep, manualSetupForm;
    private Button enterCodeButton, connectButton, changeApiBaseUrlBtn, copyDeviceIdBtn;
    private EditText serverUrlEditText, setupCodeEditText, apiBaseUrlEditText;
    private LinearLayout capabilitiesContainer;
    private RadioGroup defaultSimSlotRadioGroup;

    private boolean syncingSwitches;
    private boolean connecting, permissionsBlocked;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable statusRefresh = new Runnable() {
        @Override public void run() { renderStatus(); main.postDelayed(this, 2000); }
    };
    private final Runnable setupAlertsChanged = () -> runOnUiThread(this::renderSetupAlerts);

    private static final class NavSlot {
        final LinearLayout root;
        final FrameLayout pill;
        final ImageView icon;
        final TextView label;
        NavSlot(LinearLayout root, FrameLayout pill, ImageView icon, TextView label) {
            this.root = root;
            this.pill = pill;
            this.icon = icon;
            this.label = label;
        }
    }

    private final AppTabContract.Navigator tabNavigator = new AppTabContract.Navigator() {
        @Override
        public boolean hasTab(String tabId) {
            return tabOrder.contains(tabId);
        }

        @Override
        public void openDialer(@Nullable String number) {
            if (dynamicTabs.containsKey(AppTabContract.TAB_CALLS)) {
                selectTab(AppTabContract.TAB_CALLS, true);
                AppTabContract.TabController calls = dynamicTabs.get(AppTabContract.TAB_CALLS);
                if (calls != null) calls.handleAction(AppTabContract.ACTION_DIAL, number, null);
            } else if (number != null && !number.trim().isEmpty()) {
                try { startActivity(new Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number.trim(), null))); }
                catch (Exception ignored) {}
            }
        }

        @Override
        public void openMessages(@Nullable String address, @Nullable String displayName) {
            if (dynamicTabs.containsKey(AppTabContract.TAB_MESSAGES)) {
                selectTab(AppTabContract.TAB_MESSAGES, true);
                AppTabContract.TabController msgs = dynamicTabs.get(AppTabContract.TAB_MESSAGES);
                if (msgs != null && address != null && !address.trim().isEmpty()) {
                    msgs.handleAction(AppTabContract.ACTION_OPEN_THREAD, address.trim(), displayName);
                }
            }
        }

        @Override
        public void placeCall(String number) {
            String trimmed = number == null ? "" : number.trim();
            if (trimmed.isEmpty()) return;
            if (ContextCompat.checkSelfPermission(MainActivity.this, android.Manifest.permission.CALL_PHONE)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                try {
                    android.telecom.TelecomManager tm = getSystemService(android.telecom.TelecomManager.class);
                    if (tm != null) {
                        tm.placeCall(Uri.fromParts("tel", trimmed, null), new Bundle());
                        return;
                    }
                } catch (Exception ignored) {}
            }
            openDialer(trimmed);
        }

        @Override
        public void openSettingsTab() {
            selectTab(AppTabContract.TAB_SETTINGS, true);
        }

        @Override
        public void requestTabPermissions(String tabId, String[] permissions, int requestCode) {
            pendingPermissionTabId = tabId;
            ActivityCompat.requestPermissions(MainActivity.this, permissions, requestCode);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        mContext = getApplicationContext();
        palette = SimpUiTokens.of(this);
        setContentView(R.layout.activity_main);

        // Top chrome
        statusTitleTxt = findViewById(R.id.statusTitleTxt);
        statusServerTxt = findViewById(R.id.statusServerTxt);
        headerBadgeTxt = findViewById(R.id.headerBadgeTxt);
        statusDot = findViewById(R.id.statusDot);
        setupAlertsBox = findViewById(R.id.setupAlertsBox);
        headerBadgeTxt.setBackground(SimpUiTokens.roundedBg(
                palette.getInputFill(), SimpUiTokens.INSTANCE.dp(this, 999f), palette.getBorder(), SimpUiTokens.INSTANCE.dp(this, 1f)));

        // Tab host & bottom nav
        tabContainer = findViewById(R.id.tabContainer);
        settingsScrollView = findViewById(R.id.settingsScrollView);
        bottomNavBar = findViewById(R.id.bottomNavBar);
        bottomNavDivider = findViewById(R.id.bottomNavDivider);

        // Settings & onboarding views
        gatewaySwitch = findViewById(R.id.gatewaySwitch);
        receiveSMSSwitch = findViewById(R.id.receiveSMSSwitch);
        stickyNotificationSwitch = findViewById(R.id.stickyNotificationSwitch);
        setupProgressTxt = findViewById(R.id.setupProgressTxt);
        setupSection = findViewById(R.id.setupSection);
        readySection = findViewById(R.id.readySection);
        simSection = findViewById(R.id.simSection);
        capabilitiesHeader = findViewById(R.id.capabilitiesHeader);
        capabilitiesContainer = findViewById(R.id.capabilitiesContainer);
        defaultSimSlotRadioGroup = findViewById(R.id.defaultSimSlotRadioGroup);
        currentApiBaseUrlTxt = findViewById(R.id.currentApiBaseUrlTxt);
        apiBaseUrlEditor = findViewById(R.id.apiBaseUrlEditor);
        apiBaseUrlEditText = findViewById(R.id.apiBaseUrlEditText);
        changeApiBaseUrlBtn = findViewById(R.id.changeApiBaseUrlBtn);
        deviceIdTxt = findViewById(R.id.deviceIdTxt);
        copyDeviceIdBtn = findViewById(R.id.copyDeviceIdBtn);
        appVersionTxt = findViewById(R.id.appVersionTxt);

        if (VersionTracker.hasVersionChanged(mContext)) {
            Log.d(TAG, "App version changed or first launch, reporting to server");
            VersionTracker.reportVersionToServer(mContext);
        }

        if (!com.google.firebase.FirebaseApp.getApps(this).isEmpty()) {
            String deviceId = pref(AppConstants.SHARED_PREFS_DEVICE_ID_KEY);
            FirebaseCrashlytics crashlytics = FirebaseCrashlytics.getInstance();
            crashlytics.setCustomKey("device_id", deviceId.isEmpty() ? "not_registered" : deviceId);
            crashlytics.setCustomKey("device_model", Build.MODEL);
            crashlytics.setCustomKey("app_version", BuildConfig.VERSION_NAME);
            crashlytics.setCustomKey("app_version_code", BuildConfig.VERSION_CODE);
        }

        if (gatewayEnabled()) {
            if (stickyNotificationEnabled()) {
                SimpUtils.startStickyNotificationService(mContext);
                Log.d(TAG, "Starting sticky notification service on app start");
            } else {
                GatewayRuntime.get(mContext).connect();
            }
            GatewayWatchdogWorker.schedule(mContext);
        }

        buildSetupSteps();
        bindSwitches();
        bindConnectionSettings();

        // Attach capability provider rows explicitly into the Settings tab's Capabilities container
        GatewayRuntime runtime = GatewayRuntime.get(this);
        runtime.attachSettings(this, capabilitiesContainer);
        capabilitiesHeader.setVisibility(capabilitiesContainer.getChildCount() > 0 ? View.VISIBLE : View.GONE);

        // Build modular bottom tabs strictly from compiled feature providers
        buildTabs(runtime);
        render();

        if (!handleNavigationIntent(getIntent())) {
            String initialTab = isOnboardingComplete() ? defaultPrimaryTab() : AppTabContract.TAB_SETTINGS;
            selectTab(initialTab, false);
        }
        if (savedInstanceState == null) handleScanRequest(getIntent());
    }

    private void buildTabs(GatewayRuntime runtime) {
        tabOrder.clear();
        dynamicTabs.clear();
        navSlots.clear();
        bottomNavBar.removeAllViews();

        CapabilityProvider voice = runtime.provider("voice");
        CapabilityProvider sms = runtime.provider("sms");

        // Determine compiled tabs before creating controllers so navigator.hasTab(...) is accurate during init
        if (voice != null && AppTabContract.TAB_CALLS.equals(voice.tabId())) {
            tabOrder.add(AppTabContract.TAB_CALLS);
        }
        if (sms != null && AppTabContract.TAB_MESSAGES.equals(sms.tabId())) {
            tabOrder.add(AppTabContract.TAB_MESSAGES);
        }
        if (tabOrder.contains(AppTabContract.TAB_CALLS) || tabOrder.contains(AppTabContract.TAB_MESSAGES)) {
            tabOrder.add(AppTabContract.TAB_CONTACTS);
        }
        tabOrder.add(AppTabContract.TAB_SETTINGS);

        if (tabOrder.contains(AppTabContract.TAB_CALLS) && voice != null) {
            AppTabContract.TabController ctrl = voice.createTab(this, tabNavigator);
            if (ctrl != null) registerDynamicTab(AppTabContract.TAB_CALLS, ctrl);
        }
        if (tabOrder.contains(AppTabContract.TAB_MESSAGES) && sms != null) {
            AppTabContract.TabController ctrl = sms.createTab(this, tabNavigator);
            if (ctrl != null) registerDynamicTab(AppTabContract.TAB_MESSAGES, ctrl);
        }
        if (tabOrder.contains(AppTabContract.TAB_CONTACTS)) {
            registerDynamicTab(AppTabContract.TAB_CONTACTS, new ContactsTabController(this, tabNavigator));
        }

        // Hide bottom navbar automatically in Settings-only builds (e.g. --features ui)
        boolean showNav = tabOrder.size() > 1;
        bottomNavBar.setVisibility(showNav ? View.VISIBLE : View.GONE);
        bottomNavDivider.setVisibility(showNav ? View.VISIBLE : View.GONE);
        if (!showNav) return;

        for (String id : tabOrder) {
            NavSlot slot = createNavSlot(id);
            navSlots.put(id, slot);
            bottomNavBar.addView(slot.root);
        }
    }

    private void registerDynamicTab(String tabId, AppTabContract.TabController controller) {
        dynamicTabs.put(tabId, controller);
        View view = controller.getView();
        view.setVisibility(View.GONE);
        tabContainer.addView(view, 0, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
    }

    private NavSlot createNavSlot(String tabId) {
        int dp18 = SimpUiTokens.INSTANCE.dp(this, 18f);
        int dp28 = SimpUiTokens.INSTANCE.dp(this, 28f);
        int dp54 = SimpUiTokens.INSTANCE.dp(this, 54f);
        int dp3 = SimpUiTokens.INSTANCE.dp(this, 3f);

        String labelText;
        @DrawableRes int iconRes;
        switch (tabId) {
            case AppTabContract.TAB_CALLS:
                labelText = "Calls";
                iconRes = R.drawable.ic_tabler_phone;
                break;
            case AppTabContract.TAB_MESSAGES:
                labelText = "Messages";
                iconRes = R.drawable.ic_tabler_message;
                break;
            case AppTabContract.TAB_CONTACTS:
                labelText = "Contacts";
                iconRes = R.drawable.ic_tabler_users;
                break;
            default:
                labelText = "Settings";
                iconRes = R.drawable.ic_tabler_settings;
                break;
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setClickable(true);
        root.setFocusable(true);
        root.setContentDescription(labelText);
        root.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        root.setOnClickListener(v -> selectTab(tabId, true));

        FrameLayout pill = new FrameLayout(this);
        pill.setLayoutParams(new LinearLayout.LayoutParams(dp54, dp28));

        ImageView icon = new ImageView(this);
        icon.setImageResource(iconRes);
        icon.setLayoutParams(new FrameLayout.LayoutParams(dp18, dp18, Gravity.CENTER));
        pill.addView(icon);

        TextView label = new TextView(this);
        label.setText(labelText);
        label.setTextSize(11f);
        label.setSingleLine(true);
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        labelLp.topMargin = dp3;
        label.setLayoutParams(labelLp);

        root.addView(pill);
        root.addView(label);
        return new NavSlot(root, pill, icon, label);
    }

    private String defaultPrimaryTab() {
        if (dynamicTabs.containsKey(AppTabContract.TAB_CALLS)) return AppTabContract.TAB_CALLS;
        if (dynamicTabs.containsKey(AppTabContract.TAB_MESSAGES)) return AppTabContract.TAB_MESSAGES;
        return AppTabContract.TAB_SETTINGS;
    }

    private void selectTab(String tabId, boolean fromUser) {
        if (!tabOrder.contains(tabId)) tabId = AppTabContract.TAB_SETTINGS;
        if (fromUser) userPickedTab = true;

        String prev = activeTabId;
        if (!tabId.equals(prev)) {
            AppTabContract.TabController oldCtrl = dynamicTabs.get(prev);
            if (oldCtrl != null) oldCtrl.onTabUnselected();
        }
        activeTabId = tabId;

        settingsScrollView.setVisibility(AppTabContract.TAB_SETTINGS.equals(tabId) ? View.VISIBLE : View.GONE);
        for (Map.Entry<String, AppTabContract.TabController> entry : dynamicTabs.entrySet()) {
            entry.getValue().getView().setVisibility(entry.getKey().equals(tabId) ? View.VISIBLE : View.GONE);
        }

        int pillRadius = SimpUiTokens.INSTANCE.dp(this, 999f);
        for (Map.Entry<String, NavSlot> entry : navSlots.entrySet()) {
            boolean active = entry.getKey().equals(tabId);
            NavSlot slot = entry.getValue();
            if (active) {
                slot.pill.setBackground(SimpUiTokens.INSTANCE.roundedBg(palette.getPrimary(), pillRadius, 0, 0));
                slot.icon.setColorFilter(palette.getPrimaryForeground());
                slot.label.setTextColor(palette.getForeground());
                slot.label.setTypeface(null, Typeface.BOLD);
            } else {
                slot.pill.setBackground(null);
                slot.icon.setColorFilter(palette.getMutedForeground());
                slot.label.setTextColor(palette.getMutedForeground());
                slot.label.setTypeface(null, Typeface.NORMAL);
            }
        }

        AppTabContract.TabController current = dynamicTabs.get(tabId);
        if (current != null) current.onTabSelected();
        renderHeaderBadge();
    }

    private void renderHeaderBadge() {
        AppTabContract.TabController current = dynamicTabs.get(activeTabId);
        String badge = current == null ? null : current.headerBadge();
        if (badge == null || badge.isEmpty()) {
            headerBadgeTxt.setVisibility(View.GONE);
        } else {
            headerBadgeTxt.setText(badge);
            headerBadgeTxt.setVisibility(View.VISIBLE);
        }
    }

    private boolean handleNavigationIntent(@Nullable Intent intent) {
        if (intent == null) return false;
        String tab = intent.getStringExtra(AppTabContract.EXTRA_OPEN_TAB);
        if (tab == null || tab.isEmpty()) return false;
        String action = intent.getStringExtra(AppTabContract.EXTRA_OPEN_ACTION);
        String value = intent.getStringExtra(AppTabContract.EXTRA_OPEN_VALUE);
        String label = intent.getStringExtra(AppTabContract.EXTRA_OPEN_LABEL);
        intent.removeExtra(AppTabContract.EXTRA_OPEN_TAB);
        intent.removeExtra(AppTabContract.EXTRA_OPEN_ACTION);
        intent.removeExtra(AppTabContract.EXTRA_OPEN_VALUE);
        intent.removeExtra(AppTabContract.EXTRA_OPEN_LABEL);

        selectTab(tab, true);
        AppTabContract.TabController ctrl = dynamicTabs.get(activeTabId);
        if (ctrl != null && action != null && !action.isEmpty()) {
            ctrl.handleAction(action, value, label);
        }
        return true;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleNavigationIntent(intent);
        handleScanRequest(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (gatewayEnabled()) {
            GatewayWatchdogWorker.schedule(mContext);
        }
        SetupAlerts.addListener(setupAlertsChanged);
        renderSetupAlerts();
        render();
        for (AppTabContract.TabController ctrl : dynamicTabs.values()) ctrl.onResume();
        renderHeaderBadge();
        main.post(statusRefresh);
    }

    @Override
    protected void onPause() {
        main.removeCallbacks(statusRefresh);
        SetupAlerts.removeListener(setupAlertsChanged);
        for (AppTabContract.TabController ctrl : dynamicTabs.values()) ctrl.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        for (AppTabContract.TabController ctrl : dynamicTabs.values()) ctrl.onDestroy();
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        AppTabContract.TabController current = dynamicTabs.get(activeTabId);
        if (current != null && current.onBackPressed()) return;
        String home = defaultPrimaryTab();
        if (!activeTabId.equals(home) && isOnboardingComplete()) {
            selectTab(home, true);
            return;
        }
        super.onBackPressed();
    }

    private void handleScanRequest(@Nullable Intent intent) {
        if (intent != null && intent.getBooleanExtra(EXTRA_SCAN, false)) {
            intent.removeExtra(EXTRA_SCAN);
            selectTab(AppTabContract.TAB_SETTINGS, true);
            startScan();
        }
    }

    // Setup checklist

    private void buildSetupSteps() {
        LinearLayout steps = findViewById(R.id.setupSteps);
        connectStep = SetupStep.add(steps);
        accessStep = SetupStep.add(steps);
        backgroundStep = SetupStep.add(steps);

        Button scan = SetupStep.action(connectStep);
        if (scan instanceof MaterialButton) ((MaterialButton) scan).setIconResource(R.drawable.ic_tabler_qrcode);
        enterCodeButton = addSecondaryButton(connectStep, "Enter code", view -> openManualSetup());
        View manual = getLayoutInflater().inflate(R.layout.view_manual_setup, SetupStep.actions(connectStep), false);
        manual.setVisibility(View.GONE);
        SetupStep.actions(connectStep).addView(manual);
        manualSetupForm = manual;
        serverUrlEditText = manual.findViewById(R.id.serverUrlEditText);
        setupCodeEditText = manual.findViewById(R.id.setupCodeEditText);
        connectButton = manual.findViewById(R.id.connectButton);
        connectButton.setOnClickListener(view -> connect(setupCodeEditText.getText().toString(), serverUrlEditText.getText().toString()));

        addSecondaryButton(backgroundStep, "Skip", view -> {
            SharedPreferenceHelper.setSharedPreferenceBoolean(mContext, PREF_BACKGROUND_SKIPPED, true);
            render();
        });
    }

    private Button addSecondaryButton(View step, String text, View.OnClickListener onClick) {
        Button button = (Button) getLayoutInflater().inflate(R.layout.view_step_secondary, SetupStep.actions(step), false);
        button.setText(text);
        button.setOnClickListener(onClick);
        SetupStep.actions(step).addView(button);
        return button;
    }

    private void openManualSetup() {
        enterCodeButton.setVisibility(View.GONE);
        manualSetupForm.setVisibility(View.VISIBLE);
        serverUrlEditText.setText(ApiManager.resolveBaseUrl(mContext));
        setupCodeEditText.requestFocus();
    }

    private boolean isOnboardingComplete() {
        return isDeviceRegistered() && hasRequiredPermissions() && runsInBackground();
    }

    private void render() {
        boolean[] done = {isDeviceRegistered(), hasRequiredPermissions(), runsInBackground()};
        int current = 0;
        while (current < done.length && done[current]) current++;
        boolean ready = current == done.length;

        setupSection.setVisibility(ready ? View.GONE : View.VISIBLE);
        readySection.setVisibility(ready ? View.VISIBLE : View.GONE);

        int count = 0;
        for (boolean step : done) if (step) count++;
        setupProgressTxt.setText(count + " of " + done.length + " done");
        SetupStep.bind(connectStep, 1, "Connect to your server", null, state(done, 0, current),
                connecting ? "Connecting…" : "Scan QR code", view -> startScan());
        SetupStep.action(connectStep).setEnabled(!connecting);
        connectButton.setEnabled(!connecting);
        String accessTitle = com.anytech.simp.core.BuildConfig.SMS_ENABLED ? "Allow SMS access"
                : com.anytech.simp.core.BuildConfig.PHONE_STATE_ENABLED ? "Allow phone access"
                : "App permissions";
        SetupStep.bind(accessStep, 2, accessTitle, null,
                state(done, 1, current), permissionsBlocked ? "Open app settings" : "Allow", view -> requestAccess());
        SetupStep.bind(backgroundStep, 3, "Keep running in the background", null, state(done, 2, current),
                "Allow", view -> requestBackground());

        if (ready) {
            renderReady();
            if (!userPickedTab && AppTabContract.TAB_SETTINGS.equals(activeTabId) && !AppTabContract.TAB_SETTINGS.equals(defaultPrimaryTab())) {
                selectTab(defaultPrimaryTab(), false);
            }
        }
        renderConnectionSettings();
        renderStatus();
    }

    private static SetupStep.State state(boolean[] done, int step, int current) {
        if (done[step]) return SetupStep.State.DONE;
        return step == current ? SetupStep.State.CURRENT : SetupStep.State.LATER;
    }

    private void renderReady() {
        syncingSwitches = true;
        gatewaySwitch.setChecked(gatewayEnabled());
        receiveSMSSwitch.setChecked(SharedPreferenceHelper.getSharedPreferenceBoolean(mContext, AppConstants.SHARED_PREFS_RECEIVE_SMS_ENABLED_KEY, true));
        stickyNotificationSwitch.setChecked(stickyNotificationEnabled());
        syncingSwitches = false;
        findViewById(R.id.receiveSmsRow).setVisibility(com.anytech.simp.core.BuildConfig.SMS_ENABLED ? View.VISIBLE : View.GONE);
        renderAvailableSimOptions();
    }

    /** Persistent top status header: dot + status word + server host across all tabs. */
    private void renderStatus() {
        statusServerTxt.setText("· " + serverLabel(ApiManager.resolveBaseUrl(mContext)));
        int dot = R.drawable.status_dot_warn;
        String title;
        if (!gatewayEnabled()) title = "Paused";
        else if (!SetupAlerts.active().isEmpty()) title = "Needs attention";
        else if (GatewayRuntime.get(mContext).isOnline()) { title = "Online"; dot = R.drawable.status_dot_ok; }
        else title = "Connecting…";
        statusDot.setBackgroundResource(dot);
        statusTitleTxt.setText(title);
        renderHeaderBadge();
    }

    private static String serverLabel(String url) {
        Uri uri = Uri.parse(url);
        if (uri.getHost() == null) return url;
        return uri.getPort() == -1 ? uri.getHost() : uri.getHost() + ":" + uri.getPort();
    }

    /**
     * Compact pinned requires-attention strip directly beneath the status bar across all tabs.
     * Shows the top alert in 1 compact bar (+N badge if more exist); tapping expands/collapses all.
     */
    private void renderSetupAlerts() {
        List<SetupAlerts.Alert> alerts = SetupAlerts.active();
        setupAlertsBox.removeAllViews();
        if (alerts.isEmpty()) {
            alertsExpanded = false;
            setupAlertsBox.setVisibility(View.GONE);
            renderStatus();
            return;
        }
        setupAlertsBox.setVisibility(View.VISIBLE);

        int shownCount = alertsExpanded ? alerts.size() : 1;
        int fill = ContextCompat.getColor(this, R.color.attention_fill);
        int border = ContextCompat.getColor(this, R.color.attention_border);
        int radius = SimpUiTokens.INSTANCE.dp(this, 13f);
        int stroke = SimpUiTokens.INSTANCE.dp(this, 1f);
        int pH = SimpUiTokens.INSTANCE.dp(this, 11f);
        int pV = SimpUiTokens.INSTANCE.dp(this, 8f);

        for (int i = 0; i < shownCount; i++) {
            SetupAlerts.Alert alert = alerts.get(i);
            LinearLayout bar = new LinearLayout(this);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            bar.setPadding(pH, pV, SimpUiTokens.INSTANCE.dp(this, 9f), pV);
            bar.setBackground(SimpUiTokens.INSTANCE.roundedBg(fill, radius, border, stroke));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.topMargin = SimpUiTokens.INSTANCE.dp(this, 6f);
            bar.setLayoutParams(lp);

            if (alerts.size() > 1 && i == 0) {
                bar.setOnClickListener(v -> {
                    alertsExpanded = !alertsExpanded;
                    renderSetupAlerts();
                });
            }

            ImageView warnIcon = new ImageView(this);
            warnIcon.setImageResource(R.drawable.ic_tabler_alert_triangle);
            warnIcon.setColorFilter(palette.getStatusWarn());
            LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(
                    SimpUiTokens.INSTANCE.dp(this, 16f), SimpUiTokens.INSTANCE.dp(this, 16f));
            iconLp.setMarginEnd(SimpUiTokens.INSTANCE.dp(this, 9f));
            warnIcon.setLayoutParams(iconLp);
            bar.addView(warnIcon);

            LinearLayout textCol = new LinearLayout(this);
            textCol.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            textLp.setMarginEnd(SimpUiTokens.INSTANCE.dp(this, 8f));
            textCol.setLayoutParams(textLp);

            TextView titleTv = new TextView(this);
            String extraSuffix = (!alertsExpanded && alerts.size() > 1 && i == 0)
                    ? "  (+" + (alerts.size() - 1) + ")" : "";
            titleTv.setText(alert.title + extraSuffix);
            titleTv.setTextSize(12.5f);
            titleTv.setTypeface(null, Typeface.BOLD);
            titleTv.setTextColor(palette.getForeground());
            titleTv.setSingleLine(true);
            titleTv.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(titleTv);

            TextView subTv = new TextView(this);
            subTv.setText(alert.text);
            subTv.setTextSize(11f);
            subTv.setTextColor(palette.getMutedForeground());
            subTv.setSingleLine(!alertsExpanded);
            subTv.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(subTv);
            bar.addView(textCol);

            TextView fixBtn = new TextView(this);
            fixBtn.setText(alert.actionLabel != null && alert.actionLabel.length() <= 10 ? alert.actionLabel : "Fix");
            fixBtn.setTextSize(12f);
            fixBtn.setTypeface(null, Typeface.BOLD);
            fixBtn.setTextColor(palette.getForeground());
            fixBtn.setPadding(
                    SimpUiTokens.INSTANCE.dp(this, 12f), SimpUiTokens.INSTANCE.dp(this, 5f),
                    SimpUiTokens.INSTANCE.dp(this, 12f), SimpUiTokens.INSTANCE.dp(this, 5f));
            fixBtn.setBackground(SimpUiTokens.INSTANCE.roundedBg(
                    palette.getCard(), SimpUiTokens.INSTANCE.dp(this, 999f), palette.getBorder(), stroke));
            fixBtn.setClickable(true);
            fixBtn.setFocusable(true);
            fixBtn.setOnClickListener(view -> {
                try { startActivity(alert.action); }
                catch (ActivityNotFoundException e) { Snackbar.make(view, "No app can open this step", Snackbar.LENGTH_LONG).show(); }
            });
            bar.addView(fixBtn);
            setupAlertsBox.addView(bar);
        }
        renderStatus();
    }

    // Connection settings (unified from SettingsActivity into Settings tab)

    private void bindConnectionSettings() {
        changeApiBaseUrlBtn.setOnClickListener(view -> {
            boolean open = apiBaseUrlEditor.getVisibility() != View.VISIBLE;
            apiBaseUrlEditor.setVisibility(open ? View.VISIBLE : View.GONE);
            changeApiBaseUrlBtn.setText(open ? "Cancel" : "Change");
            if (open) {
                apiBaseUrlEditText.setText(ApiManager.resolveBaseUrl(mContext));
                apiBaseUrlEditText.requestFocus();
            }
        });

        findViewById(R.id.saveApiBaseUrlBtn).setOnClickListener(view -> {
            String input = apiBaseUrlEditText.getText() == null ? "" : apiBaseUrlEditText.getText().toString().trim();
            boolean debuggable = (getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
            if (!debuggable) {
                if (!input.toLowerCase(java.util.Locale.ROOT).startsWith("https://")) {
                    Snackbar.make(view, "The server address must start with https://", Snackbar.LENGTH_LONG).show();
                    return;
                }
            } else if (!(input.startsWith("http://") || input.startsWith("https://"))) {
                Snackbar.make(view, "The server address must start with http:// or https://", Snackbar.LENGTH_LONG).show();
                return;
            }
            saveServer(input);
            changeApiBaseUrlBtn.setText("Change");
        });

        findViewById(R.id.resetApiBaseUrlBtn).setOnClickListener(view -> {
            saveServer("");
            changeApiBaseUrlBtn.setText("Change");
        });

        copyDeviceIdBtn.setOnClickListener(view -> {
            String id = pref(AppConstants.SHARED_PREFS_DEVICE_ID_KEY);
            if (id.isEmpty()) return;
            ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            clipboard.setPrimaryClip(ClipData.newPlainText("Device ID", id));
            Snackbar.make(view, "Copied", Snackbar.LENGTH_SHORT).show();
        });

        findViewById(R.id.scanNewSetupCodeBtn).setOnClickListener(view -> startScan());
        appVersionTxt.setText("Version " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")");
    }

    private void renderConnectionSettings() {
        currentApiBaseUrlTxt.setText(ApiManager.resolveBaseUrl(mContext));
        String id = pref(AppConstants.SHARED_PREFS_DEVICE_ID_KEY);
        boolean registered = !id.isEmpty();
        deviceIdTxt.setText(registered ? id : "Not connected");
        copyDeviceIdBtn.setEnabled(registered);
        copyDeviceIdBtn.setAlpha(registered ? 1f : 0.45f);
    }

    private void saveServer(String url) {
        if (url.isEmpty()) {
            SharedPreferenceHelper.clearSharedPreference(mContext, AppConstants.SHARED_PREFS_API_BASE_URL_KEY);
        } else {
            SharedPreferenceHelper.setSharedPreferenceString(mContext, AppConstants.SHARED_PREFS_API_BASE_URL_KEY, url);
        }
        ApiManager.invalidateCache();
        GatewayRuntime.get(this).connect();
        apiBaseUrlEditor.setVisibility(View.GONE);
        renderConnectionSettings();
        renderStatus();
        Snackbar.make(currentApiBaseUrlTxt, "Saved", Snackbar.LENGTH_SHORT).show();
    }

    // Step 1: connect

    private void startScan() {
        IntentIntegrator intentIntegrator = new IntentIntegrator(MainActivity.this);
        intentIntegrator.setCaptureActivity(ScanQrActivity.class);
        intentIntegrator.setRequestCode(SCAN_QR_REQUEST_CODE);
        intentIntegrator.setBeepEnabled(false);
        intentIntegrator.initiateScan();
    }

    private void connect(String code, @Nullable String typedServer) {
        View anchor = findViewById(R.id.mainContent);
        SetupLink link;
        try { link = SetupLink.parse(code); }
        catch (IllegalArgumentException e) { Snackbar.make(anchor, e.getMessage(), Snackbar.LENGTH_LONG).show(); return; }
        String typed = typedServer == null ? "" : typedServer.trim();
        String server = link.url != null ? link.url : typed.isEmpty() || typed.equals(ApiManager.resolveBaseUrl(mContext)) ? null : typed;
        boolean debuggable = (getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        if (server != null) {
            if (!debuggable && !server.toLowerCase(java.util.Locale.ROOT).startsWith("https://")) {
                Snackbar.make(anchor, "The server address must start with https://", Snackbar.LENGTH_LONG).show();
                return;
            }
            if (!server.matches("(?i)https?://.+")) {
                Snackbar.make(anchor, "The server address must start with http:// or https://", Snackbar.LENGTH_LONG).show();
                return;
            }
        } else {
            String effective = ApiManager.resolveBaseUrl(mContext);
            if (!debuggable && !effective.toLowerCase(java.util.Locale.ROOT).startsWith("https://")) {
                Snackbar.make(anchor, "The server address must start with https://", Snackbar.LENGTH_LONG).show();
                return;
            }
        }
        if (!firebaseConfigured()) return;

        String previousServer = pref(AppConstants.SHARED_PREFS_API_BASE_URL_KEY);
        if (server != null) {
            SharedPreferenceHelper.setSharedPreferenceString(mContext, AppConstants.SHARED_PREFS_API_BASE_URL_KEY, server);
            ApiManager.invalidateCache();
        }
        Runnable fail = () -> {
            if (server != null) {
                SharedPreferenceHelper.setSharedPreferenceString(mContext, AppConstants.SHARED_PREFS_API_BASE_URL_KEY, previousServer);
                ApiManager.invalidateCache();
            }
            setConnecting(false);
        };
        setConnecting(true);

        FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task -> {
            if (!task.isSuccessful()) {
                Snackbar.make(anchor, "Could not get a push token. Check the internet connection.", Snackbar.LENGTH_LONG).show();
                fail.run();
                return;
            }
            RegisterDeviceInputDTO input = deviceInput(task.getResult());
            Call<RegisterDeviceResponseDTO> call = link.token != null
                    ? ApiManager.getApiService(mContext).registerDevice(link.token, input)
                    : ApiManager.getApiService(mContext).updateDevice(link.deviceId, link.apiKey, input);
            call.enqueue(new Callback<RegisterDeviceResponseDTO>() {
                @Override
                public void onResponse(@NonNull Call<RegisterDeviceResponseDTO> call, @NonNull Response<RegisterDeviceResponseDTO> response) {
                    Object id = response.body() == null || response.body().data == null ? null : response.body().data.get("id");
                    Object key = link.token == null ? link.apiKey : id == null ? null : response.body().data.get("apiKey");
                    if (!response.isSuccessful() || id == null || key == null) {
                        Snackbar.make(anchor, failureMessage(response), Snackbar.LENGTH_LONG).show();
                        fail.run();
                        return;
                    }
                    if (!SharedPreferenceHelper.saveRegistrationCredentialsSync(mContext, id.toString(), key.toString(), true)) {
                        Snackbar.make(anchor, "Could not save device credentials", Snackbar.LENGTH_LONG).show();
                        fail.run();
                        return;
                    }
                    VersionTracker.updateStoredVersion(mContext);
                    if (stickyNotificationEnabled()) SimpUtils.startStickyNotificationService(mContext);
                    GatewayRuntime.get(mContext).connect();
                    GatewayWatchdogWorker.schedule(mContext);
                    setupCodeEditText.setText("");
                    setConnecting(false);
                    Snackbar.make(anchor, "Connected", Snackbar.LENGTH_SHORT).show();
                    continueSetup();
                }

                @Override
                public void onFailure(@NonNull Call<RegisterDeviceResponseDTO> call, @NonNull Throwable t) {
                    Log.e(TAG, "API_ERROR " + t.getMessage());
                    SimpUtils.logException(t, "Error connecting device");
                    Snackbar.make(anchor, "Could not reach the server", Snackbar.LENGTH_LONG).show();
                    fail.run();
                }
            });
        });
    }

    private void setConnecting(boolean value) {
        connecting = value;
        render();
    }

    private String failureMessage(Response<RegisterDeviceResponseDTO> response) {
        if (response.code() == 401 || response.code() == 403) return "This setup code was used or has expired. Ask for a new one.";
        try {
            if (response.errorBody() != null) {
                String error = JsonParser.parseString(response.errorBody().string()).getAsJsonObject().get("error").getAsString();
                if (!error.isEmpty()) return error;
            }
        } catch (Exception ignored) {}
        return response.isSuccessful() ? "The server did not return a device" : "Server error " + response.code();
    }

    private RegisterDeviceInputDTO deviceInput(String fcmToken) {
        RegisterDeviceInputDTO input = new RegisterDeviceInputDTO();
        input.setEnabled(true);
        input.setFcmToken(fcmToken);
        input.setSimCardCount(SimpUtils.getSimCardCount(mContext));
        input.setBrand(Build.BRAND);
        input.setManufacturer(Build.MANUFACTURER);
        input.setModel(Build.MODEL);
        input.setBuildId(Build.ID);
        input.setOs(Build.VERSION.BASE_OS);
        input.setAppVersionCode(BuildConfig.VERSION_CODE);
        input.setAppVersionName(BuildConfig.VERSION_NAME);
        return input;
    }

    private boolean firebaseConfigured() {
        if (!com.google.firebase.FirebaseApp.getApps(this).isEmpty()) return true;
        Snackbar.make(findViewById(R.id.mainContent), "Build with your Firebase google-services.json before connecting", Snackbar.LENGTH_LONG).show();
        return false;
    }

    private void continueSetup() {
        if (!hasRequiredPermissions()) { if (!permissionsBlocked) requestAccess(); }
        else if (!runsInBackground()) requestBackground();
    }

    // Step 2: permissions

    private void requestAccess() {
        if (permissionsBlocked) {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
            return;
        }
        String[] missing = Arrays.stream(AppConstants.requiredPermissions).filter(permission -> !SimpUtils.isPermissionGranted(mContext, permission)).toArray(String[]::new);
        if (missing.length > 0) ActivityCompat.requestPermissions(this, missing, PERMISSION_REQUEST_CODE);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERMISSION_REQUEST_CODE) {
            permissionsBlocked = Arrays.stream(permissions).anyMatch(permission ->
                    !SimpUtils.isPermissionGranted(mContext, permission) && !ActivityCompat.shouldShowRequestPermissionRationale(this, permission));
            render();
            if (hasRequiredPermissions() && isDeviceRegistered() && !runsInBackground()) requestBackground();
            return;
        }
        String target = pendingPermissionTabId;
        pendingPermissionTabId = null;
        if (target != null) {
            AppTabContract.TabController ctrl = dynamicTabs.get(target);
            if (ctrl != null) ctrl.onPermissionsResult(requestCode, permissions, grantResults);
        }
        for (AppTabContract.TabController ctrl : dynamicTabs.values()) {
            ctrl.onPermissionsResult(requestCode, permissions, grantResults);
        }
        renderHeaderBadge();
    }

    private boolean hasRequiredPermissions() {
        return Arrays.stream(AppConstants.requiredPermissions).allMatch(permission -> SimpUtils.isPermissionGranted(mContext, permission));
    }

    // Step 3: battery

    private boolean runsInBackground() {
        PowerManager power = (PowerManager) getSystemService(Context.POWER_SERVICE);
        return SharedPreferenceHelper.getSharedPreferenceBoolean(mContext, PREF_BACKGROUND_SKIPPED, false)
                || power == null || power.isIgnoringBatteryOptimizations(getPackageName());
    }

    private void requestBackground() {
        Intent request = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName()));
        try { startActivityForResult(request, BACKGROUND_REQUEST_CODE); }
        catch (ActivityNotFoundException e) {
            try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
            catch (ActivityNotFoundException ignored) { Snackbar.make(findViewById(R.id.mainContent), "Allow SIMP in the phone's battery settings", Snackbar.LENGTH_LONG).show(); }
        }
    }

    // Ready: switches and SIM

    private void bindSwitches() {
        gatewaySwitch.setOnCheckedChangeListener((compoundButton, isChecked) -> {
            if (syncingSwitches) return;
            View view = compoundButton.getRootView();
            compoundButton.setEnabled(false);

            RegisterDeviceInputDTO registerDeviceInput = new RegisterDeviceInputDTO();
            registerDeviceInput.setEnabled(isChecked);
            registerDeviceInput.setSimCardCount(SimpUtils.getSimCardCount(mContext));
            registerDeviceInput.setAppVersionCode(BuildConfig.VERSION_CODE);
            registerDeviceInput.setAppVersionName(BuildConfig.VERSION_NAME);

            String deviceId = pref(AppConstants.SHARED_PREFS_DEVICE_ID_KEY), apiKey = pref(AppConstants.SHARED_PREFS_API_KEY_KEY);
            Call<RegisterDeviceResponseDTO> apiCall = ApiManager.getApiService(mContext).updateDevice(deviceId, apiKey, registerDeviceInput);
            apiCall.enqueue(new Callback<RegisterDeviceResponseDTO>() {
                @Override
                public void onResponse(@NonNull Call<RegisterDeviceResponseDTO> call, @NonNull Response<RegisterDeviceResponseDTO> response) {
                    compoundButton.setEnabled(true);
                    RegisterDeviceResponseDTO body = response.body();
                    if (!response.isSuccessful() || body == null || body.data == null) {
                        Snackbar.make(view, response.isSuccessful() ? "The server returned an empty response" : "Server error " + response.code(), Snackbar.LENGTH_LONG).show();
                        renderReady();
                        return;
                    }
                    boolean enabled = Boolean.TRUE.equals(body.data.get("enabled"));
                    SharedPreferenceHelper.setSharedPreferenceBoolean(mContext, AppConstants.SHARED_PREFS_GATEWAY_ENABLED_KEY, enabled);
                    if (enabled) {
                        if (stickyNotificationEnabled()) SimpUtils.startStickyNotificationService(mContext);
                        GatewayRuntime.get(mContext).connect();
                        GatewayWatchdogWorker.schedule(mContext);
                    } else {
                        GatewayWatchdogWorker.cancel(mContext);
                        SimpUtils.stopStickyNotificationService(mContext);
                        GatewayRuntime.get(mContext).stop();
                    }
                    renderReady();
                    renderStatus();
                }

                @Override
                public void onFailure(@NonNull Call<RegisterDeviceResponseDTO> call, @NonNull Throwable t) {
                    Log.e(TAG, "API_ERROR " + t.getMessage());
                    SimpUtils.logException(t, "Error updating device");
                    Snackbar.make(view, "Could not reach the server", Snackbar.LENGTH_LONG).show();
                    compoundButton.setEnabled(true);
                    renderReady();
                }
            });
        });

        receiveSMSSwitch.setOnCheckedChangeListener((compoundButton, isChecked) -> {
            if (syncingSwitches) return;
            SharedPreferenceHelper.setSharedPreferenceBoolean(mContext, AppConstants.SHARED_PREFS_RECEIVE_SMS_ENABLED_KEY, isChecked);
        });

        stickyNotificationSwitch.setOnCheckedChangeListener((compoundButton, isChecked) -> {
            if (syncingSwitches) return;
            SharedPreferenceHelper.setSharedPreferenceBoolean(mContext, AppConstants.SHARED_PREFS_STICKY_NOTIFICATION_ENABLED_KEY, isChecked);
            if (isChecked && gatewayEnabled()) SimpUtils.startStickyNotificationService(mContext);
            else if (!isChecked) SimpUtils.stopStickyNotificationService(mContext);
        });
    }

    private void renderAvailableSimOptions() {
        if (!com.anytech.simp.core.BuildConfig.SMS_ENABLED) { simSection.setVisibility(View.GONE); return; }
        try {
            List<android.telephony.SubscriptionInfo> sims = hasRequiredPermissions() ? SimpUtils.getAvailableSimSlots(mContext) : new ArrayList<>();
            simSection.setVisibility(sims.size() > 1 ? View.VISIBLE : View.GONE);
            if (sims.size() <= 1) return;
            defaultSimSlotRadioGroup.setOnCheckedChangeListener(null);
            defaultSimSlotRadioGroup.removeAllViews();

            RadioButton defaultSimSlotRadioBtn = new RadioButton(this);
            defaultSimSlotRadioBtn.setText("Phone default");
            defaultSimSlotRadioBtn.setId(View.generateViewId());
            applyRadioButtonStyle(defaultSimSlotRadioBtn);
            defaultSimSlotRadioGroup.addView(defaultSimSlotRadioBtn);

            for (android.telephony.SubscriptionInfo subscriptionInfo : sims) {
                RadioButton radioButton = new RadioButton(this);
                radioButton.setText("SIM " + (subscriptionInfo.getSimSlotIndex() + 1) + " (" + subscriptionInfo.getDisplayName() + ")");
                radioButton.setId(subscriptionInfo.getSubscriptionId());
                applyRadioButtonStyle(radioButton);
                defaultSimSlotRadioGroup.addView(radioButton);
            }

            int preferredSim = SharedPreferenceHelper.getSharedPreferenceInt(mContext, AppConstants.SHARED_PREFS_PREFERRED_SIM_KEY, -1);
            defaultSimSlotRadioGroup.check(preferredSim == -1 ? defaultSimSlotRadioBtn.getId() : preferredSim);

            defaultSimSlotRadioGroup.setOnCheckedChangeListener((radioGroup, checkedId) -> {
                if (checkedId == defaultSimSlotRadioBtn.getId()) {
                    SharedPreferenceHelper.clearSharedPreference(mContext, AppConstants.SHARED_PREFS_PREFERRED_SIM_KEY);
                } else if (checkedId != View.NO_ID) {
                    SharedPreferenceHelper.setSharedPreferenceInt(mContext, AppConstants.SHARED_PREFS_PREFERRED_SIM_KEY, checkedId);
                }
            });
        } catch (Exception e) {
            simSection.setVisibility(View.GONE);
            Log.e(TAG, "SIM_SLOT_ERROR " + e.getMessage());
        }
    }

    private void applyRadioButtonStyle(RadioButton radioButton) {
        float density = getResources().getDisplayMetrics().density;
        radioButton.setButtonDrawable(R.drawable.radio_simp);
        radioButton.setTextColor(ContextCompat.getColorStateList(this, R.color.radio_button_text_color));
        radioButton.setTextSize(14);
        radioButton.setPadding(Math.round(12 * density), Math.round(10 * density), 0, Math.round(10 * density));
    }

    private String pref(String key) {
        String value = SharedPreferenceHelper.getSharedPreferenceString(mContext, key, "");
        return value == null ? "" : value;
    }

    private boolean gatewayEnabled() {
        return SharedPreferenceHelper.getSharedPreferenceBoolean(mContext, AppConstants.SHARED_PREFS_GATEWAY_ENABLED_KEY, false);
    }

    private boolean stickyNotificationEnabled() {
        return SharedPreferenceHelper.getSharedPreferenceBoolean(mContext, AppConstants.SHARED_PREFS_STICKY_NOTIFICATION_ENABLED_KEY, true);
    }

    private boolean isDeviceRegistered() {
        return !pref(AppConstants.SHARED_PREFS_DEVICE_ID_KEY).isEmpty() && !pref(AppConstants.SHARED_PREFS_API_KEY_KEY).isEmpty();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == SCAN_QR_REQUEST_CODE) {
            IntentResult intentResult = IntentIntegrator.parseActivityResult(requestCode, resultCode, data);
            if (intentResult != null && intentResult.getContents() != null) connect(intentResult.getContents(), null);
        } else if (requestCode == BACKGROUND_REQUEST_CODE) {
            render();
        }
    }
}
