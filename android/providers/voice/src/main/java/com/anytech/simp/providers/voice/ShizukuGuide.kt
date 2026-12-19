package com.anytech.simp.providers.voice

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import com.anytech.simp.core.SetupAlerts
import com.anytech.simp.privileged.PrivilegedSetupActivity

/**
 * Alerts the phone's user when voice waits on SIMP's privileged audio broker after a reboot
 * or before one-time Wireless Debugging pairing.
 */
internal class ShizukuGuide(private val context: Context) {
    enum class Issue { MISSING, STOPPED, OUTDATED, UNAUTHORIZED, BROKER }

    companion object {
        private const val PACKAGE = "moe.shizuku.privileged.api"
        private const val KEY = "voice.shizuku"
        // Give Wi-Fi-aware Wireless-ADB auto-start (or Shizuku) 60 s after boot before alerting.
        private const val GRACE_MS = 60_000L
        val DOWNLOAD: Uri = Uri.parse("https://shizuku.rikka.app/download/")

        fun installed(context: Context) = context.packageManager.getLaunchIntentForPackage(PACKAGE) != null

        fun setupIntent(context: Context): Intent = Intent(context, PrivilegedSetupActivity::class.java)
    }

    private var since = 0L

    fun update(issue: Issue?) {
        if (issue == null) {
            since = 0
            SetupAlerts.clear(context, KEY)
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (since == 0L) since = now
        if (now - since >= GRACE_MS) SetupAlerts.show(context, alert(issue))
    }

    private fun alert(issue: Issue): SetupAlerts.Alert = when (issue) {
        Issue.STOPPED -> SetupAlerts.Alert(
            KEY,
            "Start privileged access for voice calls",
            "SIMP's privileged audio broker stopped when the phone restarted. Connect to Wi-Fi or tap Start in SIMP.",
            "Open setup",
            setupIntent(context),
        )
        Issue.MISSING -> SetupAlerts.Alert(
            KEY,
            "Voice calls need privileged access",
            "Complete one-time Wireless debugging setup in SIMP (no PC or second app required).",
            "Set up",
            setupIntent(context),
        )
        Issue.OUTDATED -> SetupAlerts.Alert(
            KEY,
            "Privileged access needs attention",
            "Set up SIMP's built-in Wireless debugging broker (or update external Shizuku to 13+).",
            "Open setup",
            setupIntent(context),
        )
        Issue.UNAUTHORIZED -> SetupAlerts.Alert(
            KEY,
            "Authorize privileged access for voice",
            "Open privileged access setup in SIMP to start the built-in broker or allow Shizuku.",
            "Open setup",
            setupIntent(context),
        )
        Issue.BROKER -> SetupAlerts.Alert(
            KEY,
            "Voice audio service did not start",
            "Open privileged access setup in SIMP to start the built-in Wireless debugging broker.",
            "Open setup",
            setupIntent(context),
        )
    }
}
