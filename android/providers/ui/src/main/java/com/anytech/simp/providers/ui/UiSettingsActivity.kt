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
import com.anytech.simp.privileged.PrivilegedRuntime
import com.google.android.material.button.MaterialButton
import java.util.concurrent.Executors

/** Explicit local consent screen for Android Accessibility Access and on-demand UI automation. */
class UiSettingsActivity : AppCompatActivity() {
    private lateinit var engine: UiEngine
    private lateinit var privilegedRuntime: PrivilegedRuntime
    private lateinit var accessStep: View
    private var openSystemSettingsButton: MaterialButton? = null
    private var appInfoButton: MaterialButton? = null
    private var applyingAutoEnable = false

    private val main = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "simp-ui-setup").apply { isDaemon = true }
    }
    private val refresh = object : Runnable {
        override fun run() {
            render()
            main.postDelayed(this, 2000)
        }
    }
    private val privListener = Runnable { render() }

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
        privilegedRuntime = PrivilegedRuntime.get(this)

        findViewById<Switch>(R.id.uiSwitch).apply {
            isChecked = UiSetup.userEnabled(this@UiSettingsActivity)
            setOnCheckedChangeListener { _, checked ->
                UiSetup.setUserEnabled(this@UiSettingsActivity, checked)
                GatewayRuntime.get(this@UiSettingsActivity).connect()
                render()
            }
        }
        val list = findViewById<LinearLayout>(R.id.uiSteps)
        accessStep = SetupStep.add(list)

        val actions = SetupStep.actions(accessStep)
        openSystemSettingsButton = outlinedButton("Open settings").apply {
            setOnClickListener { attempt { startActivity(UiSetup.openAccessibilitySettingsIntent()) } }
        }
        actions.addView(openSystemSettingsButton)

        if (Build.VERSION.SDK_INT >= 33) {
            appInfoButton = outlinedButton("App info").apply {
                setOnClickListener { attempt { startActivity(UiSetup.openAppInfoIntent(this@UiSettingsActivity)) } }
            }
            actions.addView(appInfoButton)
        }

        findViewById<MaterialButton>(R.id.uiPrivilegedSetupButton).setOnClickListener {
            attempt { startActivity(UiSetup.openPrivilegedSetupIntent(this)) }
        }
    }

    override fun onResume() {
        super.onResume()
        privilegedRuntime.addListener(privListener)
        engine.refreshAlert()
        main.post(refresh)
    }

    override fun onPause() {
        main.removeCallbacks(refresh)
        privilegedRuntime.removeListener(privListener)
        super.onPause()
    }

    override fun onDestroy() {
        bg.shutdownNow()
        super.onDestroy()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun outlinedButton(label: String): MaterialButton = MaterialButton(
        this,
        null,
        com.google.android.material.R.attr.materialButtonOutlinedStyle,
    ).apply {
        text = label
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = (8 * resources.displayMetrics.density).toInt() }
    }

    private fun enableAccessibilityDirectly() {
        if (applyingAutoEnable) return
        applyingAutoEnable = true
        render()
        bg.execute {
            val result = runCatching {
                privilegedRuntime.setOwnAccessibilityServiceEnabled(
                    SimpAccessibilityService::class.java,
                    true,
                )
            }
            main.post {
                applyingAutoEnable = false
                val ok = result.getOrDefault(false)
                if (ok) {
                    UiSetup.setStealthDisabled(this, false)
                    GatewayRuntime.get(this).connect()
                } else {
                    val reason = result.exceptionOrNull()?.message ?: "Opening Accessibility settings instead"
                    Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
                    attempt { startActivity(UiSetup.openAccessibilitySettingsIntent()) }
                }
                render()
            }
        }
    }

    private fun render() {
        val on = engine.enabled()
        findViewById<View>(R.id.uiSetup).visibility = if (on) View.VISIBLE else View.GONE
        if (!on) return

        val accessGranted = UiSetup.hasAccessibilityAccess(this)
        val canAutoEnable = UiSetup.canAutoEnableAccessibility(this)
        val caption = when {
            accessGranted -> null
            canAutoEnable ->
                "Privileged access is available — tap Enable accessibility to turn on SIMP UI automation directly."
            Build.VERSION.SDK_INT >= 33 ->
                "Turn on SIMP UI automation in Accessibility settings. If Android blocks the toggle for a sideloaded APK, tap App info → ⋮ → Allow restricted settings first."
            else -> "Turn on SIMP UI automation in Accessibility settings"
        }

        val primaryLabel = when {
            canAutoEnable && applyingAutoEnable -> "Enabling…"
            canAutoEnable -> "Enable accessibility"
            else -> "Open settings"
        }

        SetupStep.bind(
            accessStep,
            1,
            "Allow accessibility access",
            caption,
            if (accessGranted) SetupStep.State.DONE else SetupStep.State.CURRENT,
            primaryLabel,
        ) {
            if (canAutoEnable) {
                enableAccessibilityDirectly()
            } else {
                attempt { startActivity(UiSetup.openAccessibilitySettingsIntent()) }
            }
        }
        SetupStep.action(accessStep).isEnabled = !applyingAutoEnable
        openSystemSettingsButton?.visibility =
            if (!accessGranted && canAutoEnable) View.VISIBLE else View.GONE
        appInfoButton?.visibility =
            if (!accessGranted && !canAutoEnable && Build.VERSION.SDK_INT >= 33) View.VISIBLE else View.GONE

        val health = engine.health()
        val status = health.get("status").asString
        val apiLevel = health.get("apiLevel").asInt
        val screenshotSupported = health.get("screenshotSupported").asBoolean
        val privilegedReady = health.get("privilegedReady").asBoolean
        val writeSecureSettings = health.get("writeSecureSettings").asBoolean

        findViewById<TextView>(R.id.uiStatusText).text = when (status) {
            "ready" -> "Ready"
            "access_denied" -> "Accessibility access required"
            "disconnected" -> "Waiting for accessibility service to connect"
            else -> "UI automation is off"
        }

        val privSummary = when {
            privilegedReady && writeSecureSettings -> "Wake & stealth ready"
            privilegedReady -> "Screen wake ready"
            writeSecureSettings -> "Stealth toggle ready"
            else -> "Wake & stealth optional"
        }
        findViewById<TextView>(R.id.uiCapabilitiesText).text =
            "API $apiLevel \u00B7 Screenshots ${if (screenshotSupported) "supported" else "require Android 11+"} \u00B7 $privSummary"

        findViewById<MaterialButton>(R.id.uiPrivilegedSetupButton).text =
            if (privilegedReady && writeSecureSettings) "Privileged access active"
            else "Set up screen wake & stealth"
    }

    private fun attempt(run: () -> Unit) {
        try {
            run()
        } catch (e: Exception) {
            Toast.makeText(this, e.message ?: "Unable to open settings", Toast.LENGTH_LONG).show()
        }
    }
}
