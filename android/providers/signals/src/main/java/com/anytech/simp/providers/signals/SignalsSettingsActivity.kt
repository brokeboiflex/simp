package com.anytech.simp.providers.signals

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.Window
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.gson.JsonObject
import com.anytech.simp.core.GatewayRuntime
import com.anytech.simp.core.SetupStep

/** Explicit local consent for signals & log sync. Never grants permissions silently. */
class SignalsSettingsActivity : AppCompatActivity() {
    private lateinit var engine: SignalsEngine
    private lateinit var steps: List<View>
    private var phoneBlocked = false
    private var callLogBlocked = false
    private var smsLogBlocked = false
    private var resumed = false
    private var snapshotInFlight = false
    private val main = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            if (!resumed) return
            render()
            main.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportRequestWindowFeature(Window.FEATURE_NO_TITLE) // host theme has an action bar; layout brings its own toolbar
        setContentView(R.layout.activity_signals_settings)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            title = "Signals & logs"
            setDisplayHomeAsUpEnabled(true)
        }
        engine = SignalsEngine.get(this)

        findViewById<Switch>(R.id.signalsSwitch).apply {
            isChecked = engine.enabled()
            setOnCheckedChangeListener { _, checked ->
                engine.setEnabled(checked)
                GatewayRuntime.get(this@SignalsSettingsActivity).connect()
                render()
            }
        }
        val list = findViewById<LinearLayout>(R.id.signalsSteps)
        steps = List(3) { SetupStep.add(list) }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        main.post(refresh)
    }

    override fun onPause() {
        resumed = false
        main.removeCallbacks(refresh)
        super.onPause()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val blocked = permissions.any {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED && !shouldShowRequestPermissionRationale(it)
        }
        when (requestCode) {
            REQ_PHONE -> phoneBlocked = blocked
            REQ_CALL_LOG -> callLogBlocked = blocked
            REQ_SMS_LOG -> smsLogBlocked = blocked
            else -> return
        }
        engine.refreshNow()
        render()
    }

    private fun render() {
        val on = engine.enabled()
        findViewById<View>(R.id.signalsSetup).visibility = if (on) View.VISIBLE else View.GONE
        if (!on) return

        val phoneDone = SignalsSetup.hasPhonePermissions(this)
        val callLogDone = SignalsSetup.hasCallLogPermission(this)
        val smsLogDone = SignalsSetup.hasSmsLogPermission(this)

        bindPermissionStep(
            row = steps[0],
            number = 1,
            title = "Allow phone & SIM status",
            caption = "Reports SIM slots, carrier, and cellular signal",
            done = phoneDone,
            blocked = phoneBlocked,
            permissions = SignalsSetup.phonePermissions,
            requestCode = REQ_PHONE,
        )
        bindPermissionStep(
            row = steps[1],
            number = 2,
            title = "Allow call log sync",
            caption = "Optional: allows authorized callers to read call history",
            done = callLogDone,
            blocked = callLogBlocked,
            permissions = arrayOf(Manifest.permission.READ_CALL_LOG),
            requestCode = REQ_CALL_LOG,
        )
        bindPermissionStep(
            row = steps[2],
            number = 3,
            title = "Allow SMS log sync",
            caption = "Optional: allows authorized callers to read SMS history",
            done = smsLogDone,
            blocked = smsLogBlocked,
            permissions = arrayOf(Manifest.permission.READ_SMS),
            requestCode = REQ_SMS_LOG,
        )

        requestLiveStatus()
    }

    private fun bindPermissionStep(
        row: View,
        number: Int,
        title: String,
        caption: String,
        done: Boolean,
        blocked: Boolean,
        permissions: Array<String>,
        requestCode: Int,
    ) {
        val state = if (done) SetupStep.State.DONE else SetupStep.State.CURRENT
        val actionLabel = if (blocked) "Open app settings" else "Allow"
        SetupStep.bind(row, number, title, if (done) null else caption, state, actionLabel) {
            attempt {
                if (blocked) {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                } else {
                    requestPermissions(permissions, requestCode)
                }
            }
        }
    }

    private fun requestLiveStatus() {
        if (snapshotInFlight) return
        snapshotInFlight = true
        engine.snapshotAsync { snap ->
            snapshotInFlight = false
            if (snap == null || !resumed || isFinishing || isDestroyed || !engine.enabled()) return@snapshotAsync
            bindLiveStatus(snap)
        }
    }

    private fun bindLiveStatus(snap: JsonObject) {
        val battery = snap.getAsJsonObject("battery")
        val network = snap.getAsJsonObject("network")
        val sims = snap.getAsJsonArray("sims")
        val perms = snap.getAsJsonObject("permissions")

        val levelEl = battery.get("level")
        val levelLabel = if (levelEl != null && levelEl.isJsonPrimitive && levelEl.asJsonPrimitive.isNumber) {
            "${levelEl.asInt}%"
        } else {
            "unknown"
        }
        val charging = battery.get("charging")?.asBoolean == true
        val chargeType = battery.get("chargeType")?.asString ?: "none"
        val batteryText = if (charging) {
            if (chargeType != "none" && chargeType != "unknown") "Battery $levelLabel (charging, $chargeType)"
            else "Battery $levelLabel (charging)"
        } else {
            "Battery $levelLabel"
        }

        val connected = network.get("connected")?.asBoolean == true
        val transport = network.get("transport")?.asString ?: "none"
        val networkText = if (!connected) {
            "Offline"
        } else {
            when (transport) {
                "wifi" -> "Wi-Fi"
                "cellular" -> "Cellular"
                "ethernet" -> "Ethernet"
                "vpn" -> "VPN"
                else -> transport
            }
        }

        findViewById<TextView>(R.id.signalsStatusText).text = "$batteryText \u00B7 $networkText"

        val hasPhoneState = perms.get("phoneState")?.asBoolean == true
        val simsText = if (!hasPhoneState) {
            "Grant phone access to read SIM & carrier status"
        } else if (sims.size() == 0) {
            "0 active SIMs"
        } else {
            val carriers = (0 until sims.size()).map { idx ->
                val sim = sims.get(idx).asJsonObject
                val num = sim.get("simNumber")?.asInt ?: (idx + 1)
                val carrierEl = sim.get("carrierName")
                val carrier = if (carrierEl != null && carrierEl.isJsonPrimitive && carrierEl.asJsonPrimitive.isString) {
                    carrierEl.asString
                } else {
                    "SIM $num"
                }
                val netType = sim.get("networkType")?.asString
                if (!netType.isNullOrBlank() && netType != "UNKNOWN") "$carrier ($netType)" else carrier
            }
            val noun = if (sims.size() == 1) "active SIM" else "active SIMs"
            "${sims.size()} $noun: ${carriers.joinToString(", ")}"
        }
        findViewById<TextView>(R.id.signalsSimsText).text = simsText
    }

    private fun attempt(run: () -> Unit) {
        try {
            run()
        } catch (e: Exception) {
            Toast.makeText(this, e.message, Toast.LENGTH_LONG).show()
        }
    }

    private companion object {
        const val REQ_PHONE = 80
        const val REQ_CALL_LOG = 81
        const val REQ_SMS_LOG = 82
    }
}
