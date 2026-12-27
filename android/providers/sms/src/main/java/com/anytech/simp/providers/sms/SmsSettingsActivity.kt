package com.anytech.simp.providers.sms

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.View
import android.view.Window
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.anytech.simp.core.GatewayRuntime
import com.anytech.simp.privileged.PrivilegedRuntime
import com.google.android.material.button.MaterialButton
import java.text.NumberFormat
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * On-device control & local remote-consent screen for Android's outgoing SMS
 * rate-limit thresholds (`sms_outgoing_check_max_count` and
 * `sms_outgoing_check_interval_ms`).
 */
class SmsSettingsActivity : AppCompatActivity() {
    private lateinit var manager: SmsRateLimitManager
    private lateinit var privilegedRuntime: PrivilegedRuntime
    private var rebootDialog: AlertDialog? = null
    private var applyingAction = false
    private var syncingSwitches = false

    private val main = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            render()
            main.postDelayed(this, 2000L)
        }
    }
    private val privListener = Runnable {
        if (!isFinishing && !isDestroyed) render()
    }
    private val managerListener = Runnable {
        if (!isFinishing && !isDestroyed) render()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportRequestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(R.layout.activity_sms_settings)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            title = "SMS rate limit"
            setDisplayHomeAsUpEnabled(true)
        }

        manager = SmsRateLimitManager.get(this)
        privilegedRuntime = PrivilegedRuntime.get(this)

        findViewById<MaterialButton>(R.id.smsUnsealButton).setOnClickListener {
            val s = manager.status()
            if (!s.canModifyOnDevice) {
                openPrivilegedSetup()
            } else {
                runAction("SMS limit unsealed (999,999 / 1 ms)") {
                    manager.applyOnDevice(
                        enabled = true,
                        maxCount = SmsRateLimitManager.UNSEAL_DEFAULT_MAX_COUNT,
                        intervalMs = SmsRateLimitManager.UNSEAL_DEFAULT_INTERVAL_MS,
                        scheduleReboot = false,
                    )
                }
            }
        }

        findViewById<MaterialButton>(R.id.smsRestoreDefaultsButton).setOnClickListener {
            val s = manager.status()
            if (!s.canModifyOnDevice) {
                openPrivilegedSetup()
            } else {
                runAction("Restored Android default SMS limits") {
                    manager.applyOnDevice(enabled = false)
                }
            }
        }

        findViewById<MaterialButton>(R.id.smsRebootNowButton).setOnClickListener {
            confirmAndReboot()
        }

        findViewById<MaterialButton>(R.id.smsPrivilegedSetupButton).setOnClickListener {
            openPrivilegedSetup()
        }

        findViewById<Switch>(R.id.smsRemoteUnsealSwitch).setOnCheckedChangeListener { _, checked ->
            if (syncingSwitches) return@setOnCheckedChangeListener
            manager.setRemoteUnsealAllowed(checked)
            GatewayRuntime.get(this).refreshHealth()
            render()
        }

        findViewById<Switch>(R.id.smsRemoteRebootSwitch).setOnCheckedChangeListener { _, checked ->
            if (syncingSwitches) return@setOnCheckedChangeListener
            manager.setRemoteRebootAllowed(checked)
            GatewayRuntime.get(this).refreshHealth()
            render()
        }
    }

    override fun onResume() {
        super.onResume()
        privilegedRuntime.addListener(privListener)
        manager.addListener(managerListener)
        main.post(refresh)
    }

    override fun onPause() {
        main.removeCallbacks(refresh)
        manager.removeListener(managerListener)
        privilegedRuntime.removeListener(privListener)
        super.onPause()
    }

    override fun onDestroy() {
        rebootDialog?.let { dlg ->
            rebootDialog = null
            if (dlg.isShowing) {
                try {
                    dlg.dismiss()
                } catch (_: Throwable) {
                }
            }
        }
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun openPrivilegedSetup() {
        try {
            startActivity(SmsRateLimitManager.openPrivilegedSetupIntent(this))
        } catch (e: Exception) {
            Toast.makeText(this, e.message ?: "Unable to open Privileged access", Toast.LENGTH_LONG).show()
        }
    }

    private fun confirmAndReboot() {
        if (isFinishing || isDestroyed) return
        if (!privilegedRuntime.isReady()) {
            Toast.makeText(
                this,
                "Start the built-in uid 2000 broker in Privileged access to reboot from SIMP, or reboot your phone normally.",
                Toast.LENGTH_LONG,
            ).show()
            openPrivilegedSetup()
            return
        }
        rebootDialog?.let { prev ->
            rebootDialog = null
            if (prev.isShowing) {
                try {
                    prev.dismiss()
                } catch (_: Throwable) {
                }
            }
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Reboot phone now?")
            .setMessage(
                "Android reloads its outgoing SMS rate-limit monitor (com.android.phone) during boot. " +
                    "SIMP will restart this phone now.",
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Reboot") { _, _ ->
                runAction("Rebooting phone…") {
                    manager.scheduleRebootOnDevice()
                }
            }
            .setOnDismissListener {
                rebootDialog = null
            }
            .create()
        rebootDialog = dlg
        dlg.show()
    }

    private fun runAction(successToast: String, work: () -> Any) {
        if (applyingAction || isFinishing || isDestroyed) return
        val appCtx = applicationContext ?: this
        applyingAction = true
        render()
        try {
            ACTION_EXECUTOR.execute {
                val outcome = runCatching(work)
                if (outcome.isSuccess) {
                    try {
                        GatewayRuntime.get(appCtx).refreshHealth()
                    } catch (_: Throwable) {
                    }
                }
                main.post {
                    applyingAction = false
                    if (isFinishing || isDestroyed) return@post
                    outcome.onSuccess {
                        Toast.makeText(this, successToast, Toast.LENGTH_SHORT).show()
                    }.onFailure { err ->
                        Toast.makeText(
                            this,
                            err.message ?: "Failed to update outgoing SMS rate limit",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    render()
                }
            }
        } catch (_: RejectedExecutionException) {
            applyingAction = false
            render()
        }
    }

    private fun resolveThemeDrawableRes(attr: Int): Int {
        val tv = TypedValue()
        return if (theme.resolveAttribute(attr, tv, true)) tv.resourceId else 0
    }

    private fun render() {
        if (isFinishing || isDestroyed) return
        val s = manager.status()
        val nf = NumberFormat.getIntegerInstance(Locale.US)

        val dotAttr = if (s.unsealed && !s.rebootRequired) {
            com.anytech.simp.core.R.attr.simpStatusDotOk
        } else {
            com.anytech.simp.core.R.attr.simpStatusDotWarn
        }
        val dotRes = resolveThemeDrawableRes(dotAttr)
        if (dotRes != 0) {
            findViewById<View>(R.id.smsLimitStatusDot).setBackgroundResource(dotRes)
        }

        val titleView = findViewById<TextView>(R.id.smsLimitStatusTitle)
        val detailView = findViewById<TextView>(R.id.smsLimitStatusDetail)
        val privView = findViewById<TextView>(R.id.smsLimitStatusPrivilege)
        val hasCustomOverrides = s.maxCount != null || s.intervalMs != null

        titleView.text = SmsRateLimitManager.formatStatusTitle(s)

        val currentThresholdText = if (hasCustomOverrides) {
            val maxTxt = s.maxCount?.let { "${nf.format(it)} SMS" } ?: "30 SMS (default)"
            val intTxt = s.intervalMs?.let { "${nf.format(it)} ms" } ?: "1,800,000 ms (default)"
            "Settings.Global: $maxTxt per $intTxt."
        } else {
            "Android prompts for confirmation when an app sends more than 30 SMS in 30 minutes."
        }

        val rebootNote = if (s.rebootRequired) {
            " Settings persist across reboots \u2014 restart the phone once so Android telephony reloads SmsUsageMonitor."
        } else if (s.unsealed) {
            " Bulk sends bypass Android's 30-SMS system confirmation dialog."
        } else {
            ""
        }
        detailView.text = currentThresholdText + rebootNote

        privView.text = when {
            s.privilegedReady && s.writeSecureSettings ->
                "Privilege: WRITE_SECURE_SETTINGS + uid 2000 broker active."
            s.writeSecureSettings ->
                "Privilege: WRITE_SECURE_SETTINGS granted (set up broker to reboot from SIMP)."
            s.privilegedReady ->
                "Privilege: uid 2000 broker active."
            else ->
                "Privilege: Set up Wireless-ADB once in SIMP to change SMS limits without a computer."
        }

        val unsealBtn = findViewById<MaterialButton>(R.id.smsUnsealButton)
        val rebootBtn = findViewById<MaterialButton>(R.id.smsRebootNowButton)
        val restoreBtn = findViewById<MaterialButton>(R.id.smsRestoreDefaultsButton)
        val privBtn = findViewById<MaterialButton>(R.id.smsPrivilegedSetupButton)

        unsealBtn.isEnabled = !applyingAction
        unsealBtn.text = when {
            applyingAction -> "Applying…"
            !s.canModifyOnDevice -> "Set up Wireless-ADB privilege"
            s.unsealed -> "Re-apply Unseal (999,999 / 1 ms)"
            else -> "Unseal 30-SMS limit"
        }

        rebootBtn.visibility = if (s.rebootRequired && s.privilegedReady) View.VISIBLE else View.GONE
        rebootBtn.isEnabled = !applyingAction
        rebootBtn.text = "Reboot phone to apply"

        restoreBtn.visibility = if (hasCustomOverrides && s.canModifyOnDevice) View.VISIBLE else View.GONE
        restoreBtn.isEnabled = !applyingAction

        privBtn.visibility = if (s.canModifyOnDevice) View.VISIBLE else View.GONE
        privBtn.text = if (s.privilegedReady && s.writeSecureSettings) {
            "Privileged access active"
        } else {
            "Set up Wireless-ADB privilege"
        }

        syncingSwitches = true
        findViewById<Switch>(R.id.smsRemoteUnsealSwitch).isChecked = s.remoteUnsealAllowed
        findViewById<View>(R.id.smsRemoteRebootRow).visibility =
            if (s.remoteUnsealAllowed) View.VISIBLE else View.GONE
        findViewById<Switch>(R.id.smsRemoteRebootSwitch).isChecked = s.remoteRebootAllowed
        syncingSwitches = false
    }

    companion object {
        private val ACTION_EXECUTOR = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "simp-sms-unseal-ui").apply { isDaemon = true }
        }
    }
}
