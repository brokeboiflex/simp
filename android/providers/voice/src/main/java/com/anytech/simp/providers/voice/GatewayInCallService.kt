package com.anytech.simp.providers.voice

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import androidx.core.app.NotificationCompat
import com.anytech.simp.core.SimpContactLookup

class GatewayInCallService : InCallService() {
    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        VoiceEngine.get(this).attached(this, call)
        postCallNotification(call)
        startActivity(
            Intent(this, GatewayCallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
    }

    override fun onCallAudioStateChanged(audioState: CallAudioState) {
        super.onCallAudioStateChanged(audioState)
        VoiceEngine.get(this).audioStateChanged()
    }

    override fun onCallRemoved(call: Call) {
        VoiceEngine.get(this).removed(call)
        if (calls.isEmpty()) getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        super.onCallRemoved(call)
    }

    override fun onDestroy() {
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        VoiceEngine.get(this).serviceGone()
        super.onDestroy()
    }

    private fun postCallNotification(call: Call) {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Calls", NotificationManager.IMPORTANCE_HIGH),
            )
        }
        val rawNumber = call.details?.handle?.schemeSpecificPart.orEmpty()
        val displayName = SimpContactLookup.lookupDisplayName(this, rawNumber)
            ?: SimpContactLookup.formatNumber(rawNumber).ifEmpty { "Phone call" }
        val ringing = call.state == Call.STATE_RINGING

        val contentIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, GatewayCallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(if (ringing) android.R.drawable.sym_call_incoming else android.R.drawable.sym_call_outgoing)
            .setContentTitle(displayName)
            .setContentText(if (ringing) "Incoming call" else "Ongoing call")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
            .setContentIntent(contentIntent)

        if (ringing) {
            builder.setFullScreenIntent(contentIntent, true)
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Decline",
                actionPendingIntent(ACTION_DECLINE, 11),
            )
            builder.addAction(
                android.R.drawable.sym_action_call,
                "Answer",
                actionPendingIntent(ACTION_ANSWER, 12),
            )
        } else {
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Hang up",
                actionPendingIntent(ACTION_HANGUP, 13),
            )
        }
        manager.notify(NOTIFICATION_ID, builder.build())
    }

    private fun actionPendingIntent(action: String, reqCode: Int): PendingIntent {
        val intent = Intent(this, CallNotificationActionReceiver::class.java).setAction(action)
        return PendingIntent.getBroadcast(
            this,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        private const val CHANNEL_ID = "simp_calls"
        private const val NOTIFICATION_ID = 2
        const val ACTION_ANSWER = "com.anytech.simp.providers.voice.ACTION_ANSWER"
        const val ACTION_DECLINE = "com.anytech.simp.providers.voice.ACTION_DECLINE"
        const val ACTION_HANGUP = "com.anytech.simp.providers.voice.ACTION_HANGUP"
    }
}

class CallNotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val engine = VoiceEngine.get(context)
        when (intent?.action) {
            GatewayInCallService.ACTION_ANSWER -> engine.localAnswer()
            GatewayInCallService.ACTION_DECLINE,
            GatewayInCallService.ACTION_HANGUP,
            -> engine.localHangup()
        }
    }
}
