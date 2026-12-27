package com.anytech.simp.helpers;

import android.Manifest;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.telephony.SmsManager;
import android.os.Build;
import android.util.Log;

import com.anytech.simp.AppConstants;
import com.anytech.simp.SimpUtils;
import com.anytech.simp.dtos.SMSDTO;
import com.anytech.simp.receivers.SMSStatusReceiver;
import com.anytech.simp.workers.SMSStatusUpdateWorker;

import java.util.ArrayList;
import java.util.Objects;

public class SMSHelper {
    private static final String TAG = "SMSHelper";

    /**
     * Sends an SMS message and returns whether the operation was successful
     *
     * @param phoneNo The recipient's phone number
     * @param message The SMS message to send
     * @param smsId The unique ID for this SMS
     * @param smsBatchId The batch ID for this SMS
     * @param context The application context
     * @return boolean True if sending was initiated, false if permissions aren't granted
     */
    public static boolean sendSMS(String phoneNo, String message, String smsId, String smsBatchId, Context context) {
        // Check if we have permission to send SMS
        if (!SimpUtils.isPermissionGranted(context, Manifest.permission.SEND_SMS)) {
            Log.e(TAG, "SMS permission not granted. Unable to send SMS.");

            // Report failure to API
            reportPermissionError(context, smsId, smsBatchId);

            return false;
        }

        try {
            SmsManager smsManager = SmsManager.getDefault();
            dispatchSmsParts(context, smsManager, phoneNo, message, smsId, smsBatchId);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Exception when sending SMS: " + e.getMessage());

            // Report exception to API
            reportSendingError(context, smsId, smsBatchId, e.getMessage());

            return false;
        }
    }

    /**
     * Sends an SMS message from a specific SIM slot and returns whether the operation was successful
     *
     * @param phoneNo The recipient's phone number
     * @param message The SMS message to send
     * @param simSubscriptionId The specific SIM subscription ID to use
     * @param smsId The unique ID for this SMS
     * @param smsBatchId The batch ID for this SMS
     * @param context The application context
     * @return boolean True if sending was initiated, false if permissions aren't granted
     */
    public static boolean sendSMSFromSpecificSim(String phoneNo, String message, int simSubscriptionId,
                                      String smsId, String smsBatchId, Context context) {
        // Check for required permissions
        if (!SimpUtils.isPermissionGranted(context, Manifest.permission.SEND_SMS) ||
            !SimpUtils.isPermissionGranted(context, Manifest.permission.READ_PHONE_STATE)) {
            Log.e(TAG, "SMS or Phone State permission not granted. Unable to send SMS from specific SIM.");

            // Report failure to API
            reportPermissionError(context, smsId, smsBatchId);

            return false;
        }

        try {
            // Get the SmsManager for the specific SIM
            SmsManager smsManager;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                smsManager = SmsManager.getSmsManagerForSubscriptionId(simSubscriptionId);
            } else {
                // Fallback to default SmsManager for older Android versions
                smsManager = SmsManager.getDefault();
                Log.w(TAG, "Using default SIM as specific SIM selection not supported on this Android version");
            }

            dispatchSmsParts(context, smsManager, phoneNo, message, smsId, smsBatchId);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Exception when sending SMS from specific SIM: " + e.getMessage());

            // Report exception to API
            reportSendingError(context, smsId, smsBatchId, e.getMessage());

            return false;
        }
    }

    private static void dispatchSmsParts(
            Context context,
            SmsManager smsManager,
            String phoneNo,
            String message,
            String smsId,
            String smsBatchId
    ) {
        ArrayList<String> parts = smsManager.divideMessage(message);
        int totalParts = parts != null ? parts.size() : 0;
        InflightSmsTracker.recordSmsSubmitted(context, smsId, smsBatchId, phoneNo, Math.max(1, totalParts));
        if (totalParts > 1) {
            ArrayList<PendingIntent> sentIntents = new ArrayList<>(totalParts);
            ArrayList<PendingIntent> deliveredIntents = new ArrayList<>(totalParts);

            for (int i = 0; i < totalParts; i++) {
                sentIntents.add(createSentPendingIntent(context, smsId, smsBatchId, phoneNo, i, totalParts));
                // Request carrier delivery receipt once on the final segment with a distinct requestCode.
                deliveredIntents.add(
                        i == totalParts - 1
                                ? createDeliveredPendingIntent(context, smsId, smsBatchId, phoneNo, i)
                                : null
                );
            }

            smsManager.sendMultipartTextMessage(phoneNo, null, parts, sentIntents, deliveredIntents);
        } else {
            PendingIntent sentIntent = createSentPendingIntent(context, smsId, smsBatchId, phoneNo, 0, 1);
            PendingIntent deliveredIntent = createDeliveredPendingIntent(context, smsId, smsBatchId, phoneNo, 0);
            smsManager.sendTextMessage(phoneNo, null, message, sentIntent, deliveredIntent);
        }
    }

    private static void reportPermissionError(Context context, String smsId, String smsBatchId) {
        reportError(context, smsId, smsBatchId, "PERMISSION_DENIED", "SMS permission not granted");
    }

    private static void reportSendingError(Context context, String smsId, String smsBatchId, String errorMessage) {
        reportError(context, smsId, smsBatchId, "SENDING_EXCEPTION", errorMessage);
    }

    public static void reportError(Context context, String smsId, String smsBatchId, String errorCode, String errorMessage) {
        if (smsId == null || smsId.isEmpty()) {
            Log.w(TAG, "Skipping SMS error status update without smsId");
            return;
        }
        SMSDTO smsDTO = new SMSDTO();
        smsDTO.setSmsId(smsId);
        smsDTO.setSmsBatchId(smsBatchId);
        smsDTO.setStatus("FAILED");
        smsDTO.setFailedAtInMillis(System.currentTimeMillis());
        smsDTO.setErrorCode(errorCode);
        smsDTO.setErrorMessage(errorMessage);

        InflightSmsTracker.recordTerminalOutcome(context, smsDTO);
        updateSMSStatus(context, smsDTO);
    }

    private static void updateSMSStatus(Context context, SMSDTO smsDTO) {
        String deviceId = SharedPreferenceHelper.getSharedPreferenceString(context, AppConstants.SHARED_PREFS_DEVICE_ID_KEY, "");
        String apiKey = SharedPreferenceHelper.getSharedPreferenceString(context, AppConstants.SHARED_PREFS_API_KEY_KEY, "");

        if (deviceId.isEmpty() || apiKey.isEmpty()) {
            Log.e(TAG, "Device ID or API key not found");
            return;
        }

        SMSStatusUpdateWorker.enqueueWork(context, deviceId, smsDTO);
    }

    static int pendingIntentRequestCode(String action, String smsId, String recipient, int partIndex) {
        return Objects.hash(action, smsId, recipient, partIndex);
    }

    private static PendingIntent createSentPendingIntent(
            Context context,
            String smsId,
            String smsBatchId,
            String recipient,
            int partIndex,
            int partTotal
    ) {
        Intent intent = new Intent(context, SMSStatusReceiver.class);
        intent.setAction(SMSStatusReceiver.SMS_SENT);
        intent.putExtra("sms_id", smsId);
        intent.putExtra("sms_batch_id", smsBatchId);
        intent.putExtra(SMSStatusReceiver.EXTRA_RECIPIENT, recipient);
        intent.putExtra(SMSStatusReceiver.EXTRA_PART_INDEX, partIndex);
        intent.putExtra(SMSStatusReceiver.EXTRA_PART_TOTAL, partTotal);

        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_ONE_SHOT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags |= PendingIntent.FLAG_MUTABLE;
        }

        int requestCode = pendingIntentRequestCode(SMSStatusReceiver.SMS_SENT, smsId, recipient, partIndex);
        return PendingIntent.getBroadcast(context, requestCode, intent, flags);
    }

    private static PendingIntent createDeliveredPendingIntent(
            Context context,
            String smsId,
            String smsBatchId,
            String recipient,
            int partIndex
    ) {
        Intent intent = new Intent(context, SMSStatusReceiver.class);
        intent.setAction(SMSStatusReceiver.SMS_DELIVERED);
        intent.putExtra("sms_id", smsId);
        intent.putExtra("sms_batch_id", smsBatchId);
        intent.putExtra(SMSStatusReceiver.EXTRA_RECIPIENT, recipient);
        intent.putExtra(SMSStatusReceiver.EXTRA_PART_INDEX, partIndex);

        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags |= PendingIntent.FLAG_MUTABLE;
        }

        int requestCode = pendingIntentRequestCode(SMSStatusReceiver.SMS_DELIVERED, smsId, recipient, partIndex);
        return PendingIntent.getBroadcast(context, requestCode, intent, flags);
    }
}
