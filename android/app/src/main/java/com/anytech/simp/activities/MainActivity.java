package com.anytech.simp.activities;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.snackbar.Snackbar;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.gson.JsonParser;
import com.google.zxing.integration.android.IntentIntegrator;
import com.google.zxing.integration.android.IntentResult;
import com.anytech.simp.ApiManager;
import com.anytech.simp.AppConstants;
import com.anytech.simp.BuildConfig;
import com.anytech.simp.SimpUtils;
import com.anytech.simp.R;
import com.anytech.simp.core.GatewayRuntime;
import com.anytech.simp.core.SetupAlerts;
import com.anytech.simp.core.SetupLink;
import com.anytech.simp.core.SetupStep;
import com.anytech.simp.dtos.RegisterDeviceInputDTO;
import com.anytech.simp.dtos.RegisterDeviceResponseDTO;
import com.anytech.simp.helpers.SharedPreferenceHelper;
import com.anytech.simp.helpers.VersionTracker;
import com.anytech.simp.workers.GatewayWatchdogWorker;
import com.google.firebase.crashlytics.FirebaseCrashlytics;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;

/** Guides a new phone through setup (scan, allow, run in background), then shows its status and switches. */
public class MainActivity extends AppCompatActivity {

    /** Set by Settings to scan a new setup code. */
    public static final String EXTRA_SCAN = "com.anytech.simp.extra.SCAN";
    private static final String PREF_BACKGROUND_SKIPPED = "BACKGROUND_STEP_SKIPPED";
    private static final int SCAN_QR_REQUEST_CODE = 49374;
    private static final int PERMISSION_REQUEST_CODE = 0;
    private static final int BACKGROUND_REQUEST_CODE = 1;
    private static final String TAG = "MainActivity";

    private Context mContext;
    private SwitchCompat gatewaySwitch, receiveSMSSwitch;
    private TextView setupProgressTxt, statusTitleTxt, statusServerTxt;
    private View setupSection, readySection, simSection, statusDot;
    private View connectStep, accessStep, backgroundStep, manualSetupForm;
    private Button enterCodeButton, connectButton;
    private EditText serverUrlEditText, setupCodeEditText;
    private LinearLayout setupAlertsBox;
    private RadioGroup defaultSimSlotRadioGroup;
    private final List<View> providerEntries = new ArrayList<>();
    /** Set while switches are moved to match saved state, so their listeners don't call the server. */
    private boolean syncingSwitches;
    private boolean connecting, permissionsBlocked;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable statusRefresh = new Runnable() {
        @Override public void run() { renderStatus(); main.postDelayed(this, 2000); }
    };
    private final Runnable setupAlertsChanged = () -> runOnUiThread(this::renderSetupAlerts);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        mContext = getApplicationContext();
        setContentView(R.layout.activity_main);
        gatewaySwitch = findViewById(R.id.gatewaySwitch);
        receiveSMSSwitch = findViewById(R.id.receiveSMSSwitch);
        setupProgressTxt = findViewById(R.id.setupProgressTxt);
        statusTitleTxt = findViewById(R.id.statusTitleTxt);
        statusServerTxt = findViewById(R.id.statusServerTxt);
        statusDot = findViewById(R.id.statusDot);
        setupSection = findViewById(R.id.setupSection);
        readySection = findViewById(R.id.readySection);
        simSection = findViewById(R.id.simSection);
        setupAlertsBox = findViewById(R.id.setupAlertsBox);
        defaultSimSlotRadioGroup = findViewById(R.id.defaultSimSlotRadioGroup);
        ((TextView) findViewById(R.id.deviceBrandAndModelTxt)).setText(Build.BRAND + " " + Build.MODEL);
        findViewById(R.id.settingsButton).setOnClickListener(view -> startActivity(new Intent(this, SettingsActivity.class)));

        // Check for app version changes and report if needed
        if (VersionTracker.hasVersionChanged(mContext)) {
            Log.d(TAG, "App version changed or first launch, reporting to server");
            VersionTracker.reportVersionToServer(mContext);
        }

        // Initialize Crashlytics with user information
        if (!com.google.firebase.FirebaseApp.getApps(this).isEmpty()) {
            String deviceId = pref(AppConstants.SHARED_PREFS_DEVICE_ID_KEY);
            FirebaseCrashlytics crashlytics = FirebaseCrashlytics.getInstance();
            crashlytics.setCustomKey("device_id", deviceId.isEmpty() ? "not_registered" : deviceId);
            crashlytics.setCustomKey("device_model", Build.MODEL);
            crashlytics.setCustomKey("app_version", BuildConfig.VERSION_NAME);
            crashlytics.setCustomKey("app_version_code", BuildConfig.VERSION_CODE);
        }

        // Start gateway service/runtime and schedule watchdog if enabled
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
        // Capability providers (voice, notifications, signals) add their entries at the end of the main content.
        LinearLayout content = findViewById(R.id.mainContent);
        int before = content.getChildCount();
        GatewayRuntime.get(this).attachSettings(this);
        for (int i = before; i < content.getChildCount(); i++) providerEntries.add(content.getChildAt(i));

        render();
        if (savedInstanceState == null) handleScanRequest(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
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
        main.post(statusRefresh);
    }

    @Override
    protected void onPause() {
        main.removeCallbacks(statusRefresh);
        SetupAlerts.removeListener(setupAlertsChanged);
        super.onPause();
    }

    private void handleScanRequest(Intent intent) {
        if (intent != null && intent.getBooleanExtra(EXTRA_SCAN, false)) {
            intent.removeExtra(EXTRA_SCAN);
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

    private void render() {
        boolean[] done = {isDeviceRegistered(), hasRequiredPermissions(), runsInBackground()};
        int current = 0;
        while (current < done.length && done[current]) current++;
        boolean ready = current == done.length;

        setupSection.setVisibility(ready ? View.GONE : View.VISIBLE);
        readySection.setVisibility(ready ? View.VISIBLE : View.GONE);
        for (View entry : providerEntries) entry.setVisibility(ready ? View.VISIBLE : View.GONE);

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

        if (ready) renderReady();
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
        syncingSwitches = false;
        findViewById(R.id.receiveSmsRow).setVisibility(com.anytech.simp.core.BuildConfig.SMS_ENABLED ? View.VISIBLE : View.GONE);
        renderAvailableSimOptions();
    }

    /** The ready card: a dot and one word for the gateway, and the server it talks to. */
    private void renderStatus() {
        statusServerTxt.setText(serverLabel(ApiManager.resolveBaseUrl(mContext)));
        int dot = R.drawable.status_dot_warn;
        String title;
        if (!gatewayEnabled()) title = "Paused";
        else if (!SetupAlerts.active().isEmpty()) title = "Needs attention";
        else if (GatewayRuntime.get(mContext).isOnline()) { title = "Online"; dot = R.drawable.status_dot_ok; }
        else title = "Connecting…";
        statusDot.setBackgroundResource(dot);
        statusTitleTxt.setText(title);
    }

    private static String serverLabel(String url) {
        Uri uri = Uri.parse(url);
        if (uri.getHost() == null) return url;
        return uri.getPort() == -1 ? uri.getHost() : uri.getHost() + ":" + uri.getPort();
    }

    /** Steps a capability needs from the user, such as starting Shizuku after a reboot. */
    private void renderSetupAlerts() {
        List<SetupAlerts.Alert> alerts = SetupAlerts.active();
        setupAlertsBox.removeAllViews();
        setupAlertsBox.setVisibility(alerts.isEmpty() ? View.GONE : View.VISIBLE);
        for (SetupAlerts.Alert alert : alerts) {
            View card = getLayoutInflater().inflate(R.layout.view_setup_alert, setupAlertsBox, false);
            ((TextView) card.findViewById(R.id.alertTitle)).setText(alert.title);
            ((TextView) card.findViewById(R.id.alertText)).setText(alert.text);
            Button action = card.findViewById(R.id.alertAction);
            action.setText(alert.actionLabel);
            action.setOnClickListener(view -> {
                try { startActivity(alert.action); }
                catch (ActivityNotFoundException e) { Snackbar.make(view, "No app can open this step", Snackbar.LENGTH_LONG).show(); }
            });
            setupAlertsBox.addView(card);
        }
        renderStatus();
    }

    // Step 1: connect

    private void startScan() {
        IntentIntegrator intentIntegrator = new IntentIntegrator(MainActivity.this);
        intentIntegrator.setCaptureActivity(ScanQrActivity.class);
        intentIntegrator.setRequestCode(SCAN_QR_REQUEST_CODE);
        intentIntegrator.setBeepEnabled(false);
        intentIntegrator.initiateScan();
    }

    /** Registers with an enrollment token, or attaches an existing device, from a setup code. typedServer may be null. */
    private void connect(String code, @Nullable String typedServer) {
        View anchor = findViewById(R.id.mainContent);
        SetupLink link;
        try { link = SetupLink.parse(code); }
        catch (IllegalArgumentException e) { Snackbar.make(anchor, e.getMessage(), Snackbar.LENGTH_LONG).show(); return; }
        String typed = typedServer == null ? "" : typedServer.trim();
        // An untouched server field keeps following the brand default.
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

        // Keep the previous server until the new one accepts this phone.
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
        } catch (Exception ignored) { /* Not the API's error shape */ }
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

    /** After connecting, open the next open step's system prompt so the user only has to answer it. */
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
        if (requestCode != PERMISSION_REQUEST_CODE) return;
        // Denied without a rationale means "don't ask again": only system settings can grant it now.
        permissionsBlocked = Arrays.stream(permissions).anyMatch(permission ->
                !SimpUtils.isPermissionGranted(mContext, permission) && !ActivityCompat.shouldShowRequestPermissionRationale(this, permission));
        render();
        if (hasRequiredPermissions() && isDeviceRegistered() && !runsInBackground()) requestBackground();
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
    }

    /** The SIM choice appears only on phones with more than one active SIM. */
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

    /** RadioGroupItem with its label: a size-4 circle, gap-3, text-sm. */
    private void applyRadioButtonStyle(RadioButton radioButton) {
        float density = getResources().getDisplayMetrics().density;
        radioButton.setButtonDrawable(R.drawable.radio_simp);
        radioButton.setTextColor(ContextCompat.getColorStateList(this, R.color.radio_button_text_color));
        radioButton.setTextSize(14);
        radioButton.setPadding(Math.round(12 * density), Math.round(10 * density), 0, Math.round(10 * density));
    }

    // Saved state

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
