package com.anytech.simp.providers.sms

import com.anytech.simp.privileged.PrivilegedBroker
import com.anytech.simp.privileged.PrivilegedRuntime
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.FileDescriptor

class SmsRateLimitManagerTest {

    private class FakeEnv(
        var maxCount: Int? = null,
        var intervalMs: Int? = null,
        var bootId: Long = 10L,
        var writeSecureSettings: Boolean = true,
        var privilegedReady: Boolean = true,
    ) : SmsRateLimitManager.Environment {
        var applyCalls = 0
        var lastRebootScheduled = false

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
            if (scheduleReboot && !privilegedReady) {
                throw IllegalStateException("Rebooting requires an active uid 2000 privileged broker")
            }
            if (!writeSecureSettings && !privilegedReady) {
                throw IllegalStateException("Requires WRITE_SECURE_SETTINGS or an active privileged broker")
            }
            applyCalls++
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

        // 1. Stock boot: not unsealed, no reboot required.
        val s0 = mgr.status()
        assertFalse(s0.unsealed)
        assertNull(s0.maxCount)
        assertNull(s0.intervalMs)
        assertFalse(s0.rebootRequired)

        // 2. On-device unseal: Settings.Global updated to 999999 / 1, rebootRequired = true on boot 7.
        val r1 = mgr.applyOnDevice(enabled = true)
        assertTrue(r1.get("unsealed").asBoolean)
        assertEquals(999_999, r1.get("maxCount").asInt)
        assertEquals(1, r1.get("intervalMs").asInt)
        assertTrue(r1.get("rebootRequired").asBoolean)
        assertFalse(r1.get("rebootScheduled").asBoolean)

        // 3. Undo back to stock defaults BEFORE rebooting: matches boot 7 baseline -> rebootRequired = false!
        val rUndo = mgr.applyOnDevice(enabled = false)
        assertFalse(rUndo.get("unsealed").asBoolean)
        assertTrue(rUndo.get("maxCount").isJsonNull)
        assertTrue(rUndo.get("intervalMs").isJsonNull)
        assertFalse(rUndo.get("rebootRequired").asBoolean)

        // 4. Re-apply unseal, then simulate device reboot (bootId 7 -> 8).
        mgr.applyOnDevice(enabled = true)
        assertTrue(mgr.status().rebootRequired)
        env.bootId = 8L

        val afterBoot = mgr.status()
        assertTrue(afterBoot.unsealed)
        assertEquals(999_999, afterBoot.maxCount)
        assertEquals(1, afterBoot.intervalMs)
        assertFalse("After rebooting with persisted settings, rebootRequired must clear", afterBoot.rebootRequired)

        // 5. Restoring stock defaults on boot 8 (which booted with 999999) requires a reboot to re-cap telephony.
        val rRestoreAfterBoot = mgr.applyOnDevice(enabled = false)
        assertFalse(rRestoreAfterBoot.get("unsealed").asBoolean)
        assertTrue(rRestoreAfterBoot.get("rebootRequired").asBoolean)
    }

    @Test
    fun remoteUnsealFailsClosedWithoutConsentAndValidatesParametersStrictly() {
        val env = FakeEnv(maxCount = null, intervalMs = null, bootId = 1L)
        val store = InMemoryStore()
        val mgr = SmsRateLimitManager(env, store)

        // 1. Fails closed by default (remoteUnsealAllowed == false).
        try {
            mgr.executeRemote(JsonObject())
            fail("Expected remote sms.unseal without local consent to fail closed")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("disabled on this phone"))
        }
        assertEquals(0, env.applyCalls)

        // 2. Enable remote unseal (without remote reboot): unseal succeeds, reboot=true still fails closed!
        mgr.setRemoteUnsealAllowed(true)
        val okRes = mgr.executeRemote(JsonParser.parseString("""{"maxCount":50000,"intervalMs":10}""").asJsonObject)
        assertTrue(okRes.get("unsealed").asBoolean)
        assertEquals(50_000, okRes.get("maxCount").asInt)
        assertEquals(10, okRes.get("intervalMs").asInt)

        try {
            mgr.executeRemote(JsonParser.parseString("""{"reboot":true}""").asJsonObject)
            fail("Expected reboot=true without local reboot consent to fail closed")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("Remote reboot"))
        }

        // 3. Enable remote reboot -> reboot=true succeeds when uid 2000 broker is ready, fails cleanly if broker offline.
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

        // Turning off remoteUnsealAllowed also clears remoteRebootAllowed.
        mgr.setRemoteUnsealAllowed(false)
        assertFalse(mgr.isRemoteRebootAllowed())

        // 4. Strict parameter validation rejects unknown keys, explicit nulls, floats, out-of-range ints, and enabled=false + limits.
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

        // Health telemetry includes all spec fields.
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
    fun privilegedBrokerConfigureSmsRateLimitEnforcesOwnerUidAndBounds() {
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

        // Foreign UID MUST be rejected with SecurityException.
        try {
            broker.configureSmsRateLimit(true, 999_999, 1, false)
            fail("Expected foreign UID to throw SecurityException")
        } catch (_: SecurityException) {
        }

        // Owner UID passes checkCaller() and enforces maxCount / intervalMs bounds before touching shell context.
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
