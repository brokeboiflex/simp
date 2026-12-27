package com.anytech.simp.receivers;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.provider.Telephony;
import android.telephony.SmsManager;
import android.telephony.SmsMessage;
import android.util.Log;

import com.anytech.simp.AppConstants;
import com.anytech.simp.dtos.SMSDTO;
import com.anytech.simp.helpers.InflightSmsTracker;
import com.anytech.simp.helpers.SharedPreferenceHelper;
import com.anytech.simp.workers.SMSStatusUpdateWorker;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;


public class SMSStatusReceiver extends BroadcastReceiver {
    private static final String TAG = "SMSStatusReceiver";

    public static final String SMS_SENT = "SMS_SENT";
    public static final String SMS_DELIVERED = "SMS_DELIVERED";
    public static final String EXTRA_RECIPIENT = "recipient";
    public static final String EXTRA_PART_INDEX = "part_index";
    public static final String EXTRA_PART_TOTAL = "part_total";

    private static final MultipartSentAggregator SENT_AGGREGATOR = new MultipartSentAggregator();

    public enum PartDecision {
        WAIT_FOR_MORE_PARTS,
        REPORT_ALL_SENT,
        REPORT_FAILED_ONCE,
        ALREADY_TERMINATED
    }

    /**
     * Aggregates per-segment {@code SMS_SENT} callbacks for multipart SMS messages so {@code SENT}
     * is reported only after every segment succeeds, and {@code FAILED} is reported once if any segment fails.
     */
    public static final class MultipartSentAggregator {
        private static final long ENTRY_TTL_MS = 60L * 60L * 1000L;
        private static final int MAX_ENTRIES = 512;

        private static final class Entry {
            final int totalParts;
            final BitSet okParts;
            final long createdAtMs;
            boolean failed;

            Entry(int totalParts, long nowMs) {
                this.totalParts = totalParts;
                this.okParts = new BitSet(totalParts);
                this.createdAtMs = nowMs;
            }
        }

        private final Map<String, Entry> states = new HashMap<>();

        public synchronized PartDecision onPartResult(
                String smsId,
                String recipient,
                int partIndex,
                int partTotal,
                boolean partSucceeded,
                long nowMs
        ) {
            return onPartResult(smsId, recipient, partIndex, partTotal, partSucceeded, nowMs, null);
        }

        public synchronized PartDecision onPartResult(
                String smsId,
                String recipient,
                int partIndex,
                int partTotal,
                boolean partSucceeded,
                long nowMs,
                BitSet persistedOkParts
        ) {
            pruneLocked(nowMs);
            if (partTotal <= 1 || smsId == null || smsId.isEmpty() || partIndex < 0 || partIndex >= partTotal) {
                return partSucceeded ? PartDecision.REPORT_ALL_SENT : PartDecision.REPORT_FAILED_ONCE;
            }
            String key = smsId + "|" + (recipient == null ? "" : recipient);
            Entry entry = states.get(key);
            if (entry == null) {
                if (states.size() >= MAX_ENTRIES) {
                    evictOldestLocked();
                }
                entry = new Entry(partTotal, nowMs);
                states.put(key, entry);
            }
            if (persistedOkParts != null) {
                for (int idx = persistedOkParts.nextSetBit(0); idx >= 0 && idx < partTotal; idx = persistedOkParts.nextSetBit(idx + 1)) {
                    entry.okParts.set(idx);
                }
            }
            if (entry.failed) {
                entry.okParts.set(partIndex);
                if (entry.okParts.cardinality() >= entry.totalParts) {
                    states.remove(key);
                }
                return PartDecision.ALREADY_TERMINATED;
            }
            if (!partSucceeded) {
                entry.failed = true;
                entry.okParts.set(partIndex);
                if (entry.okParts.cardinality() >= entry.totalParts) {
                    states.remove(key);
                }
                return PartDecision.REPORT_FAILED_ONCE;
            }
            entry.okParts.set(partIndex);
            if (entry.okParts.cardinality() >= entry.totalParts) {
                states.remove(key);
                return PartDecision.REPORT_ALL_SENT;
            }
            return PartDecision.WAIT_FOR_MORE_PARTS;
        }

        private void pruneLocked(long nowMs) {
            Iterator<Map.Entry<String, Entry>> it = states.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Entry> item = it.next();
                if (nowMs - item.getValue().createdAtMs > ENTRY_TTL_MS) {
                    it.remove();
                }
            }
        }

        private void evictOldestLocked() {
            String oldestKey = null;
            long oldestTs = Long.MAX_VALUE;
            for (Map.Entry<String, Entry> item : states.entrySet()) {
                if (item.getValue().createdAtMs < oldestTs) {
                    oldestTs = item.getValue().createdAtMs;
                    oldestKey = item.getKey();
                }
            }
            if (oldestKey != null) {
                states.remove(oldestKey);
            }
        }
    }
    
    @Override
    public void onReceive(Context context, Intent intent) {
        String smsId = intent.getStringExtra("sms_id");
        String smsBatchId = intent.getStringExtra("sms_batch_id");
        String action = intent.getAction();
        
        SMSDTO smsDTO = new SMSDTO();
        smsDTO.setSmsId(smsId);
        smsDTO.setSmsBatchId(smsBatchId);
        
        if (SMS_SENT.equals(action)) {
            handleSentStatus(context, getResultCode(), smsDTO, intent);
        } else if (SMS_DELIVERED.equals(action)) {
            handleDeliveredStatus(context, getResultCode(), smsDTO, intent);
        }
    }
    
    private void handleSentStatus(Context context, int resultCode, SMSDTO smsDTO, Intent intent) {
        long timestamp = System.currentTimeMillis();
        String recipient = intent.getStringExtra(EXTRA_RECIPIENT);
        int partIndex = intent.getIntExtra(EXTRA_PART_INDEX, 0);
        int partTotal = intent.getIntExtra(EXTRA_PART_TOTAL, 1);
        BitSet persistedOkParts = (partTotal > 1 && resultCode == Activity.RESULT_OK)
                ? InflightSmsTracker.recordAndLoadMultipartOkParts(context, smsDTO.getSmsId(), partIndex, partTotal)
                : null;
        PartDecision decision = SENT_AGGREGATOR.onPartResult(
                smsDTO.getSmsId(),
                recipient,
                partIndex,
                partTotal,
                resultCode == Activity.RESULT_OK,
                timestamp,
                persistedOkParts
        );
        if (decision == PartDecision.WAIT_FOR_MORE_PARTS || decision == PartDecision.ALREADY_TERMINATED) {
            return;
        }
        String errorMessage = "";
        
        switch (resultCode) {
            case Activity.RESULT_OK:
                smsDTO.setStatus("SENT");
                smsDTO.setSentAtInMillis(timestamp);
                Log.d(TAG, "SMS sent successfully - ID: " + smsDTO.getSmsId());
                break;
            case SmsManager.RESULT_ERROR_GENERIC_FAILURE:
                errorMessage = "Generic failure";
                if (intent.hasExtra("errorCode")) {
                    errorMessage += " (radio error " + intent.getIntExtra("errorCode", 0) + ")";
                }
                smsDTO.setStatus("FAILED");
                smsDTO.setFailedAtInMillis(timestamp);
                smsDTO.setErrorCode(String.valueOf(resultCode));
                smsDTO.setErrorMessage(errorMessage);
                Log.e(TAG, "SMS failed to send - ID: " + smsDTO.getSmsId() + ", Error code: " + resultCode + ", Error: " + errorMessage);
                break;
            case SmsManager.RESULT_ERROR_RADIO_OFF:
                errorMessage = "Radio off";
                smsDTO.setStatus("FAILED");
                smsDTO.setFailedAtInMillis(timestamp);
                smsDTO.setErrorCode(String.valueOf(resultCode));
                smsDTO.setErrorMessage(errorMessage);
                Log.e(TAG, "SMS failed to send - ID: " + smsDTO.getSmsId() + ", Error code: " + resultCode + ", Error: " + errorMessage);
                break;
            case SmsManager.RESULT_ERROR_NULL_PDU:
                errorMessage = "Null PDU";
                smsDTO.setStatus("FAILED");
                smsDTO.setFailedAtInMillis(timestamp);
                smsDTO.setErrorCode(String.valueOf(resultCode));
                smsDTO.setErrorMessage(errorMessage);
                Log.e(TAG, "SMS failed to send - ID: " + smsDTO.getSmsId() + ", Error code: " + resultCode + ", Error: " + errorMessage);
                break;
            case SmsManager.RESULT_ERROR_NO_SERVICE:
                errorMessage = "No service";
                smsDTO.setStatus("FAILED");
                smsDTO.setFailedAtInMillis(timestamp);
                smsDTO.setErrorCode(String.valueOf(resultCode));
                smsDTO.setErrorMessage(errorMessage);
                Log.e(TAG, "SMS failed to send - ID: " + smsDTO.getSmsId() + ", Error code: " + resultCode + ", Error: " + errorMessage);
                break;
            case SmsManager.RESULT_ERROR_LIMIT_EXCEEDED:
                errorMessage = "Sending limit exceeded";
                smsDTO.setStatus("FAILED");
                smsDTO.setFailedAtInMillis(timestamp);
                smsDTO.setErrorCode(String.valueOf(resultCode));
                smsDTO.setErrorMessage(errorMessage);
                Log.e(TAG, "SMS failed to send - ID: " + smsDTO.getSmsId() + ", Error code: " + resultCode + ", Error: " + errorMessage);
                break;
            case SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED:
                errorMessage = "Short code not allowed";
                smsDTO.setStatus("FAILED");
                smsDTO.setFailedAtInMillis(timestamp);
                smsDTO.setErrorCode(String.valueOf(resultCode));
                smsDTO.setErrorMessage(errorMessage);
                Log.e(TAG, "SMS failed to send - ID: " + smsDTO.getSmsId() + ", Error code: " + resultCode + ", Error: " + errorMessage);
                break;
            case SmsManager.RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED:
                errorMessage = "Short code never allowed";
                smsDTO.setStatus("FAILED");
                smsDTO.setFailedAtInMillis(timestamp);
                smsDTO.setErrorCode(String.valueOf(resultCode));
                smsDTO.setErrorMessage(errorMessage);
                Log.e(TAG, "SMS failed to send - ID: " + smsDTO.getSmsId() + ", Error code: " + resultCode + ", Error: " + errorMessage);
                break;
            default:
                errorMessage = "Unknown error";
                smsDTO.setStatus("FAILED");
                smsDTO.setFailedAtInMillis(timestamp);
                smsDTO.setErrorCode(String.valueOf(resultCode));
                smsDTO.setErrorMessage(errorMessage);
                Log.e(TAG, "SMS failed to send - ID: " + smsDTO.getSmsId() + ", Unknown error code: " + resultCode);
                break;
        }
        
        updateSMSStatus(context, smsDTO);
    }
    
    static final class ParsedPduStatus {
        final int tpStatus;
        final boolean is3gpp2;

        ParsedPduStatus(int tpStatus, boolean is3gpp2) {
            this.tpStatus = tpStatus;
            this.is3gpp2 = is3gpp2;
        }
    }

    void handleDeliveredStatus(Context context, int resultCode, SMSDTO smsDTO, Intent intent) {
        long timestamp = System.currentTimeMillis();
        byte[] pdu = intent != null ? intent.getByteArrayExtra("pdu") : null;
        String format = intent != null ? intent.getStringExtra("format") : null;
        if (applyDeliveredStatus(resultCode, smsDTO, pdu, format, timestamp)) {
            updateSMSStatus(context, smsDTO);
        }
    }

    static boolean applyDeliveredStatus(
            int resultCode,
            SMSDTO smsDTO,
            byte[] pdu,
            String format,
            long timestamp
    ) {
        switch (resultCode) {
            case Activity.RESULT_OK:
                if (pdu == null || pdu.length == 0) {
                    smsDTO.setStatus("DELIVERED");
                    smsDTO.setDeliveredAtInMillis(timestamp);
                    Log.d(TAG, "SMS delivered successfully - ID: " + smsDTO.getSmsId());
                    return true;
                }
                ParsedPduStatus parsed = extractPduStatus(pdu, format);
                if (parsed == null) {
                    Log.w(TAG, "Ignoring unparseable SMS delivery-report PDU - ID: " + smsDTO.getSmsId());
                    return false;
                }
                return applyParsedTpStatus(smsDTO, parsed.tpStatus, parsed.is3gpp2, timestamp);
            case Activity.RESULT_CANCELED:
                String canceledMsg = "Delivery canceled";
                smsDTO.setStatus("FAILED");
                smsDTO.setFailedAtInMillis(timestamp);
                smsDTO.setErrorCode(String.valueOf(resultCode));
                smsDTO.setErrorMessage(canceledMsg);
                Log.e(TAG, "SMS delivery failed - ID: " + smsDTO.getSmsId() + ", Error code: " + resultCode + ", Error: " + canceledMsg);
                return true;
            default:
                String unknownMsg = "Unknown delivery error";
                smsDTO.setStatus("FAILED");
                smsDTO.setFailedAtInMillis(timestamp);
                smsDTO.setErrorCode(String.valueOf(resultCode));
                smsDTO.setErrorMessage(unknownMsg);
                Log.e(TAG, "SMS delivery failed - ID: " + smsDTO.getSmsId() + ", Unknown error code: " + resultCode);
                return true;
        }
    }

    @SuppressWarnings("deprecation")
    static ParsedPduStatus extractPduStatus(byte[] pdu, String format) {
        boolean formatIs3gpp2 = "3gpp2".equalsIgnoreCase(format);
        SmsMessage msg = null;
        try {
            if (format != null && !format.isEmpty()) {
                msg = SmsMessage.createFromPdu(pdu, format);
            } else {
                msg = SmsMessage.createFromPdu(pdu);
            }
        } catch (RuntimeException ignored) {
            // Pure-JVM unit tests without Android framework internals fall back to pure-Java PDU parsing.
        }
        if (msg != null) {
            try {
                int status = msg.getStatus();
                boolean is3gpp2 = formatIs3gpp2 || (status != Telephony.Sms.STATUS_NONE && (status & 0xFFFF0000) != 0);
                return new ParsedPduStatus(status, is3gpp2);
            } catch (RuntimeException ignored) {
            }
        }
        if (formatIs3gpp2) {
            Integer cdmaStatus = parse3gpp2StatusReportTpStatus(pdu);
            return cdmaStatus != null ? new ParsedPduStatus(cdmaStatus, true) : null;
        }
        Integer gsmStatus = parse3gppStatusReportTpStatus(pdu);
        return gsmStatus != null ? new ParsedPduStatus(gsmStatus, false) : null;
    }

    static boolean applyParsedTpStatus(SMSDTO smsDTO, int tpStatus, boolean is3gpp2, long timestamp) {
        if (tpStatus == Telephony.Sms.STATUS_NONE) {
            smsDTO.setStatus("DELIVERED");
            smsDTO.setDeliveredAtInMillis(timestamp);
            Log.d(TAG, "SMS delivered successfully (STATUS_NONE) - ID: " + smsDTO.getSmsId());
            return true;
        }
        if (is3gpp2 || (tpStatus & 0xFFFF0000) != 0) {
            int errorClass = (tpStatus >>> 24) & 0xFF;
            int statusCode = (tpStatus >>> 16) & 0xFF;
            if (errorClass == 0 && statusCode == 2) {
                smsDTO.setStatus("DELIVERED");
                smsDTO.setDeliveredAtInMillis(timestamp);
                Log.d(TAG, "SMS delivered successfully (3GPP2) - ID: " + smsDTO.getSmsId());
                return true;
            }
            if ((errorClass == 0 && (statusCode == 0 || statusCode == 1)) || errorClass == 2) {
                Log.d(TAG, "Ignoring interim pending 3GPP2 delivery status (class "
                        + errorClass + ", code " + statusCode + ") - ID: " + smsDTO.getSmsId());
                return false;
            }
            String errorMessage = "Carrier delivery failed (3GPP2 class " + errorClass + ", code " + statusCode + ")";
            smsDTO.setStatus("FAILED");
            smsDTO.setFailedAtInMillis(timestamp);
            smsDTO.setErrorCode("CDMA_STATUS_" + tpStatus);
            smsDTO.setErrorMessage(errorMessage);
            Log.e(TAG, "SMS delivery failed - ID: " + smsDTO.getSmsId() + ", Error: " + errorMessage);
            return true;
        }

        if (tpStatus >= Telephony.Sms.STATUS_FAILED) {
            String errorMessage = "Carrier delivery failed (TP-Status 0x" + Integer.toHexString(tpStatus) + ")";
            smsDTO.setStatus("FAILED");
            smsDTO.setFailedAtInMillis(timestamp);
            smsDTO.setErrorCode("TP_STATUS_" + tpStatus);
            smsDTO.setErrorMessage(errorMessage);
            Log.e(TAG, "SMS delivery failed - ID: " + smsDTO.getSmsId() + ", Error: " + errorMessage);
            return true;
        }
        if (tpStatus >= Telephony.Sms.STATUS_PENDING) {
            Log.d(TAG, "Ignoring interim pending 3GPP delivery status (0x"
                    + Integer.toHexString(tpStatus) + ") - ID: " + smsDTO.getSmsId());
            return false;
        }
        if (tpStatus >= 0) {
            smsDTO.setStatus("DELIVERED");
            smsDTO.setDeliveredAtInMillis(timestamp);
            Log.d(TAG, "SMS delivered successfully (TP-Status 0x"
                    + Integer.toHexString(tpStatus) + ") - ID: " + smsDTO.getSmsId());
            return true;
        }
        Log.w(TAG, "Ignoring unrecognized negative 3GPP TP-Status " + tpStatus + " - ID: " + smsDTO.getSmsId());
        return false;
    }

    /**
     * Pure-Java 3GPP TS 23.040 §9.2.2.3 {@code SMS-STATUS-REPORT} parser returning the unsigned
     * {@code TP-Status} octet ({@code 0x00..0xFF}), or {@code null} if the PDU is malformed or not
     * a status report.
     */
    static Integer parse3gppStatusReportTpStatus(byte[] pdu) {
        if (pdu == null || pdu.length < 19) {
            return null;
        }
        int scaLen = pdu[0] & 0xFF;
        if (1 + scaLen < pdu.length) {
            return parse3gppTpduStatusAt(pdu, 1 + scaLen);
        }
        // Guard rare SCA-less status-report TPDU where byte 0 is the first TPDU octet.
        return parse3gppTpduStatusAt(pdu, 0);
    }

    private static Integer parse3gppTpduStatusAt(byte[] pdu, int tpduOffset) {
        if (tpduOffset < 0 || tpduOffset + 19 > pdu.length) {
            return null;
        }
        int firstOctet = pdu[tpduOffset] & 0xFF;
        if ((firstOctet & 0x03) != 0x02) {
            return null;
        }
        int raDigits = pdu[tpduOffset + 2] & 0xFF;
        if (raDigits > 20) {
            return null;
        }
        int raValueBytes = (raDigits + 1) / 2;
        int sctsOffset = tpduOffset + 4 + raValueBytes;
        int dtOffset = sctsOffset + 7;
        int statusOffset = dtOffset + 7;
        if (statusOffset >= pdu.length) {
            return null;
        }
        return pdu[statusOffset] & 0xFF;
    }

    /**
     * Pure-Java parser for Android's serialized 3GPP2 {@code SmsEnvelope} delivery-report PDU
     * (3GPP2 C.S0015-B §4.5.21 {@code SUBPARAM_MESSAGE_STATUS = 0x14}), returning the shifted status
     * matching {@link SmsMessage#getStatus()} ({@code (errorClass << 24) | (statusCode << 16)}).
     */
    static Integer parse3gpp2StatusReportTpStatus(byte[] pdu) {
        if (pdu == null || pdu.length < 28) {
            return null;
        }
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(pdu))) {
            dis.readInt(); // teleService
            dis.readInt(); // servicePresent
            dis.readInt(); // serviceCategory
            dis.readByte(); // digitMode
            dis.readByte(); // numberMode
            dis.readByte(); // numberType
            dis.readByte(); // numberPlan
            int addrDigits = dis.readUnsignedByte();
            if (addrDigits > dis.available() || dis.skipBytes(addrDigits) != addrDigits) {
                return null;
            }
            dis.readInt(); // bearerReply
            dis.readByte(); // replySeqNo
            dis.readByte(); // errorClass
            dis.readByte(); // causeCode
            int bearerLen = dis.readInt();
            if (bearerLen <= 0 || bearerLen > dis.available()) {
                return null;
            }
            byte[] bearer = new byte[bearerLen];
            dis.readFully(bearer);
            int idx = 0;
            while (idx + 2 <= bearer.length) {
                int subparamId = bearer[idx] & 0xFF;
                int subparamLen = bearer[idx + 1] & 0xFF;
                if (idx + 2 + subparamLen > bearer.length) {
                    return null;
                }
                if (subparamId == 0x14 && subparamLen >= 1) {
                    int raw = bearer[idx + 2] & 0xFF;
                    int errorClass = (raw >>> 6) & 0x03;
                    int statusCode = raw & 0x3F;
                    return (errorClass << 24) | (statusCode << 16);
                }
                idx += 2 + subparamLen;
            }
            return null;
        } catch (Exception ignored) {
            return null;
        }
    }
    
    private void updateSMSStatus(Context context, SMSDTO smsDTO) {
        InflightSmsTracker.recordTerminalOutcome(context, smsDTO);
        String deviceId = SharedPreferenceHelper.getSharedPreferenceString(context, AppConstants.SHARED_PREFS_DEVICE_ID_KEY, "");
        String apiKey = SharedPreferenceHelper.getSharedPreferenceString(context, AppConstants.SHARED_PREFS_API_KEY_KEY, "");
        
        if (deviceId.isEmpty() || apiKey.isEmpty()) {
            Log.e(TAG, "Device ID or API key not found");
            return;
        }

        SMSStatusUpdateWorker.enqueueWork(context, deviceId, smsDTO);
    }
}
