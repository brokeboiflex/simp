package com.anytech.simp.mms;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.provider.Telephony;

/** A WAP push announces an MMS; the default SMS app downloads it, then the inbox worker forwards it. */
public class MmsPushReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (Telephony.Sms.Intents.WAP_PUSH_RECEIVED_ACTION.equals(intent.getAction()) && "application/vnd.wap.mms-message".equals(intent.getType()))
            MmsInboxWorker.afterPush(context);
    }
}
