package com.anytech.simp.privileged

import android.app.KeyguardManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.PersistableBundle
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * OS-anchored (`JobScheduler` + `TRANSPORT_WIFI`), keyguard-aware Wireless-ADB
 * reboot/upgrade auto-starter for SIMP's `uid 2000` [PrivilegedBroker].
 *
 * - Attempts Wireless-ADB startup immediately whenever credential-encrypted storage is unlocked
 *   ([SettingsNavigator.isUserUnlocked]) and Wi-Fi is active — even while [KeyguardManager.isKeyguardLocked]
 *   is `true`, because Android's `AdbDebuggingManager` allows `adb_wifi_enabled = 1` while locked on
 *   already-trusted Wi-Fi networks (and on Swipe lockscreens when the screen is off after
 *   `ACTION_MY_PACKAGE_REPLACED` or LMK).
 * - Only when `startBrokerOverWirelessAdbBlocking()` fails with `untrustedNetwork == true` while
 *   `isKeyguardLocked == true` does it enter **keyguard-deferred** mode: arming an in-process
 *   `ACTION_USER_PRESENT` receiver for instant unlock reaction and scheduling
 *   [PrivilegedAutoStartJobService] with capped exponential backoff (`1m -> 5m -> 15m -> 60m`,
 *   stopping `JobScheduler` rescheduling after [MAX_KEYGUARD_DEFER_ATTEMPTS] so it never polls
 *   endlessly).
 * - When `untrustedNetwork == true` while `isKeyguardLocked == false`, performs a terminal stop
 *   without infinite retries.
 */
object PrivilegedAutoStarter {
    private const val TAG = "SIMP-PrivAutoStart"
    internal const val JOB_ID_PRIVILEGED_AUTOSTART = 0x53494D50 // "SIMP"
    internal const val EXTRA_RETRY_COUNT = "retry_count"
    internal const val EXTRA_KEYGUARD_DEFER_COUNT = "keyguard_defer_count"
    internal const val MAX_RETRIES = 3
    internal const val MAX_KEYGUARD_DEFER_ATTEMPTS = 5
    internal const val TRANSIENT_RETRY_BASE_MS = 30_000L
    private const val DISCOVERY_TIMEOUT_MS = 20_000L

    private val KEYGUARD_DEFER_DELAYS_MS = longArrayOf(
        60_000L, // 1m
        300_000L, // 5m
        900_000L, // 15m
        3_600_000L, // 60m
    )

    internal enum class AutoStartDecisionKind {
        STOP_NOT_ELIGIBLE,
        SUCCEEDED,
        AWAIT_WIFI,
        KEYGUARD_DEFERRED,
        STOP_UNTRUSTED_NETWORK,
        TRANSIENT_FAILURE,
    }

    internal data class AutoStartDecision(
        val kind: AutoStartDecisionKind,
        val scheduleDelayMs: Long? = null,
        val nextTransientAttempt: Int = 0,
        val nextKeyguardDeferAttempt: Int = 0,
        val armUnlockReceiver: Boolean = false,
        val unregisterUnlockReceiver: Boolean = false,
        val cancelScheduledJob: Boolean = false,
    )

    internal interface AutoStartHost {
        fun isUserUnlocked(): Boolean
        fun recoverDanglingAdbWifiToggle()
        fun isBrokerConnected(): Boolean
        fun isAutoStartEnabled(): Boolean
        fun isPaired(): Boolean
        fun hasWriteSecureSettings(): Boolean
        fun isKeyguardLocked(): Boolean
        fun hasActiveWifi(): Boolean
        fun startBrokerBlocking(): PrivilegedRuntime.StartOutcome
        fun armUnlockReceiver()
        fun unregisterUnlockReceiver()
        fun scheduleJob(
            minLatencyMs: Long,
            transientAttempt: Int,
            keyguardDeferAttempt: Int,
            replaceExisting: Boolean,
        )
        fun cancelScheduledJob()
    }

    private val runningWorkers = AtomicInteger(0)
    private val inProcessActive = AtomicBoolean(false)
    private val pendingResetTrigger = AtomicBoolean(false)
    private val keyguardDeferPending = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "simp-priv-autostart").apply { isDaemon = true }
    }

    private val receiverLock = Any()
    private var unlockReceiverRegistered = false
    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val ctx = context?.applicationContext ?: return
            if (intent?.action == Intent.ACTION_USER_PRESENT || !isKeyguardLocked(ctx)) {
                keyguardDeferPending.set(false)
                unregisterUnlockReceiver(ctx)
                trigger(ctx, resetBackoff = true)
            }
        }
    }

    fun isRunning(): Boolean = runningWorkers.get() > 0

    fun cancel(context: Context) {
        val appCtx = context.applicationContext
        keyguardDeferPending.set(false)
        pendingResetTrigger.set(false)
        unregisterUnlockReceiver(appCtx)
        cancelScheduledJob(appCtx)
    }

    @JvmOverloads
    fun trigger(context: Context, resetBackoff: Boolean = false) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val appCtx = context.applicationContext
        if (!SettingsNavigator.isUserUnlocked(appCtx)) return
        val runtime = PrivilegedRuntime.get(appCtx)
        val host = androidHost(appCtx, runtime)

        val launchInProcess = evaluateTrigger(
            host = host,
            resetBackoff = resetBackoff,
            isWorkerRunning = isRunning(),
            isKeyguardDeferPending = keyguardDeferPending.get(),
            hasPendingDeferredJob = hasPendingBackoffJob(appCtx),
            onKeyguardDeferStateChanged = { keyguardDeferPending.set(it) },
        )
        if (!launchInProcess) {
            return
        }
        if (!inProcessActive.compareAndSet(false, true)) {
            if (resetBackoff) {
                pendingResetTrigger.set(true)
            }
            return
        }
        runningWorkers.incrementAndGet()
        executor.execute {
            try {
                do {
                    pendingResetTrigger.set(false)
                    runInProcess(appCtx, host)
                } while (pendingResetTrigger.getAndSet(false) && !runtime.isBrokerConnected())
            } catch (t: Throwable) {
                Log.w(TAG, "In-process auto-start failed", t)
            } finally {
                runningWorkers.decrementAndGet()
                inProcessActive.set(false)
                if (pendingResetTrigger.getAndSet(false) && !runtime.isBrokerConnected()) {
                    trigger(appCtx, resetBackoff = true)
                }
            }
        }
    }

    /**
     * Pure capped exponential backoff schedule for keyguard-deferred retries:
     * `60_000L (1m) -> 300_000L (5m) -> 900_000L (15m) -> 3_600_000L (60m, capped)`.
     */
    internal fun keyguardDeferDelayMs(attempt: Int): Long {
        val index = attempt.coerceAtLeast(0).coerceAtMost(KEYGUARD_DEFER_DELAYS_MS.lastIndex)
        return KEYGUARD_DEFER_DELAYS_MS[index]
    }

    /**
     * Pure exponential backoff schedule for transient Wireless-ADB / mDNS / spawn retries:
     * `30_000L -> 60_000L -> 120_000L`.
     */
    internal fun transientRetryDelayMs(attempt: Int): Long {
        val shift = attempt.coerceAtLeast(0).coerceAtMost(4)
        return TRANSIENT_RETRY_BASE_MS * (1L shl shift)
    }

    /**
     * Pure post-attempt decision policy for Wireless-ADB auto-start.
     */
    internal fun decideAutoStartOutcome(
        outcome: PrivilegedRuntime.StartOutcome,
        isBrokerConnected: Boolean,
        isAutoStartEnabled: Boolean,
        isPaired: Boolean = true,
        hasWriteSecureSettings: Boolean = true,
        isKeyguardLocked: Boolean,
        wasKeyguardLocked: Boolean = isKeyguardLocked,
        hasActiveWifi: Boolean = true,
        transientAttempt: Int = 0,
        keyguardDeferAttempt: Int = 0,
    ): AutoStartDecision {
        if (outcome.success || isBrokerConnected) {
            return AutoStartDecision(
                kind = AutoStartDecisionKind.SUCCEEDED,
                unregisterUnlockReceiver = true,
                cancelScheduledJob = true,
            )
        }
        if (!isAutoStartEnabled || !isPaired || !hasWriteSecureSettings) {
            return AutoStartDecision(
                kind = AutoStartDecisionKind.STOP_NOT_ELIGIBLE,
                unregisterUnlockReceiver = true,
                cancelScheduledJob = true,
            )
        }
        val safeTransient = transientAttempt.coerceAtLeast(0)
        val safeDefer = keyguardDeferAttempt.coerceAtLeast(0)

        if (outcome.untrustedNetwork) {
            if (isKeyguardLocked) {
                return if (safeDefer < MAX_KEYGUARD_DEFER_ATTEMPTS) {
                    AutoStartDecision(
                        kind = AutoStartDecisionKind.KEYGUARD_DEFERRED,
                        scheduleDelayMs = keyguardDeferDelayMs(safeDefer),
                        nextTransientAttempt = safeTransient,
                        nextKeyguardDeferAttempt = safeDefer + 1,
                        armUnlockReceiver = true,
                    )
                } else {
                    AutoStartDecision(
                        kind = AutoStartDecisionKind.KEYGUARD_DEFERRED,
                        scheduleDelayMs = null,
                        nextTransientAttempt = safeTransient,
                        nextKeyguardDeferAttempt = safeDefer,
                        armUnlockReceiver = true,
                        cancelScheduledJob = true,
                    )
                }
            }
            if (wasKeyguardLocked) {
                // Keyguard was locked when `adb_wifi_enabled = 1` was rejected and the user unlocked
                // mid-attempt: retry once immediately while unlocked rather than permanently stopping.
                return if (safeTransient < MAX_RETRIES) {
                    AutoStartDecision(
                        kind = AutoStartDecisionKind.TRANSIENT_FAILURE,
                        scheduleDelayMs = 0L,
                        nextTransientAttempt = safeTransient + 1,
                        nextKeyguardDeferAttempt = 0,
                        unregisterUnlockReceiver = true,
                    )
                } else {
                    AutoStartDecision(
                        kind = AutoStartDecisionKind.STOP_UNTRUSTED_NETWORK,
                        unregisterUnlockReceiver = true,
                        cancelScheduledJob = true,
                    )
                }
            }
            return AutoStartDecision(
                kind = AutoStartDecisionKind.STOP_UNTRUSTED_NETWORK,
                unregisterUnlockReceiver = true,
                cancelScheduledJob = true,
            )
        }

        if (!hasActiveWifi) {
            return AutoStartDecision(
                kind = AutoStartDecisionKind.AWAIT_WIFI,
                scheduleDelayMs = TRANSIENT_RETRY_BASE_MS,
                nextTransientAttempt = safeTransient,
                nextKeyguardDeferAttempt = safeDefer,
                armUnlockReceiver = isKeyguardLocked && safeDefer > 0,
                unregisterUnlockReceiver = !isKeyguardLocked,
            )
        }

        return if (safeTransient < MAX_RETRIES) {
            AutoStartDecision(
                kind = AutoStartDecisionKind.TRANSIENT_FAILURE,
                scheduleDelayMs = transientRetryDelayMs(safeTransient),
                nextTransientAttempt = safeTransient + 1,
                nextKeyguardDeferAttempt = safeDefer,
                armUnlockReceiver = isKeyguardLocked && safeDefer > 0,
                unregisterUnlockReceiver = !isKeyguardLocked,
            )
        } else {
            AutoStartDecision(
                kind = AutoStartDecisionKind.TRANSIENT_FAILURE,
                scheduleDelayMs = null,
                nextTransientAttempt = safeTransient,
                nextKeyguardDeferAttempt = safeDefer,
                armUnlockReceiver = isKeyguardLocked && safeDefer > 0,
                unregisterUnlockReceiver = !isKeyguardLocked,
                cancelScheduledJob = true,
            )
        }
    }

    internal fun evaluateTrigger(
        host: AutoStartHost,
        resetBackoff: Boolean,
        isWorkerRunning: Boolean,
        isKeyguardDeferPending: Boolean,
        hasPendingDeferredJob: Boolean,
        onKeyguardDeferStateChanged: (Boolean) -> Unit = {},
    ): Boolean {
        if (!host.isUserUnlocked()) return false
        host.recoverDanglingAdbWifiToggle()

        if (host.isBrokerConnected() ||
            !host.isAutoStartEnabled() ||
            !host.isPaired() ||
            !host.hasWriteSecureSettings()
        ) {
            onKeyguardDeferStateChanged(false)
            host.unregisterUnlockReceiver()
            host.cancelScheduledJob()
            return false
        }

        val locked = host.isKeyguardLocked()
        if (!locked) {
            onKeyguardDeferStateChanged(false)
            host.unregisterUnlockReceiver()
        } else if (resetBackoff) {
            onKeyguardDeferStateChanged(false)
        } else if (isKeyguardDeferPending || hasPendingDeferredJob) {
            // Already tried while locked and entered keyguard/transient backoff: keep unlock receiver
            // armed without resetting backoff or hammering `adb_wifi_enabled` while still locked.
            host.armUnlockReceiver()
            return false
        }

        if (!host.hasActiveWifi()) {
            // Anchor Wi-Fi wakeup in system_server JobScheduler without blocking a thread.
            if (!isWorkerRunning || resetBackoff) {
                host.scheduleJob(
                    minLatencyMs = 0L,
                    transientAttempt = 0,
                    keyguardDeferAttempt = 0,
                    replaceExisting = resetBackoff,
                )
            }
            return false
        }

        // Fast path: user storage is unlocked and Wi-Fi is active (even if keyguard is locked!).
        // Schedule a deferred JobScheduler backstop in case the process dies mid-handshake, then
        // execute immediately in-process.
        if (!isWorkerRunning || resetBackoff) {
            host.scheduleJob(
                minLatencyMs = TRANSIENT_RETRY_BASE_MS,
                transientAttempt = 1,
                keyguardDeferAttempt = 0,
                replaceExisting = resetBackoff,
            )
        }
        return true
    }

    internal fun computeAutoStartStep(
        host: AutoStartHost,
        transientAttempt: Int,
        keyguardDeferAttempt: Int,
        fromJobService: Boolean = false,
    ): AutoStartDecision {
        if (!host.isUserUnlocked()) {
            return AutoStartDecision(kind = AutoStartDecisionKind.STOP_NOT_ELIGIBLE)
        }
        if (host.isBrokerConnected()) {
            return AutoStartDecision(
                kind = AutoStartDecisionKind.SUCCEEDED,
                unregisterUnlockReceiver = true,
                cancelScheduledJob = true,
            )
        }
        if (!host.isAutoStartEnabled() || !host.isPaired() || !host.hasWriteSecureSettings()) {
            return AutoStartDecision(
                kind = AutoStartDecisionKind.STOP_NOT_ELIGIBLE,
                unregisterUnlockReceiver = true,
                cancelScheduledJob = true,
            )
        }
        if (!host.hasActiveWifi()) {
            val locked = host.isKeyguardLocked()
            return AutoStartDecision(
                kind = AutoStartDecisionKind.AWAIT_WIFI,
                scheduleDelayMs = if (fromJobService) TRANSIENT_RETRY_BASE_MS else 0L,
                nextTransientAttempt = transientAttempt.coerceAtLeast(0),
                nextKeyguardDeferAttempt = keyguardDeferAttempt.coerceAtLeast(0),
                armUnlockReceiver = locked && keyguardDeferAttempt > 0,
                unregisterUnlockReceiver = !locked,
            )
        }

        val wasKeyguardLocked = host.isKeyguardLocked()
        val outcome = try {
            host.startBrokerBlocking()
        } catch (t: Throwable) {
            Log.w(TAG, "Wireless-ADB auto-start attempt failed", t)
            PrivilegedRuntime.StartOutcome(
                success = false,
                message = t.message ?: t.javaClass.simpleName,
                untrustedNetwork = false,
            )
        }
        val decision = decideAutoStartOutcome(
            outcome = outcome,
            isBrokerConnected = host.isBrokerConnected(),
            isAutoStartEnabled = host.isAutoStartEnabled(),
            isPaired = host.isPaired(),
            hasWriteSecureSettings = host.hasWriteSecureSettings(),
            isKeyguardLocked = host.isKeyguardLocked(),
            wasKeyguardLocked = wasKeyguardLocked,
            hasActiveWifi = host.hasActiveWifi(),
            transientAttempt = transientAttempt,
            keyguardDeferAttempt = keyguardDeferAttempt,
        )
        Log.i(
            TAG,
            "Auto-start step (job=$fromJobService, retry=$transientAttempt, keyguardDefer=$keyguardDeferAttempt): " +
                "success=${outcome.success}, untrusted=${outcome.untrustedNetwork}, decision=${decision.kind}, " +
                "nextDelayMs=${decision.scheduleDelayMs}",
        )
        return decision
    }

    internal fun applyDecision(
        host: AutoStartHost,
        decision: AutoStartDecision,
        onKeyguardDeferStateChanged: (Boolean) -> Unit = {},
    ) {
        if (decision.kind == AutoStartDecisionKind.KEYGUARD_DEFERRED) {
            host.armUnlockReceiver()
            if (!host.isKeyguardLocked()) {
                // User unlocked in the tiny window before ACTION_USER_PRESENT receiver finished registering.
                onKeyguardDeferStateChanged(false)
                host.unregisterUnlockReceiver()
                host.scheduleJob(
                    minLatencyMs = 0L,
                    transientAttempt = 0,
                    keyguardDeferAttempt = 0,
                    replaceExisting = true,
                )
                return
            }
            onKeyguardDeferStateChanged(true)
        } else {
            onKeyguardDeferStateChanged(false)
            if (decision.unregisterUnlockReceiver) {
                host.unregisterUnlockReceiver()
            } else if (decision.armUnlockReceiver) {
                host.armUnlockReceiver()
            }
        }

        val delayMs = decision.scheduleDelayMs
        if (delayMs != null) {
            host.scheduleJob(
                minLatencyMs = delayMs,
                transientAttempt = decision.nextTransientAttempt,
                keyguardDeferAttempt = decision.nextKeyguardDeferAttempt,
                replaceExisting = true,
            )
        } else if (decision.cancelScheduledJob) {
            host.cancelScheduledJob()
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun runInProcess(context: Context, host: AutoStartHost) {
        val decision = computeAutoStartStep(
            host = host,
            transientAttempt = 0,
            keyguardDeferAttempt = 0,
            fromJobService = false,
        )
        if (!SettingsNavigator.isUserUnlocked(context)) return
        applyDecision(
            host = host,
            decision = decision,
            onKeyguardDeferStateChanged = { keyguardDeferPending.set(it) },
        )
    }

    @RequiresApi(Build.VERSION_CODES.R)
    internal fun runFromJobService(
        service: PrivilegedAutoStartJobService,
        params: JobParameters,
    ): Boolean {
        val appCtx = service.applicationContext
        if (!SettingsNavigator.isUserUnlocked(appCtx)) return false
        val runtime = PrivilegedRuntime.get(appCtx)
        runtime.recoverDanglingAdbWifiToggleAsync()

        if (runtime.isBrokerConnected() ||
            !runtime.isAutoStartEnabled() ||
            !runtime.isPaired() ||
            !runtime.hasWriteSecureSettings()
        ) {
            keyguardDeferPending.set(false)
            unregisterUnlockReceiver(appCtx)
            return false
        }

        val transientAttempt = params.extras.getInt(EXTRA_RETRY_COUNT, 0)
        val keyguardDeferAttempt = params.extras.getInt(EXTRA_KEYGUARD_DEFER_COUNT, 0)
        val host = androidHost(appCtx, runtime)

        runningWorkers.incrementAndGet()
        executor.execute {
            var decision: AutoStartDecision? = null
            try {
                decision = computeAutoStartStep(
                    host = host,
                    transientAttempt = transientAttempt,
                    keyguardDeferAttempt = keyguardDeferAttempt,
                    fromJobService = true,
                )
            } catch (t: Throwable) {
                Log.w(TAG, "JobService auto-start failed", t)
                decision = decideAutoStartOutcome(
                    outcome = PrivilegedRuntime.StartOutcome(
                        success = false,
                        message = t.message ?: t.javaClass.simpleName,
                    ),
                    isBrokerConnected = runtime.isBrokerConnected(),
                    isAutoStartEnabled = runtime.isAutoStartEnabled(),
                    isPaired = runtime.isPaired(),
                    hasWriteSecureSettings = runtime.hasWriteSecureSettings(),
                    isKeyguardLocked = isKeyguardLocked(appCtx),
                    hasActiveWifi = hasActiveWifi(appCtx),
                    transientAttempt = transientAttempt,
                    keyguardDeferAttempt = keyguardDeferAttempt,
                )
            } finally {
                runningWorkers.decrementAndGet()
                // Complete the active JobParameters BEFORE scheduling any replacement job with the same ID.
                service.completeJob(params, wantsReschedule = false)
                val resolved = decision
                if (resolved != null && SettingsNavigator.isUserUnlocked(appCtx)) {
                    applyDecision(
                        host = host,
                        decision = resolved,
                        onKeyguardDeferStateChanged = { keyguardDeferPending.set(it) },
                    )
                }
            }
        }
        return true
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun androidHost(context: Context, runtime: PrivilegedRuntime): AutoStartHost =
        object : AutoStartHost {
            override fun isUserUnlocked(): Boolean = SettingsNavigator.isUserUnlocked(context)
            override fun recoverDanglingAdbWifiToggle() = runtime.recoverDanglingAdbWifiToggleAsync()
            override fun isBrokerConnected(): Boolean = runtime.isBrokerConnected()
            override fun isAutoStartEnabled(): Boolean = runtime.isAutoStartEnabled()
            override fun isPaired(): Boolean = runtime.isPaired()
            override fun hasWriteSecureSettings(): Boolean = runtime.hasWriteSecureSettings()
            override fun isKeyguardLocked(): Boolean = isKeyguardLocked(context)
            override fun hasActiveWifi(): Boolean = hasActiveWifi(context)
            override fun startBrokerBlocking(): PrivilegedRuntime.StartOutcome =
                runtime.startBrokerOverWirelessAdbBlocking(
                    manageAdbWifiToggle = true,
                    discoveryTimeoutMs = DISCOVERY_TIMEOUT_MS,
                )
            override fun armUnlockReceiver() = armUnlockReceiver(context)
            override fun unregisterUnlockReceiver() = unregisterUnlockReceiver(context)
            override fun scheduleJob(
                minLatencyMs: Long,
                transientAttempt: Int,
                keyguardDeferAttempt: Int,
                replaceExisting: Boolean,
            ) = scheduleJob(
                context = context,
                minLatencyMs = minLatencyMs,
                transientAttempt = transientAttempt,
                keyguardDeferAttempt = keyguardDeferAttempt,
                replaceExisting = replaceExisting,
            )
            override fun cancelScheduledJob() = cancelScheduledJob(context)
        }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun hasPendingBackoffJob(context: Context): Boolean {
        val js = try {
            context.getSystemService(JobScheduler::class.java)
        } catch (_: Throwable) {
            null
        } ?: return false
        return try {
            val pending = js.getPendingJob(JOB_ID_PRIVILEGED_AUTOSTART) ?: return false
            val extras = pending.extras
            extras.getInt(EXTRA_KEYGUARD_DEFER_COUNT, 0) > 0 ||
                extras.getInt(EXTRA_RETRY_COUNT, 0) > 1
        } catch (_: Throwable) {
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun scheduleJob(
        context: Context,
        minLatencyMs: Long,
        transientAttempt: Int,
        keyguardDeferAttempt: Int,
        replaceExisting: Boolean,
    ) {
        val js = context.getSystemService(JobScheduler::class.java) ?: return
        try {
            if (!replaceExisting && js.getPendingJob(JOB_ID_PRIVILEGED_AUTOSTART) != null) {
                return
            }
            val extras = PersistableBundle().apply {
                putInt(EXTRA_RETRY_COUNT, transientAttempt)
                putInt(EXTRA_KEYGUARD_DEFER_COUNT, keyguardDeferAttempt)
            }
            val builder = JobInfo.Builder(
                JOB_ID_PRIVILEGED_AUTOSTART,
                ComponentName(context, PrivilegedAutoStartJobService::class.java),
            ).setExtras(extras)

            configureRequiredWifiNetwork(builder)

            if (minLatencyMs > 0L) {
                builder.setMinimumLatency(minLatencyMs)
            }
            js.schedule(builder.build())
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to schedule PrivilegedAutoStartJobService", t)
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun configureRequiredWifiNetwork(builder: JobInfo.Builder) {
        try {
            val wifiRequest = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                .build()
            builder.setRequiredNetwork(wifiRequest)
        } catch (_: Throwable) {
            builder.setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
        }
    }

    private fun cancelScheduledJob(context: Context) {
        try {
            context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID_PRIVILEGED_AUTOSTART)
        } catch (_: Throwable) {
        }
    }

    private fun armUnlockReceiver(context: Context) {
        synchronized(receiverLock) {
            if (unlockReceiverRegistered) return
            try {
                ContextCompat.registerReceiver(
                    context,
                    unlockReceiver,
                    IntentFilter(Intent.ACTION_USER_PRESENT),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                unlockReceiverRegistered = true
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to register ACTION_USER_PRESENT receiver", t)
            }
        }
    }

    internal fun unregisterUnlockReceiver(context: Context) {
        synchronized(receiverLock) {
            if (!unlockReceiverRegistered) return
            unlockReceiverRegistered = false
            try {
                context.unregisterReceiver(unlockReceiver)
            } catch (_: Throwable) {
            }
        }
    }

    internal fun isKeyguardLocked(context: Context): Boolean = try {
        context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
    } catch (_: Throwable) {
        false
    }

    internal fun hasActiveWifi(context: Context): Boolean {
        val cm = try {
            context.getSystemService(ConnectivityManager::class.java)
        } catch (_: Throwable) {
            null
        } ?: return false
        return hasActiveWifi(
            activeNetworkProvider = { cm.activeNetwork },
            boundNetworkProvider = { cm.boundNetworkForProcess },
            fallbackNetworksProvider = {
                // Fallback for parallel non-default Wi-Fi (e.g. LAN-only/captive-portal AP while
                // cellular is default) or opaque VPNs hiding underlying TRANSPORT_WIFI.
                @Suppress("DEPRECATION")
                cm.allNetworks
            },
            isWifiTransport = { network -> isWifiNetwork(cm, network) },
        )
    }

    internal fun <N> hasActiveWifi(
        activeNetworkProvider: () -> N?,
        boundNetworkProvider: () -> N?,
        fallbackNetworksProvider: () -> Array<N>?,
        isWifiTransport: (N?) -> Boolean,
    ): Boolean {
        try {
            val active = activeNetworkProvider()
            if (active != null && isWifiTransport(active)) {
                return true
            }
        } catch (_: Throwable) {
        }
        try {
            val bound = boundNetworkProvider()
            if (bound != null && isWifiTransport(bound)) {
                return true
            }
        } catch (_: Throwable) {
        }
        return try {
            fallbackNetworksProvider()?.any { isWifiTransport(it) } == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun isWifiNetwork(cm: ConnectivityManager, network: Network?): Boolean {
        if (network == null) return false
        val caps = try {
            cm.getNetworkCapabilities(network)
        } catch (_: Throwable) {
            null
        } ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }
}

/**
 * OS-scheduled `JobService` (`TRANSPORT_WIFI`) waking SIMP as soon as Wi-Fi connects
 * after reboot or app upgrade even when no foreground service kept the process alive.
 *
 * Uses [PrivilegedAutoStarter.JOB_ID_PRIVILEGED_AUTOSTART] (`0x53494D50`), well outside
 * `SMSGatewayApplication`'s `WorkManager` `setJobSchedulerJobIdRange(0, 1_000_000)`.
 */
@android.annotation.SuppressLint("SpecifyJobSchedulerIdRange")
class PrivilegedAutoStartJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        if (params == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return false
        }
        return PrivilegedAutoStarter.runFromJobService(this, params)
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val appCtx = applicationContext ?: return false
        if (!SettingsNavigator.isUserUnlocked(appCtx)) return false
        val runtime = PrivilegedRuntime.get(appCtx)
        // Reschedule automatically if the Wi-Fi constraint dropped before connection completed.
        return !runtime.isBrokerConnected() &&
            runtime.isAutoStartEnabled() &&
            runtime.isPaired() &&
            runtime.hasWriteSecureSettings()
    }

    internal fun completeJob(params: JobParameters, wantsReschedule: Boolean) {
        try {
            jobFinished(params, wantsReschedule)
        } catch (_: Throwable) {
        }
    }
}
