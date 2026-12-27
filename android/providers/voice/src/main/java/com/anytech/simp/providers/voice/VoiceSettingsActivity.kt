package com.anytech.simp.providers.voice

import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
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
import com.anytech.simp.core.GatewayRuntime
import com.anytech.simp.core.SetupStep
import com.anytech.simp.privileged.PrivilegedRuntime
import com.anytech.simp.privileged.PrivilegedSetupActivity

/** Explicit local consent. No silent role, appops, or permission changes. SIP settings arrive as voice.configure. */
class VoiceSettingsActivity : AppCompatActivity() {
    private class Step(val caption: String?, val action: String, val run: () -> Unit)

    private lateinit var engine: VoiceEngine
    private lateinit var runtime: PrivilegedRuntime
    private lateinit var steps: List<View>
    private var permissionsBlocked = false
    private val main = Handler(Looper.getMainLooper())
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
        setContentView(R.layout.activity_voice_settings)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            title = "Voice calls"
            setDisplayHomeAsUpEnabled(true)
        }
        runtime = PrivilegedRuntime.get(this)
        engine = VoiceEngine.get(this)
        engine.start(GatewayRuntime.get(this))

        val supported = Build.VERSION.SDK_INT >= 30
        findViewById<View>(R.id.voiceUnavailableText).visibility = if (supported) View.GONE else View.VISIBLE
        findViewById<Switch>(R.id.voiceSwitch).apply {
            isChecked = engine.enabled()
            isEnabled = supported || isChecked
            setOnCheckedChangeListener { _, checked ->
                engine.setEnabled(checked)
                GatewayRuntime.get(this@VoiceSettingsActivity).connect()
                render()
            }
        }
        val list = findViewById<LinearLayout>(R.id.voiceSteps)
        steps = List(3) { SetupStep.add(list) }
    }

    override fun onResume() {
        super.onResume()
        runtime.addListener(privListener)
        main.post(refresh)
    }

    override fun onPause() {
        main.removeCallbacks(refresh)
        runtime.removeListener(privListener)
        super.onPause()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != PERMISSIONS) return
        // Denied without a rationale means "don't ask again": only system settings can grant it now.
        permissionsBlocked = permissions.any {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED && !shouldShowRequestPermissionRationale(it)
        }
        render()
    }

    private fun render() {
        val on = engine.enabled()
        findViewById<View>(R.id.voiceSetup).visibility = if (on) View.VISIBLE else View.GONE
        if (!on) return

        val done = booleanArrayOf(
            VoiceSetup.permissionsGranted(this),
            VoiceSetup.isDialer(this),
            VoiceSetup.privilegedReady(this),
        )
        val current = done.indexOfFirst { !it }
        fun state(i: Int) = when {
            done[i] -> SetupStep.State.DONE
            i == current -> SetupStep.State.CURRENT
            else -> SetupStep.State.LATER
        }
        val access = Step(null, if (permissionsBlocked) "Open app settings" else "Allow") {
            if (permissionsBlocked) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            } else {
                requestPermissions(VoiceSetup.permissions, PERMISSIONS)
            }
        }
        val dialer = Step(null, "Select") {
            check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) { "Voice calls need Android 11 or newer" }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val rm = getSystemService(RoleManager::class.java)
                if (rm != null) {
                    startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_DIALER), 71)
                }
            } else {
                @Suppress("DEPRECATION")
                val changeDialer = Intent(android.telecom.TelecomManager.ACTION_CHANGE_DEFAULT_DIALER)
                    .putExtra(android.telecom.TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME, packageName)
                startActivityForResult(changeDialer, 71)
            }
        }
        val privileged = privilegedStep()
        val items = listOf(
            "Allow phone access" to access,
            "Set as default phone app" to dialer,
            "Enable privileged access" to privileged,
        )
        for ((i, pair) in items.withIndex()) {
            val (title, step) = pair
            SetupStep.bind(
                steps[i],
                i + 1,
                title,
                if (done[i]) null else step.caption,
                state(i),
                step.action,
            ) { attempt(step.run) }
        }

        val health = engine.health()
        findViewById<TextView>(R.id.statusText).text = health.get("status").asString
        findViewById<TextView>(R.id.sipText).apply {
            visibility = if (engine.prefs.contains("sip")) View.VISIBLE else View.GONE
            text = if (health.get("sipRegistered").asBoolean) "PBX registered" else "PBX not registered"
        }
    }

    private fun privilegedStep(): Step {
        val openSetup = { startActivity(Intent(this, PrivilegedSetupActivity::class.java)) }
        return when {
            runtime.isStartingBroker() -> Step("Connecting to Wireless debugging…", "Open setup", openSetup)
            runtime.isPaired() -> Step(
                "Connect to Wi-Fi and start SIMP's built-in privileged broker",
                "Start",
                openSetup,
            )
            else -> Step(
                "One-time Wireless debugging setup (no PC or Shizuku APK required)",
                "Set up",
                openSetup,
            )
        }
    }

    private fun attempt(run: () -> Unit) {
        try {
            run()
        } catch (e: Exception) {
            Toast.makeText(this, e.message, Toast.LENGTH_LONG).show()
        }
    }

    private companion object {
        const val PERMISSIONS = 70
    }
}
