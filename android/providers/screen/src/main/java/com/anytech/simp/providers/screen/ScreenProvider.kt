package com.anytech.simp.providers.screen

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

class ScreenProvider : CapabilityProvider {
    @Volatile
    private var engine: ScreenEngine? = null

    override fun name() = "screen"

    override fun start(context: Context, host: GatewayRuntime) {
        engine = ScreenEngine.get(context).also { it.start(host) }
    }

    override fun execute(type: String, params: JsonObject): JsonObject =
        requireNotNull(engine) { "Screen provider has not started" }.execute(type, params)

    override fun executeAsync(
        type: String,
        params: JsonObject,
        callback: CapabilityProvider.ResultCallback,
    ) {
        val current = engine
        if (current == null) {
            callback.failed("Screen provider has not started")
            return
        }
        current.executeAsync(type, params, callback)
    }

    override fun health(): JsonObject = engine?.health() ?: JsonObject().apply {
        addProperty("enabled", false)
        addProperty("privilegedReady", false)
        addProperty("streaming", false)
        add("activeSessionId", JsonNull.INSTANCE)
        addProperty("activeSessions", 0)
        addProperty("apiLevel", Build.VERSION.SDK_INT)
        addProperty("status", "disabled")
    }

    override fun grantsChanged(granted: Boolean) {
        engine?.grants(granted)
    }

    override fun attachSettings(activity: Activity, container: LinearLayout) {
        val section = LayoutInflater.from(activity).inflate(R.layout.screen_settings_entry, container, false)
        val state = section.findViewById<TextView>(R.id.screenEntryState)
        val button = section.findViewById<Button>(R.id.openScreenSetupButton)
        button.setOnClickListener {
            activity.startActivity(Intent(activity, ScreenSettingsActivity::class.java))
        }
        val render = {
            val currentEngine = ScreenEngine.get(activity)
            val on = currentEngine.enabled()
            val ready = ScreenSetup.isPrivilegedReady(activity)
            val activeCount = currentEngine.activeSessionIds().size
            state.text = when {
                !on -> "Off"
                !ready -> "Needs setup"
                activeCount > 0 -> "Streaming"
                else -> "On"
            }
            button.text = if (on && ready) "Open" else "Set up"
        }
        render()
        section.viewTreeObserver.addOnWindowFocusChangeListener { focused -> if (focused) render() }
        container.addView(section)
    }

    override fun stop() {
        engine?.stop()
    }
}
