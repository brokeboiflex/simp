package com.anytech.simp.providers.signals

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.charset.StandardCharsets

class SignalsChangeDetectorTest {
    private fun sim(
        simNumber: Int = 1,
        carrierName: String? = "CarrierA",
        simState: String = "ready",
        roaming: Boolean = false,
        signalLevel: Int? = 4,
    ) = SignalsChangeDetector.SimSummary(simNumber, carrierName, simState, roaming, signalLevel)

    private fun summary(
        batteryLevel: Int? = 80,
        charging: Boolean = false,
        powerSaveMode: Boolean = false,
        networkConnected: Boolean = true,
        networkTransport: String = "wifi",
        sims: List<SignalsChangeDetector.SimSummary> = listOf(sim()),
    ) = SignalsChangeDetector.SnapshotSummary(
        batteryLevel = batteryLevel,
        charging = charging,
        powerSaveMode = powerSaveMode,
        networkConnected = networkConnected,
        networkTransport = networkTransport,
        sims = sims,
    )

    private fun sampleSnapshot(carrierName: String = "CarrierA", simCount: Int = 1): JsonObject {
        val sims = JsonArray()
        for (i in 1..simCount) {
            sims.add(
                JsonObject().apply {
                    addProperty("simNumber", i)
                    addProperty("subscriptionId", i)
                    addProperty("carrierName", carrierName)
                    addProperty("displayName", "SIM $i $carrierName")
                    addProperty("countryIso", "us")
                    addProperty("mcc", "310")
                    addProperty("mnc", "260")
                    addProperty("number", "+1555000000$i")
                    addProperty("isEmbedded", false)
                    addProperty("roaming", false)
                    addProperty("dataEnabled", true)
                    addProperty("simState", "ready")
                    addProperty("networkType", "LTE")
                    addProperty("signalLevel", 4)
                    addProperty("signalDbm", -85)
                    addProperty("defaultVoice", i == 1)
                    addProperty("defaultSms", i == 1)
                    addProperty("defaultData", i == 1)
                },
            )
        }
        return JsonObject().apply {
            addProperty("collectedAt", 1_700_000_000_000L)
            add(
                "battery",
                JsonObject().apply {
                    addProperty("level", 84)
                    addProperty("charging", true)
                    addProperty("chargeType", "usb")
                    addProperty("status", "charging")
                    addProperty("health", "good")
                    addProperty("temperatureC", 31.4)
                    addProperty("voltageMv", 4120)
                    addProperty("powerSaveMode", false)
                },
            )
            add(
                "network",
                JsonObject().apply {
                    addProperty("connected", true)
                    addProperty("transport", "wifi")
                    addProperty("validated", true)
                    addProperty("metered", false)
                    addProperty("wifiRssiDbm", -52)
                },
            )
            add("sims", sims)
            add(
                "device",
                JsonObject().apply {
                    addProperty("uptimeMs", 123_456L)
                    addProperty("storageFreeBytes", 10_000_000_000L)
                    addProperty("storageTotalBytes", 64_000_000_000L)
                    addProperty("memoryAvailBytes", 2_000_000_000L)
                    addProperty("memoryTotalBytes", 4_000_000_000L)
                    addProperty("lowMemory", false)
                },
            )
            add(
                "permissions",
                JsonObject().apply {
                    addProperty("phoneState", true)
                    addProperty("callLog", false)
                    addProperty("smsLog", true)
                },
            )
        }
    }

    @Test
    fun initialAndUnchangedSnapshots() {
        val base = summary()
        assertEquals("initial", SignalsChangeDetector.evaluate(1000L, null, base, 0L))
        assertNull(SignalsChangeDetector.evaluate(60_000L, base, base, 1000L))
    }

    @Test
    fun immediateTransitionsNeverThrottle() {
        val base = summary()
        val justAfter = 1001L // only 1 ms after lastEmittedAt = 1000L

        assertEquals("battery", SignalsChangeDetector.evaluate(justAfter, base, base.copy(charging = true), 1000L))
        assertEquals("battery", SignalsChangeDetector.evaluate(justAfter, base, base.copy(powerSaveMode = true), 1000L))
        assertEquals("network", SignalsChangeDetector.evaluate(justAfter, base, base.copy(networkConnected = false), 1000L))
        assertEquals("network", SignalsChangeDetector.evaluate(justAfter, base, base.copy(networkTransport = "cellular"), 1000L))
        assertEquals("sim", SignalsChangeDetector.evaluate(justAfter, base, base.copy(sims = listOf(sim(), sim(simNumber = 2))), 1000L))
        assertEquals("sim", SignalsChangeDetector.evaluate(justAfter, base, base.copy(sims = listOf(sim(carrierName = "CarrierB"))), 1000L))
        assertEquals("sim", SignalsChangeDetector.evaluate(justAfter, base, base.copy(sims = listOf(sim(simState = "absent"))), 1000L))
        assertEquals("sim", SignalsChangeDetector.evaluate(justAfter, base, base.copy(sims = listOf(sim(roaming = true))), 1000L))
    }

    @Test
    fun batteryStepAndLowBatteryTransitionsWithJitterThrottle() {
        val detector = SignalsChangeDetector()
        assertEquals("initial", detector.checkAndRecord(0L, summary(batteryLevel = 80)))

        // Small drops (< 5%) outside low battery are suppressed; detector retains 80 as baseline.
        assertNull(detector.checkAndRecord(30_000L, summary(batteryLevel = 79)))
        assertNull(detector.checkAndRecord(60_000L, summary(batteryLevel = 76)))
        // Cumulative drop reaches 5% (80 -> 75) -> emits "battery".
        assertEquals("battery", detector.checkAndRecord(90_000L, summary(batteryLevel = 75)))

        // Rapid jitter (< 5 s) is throttled, then emits once throttle elapses.
        assertNull(detector.checkAndRecord(91_000L, summary(batteryLevel = 70)))
        assertEquals("battery", detector.checkAndRecord(95_000L, summary(batteryLevel = 70)))

        // Crossing into <= 15% and dropping inside <= 15% emits on every 1% drop.
        assertEquals("battery", detector.checkAndRecord(120_000L, summary(batteryLevel = 16)))
        assertEquals("battery", detector.checkAndRecord(130_000L, summary(batteryLevel = 15)))
        assertEquals("battery", detector.checkAndRecord(140_000L, summary(batteryLevel = 14)))
        // Rising 1% inside low battery is not a drop and < 5% step -> suppressed.
        assertNull(detector.checkAndRecord(150_000L, summary(batteryLevel = 15)))
    }

    @Test
    fun signalLevelChangeIsThrottledForTenSeconds() {
        val detector = SignalsChangeDetector()
        assertEquals("initial", detector.checkAndRecord(1_000L, summary(sims = listOf(sim(signalLevel = 4)))))

        // Under 10 s -> suppressed.
        assertNull(detector.checkAndRecord(10_999L, summary(sims = listOf(sim(signalLevel = 3)))))
        // At 10 s -> emitted.
        assertEquals("sim", detector.checkAndRecord(11_000L, summary(sims = listOf(sim(signalLevel = 3)))))

        // Bouncing back within 10 s then returning to 3 produces no event.
        assertNull(detector.checkAndRecord(15_000L, summary(sims = listOf(sim(signalLevel = 4)))))
        assertNull(detector.checkAndRecord(25_000L, summary(sims = listOf(sim(signalLevel = 3)))))

        // Reset triggers fresh initial emit.
        detector.reset()
        assertEquals("initial", detector.checkAndRecord(26_000L, summary(sims = listOf(sim(signalLevel = 3)))))
    }

    @Test
    fun buildStatusEventGuarantees8KiBWireBudgetEvenForOversizedInputs() {
        val normal = sampleSnapshot()
        val event = StatusModels.buildStatusEvent(normal, "initial")
        assertEquals("initial", event.get("reason").asString)
        assertEquals(1_700_000_000_000L, event.get("collectedAt").asLong)
        assertTrue(event.has("battery"))
        assertTrue(event.has("network"))
        assertTrue(event.has("sims"))
        assertTrue(event.has("device"))
        assertTrue(event.has("permissions"))
        assertTrue(StatusModels.eventWireBytes(event) <= StatusModels.MAX_EVENT_WIRE_BYTES)

        // Absurdly huge carrier names + many SIMs must still produce <= 8192 UTF-8 wire bytes.
        val giant = sampleSnapshot(carrierName = "VeryLongCarrierName".repeat(400), simCount = 25)
        val bounded = StatusModels.buildStatusEvent(giant, "sim")
        val wireBytes = StatusModels.eventWireBytes(bounded)
        assertTrue("Expected <= 8192 bytes, got $wireBytes", wireBytes <= StatusModels.MAX_EVENT_WIRE_BYTES)
        assertEquals("sim", bounded.get("reason").asString)
        assertTrue(bounded.get("battery").isJsonObject)
        assertTrue(bounded.get("network").isJsonObject)
        assertTrue(bounded.get("sims").isJsonArray)

        try {
            StatusModels.buildStatusEvent(normal, "invalid_reason")
            fail("Expected IllegalArgumentException for invalid reason")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun buildCompactHealthHasExpectedShapeAndTinyFootprint() {
        val snap = sampleSnapshot(carrierName = "Carrier".repeat(50), simCount = 2)
        val health = StatusModels.buildCompactHealth(enabled = true, status = "ready", snapshot = snap)

        assertTrue(health.get("enabled").asBoolean)
        assertEquals("ready", health.get("status").asString)
        assertFalse(health.has("device"))

        val battery = health.getAsJsonObject("battery")
        assertEquals(84, battery.get("level").asInt)
        assertTrue(battery.get("charging").asBoolean)
        assertEquals("usb", battery.get("chargeType").asString)
        assertEquals(31.4, battery.get("temperatureC").asDouble, 0.001)
        assertEquals("good", battery.get("health").asString)
        assertFalse(battery.get("powerSaveMode").asBoolean)

        val network = health.getAsJsonObject("network")
        assertTrue(network.get("connected").asBoolean)
        assertEquals("wifi", network.get("transport").asString)
        assertTrue(network.get("validated").asBoolean)

        val sims = health.getAsJsonArray("sims")
        assertEquals(2, sims.size())
        val firstSim = sims[0].asJsonObject
        assertEquals(1, firstSim.get("simNumber").asInt)
        assertTrue(firstSim.get("carrierName").asString.length <= 64)
        assertEquals("ready", firstSim.get("simState").asString)
        assertEquals("LTE", firstSim.get("networkType").asString)
        assertEquals(4, firstSim.get("signalLevel").asInt)
        assertEquals(-85, firstSim.get("signalDbm").asInt)
        assertFalse(firstSim.get("roaming").asBoolean)

        val bytes = health.toString().toByteArray(StandardCharsets.UTF_8).size
        assertTrue("Expected compact health < 2048 bytes, got $bytes", bytes < 2048)

        // SnapshotSummary extraction matches expected fields.
        val extracted = SignalsChangeDetector.SnapshotSummary.fromSnapshot(snap)
        assertEquals(84, extracted.batteryLevel)
        assertTrue(extracted.charging)
        assertTrue(extracted.networkConnected)
        assertEquals("wifi", extracted.networkTransport)
        assertEquals(2, extracted.sims.size)
        assertEquals(4, extracted.sims[0].signalLevel)
    }

    @Test
    fun androidConstantMappersCoverAllSpecValues() {
        assertEquals("charging", StatusModels.mapBatteryStatus(StatusModels.BATTERY_STATUS_CHARGING))
        assertEquals("discharging", StatusModels.mapBatteryStatus(StatusModels.BATTERY_STATUS_DISCHARGING))
        assertEquals("full", StatusModels.mapBatteryStatus(StatusModels.BATTERY_STATUS_FULL))
        assertEquals("not_charging", StatusModels.mapBatteryStatus(StatusModels.BATTERY_STATUS_NOT_CHARGING))
        assertEquals("unknown", StatusModels.mapBatteryStatus(StatusModels.BATTERY_STATUS_UNKNOWN))
        assertEquals("unknown", StatusModels.mapBatteryStatus(99))

        assertEquals("none", StatusModels.mapBatteryPlugged(StatusModels.BATTERY_PLUGGED_NONE))
        assertEquals("ac", StatusModels.mapBatteryPlugged(StatusModels.BATTERY_PLUGGED_AC))
        assertEquals("usb", StatusModels.mapBatteryPlugged(StatusModels.BATTERY_PLUGGED_USB))
        assertEquals("wireless", StatusModels.mapBatteryPlugged(StatusModels.BATTERY_PLUGGED_WIRELESS))
        assertEquals("unknown", StatusModels.mapBatteryPlugged(99))

        assertEquals("good", StatusModels.mapBatteryHealth(StatusModels.BATTERY_HEALTH_GOOD))
        assertEquals("overheat", StatusModels.mapBatteryHealth(StatusModels.BATTERY_HEALTH_OVERHEAT))
        assertEquals("dead", StatusModels.mapBatteryHealth(StatusModels.BATTERY_HEALTH_DEAD))
        assertEquals("over_voltage", StatusModels.mapBatteryHealth(StatusModels.BATTERY_HEALTH_OVER_VOLTAGE))
        assertEquals("cold", StatusModels.mapBatteryHealth(StatusModels.BATTERY_HEALTH_COLD))
        assertEquals("unknown", StatusModels.mapBatteryHealth(StatusModels.BATTERY_HEALTH_UNKNOWN))
        assertEquals("unknown", StatusModels.mapBatteryHealth(99))

        assertEquals("ready", StatusModels.mapSimState(StatusModels.SIM_STATE_READY))
        assertEquals("absent", StatusModels.mapSimState(StatusModels.SIM_STATE_ABSENT))
        assertEquals("pin_required", StatusModels.mapSimState(StatusModels.SIM_STATE_PIN_REQUIRED))
        assertEquals("puk_required", StatusModels.mapSimState(StatusModels.SIM_STATE_PUK_REQUIRED))
        assertEquals("network_locked", StatusModels.mapSimState(StatusModels.SIM_STATE_NETWORK_LOCKED))
        assertEquals("not_ready", StatusModels.mapSimState(StatusModels.SIM_STATE_NOT_READY))
        assertEquals("unknown", StatusModels.mapSimState(StatusModels.SIM_STATE_UNKNOWN))
        assertEquals("unknown", StatusModels.mapSimState(99))

        assertEquals("5G", StatusModels.mapNetworkType(StatusModels.NETWORK_TYPE_NR))
        assertEquals("LTE", StatusModels.mapNetworkType(StatusModels.NETWORK_TYPE_LTE))
        assertEquals("HSPA", StatusModels.mapNetworkType(StatusModels.NETWORK_TYPE_HSPAP))
        assertEquals("HSPA", StatusModels.mapNetworkType(StatusModels.NETWORK_TYPE_HSPA))
        assertEquals("HSPA", StatusModels.mapNetworkType(StatusModels.NETWORK_TYPE_HSDPA))
        assertEquals("HSPA", StatusModels.mapNetworkType(StatusModels.NETWORK_TYPE_HSUPA))
        assertEquals("UMTS", StatusModels.mapNetworkType(StatusModels.NETWORK_TYPE_UMTS))
        assertEquals("EDGE", StatusModels.mapNetworkType(StatusModels.NETWORK_TYPE_EDGE))
        assertEquals("GPRS", StatusModels.mapNetworkType(StatusModels.NETWORK_TYPE_GPRS))
        assertEquals("CDMA", StatusModels.mapNetworkType(StatusModels.NETWORK_TYPE_CDMA))
        assertEquals("CDMA", StatusModels.mapNetworkType(StatusModels.NETWORK_TYPE_1xRTT))
        assertEquals("CDMA", StatusModels.mapNetworkType(StatusModels.NETWORK_TYPE_EVDO_A))
        assertEquals("GSM", StatusModels.mapNetworkType(StatusModels.NETWORK_TYPE_GSM))
        assertEquals("IWLAN", StatusModels.mapNetworkType(StatusModels.NETWORK_TYPE_IWLAN))
        assertEquals("UNKNOWN", StatusModels.mapNetworkType(StatusModels.NETWORK_TYPE_UNKNOWN))
        assertEquals("UNKNOWN", StatusModels.mapNetworkType(999))

        assertEquals(84, StatusModels.computeBatteryLevel(84, 100))
        assertEquals(50, StatusModels.computeBatteryLevel(25, 50))
        assertNull(StatusModels.computeBatteryLevel(-1, 100))
        assertNull(StatusModels.computeBatteryLevel(50, 0))

        assertEquals(31.4, StatusModels.computeTemperatureC(314)!!, 0.0001)
        assertNull(StatusModels.computeTemperatureC(Int.MIN_VALUE))

        assertEquals(4120, StatusModels.computeVoltageMv(4120))
        assertNull(StatusModels.computeVoltageMv(0))
        assertNull(StatusModels.computeVoltageMv(-1))

        assertTrue(StatusModels.isCharging("charging", "usb"))
        assertTrue(StatusModels.isCharging("full", "ac"))
        assertFalse(StatusModels.isCharging("full", "none"))
        assertFalse(StatusModels.isCharging("discharging", "none"))
        assertFalse(StatusModels.isCharging("not_charging", "usb"))

        // Verify null fields in compact health serialize cleanly as JsonNull
        val minimal = JsonObject()
        val compact = StatusModels.buildCompactHealth(false, "disabled", minimal)
        assertEquals(JsonNull.INSTANCE, compact.getAsJsonObject("battery").get("level"))
        assertEquals(JsonNull.INSTANCE, compact.getAsJsonObject("network").get("wifiRssiDbm"))
    }

    @Test
    fun nullToNonNullTransitionsAndNegativeClockRollback() {
        val noLevel = summary(batteryLevel = null, sims = listOf(sim(signalLevel = null)))
        val withLevel = summary(batteryLevel = 80, sims = listOf(sim(signalLevel = 3)))

        // null -> null unchanged
        assertNull(SignalsChangeDetector.evaluate(60_000L, noLevel, noLevel, 1_000L))

        // null <-> non-null battery level emits after throttle and immediately on clock rollback (elapsedMs < 0)
        assertNull(SignalsChangeDetector.evaluate(2_000L, noLevel, noLevel.copy(batteryLevel = 80), 1_000L))
        assertEquals("battery", SignalsChangeDetector.evaluate(6_000L, noLevel, noLevel.copy(batteryLevel = 80), 1_000L))
        assertEquals("battery", SignalsChangeDetector.evaluate(6_000L, withLevel, withLevel.copy(batteryLevel = null), 1_000L))
        assertEquals("battery", SignalsChangeDetector.evaluate(500L, noLevel, noLevel.copy(batteryLevel = 80), 1_000L))

        // null <-> non-null signal level obeys 10 s throttle and recovers on negative clock rollback
        assertNull(SignalsChangeDetector.evaluate(10_999L, noLevel, noLevel.copy(sims = listOf(sim(signalLevel = 3))), 1_000L))
        assertEquals("sim", SignalsChangeDetector.evaluate(11_000L, noLevel, noLevel.copy(sims = listOf(sim(signalLevel = 3))), 1_000L))
        assertEquals("sim", SignalsChangeDetector.evaluate(11_000L, withLevel, withLevel.copy(sims = listOf(sim(signalLevel = null))), 1_000L))
        assertEquals("sim", SignalsChangeDetector.evaluate(500L, withLevel, withLevel.copy(sims = listOf(sim(signalLevel = 2))), 1_000L))
    }
}
