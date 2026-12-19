package com.anytech.simp.privileged

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.Window
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.anytech.simp.core.GatewayRuntime
import com.anytech.simp.core.SetupStep
import com.google.android.material.button.MaterialButton
import rikka.shizuku.Shizuku

/**
 * Guided 3-step on-device Wireless-ADB setup screen for SIMP's bundled `uid 2000`
 * [PrivilegedBroker] (shared across `voice`, `ui`, `screen`, and `data`), with external
 * Shizuku fallback visibility.
 */
class PrivilegedSetupActivity : AppCompatActivity() {
    private lateinit var runtime: PrivilegedRuntime
    private lateinit var steps: List<View>
    private lateinit var autoStartSwitch: Switch

    private var step1SecondaryDevBtn: MaterialButton? = null

    private lateinit var step2ManualToggleBtn: MaterialButton
    private lateinit var step2ManualBox: LinearLayout
    private lateinit var manualPairPortInput: EditText
    private lateinit var manualPairCodeInput: EditText
    private lateinit var manualPairSubmitBtn: MaterialButton
    private var showManualPairForm = false

    private lateinit var step3ManualToggleBtn: MaterialButton
    private lateinit var step3ManualBox: LinearLayout
    private lateinit var manualConnectPortInput: EditText
    private lateinit var manualConnectSubmitBtn: MaterialButton
    private var showManualConnectForm = false

    private var askedNotificationsThisSession = false
    private var suppressSwitchListener = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val periodicRefresh = object : Runnable {
        override fun run() {
            render()
            mainHandler.postDelayed(this, 2_000L)
        }
    }
    private val runtimeListener = Runnable { render() }

    private val pairingResultReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
            if (intent?.action != WirelessAdbPairingService.ACTION_PAIRING_RESULT) return
            val msg = intent.getStringExtra(WirelessAdbPairingService.EXTRA_PAIRING_MESSAGE)
            if (!msg.isNullOrBlank()) {
                Toast.makeText(this@PrivilegedSetupActivity, msg, Toast.LENGTH_LONG).show()
            }
            GatewayRuntime.get(this@PrivilegedSetupActivity).connect()
            render()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportRequestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(R.layout.activity_privileged_setup)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            title = getString(R.string.simp_priv_title)
            setDisplayHomeAsUpEnabled(true)
        }

        runtime = PrivilegedRuntime.get(this)

        val supportedR = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        findViewById<View>(R.id.simpPrivBelowRText).visibility = if (supportedR) View.GONE else View.VISIBLE

        autoStartSwitch = findViewById<Switch>(R.id.simpPrivAutoStartSwitch).apply {
            isChecked = runtime.isAutoStartEnabled()
            isEnabled = supportedR
            setOnCheckedChangeListener { _, checked ->
                if (!suppressSwitchListener) {
                    runtime.setAutoStartEnabled(checked)
                    render()
                }
            }
        }

        val stepContainer = findViewById<LinearLayout>(R.id.simpPrivSteps)
        steps = List(3) { SetupStep.add(stepContainer) }
        buildStep1Extras()
        buildStep2ManualForm()
        buildStep3ManualForm()
        bindFooterActions()
    }

    override fun onResume() {
        super.onResume()
        runtime.addListener(runtimeListener)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ContextCompat.registerReceiver(
                this,
                pairingResultReceiver,
                IntentFilter(WirelessAdbPairingService.ACTION_PAIRING_RESULT),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
        mainHandler.post(periodicRefresh)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(periodicRefresh)
        runtime.removeListener(runtimeListener)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                unregisterReceiver(pairingResultReceiver)
            } catch (_: Throwable) {
            }
        }
        super.onPause()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_POST_NOTIFICATIONS && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                showManualPairForm = true
            }
            launchPairingInSettings()
            render()
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun outlinedButton(label: String): MaterialButton = MaterialButton(
        this,
        null,
        com.google.android.material.R.attr.materialButtonOutlinedStyle,
    ).apply {
        text = label
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(8) }
    }

    private fun numericInput(hintText: String, maxLen: Int): EditText = EditText(this).apply {
        hint = hintText
        inputType = InputType.TYPE_CLASS_NUMBER
        filters = arrayOf(InputFilter.LengthFilter(maxLen))
        isSingleLine = true
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(8) }
    }

    private fun buildStep1Extras() {
        val actions = SetupStep.actions(steps[0])
        step1SecondaryDevBtn = outlinedButton(getString(R.string.simp_priv_action_dev_options)).apply {
            setOnClickListener { attempt { SettingsNavigator.openWirelessDebugging(this@PrivilegedSetupActivity) } }
        }
        actions.addView(step1SecondaryDevBtn)
    }

    private fun buildStep2ManualForm() {
        val actions = SetupStep.actions(steps[1])
        step2ManualToggleBtn = outlinedButton(getString(R.string.simp_priv_action_manual_pair_toggle)).apply {
            setOnClickListener {
                showManualPairForm = !showManualPairForm
                render()
            }
        }
        actions.addView(step2ManualToggleBtn)

        step2ManualBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) }
        }
        manualPairPortInput = numericInput(getString(R.string.simp_priv_manual_port_hint), 5)
        manualPairCodeInput = numericInput(getString(R.string.simp_priv_manual_code_hint), 6)
        manualPairSubmitBtn = outlinedButton(getString(R.string.simp_priv_action_pair_now)).apply {
            setOnClickListener { submitManualPairing() }
        }
        step2ManualBox.addView(manualPairPortInput)
        step2ManualBox.addView(manualPairCodeInput)
        step2ManualBox.addView(manualPairSubmitBtn)
        actions.addView(step2ManualBox)
    }

    private fun buildStep3ManualForm() {
        val actions = SetupStep.actions(steps[2])
        step3ManualToggleBtn = outlinedButton(getString(R.string.simp_priv_action_manual_connect_toggle)).apply {
            setOnClickListener {
                showManualConnectForm = !showManualConnectForm
                render()
            }
        }
        actions.addView(step3ManualToggleBtn)

        step3ManualBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) }
        }
        manualConnectPortInput = numericInput(getString(R.string.simp_priv_connect_port_hint), 5)
        manualConnectSubmitBtn = outlinedButton(getString(R.string.simp_priv_action_connect_port)).apply {
            setOnClickListener { submitManualConnectPort() }
        }
        step3ManualBox.addView(manualConnectPortInput)
        step3ManualBox.addView(manualConnectSubmitBtn)
        actions.addView(step3ManualBox)
    }

    private fun bindFooterActions() {
        findViewById<MaterialButton>(R.id.simpPrivRetryGrantsBtn).setOnClickListener {
            runtime.retrySelfGrantsAsync { outcome ->
                Toast.makeText(this, outcome.message, Toast.LENGTH_LONG).show()
                render()
            }
        }
        findViewById<MaterialButton>(R.id.simpPrivAllowShizukuBtn).setOnClickListener {
            attempt { Shizuku.requestPermission(REQ_SHIZUKU_PERMISSION) }
        }
        findViewById<MaterialButton>(R.id.simpPrivRepairBtn).setOnClickListener {
            runtime.markPaired(false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                onPairInSettingsClicked()
            }
            render()
        }
    }

    private fun onPairInSettingsClicked() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !askedNotificationsThisSession
        ) {
            askedNotificationsThisSession = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_POST_NOTIFICATIONS)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            showManualPairForm = true
        }
        launchPairingInSettings()
    }

    private fun launchPairingInSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        WirelessAdbPairingService.start(this)
        attempt { SettingsNavigator.openWirelessDebugging(this) }
    }

    private fun submitManualPairing() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val portText = manualPairPortInput.text?.toString()?.trim().orEmpty()
        val codeText = manualPairCodeInput.text?.toString()?.trim().orEmpty()
        val port = portText.toIntOrNull()
        if (port == null || port !in 1..65535) {
            Toast.makeText(this, "Enter a valid pairing port (1–65535)", Toast.LENGTH_SHORT).show()
            return
        }
        if (!codeText.matches(Regex("^\\d{6}$"))) {
            Toast.makeText(this, "Enter the 6-digit pairing code", Toast.LENGTH_SHORT).show()
            return
        }
        val host = runtime.discoveredPairingEndpoint()?.takeIf { it.second == port }?.first ?: "127.0.0.1"
        manualPairSubmitBtn.isEnabled = false
        runtime.pairManuallyAsync(host, port, codeText) { success, message ->
            manualPairSubmitBtn.isEnabled = true
            if (success) {
                manualPairCodeInput.setText("")
                showManualPairForm = false
                GatewayRuntime.get(this).connect()
            }
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            render()
        }
    }

    private fun submitManualConnectPort() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val port = manualConnectPortInput.text?.toString()?.trim().orEmpty().toIntOrNull()
        if (port == null || port !in 1..65535) {
            Toast.makeText(this, "Enter a valid Wireless debugging port (1–65535)", Toast.LENGTH_SHORT).show()
            return
        }
        manualConnectSubmitBtn.isEnabled = false
        runtime.startViaWirelessAdbAsync(explicitPort = port) { outcome ->
            manualConnectSubmitBtn.isEnabled = true
            if (outcome.success) {
                showManualConnectForm = false
                GatewayRuntime.get(this).connect()
            }
            Toast.makeText(this, outcome.message, Toast.LENGTH_LONG).show()
            render()
        }
    }

    private fun render() {
        val supportedR = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val brokerActive = runtime.isBrokerConnected()
        val wssGranted = runtime.hasWriteSecureSettings()
        val paired = runtime.isPaired()
        val devEnabled = SettingsNavigator.isDeveloperOptionsEnabled(this)
        val wadbEnabled = SettingsNavigator.isWirelessDebuggingEnabled(this)
        val isXiaomi = SettingsNavigator.isXiaomiFamily()
        val extShizukuRunning = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
        val extShizukuAllowed = runtime.isExternalShizukuAllowed()

        suppressSwitchListener = true
        autoStartSwitch.isChecked = runtime.isAutoStartEnabled()
        suppressSwitchListener = false

        val stepContainer = findViewById<View>(R.id.simpPrivSteps)
        stepContainer.visibility = if (supportedR) View.VISIBLE else View.GONE

        if (supportedR) {
            val step1Done = brokerActive || (paired && wssGranted) || (devEnabled && wadbEnabled)
            val step2Done = brokerActive || paired
            val step3Done = brokerActive
            val done = booleanArrayOf(step1Done, step2Done, step3Done)
            val current = done.indexOfFirst { !it }
            fun stateOf(index: Int): SetupStep.State = when {
                done[index] -> SetupStep.State.DONE
                index == current -> SetupStep.State.CURRENT
                else -> SetupStep.State.LATER
            }

            // Step 1: Developer options & Wireless debugging (+ Xiaomi security settings hint)
            val step1Base = if (!devEnabled) {
                getString(R.string.simp_priv_step1_unlock_dev)
            } else {
                getString(R.string.simp_priv_step1_enable_wadb)
            }
            val step1Caption = if (step1Done) {
                null
            } else if (isXiaomi) {
                "$step1Base ${getString(R.string.simp_priv_step1_xiaomi_addon).trim()}"
            } else {
                step1Base
            }
            val step1Action = if (!devEnabled) {
                getString(R.string.simp_priv_action_about_phone)
            } else {
                getString(R.string.simp_priv_action_wireless_debugging)
            }
            SetupStep.bind(
                steps[0],
                1,
                getString(R.string.simp_priv_step1_title),
                step1Caption,
                stateOf(0),
                step1Action,
            ) {
                attempt {
                    if (!devEnabled) SettingsNavigator.openAboutPhone(this)
                    else SettingsNavigator.openWirelessDebugging(this)
                }
            }
            step1SecondaryDevBtn?.visibility =
                if (stateOf(0) == SetupStep.State.CURRENT && !devEnabled) View.VISIBLE else View.GONE

            // Step 2: Pair Wireless debugging
            val detected = runtime.discoveredPairingEndpoint()
            if (detected != null && manualPairPortInput.text.isNullOrBlank()) {
                manualPairPortInput.setText(detected.second.toString())
            }
            val step2Caption = if (step2Done) {
                null
            } else {
                runtime.currentPairingMessage() ?: getString(R.string.simp_priv_step2_caption)
            }
            SetupStep.bind(
                steps[1],
                2,
                getString(R.string.simp_priv_step2_title),
                step2Caption,
                stateOf(1),
                getString(R.string.simp_priv_action_pair_settings),
            ) {
                onPairInSettingsClicked()
            }
            step2ManualToggleBtn.text = getString(
                if (showManualPairForm) R.string.simp_priv_action_hide_manual
                else R.string.simp_priv_action_manual_pair_toggle,
            )
            step2ManualBox.visibility =
                if (stateOf(1) == SetupStep.State.CURRENT && showManualPairForm) View.VISIBLE else View.GONE

            // Step 3: Start privileged broker & arm reboot auto-start
            val step3Caption = if (step3Done) {
                null
            } else if (isXiaomi && runtime.hasXiaomiSecurityHint() && !wssGranted) {
                getString(R.string.simp_priv_step3_xiaomi_caption)
            } else {
                getString(R.string.simp_priv_step3_caption)
            }
            val starting = runtime.isStartingBroker()
            SetupStep.bind(
                steps[2],
                3,
                getString(R.string.simp_priv_step3_title),
                step3Caption,
                stateOf(2),
                if (starting) "Starting…" else getString(R.string.simp_priv_action_start_broker),
            ) {
                if (!runtime.isStartingBroker()) {
                    runtime.startViaWirelessAdbAsync { outcome ->
                        if (outcome.success) {
                            GatewayRuntime.get(this).connect()
                        }
                        Toast.makeText(this, outcome.message, Toast.LENGTH_LONG).show()
                        render()
                    }
                    render()
                }
            }
            SetupStep.action(steps[2]).isEnabled = !starting
            step3ManualToggleBtn.text = getString(
                if (showManualConnectForm) R.string.simp_priv_action_hide_manual
                else R.string.simp_priv_action_manual_connect_toggle,
            )
            step3ManualBox.visibility =
                if (stateOf(2) == SetupStep.State.CURRENT && showManualConnectForm) View.VISIBLE else View.GONE
        }

        // Status card
        val statusTitle = findViewById<TextView>(R.id.simpPrivStatusTitle)
        val statusDetail = findViewById<TextView>(R.id.simpPrivStatusDetail)

        statusTitle.text = when {
            brokerActive && wssGranted -> "Privileged broker active"
            brokerActive -> "Privileged broker active (manual reboot start)"
            runtime.isStartingBroker() -> "Starting privileged broker…"
            extShizukuAllowed -> "Ready via external Shizuku fallback"
            paired -> "Paired · Waiting to start broker"
            else -> "Privileged broker not running"
        }

        val detailParts = ArrayList<String>(4)
        if (brokerActive) {
            detailParts.add("uid 2000 connected")
            detailParts.add(if (wssGranted) "WRITE_SECURE_SETTINGS granted" else "WRITE_SECURE_SETTINGS not granted")
            if (wssGranted && runtime.isAutoStartEnabled()) {
                detailParts.add("Reboot auto-start armed")
            }
        } else if (extShizukuAllowed) {
            detailParts.add("External Shizuku v${safeShizukuVersion()} authorized")
            if (supportedR) {
                detailParts.add("Pair Wireless debugging above for single-APK reboot survival")
            }
        } else {
            detailParts.add("API ${Build.VERSION.SDK_INT}")
            runtime.lastMessage()?.let { detailParts.add(it) }
                ?: detailParts.add("Powers live screen, apps & files, wake, UI stealth, and call audio")
        }
        statusDetail.text = detailParts.joinToString(" · ")

        // Footer recovery actions
        findViewById<View>(R.id.simpPrivRetryGrantsBtn).visibility =
            if (brokerActive && !wssGranted) View.VISIBLE else View.GONE

        val showAllowShizuku = !brokerActive && extShizukuRunning && !extShizukuAllowed && safeShizukuVersion() >= 13
        findViewById<View>(R.id.simpPrivAllowShizukuBtn).visibility =
            if (showAllowShizuku) View.VISIBLE else View.GONE

        findViewById<View>(R.id.simpPrivRepairBtn).visibility =
            if (supportedR && paired) View.VISIBLE else View.GONE
    }

    private fun safeShizukuVersion(): Int = try {
        Shizuku.getVersion()
    } catch (_: Throwable) {
        0
    }

    private fun attempt(block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Toast.makeText(this, t.message ?: "Unable to open settings", Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        private const val REQ_POST_NOTIFICATIONS = 81
        private const val REQ_SHIZUKU_PERMISSION = 82
    }
}
