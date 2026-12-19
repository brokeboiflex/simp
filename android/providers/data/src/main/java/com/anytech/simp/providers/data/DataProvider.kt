package com.anytech.simp.providers.data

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
import com.google.gson.JsonObject

class DataProvider : CapabilityProvider {
    @Volatile
    private var engine: DataEngine? = null

    override fun name(): String = "data"

    override fun start(context: Context, host: GatewayRuntime) {
        engine = DataEngine.get(context).also { it.start(host) }
    }

    override fun execute(type: String, params: JsonObject): JsonObject =
        requireNotNull(engine) { "Data provider has not started" }.execute(type, params)

    override fun executeAsync(
        type: String,
        params: JsonObject,
        callback: CapabilityProvider.ResultCallback,
    ) {
        val current = engine
        if (current == null) {
            callback.failed("Data provider has not started")
            return
        }
        current.executeAsync(type, params, callback)
    }

    override fun health(): JsonObject = engine?.health() ?: JsonObject().apply {
        addProperty("enabled", false)
        addProperty("contactsGranted", false)
        addProperty("storageAccess", "none")
        addProperty("privilegedReady", false)
        addProperty("apiLevel", Build.VERSION.SDK_INT)
        addProperty("status", "disabled")
    }

    override fun grantsChanged(granted: Boolean) {
        engine?.grants(granted)
    }

    override fun attachSettings(activity: Activity, container: LinearLayout) {
        val section = LayoutInflater.from(activity).inflate(R.layout.data_settings_entry, container, false)
        val state = section.findViewById<TextView>(R.id.dataEntryState)
        val button = section.findViewById<Button>(R.id.openDataSetupButton)
        button.setOnClickListener {
            activity.startActivity(Intent(activity, DataSettingsActivity::class.java))
        }
        val render = {
            val currentEngine = DataEngine.get(activity)
            val h = currentEngine.health()
            val on = h.get("enabled").asBoolean
            val status = h.get("status").asString
            val priv = h.get("privilegedReady").asBoolean
            state.text = when {
                !on -> "Off"
                status == "ready" && priv -> "On \u00B7 Privileged"
                status == "ready" -> "On"
                else -> "On \u00B7 Limited"
            }
            button.text = if (on) "Open" else "Set up"
        }
        render()
        section.viewTreeObserver.addOnWindowFocusChangeListener { focused -> if (focused) render() }
        container.addView(section)
    }

    override fun stop() {
        engine?.stop()
    }
}
