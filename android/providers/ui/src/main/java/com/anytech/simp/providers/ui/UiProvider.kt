package com.anytech.simp.providers.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.LayoutInflater
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.anytech.simp.core.CapabilityProvider
import com.anytech.simp.core.GatewayRuntime
import com.google.gson.JsonNull
import com.google.gson.JsonObject

class UiProvider : CapabilityProvider {
    @Volatile
    private var engine: UiEngine? = null

    override fun name() = "ui"

    override fun start(context: Context, host: GatewayRuntime) {
        engine = UiEngine.get(context)
        engine!!.start(host)
    }

    override fun execute(type: String, params: JsonObject): JsonObject =
        requireNotNull(engine) { "UI provider has not started" }.execute(type, params)

    override fun executeAsync(type: String, params: JsonObject, callback: CapabilityProvider.ResultCallback) {
        val current = engine
        if (current == null) {
            callback.failed("UI provider has not started")
            return
        }
        current.executeAsync(type, params, callback)
    }

    override fun health(): JsonObject = engine?.health() ?: JsonObject().apply {
        addProperty("enabled", false)
        addProperty("accessibilityGranted", false)
        addProperty("serviceConnected", false)
        addProperty("screenshotSupported", Build.VERSION.SDK_INT >= 30)
        addProperty("privilegedReady", false)
        addProperty("writeSecureSettings", false)
        addProperty("apiLevel", Build.VERSION.SDK_INT)
        addProperty("status", "disabled")
        add("activePackage", JsonNull.INSTANCE)
    }

    override fun grantsChanged(granted: Boolean) {
        engine?.grants(granted)
    }

    override fun attachSettings(activity: Activity, container: LinearLayout) {
        val section = LayoutInflater.from(activity).inflate(R.layout.ui_settings_entry, container, false)
        val state = section.findViewById<TextView>(R.id.uiEntryState)
        val button = section.findViewById<Button>(R.id.openUiSetupButton)
        button.setOnClickListener { activity.startActivity(Intent(activity, UiSettingsActivity::class.java)) }
        val render = {
            val on = UiEngine.get(activity).enabled()
            val ready = UiSetup.hasAccessibilityAccess(activity)
            state.text = when {
                !on -> "Off"
                !ready -> "Needs setup"
                else -> "On"
            }
            button.text = if (on && ready) "Open" else "Set up"
        }
        render()
        // Coming back from accessibility settings returns focus to the host's window.
        section.viewTreeObserver.addOnWindowFocusChangeListener { focused -> if (focused) render() }
        container.addView(section)
    }

    override fun stop() {
        engine?.stop()
    }
}
