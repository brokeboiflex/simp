package com.anytech.simp.providers.signals

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.LayoutInflater
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.google.gson.JsonObject
import com.anytech.simp.core.CapabilityProvider
import com.anytech.simp.core.GatewayRuntime

class SignalsProvider : CapabilityProvider {
    private var engine: SignalsEngine? = null

    override fun name() = "signals"

    override fun start(context: Context, host: GatewayRuntime) {
        engine = SignalsEngine.get(context)
        engine!!.start(host)
    }

    override fun execute(type: String, params: JsonObject): JsonObject =
        requireNotNull(engine).execute(type, params)

    override fun health(): JsonObject =
        engine?.health() ?: JsonObject().apply {
            addProperty("enabled", false)
            addProperty("status", "stopped")
        }

    override fun grantsChanged(granted: Boolean) {
        engine?.grants(granted)
    }

    override fun attachSettings(activity: Activity, container: LinearLayout) {
        val section = LayoutInflater.from(activity).inflate(R.layout.signals_settings_entry, container, false)
        val state = section.findViewById<TextView>(R.id.signalsEntryState)
        val button = section.findViewById<Button>(R.id.openSignalsSetupButton)
        button.setOnClickListener {
            activity.startActivity(Intent(activity, SignalsSettingsActivity::class.java))
        }
        val render = {
            val on = SignalsEngine.get(activity).enabled()
            val ready = SignalsSetup.hasPhonePermissions(activity)
            state.text = when {
                !on -> "Off"
                !ready -> "Needs setup"
                else -> "On"
            }
            button.text = if (on && ready) "Open" else "Set up"
        }
        render()
        // Coming back from signals setup returns focus to the host's window.
        section.viewTreeObserver.addOnWindowFocusChangeListener { focused -> if (focused) render() }
        container.addView(section)
    }

    override fun stop() {
        engine?.stop()
    }
}
