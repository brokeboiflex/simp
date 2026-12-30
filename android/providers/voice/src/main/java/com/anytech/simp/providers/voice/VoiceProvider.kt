package com.anytech.simp.providers.voice

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.LayoutInflater
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.anytech.simp.core.AppTabContract
import com.anytech.simp.core.CapabilityProvider
import com.anytech.simp.core.GatewayRuntime
import com.google.gson.JsonObject

class VoiceProvider : CapabilityProvider {
    private var engine: VoiceEngine? = null
    override fun name() = "voice"
    override fun tabId() = AppTabContract.TAB_CALLS
    override fun createTab(activity: Activity, navigator: AppTabContract.Navigator): AppTabContract.TabController =
        CallsTabController(activity, navigator)

    override fun start(context: Context, host: GatewayRuntime) { engine = VoiceEngine.get(context); engine!!.start(host) }
    override fun execute(type: String, params: JsonObject): JsonObject = requireNotNull(engine).execute(type, params)
    override fun health(): JsonObject = engine?.health() ?: JsonObject().apply { addProperty("status", "Voice has not started") }
    override fun grantsChanged(granted: Boolean) { engine?.grants(granted) }
    override fun attachSettings(activity: Activity, container: LinearLayout) {
        val section = LayoutInflater.from(activity).inflate(R.layout.voice_settings_entry, container, false)
        val state = section.findViewById<TextView>(R.id.voiceEntryState)
        val button = section.findViewById<Button>(R.id.openVoiceSetupButton)
        button.setOnClickListener { activity.startActivity(Intent(activity, VoiceSettingsActivity::class.java)) }
        val render = {
            val on = VoiceEngine.get(activity).enabled()
            val ready = VoiceSetup.complete(activity)
            state.text = when { !on -> "Off"; !ready -> "Needs setup"; else -> "On" }
            button.text = if (on && ready) "Open" else "Set up"
        }
        render()
        // Coming back from voice setup returns focus to the host's window.
        section.viewTreeObserver.addOnWindowFocusChangeListener { focused -> if (focused) render() }
        container.addView(section)
    }
    override fun stop() { engine?.stop() }
}
