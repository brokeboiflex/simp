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
import android.util.TypedValue
import android.view.View
import android.view.Window
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.IdRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.anytech.simp.core.GatewayRuntime
import com.anytech.simp.core.SetupStep
import com.google.android.material.button.MaterialButton
import rikka.shizuku.Shizuku

/**
 * Guided 4-step on-device Wireless-ADB setup screen for SIMP's bundled `uid 2000`
 * [PrivilegedBroker] (shared across `voice`, `ui`, `screen`, and `data`), with explicit
 * reboot auto-start readiness confirmation and external Shizuku fallback visibility.
 */
class PrivilegedSetupActivity : AppCompatActivity() {
    private lateinit var runtime: PrivilegedRuntime
    private lateinit var steps: List<View>
    private lateinit var autoStartSwitch: Switch

    private lateinit var step1SecondaryBtn: MaterialButton
    private var currentStep1SecondaryAction = Step1SecondaryAction.NONE
    private var xiaomiSecurityAcknowledged = false

    private lateinit var step2ManualToggleBtn: MaterialButton
    private lateinit var step2ManualBox: LinearLayout
    private lateinit var manualPairPortInput: EditText
    private lateinit var manualPairCodeInput: EditText
    private lateinit var manualPairSubmitBtn: MaterialButton
    private var showManualPairForm = false
    private var lastAutoFilledPairingPort: Int? = null

    private lateinit var step3ManualToggleBtn: MaterialButton
    private lateinit var step3ManualBox: LinearLayout
    private lateinit var manualConnectPortInput: EditText
    private lateinit var manualConnectSubmitBtn: MaterialButton
    private var showManualConnectForm = false

    private lateinit var step4DevOptionsBtn: MaterialButton

    private var askedNotificationsThisSession = false
    private var suppressSwitchListener = false
    private var autoGrantInFlight = false
    private var autoGrantAttemptedThisResume = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val periodicRefresh = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            render()
            mainHandler.postDelayed(this, 2_000L)
        }
    }
    private val runtimeListener = Runnable {
        if (!isFinishing && !isDestroyed) {
            render()
        }
    }

    private val pairingResultReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (isFinishing || isDestroyed) return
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

        if (savedInstanceState != null) {
            xiaomiSecurityAcknowledged = savedInstanceState.getBoolean(STATE_XIAOMI_SECURITY_ACK, false)
            showManualPairForm = savedInstanceState.getBoolean(STATE_SHOW_MANUAL_PAIR_FORM, false)
            showManualConnectForm = savedInstanceState.getBoolean(STATE_SHOW_MANUAL_CONNECT_FORM, false)
            lastAutoFilledPairingPort = savedInstanceState
                .getInt(STATE_LAST_AUTO_FILLED_PAIR_PORT, -1)
                .takeIf { it in 1..65535 }
        }
        val stepContainer = findViewById<LinearLayout>(R.id.simpPrivSteps)
        steps = List(PrivilegedSetupChecklist.TOTAL_STEPS) { SetupStep.add(stepContainer) }
        buildStep1Extras()
        buildStep2ManualForm()
        buildStep3ManualForm()
        buildStep4Extras()
        bindFooterActions()
    }

    override fun onResume() {
        super.onResume()
        autoGrantAttemptedThisResume = false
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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_XIAOMI_SECURITY_ACK, xiaomiSecurityAcknowledged)
        outState.putBoolean(STATE_SHOW_MANUAL_PAIR_FORM, showManualPairForm)
        outState.putBoolean(STATE_SHOW_MANUAL_CONNECT_FORM, showManualConnectForm)
        outState.putInt(STATE_LAST_AUTO_FILLED_PAIR_PORT, lastAutoFilledPairingPort ?: -1)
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

    private fun resolveThemeDrawable(attr: Int): Int {
        val tv = TypedValue()
        theme.resolveAttribute(attr, tv, true)
        return tv.resourceId
    }

    private fun outlinedButton(@IdRes viewId: Int, label: String): MaterialButton = MaterialButton(
        this,
        null,
        com.google.android.material.R.attr.materialButtonOutlinedStyle,
    ).apply {
        id = viewId
        text = label
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(8) }
    }

    private fun numericInput(@IdRes viewId: Int, hintText: String, maxLen: Int): EditText = EditText(this).apply {
        id = viewId
        hint = hintText
        contentDescription = hintText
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
        step1SecondaryBtn = outlinedButton(
            R.id.simpPrivStep1SecondaryBtn,
            getString(R.string.simp_priv_action_dev_options),
        ).apply {
            setOnClickListener {
                when (currentStep1SecondaryAction) {
                    Step1SecondaryAction.OPEN_DEVELOPER_OPTIONS ->
                        attempt {
                            val highlight = if (SettingsNavigator.requiresXiaomiSecuritySettings(this@PrivilegedSetupActivity)) {
                                "security_adb_input"
                            } else {
                                "toggle_adb_wireless"
                            }
                            SettingsNavigator.openDeveloperOptions(this@PrivilegedSetupActivity, highlight)
                        }
                    Step1SecondaryAction.OPEN_WIRELESS_DEBUGGING ->
                        attempt {
                            SettingsNavigator.openWirelessDebugging(this@PrivilegedSetupActivity)
                        }
                    Step1SecondaryAction.ACKNOWLEDGE_XIAOMI_SECURITY -> {
                        xiaomiSecurityAcknowledged = true
                        render()
                    }
                    Step1SecondaryAction.NONE -> Unit
                }
            }
        }
        actions.addView(step1SecondaryBtn)
    }

    private fun buildStep2ManualForm() {
        val actions = SetupStep.actions(steps[1])
        step2ManualToggleBtn = outlinedButton(
            R.id.simpPrivStep2ManualToggleBtn,
            getString(R.string.simp_priv_action_manual_pair_toggle),
        ).apply {
            setOnClickListener {
                showManualPairForm = !showManualPairForm
                render()
            }
        }
        actions.addView(step2ManualToggleBtn)

        step2ManualBox = LinearLayout(this).apply {
            id = R.id.simpPrivStep2ManualBox
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) }
        }
        manualPairPortInput = numericInput(
            R.id.simpPrivManualPairPortInput,
            getString(R.string.simp_priv_manual_port_hint),
            5,
        )
        manualPairCodeInput = numericInput(
            R.id.simpPrivManualPairCodeInput,
            getString(R.string.simp_priv_manual_code_hint),
            6,
        )
        manualPairSubmitBtn = outlinedButton(
            R.id.simpPrivManualPairSubmitBtn,
            getString(R.string.simp_priv_action_pair_now),
        ).apply {
            setOnClickListener { submitManualPairing() }
        }
        step2ManualBox.addView(manualPairPortInput)
        step2ManualBox.addView(manualPairCodeInput)
        step2ManualBox.addView(manualPairSubmitBtn)
        actions.addView(step2ManualBox)
    }

    private fun buildStep3ManualForm() {
        val actions = SetupStep.actions(steps[2])
        step3ManualToggleBtn = outlinedButton(
            R.id.simpPrivStep3ManualToggleBtn,
            getString(R.string.simp_priv_action_manual_connect_toggle),
        ).apply {
            setOnClickListener {
                showManualConnectForm = !showManualConnectForm
                render()
            }
        }
        actions.addView(step3ManualToggleBtn)

        step3ManualBox = LinearLayout(this).apply {
            id = R.id.simpPrivStep3ManualBox
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) }
        }
        manualConnectPortInput = numericInput(
            R.id.simpPrivManualConnectPortInput,
            getString(R.string.simp_priv_connect_port_hint),
            5,
        )
        manualConnectSubmitBtn = outlinedButton(
            R.id.simpPrivManualConnectSubmitBtn,
            getString(R.string.simp_priv_action_connect_port),
        ).apply {
            setOnClickListener { submitManualConnectPort() }
        }
        step3ManualBox.addView(manualConnectPortInput)
        step3ManualBox.addView(manualConnectSubmitBtn)
        actions.addView(step3ManualBox)
    }

    private fun buildStep4Extras() {
        val actions = SetupStep.actions(steps[3])
        step4DevOptionsBtn = outlinedButton(
            R.id.simpPrivStep4DevOptionsBtn,
            getString(R.string.simp_priv_action_dev_options),
        ).apply {
            setOnClickListener {
                attempt {
                    SettingsNavigator.openDeveloperOptions(this@PrivilegedSetupActivity, "security_adb_input")
                }
            }
        }
        actions.addView(step4DevOptionsBtn)
    }

    private fun bindFooterActions() {
        findViewById<MaterialButton>(R.id.simpPrivBatteryBtn).setOnClickListener {
            attempt { SettingsNavigator.openBatteryOptimizationExemption(this) }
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
            if (isFinishing || isDestroyed) return@pairManuallyAsync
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
            if (isFinishing || isDestroyed) return@startViaWirelessAdbAsync
            manualConnectSubmitBtn.isEnabled = true
            if (outcome.success) {
                showManualConnectForm = false
                GatewayRuntime.get(this).connect()
            }
            Toast.makeText(this, outcome.message, Toast.LENGTH_LONG).show()
            render()
        }
    }

    private fun retryGrantsAndVerify(userInitiated: Boolean) {
        if (autoGrantInFlight) return
        autoGrantInFlight = true
        render()
        runtime.retrySelfGrantsAsync { outcome ->
            autoGrantInFlight = false
            if (isFinishing || isDestroyed) return@retrySelfGrantsAsync
            if (outcome.success) {
                GatewayRuntime.get(this).connect()
            }
            if (userInitiated || outcome.success) {
                Toast.makeText(this, outcome.message, Toast.LENGTH_LONG).show()
            }
            render()
        }
    }

    private fun render() {
        if (isFinishing || isDestroyed) return
        val supportedR = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val extShizukuRunning = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
        val wadbEnabled = SettingsNavigator.isWirelessDebuggingEnabled(this)
        if (!wadbEnabled && !runtime.isPaired()) {
            xiaomiSecurityAcknowledged = false
        }

        val input = PrivilegedSetupInput(
            supportedR = supportedR,
            autoStartEnabled = runtime.isAutoStartEnabled(),
            devEnabled = SettingsNavigator.isDeveloperOptionsEnabled(this),
            wadbEnabled = wadbEnabled,
            isXiaomi = SettingsNavigator.isXiaomiFamily(),
            requiresXiaomiSecuritySettings = SettingsNavigator.requiresXiaomiSecuritySettings(this),
            xiaomiSecuritySettingsEnabled = SettingsNavigator.isXiaomiUsbDebuggingSecurityEnabled(),
            xiaomiSecurityAcknowledged = xiaomiSecurityAcknowledged,
            hasXiaomiSecurityHint = runtime.hasXiaomiSecurityHint(),
            paired = runtime.isPaired(),
            pairingMessage = runtime.currentPairingMessage(),
            brokerActive = runtime.isBrokerConnected(),
            startingBroker = runtime.isStartingBroker(),
            wssGranted = runtime.hasWriteSecureSettings(),
            extShizukuRunning = extShizukuRunning,
            extShizukuAllowed = runtime.isExternalShizukuAllowed(),
            shizukuVersion = safeShizukuVersion(),
            keyguardSecure = SettingsNavigator.isKeyguardSecure(this),
            batteryUnrestricted = SettingsNavigator.isIgnoringBatteryOptimizations(this),
            apiLevel = Build.VERSION.SDK_INT,
            lastRuntimeMessage = runtime.lastMessage(),
        )
        val presentation = PrivilegedSetupChecklist.evaluate(input)

        if (presentation.shouldAutoRetryGrantsOnResume &&
            !autoGrantAttemptedThisResume &&
            !autoGrantInFlight
        ) {
            autoGrantAttemptedThisResume = true
            retryGrantsAndVerify(userInitiated = false)
            return
        }

        suppressSwitchListener = true
        autoStartSwitch.isChecked = input.autoStartEnabled
        suppressSwitchListener = false

        // Top readiness summary banner
        val dotAttr = if (presentation.statusOkDot) {
            com.anytech.simp.core.R.attr.simpStatusDotOk
        } else {
            com.anytech.simp.core.R.attr.simpStatusDotWarn
        }
        val dotRes = resolveThemeDrawable(dotAttr)
        if (dotRes != 0) {
            findViewById<View>(R.id.simpPrivStatusDot).setBackgroundResource(dotRes)
        }
        findViewById<TextView>(R.id.simpPrivStatusTitle).text = presentation.statusTitle
        findViewById<TextView>(R.id.simpPrivStatusDetail).text = presentation.statusDetail

        val checklistSection = findViewById<View>(R.id.simpPrivChecklistSection)
        checklistSection.visibility = if (supportedR) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.simpPrivProgressTxt).text = presentation.progressText

        if (supportedR) {
            // Step 1
            SetupStep.bind(
                steps[0],
                presentation.step1.number,
                presentation.step1.title,
                presentation.step1.caption,
                presentation.step1.state,
                presentation.step1.primaryActionLabel,
            ) {
                attempt {
                    when (presentation.step1PrimaryAction) {
                        Step1PrimaryAction.OPEN_ABOUT_PHONE ->
                            SettingsNavigator.openAboutPhone(this)
                        Step1PrimaryAction.OPEN_WIRELESS_DEBUGGING ->
                            SettingsNavigator.openWirelessDebugging(this)
                        Step1PrimaryAction.OPEN_DEVELOPER_OPTIONS_SECURITY ->
                            SettingsNavigator.openDeveloperOptions(this, "security_adb_input")
                    }
                }
            }
            currentStep1SecondaryAction = presentation.step1SecondaryAction
            when (presentation.step1SecondaryAction) {
                Step1SecondaryAction.OPEN_DEVELOPER_OPTIONS -> {
                    step1SecondaryBtn.text = getString(R.string.simp_priv_action_dev_options)
                    step1SecondaryBtn.visibility = View.VISIBLE
                }
                Step1SecondaryAction.OPEN_WIRELESS_DEBUGGING -> {
                    step1SecondaryBtn.text = getString(R.string.simp_priv_action_wireless_debugging)
                    step1SecondaryBtn.visibility = View.VISIBLE
                }
                Step1SecondaryAction.ACKNOWLEDGE_XIAOMI_SECURITY -> {
                    step1SecondaryBtn.text = getString(R.string.simp_priv_action_xiaomi_ack)
                    step1SecondaryBtn.visibility = View.VISIBLE
                }
                Step1SecondaryAction.NONE -> {
                    step1SecondaryBtn.visibility = View.GONE
                }
            }

            // Step 2
            val detected = runtime.discoveredPairingEndpoint()
            val autoFill = computePairingPortAutoFill(
                currentFieldText = manualPairPortInput.text?.toString(),
                detectedPort = detected?.second,
                lastAutoFilledPort = lastAutoFilledPairingPort,
            )
            lastAutoFilledPairingPort = autoFill.nextLastAutoFilledPort
            if (autoFill.shouldUpdateField) {
                manualPairPortInput.setText(autoFill.nextFieldText)
            }
            SetupStep.bind(
                steps[1],
                presentation.step2.number,
                presentation.step2.title,
                presentation.step2.caption,
                presentation.step2.state,
                presentation.step2.primaryActionLabel,
            ) {
                onPairInSettingsClicked()
            }
            step2ManualToggleBtn.text = getString(
                if (showManualPairForm) R.string.simp_priv_action_hide_manual
                else R.string.simp_priv_action_manual_pair_toggle,
            )
            step2ManualBox.visibility =
                if (presentation.step2.state == SetupStep.State.CURRENT && showManualPairForm) {
                    View.VISIBLE
                } else {
                    View.GONE
                }

            // Step 3
            SetupStep.bind(
                steps[2],
                presentation.step3.number,
                presentation.step3.title,
                presentation.step3.caption,
                presentation.step3.state,
                presentation.step3.primaryActionLabel,
            ) {
                if (!runtime.isStartingBroker()) {
                    runtime.startViaWirelessAdbAsync { outcome ->
                        if (isFinishing || isDestroyed) return@startViaWirelessAdbAsync
                        if (outcome.success) {
                            GatewayRuntime.get(this).connect()
                        }
                        Toast.makeText(this, outcome.message, Toast.LENGTH_LONG).show()
                        render()
                    }
                    render()
                }
            }
            SetupStep.action(steps[2]).isEnabled = !input.startingBroker
            manualConnectSubmitBtn.isEnabled = !input.startingBroker
            step3ManualToggleBtn.text = getString(
                if (showManualConnectForm) R.string.simp_priv_action_hide_manual
                else R.string.simp_priv_action_manual_connect_toggle,
            )
            step3ManualBox.visibility =
                if (presentation.step3.state == SetupStep.State.CURRENT && showManualConnectForm) {
                    View.VISIBLE
                } else {
                    View.GONE
                }

            // Step 4
            val step4ActionLabel = if (autoGrantInFlight &&
                presentation.step4PrimaryAction == Step4PrimaryAction.GRANT_AND_VERIFY
            ) {
                "Verifying…"
            } else {
                presentation.step4.primaryActionLabel
            }
            SetupStep.bind(
                steps[3],
                presentation.step4.number,
                presentation.step4.title,
                presentation.step4.caption,
                presentation.step4.state,
                step4ActionLabel,
            ) {
                when (presentation.step4PrimaryAction) {
                    Step4PrimaryAction.GRANT_AND_VERIFY -> retryGrantsAndVerify(userInitiated = true)
                    Step4PrimaryAction.TURN_ON_AUTO_START -> {
                        runtime.setAutoStartEnabled(true)
                        render()
                    }
                }
            }
            SetupStep.action(steps[3]).isEnabled = !autoGrantInFlight
            step4DevOptionsBtn.visibility =
                if (presentation.showStep4DeveloperOptionsButton) View.VISIBLE else View.GONE
        }

        // Footer actions
        findViewById<View>(R.id.simpPrivBatteryBtn).visibility =
            if (presentation.showAllowBatteryButton) View.VISIBLE else View.GONE
        findViewById<View>(R.id.simpPrivAllowShizukuBtn).visibility =
            if (presentation.showAllowShizukuButton) View.VISIBLE else View.GONE
        findViewById<View>(R.id.simpPrivRepairBtn).visibility =
            if (presentation.showRepairButton) View.VISIBLE else View.GONE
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

    internal data class PairingPortAutoFillResult(
        val nextFieldText: String,
        val nextLastAutoFilledPort: Int?,
        val shouldUpdateField: Boolean,
    )

    companion object {
        private const val REQ_POST_NOTIFICATIONS = 81
        private const val REQ_SHIZUKU_PERMISSION = 82
        internal const val STATE_XIAOMI_SECURITY_ACK = "state_xiaomi_security_ack"
        internal const val STATE_SHOW_MANUAL_PAIR_FORM = "state_show_manual_pair_form"
        internal const val STATE_SHOW_MANUAL_CONNECT_FORM = "state_show_manual_connect_form"
        internal const val STATE_LAST_AUTO_FILLED_PAIR_PORT = "state_last_auto_filled_pair_port"

        internal fun computePairingPortAutoFill(
            currentFieldText: String?,
            detectedPort: Int?,
            lastAutoFilledPort: Int?,
        ): PairingPortAutoFillResult {
            val current = currentFieldText?.trim().orEmpty()
            if (detectedPort == null || detectedPort !in 1..65535) {
                return PairingPortAutoFillResult(
                    nextFieldText = currentFieldText.orEmpty(),
                    nextLastAutoFilledPort = lastAutoFilledPort,
                    shouldUpdateField = false,
                )
            }
            val detectedStr = detectedPort.toString()
            val matchesLastAutoFill = lastAutoFilledPort != null && current == lastAutoFilledPort.toString()
            return if (current.isEmpty() || matchesLastAutoFill) {
                PairingPortAutoFillResult(
                    nextFieldText = detectedStr,
                    nextLastAutoFilledPort = detectedPort,
                    shouldUpdateField = current != detectedStr,
                )
            } else {
                PairingPortAutoFillResult(
                    nextFieldText = currentFieldText.orEmpty(),
                    nextLastAutoFilledPort = lastAutoFilledPort,
                    shouldUpdateField = false,
                )
            }
        }
    }
}
