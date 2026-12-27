package com.anytech.simp.helpers;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

import com.anytech.simp.AppConstants;
import com.anytech.simp.dtos.SMSDTO;
import com.anytech.simp.mms.MmsSentReceiver;
import com.anytech.simp.receivers.SMSStatusReceiver;
import com.anytech.simp.workers.SMSStatusUpdateWorker;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Tracks locally submitted outbound SMS/MMS messages until {@link SMSStatusUpdateWorker} confirms
 * status delivery to the gateway, recovering lost radio {@link PendingIntent} callbacks when the
 * app process is killed, force-stopped, or rebooted mid-submission.
 */
public final class InflightSmsTracker {
    private static final String TAG = "InflightSmsTracker";
    static final String PREFS_NAME = "simp_inflight_sms";
    static final String STATE_SUBMITTED = "SUBMITTED";
    static final String STATE_RESOLVED = "RESOLVED";
    static final String KIND_SMS = "sms";
    static final String KIND_MMS = "mms";
    static final int MAX_RECORDS = 512;
    static final long MAX_RETENTION_MS = 48L * 60L * 60L * 1000L;
    static final long SAME_PROCESS_REQUEUE_AGE_MS = 30_000L;

    static final String PROCESS_RUN_ID = UUID.randomUUID().toString();
    private static final Gson GSON = new Gson();

    public interface PendingIntentProbe {
        boolean isLive(String kind, String smsId, String recipient, int totalParts);
    }

    public interface WorkerRequeuer {
        void requeue(String deviceId, SMSDTO dto);
    }

    private InflightSmsTracker() {}

    public static void recordSmsSubmitted(
            Context context,
            String smsId,
            String smsBatchId,
            String recipient,
            int totalParts
    ) {
        if (context == null || smsId == null || smsId.isEmpty()) return;
        SharedPreferences prefs = safePrefs(context);
        if (prefs == null) return;
        recordSubmittedInPrefs(
                prefs,
                KIND_SMS,
                smsId,
                smsBatchId,
                recipient,
                Math.max(1, totalParts),
                PROCESS_RUN_ID,
                System.currentTimeMillis()
        );
    }

    public static void recordMmsSubmitted(Context context, String smsId, String smsBatchId) {
        if (context == null || smsId == null || smsId.isEmpty()) return;
        SharedPreferences prefs = safePrefs(context);
        if (prefs == null) return;
        recordSubmittedInPrefs(
                prefs,
                KIND_MMS,
                smsId,
                smsBatchId,
                "",
                1,
                PROCESS_RUN_ID,
                System.currentTimeMillis()
        );
    }

    static synchronized void recordSubmittedInPrefs(
            SharedPreferences prefs,
            String kind,
            String smsId,
            String smsBatchId,
            String recipient,
            int totalParts,
            String processRunId,
            long nowMs
    ) {
        JsonObject record = new JsonObject();
        record.addProperty("kind", kind);
        record.addProperty("smsId", smsId);
        if (smsBatchId != null && !smsBatchId.isEmpty()) {
            record.addProperty("smsBatchId", smsBatchId);
        }
        record.addProperty("recipient", recipient == null ? "" : recipient);
        record.addProperty("totalParts", Math.max(1, totalParts));
        record.addProperty("submittedAt", nowMs);
        record.addProperty("updatedAt", nowMs);
        record.addProperty("processRunId", processRunId);
        record.addProperty("state", STATE_SUBMITTED);

        SharedPreferences.Editor editor = prefs.edit();
        pruneExcessLocked(prefs.getAll(), editor, smsId, nowMs);
        editor.putString(smsId, record.toString());
        editor.commit();
    }

    public static void recordTerminalOutcome(Context context, SMSDTO smsDTO) {
        if (context == null || smsDTO == null) return;
        String smsId = smsDTO.getSmsId();
        String status = smsDTO.getStatus();
        if (smsId == null || smsId.isEmpty() || status == null || status.isEmpty()) return;
        SharedPreferences prefs = safePrefs(context);
        if (prefs == null) return;
        recordTerminalOutcomeInPrefs(prefs, smsDTO, PROCESS_RUN_ID, System.currentTimeMillis());
    }

    static synchronized void recordTerminalOutcomeInPrefs(
            SharedPreferences prefs,
            SMSDTO smsDTO,
            String processRunId,
            long nowMs
    ) {
        String smsId = smsDTO.getSmsId();
        smsDTO.setStatus(normalizeWireStatus(smsDTO.getStatus()));
        String existingRaw = prefs.getString(smsId, null);
        // Delivery receipts for old messages that already left the in-flight table do not need a new entry.
        if (existingRaw == null && "DELIVERED".equals(smsDTO.getStatus())) {
            return;
        }
        JsonObject record = parseObject(existingRaw);
        if (record == null) {
            record = new JsonObject();
            record.addProperty("kind", KIND_SMS);
            record.addProperty("smsId", smsId);
            if (smsDTO.getSmsBatchId() != null && !smsDTO.getSmsBatchId().isEmpty()) {
                record.addProperty("smsBatchId", smsDTO.getSmsBatchId());
            }
            record.addProperty("submittedAt", nowMs);
        } else if (STATE_RESOLVED.equals(stringField(record, "state"))) {
            JsonObject priorDtoObj = record.has("dto") && record.get("dto").isJsonObject()
                    ? record.getAsJsonObject("dto")
                    : null;
            String priorStatus = stringField(priorDtoObj, "status");
            if (!shouldAdvanceResolvedStatus(priorStatus, smsDTO.getStatus())) {
                return;
            }
        }
        record.addProperty("state", STATE_RESOLVED);
        record.addProperty("processRunId", processRunId);
        record.addProperty("updatedAt", nowMs);
        record.add("dto", GSON.toJsonTree(smsDTO).getAsJsonObject());

        SharedPreferences.Editor editor = prefs.edit();
        pruneExcessLocked(prefs.getAll(), editor, smsId, nowMs);
        editor.putString(smsId, record.toString());
        editor.commit();
    }

    private static String normalizeWireStatus(String status) {
        if (status == null) return null;
        if ("DELIVERY_FAILED".equalsIgnoreCase(status)) return "FAILED";
        return status;
    }

    private static boolean shouldAdvanceResolvedStatus(String priorStatus, String nextStatus) {
        if (priorStatus == null || nextStatus == null) return true;
        String prior = normalizeWireStatus(priorStatus);
        String next = normalizeWireStatus(nextStatus);
        if (prior.equals(next)) return false;
        if ("DELIVERED".equals(prior) || "FAILED".equals(prior)) {
            return false;
        }
        return "SENT".equals(prior)
                && ("DELIVERED".equals(next) || "FAILED".equals(next));
    }

    public static BitSet recordAndLoadMultipartOkParts(
            Context context,
            String smsId,
            int partIndex,
            int partTotal
    ) {
        BitSet fallback = new BitSet(Math.max(1, partTotal));
        if (partIndex >= 0 && partIndex < partTotal) {
            fallback.set(partIndex);
        }
        if (context == null || smsId == null || smsId.isEmpty() || partTotal <= 1) {
            return fallback;
        }
        SharedPreferences prefs = safePrefs(context);
        if (prefs == null) return fallback;
        return recordAndLoadMultipartOkPartsInPrefs(prefs, smsId, partIndex, partTotal);
    }

    static synchronized BitSet recordAndLoadMultipartOkPartsInPrefs(
            SharedPreferences prefs,
            String smsId,
            int partIndex,
            int partTotal
    ) {
        BitSet okParts = new BitSet(Math.max(1, partTotal));
        if (partIndex >= 0 && partIndex < partTotal) {
            okParts.set(partIndex);
        }
        if (prefs == null || smsId == null || smsId.isEmpty() || partTotal <= 1) {
            return okParts;
        }
        JsonObject record = parseObject(prefs.getString(smsId, null));
        if (record == null) {
            return okParts;
        }
        if (record.has("okParts") && record.get("okParts").isJsonArray()) {
            for (JsonElement el : record.getAsJsonArray("okParts")) {
                if (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) {
                    try {
                        int idx = el.getAsInt();
                        if (idx >= 0 && idx < partTotal) {
                            okParts.set(idx);
                        }
                    } catch (RuntimeException ignored) {
                    }
                }
            }
        }
        if (STATE_SUBMITTED.equals(stringField(record, "state"))) {
            com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
            for (int idx = okParts.nextSetBit(0); idx >= 0; idx = okParts.nextSetBit(idx + 1)) {
                arr.add(idx);
            }
            record.add("okParts", arr);
            prefs.edit().putString(smsId, record.toString()).commit();
        }
        return okParts;
    }

    public static void acknowledgeServerSynced(Context context, String smsId, String syncedStatus) {
        if (context == null || smsId == null || smsId.isEmpty()) return;
        SharedPreferences prefs = safePrefs(context);
        if (prefs == null) return;
        acknowledgeServerSyncedInPrefs(prefs, smsId, syncedStatus);
    }

    static synchronized void acknowledgeServerSyncedInPrefs(
            SharedPreferences prefs,
            String smsId,
            String syncedStatus
    ) {
        String raw = prefs.getString(smsId, null);
        if (raw == null) return;
        JsonObject record = parseObject(raw);
        if (record != null && STATE_RESOLVED.equals(stringField(record, "state"))) {
            JsonObject dtoObj = record.has("dto") && record.get("dto").isJsonObject()
                    ? record.getAsJsonObject("dto")
                    : null;
            String currentStatus = stringField(dtoObj, "status");
            // Keep the entry if a higher-rank status (e.g. DELIVERED) arrived while SENT was syncing.
            if (currentStatus != null && syncedStatus != null && !currentStatus.equals(syncedStatus)
                    && shouldAdvanceResolvedStatus(syncedStatus, currentStatus)) {
                return;
            }
        }
        prefs.edit().remove(smsId).commit();
    }

    public static void reconcile(Context context) {
        if (context == null) return;
        final Context appContext = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        SharedPreferences prefs = safePrefs(appContext);
        if (prefs == null) return;
        String deviceId = SharedPreferenceHelper.getSharedPreferenceString(
                appContext, AppConstants.SHARED_PREFS_DEVICE_ID_KEY, "");
        String apiKey = SharedPreferenceHelper.getSharedPreferenceString(
                appContext, AppConstants.SHARED_PREFS_API_KEY_KEY, "");
        if (deviceId.isEmpty() || apiKey.isEmpty()) return;

        reconcileInPrefs(
                prefs,
                deviceId,
                PROCESS_RUN_ID,
                System.currentTimeMillis(),
                (kind, smsId, recipient, totalParts) -> hasLiveSystemPendingIntent(appContext, kind, smsId, recipient, totalParts),
                (devId, dto) -> SMSStatusUpdateWorker.enqueueRecoveryWork(appContext, devId, dto)
        );
    }

    static synchronized int reconcileInPrefs(
            SharedPreferences prefs,
            String deviceId,
            String currentProcessRunId,
            long nowMs,
            PendingIntentProbe probe,
            WorkerRequeuer requeuer
    ) {
        Map<String, ?> all = prefs.getAll();
        if (all == null || all.isEmpty()) return 0;

        List<SMSDTO> toEnqueue = new ArrayList<>();
        SharedPreferences.Editor editor = prefs.edit();
        boolean dirty = false;

        for (Map.Entry<String, ?> entry : all.entrySet()) {
            String key = entry.getKey();
            if (key == null || !(entry.getValue() instanceof String)) {
                if (key != null) {
                    editor.remove(key);
                    dirty = true;
                }
                continue;
            }
            JsonObject record = parseObject((String) entry.getValue());
            String smsId = stringField(record, "smsId");
            if (record == null || smsId == null || smsId.isEmpty()) {
                editor.remove(key);
                dirty = true;
                continue;
            }
            long submittedAt = longField(record, "submittedAt", nowMs);
            long updatedAt = longField(record, "updatedAt", submittedAt);
            if (nowMs - submittedAt > MAX_RETENTION_MS) {
                editor.remove(key);
                dirty = true;
                continue;
            }
            String state = stringField(record, "state");
            String recordRunId = stringField(record, "processRunId");
            boolean sameProcess = currentProcessRunId != null && currentProcessRunId.equals(recordRunId);

            if (STATE_RESOLVED.equals(state)) {
                if (sameProcess && (nowMs - updatedAt) < SAME_PROCESS_REQUEUE_AGE_MS) {
                    continue;
                }
                JsonObject dtoObj = record.has("dto") && record.get("dto").isJsonObject()
                        ? record.getAsJsonObject("dto")
                        : null;
                SMSDTO dto = dtoObj != null ? GSON.fromJson(dtoObj, SMSDTO.class) : null;
                if (dto == null || dto.getSmsId() == null || dto.getStatus() == null) {
                    editor.remove(key);
                    dirty = true;
                    continue;
                }
                dto.setStatus(normalizeWireStatus(dto.getStatus()));
                record.addProperty("processRunId", currentProcessRunId);
                record.addProperty("updatedAt", nowMs);
                editor.putString(key, record.toString());
                dirty = true;
                toEnqueue.add(dto);
            } else if (STATE_SUBMITTED.equals(state)) {
                if (sameProcess) {
                    continue;
                }
                String kind = stringField(record, "kind");
                String recipient = stringField(record, "recipient");
                int totalParts = (int) longField(record, "totalParts", 1L);
                boolean liveIntent = probe != null
                        && probe.isLive(kind == null ? KIND_SMS : kind, smsId, recipient == null ? "" : recipient, Math.max(1, totalParts));
                if (liveIntent) {
                    continue;
                }
                SMSDTO lostDto = new SMSDTO();
                lostDto.setSmsId(smsId);
                String batchId = stringField(record, "smsBatchId");
                if (batchId != null && !batchId.isEmpty()) {
                    lostDto.setSmsBatchId(batchId);
                }
                lostDto.setStatus("FAILED");
                lostDto.setFailedAtInMillis(nowMs);
                lostDto.setErrorCode("STATUS_CALLBACK_LOST");
                lostDto.setErrorMessage("App was force-stopped or restarted and the OS destroyed its pending SMS status callback");

                record.addProperty("state", STATE_RESOLVED);
                record.addProperty("processRunId", currentProcessRunId);
                record.addProperty("updatedAt", nowMs);
                record.add("dto", GSON.toJsonTree(lostDto).getAsJsonObject());
                editor.putString(key, record.toString());
                dirty = true;
                toEnqueue.add(lostDto);
            } else {
                editor.remove(key);
                dirty = true;
            }
        }

        if (dirty) {
            editor.commit();
        }
        for (SMSDTO dto : toEnqueue) {
            try {
                requeuer.requeue(deviceId, dto);
            } catch (RuntimeException e) {
                Log.w(TAG, "Deferred SMS status recovery enqueue failed: " + e.getClass().getSimpleName());
            }
        }
        return toEnqueue.size();
    }

    private static boolean hasLiveSystemPendingIntent(
            Context context,
            String kind,
            String smsId,
            String recipient,
            int totalParts
    ) {
        try {
            if (KIND_MMS.equals(kind)) {
                Intent mmsIntent = new Intent(context, MmsSentReceiver.class).setAction(MmsSentReceiver.ACTION);
                int flags = PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_ONE_SHOT
                        | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                return PendingIntent.getBroadcast(context, smsId.hashCode(), mmsIntent, flags) != null;
            }
            int flags = PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_ONE_SHOT
                    | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_MUTABLE : 0);
            for (int partIndex = 0; partIndex < totalParts; partIndex++) {
                Intent sentIntent = new Intent(context, SMSStatusReceiver.class)
                        .setAction(SMSStatusReceiver.SMS_SENT);
                int requestCode = SMSHelper.pendingIntentRequestCode(
                        SMSStatusReceiver.SMS_SENT, smsId, recipient, partIndex);
                if (PendingIntent.getBroadcast(context, requestCode, sentIntent, flags) != null) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static void pruneExcessLocked(
            Map<String, ?> all,
            SharedPreferences.Editor editor,
            String incomingKey,
            long nowMs
    ) {
        if (all == null || all.isEmpty()) return;
        List<Map.Entry<String, Long>> surviving = new ArrayList<>();
        for (Map.Entry<String, ?> entry : all.entrySet()) {
            String key = entry.getKey();
            if (key == null || key.equals(incomingKey)) continue;
            if (!(entry.getValue() instanceof String)) {
                editor.remove(key);
                continue;
            }
            JsonObject obj = parseObject((String) entry.getValue());
            long submittedAt = longField(obj, "submittedAt", 0L);
            if (obj == null || submittedAt <= 0L || (nowMs - submittedAt) > MAX_RETENTION_MS) {
                editor.remove(key);
            } else {
                surviving.add(new java.util.AbstractMap.SimpleImmutableEntry<>(key, submittedAt));
            }
        }
        if (surviving.size() >= MAX_RECORDS) {
            surviving.sort(Comparator
                    .comparingLong((Map.Entry<String, Long> e) -> e.getValue())
                    .thenComparing(Map.Entry::getKey));
            int excess = surviving.size() - MAX_RECORDS + 1;
            for (int i = 0; i < excess; i++) {
                editor.remove(surviving.get(i).getKey());
            }
        }
    }

    private static SharedPreferences safePrefs(Context context) {
        try {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static JsonObject parseObject(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        try {
            JsonElement parsed = JsonParser.parseString(raw);
            return parsed != null && parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String stringField(JsonObject obj, String key) {
        if (obj == null || key == null || !obj.has(key)) return null;
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString() ? el.getAsString() : null;
    }

    private static long longField(JsonObject obj, String key, long fallback) {
        if (obj == null || key == null || !obj.has(key)) return fallback;
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) return fallback;
        try {
            return el.getAsLong();
        } catch (RuntimeException e) {
            return fallback;
        }
    }
}
