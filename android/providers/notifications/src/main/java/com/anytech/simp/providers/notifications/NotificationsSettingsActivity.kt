package com.anytech.simp.providers.notifications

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

/** Explicit local consent for Android Notification Access. Filter settings arrive via notifications.configure. */
class NotificationsSettingsActivity : AppCompatActivity() {
    private lateinit var engine: NotificationsEngine
    private lateinit var accessStep: View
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
        setContentView(R.layout.activity_notifications_settings)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            title = "Notification mirroring"
            setDisplayHomeAsUpEnabled(true)
        }
        engine = NotificationsEngine.get(this)

        findViewById<Switch>(R.id.notificationsSwitch).apply {
            isChecked = engine.enabled()
            setOnCheckedChangeListener { _, checked ->
                engine.setEnabled(checked)
                GatewayRuntime.get(this@NotificationsSettingsActivity).connect()
                render()
            }
        }
        val list = findViewById<LinearLayout>(R.id.notificationsSteps)
        accessStep = SetupStep.add(list)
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
        findViewById<View>(R.id.notificationsSetup).visibility = if (on) View.VISIBLE else View.GONE
        if (!on) return

        val accessGranted = NotificationsSetup.hasNotificationAccess(this)
        SetupStep.bind(
            accessStep,
            1,
            "Allow notification access",
            if (accessGranted) null else "Turn on notification access for SIMP in system settings",
            if (accessGranted) SetupStep.State.DONE else SetupStep.State.CURRENT,
            "Open settings",
        ) {
            attempt { startActivity(NotificationsSetup.openAccessSettingsIntent()) }
        }

        val health = engine.health()
        val status = health.get("status").asString
        val activeCount = health.get("activeCount").asInt
        val filter = health.getAsJsonObject("filter")
        val allowCount = filter.get("allowPackagesCount").asInt
        val denyCount = filter.get("denyPackagesCount").asInt
        val includeOngoing = filter.get("includeOngoing").asBoolean
        val maxTextLength = filter.get("maxTextLength").asInt

        findViewById<TextView>(R.id.notificationsStatusText).text = when (status) {
            "ready" -> "Ready ($activeCount active)"
            "access_required" -> "Notification access required"
            "listener_disconnected" -> "Waiting for notification listener to connect"
            "grant_required" -> "Waiting for server notifications grant"
            else -> "Notification mirroring is off"
        }
        findViewById<TextView>(R.id.notificationsFilterText).text =
            "Filter: $allowCount allowed, $denyCount denied \u00B7 ongoing ${if (includeOngoing) "on" else "off"} \u00B7 max $maxTextLength chars"
    }

    private fun attempt(run: () -> Unit) {
        try {
            run()
        } catch (e: Exception) {
            Toast.makeText(this, e.message ?: "Unable to open settings", Toast.LENGTH_LONG).show()
        }
    }
}
