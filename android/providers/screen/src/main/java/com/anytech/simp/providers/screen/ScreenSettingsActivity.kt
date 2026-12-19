package com.anytech.simp.providers.screen

import android.os.Build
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
import com.anytech.simp.privileged.PrivilegedRuntime
import com.google.android.material.button.MaterialButton

/** Explicit local consent screen for live `scrcpy-server-v3.3.3` display streaming and remote input. */
class ScreenSettingsActivity : AppCompatActivity() {
    private lateinit var engine: ScreenEngine
    private lateinit var privilegedRuntime: PrivilegedRuntime
    private lateinit var privStep: View

    private val main = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            render()
            main.postDelayed(this, 2_000L)
        }
    }
    private val privListener = Runnable { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportRequestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(R.layout.activity_screen_settings)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            title = getString(R.string.simp_screen_title)
            setDisplayHomeAsUpEnabled(true)
        }
        engine = ScreenEngine.get(this)
        privilegedRuntime = PrivilegedRuntime.get(this)

        findViewById<Switch>(R.id.screenSwitch).apply {
            isChecked = ScreenSetup.userEnabled(this@ScreenSettingsActivity)
            setOnCheckedChangeListener { _, checked ->
                ScreenSetup.setUserEnabled(this@ScreenSettingsActivity, checked)
                GatewayRuntime.get(this@ScreenSettingsActivity).connect()
                render()
            }
        }

        val list = findViewById<LinearLayout>(R.id.screenSteps)
        privStep = SetupStep.add(list)

        findViewById<MaterialButton>(R.id.screenPrivilegedManageButton).setOnClickListener {
            attempt { startActivity(ScreenSetup.openPrivilegedSetupIntent(this)) }
        }
    }

    override fun onResume() {
        super.onResume()
        privilegedRuntime.addListener(privListener)
        engine.refreshAlert()
        main.post(refresh)
    }

    override fun onPause() {
        main.removeCallbacks(refresh)
        privilegedRuntime.removeListener(privListener)
        super.onPause()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun render() {
        val on = engine.enabled()
        findViewById<View>(R.id.screenSetup).visibility = if (on) View.VISIBLE else View.GONE
        if (!on) return

        val privReady = ScreenSetup.isPrivilegedReady(this)
        val paired = privilegedRuntime.isPaired()
        val supportedR = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

        val stepCaption = when {
            privReady -> null
            !supportedR -> getString(R.string.simp_screen_step_priv_below_r_caption)
            paired -> getString(R.string.simp_screen_step_priv_paired_caption)
            else -> getString(R.string.simp_screen_step_priv_unpaired_caption)
        }
        val actionLabel = if (supportedR && paired) {
            getString(R.string.simp_screen_action_start_priv)
        } else {
            getString(R.string.simp_screen_action_setup_priv)
        }

        SetupStep.bind(
            privStep,
            1,
            getString(R.string.simp_screen_step_priv_title),
            stepCaption,
            if (privReady) SetupStep.State.DONE else SetupStep.State.CURRENT,
            actionLabel,
        ) {
            attempt { startActivity(ScreenSetup.openPrivilegedSetupIntent(this)) }
        }

        val health = engine.health()
        val status = health.get("status").asString
        val apiLevel = health.get("apiLevel").asInt
        val activeIds = engine.activeSessionIds()
        val serverGranted = engine.hasServerGrant()

        findViewById<TextView>(R.id.screenStatusText).text = when (status) {
            "streaming" ->
                if (activeIds.size > 1) "Streaming (${activeIds.size} sessions)"
                else "Streaming live session"
            "privilege_unavailable" -> "Privileged access required"
            "ready" -> if (serverGranted) "Ready" else "Waiting for server screen grant"
            else -> "Screen streaming is off"
        }

        findViewById<TextView>(R.id.screenCapabilitiesText).text = if (activeIds.isNotEmpty()) {
            "API $apiLevel \u00B7 Active: ${activeIds.joinToString(", ")}"
        } else {
            "API $apiLevel \u00B7 scrcpy v3.3.3 \u00B7 H.264 / H.265 \u00B7 No audio"
        }

        findViewById<View>(R.id.screenPrivilegedManageButton).visibility =
            if (privReady) View.VISIBLE else View.GONE
    }

    private fun attempt(run: () -> Unit) {
        try {
            run()
        } catch (e: Exception) {
            Toast.makeText(this, e.message ?: "Unable to open settings", Toast.LENGTH_LONG).show()
        }
    }
}
