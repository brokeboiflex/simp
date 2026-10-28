package com.vernu.sms.providers.voice

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.widget.Button
import android.widget.LinearLayout
import com.google.gson.JsonObject
import com.vernu.sms.core.CapabilityProvider
import com.vernu.sms.core.GatewayRuntime

class VoiceProvider : CapabilityProvider {
    private var engine: VoiceEngine? = null
    override fun name() = "voice"
    override fun start(context: Context, host: GatewayRuntime) { engine = VoiceEngine.get(context); engine!!.start(host) }
    override fun execute(type: String, params: JsonObject): JsonObject = requireNotNull(engine).execute(type, params)
    override fun health(): JsonObject = engine?.health() ?: JsonObject().apply { addProperty("status", "Voice has not started") }
    override fun grantsChanged(granted: Boolean) { engine?.grants(granted) }
    override fun attachSettings(activity: Activity, container: LinearLayout) {
        container.addView(Button(activity).apply {
            text = "Voice gateway setup"
            setOnClickListener { activity.startActivity(Intent(activity, VoiceSettingsActivity::class.java)) }
        })
    }
    override fun stop() { engine?.stop() }
}
