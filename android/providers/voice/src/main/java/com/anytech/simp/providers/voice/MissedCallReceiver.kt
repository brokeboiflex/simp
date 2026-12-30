package com.anytech.simp.providers.voice

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.telecom.TelecomManager
import androidx.core.app.NotificationCompat
import com.anytech.simp.core.AppTabContract
import com.anytech.simp.core.SimpContactLookup

/**
 * Handles Android Telecom's ACTION_SHOW_MISSED_CALLS_NOTIFICATION broadcast when SIMP holds
 * ROLE_DIALER, posting a clean missed-call notification that opens SIMP directly on Calls -> Missed.
 */
class MissedCallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != TelecomManager.ACTION_SHOW_MISSED_CALLS_NOTIFICATION) return
        val count = intent.getIntExtra(TelecomManager.EXTRA_NOTIFICATION_COUNT, 0)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (count <= 0) {
            manager.cancel(MISSED_NOTIFICATION_ID)
            return
        }
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Missed calls", NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
        val rawNumber = intent.getStringExtra(TelecomManager.EXTRA_NOTIFICATION_PHONE_NUMBER).orEmpty()
        val caller = SimpContactLookup.lookupDisplayName(context, rawNumber)
            ?: SimpContactLookup.formatNumber(rawNumber).ifEmpty { "Unknown caller" }
        val title = if (count == 1) "Missed call" else "$count missed calls"
        val body = if (count == 1) caller else "Latest: $caller"

        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(AppTabContract.EXTRA_OPEN_TAB, AppTabContract.TAB_CALLS)
            putExtra(AppTabContract.EXTRA_OPEN_ACTION, AppTabContract.ACTION_FILTER_MISSED)
        }
        val pi = if (launch != null) {
            PendingIntent.getActivity(
                context,
                MISSED_NOTIFICATION_ID,
                launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        } else {
            null
        }
        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_missed_call)
            .setContentTitle(title)
            .setContentText(body)
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
            .setAutoCancel(true)
            .apply { if (pi != null) setContentIntent(pi) }
            .build()
        manager.notify(MISSED_NOTIFICATION_ID, notif)
    }

    companion object {
        private const val CHANNEL_ID = "simp_missed_calls"
        const val MISSED_NOTIFICATION_ID = 3
    }
}
