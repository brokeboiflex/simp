package com.anytech.simp.providers.voice

import android.content.Intent
import android.app.*
import android.os.Build
import android.telecom.Call
import android.telecom.InCallService
import androidx.core.app.NotificationCompat

class GatewayInCallService : InCallService() {
    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        VoiceEngine.get(this).attached(this, call)
        // Incoming calls need an entry point even when Android disallows starting
        // an activity from the background or the screen is locked.
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(NotificationChannel("simp_calls", "Calls", NotificationManager.IMPORTANCE_HIGH))
        val intent = PendingIntent.getActivity(this, 2, Intent(this, GatewayCallActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, "simp_calls")
            .setSmallIcon(android.R.drawable.sym_call_incoming).setContentTitle("SIMP call")
            .setContentText("Tap to answer or manage the call").setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH).setOngoing(true).setContentIntent(intent)
        if (call.state == Call.STATE_RINGING) notification.setFullScreenIntent(intent, true)
        manager.notify(2, notification.build())
        startActivity(Intent(this, GatewayCallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    override fun onCallRemoved(call: Call) {
        VoiceEngine.get(this).removed(call)
        if (calls.isEmpty()) getSystemService(NotificationManager::class.java).cancel(2)
        super.onCallRemoved(call)
    }
    override fun onDestroy() { getSystemService(NotificationManager::class.java).cancel(2); VoiceEngine.get(this).serviceGone(); super.onDestroy() }
}
