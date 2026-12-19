package com.anytech.simp.privileged

import com.anytech.simp.privileged.PrivilegedAutoStarter.AutoStartDecisionKind
import com.anytech.simp.privileged.PrivilegedAutoStarter.AutoStartHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PrivilegedAutoStarterTest {
    private data class ScheduledJobRecord(
        val minLatencyMs: Long,
        val transientAttempt: Int,
        val keyguardDeferAttempt: Int,
        val replaceExisting: Boolean,
    )

    private class FakeAutoStartHost(
        var userUnlocked: Boolean = true,
        var brokerConnected: Boolean = false,
        var autoStartEnabled: Boolean = true,
        var paired: Boolean = true,
        var writeSecureSettings: Boolean = true,
        var keyguardLocked: Boolean = false,
        var activeWifi: Boolean = true,
        var onStartBroker: () -> PrivilegedRuntime.StartOutcome = {
            PrivilegedRuntime.StartOutcome(
                success = true,
                writeSecureSettings = true,
                message = "Privileged broker active",
            )
        },
        var onArmUnlockReceiverHook: (() -> Unit)? = null,
    ) : AutoStartHost {
        var recoverDanglingCalls = 0
        var startBrokerCalls = 0
        var unlockReceiverArmed = false
        var scheduledJob: ScheduledJobRecord? = null
        var keyguardDeferPending = false

        override fun isUserUnlocked(): Boolean = userUnlocked
        override fun recoverDanglingAdbWifiToggle() {
            recoverDanglingCalls++
        }
        override fun isBrokerConnected(): Boolean = brokerConnected
        override fun isAutoStartEnabled(): Boolean = autoStartEnabled
        override fun isPaired(): Boolean = paired
        override fun hasWriteSecureSettings(): Boolean = writeSecureSettings
        override fun isKeyguardLocked(): Boolean = keyguardLocked
        override fun hasActiveWifi(): Boolean = activeWifi

        override fun startBrokerBlocking(): PrivilegedRuntime.StartOutcome {
            startBrokerCalls++
            return onStartBroker()
        }

        override fun armUnlockReceiver() {
            unlockReceiverArmed = true
            onArmUnlockReceiverHook?.invoke()
        }

        override fun unregisterUnlockReceiver() {
            unlockReceiverArmed = false
        }

        override fun scheduleJob(
            minLatencyMs: Long,
            transientAttempt: Int,
            keyguardDeferAttempt: Int,
            replaceExisting: Boolean,
        ) {
            if (!replaceExisting && scheduledJob != null) return
            scheduledJob = ScheduledJobRecord(
                minLatencyMs = minLatencyMs,
                transientAttempt = transientAttempt,
                keyguardDeferAttempt = keyguardDeferAttempt,
                replaceExisting = replaceExisting,
            )
        }

        override fun cancelScheduledJob() {
            scheduledJob = null
        }

        fun hasPendingBackoffJob(): Boolean {
            val job = scheduledJob ?: return false
            return job.keyguardDeferAttempt > 0 || job.transientAttempt > 1
        }

        fun runStep(
            transientAttempt: Int = 0,
            keyguardDeferAttempt: Int = 0,
            fromJobService: Boolean = false,
        ): PrivilegedAutoStarter.AutoStartDecision {
            val decision = PrivilegedAutoStarter.computeAutoStartStep(
                host = this,
                transientAttempt = transientAttempt,
                keyguardDeferAttempt = keyguardDeferAttempt,
                fromJobService = fromJobService,
            )
            PrivilegedAutoStarter.applyDecision(
                host = this,
                decision = decision,
                onKeyguardDeferStateChanged = { keyguardDeferPending = it },
            )
            return decision
        }
    }

    @Test
    fun userUnlockedWithKeyguardLockedAndTrustedWifiStartsImmediatelyWithoutDeferring() {
        val host = FakeAutoStartHost(
            userUnlocked = true,
            keyguardLocked = true,
            activeWifi = true,
        )
        host.onStartBroker = {
            host.brokerConnected = true
            PrivilegedRuntime.StartOutcome(
                success = true,
                writeSecureSettings = true,
                message = "Privileged broker active · Reboot auto-start ready",
            )
        }

        val shouldLaunch = PrivilegedAutoStarter.evaluateTrigger(
            host = host,
            resetBackoff = true,
            isWorkerRunning = false,
            isKeyguardDeferPending = host.keyguardDeferPending,
            hasPendingDeferredJob = host.hasPendingBackoffJob(),
            onKeyguardDeferStateChanged = { host.keyguardDeferPending = it },
        )
        assertTrue(
            "Must NOT block before trying Wireless-ADB start when userUnlocked && activeWifi even if keyguard is locked",
            shouldLaunch,
        )
        assertNotNull("Crash-safe backstop job should be scheduled before in-process attempt", host.scheduledJob)

        val decision = host.runStep(transientAttempt = 0, keyguardDeferAttempt = 0)
        assertEquals(AutoStartDecisionKind.SUCCEEDED, decision.kind)
        assertEquals(1, host.startBrokerCalls)
        assertFalse("Unlock receiver must not remain armed after immediate locked success", host.unlockReceiverArmed)
        assertFalse(host.keyguardDeferPending)
        assertNull("Scheduled backstop job must be cancelled once broker starts", host.scheduledJob)
    }

    @Test
    fun untrustedNetworkWhileKeyguardLockedUsesCappedExponentialBackoffStopsAtMaxAndResetsOnUnlock() {
        // Verify pure delay schedule first: 1m -> 5m -> 15m -> 60m (capped).
        assertEquals(60_000L, PrivilegedAutoStarter.keyguardDeferDelayMs(0))
        assertEquals(300_000L, PrivilegedAutoStarter.keyguardDeferDelayMs(1))
        assertEquals(900_000L, PrivilegedAutoStarter.keyguardDeferDelayMs(2))
        assertEquals(3_600_000L, PrivilegedAutoStarter.keyguardDeferDelayMs(3))
        assertEquals(3_600_000L, PrivilegedAutoStarter.keyguardDeferDelayMs(4))
        assertEquals(3_600_000L, PrivilegedAutoStarter.keyguardDeferDelayMs(99))

        val host = FakeAutoStartHost(
            userUnlocked = true,
            keyguardLocked = true,
            activeWifi = true,
            onStartBroker = {
                PrivilegedRuntime.StartOutcome(
                    success = false,
                    message = "Current Wi-Fi network is not authorized for Wireless debugging",
                    untrustedNetwork = true,
                )
            },
        )

        val expectedDelays = listOf(60_000L, 300_000L, 900_000L, 3_600_000L, 3_600_000L)
        assertEquals(expectedDelays.size, PrivilegedAutoStarter.MAX_KEYGUARD_DEFER_ATTEMPTS)

        var currentDeferAttempt = 0
        for ((index, expectedDelay) in expectedDelays.withIndex()) {
            val decision = host.runStep(
                transientAttempt = 0,
                keyguardDeferAttempt = currentDeferAttempt,
                fromJobService = index > 0,
            )
            assertEquals(AutoStartDecisionKind.KEYGUARD_DEFERRED, decision.kind)
            assertEquals(expectedDelay, decision.scheduleDelayMs)
            assertEquals(index + 1, decision.nextKeyguardDeferAttempt)
            assertTrue("ACTION_USER_PRESENT receiver must be armed", host.unlockReceiverArmed)
            assertTrue(host.keyguardDeferPending)
            assertNotNull(host.scheduledJob)
            assertEquals(expectedDelay, host.scheduledJob!!.minLatencyMs)
            assertEquals(index + 1, host.scheduledJob!!.keyguardDeferAttempt)
            currentDeferAttempt = host.scheduledJob!!.keyguardDeferAttempt
        }

        // Incidental non-reset trigger while still locked must NOT reset backoff or spin extra attempts.
        val incidentalTrigger = PrivilegedAutoStarter.evaluateTrigger(
            host = host,
            resetBackoff = false,
            isWorkerRunning = false,
            isKeyguardDeferPending = host.keyguardDeferPending,
            hasPendingDeferredJob = host.hasPendingBackoffJob(),
            onKeyguardDeferStateChanged = { host.keyguardDeferPending = it },
        )
        assertFalse("Incidental trigger while keyguard-deferred must not bypass backoff", incidentalTrigger)

        // Once attempt >= MAX_KEYGUARD_DEFER_ATTEMPTS, JobScheduler MUST stop rescheduling (no infinite loop!),
        // while keeping the in-process ACTION_USER_PRESENT receiver armed.
        assertEquals(PrivilegedAutoStarter.MAX_KEYGUARD_DEFER_ATTEMPTS, currentDeferAttempt)
        val cappedDecision = host.runStep(
            transientAttempt = 0,
            keyguardDeferAttempt = currentDeferAttempt,
            fromJobService = true,
        )
        assertEquals(AutoStartDecisionKind.KEYGUARD_DEFERRED, cappedDecision.kind)
        assertNull(
            "Must stop scheduling JobScheduler once attempt >= MAX_KEYGUARD_DEFER_ATTEMPTS",
            cappedDecision.scheduleDelayMs,
        )
        assertTrue(cappedDecision.cancelScheduledJob)
        assertNull("Pending JobScheduler job must be cleared at cap", host.scheduledJob)
        assertTrue(
            "In-process ACTION_USER_PRESENT receiver stays armed for user unlock",
            host.unlockReceiverArmed,
        )

        // When user finally unlocks (ACTION_USER_PRESENT -> resetBackoff = true), retry count resets and starts!
        host.keyguardLocked = false
        host.onStartBroker = {
            host.brokerConnected = true
            PrivilegedRuntime.StartOutcome(
                success = true,
                writeSecureSettings = true,
                message = "Privileged broker active",
            )
        }
        val unlockLaunch = PrivilegedAutoStarter.evaluateTrigger(
            host = host,
            resetBackoff = true,
            isWorkerRunning = false,
            isKeyguardDeferPending = host.keyguardDeferPending,
            hasPendingDeferredJob = host.hasPendingBackoffJob(),
            onKeyguardDeferStateChanged = { host.keyguardDeferPending = it },
        )
        assertTrue("Unlock trigger must launch immediately with reset counters", unlockLaunch)
        assertFalse(host.keyguardDeferPending)
        assertFalse(host.unlockReceiverArmed)

        val unlockedDecision = host.runStep(transientAttempt = 0, keyguardDeferAttempt = 0)
        assertEquals(AutoStartDecisionKind.SUCCEEDED, unlockedDecision.kind)
        assertNull(host.scheduledJob)
    }

    @Test
    fun untrustedNetworkWhileKeyguardUnlockedPerformsTerminalStopWithoutRetrying() {
        val host = FakeAutoStartHost(
            userUnlocked = true,
            keyguardLocked = false,
            activeWifi = true,
            onStartBroker = {
                PrivilegedRuntime.StartOutcome(
                    success = false,
                    message = "Current Wi-Fi network is not authorized for Wireless debugging",
                    untrustedNetwork = true,
                )
            },
        )
        // Simulate pre-scheduled backstop job from trigger().
        host.scheduleJob(
            minLatencyMs = PrivilegedAutoStarter.TRANSIENT_RETRY_BASE_MS,
            transientAttempt = 1,
            keyguardDeferAttempt = 0,
            replaceExisting = true,
        )
        assertNotNull(host.scheduledJob)

        val decision = host.runStep(transientAttempt = 0, keyguardDeferAttempt = 0)
        assertEquals(AutoStartDecisionKind.STOP_UNTRUSTED_NETWORK, decision.kind)
        assertNull("Unlocked untrusted network must NOT reschedule JobScheduler", decision.scheduleDelayMs)
        assertTrue(decision.cancelScheduledJob)
        assertNull("Backstop job must be cancelled on terminal untrusted stop", host.scheduledJob)
        assertFalse("Unlock receiver must not be armed when already unlocked", host.unlockReceiverArmed)
        assertEquals(1, host.startBrokerCalls)
    }

    @Test
    fun transientFailuresUseBoundedRetriesUpToMaxRetriesAndStopCleanly() {
        val host = FakeAutoStartHost(
            userUnlocked = true,
            keyguardLocked = false,
            activeWifi = true,
            onStartBroker = {
                PrivilegedRuntime.StartOutcome(
                    success = false,
                    message = "Wireless debugging service not found",
                    untrustedNetwork = false,
                )
            },
        )

        val expectedRetryDelays = listOf(30_000L, 60_000L, 120_000L)
        assertEquals(expectedRetryDelays.size, PrivilegedAutoStarter.MAX_RETRIES)

        var attempt = 0
        for ((idx, expectedDelay) in expectedRetryDelays.withIndex()) {
            // Also verify thrown exceptions on middle attempt are treated identically as transient failures.
            if (idx == 1) {
                host.onStartBroker = { throw IOException("Simulated TLS handshake reset") }
            } else {
                host.onStartBroker = {
                    PrivilegedRuntime.StartOutcome(
                        success = false,
                        message = "Wireless debugging service not found",
                        untrustedNetwork = false,
                    )
                }
            }
            val decision = host.runStep(
                transientAttempt = attempt,
                keyguardDeferAttempt = 0,
                fromJobService = idx > 0,
            )
            assertEquals(AutoStartDecisionKind.TRANSIENT_FAILURE, decision.kind)
            assertEquals(expectedDelay, decision.scheduleDelayMs)
            assertEquals(idx + 1, decision.nextTransientAttempt)
            assertNotNull(host.scheduledJob)
            assertEquals(expectedDelay, host.scheduledJob!!.minLatencyMs)
            attempt = host.scheduledJob!!.transientAttempt
        }

        // At attempt == MAX_RETRIES, transient retry cap is reached -> stops cleanly with no scheduled job!
        assertEquals(PrivilegedAutoStarter.MAX_RETRIES, attempt)
        val terminalDecision = host.runStep(
            transientAttempt = attempt,
            keyguardDeferAttempt = 0,
            fromJobService = true,
        )
        assertEquals(AutoStartDecisionKind.TRANSIENT_FAILURE, terminalDecision.kind)
        assertNull("Must stop retrying once transientAttempt >= MAX_RETRIES", terminalDecision.scheduleDelayMs)
        assertTrue(terminalDecision.cancelScheduledJob)
        assertNull("Scheduled job must be cleared at MAX_RETRIES cap", host.scheduledJob)
    }

    @Test
    fun midAttemptAndPostRegisterUnlockRacesDoNotMisclassifyNetworkOrMissUnlock() {
        // 1. Keyguard was locked when `adb_wifi_enabled = 1` was rejected, then user finished unlocking
        //    before startBrokerBlocking() returned: must schedule immediate 0ms unlocked retry instead of
        //    permanently stopping, and if the subsequent unlocked attempt is genuinely untrusted, stop cleanly.
        val host = FakeAutoStartHost(
            userUnlocked = true,
            keyguardLocked = true,
            activeWifi = true,
        )
        host.onStartBroker = {
            host.keyguardLocked = false // User unlocked mid-attempt!
            PrivilegedRuntime.StartOutcome(
                success = false,
                message = "Rejected while keyguard was locked",
                untrustedNetwork = true,
            )
        }

        val raceDecision = host.runStep(transientAttempt = 0, keyguardDeferAttempt = 0)
        assertEquals(AutoStartDecisionKind.TRANSIENT_FAILURE, raceDecision.kind)
        assertEquals(0L, raceDecision.scheduleDelayMs)
        assertNotNull(host.scheduledJob)
        assertEquals(0L, host.scheduledJob!!.minLatencyMs)

        // Next pass runs while unlocked from start -> genuinely untrusted -> terminal STOP_UNTRUSTED_NETWORK!
        host.onStartBroker = {
            PrivilegedRuntime.StartOutcome(
                success = false,
                message = "Still untrusted while unlocked",
                untrustedNetwork = true,
            )
        }
        val secondDecision = host.runStep(
            transientAttempt = host.scheduledJob!!.transientAttempt,
            keyguardDeferAttempt = 0,
            fromJobService = true,
        )
        assertEquals(AutoStartDecisionKind.STOP_UNTRUSTED_NETWORK, secondDecision.kind)
        assertNull(host.scheduledJob)

        // 2. TOCTOU race: keyguard unlocks right before armUnlockReceiver() completes registration ->
        //    immediately unregisters receiver and schedules 0ms retry with reset counters.
        val toctouHost = FakeAutoStartHost(
            userUnlocked = true,
            keyguardLocked = true,
            activeWifi = true,
            onStartBroker = {
                PrivilegedRuntime.StartOutcome(
                    success = false,
                    message = "Locked rejection",
                    untrustedNetwork = true,
                )
            },
            onArmUnlockReceiverHook = {
                // Simulate user unlocking right before ACTION_USER_PRESENT receiver finished registering.
            },
        )
        toctouHost.onArmUnlockReceiverHook = {
            toctouHost.keyguardLocked = false
        }
        toctouHost.runStep(transientAttempt = 0, keyguardDeferAttempt = 2)
        assertFalse(toctouHost.unlockReceiverArmed)
        assertFalse(toctouHost.keyguardDeferPending)
        assertNotNull(toctouHost.scheduledJob)
        assertEquals(0L, toctouHost.scheduledJob!!.minLatencyMs)
        assertEquals(0, toctouHost.scheduledJob!!.keyguardDeferAttempt)
    }

    @Test
    fun hasActiveWifiUsesNonDeprecatedActiveNetworkFirstAndFallsBackWhenCellularIsDefault() {
        var fallbackInvocations = 0

        // 1. Active network has TRANSPORT_WIFI (including standard VPN over Wi-Fi) -> fallback never touched.
        val wifiActive = PrivilegedAutoStarter.hasActiveWifi(
            activeNetworkProvider = { "wifi-or-vpn-over-wifi" },
            boundNetworkProvider = { null },
            fallbackNetworksProvider = {
                fallbackInvocations++
                arrayOf("wifi-or-vpn-over-wifi")
            },
            isWifiTransport = { it == "wifi-or-vpn-over-wifi" },
        )
        assertTrue(wifiActive)
        assertEquals("Fallback allNetworks must not be called when activeNetwork is Wi-Fi", 0, fallbackInvocations)

        // 2. Cellular is active default, while parallel LAN-only / captive-portal Wi-Fi is connected -> fallback detects it.
        val parallelWifi = PrivilegedAutoStarter.hasActiveWifi(
            activeNetworkProvider = { "cellular-default" },
            boundNetworkProvider = { null },
            fallbackNetworksProvider = {
                fallbackInvocations++
                arrayOf("cellular-default", "lan-wifi")
            },
            isWifiTransport = { it == "lan-wifi" },
        )
        assertTrue(parallelWifi)
        assertEquals(1, fallbackInvocations)

        // 3. Cellular only -> false.
        val cellularOnly = PrivilegedAutoStarter.hasActiveWifi(
            activeNetworkProvider = { "cellular-default" },
            boundNetworkProvider = { null },
            fallbackNetworksProvider = { arrayOf("cellular-default") },
            isWifiTransport = { it == "lan-wifi" },
        )
        assertFalse(cellularOnly)
    }

    @Test
    fun directBootLockedOrMissingWifiSkipsBrokerAttemptAppropriately() {
        // 1. Direct Boot (isUserUnlocked == false): touches nothing.
        val directBootHost = FakeAutoStartHost(userUnlocked = false, keyguardLocked = true, activeWifi = true)
        assertFalse(
            PrivilegedAutoStarter.evaluateTrigger(
                host = directBootHost,
                resetBackoff = true,
                isWorkerRunning = false,
                isKeyguardDeferPending = false,
                hasPendingDeferredJob = false,
            ),
        )
        val dbDecision = directBootHost.runStep()
        assertEquals(AutoStartDecisionKind.STOP_NOT_ELIGIBLE, dbDecision.kind)
        assertEquals(0, directBootHost.startBrokerCalls)
        assertNull(directBootHost.scheduledJob)

        // 2. Unlocked storage, Wi-Fi currently disconnected: schedules JobScheduler Wi-Fi wait without starting broker.
        val noWifiHost = FakeAutoStartHost(userUnlocked = true, keyguardLocked = true, activeWifi = false)
        assertFalse(
            PrivilegedAutoStarter.evaluateTrigger(
                host = noWifiHost,
                resetBackoff = false,
                isWorkerRunning = false,
                isKeyguardDeferPending = false,
                hasPendingDeferredJob = false,
            ),
        )
        assertNotNull(noWifiHost.scheduledJob)
        assertEquals(0L, noWifiHost.scheduledJob!!.minLatencyMs)
        assertEquals(0, noWifiHost.startBrokerCalls)
    }
}
