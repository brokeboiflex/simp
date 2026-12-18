package com.anytech.simp.providers.notifications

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

class NotificationsProvider : CapabilityProvider {
    @Volatile
    private var engine: NotificationsEngine? = null

    override fun name() = "notifications"

    override fun start(context: Context, host: GatewayRuntime) {
        engine = NotificationsEngine.get(context)
        engine!!.start(host)
    }

    override fun execute(type: String, params: JsonObject): JsonObject =
        requireNotNull(engine) { "Notifications provider has not started" }.execute(type, params)

    override fun health(): JsonObject = engine?.health() ?: JsonObject().apply {
        addProperty("enabled", false)
        addProperty("accessGranted", false)
        addProperty("listenerConnected", false)
        addProperty("activeCount", 0)
        addProperty("status", "disabled")
        add("filter", JsonObject().apply {
            addProperty("allowPackagesCount", 0)
            addProperty("denyPackagesCount", 0)
            addProperty("includeOngoing", false)
            addProperty("maxTextLength", NotificationFilter.DEFAULT_TEXT_LENGTH)
        })
    }

    override fun grantsChanged(granted: Boolean) {
        engine?.grants(granted)
    }

    override fun attachSettings(activity: Activity, container: LinearLayout) {
        val section = LayoutInflater.from(activity).inflate(R.layout.notifications_settings_entry, container, false)
        val state = section.findViewById<TextView>(R.id.notificationsEntryState)
        val button = section.findViewById<Button>(R.id.openNotificationsSetupButton)
        button.setOnClickListener { activity.startActivity(Intent(activity, NotificationsSettingsActivity::class.java)) }
        val render = {
            val on = NotificationsEngine.get(activity).enabled()
            val ready = NotificationsSetup.hasNotificationAccess(activity)
            state.text = when {
                !on -> "Off"
                !ready -> "Needs setup"
                else -> "On"
            }
            button.text = if (on && ready) "Open" else "Set up"
        }
        render()
        // Coming back from notification settings returns focus to the host's window.
        section.viewTreeObserver.addOnWindowFocusChangeListener { focused -> if (focused) render() }
        container.addView(section)
    }

    override fun stop() {
        engine?.stop()
    }
}
