package com.anytech.simp.providers.signals

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.Executor

class SignalsEngineTest {
    private class Harness(
        var enabledPref: Boolean = false,
        var phoneState: Boolean = true,
        var phonePermissions: Boolean = true,
        var callLogPerm: Boolean = true,
        var smsLogPerm: Boolean = true,
        var nowMs: Long = 10_000L,
    ) {
        var collectCount = 0
        var collectThrows = false
        var batteryLevel = 80
        var charging = false
        var listenerActive = false
        var listenerRegistrations = 0
        var alertShown = false
        var scheduledPeriodic: Runnable? = null
        var onSystemSignalChanged: (() -> Unit)? = null
        var lastCallLogQuery: LogQuery.CallLogQuery? = null
        var lastSmsLogQuery: LogQuery.SmsLogQuery? = null
        val emittedEvents = ArrayList<Pair<String, JsonObject>>()

        private val direct = Executor { it.run() }

        val engine = SignalsEngine(
            SignalsEngine.Dependencies(
                getEnabled = { enabledPref },
                setEnabled = { enabledPref = it },
                hasPhoneState = { phoneState },
                hasPhonePermissions = { phonePermissions },
                hasCallLogPermission = { callLogPerm },
                hasSmsLogPermission = { smsLogPerm },
                collectSnapshot = {
                    collectCount++
                    if (collectThrows) throw RuntimeException("boom")
                    buildSnapshot()
                },
                readCallLog = { q ->
                    lastCallLogQuery = q
                    JsonObject().apply { addProperty("kind", "call_log") }
                },
                readSmsLog = { q ->
                    lastSmsLogQuery = q
                    JsonObject().apply { addProperty("kind", "sms_log") }
                },
                elapsedRealtimeMs = { nowMs },
                registerSystemListeners = { onChanged ->
                    listenerRegistrations++
                    listenerActive = true
                    onSystemSignalChanged = onChanged
                    {
                        listenerActive = false
                        onSystemSignalChanged = null
                    }
                },
                showPermissionAlert = { alertShown = true },
                clearPermissionAlert = { alertShown = false },
                emitEvent = { _, type, data -> emittedEvents.add(type to data) },
                worker = direct,
                postMain = { it.run() },
                postMainDelayed = { r, _ -> scheduledPeriodic = r },
                removeMainCallbacks = { r -> if (scheduledPeriodic === r) scheduledPeriodic = null },
            ),
        )

        private fun buildSnapshot(): JsonObject = JsonObject().apply {
            addProperty("collectedAt", 1_700_000_000_000L + nowMs)
            add(
                "battery",
                JsonObject().apply {
                    addProperty("level", batteryLevel)
                    addProperty("charging", charging)
                    addProperty("chargeType", if (charging) "usb" else "none")
                    addProperty("status", if (charging) "charging" else "discharging")
                    addProperty("health", "good")
                    addProperty("temperatureC", 30.0)
                    addProperty("voltageMv", 4000)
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
                    addProperty("wifiRssiDbm", -55)
                },
            )
            add("sims", JsonArray())
            add(
                "device",
                JsonObject().apply {
                    addProperty("uptimeMs", nowMs)
                    addProperty("storageFreeBytes", 1024L)
                    addProperty("storageTotalBytes", 2048L)
                    addProperty("memoryAvailBytes", 512L)
                    addProperty("memoryTotalBytes", 1024L)
                    addProperty("lowMemory", false)
                },
            )
            add(
                "permissions",
                JsonObject().apply {
                    addProperty("phoneState", phoneState)
                    addProperty("callLog", callLogPerm)
                    addProperty("smsLog", smsLogPerm)
                },
            )
        }
    }

    private fun assertIllegalState(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalStateException")
        } catch (_: IllegalStateException) {
            // Expected
        }
    }

    private fun assertIllegalArg(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun executeEnforcesDualConsentAndValidatesCommands() {
        val h = Harness(enabledPref = false)
        h.engine.start(null)

        // Disabled + ungranted -> rejected for all 3 commands
        for (cmd in listOf("signals.status", "signals.call_log", "signals.sms_log")) {
            assertIllegalState { h.engine.execute(cmd, JsonObject()) }
        }

        // Enabled + ungranted -> still rejected
        h.engine.setEnabled(true)
        for (cmd in listOf("signals.status", "signals.call_log", "signals.sms_log")) {
            assertIllegalState { h.engine.execute(cmd, JsonObject()) }
        }

        // Disabled + granted -> still rejected
        h.engine.setEnabled(false)
        h.engine.grants(true)
        for (cmd in listOf("signals.status", "signals.call_log", "signals.sms_log")) {
            assertIllegalState { h.engine.execute(cmd, JsonObject()) }
        }

        // Both enabled + granted -> succeeds for all 3 commands
        h.engine.setEnabled(true)
        val statusRes = h.engine.execute("signals.status", JsonObject())
        assertTrue(statusRes.has("battery"))
        assertTrue(statusRes.has("device"))

        val callRes = h.engine.execute("signals.call_log", JsonObject().apply { addProperty("limit", 15); addProperty("order", "asc") })
        assertEquals("call_log", callRes.get("kind").asString)
        assertEquals(15, h.lastCallLogQuery?.limit)
        assertEquals("asc", h.lastCallLogQuery?.order)

        val smsRes = h.engine.execute("signals.sms_log", JsonObject().apply { addProperty("box", "inbox"); addProperty("maxBodyLength", 200) })
        assertEquals("sms_log", smsRes.get("kind").asString)
        assertEquals("inbox", h.lastSmsLogQuery?.box)
        assertEquals(200, h.lastSmsLogQuery?.maxBodyLength)

        // Unknown command and unknown params on signals.status rejected
        assertIllegalArg { h.engine.execute("signals.unknown", JsonObject()) }
        assertIllegalArg { h.engine.execute("signals.status", JsonObject().apply { addProperty("unexpected", 1) }) }
    }

    @Test
    fun healthDoesNotLeakTelemetryWhenDisabledAndReportsCompactHealthWhenEnabled() {
        val h = Harness(enabledPref = false, phoneState = false, callLogPerm = true, smsLogPerm = false)
        h.engine.start(null)

        val disabled = h.engine.health()
        assertFalse(disabled.get("enabled").asBoolean)
        assertEquals("disabled", disabled.get("status").asString)
        assertFalse(disabled.has("battery"))
        assertFalse(disabled.has("network"))
        assertFalse(disabled.has("sims"))
        assertFalse(disabled.has("device"))
        assertEquals(0, h.collectCount)
        assertFalse(disabled.getAsJsonObject("permissions").get("phoneState").asBoolean)
        assertTrue(disabled.getAsJsonObject("permissions").get("callLog").asBoolean)

        h.engine.setEnabled(true)
        val waiting = h.engine.health()
        assertTrue(waiting.get("enabled").asBoolean)
        assertEquals("waiting_for_grant", waiting.get("status").asString)
        assertTrue(waiting.has("battery"))
        assertTrue(waiting.has("network"))
        assertTrue(waiting.has("sims"))
        assertFalse(waiting.has("device"))

        h.engine.grants(true)
        val needsPerm = h.engine.health()
        assertEquals("needs_phone_permission", needsPerm.get("status").asString)

        h.phoneState = true
        val ready = h.engine.health()
        assertEquals("ready", ready.get("status").asString)
    }

    @Test
    fun grantRevocationStopsEventsAndReGrantEmitsFreshInitialEvent() {
        val h = Harness(enabledPref = true)
        h.engine.start(null)
        assertTrue(h.emittedEvents.isEmpty())

        // Granting emits initial snapshot once.
        h.engine.grants(true)
        assertEquals(1, h.emittedEvents.size)
        assertEquals("signals.status", h.emittedEvents[0].first)
        assertEquals("initial", h.emittedEvents[0].second.get("reason").asString)

        // Repeated heartbeat grants(true) does NOT reset detector or re-emit initial.
        h.engine.grants(true)
        assertEquals(1, h.emittedEvents.size)

        // Charging transition emits immediately while granted.
        h.charging = true
        h.onSystemSignalChanged?.invoke()
        assertEquals(2, h.emittedEvents.size)
        assertEquals("battery", h.emittedEvents[1].second.get("reason").asString)

        // Revoking grant stops further events even if system changes occur.
        h.engine.grants(false)
        h.charging = false
        h.onSystemSignalChanged?.invoke()
        assertEquals(2, h.emittedEvents.size)

        // Re-granting resets change detector and emits a fresh "initial" event.
        h.engine.grants(true)
        assertEquals(3, h.emittedEvents.size)
        assertEquals("initial", h.emittedEvents[2].second.get("reason").asString)
    }

    @Test
    fun stopPreventsPeriodicReArmAndManagesListenersAndAlerts() {
        val h = Harness(enabledPref = true, phonePermissions = false)
        h.engine.start(null)
        assertTrue(h.listenerActive)
        assertTrue(h.alertShown)
        assertNotNull(h.scheduledPeriodic)

        // Granting phone permissions clears setup alert.
        h.phonePermissions = true
        h.engine.refreshNow()
        assertFalse(h.alertShown)

        // Revoking phone permission shows alert again; stop clears alert, unregisters listeners, and stops periodic re-arming.
        h.phonePermissions = false
        h.engine.refreshNow()
        assertTrue(h.alertShown)

        h.engine.stop()
        assertFalse(h.listenerActive)
        assertFalse(h.alertShown)
        assertNull(h.scheduledPeriodic)

        // Even if a stale periodic callback fires after stop(), it must not re-arm itself.
        h.engine.periodicRefresh.run()
        assertNull(h.scheduledPeriodic)
    }

    @Test
    fun snapshotAsyncDeliversResultAndHandlesErrorsSafely() {
        val h = Harness(enabledPref = true)
        var delivered: JsonObject? = null
        h.engine.snapshotAsync { delivered = it }
        assertNotNull(delivered)
        assertTrue(delivered!!.has("battery"))

        h.collectThrows = true
        var callbackInvoked = false
        h.engine.snapshotAsync {
            callbackInvoked = true
            delivered = it
        }
        assertTrue(callbackInvoked)
        assertNull(delivered)
    }

    @Test
    fun healthNeverBlocksCallerOnSynchronousCollectionAndServesCachedSnapshotOnceRefreshed() {
        val queuedTasks = ArrayList<Runnable>()
        var collectCalls = 0
        val engine = SignalsEngine(
            SignalsEngine.Dependencies(
                getEnabled = { true },
                setEnabled = {},
                hasPhoneState = { true },
                hasPhonePermissions = { true },
                hasCallLogPermission = { false },
                hasSmsLogPermission = { true },
                collectSnapshot = {
                    collectCalls++
                    JsonObject().apply {
                        addProperty("collectedAt", 1_700_000_050_000L)
                        add("battery", JsonObject().apply { addProperty("level", 91); addProperty("charging", true) })
                        add("network", JsonObject().apply { addProperty("connected", true); addProperty("transport", "wifi") })
                        add("sims", JsonArray())
                        add("permissions", JsonObject().apply {
                            addProperty("phoneState", true)
                            addProperty("callLog", false)
                            addProperty("smsLog", true)
                        })
                    }
                },
                readCallLog = { JsonObject() },
                readSmsLog = { JsonObject() },
                elapsedRealtimeMs = { 50_000L },
                registerSystemListeners = { { } },
                showPermissionAlert = {},
                clearPermissionAlert = {},
                emitEvent = { _, _, _ -> },
                worker = Executor { r -> queuedTasks.add(r) },
                postMain = { it.run() },
                postMainDelayed = { _, _ -> },
                removeMainCallbacks = {},
            ),
        )
        engine.grants(true)

        // Caller invokes health() BEFORE background worker drains: ZERO synchronous collectSnapshot() calls!
        val beforeDrain = engine.health()
        assertEquals(0, collectCalls)
        assertEquals("ready", beforeDrain.get("status").asString)
        assertEquals(1, queuedTasks.size)

        // Drain background worker -> cachedSnapshot is populated and served on next health() call without re-collecting!
        queuedTasks.removeAt(0).run()
        assertEquals(1, collectCalls)
        val afterDrain = engine.health()
        assertEquals(1, collectCalls)
        assertEquals(91, afterDrain.getAsJsonObject("battery").get("level").asInt)
    }
}
