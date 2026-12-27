package com.anytech.simp.providers.sms

import com.anytech.simp.privileged.PrivilegedBroker
import com.anytech.simp.privileged.PrivilegedRuntime
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.FileDescriptor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SmsRateLimitManagerTest {

    private class FakeEnv(
        @Volatile var maxCount: Int? = null,
        @Volatile var intervalMs: Int? = null,
        @Volatile var bootId: Long = 10L,
        @Volatile var writeSecureSettings: Boolean = true,
        @Volatile var privilegedReady: Boolean = true,
        var applyHook: (() -> Unit)? = null,
    ) : SmsRateLimitManager.Environment {
        val applyCalls = AtomicInteger(0)
        val rebootOnlyCalls = AtomicInteger(0)
        @Volatile var lastRebootScheduled = false

        override fun readMaxCount(): Int? = maxCount
        override fun readIntervalMs(): Int? = intervalMs
        override fun currentBootId(): Long = bootId
        override fun hasWriteSecureSettings(): Boolean = writeSecureSettings
        override fun isPrivilegedReady(): Boolean = privilegedReady

        override fun applySettings(
            enabled: Boolean,
            maxCount: Int,
            intervalMs: Int,
            scheduleReboot: Boolean,
        ): PrivilegedRuntime.SmsRateLimitApplyOutcome {
            applyHook?.invoke()
            if (scheduleReboot && !privilegedReady) {
                throw IllegalStateException("Rebooting requires an active uid 2000 privileged broker")
            }
            if (!writeSecureSettings && !privilegedReady) {
                throw IllegalStateException("Requires WRITE_SECURE_SETTINGS or an active privileged broker")
            }
            applyCalls.incrementAndGet()
            lastRebootScheduled = scheduleReboot
            if (enabled) {
                this.maxCount = maxCount
                this.intervalMs = intervalMs
            } else {
                this.maxCount = null
                this.intervalMs = null
            }
            return PrivilegedRuntime.SmsRateLimitApplyOutcome(
                maxCount = this.maxCount,
                intervalMs = this.intervalMs,
                rebootScheduled = scheduleReboot,
            )
        }

        override fun scheduleRebootOnly(): Boolean {
            if (!privilegedReady) {
                throw IllegalStateException("Rebooting requires an active uid 2000 privileged broker")
            }
            rebootOnlyCalls.incrementAndGet()
            lastRebootScheduled = true
            return true
        }
    }

    private class InMemoryStore : SmsRateLimitManager.StateStore {
        override var remoteUnsealAllowed: Boolean = false
        override var remoteRebootAllowed: Boolean = false
        private var baseline: SmsRateLimitManager.BootBaseline? = null

        override fun readBootBaseline(): SmsRateLimitManager.BootBaseline? = baseline
        override fun writeBootBaseline(baseline: SmsRateLimitManager.BootBaseline) {
            this.baseline = baseline
        }
    }

    @Test
    fun bootBaselineTracksRebootRequiredAccuratelyAcrossUnsealUndoAndDeviceReboot() {
        val env = FakeEnv(maxCount = null, intervalMs = null, bootId = 7L)
        val store = InMemoryStore()
        val mgr = SmsRateLimitManager(env, store)

        val s0 = mgr.status()
        assertFalse(s0.unsealed)
        assertNull(s0.maxCount)
        assertNull(s0.intervalMs)
        assertFalse(s0.rebootRequired)
        assertEquals("Android default (30 SMS / 30 min)", SmsRateLimitManager.formatStatusTitle(s0))
        assertEquals("30 SMS / 30 min", SmsProvider.formatEntryState(s0))

        val r1 = mgr.applyOnDevice(enabled = true)
        assertTrue(r1.get("unsealed").asBoolean)
        assertEquals(999_999, r1.get("maxCount").asInt)
        assertEquals(1, r1.get("intervalMs").asInt)
        assertTrue(r1.get("rebootRequired").asBoolean)
        assertFalse(r1.get("rebootScheduled").asBoolean)
        assertEquals("Unsealed \u00B7 Reboot required", SmsRateLimitManager.formatStatusTitle(mgr.status()))
        assertEquals("Unsealed \u00B7 Reboot needed", SmsProvider.formatEntryState(mgr.status()))

        val rUndo = mgr.applyOnDevice(enabled = false)
        assertFalse(rUndo.get("unsealed").asBoolean)
        assertTrue(rUndo.get("maxCount").isJsonNull)
        assertTrue(rUndo.get("intervalMs").isJsonNull)
        assertFalse(rUndo.get("rebootRequired").asBoolean)

        mgr.applyOnDevice(enabled = true)
        assertTrue(mgr.status().rebootRequired)
        env.bootId = 8L

        val afterBoot = mgr.status()
        assertTrue(afterBoot.unsealed)
        assertEquals(999_999, afterBoot.maxCount)
        assertEquals(1, afterBoot.intervalMs)
        assertFalse("After rebooting with persisted settings, rebootRequired must clear", afterBoot.rebootRequired)
        assertEquals("Unsealed \u00B7 Active", SmsRateLimitManager.formatStatusTitle(afterBoot))
        assertEquals("Unsealed", SmsProvider.formatEntryState(afterBoot))

        val rRestoreAfterBoot = mgr.applyOnDevice(enabled = false)
        assertFalse(rRestoreAfterBoot.get("unsealed").asBoolean)
        assertTrue(rRestoreAfterBoot.get("rebootRequired").asBoolean)
        assertEquals("Defaults restored \u00B7 Reboot required", SmsRateLimitManager.formatStatusTitle(mgr.status()))
        assertEquals("30 SMS / 30 min \u00B7 Reboot needed", SmsProvider.formatEntryState(mgr.status()))
    }

    @Test
    fun statusAndHealthReadsNeverBlockWhileApplySettingsIsInFlight() {
        val enteredApply = CountDownLatch(1)
        val releaseApply = CountDownLatch(1)
        val env = FakeEnv(maxCount = null, intervalMs = null, bootId = 1L)
        env.applyHook = {
            enteredApply.countDown()
            assertTrue(releaseApply.await(3, TimeUnit.SECONDS))
        }
        val store = InMemoryStore().apply { remoteUnsealAllowed = true }
        val mgr = SmsRateLimitManager(env, store)
        mgr.recordBootBaselineIfNeeded()

        val workerDone = CountDownLatch(1)
        val worker = Thread({
            mgr.executeRemote(JsonObject())
            workerDone.countDown()
        }, "test-blocking-apply")
        worker.start()

        assertTrue("Worker must enter applySettings", enteredApply.await(1, TimeUnit.SECONDS))

        // While applySettings is blocked, status(), populateHealth(), and consent reads must complete immediately!
        val t0 = System.nanoTime()
        val liveStatus = mgr.status()
        val health = JsonObject()
        mgr.populateHealth(health)
        val allowed = mgr.isRemoteUnsealAllowed()
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)

        assertTrue("status() and populateHealth() blocked for ${elapsedMs}ms during applySettings", elapsedMs < 150L)
        assertFalse(liveStatus.unsealed)
        assertTrue(allowed)
        assertTrue(health.has("rateLimitUnsealed"))

        releaseApply.countDown()
        assertTrue(workerDone.await(2, TimeUnit.SECONDS))
        assertTrue(mgr.status().unsealed)
    }

    @Test
    fun scheduleRebootOnDeviceNeverMutatesPartialOrExternalZeroSettingsGlobal() {
        // 1. Partial override: maxCount=null, intervalMs=5000 must NOT synthesize maxCount=999999!
        val envPartial = FakeEnv(maxCount = null, intervalMs = 5000, bootId = 3L)
        val mgrPartial = SmsRateLimitManager(envPartial, InMemoryStore())
        val resPartial = mgrPartial.scheduleRebootOnDevice()
        assertEquals(0, envPartial.applyCalls.get())
        assertEquals(1, envPartial.rebootOnlyCalls.get())
        assertNull(envPartial.maxCount)
        assertEquals(5000, envPartial.intervalMs)
        assertFalse(resPartial.get("unsealed").asBoolean)
        assertTrue(resPartial.get("maxCount").isJsonNull)
        assertEquals(5000, resPartial.get("intervalMs").asInt)
        assertTrue(resPartial.get("rebootScheduled").asBoolean)

        // 2. External maxCount=0 must NOT throw IllegalArgumentException on reboot!
        val envZero = FakeEnv(maxCount = 0, intervalMs = 1000, bootId = 4L)
        val mgrZero = SmsRateLimitManager(envZero, InMemoryStore())
        val resZero = mgrZero.scheduleRebootOnDevice()
        assertEquals(0, envZero.applyCalls.get())
        assertEquals(1, envZero.rebootOnlyCalls.get())
        assertEquals(0, envZero.maxCount)
        assertTrue(resZero.get("rebootScheduled").asBoolean)
    }

    @Test
    fun customNonUnsealedThresholdsRenderCustomLimitLabelsInActivityAndMainRow() {
        val env = FakeEnv(maxCount = null, intervalMs = null, bootId = 20L)
        val store = InMemoryStore().apply { remoteUnsealAllowed = true }
        val mgr = SmsRateLimitManager(env, store)
        mgr.recordBootBaselineIfNeeded()

        // Custom maxCount <= 30 (e.g. 20 / 1000 ms): unsealed == false, hasCustom == true, rebootRequired == true
        mgr.executeRemote(JsonParser.parseString("""{"maxCount":20,"intervalMs":1000}""").asJsonObject)
        val sPendingReboot = mgr.status()
        assertFalse(sPendingReboot.unsealed)
        assertTrue(sPendingReboot.rebootRequired)
        assertEquals("Custom limit \u00B7 Reboot required", SmsRateLimitManager.formatStatusTitle(sPendingReboot))
        assertEquals("Custom limit \u00B7 Reboot needed", SmsProvider.formatEntryState(sPendingReboot))

        // After rebooting with 20 / 1000 ms persisted: rebootRequired == false, still Custom limit (NOT Android default!)
        env.bootId = 21L
        val sActiveCustom = mgr.status()
        assertFalse(sActiveCustom.unsealed)
        assertFalse(sActiveCustom.rebootRequired)
        assertEquals("Custom limit \u00B7 Active", SmsRateLimitManager.formatStatusTitle(sActiveCustom))
        assertEquals("Custom limit", SmsProvider.formatEntryState(sActiveCustom))

        // Interval-only custom override (maxCount = null, intervalMs = 5000): also Custom limit
        env.maxCount = null
        env.intervalMs = 5000
        val sIntervalOnly = mgr.status()
        assertEquals("Custom limit \u00B7 Reboot required", SmsRateLimitManager.formatStatusTitle(sIntervalOnly))
        assertEquals("Custom limit \u00B7 Reboot needed", SmsProvider.formatEntryState(sIntervalOnly))
    }

    @Test
    fun remoteUnsealFailsClosedWithoutConsentAndValidatesParametersStrictly() {
        val env = FakeEnv(maxCount = null, intervalMs = null, bootId = 1L)
        val store = InMemoryStore()
        val mgr = SmsRateLimitManager(env, store)

        try {
            mgr.executeRemote(JsonObject())
            fail("Expected remote sms.unseal without local consent to fail closed")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("disabled on this phone"))
        }
        assertEquals(0, env.applyCalls.get())

        mgr.setRemoteUnsealAllowed(true)
        val listenerNotifications = AtomicInteger(0)
        val listener = Runnable { listenerNotifications.incrementAndGet() }
        mgr.addListener(listener)

        val okRes = mgr.executeRemote(JsonParser.parseString("""{"maxCount":50000,"intervalMs":10}""").asJsonObject)
        assertTrue(okRes.get("unsealed").asBoolean)
        assertEquals(50_000, okRes.get("maxCount").asInt)
        assertEquals(10, okRes.get("intervalMs").asInt)
        assertEquals(1, listenerNotifications.get())

        try {
            mgr.executeRemote(JsonParser.parseString("""{"reboot":true}""").asJsonObject)
            fail("Expected reboot=true without local reboot consent to fail closed")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("Remote reboot"))
        }

        mgr.setRemoteRebootAllowed(true)
        env.privilegedReady = false
        try {
            mgr.executeRemote(JsonParser.parseString("""{"enabled":true,"reboot":true}""").asJsonObject)
            fail("Expected reboot=true without uid 2000 broker to fail without mutating")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("uid 2000"))
        }

        env.privilegedReady = true
        val rebootRes = mgr.executeRemote(JsonParser.parseString("""{"enabled":true,"reboot":true}""").asJsonObject)
        assertTrue(rebootRes.get("rebootScheduled").asBoolean)
        assertTrue(rebootRes.get("rebootRequired").asBoolean)

        mgr.setRemoteUnsealAllowed(false)
        assertFalse(mgr.isRemoteRebootAllowed())
        mgr.removeListener(listener)

        mgr.setRemoteUnsealAllowed(true)
        val badPayloads = listOf(
            """{"unknown":1}""",
            """{"enabled":null}""",
            """{"enabled":"true"}""",
            """{"maxCount":0}""",
            """{"maxCount":1.5}""",
            """{"intervalMs":0}""",
            """{"intervalMs":86400001}""",
            """{"reboot":1}""",
            """{"enabled":false,"maxCount":100}""",
            """{"enabled":false,"intervalMs":100}""",
        )
        for (raw in badPayloads) {
            try {
                mgr.executeRemote(JsonParser.parseString(raw).asJsonObject)
                fail("Expected $raw to fail strict parameter validation")
            } catch (_: IllegalArgumentException) {
            }
        }

        val health = JsonObject()
        mgr.populateHealth(health)
        assertTrue(health.get("rateLimitUnsealed").asBoolean)
        assertEquals(999_999, health.get("outgoingCheckMaxCount").asInt)
        assertEquals(1, health.get("outgoingCheckIntervalMs").asInt)
        assertTrue(health.get("remoteUnsealAllowed").asBoolean)
        assertFalse(health.get("remoteRebootAllowed").asBoolean)
        assertTrue(health.get("privilegedReady").asBoolean)
        assertTrue(health.get("writeSecureSettings").asBoolean)
    }

    @Test
    fun privilegedBrokerEnforcesOwnerUidAndBoundsOnConfigureAndScheduleReboot() {
        var callerUid = 10999
        val broker = PrivilegedBroker.createForTest(
            10123,
            "com.anytech.simp.dev",
            object : PrivilegedBroker.TruncateSyscalls<FileDescriptor> {
                override fun callingUid(): Int = callerUid
                override fun readSymlinkTargetOrNull(path: String?): String? = null
                override fun openWriteNoFollow(path: String?): FileDescriptor = FileDescriptor()
                override fun isRegularFile(handle: FileDescriptor?): Boolean = true
                override fun resolveOpenHandlePath(handle: FileDescriptor?): String = "/tmp/f"
                override fun ftruncate(handle: FileDescriptor?, size: Long) {}
                override fun close(handle: FileDescriptor?) {}
            },
            emptyList(),
        )

        try {
            broker.configureSmsRateLimit(true, 999_999, 1, false)
            fail("Expected foreign UID to throw SecurityException")
        } catch (_: SecurityException) {
        }
        try {
            broker.scheduleReboot()
            fail("Expected foreign UID on scheduleReboot to throw SecurityException")
        } catch (_: SecurityException) {
        }

        callerUid = 10123
        try {
            broker.configureSmsRateLimit(true, 0, 1, false)
            fail("Expected maxCount=0 to throw IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
        try {
            broker.configureSmsRateLimit(true, 100, 86_400_001, false)
            fail("Expected intervalMs > 86400000 to throw IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }
}
