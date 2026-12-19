package com.anytech.simp.providers.ui

import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.Window
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.anytech.simp.core.GatewayRuntime
import com.anytech.simp.core.SetupStep
import com.google.android.material.button.MaterialButton

/** Explicit local consent screen for Android Accessibility Access and on-demand UI automation. */
class UiSettingsActivity : AppCompatActivity() {
    private lateinit var engine: UiEngine
    private lateinit var accessStep: View
    private var appInfoButton: MaterialButton? = null
    private val main = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            render()
            main.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportRequestWindowFeature(Window.FEATURE_NO_TITLE) // the host theme has an action bar; the layout brings its own toolbar
        setContentView(R.layout.activity_ui_settings)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            title = "UI automation"
            setDisplayHomeAsUpEnabled(true)
        }
        engine = UiEngine.get(this)

        findViewById<Switch>(R.id.uiSwitch).apply {
            isChecked = engine.enabled()
            setOnCheckedChangeListener { _, checked ->
                engine.setEnabled(checked)
                GatewayRuntime.get(this@UiSettingsActivity).connect()
                render()
            }
        }
        val list = findViewById<LinearLayout>(R.id.uiSteps)
        accessStep = SetupStep.add(list)
        if (Build.VERSION.SDK_INT >= 33) {
            val actions = SetupStep.actions(accessStep)
            appInfoButton = MaterialButton(
                this,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle,
            ).apply {
                text = "App info"
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = (8 * resources.displayMetrics.density).toInt() }
                layoutParams = lp
                setOnClickListener { attempt { startActivity(UiSetup.openAppInfoIntent(this@UiSettingsActivity)) } }
            }
            actions.addView(appInfoButton)
        }
    }

    override fun onResume() {
        super.onResume()
        engine.refreshAlert()
        main.post(refresh)
    }

    override fun onPause() {
        main.removeCallbacks(refresh)
        super.onPause()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun render() {
        val on = engine.enabled()
        findViewById<View>(R.id.uiSetup).visibility = if (on) View.VISIBLE else View.GONE
        if (!on) return

        val accessGranted = UiSetup.hasAccessibilityAccess(this)
        val caption = when {
            accessGranted -> null
            Build.VERSION.SDK_INT >= 33 ->
                "Turn on SIMP UI automation in Accessibility settings. If Android blocks the toggle for a sideloaded APK, tap App info → ⋮ → Allow restricted settings first."
            else -> "Turn on SIMP UI automation in Accessibility settings"
        }
        SetupStep.bind(
            accessStep,
            1,
            "Allow accessibility access",
            caption,
            if (accessGranted) SetupStep.State.DONE else SetupStep.State.CURRENT,
            "Open settings",
        ) {
            attempt { startActivity(UiSetup.openAccessibilitySettingsIntent()) }
        }
        appInfoButton?.visibility = if (!accessGranted && Build.VERSION.SDK_INT >= 33) View.VISIBLE else View.GONE

        val health = engine.health()
        val status = health.get("status").asString
        val apiLevel = health.get("apiLevel").asInt
        val screenshotSupported = health.get("screenshotSupported").asBoolean

        findViewById<TextView>(R.id.uiStatusText).text = when (status) {
            "ready" -> "Ready"
            "access_denied" -> "Accessibility access required"
            "disconnected" -> "Waiting for accessibility service to connect"
            else -> "UI automation is off"
        }
        findViewById<TextView>(R.id.uiCapabilitiesText).text =
            "API $apiLevel \u00B7 Screenshots ${if (screenshotSupported) "supported" else "require Android 11+"}"
    }

    private fun attempt(run: () -> Unit) {
        try {
            run()
        } catch (e: Exception) {
            Toast.makeText(this, e.message ?: "Unable to open settings", Toast.LENGTH_LONG).show()
        }
    }
}
