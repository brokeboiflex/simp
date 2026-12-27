package com.anytech.simp.activities;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.MenuItem;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import androidx.appcompat.widget.Toolbar;

import com.google.android.material.snackbar.Snackbar;
import com.anytech.simp.ApiManager;
import com.anytech.simp.AppConstants;
import com.anytech.simp.BuildConfig;
import com.anytech.simp.R;
import com.anytech.simp.SimpUtils;
import com.anytech.simp.core.GatewayRuntime;
import com.anytech.simp.helpers.SharedPreferenceHelper;

public class SettingsActivity extends AppCompatActivity {

    private EditText apiBaseUrlEditText;
    private TextView currentApiBaseUrlTxt;
    private View apiBaseUrlEditor;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);

        Toolbar toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
            getSupportActionBar().setTitle("Settings");
        }

        apiBaseUrlEditText = findViewById(R.id.apiBaseUrlEditText);
        currentApiBaseUrlTxt = findViewById(R.id.currentApiBaseUrlTxt);
        apiBaseUrlEditor = findViewById(R.id.apiBaseUrlEditor);
        Button changeBtn = findViewById(R.id.changeApiBaseUrlBtn);
        refreshFromPrefs();

        changeBtn.setOnClickListener(view -> {
            boolean open = apiBaseUrlEditor.getVisibility() != View.VISIBLE;
            apiBaseUrlEditor.setVisibility(open ? View.VISIBLE : View.GONE);
            changeBtn.setText(open ? "Cancel" : "Change");
            if (open) {
                apiBaseUrlEditText.setText(ApiManager.resolveBaseUrl(getApplicationContext()));
                apiBaseUrlEditText.requestFocus();
            }
        });

        findViewById(R.id.saveApiBaseUrlBtn).setOnClickListener(view -> {
            String input = apiBaseUrlEditText.getText() == null
                    ? "" : apiBaseUrlEditText.getText().toString().trim();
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
            changeBtn.setText("Change");
        });

        findViewById(R.id.resetApiBaseUrlBtn).setOnClickListener(view -> {
            saveServer("");
            changeBtn.setText("Change");
        });

        String deviceId = SharedPreferenceHelper.getSharedPreferenceString(getApplicationContext(), AppConstants.SHARED_PREFS_DEVICE_ID_KEY, "");
        boolean registered = deviceId != null && !deviceId.isEmpty();
        ((TextView) findViewById(R.id.deviceIdTxt)).setText(registered ? deviceId : "Not connected");
        View copyBtn = findViewById(R.id.copyDeviceIdImgBtn);
        copyBtn.setEnabled(registered);
        copyBtn.setAlpha(registered ? 1f : 0.5f);
        copyBtn.setOnClickListener(view -> {
            ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            clipboard.setPrimaryClip(ClipData.newPlainText("Device ID", deviceId));
            Snackbar.make(view, "Copied", Snackbar.LENGTH_SHORT).show();
        });

        SwitchCompat stickyNotificationSwitch = findViewById(R.id.stickyNotificationSwitch);
        stickyNotificationSwitch.setChecked(SharedPreferenceHelper.getSharedPreferenceBoolean(getApplicationContext(), AppConstants.SHARED_PREFS_STICKY_NOTIFICATION_ENABLED_KEY, true));
        stickyNotificationSwitch.setOnCheckedChangeListener((compoundButton, isChecked) -> {
            SharedPreferenceHelper.setSharedPreferenceBoolean(getApplicationContext(), AppConstants.SHARED_PREFS_STICKY_NOTIFICATION_ENABLED_KEY, isChecked);
            boolean gatewayEnabled = SharedPreferenceHelper.getSharedPreferenceBoolean(getApplicationContext(), AppConstants.SHARED_PREFS_GATEWAY_ENABLED_KEY, false);
            if (isChecked && gatewayEnabled) SimpUtils.startStickyNotificationService(getApplicationContext());
            else if (!isChecked) SimpUtils.stopStickyNotificationService(getApplicationContext());
        });

        findViewById(R.id.scanNewSetupCodeBtn).setOnClickListener(view -> {
            startActivity(new Intent(this, MainActivity.class)
                    .putExtra(MainActivity.EXTRA_SCAN, true)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
            finish();
        });

        ((TextView) findViewById(R.id.appVersionTxt)).setText("Version " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")");
    }

    /** An empty value returns to the brand default. */
    private void saveServer(String url) {
        if (url.isEmpty()) {
            SharedPreferenceHelper.clearSharedPreference(getApplicationContext(), AppConstants.SHARED_PREFS_API_BASE_URL_KEY);
        } else {
            SharedPreferenceHelper.setSharedPreferenceString(getApplicationContext(), AppConstants.SHARED_PREFS_API_BASE_URL_KEY, url);
        }
        ApiManager.invalidateCache();
        GatewayRuntime.get(this).connect();
        apiBaseUrlEditor.setVisibility(View.GONE);
        refreshFromPrefs();
        Snackbar.make(currentApiBaseUrlTxt, "Saved", Snackbar.LENGTH_SHORT).show();
    }

    private void refreshFromPrefs() {
        currentApiBaseUrlTxt.setText(ApiManager.resolveBaseUrl(getApplicationContext()));
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            finish();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }
}
