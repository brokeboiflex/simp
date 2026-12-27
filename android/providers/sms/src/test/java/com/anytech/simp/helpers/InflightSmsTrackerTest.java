package com.anytech.simp.helpers;

import android.content.SharedPreferences;

import com.anytech.simp.dtos.SMSDTO;

import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class InflightSmsTrackerTest {

    private static final class MemoryPrefs implements SharedPreferences {
        private final Map<String, Object> map = new LinkedHashMap<>();

        @Override public Map<String, ?> getAll() { return new HashMap<>(map); }
        @Override public String getString(String key, String defValue) {
            Object v = map.get(key);
            return v instanceof String ? (String) v : defValue;
        }
        @Override public Set<String> getStringSet(String key, Set<String> defValues) { return defValues; }
        @Override public int getInt(String key, int defValue) { return defValue; }
        @Override public long getLong(String key, long defValue) { return defValue; }
        @Override public float getFloat(String key, float defValue) { return defValue; }
        @Override public boolean getBoolean(String key, boolean defValue) { return defValue; }
        @Override public boolean contains(String key) { return map.containsKey(key); }
        @Override public Editor edit() { return new MemoryEditor(map); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {}
    }

    private static final class MemoryEditor implements SharedPreferences.Editor {
        private final Map<String, Object> target;
        private final Map<String, Object> puts = new LinkedHashMap<>();
        private final List<String> removes = new ArrayList<>();
        private boolean clear = false;

        MemoryEditor(Map<String, Object> target) { this.target = target; }

        @Override public SharedPreferences.Editor putString(String key, String value) { puts.put(key, value); return this; }
        @Override public SharedPreferences.Editor putStringSet(String key, Set<String> values) { puts.put(key, values); return this; }
        @Override public SharedPreferences.Editor putInt(String key, int value) { puts.put(key, value); return this; }
        @Override public SharedPreferences.Editor putLong(String key, long value) { puts.put(key, value); return this; }
        @Override public SharedPreferences.Editor putFloat(String key, float value) { puts.put(key, value); return this; }
        @Override public SharedPreferences.Editor putBoolean(String key, boolean value) { puts.put(key, value); return this; }
        @Override public SharedPreferences.Editor remove(String key) { removes.add(key); return this; }
        @Override public SharedPreferences.Editor clear() { clear = true; return this; }
        @Override public boolean commit() { apply(); return true; }
        @Override public void apply() {
            if (clear) target.clear();
            for (String k : removes) target.remove(k);
            target.putAll(puts);
        }
    }

    @Test
    public void forceStoppedSubmissionWithMissingPendingIntentRecoversFailedStatus() {
        MemoryPrefs prefs = new MemoryPrefs();
        InflightSmsTracker.recordSubmittedInPrefs(
                prefs,
                InflightSmsTracker.KIND_SMS,
                "sms-1",
                "batch-1",
                "+15550001111",
                1,
                "run-old",
                1000L
        );

        List<SMSDTO> recovered = new ArrayList<>();
        int count = InflightSmsTracker.reconcileInPrefs(
                prefs,
                "dev-1",
                "run-new",
                2500L,
                (kind, smsId, recipient, totalParts) -> false,
                (devId, dto) -> recovered.add(dto)
        );

        assertEquals(1, count);
        assertEquals(1, recovered.size());
        SMSDTO dto = recovered.get(0);
        assertEquals("sms-1", dto.getSmsId());
        assertEquals("batch-1", dto.getSmsBatchId());
        assertEquals("FAILED", dto.getStatus());
        assertEquals("STATUS_CALLBACK_LOST", dto.getErrorCode());

        InflightSmsTracker.acknowledgeServerSyncedInPrefs(prefs, "sms-1", "FAILED");
        assertFalse(prefs.contains("sms-1"));
    }

    @Test
    public void sigkillSurvivorWithLivePendingIntentWaitsForRadioCallback() {
        MemoryPrefs prefs = new MemoryPrefs();
        InflightSmsTracker.recordSubmittedInPrefs(
                prefs,
                InflightSmsTracker.KIND_SMS,
                "sms-2",
                "batch-2",
                "+15550002222",
                2,
                "run-old",
                1000L
        );

        List<SMSDTO> recovered = new ArrayList<>();
        int count = InflightSmsTracker.reconcileInPrefs(
                prefs,
                "dev-1",
                "run-new",
                2500L,
                (kind, smsId, recipient, totalParts) -> true,
                (devId, dto) -> recovered.add(dto)
        );

        assertEquals(0, count);
        assertTrue(recovered.isEmpty());
        assertTrue(prefs.contains("sms-2"));
    }

    @Test
    public void resolvedOutcomeSurvivesRestartAndPreservesHigherRankUpgrade() {
        MemoryPrefs prefs = new MemoryPrefs();
        InflightSmsTracker.recordSubmittedInPrefs(
                prefs,
                InflightSmsTracker.KIND_SMS,
                "sms-3",
                "batch-3",
                "+15550003333",
                1,
                "run-old",
                1000L
        );
        SMSDTO sentDto = new SMSDTO();
        sentDto.setSmsId("sms-3");
        sentDto.setSmsBatchId("batch-3");
        sentDto.setStatus("SENT");
        sentDto.setSentAtInMillis(1200L);
        InflightSmsTracker.recordTerminalOutcomeInPrefs(prefs, sentDto, "run-old", 1200L);

        List<SMSDTO> recovered = new ArrayList<>();
        int count = InflightSmsTracker.reconcileInPrefs(
                prefs,
                "dev-1",
                "run-new",
                2000L,
                (kind, smsId, recipient, totalParts) -> false,
                (devId, dto) -> recovered.add(dto)
        );

        assertEquals(1, count);
        assertEquals("SENT", recovered.get(0).getStatus());

        SMSDTO deliveredDto = new SMSDTO();
        deliveredDto.setSmsId("sms-3");
        deliveredDto.setSmsBatchId("batch-3");
        deliveredDto.setStatus("DELIVERED");
        deliveredDto.setDeliveredAtInMillis(2100L);
        InflightSmsTracker.recordTerminalOutcomeInPrefs(prefs, deliveredDto, "run-new", 2100L);

        // Completing the earlier SENT sync must not erase the newer DELIVERED state.
        InflightSmsTracker.acknowledgeServerSyncedInPrefs(prefs, "sms-3", "SENT");
        assertNotNull(prefs.getString("sms-3", null));

        InflightSmsTracker.acknowledgeServerSyncedInPrefs(prefs, "sms-3", "DELIVERED");
        assertFalse(prefs.contains("sms-3"));

        // SENT -> FAILED delivery-failure upgrade must also advance and not be erased by earlier SENT sync.
        InflightSmsTracker.recordSubmittedInPrefs(
                prefs,
                InflightSmsTracker.KIND_SMS,
                "sms-3b",
                "batch-3",
                "+15550003334",
                1,
                "run-new",
                3000L
        );
        SMSDTO sent3b = new SMSDTO();
        sent3b.setSmsId("sms-3b");
        sent3b.setStatus("SENT");
        sent3b.setSentAtInMillis(3100L);
        InflightSmsTracker.recordTerminalOutcomeInPrefs(prefs, sent3b, "run-new", 3100L);

        SMSDTO failed3b = new SMSDTO();
        failed3b.setSmsId("sms-3b");
        failed3b.setStatus("FAILED");
        failed3b.setFailedAtInMillis(3200L);
        failed3b.setErrorCode("TP_STATUS_64");
        failed3b.setErrorMessage("Carrier delivery failed (TP-Status 0x40)");
        InflightSmsTracker.recordTerminalOutcomeInPrefs(prefs, failed3b, "run-new", 3200L);

        InflightSmsTracker.acknowledgeServerSyncedInPrefs(prefs, "sms-3b", "SENT");
        assertNotNull(prefs.getString("sms-3b", null));

        List<SMSDTO> recoveredFailed = new ArrayList<>();
        assertEquals(1, InflightSmsTracker.reconcileInPrefs(
                prefs,
                "dev-1",
                "run-restart",
                4000L,
                (kind, smsId, recipient, totalParts) -> false,
                (devId, dto) -> recoveredFailed.add(dto)
        ));
        assertEquals("FAILED", recoveredFailed.get(0).getStatus());
        assertEquals("TP_STATUS_64", recoveredFailed.get(0).getErrorCode());

        InflightSmsTracker.acknowledgeServerSyncedInPrefs(prefs, "sms-3b", "FAILED");
        assertFalse(prefs.contains("sms-3b"));
    }

    @Test
    public void livePendingIntentPastTwoMinutesStillWaitsForUserOrRadioCallback() {
        MemoryPrefs prefs = new MemoryPrefs();
        InflightSmsTracker.recordSubmittedInPrefs(
                prefs,
                InflightSmsTracker.KIND_SMS,
                "sms-dialog-held",
                "batch-dialog",
                "+15550004444",
                1,
                "run-old",
                1_000L
        );

        List<SMSDTO> recovered = new ArrayList<>();
        // Even 129s or 10 minutes later after a process restart (e.g. Android's bulk-SMS dialog still open),
        // a live OS PendingIntent MUST NOT be prematurely marked STATUS_CALLBACK_LOST.
        int countAt129s = InflightSmsTracker.reconcileInPrefs(
                prefs,
                "dev-1",
                "run-new",
                130_000L,
                (kind, smsId, recipient, totalParts) -> true,
                (devId, dto) -> recovered.add(dto)
        );
        assertEquals(0, countAt129s);
        assertTrue(recovered.isEmpty());
        assertTrue(prefs.contains("sms-dialog-held"));

        int countAt10Min = InflightSmsTracker.reconcileInPrefs(
                prefs,
                "dev-1",
                "run-newer",
                601_000L,
                (kind, smsId, recipient, totalParts) -> true,
                (devId, dto) -> recovered.add(dto)
        );
        assertEquals(0, countAt10Min);
        assertTrue(recovered.isEmpty());

        // Once the OS actually destroys the PendingIntent without reporting status, it transitions to FAILED.
        int countAfterDestroyed = InflightSmsTracker.reconcileInPrefs(
                prefs,
                "dev-1",
                "run-after-force-stop",
                605_000L,
                (kind, smsId, recipient, totalParts) -> false,
                (devId, dto) -> recovered.add(dto)
        );
        assertEquals(1, countAfterDestroyed);
        assertEquals("FAILED", recovered.get(0).getStatus());
        assertEquals("STATUS_CALLBACK_LOST", recovered.get(0).getErrorCode());
    }

    @Test
    public void multipartOkPartsSurviveProcessRestartWithoutFalseFailure() {
        MemoryPrefs prefs = new MemoryPrefs();
        InflightSmsTracker.recordSubmittedInPrefs(
                prefs,
                InflightSmsTracker.KIND_SMS,
                "sms-multi-3",
                "batch-multi",
                "+15550005555",
                3,
                "run-1",
                1_000L
        );

        // Part 0 succeeds in run-1 before process death.
        java.util.BitSet afterPart0 = InflightSmsTracker.recordAndLoadMultipartOkPartsInPrefs(
                prefs, "sms-multi-3", 0, 3);
        assertTrue(afterPart0.get(0));
        assertEquals(1, afterPart0.cardinality());

        // Process restarts as run-2 while parts 1 & 2 still have live PendingIntents in AMS.
        List<SMSDTO> recovered = new ArrayList<>();
        int count = InflightSmsTracker.reconcileInPrefs(
                prefs,
                "dev-1",
                "run-2",
                3_000L,
                (kind, smsId, recipient, totalParts) -> true,
                (devId, dto) -> recovered.add(dto)
        );
        assertEquals(0, count);
        assertTrue(recovered.isEmpty());

        // Fresh in-memory aggregator in run-2 receives parts 1 and 2 seeded with persisted okParts.
        com.anytech.simp.receivers.SMSStatusReceiver.MultipartSentAggregator freshAggregator =
                new com.anytech.simp.receivers.SMSStatusReceiver.MultipartSentAggregator();

        java.util.BitSet afterPart1 = InflightSmsTracker.recordAndLoadMultipartOkPartsInPrefs(
                prefs, "sms-multi-3", 1, 3);
        assertEquals(
                com.anytech.simp.receivers.SMSStatusReceiver.PartDecision.WAIT_FOR_MORE_PARTS,
                freshAggregator.onPartResult("sms-multi-3", "+15550005555", 1, 3, true, 3_100L, afterPart1)
        );

        java.util.BitSet afterPart2 = InflightSmsTracker.recordAndLoadMultipartOkPartsInPrefs(
                prefs, "sms-multi-3", 2, 3);
        assertEquals(
                com.anytech.simp.receivers.SMSStatusReceiver.PartDecision.REPORT_ALL_SENT,
                freshAggregator.onPartResult("sms-multi-3", "+15550005555", 2, 3, true, 3_200L, afterPart2)
        );
    }
}
