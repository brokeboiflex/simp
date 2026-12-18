package com.anytech.simp.providers.voice

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import com.anytech.simp.core.SetupAlerts

/** Tells the phone's user when voice waits on Shizuku, which stops on every reboot. */
internal class ShizukuGuide(private val context: Context) {
    enum class Issue { MISSING, STOPPED, OUTDATED, UNAUTHORIZED, BROKER }
    companion object {
        private const val PACKAGE = "moe.shizuku.privileged.api"
        private const val KEY = "voice.shizuku"
        // Shizuku 13.6+ can start itself after boot on trusted Wi-Fi; give it that long before alerting.
        private const val GRACE_MS = 60_000L
        val DOWNLOAD: Uri = Uri.parse("https://shizuku.rikka.app/download/")
        fun installed(context: Context) = context.packageManager.getLaunchIntentForPackage(PACKAGE) != null
        fun openIntent(context: Context): Intent = context.packageManager.getLaunchIntentForPackage(PACKAGE) ?: Intent(Intent.ACTION_VIEW, DOWNLOAD)
    }
    private var since = 0L

    fun update(issue: Issue?) {
        if (issue == null) { since = 0; SetupAlerts.clear(context, KEY); return }
        val now = SystemClock.elapsedRealtime()
        if (since == 0L) since = now
        if (now - since >= GRACE_MS) SetupAlerts.show(context, alert(issue))
    }

    private fun alert(issue: Issue): SetupAlerts.Alert = when (issue) {
        Issue.STOPPED -> SetupAlerts.Alert(KEY, "Start Shizuku for voice calls",
            "Shizuku stopped when the phone restarted. Connect to Wi-Fi, open Shizuku and tap Start.",
            "Open Shizuku", openIntent(context))
        Issue.MISSING -> SetupAlerts.Alert(KEY, "Voice calls need Shizuku",
            "Install Shizuku, then finish voice setup.",
            "Get Shizuku", Intent(Intent.ACTION_VIEW, DOWNLOAD))
        Issue.OUTDATED -> SetupAlerts.Alert(KEY, "Update Shizuku",
            "Voice calls need Shizuku 13 or newer.",
            "Get Shizuku", Intent(Intent.ACTION_VIEW, DOWNLOAD))
        Issue.UNAUTHORIZED -> SetupAlerts.Alert(KEY, "Allow SIMP in Shizuku",
            "Open voice setup and tap Allow.",
            "Open voice setup", Intent(context, VoiceSettingsActivity::class.java))
        Issue.BROKER -> SetupAlerts.Alert(KEY, "Voice audio service did not start",
            "Stop Shizuku and start it again. If this repeats on a MediaTek phone, install Shizuku 13.5.4: version 13.6.0 crashes there.",
            "Open Shizuku", openIntent(context))
    }
}
