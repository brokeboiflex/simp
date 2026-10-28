package com.vernu.sms.activities;

import android.os.Bundle;
import android.view.MenuItem;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;

import com.google.android.material.snackbar.Snackbar;
import com.google.android.material.textfield.TextInputEditText;
import com.vernu.sms.ApiManager;
import com.vernu.sms.AppConstants;
import com.vernu.sms.R;
import com.vernu.sms.helpers.SharedPreferenceHelper;

public class SettingsActivity extends AppCompatActivity {

    private TextInputEditText apiBaseUrlEditText;
    private TextView currentApiBaseUrlTxt;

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
        Button saveBtn = findViewById(R.id.saveApiBaseUrlBtn);
        Button resetBtn = findViewById(R.id.resetApiBaseUrlBtn);

        com.vernu.sms.core.GatewayRuntime.get(this).attachSettings(this);
        refreshFromPrefs();

        saveBtn.setOnClickListener(view -> {
            String input = apiBaseUrlEditText.getText() == null
                    ? "" : apiBaseUrlEditText.getText().toString().trim();
            if (input.isEmpty()) {
                Snackbar.make(view, "URL cannot be empty", Snackbar.LENGTH_LONG).show();
                return;
            }
            if (!(input.startsWith("http://") || input.startsWith("https://"))) {
                Snackbar.make(view, "URL must start with http:// or https://", Snackbar.LENGTH_LONG).show();
                return;
            }
            SharedPreferenceHelper.setSharedPreferenceString(
                    getApplicationContext(),
                    AppConstants.SHARED_PREFS_API_BASE_URL_KEY,
                    input
            );
            ApiManager.invalidateCache();
            com.vernu.sms.core.GatewayRuntime.get(this).connect();
            refreshFromPrefs();
            Toast.makeText(getApplicationContext(), "Saved. New requests will use this server.", Toast.LENGTH_LONG).show();
        });

        resetBtn.setOnClickListener(view -> {
            SharedPreferenceHelper.clearSharedPreference(
                    getApplicationContext(),
                    AppConstants.SHARED_PREFS_API_BASE_URL_KEY
            );
            ApiManager.invalidateCache();
            com.vernu.sms.core.GatewayRuntime.get(this).connect();
            refreshFromPrefs();
            Toast.makeText(getApplicationContext(),
                    "Reset to default: " + AppConstants.DEFAULT_API_BASE_URL,
                    Toast.LENGTH_LONG).show();
        });
    }

    private void refreshFromPrefs() {
        String current = ApiManager.resolveBaseUrl(getApplicationContext());
        String saved = SharedPreferenceHelper.getSharedPreferenceString(
                getApplicationContext(),
                AppConstants.SHARED_PREFS_API_BASE_URL_KEY,
                ""
        );
        if (saved == null || saved.isEmpty()) {
            currentApiBaseUrlTxt.setText("Using default: " + current);
            apiBaseUrlEditText.setText(current);
        } else {
            currentApiBaseUrlTxt.setText("Currently using: " + current);
            apiBaseUrlEditText.setText(saved);
        }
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
