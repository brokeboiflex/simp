package com.anytech.simp.mms;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.telephony.SmsManager;
import android.util.Log;
import com.anytech.simp.AppConstants;
import com.anytech.simp.core.SetupAlerts;
import com.anytech.simp.dtos.SMSDTO;
import com.anytech.simp.helpers.InflightSmsTracker;
import com.anytech.simp.helpers.SharedPreferenceHelper;
import com.anytech.simp.workers.SMSStatusUpdateWorker;
import java.io.File;

/** Reports an MMS as sent when the carrier's MMS center accepts it, otherwise failed. */
public class MmsSentReceiver extends BroadcastReceiver {
    public static final String ACTION = "com.anytech.simp.MMS_SENT";
    static final String EXTRA_SMS_ID = "smsId", EXTRA_BATCH_ID = "smsBatchId", EXTRA_FILE = "pduFile";
    private static final String DATA_ALERT = "sms.mms-data";
    private static final String[] ERRORS = {null, "UNSPECIFIED", "INVALID_APN", "UNABLE_CONNECT_MMS", "HTTP_FAILURE", "IO_ERROR", "RETRY",
        "CONFIGURATION_ERROR", "NO_DATA_NETWORK", "INVALID_SUBSCRIPTION_ID", "INACTIVE_SUBSCRIPTION", "DATA_DISABLED",
        "MMS_DISABLED_BY_CARRIER", "TOO_LARGE_FOR_TRANSPORT"};

    /** What one MMS send result means for the server; pure so JVM tests can cover every branch. */
    static final class Outcome {
        final boolean sent, needsMobileData;
        final String errorCode, errorMessage;
        Outcome(boolean sent, String errorCode, String errorMessage, boolean needsMobileData) {
            this.sent = sent; this.errorCode = errorCode; this.errorMessage = errorMessage; this.needsMobileData = needsMobileData;
        }
    }
    static Outcome outcome(int result, byte[] confirmation) {
        if (result == Activity.RESULT_OK) {
            Integer response = MmsPdu.sendConfirmationStatus(confirmation);
            // Without an m-send-conf (some carrier apps omit it), Android's success is the only answer.
            if (response == null || response == MmsPdu.RESPONSE_OK) return new Outcome(true, null, null, false);
            return new Outcome(false, "mms-response-" + response,
                "The carrier's MMS center refused the message (X-Mms-Response-Status 0x" + Integer.toHexString(response) + ")", false);
        }
        String name = result > 0 && result < ERRORS.length ? ERRORS[result] : String.valueOf(result);
        // 8 NO_DATA_NETWORK, 11 DATA_DISABLED: MMS travels over the carrier's MMS APN, even on Wi-Fi.
        return new Outcome(false, "MMS_ERROR_" + name, "Android could not send the MMS (MMS_ERROR_" + name + ")", result == 8 || result == 11);
    }

    @Override public void onReceive(Context context, Intent intent) {
        if (!ACTION.equals(intent.getAction())) return;
        String file = intent.getStringExtra(EXTRA_FILE);
        if (file != null && !new File(file).delete()) Log.w("SIMP-MMS", "Could not delete the sent PDU");
        Outcome outcome = outcome(getResultCode(), intent.getByteArrayExtra(SmsManager.EXTRA_MMS_DATA));
        SMSDTO status = new SMSDTO();
        status.setSmsId(intent.getStringExtra(EXTRA_SMS_ID));
        status.setSmsBatchId(intent.getStringExtra(EXTRA_BATCH_ID));
        long now = System.currentTimeMillis();
        if (outcome.sent) {
            status.setStatus("SENT");
            status.setSentAtInMillis(now);
            SetupAlerts.clear(context, DATA_ALERT);
        } else {
            status.setStatus("FAILED");
            status.setFailedAtInMillis(now);
            status.setErrorCode(outcome.errorCode);
            status.setErrorMessage(outcome.errorMessage);
            if (outcome.needsMobileData) SetupAlerts.show(context, new SetupAlerts.Alert(DATA_ALERT, "MMS needs mobile data",
                "Android could not send an MMS because mobile data is off or unavailable. MMS uses the carrier's MMS connection even on Wi-Fi: turn on mobile data for the SIM.",
                "Open network settings", new Intent(Settings.ACTION_WIRELESS_SETTINGS)));
        }
        Log.i("SIMP-MMS", "MMS " + status.getSmsId() + " " + status.getStatus() + (status.getErrorCode() == null ? "" : " " + status.getErrorCode()));
        InflightSmsTracker.recordTerminalOutcome(context, status);
        String deviceId = SharedPreferenceHelper.getSharedPreferenceString(context, AppConstants.SHARED_PREFS_DEVICE_ID_KEY, "");
        String apiKey = SharedPreferenceHelper.getSharedPreferenceString(context, AppConstants.SHARED_PREFS_API_KEY_KEY, "");
        if (!deviceId.isEmpty() && !apiKey.isEmpty()) SMSStatusUpdateWorker.enqueueWork(context, deviceId, status);
    }
}
