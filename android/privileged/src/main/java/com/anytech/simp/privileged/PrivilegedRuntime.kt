package com.anytech.simp.privileged

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresApi
import com.anytech.simp.privileged.adb.AdbClient
import com.anytech.simp.privileged.adb.AdbInvalidPairingCodeException
import com.anytech.simp.privileged.adb.AdbKey
import com.anytech.simp.privileged.adb.AdbKeyException
import com.anytech.simp.privileged.adb.AdbMdns
import com.anytech.simp.privileged.adb.AdbPairingClient
import com.anytech.simp.privileged.adb.PreferenceAdbKeyStore
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import rikka.shizuku.Shizuku
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Process-wide manager for SIMP's `uid 2000` [IPrivilegedBroker].
 *
 * Primary transport: SIMP's own Wireless-ADB `app_process` daemon ([SimpBrokerMain]),
 * bound to BOTH a single-generation 256-bit launch token AND the exact current APK fingerprint.
 * Fallback transport: unified external Shizuku `UserService` ([PrivilegedBroker]) when external
 * Shizuku 13+ is running and authorized.
 */
class PrivilegedRuntime internal constructor(
    private val appContext: Context?,
    private val prefsProvider: () -> SharedPreferences?,
    private val apkFingerprintProvider: () -> String,
    private val mainPoster: (Runnable) -> Unit,
    private val writeSecureSettingsChecker: () -> Boolean,
    private val adbWifiRestorer: () -> Boolean,
    private val usbAdbRestorer: () -> Boolean = { true },
    registerShizukuListeners: Boolean = true,
) {
    enum class TokenCheckResult {
        ACCEPTED,
        SUPERSEDED,
        REJECTED,
    }

    enum class PairingState {
        IDLE,
        SEARCHING,
        ENDPOINT_FOUND,
        WORKING,
        PAIRED,
        FAILED,
    }

    data class StartOutcome(
        val success: Boolean,
        val writeSecureSettings: Boolean = false,
        val xiaomiSecurityHint: Boolean = false,
        val message: String,
        val untrustedNetwork: Boolean = false,
    )

    data class SmsRateLimitApplyOutcome(
        val maxCount: Int?,
        val intervalMs: Int?,
        val rebootScheduled: Boolean,
    )

    internal data class DiscoveryOutcome(
        val endpoint: Pair<String, Int>?,
        val untrustedNetwork: Boolean,
    )

    internal interface AdbWifiEnvironment {
        fun getAdbWifiEnabled(): Int
        fun getUsbAdbEnabled(): Int
        fun setUsbAdbEnabled(enabled: Int): Boolean
        fun disableAdbAuthorizationTimeout()
        fun setAdbWifiEnabled(enabled: Int): Boolean
        fun registerObserver(onChanged: () -> Unit): java.io.Closeable?
        fun startMdns(onEndpointFound: (String, Int) -> Unit): java.io.Closeable
    }

    private val lock = Any()
    private val wirelessAdbStartLock = Any()
    private val mainHandler: Handler? = try {
        Looper.getMainLooper()?.let { Handler(it) }
    } catch (_: Throwable) {
        null
    }
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "simp-priv-runtime").apply { isDaemon = true }
    }
    private val destroyExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "simp-priv-destroy").apply { isDaemon = true }
    }
    private val listeners = CopyOnWriteArraySet<Runnable>()
    private val secureRandom = SecureRandom()

    @Volatile
    private var directBroker: IPrivilegedBroker? = null

    @Volatile
    private var shizukuFallbackBroker: IPrivilegedBroker? = null
    private var shizukuArgs: Shizuku.UserServiceArgs? = null
    private var shizukuBinding = false
    private var shizukuRetryAfterMs = 0L

    @Volatile
    private var lastShizukuBindError: String? = null

    @Volatile
    private var activeLaunchToken: String? = null

    @Volatile
    private var activeApkFingerprint: String? = null

    // Token-scoped binder waiters so a rotated token never wakes a stale waiter.
    private val pendingBinderWaiters = HashMap<String, CountDownLatch>()

    @Volatile
    private var lastStatusMessage: String? = null

    @Volatile
    private var lastXiaomiSecurityHint: Boolean = false

    @Volatile
    private var pairingState: PairingState = PairingState.IDLE

    @Volatile
    private var pairingEndpoint: Pair<String, Int>? = null

    @Volatile
    private var pairingMessage: String? = null

    @Volatile
    private var startingBroker: Boolean = false

    private val shizukuBindTimeout = Runnable { onShizukuBindTimeout() }

    private val shizukuConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service == null) return
            mainHandler?.removeCallbacks(shizukuBindTimeout)
            val stub = IPrivilegedBroker.Stub.asInterface(service)
            synchronized(lock) {
                shizukuBinding = false
                shizukuRetryAfterMs = 0L
                lastShizukuBindError = null
                shizukuFallbackBroker = stub
                notifyBrokerWaitersLocked()
            }
            try {
                service.linkToDeath({
                    synchronized(lock) {
                        if (shizukuFallbackBroker?.asBinder() === service) {
                            shizukuFallbackBroker = null
                            shizukuBinding = false
                        }
                    }
                    notifyListeners()
                }, 0)
            } catch (_: Throwable) {
            }
            notifyListeners()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            mainHandler?.removeCallbacks(shizukuBindTimeout)
            synchronized(lock) {
                shizukuBinding = false
                shizukuFallbackBroker = null
            }
            notifyListeners()
        }
    }

    private constructor(context: Context) : this(
        appContext = context.applicationContext,
        prefsProvider = {
            val ctx = context.applicationContext
            if (!SettingsNavigator.isUserUnlocked(ctx)) {
                null
            } else {
                try {
                    ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                } catch (_: Throwable) {
                    null
                }
            }
        },
        apkFingerprintProvider = { readInstalledApkFingerprint(context.applicationContext) },
        mainPoster = { runnable ->
            val looper = Looper.getMainLooper()
            if (looper != null) {
                Handler(looper).post(runnable)
            } else {
                runnable.run()
            }
        },
        writeSecureSettingsChecker = {
            try {
                context.applicationContext.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
                    PackageManager.PERMISSION_GRANTED
            } catch (_: Throwable) {
                false
            }
        },
        adbWifiRestorer = {
            try {
                val ctx = context.applicationContext
                if (ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
                    PackageManager.PERMISSION_GRANTED
                ) {
                    Settings.Global.putInt(ctx.contentResolver, "adb_wifi_enabled", 0)
                } else {
                    false
                }
            } catch (_: Throwable) {
                false
            }
        },
        usbAdbRestorer = {
            try {
                val ctx = context.applicationContext
                if (ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
                    PackageManager.PERMISSION_GRANTED
                ) {
                    Settings.Global.putInt(ctx.contentResolver, Settings.Global.ADB_ENABLED, 0)
                } else {
                    false
                }
            } catch (_: Throwable) {
                false
            }
        },
        registerShizukuListeners = true,
    )

    init {
        if (registerShizukuListeners) {
            try {
                Shizuku.addBinderReceivedListenerSticky { notifyListeners() }
                Shizuku.addBinderDeadListener {
                    mainHandler?.removeCallbacks(shizukuBindTimeout)
                    synchronized(lock) {
                        shizukuBinding = false
                        shizukuFallbackBroker = null
                        lastShizukuBindError = null
                    }
                    notifyListeners()
                }
                Shizuku.addRequestPermissionResultListener { _, _ -> notifyListeners() }
            } catch (_: Throwable) {
            }
        }
        recoverDanglingAdbWifiToggleAsync()
    }

    private fun prefs(): SharedPreferences? = prefsProvider()

    internal fun currentApkFingerprint(): String = try {
        apkFingerprintProvider()
    } catch (_: Throwable) {
        ""
    }

    fun addListener(listener: Runnable) {
        listeners.add(listener)
    }

    fun removeListener(listener: Runnable) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        mainPoster {
            for (l in listeners) {
                try {
                    l.run()
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun isBrokerConnected(): Boolean =
        directBroker?.asBinder()?.pingBinder() == true

    fun isExternalShizukuAllowed(): Boolean = try {
        Shizuku.pingBinder() &&
            Shizuku.getVersion() >= 13 &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    fun isReady(): Boolean = isBrokerConnected() || isExternalShizukuAllowed()

    fun hasWriteSecureSettings(): Boolean = writeSecureSettingsChecker()

    fun isPaired(): Boolean {
        val p = prefs() ?: return false
        return p.getBoolean(KEY_PAIRED, false) && PreferenceAdbKeyStore(p).get() != null
    }

    fun markPaired(paired: Boolean) {
        if (!paired) {
            lastXiaomiSecurityHint = false
        }
        prefs()?.edit()?.putBoolean(KEY_PAIRED, paired)?.commit()
        notifyListeners()
    }

    fun isAutoStartEnabled(): Boolean =
        prefs()?.getBoolean(KEY_AUTO_START, true) ?: false

    fun setAutoStartEnabled(enabled: Boolean) {
        prefs()?.edit()?.putBoolean(KEY_AUTO_START, enabled)?.apply()
        if (enabled) {
            ensureStartedAsync(resetBackoff = true)
        } else if (appContext != null) {
            PrivilegedAutoStarter.cancel(appContext)
        }
        notifyListeners()
    }

    fun lastMessage(): String? = lastStatusMessage
    fun hasXiaomiSecurityHint(): Boolean = lastXiaomiSecurityHint
    fun currentPairingState(): PairingState = pairingState
    fun discoveredPairingEndpoint(): Pair<String, Int>? = pairingEndpoint
    fun currentPairingMessage(): String? = pairingMessage
    fun shizukuBindError(): String? = lastShizukuBindError
    fun isStartingBroker(): Boolean = startingBroker || PrivilegedAutoStarter.isRunning()

    internal fun updatePairingState(
        state: PairingState,
        endpoint: Pair<String, Int>? = pairingEndpoint,
        message: String? = null,
    ) {
        pairingState = state
        pairingEndpoint = endpoint
        pairingMessage = message
        notifyListeners()
    }

    /**
     * Crash-safe recovery: if SIMP flipped `adb_wifi_enabled` and/or `adb_enabled` from `0` to `1`
     * and the process was killed before `finally` ran, always restore `adb_wifi_enabled` back to `0`
     * and restore `adb_enabled` back to `0` only when no live or surviving broker candidate exists
     * (keeping `adb_enabled = 1` for a surviving broker so Android `init` does not `stop adbd`).
     */
    internal fun recoverDanglingAdbWifiToggleIfNeeded(): Boolean {
        synchronized(wirelessAdbStartLock) {
            return recoverDanglingAdbWifiToggleLocked()
        }
    }

    internal fun recoverDanglingAdbWifiToggleAsync() {
        val pending = try {
            val p = prefs()
            p != null && (
                p.getBoolean(KEY_SIMP_TOGGLED_ADB_WIFI, false) ||
                    p.getBoolean(KEY_SIMP_TOGGLED_USB_ADB, false)
                )
        } catch (_: Throwable) {
            false
        }
        if (!pending) return
        try {
            worker.execute {
                recoverDanglingAdbWifiToggleIfNeeded()
            }
        } catch (_: Throwable) {
            recoverDanglingAdbWifiToggleIfNeeded()
        }
    }

    private fun recoverDanglingAdbWifiToggleLocked(): Boolean {
        val p = prefs() ?: return false
        val pendingWifi = p.getBoolean(KEY_SIMP_TOGGLED_ADB_WIFI, false)
        val pendingUsb = p.getBoolean(KEY_SIMP_TOGGLED_USB_ADB, false)
        if (!pendingWifi && !pendingUsb) {
            return false
        }

        var restoredAny = false
        if (pendingWifi) {
            var restoredWifi = false
            try {
                restoredWifi = adbWifiRestorer()
            } catch (_: Throwable) {
            }
            if (restoredWifi || !hasWriteSecureSettings()) {
                try {
                    p.edit().putBoolean(KEY_SIMP_TOGGLED_ADB_WIFI, false).commit()
                } catch (_: Throwable) {
                }
            }
            if (restoredWifi) restoredAny = true
        }
        if (pendingUsb) {
            if (isBrokerConnected() || hasSurvivingBrokerCandidate()) {
                // Keep adb_enabled = 1 for a live/surviving broker so Android init does not run
                // `stop adbd` and SIGKILL SimpBrokerMain's cgroup.
                try {
                    p.edit().putBoolean(KEY_SIMP_TOGGLED_USB_ADB, false).commit()
                } catch (_: Throwable) {
                }
            } else {
                var restoredUsb = false
                try {
                    restoredUsb = usbAdbRestorer()
                } catch (_: Throwable) {
                }
                if (restoredUsb || !hasWriteSecureSettings()) {
                    try {
                        p.edit().putBoolean(KEY_SIMP_TOGGLED_USB_ADB, false).commit()
                    } catch (_: Throwable) {
                    }
                }
                if (restoredUsb) restoredAny = true
            }
        }
        return restoredAny
    }

    /**
     * Immediately invalidates any prior launch token and disconnects/destroys any connected
     * stale broker before scheduling upgrade auto-start on `ACTION_MY_PACKAGE_REPLACED`.
     */
    internal fun invalidateForPackageReplaced() {
        val oldDirect: IPrivilegedBroker?
        val staleWaiters: List<CountDownLatch>
        synchronized(lock) {
            oldDirect = directBroker
            directBroker = null
            activeLaunchToken = null
            activeApkFingerprint = null
            lastXiaomiSecurityHint = false
            staleWaiters = ArrayList(pendingBinderWaiters.values)
            pendingBinderWaiters.clear()
            prefs()?.edit()
                ?.remove(KEY_ACTIVE_TOKEN)
                ?.remove(KEY_ACTIVE_APK_FINGERPRINT)
                ?.commit()
            notifyBrokerWaitersLocked()
        }
        destroyBrokerAsync(oldDirect)
        for (w in staleWaiters) w.countDown()
        notifyListeners()
    }

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private fun notifyBrokerWaitersLocked() {
        (lock as java.lang.Object).notifyAll()
    }

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private fun waitBrokerWaitersLocked(timeoutMs: Long) {
        if (timeoutMs > 0L) {
            (lock as java.lang.Object).wait(timeoutMs)
        }
    }

    internal fun hasSurvivingBrokerCandidate(): Boolean {
        val currentFp = currentApkFingerprint()
        if (currentFp.isEmpty()) return false
        synchronized(lock) {
            val token = activeLaunchToken ?: prefs()?.getString(KEY_ACTIVE_TOKEN, null)
            val storedFp = activeApkFingerprint ?: prefs()?.getString(KEY_ACTIVE_APK_FINGERPRINT, null)
            return !token.isNullOrEmpty() &&
                !storedFp.isNullOrEmpty() &&
                constantTimeEquals(currentFp, storedFp)
        }
    }

    fun getBroker(): IPrivilegedBroker? {
        val direct = directBroker
        if (direct != null && direct.asBinder().pingBinder()) {
            return direct
        }
        val fallback = shizukuFallbackBroker
        if (fallback != null && fallback.asBinder().pingBinder()) {
            return fallback
        }
        if (isExternalShizukuAllowed()) {
            bindShizukuFallbackIfNeeded()
        }
        return null
    }

    /**
     * Blocking helper (for background worker threads ONLY) returning an active broker if available.
     * If a valid `KEY_ACTIVE_TOKEN` + matching `KEY_ACTIVE_APK_FINGERPRINT` exists in preferences,
     * waits up to `minOf(timeoutMs, 4_500L)` for a surviving `SimpBrokerMain` daemon (`4s` watchdog)
     * to re-register after LMK or on cellular rather than aborting in 0 ms or superseding it.
     */
    fun awaitOrGetBroker(timeoutMs: Long = 4_500L): IPrivilegedBroker? {
        if (Thread.currentThread().isInterrupted) return null
        getBroker()?.let { return it }
        val boundedTimeoutMs = timeoutMs.coerceAtLeast(0L)
        if (boundedTimeoutMs == 0L) return null

        val hadSurvivingCandidate = hasSurvivingBrokerCandidate()
        var triggeredAutoStart = false
        if (!hadSurvivingCandidate && !isExternalShizukuAllowed()) {
            ensureStartedAsync()
            triggeredAutoStart = true
        }

        val startNs = System.nanoTime()
        val deadlineNs = startNs + TimeUnit.MILLISECONDS.toNanos(boundedTimeoutMs)
        val survivingGraceNs = startNs + TimeUnit.MILLISECONDS.toNanos(minOf(boundedTimeoutMs, 4_500L))

        while (true) {
            if (Thread.currentThread().isInterrupted) return null
            getBroker()?.let { return it }
            val nowNs = System.nanoTime()
            if (nowNs >= deadlineNs) break

            val waitingForSurviving = hadSurvivingCandidate &&
                nowNs < survivingGraceNs &&
                hasSurvivingBrokerCandidate()
            if (!waitingForSurviving) {
                if (!triggeredAutoStart && !isExternalShizukuAllowed()) {
                    ensureStartedAsync()
                    triggeredAutoStart = true
                }
                if (!isExternalShizukuAllowed() && !isStartingBroker()) {
                    break
                }
            }

            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - nowNs).coerceAtLeast(1L)
            val sliceMs = minOf(remainingMs, 80L)
            try {
                synchronized(lock) {
                    if (directBroker?.asBinder()?.pingBinder() != true &&
                        shizukuFallbackBroker?.asBinder()?.pingBinder() != true
                    ) {
                        waitBrokerWaitersLocked(sliceMs)
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return if (Thread.currentThread().isInterrupted) null else getBroker()
    }

    /**
     * Returns the unified [IAudioBroker] from SIMP's own `uid 2000` [PrivilegedBroker] or from
     * the single shared external Shizuku [PrivilegedBroker] `UserService` fallback (initiating
     * binding/auto-start asynchronously if needed).
     */
    fun getAudioBroker(): IAudioBroker? {
        val direct = directBroker
        if (direct != null && direct.asBinder().pingBinder()) {
            return try {
                direct.audioBroker
            } catch (_: Throwable) {
                null
            }
        }
        val fallback = shizukuFallbackBroker
        if (fallback != null && fallback.asBinder().pingBinder()) {
            return try {
                fallback.audioBroker
            } catch (_: Throwable) {
                null
            }
        }
        if (isExternalShizukuAllowed()) {
            bindShizukuFallbackIfNeeded()
        } else {
            ensureStartedAsync()
        }
        return null
    }

    fun wakeScreen(): Boolean {
        val broker = awaitOrGetBroker(2_500L)
            ?: throw IllegalStateException("Privileged broker is not connected")
        return broker.wakeScreen()
    }

    /**
     * Toggles one of SIMP's own `AccessibilityService` components in `Settings.Secure`
     * using direct `WRITE_SECURE_SETTINGS` when granted, or the `uid 2000` [IPrivilegedBroker].
     */
    fun setOwnAccessibilityServiceEnabled(serviceClass: Class<*>, enabled: Boolean): Boolean {
        val ctx = appContext ?: error("Application context unavailable")
        val pkg = ctx.packageName
        val clsName = AccessibilityServicesSetting.normalizeComponentClass(pkg, serviceClass.name)

        if (hasWriteSecureSettings()) {
            try {
                val cr = ctx.contentResolver
                val current = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                val updated = AccessibilityServicesSetting.updateServicesList(current, pkg, clsName, enabled)
                val okList = Settings.Secure.putString(
                    cr,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    updated.enabledServices,
                )
                val okMaster = Settings.Secure.putInt(
                    cr,
                    Settings.Secure.ACCESSIBILITY_ENABLED,
                    updated.accessibilityEnabled,
                )
                if (okList && okMaster) {
                    val readBack = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                    if (AccessibilityServicesSetting.isServiceListed(readBack, pkg, clsName) == enabled) {
                        return true
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Direct Settings.Secure write failed; trying privileged broker", t)
            }
        }

        val broker = awaitOrGetBroker(4_500L)
            ?: throw IllegalStateException(
                "Requires WRITE_SECURE_SETTINGS or an active privileged broker (set up Privileged access in SIMP)",
            )
        return broker.setAccessibilityComponentEnabled(clsName, enabled)
    }

    /**
     * Applies or deletes Android's `Settings.Global` outgoing SMS rate-limit overrides
     * (`sms_outgoing_check_max_count` and `sms_outgoing_check_interval_ms`), optionally scheduling
     * an asynchronous `uid 2000` device reboot so `com.android.phone` reloads `SmsUsageMonitor`.
     */
    fun configureSmsRateLimit(
        enabled: Boolean,
        maxCount: Int,
        intervalMs: Int,
        scheduleReboot: Boolean,
    ): SmsRateLimitApplyOutcome {
        if (Thread.currentThread().isInterrupted) {
            throw InterruptedException("SMS rate-limit operation cancelled")
        }
        if (enabled) {
            require(maxCount >= 1) { "Invalid maxCount: $maxCount" }
            require(intervalMs in 1..PrivilegedBroker.MAX_SMS_CHECK_INTERVAL_MS) {
                "Invalid intervalMs: $intervalMs"
            }
        }

        if (scheduleReboot) {
            val broker = awaitOrGetBroker(4_500L)
                ?: if (Thread.currentThread().isInterrupted) {
                    throw InterruptedException("SMS rate-limit operation cancelled")
                } else {
                    throw IllegalStateException(
                        "Rebooting requires an active uid 2000 privileged broker (open Privileged access in SIMP)",
                    )
                }
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedException("SMS rate-limit operation cancelled")
            }
            return parseSmsRateLimitBrokerJson(
                broker.configureSmsRateLimit(enabled, maxCount, intervalMs, true),
            )
        }

        val ctx = appContext
        if (ctx != null && hasWriteSecureSettings()) {
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedException("SMS rate-limit operation cancelled")
            }
            try {
                val cr = ctx.contentResolver
                if (enabled) {
                    val okMax = Settings.Global.putInt(
                        cr,
                        PrivilegedBroker.GLOBAL_SMS_OUTGOING_CHECK_MAX_COUNT,
                        maxCount,
                    )
                    val okInt = Settings.Global.putInt(
                        cr,
                        PrivilegedBroker.GLOBAL_SMS_OUTGOING_CHECK_INTERVAL_MS,
                        intervalMs,
                    )
                    val gotMax = readGlobalIntOrNull(cr, PrivilegedBroker.GLOBAL_SMS_OUTGOING_CHECK_MAX_COUNT)
                    val gotInt = readGlobalIntOrNull(cr, PrivilegedBroker.GLOBAL_SMS_OUTGOING_CHECK_INTERVAL_MS)
                    if (okMax && okInt && gotMax == maxCount && gotInt == intervalMs) {
                        return SmsRateLimitApplyOutcome(
                            maxCount = gotMax,
                            intervalMs = gotInt,
                            rebootScheduled = false,
                        )
                    }
                } else {
                    deleteGlobalDirect(cr, PrivilegedBroker.GLOBAL_SMS_OUTGOING_CHECK_MAX_COUNT)
                    deleteGlobalDirect(cr, PrivilegedBroker.GLOBAL_SMS_OUTGOING_CHECK_INTERVAL_MS)
                    val gotMax = readGlobalIntOrNull(cr, PrivilegedBroker.GLOBAL_SMS_OUTGOING_CHECK_MAX_COUNT)
                    val gotInt = readGlobalIntOrNull(cr, PrivilegedBroker.GLOBAL_SMS_OUTGOING_CHECK_INTERVAL_MS)
                    if (gotMax == null && gotInt == null) {
                        return SmsRateLimitApplyOutcome(
                            maxCount = null,
                            intervalMs = null,
                            rebootScheduled = false,
                        )
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Direct Settings.Global SMS rate-limit write failed; trying privileged broker", t)
            }
        }

        val broker = awaitOrGetBroker(4_500L)
            ?: if (Thread.currentThread().isInterrupted) {
                throw InterruptedException("SMS rate-limit operation cancelled")
            } else {
                throw IllegalStateException(
                    "Requires WRITE_SECURE_SETTINGS or an active privileged broker (set up Privileged access in SIMP)",
                )
            }
        if (Thread.currentThread().isInterrupted) {
            throw InterruptedException("SMS rate-limit operation cancelled")
        }
        return parseSmsRateLimitBrokerJson(
            broker.configureSmsRateLimit(enabled, maxCount, intervalMs, false),
        )
    }

    /** Schedules an asynchronous `uid 2000` device reboot without modifying `Settings.Global`. */
    fun scheduleReboot(): Boolean {
        if (Thread.currentThread().isInterrupted) {
            throw InterruptedException("Device reboot cancelled")
        }
        val broker = awaitOrGetBroker(4_500L)
            ?: if (Thread.currentThread().isInterrupted) {
                throw InterruptedException("Device reboot cancelled")
            } else {
                throw IllegalStateException(
                    "Rebooting requires an active uid 2000 privileged broker (open Privileged access in SIMP)",
                )
            }
        if (Thread.currentThread().isInterrupted) {
            throw InterruptedException("Device reboot cancelled")
        }
        return broker.scheduleReboot()
    }

    private fun readGlobalIntOrNull(cr: android.content.ContentResolver, key: String): Int? {
        val raw = try {
            Settings.Global.getString(cr, key)
        } catch (_: Throwable) {
            null
        } ?: return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) return null
        return trimmed.toIntOrNull()
    }

    private fun deleteGlobalDirect(cr: android.content.ContentResolver, key: String) {
        try {
            cr.call(Settings.Global.CONTENT_URI, "DELETE_global", key, Bundle())
        } catch (_: Throwable) {
        }
        if (readGlobalIntOrNull(cr, key) != null) {
            try {
                Settings.Global.putString(cr, key, null)
            } catch (_: Throwable) {
            }
        }
    }

    private fun parseSmsRateLimitBrokerJson(raw: String): SmsRateLimitApplyOutcome {
        val json = JsonParser.parseString(raw).asJsonObject
        if (json.get("ok")?.asBoolean != true) {
            val err = json.get("error")?.takeIf { !it.isJsonNull }?.asString
                ?: "Failed to update Settings.Global SMS rate-limit overrides"
            throw IllegalStateException(err)
        }
        val gotMax = json.get("maxCount")?.takeIf { !it.isJsonNull }?.asInt
        val gotInt = json.get("intervalMs")?.takeIf { !it.isJsonNull }?.asInt
        val rebootScheduled = json.get("rebootScheduled")?.asBoolean == true
        return SmsRateLimitApplyOutcome(
            maxCount = gotMax,
            intervalMs = gotInt,
            rebootScheduled = rebootScheduled,
        )
    }

    @JvmOverloads
    fun ensureStartedAsync(resetBackoff: Boolean = false) {
        val ctx = appContext ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (isBrokerConnected()) return
        if (!isAutoStartEnabled() || !isPaired() || !hasWriteSecureSettings()) return
        PrivilegedAutoStarter.trigger(ctx, resetBackoff = resetBackoff)
    }

    fun stopBroker() {
        if (appContext != null) {
            PrivilegedAutoStarter.cancel(appContext)
        }
        val oldDirect: IPrivilegedBroker?
        val staleWaiters: List<CountDownLatch>
        synchronized(lock) {
            oldDirect = directBroker
            directBroker = null
            activeLaunchToken = null
            activeApkFingerprint = null
            lastXiaomiSecurityHint = false
            staleWaiters = ArrayList(pendingBinderWaiters.values)
            pendingBinderWaiters.clear()
            prefs()?.edit()
                ?.remove(KEY_ACTIVE_TOKEN)
                ?.remove(KEY_ACTIVE_APK_FINGERPRINT)
                ?.commit()
            notifyBrokerWaitersLocked()
        }
        destroyBrokerAsync(oldDirect)
        for (w in staleWaiters) w.countDown()
        notifyListeners()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    fun pairManuallyAsync(
        host: String,
        port: Int,
        code: String,
        callback: (success: Boolean, message: String) -> Unit,
    ) {
        val trimmedCode = code.trim()
        updatePairingState(
            PairingState.WORKING,
            endpoint = host to port,
            message = "Pairing Wireless debugging on port $port…",
        )
        worker.execute {
            try {
                val p = prefs() ?: error("Unlock the phone first")
                val key = AdbKey(PreferenceAdbKeyStore(p), "simp")
                val hostsToTry = linkedSetOf(host.trim(), "127.0.0.1").filter { it.isNotBlank() }
                var paired = false
                var lastIoError: IOException? = null
                for (candidate in hostsToTry) {
                    try {
                        paired = AdbPairingClient(candidate, port, trimmedCode, key).use { it.start() }
                        if (paired) break
                    } catch (badCode: AdbInvalidPairingCodeException) {
                        // Never retry an invalid 6-digit code against adbd's limited attempt counter.
                        throw badCode
                    } catch (ioe: IOException) {
                        lastIoError = ioe
                    }
                }
                if (!paired && lastIoError != null) {
                    throw lastIoError
                }
                if (paired) {
                    markPaired(true)
                    val started = startBrokerOverWirelessAdbBlocking(manageAdbWifiToggle = hasWriteSecureSettings())
                    val msg = if (started.success) {
                        started.message
                    } else {
                        "Paired Wireless debugging · ${started.message}"
                    }
                    updatePairingState(PairingState.PAIRED, endpoint = null, message = msg)
                    mainPoster(Runnable { callback(true, msg) })
                } else {
                    val msg = "Wireless debugging pairing failed"
                    updatePairingState(PairingState.FAILED, message = msg)
                    mainPoster(Runnable { callback(false, msg) })
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Wireless debugging pairing failed", t)
                val friendly = describePairingError(t, port)
                updatePairingState(PairingState.FAILED, message = friendly)
                mainPoster(Runnable { callback(false, friendly) })
            }
        }
    }

    private fun describePairingError(t: Throwable, port: Int): String = when (t) {
        is AdbInvalidPairingCodeException ->
            "Wrong 6-digit pairing code. Re-open \"Pair device with pairing code\" and try again."
        is AdbKeyException ->
            "Android Keystore error while creating ADB key: ${t.cause?.message ?: t.message}"
        is IOException ->
            "Could not connect to pairing port $port. Keep the \"Pair device with pairing code\" dialog open."
        else -> t.message ?: t.javaClass.simpleName
    }

    @RequiresApi(Build.VERSION_CODES.R)
    fun startViaWirelessAdbAsync(
        explicitPort: Int? = null,
        callback: ((StartOutcome) -> Unit)? = null,
    ) {
        startingBroker = true
        notifyListeners()
        worker.execute {
            val outcome = try {
                startBrokerOverWirelessAdbBlocking(
                    manageAdbWifiToggle = hasWriteSecureSettings(),
                    explicitPort = explicitPort,
                )
            } finally {
                startingBroker = false
                notifyListeners()
            }
            mainPoster(Runnable { callback?.invoke(outcome) })
        }
    }

    fun retrySelfGrantsAsync(callback: ((StartOutcome) -> Unit)? = null) {
        worker.execute {
            val outcome = if (!isBrokerConnected()) {
                StartOutcome(false, message = "Privileged broker is not connected")
            } else {
                val (wss, xiaomiHint) = applyBrokerSelfGrants()
                val granted = hasWriteSecureSettings() || wss
                lastXiaomiSecurityHint = if (granted) false else xiaomiHint
                if (granted) {
                    prefs()?.let { p ->
                        if (!p.contains(KEY_AUTO_START)) p.edit().putBoolean(KEY_AUTO_START, true).apply()
                    }
                }
                val msg = when {
                    granted -> "Privileged broker active · Reboot auto-start ready"
                    xiaomiHint ->
                        "Turn on \"USB debugging (Security settings)\" in Developer options, then tap \"Grant & verify\""
                    else -> "Privileged broker active (WRITE_SECURE_SETTINGS still denied by ROM)"
                }
                lastStatusMessage = msg
                notifyListeners()
                StartOutcome(
                    success = granted,
                    writeSecureSettings = granted,
                    xiaomiSecurityHint = xiaomiHint,
                    message = msg,
                )
            }
            mainPoster(Runnable { callback?.invoke(outcome) })
        }
    }

    /**
     * Serialized Wireless-ADB startup:
     * - Acquires [wirelessAdbStartLock] so auto-start and manual start never race.
     * - Recovers any dangling `adb_wifi_enabled` or failed pre-connect `adb_enabled` toggle left by a prior mid-start process kill.
     * - Persists [KEY_SIMP_TOGGLED_USB_ADB] / [KEY_SIMP_TOGGLED_ADB_WIFI] BEFORE flipping
     *   `adb_enabled` / `adb_wifi_enabled` from `0` to `1`, always restores `adb_wifi_enabled = 0`
     *   in `finally`, and retains `adb_enabled = 1` on bootstrap success (rolling it back to `0` on
     *   failure) so Android `init` keeps `adbd`'s cgroup alive without leaving Wireless debugging on.
     * - Leaves `adb_enabled` untouched if it was already `1`, and intentionally keeps
     *   `adb_allowed_connection_time = 0L` permanently for reboot survival.
     * - Issues a fresh token-scoped waiter on every spawn attempt so retries never leave orphans.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    internal fun startBrokerOverWirelessAdbBlocking(
        manageAdbWifiToggle: Boolean,
        explicitPort: Int? = null,
        discoveryTimeoutMs: Long = 18_000L,
    ): StartOutcome = synchronized(wirelessAdbStartLock) {
        val ctx = appContext ?: return@synchronized StartOutcome(false, message = "Application context unavailable")
        recoverDanglingAdbWifiToggleLocked()

        if (isBrokerConnected()) {
            return@synchronized StartOutcome(
                success = true,
                writeSecureSettings = hasWriteSecureSettings(),
                message = "Privileged broker is already active",
            )
        }
        val p = prefs() ?: return@synchronized StartOutcome(false, message = "Unlock the phone first")
        val key = try {
            AdbKey(PreferenceAdbKeyStore(p), "simp")
        } catch (t: Throwable) {
            return@synchronized StartOutcome(false, message = "ADB key unavailable: ${t.message}")
        }

        val env = androidAdbWifiEnvironment(ctx)
        return@synchronized withManagedAdbToggles(
            env = env,
            prefs = p,
            manageAdbWifiToggle = manageAdbWifiToggle,
            explicitPort = explicitPort,
            discoveryTimeoutMs = discoveryTimeoutMs,
            onError = { t ->
                Log.w(TAG, "startBrokerOverWirelessAdbBlocking failed", t)
                val rawMsg = t.message ?: t.javaClass.simpleName
                val friendly = if (rawMsg.contains("A_CNXN") || rawMsg.contains("AUTH")) {
                    "Wireless debugging pairing expired or revoked. Pair Wireless debugging again."
                } else {
                    "Could not start broker: $rawMsg"
                }
                lastStatusMessage = friendly
                notifyListeners()
                StartOutcome(false, message = friendly)
            },
            keepUsbAdbOnSuccess = { it.success },
        ) { discovery ->
            if (isBrokerConnected()) {
                return@withManagedAdbToggles StartOutcome(
                    success = true,
                    writeSecureSettings = hasWriteSecureSettings(),
                    message = "Privileged broker is already active",
                )
            }
            val endpoint = discovery.endpoint
            if (endpoint == null) {
                val msg = if (discovery.untrustedNetwork) {
                    "Current Wi-Fi network is not authorized for Wireless debugging"
                } else {
                    "Wireless debugging service not found. Connect to Wi-Fi and enable Wireless debugging."
                }
                lastStatusMessage = msg
                notifyListeners()
                return@withManagedAdbToggles StartOutcome(
                    success = false,
                    message = msg,
                    untrustedNetwork = discovery.untrustedNetwork,
                )
            }

            if (isBrokerConnected()) {
                return@withManagedAdbToggles StartOutcome(
                    success = true,
                    writeSecureSettings = hasWriteSecureSettings(),
                    message = "Privileged broker is already active",
                )
            }
            val connected = spawnBrokerAndAwaitConnection(ctx, p, key, endpoint.first, endpoint.second)
            if (!connected) {
                val msg = "Broker process spawned but did not connect"
                lastStatusMessage = msg
                notifyListeners()
                return@withManagedAdbToggles StartOutcome(false, message = msg)
            }

            markPaired(true)
            val grantResult = applyBrokerSelfGrants()
            val wss = hasWriteSecureSettings() || grantResult.first
            lastXiaomiSecurityHint = if (wss) false else grantResult.second
            if (wss && !p.contains(KEY_AUTO_START)) {
                p.edit().putBoolean(KEY_AUTO_START, true).apply()
            }
            val msg = when {
                wss -> "Privileged broker active · Reboot auto-start ready"
                grantResult.second ->
                    "Broker active · Turn on \"USB debugging (Security settings)\" in Developer options for reboot auto-start"
                else -> "Privileged broker active"
            }
            lastStatusMessage = msg
            notifyListeners()
            StartOutcome(
                success = true,
                writeSecureSettings = wss,
                xiaomiSecurityHint = grantResult.second,
                message = msg,
            )
        }
    }

    internal fun <T> withManagedAdbToggles(
        env: AdbWifiEnvironment,
        prefs: SharedPreferences,
        manageAdbWifiToggle: Boolean,
        explicitPort: Int?,
        discoveryTimeoutMs: Long,
        onError: (Throwable) -> T,
        keepUsbAdbOnSuccess: (T) -> Boolean = { true },
        block: (DiscoveryOutcome) -> T,
    ): T {
        val toggledWifiAdbOn = AtomicBoolean(false)
        val toggledUsbAdbOn = AtomicBoolean(false)
        var keepUsbAdbForActiveBroker = false
        return try {
            val discovery = prepareAdbWifiAndDiscoverEndpoint(
                env = env,
                prefs = prefs,
                manageAdbWifiToggle = manageAdbWifiToggle,
                hasWriteSecureSettings = hasWriteSecureSettings(),
                explicitPort = explicitPort,
                discoveryTimeoutMs = discoveryTimeoutMs,
                toggledWifiAdbOn = toggledWifiAdbOn,
                toggledUsbAdbOn = toggledUsbAdbOn,
            )
            val result = block(discovery)
            keepUsbAdbForActiveBroker = keepUsbAdbOnSuccess(result) || isBrokerConnected()
            result
        } catch (t: Throwable) {
            keepUsbAdbForActiveBroker = isBrokerConnected()
            onError(t)
        } finally {
            restoreTemporaryAdbToggles(
                env = env,
                prefs = prefs,
                toggledWifiAdbOn = toggledWifiAdbOn,
                toggledUsbAdbOn = toggledUsbAdbOn,
                hasWriteSecureSettings = hasWriteSecureSettings(),
                keepUsbAdbForActiveBroker = keepUsbAdbForActiveBroker,
            )
        }
    }

    internal fun restoreTemporaryAdbToggles(
        env: AdbWifiEnvironment,
        prefs: SharedPreferences,
        toggledWifiAdbOn: AtomicBoolean,
        toggledUsbAdbOn: AtomicBoolean,
        hasWriteSecureSettings: Boolean,
        keepUsbAdbForActiveBroker: Boolean = false,
    ) {
        if (toggledWifiAdbOn.get()) {
            var restoredWifi = false
            if (hasWriteSecureSettings) {
                try {
                    restoredWifi = env.setAdbWifiEnabled(0)
                } catch (_: Throwable) {
                }
            }
            if (restoredWifi || !hasWriteSecureSettings) {
                try {
                    prefs.edit().putBoolean(KEY_SIMP_TOGGLED_ADB_WIFI, false).commit()
                } catch (_: Throwable) {
                }
            }
        }
        if (toggledUsbAdbOn.get()) {
            if (keepUsbAdbForActiveBroker) {
                // Intentionally retain adb_enabled = 1 for the running broker so Android init does
                // not execute `stop adbd` and SIGKILL SimpBrokerMain's cgroup.
                try {
                    prefs.edit().putBoolean(KEY_SIMP_TOGGLED_USB_ADB, false).commit()
                } catch (_: Throwable) {
                }
            } else {
                var restoredUsb = false
                if (hasWriteSecureSettings) {
                    try {
                        restoredUsb = env.setUsbAdbEnabled(0)
                    } catch (_: Throwable) {
                    }
                }
                if (restoredUsb || !hasWriteSecureSettings) {
                    try {
                        prefs.edit().putBoolean(KEY_SIMP_TOGGLED_USB_ADB, false).commit()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun androidAdbWifiEnvironment(context: Context): AdbWifiEnvironment {
        val cr = context.contentResolver
        return object : AdbWifiEnvironment {
            override fun getAdbWifiEnabled(): Int = Settings.Global.getInt(cr, "adb_wifi_enabled", 0)

            override fun getUsbAdbEnabled(): Int = Settings.Global.getInt(cr, Settings.Global.ADB_ENABLED, 0)

            override fun setUsbAdbEnabled(enabled: Int): Boolean =
                Settings.Global.putInt(cr, Settings.Global.ADB_ENABLED, enabled)

            override fun disableAdbAuthorizationTimeout() {
                // Intentionally keep adb_allowed_connection_time = 0L ("Disable adb authorization
                // timeout") permanently: Android's AdbDebuggingManager otherwise deletes paired
                // Wireless-ADB keys from /data/misc/adb/adb_keys after 7 days without an active
                // connection, which would break hands-free reboot survival.
                Settings.Global.putLong(cr, "adb_allowed_connection_time", 0L)
            }

            override fun setAdbWifiEnabled(enabled: Int): Boolean =
                Settings.Global.putInt(cr, "adb_wifi_enabled", enabled)

            override fun registerObserver(onChanged: () -> Unit): java.io.Closeable {
                val observer = object : ContentObserver(mainHandler) {
                    override fun onChange(selfChange: Boolean) {
                        onChanged()
                    }
                }
                cr.registerContentObserver(Settings.Global.getUriFor("adb_wifi_enabled"), false, observer)
                return java.io.Closeable {
                    try {
                        cr.unregisterContentObserver(observer)
                    } catch (_: Throwable) {
                    }
                }
            }

            override fun startMdns(onEndpointFound: (String, Int) -> Unit): java.io.Closeable {
                val mdns = AdbMdns(context, AdbMdns.TLS_CONNECT, onEndpointFound)
                mdns.start()
                return java.io.Closeable { mdns.stop() }
            }
        }
    }

    private fun enableAdbPrerequisites(
        env: AdbWifiEnvironment,
        prefs: SharedPreferences,
        toggledUsbAdbOn: AtomicBoolean,
    ) {
        if (env.getUsbAdbEnabled() == 0) {
            prefs.edit().putBoolean(KEY_SIMP_TOGGLED_USB_ADB, true).commit()
            toggledUsbAdbOn.set(true)
            val wrote = env.setUsbAdbEnabled(1)
            if (!wrote) {
                toggledUsbAdbOn.set(false)
                prefs.edit().putBoolean(KEY_SIMP_TOGGLED_USB_ADB, false).commit()
            }
        }
        // Kept permanently at 0L so Android does not expire paired Wireless-ADB keys after 7 days idle.
        env.disableAdbAuthorizationTimeout()
    }

    /**
     * Registers the `adb_wifi_enabled` observer BEFORE flipping `adb_wifi_enabled = 1`, immediately
     * verifies whether Android reset `adb_wifi_enabled` back to `0` on an untrusted Wi-Fi network
     * (right after flipping and during early discovery), and always unregisters the observer in `finally`.
     */
    internal fun prepareAdbWifiAndDiscoverEndpoint(
        env: AdbWifiEnvironment,
        prefs: SharedPreferences,
        manageAdbWifiToggle: Boolean,
        hasWriteSecureSettings: Boolean,
        explicitPort: Int?,
        discoveryTimeoutMs: Long,
        toggledWifiAdbOn: AtomicBoolean,
        toggledUsbAdbOn: AtomicBoolean = AtomicBoolean(false),
    ): DiscoveryOutcome {
        val latch = CountDownLatch(1)
        val found = AtomicReference<Pair<String, Int>?>(null)
        val untrustedNetwork = AtomicBoolean(false)
        val expectAdbWifiEnabled = AtomicBoolean(false)

        val observerHandle: java.io.Closeable? = try {
            env.registerObserver {
                if (!expectAdbWifiEnabled.get()) return@registerObserver
                val enabled = try {
                    env.getAdbWifiEnabled()
                } catch (_: Throwable) {
                    1
                }
                if (enabled == 0) {
                    untrustedNetwork.set(true)
                    latch.countDown()
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to register adb_wifi_enabled observer; falling back to poll", t)
            null
        }

        try {
            if (manageAdbWifiToggle && hasWriteSecureSettings) {
                val wasOn = env.getAdbWifiEnabled() != 0
                enableAdbPrerequisites(env, prefs, toggledUsbAdbOn)
                if (wasOn) {
                    expectAdbWifiEnabled.set(true)
                } else {
                    prefs.edit().putBoolean(KEY_SIMP_TOGGLED_ADB_WIFI, true).commit()
                    toggledWifiAdbOn.set(true)
                    val wrote = env.setAdbWifiEnabled(1)
                    if (wrote) {
                        expectAdbWifiEnabled.set(true)
                        if (env.getAdbWifiEnabled() == 0) {
                            untrustedNetwork.set(true)
                            latch.countDown()
                        }
                    }
                }
            } else if (env.getAdbWifiEnabled() != 0) {
                expectAdbWifiEnabled.set(true)
            }

            if (explicitPort != null && explicitPort > 0) {
                return DiscoveryOutcome(
                    endpoint = "127.0.0.1" to explicitPort,
                    untrustedNetwork = false,
                )
            }

            if (untrustedNetwork.get() || (expectAdbWifiEnabled.get() && env.getAdbWifiEnabled() == 0)) {
                untrustedNetwork.set(true)
                return DiscoveryOutcome(
                    endpoint = null,
                    untrustedNetwork = true,
                )
            }

            var mdnsHandle: java.io.Closeable? = null
            try {
                mdnsHandle = env.startMdns { host, port ->
                    if (port > 0 && found.compareAndSet(null, host to port)) {
                        latch.countDown()
                    }
                }
                val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(discoveryTimeoutMs.coerceAtLeast(0L))
                var sliceIndex = 0
                while (found.get() == null && !untrustedNetwork.get()) {
                    if (expectAdbWifiEnabled.get()) {
                        val currentVal = try {
                            env.getAdbWifiEnabled()
                        } catch (_: Throwable) {
                            1
                        }
                        if (currentVal == 0) {
                            untrustedNetwork.set(true)
                            break
                        }
                    }
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
                    if (remainingMs <= 0L) break
                    val pollWindowMs = if (expectAdbWifiEnabled.get() && sliceIndex < 8) 125L else 500L
                    sliceIndex++
                    if (latch.await(minOf(remainingMs, pollWindowMs), TimeUnit.MILLISECONDS)) {
                        break
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                try {
                    mdnsHandle?.close()
                } catch (_: Throwable) {
                }
            }

            val endpoint = found.get()
            return DiscoveryOutcome(
                endpoint = endpoint,
                untrustedNetwork = untrustedNetwork.get() && endpoint == null,
            )
        } finally {
            try {
                observerHandle?.close()
            } catch (_: Throwable) {
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun spawnBrokerAndAwaitConnection(
        context: Context,
        prefs: SharedPreferences,
        key: AdbKey,
        discoveredHost: String,
        port: Int,
    ): Boolean {
        val apkPath = context.applicationInfo.sourceDir
        require(!apkPath.isNullOrBlank()) { "Unexpected APK path: $apkPath" }
        val apkFp = currentApkFingerprint()
        require(apkFp.isNotBlank()) { "Unexpected APK fingerprint" }
        val pkg = context.packageName
        val uid = context.applicationInfo.uid
        val niceName = "$pkg:simp_broker"

        val candidates = linkedSetOf(discoveredHost, "127.0.0.1").filter { it.isNotBlank() }
        var currentToken: String? = null
        var currentWaiter: CountDownLatch? = null
        var spawned = false
        var lastError: Throwable? = null

        try {
            outer@ for (host in candidates) {
                for (attempt in 1..3) {
                    if (isBrokerConnected()) return true
                    if (currentToken != null && currentWaiter != null) {
                        removeWaiter(currentToken, currentWaiter)
                    }
                    // Issue a fresh single-generation token per attempt so any delayed earlier
                    // spawn is immediately rejected with SUPERSEDED and self-terminates.
                    val waiter = CountDownLatch(1)
                    val token = issueNewLaunchToken(prefs, apkFp, waiter)
                    currentToken = token
                    currentWaiter = waiter

                    val shellCmd = buildBrokerShellCommand(
                        apkPath = apkPath,
                        niceName = niceName,
                        ownerPackage = pkg,
                        ownerUid = uid,
                        token = token,
                        apkFingerprint = apkFp,
                    )

                    try {
                        AdbClient(host, port, key).use { client ->
                            client.connect()
                            client.runShellCommand(shellCmd)
                        }
                        spawned = true
                        break@outer
                    } catch (t: Throwable) {
                        lastError = t
                        if (attempt < 3) SystemClock.sleep(350L * attempt)
                    }
                }
            }

            if (!spawned) {
                throw lastError ?: IllegalStateException("Failed to connect to local Wireless-ADB on port $port")
            }

            val waiter = currentWaiter ?: return false
            return waiter.await(8, TimeUnit.SECONDS) && isBrokerConnected()
        } finally {
            if (currentToken != null && currentWaiter != null) {
                removeWaiter(currentToken, currentWaiter)
            }
        }
    }

    private fun applyBrokerSelfGrants(): Pair<Boolean, Boolean> {
        val broker = directBroker ?: return false to false
        return try {
            val raw = broker.grantSelfPermissions()
            val json: JsonObject = JsonParser.parseString(raw).asJsonObject
            val wss = json.get("writeSecureSettings")?.asBoolean == true
            val xiaomiHint = json.get("xiaomiSecurityHint")?.asBoolean == true
            wss to xiaomiHint
        } catch (t: Throwable) {
            Log.w(TAG, "grantSelfPermissions failed", t)
            false to (appContext?.let { SettingsNavigator.requiresXiaomiSecuritySettings(it) } ?: false)
        }
    }

    internal fun issueNewLaunchToken(
        prefs: SharedPreferences,
        apkFingerprint: String = currentApkFingerprint(),
        waiter: CountDownLatch? = null,
    ): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        val hex = toLowerHex(bytes)
        val previous: IPrivilegedBroker?
        synchronized(lock) {
            previous = directBroker
            directBroker = null
            activeLaunchToken = hex
            activeApkFingerprint = apkFingerprint
            if (waiter != null) {
                pendingBinderWaiters[hex] = waiter
            }
            prefs.edit()
                .putString(KEY_ACTIVE_TOKEN, hex)
                .putString(KEY_ACTIVE_APK_FINGERPRINT, apkFingerprint)
                .commit()
        }
        destroyBrokerAsync(previous)
        return hex
    }

    internal fun removeWaiter(token: String, waiter: CountDownLatch) {
        synchronized(lock) {
            if (pendingBinderWaiters[token] === waiter) {
                pendingBinderWaiters.remove(token)
            }
        }
    }

    private fun destroyBrokerAsync(oldBroker: IPrivilegedBroker?) {
        if (oldBroker == null) return
        try {
            destroyExecutor.execute {
                try {
                    oldBroker.destroy()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
            try {
                oldBroker.destroy()
            } catch (_: Throwable) {
            }
        }
    }

    internal fun acceptAuthenticatedBrokerBinder(
        incomingToken: String,
        incomingApkFingerprint: String?,
        binder: IBinder,
    ): TokenCheckResult {
        val currentFp = currentApkFingerprint()
        if (currentFp.isEmpty()) {
            return TokenCheckResult.REJECTED
        }

        if (incomingApkFingerprint.isNullOrEmpty() || !constantTimeEquals(currentFp, incomingApkFingerprint)) {
            synchronized(lock) {
                val storedFp = activeApkFingerprint ?: prefs()?.getString(KEY_ACTIVE_APK_FINGERPRINT, null)
                if (!storedFp.isNullOrEmpty() && !constantTimeEquals(currentFp, storedFp)) {
                    activeLaunchToken = null
                    activeApkFingerprint = null
                    prefs()?.edit()
                        ?.remove(KEY_ACTIVE_TOKEN)
                        ?.remove(KEY_ACTIVE_APK_FINGERPRINT)
                        ?.commit()
                }
            }
            return TokenCheckResult.SUPERSEDED
        }

        val expectedToken: String?
        val existingAlive: Boolean
        synchronized(lock) {
            val storedFp = activeApkFingerprint ?: prefs()?.getString(KEY_ACTIVE_APK_FINGERPRINT, null)?.also {
                activeApkFingerprint = it
            }
            if (!storedFp.isNullOrEmpty() && !constantTimeEquals(currentFp, storedFp)) {
                activeLaunchToken = null
                activeApkFingerprint = null
                prefs()?.edit()
                    ?.remove(KEY_ACTIVE_TOKEN)
                    ?.remove(KEY_ACTIVE_APK_FINGERPRINT)
                    ?.commit()
                return TokenCheckResult.SUPERSEDED
            }

            expectedToken = activeLaunchToken ?: prefs()?.getString(KEY_ACTIVE_TOKEN, null)?.also {
                activeLaunchToken = it
            }
            existingAlive = directBroker?.asBinder()?.pingBinder() == true
        }

        if (expectedToken.isNullOrEmpty()) {
            return if (existingAlive) TokenCheckResult.SUPERSEDED else TokenCheckResult.REJECTED
        }

        if (!constantTimeEquals(expectedToken, incomingToken)) {
            return TokenCheckResult.SUPERSEDED
        }

        val broker = IPrivilegedBroker.Stub.asInterface(binder) ?: return TokenCheckResult.REJECTED
        val previous: IPrivilegedBroker?
        val waiterToWake: CountDownLatch?
        synchronized(lock) {
            val latestToken = activeLaunchToken
            val latestFp = currentApkFingerprint()
            if (latestToken.isNullOrEmpty() ||
                !constantTimeEquals(latestToken, incomingToken) ||
                !constantTimeEquals(latestFp, incomingApkFingerprint)
            ) {
                return TokenCheckResult.SUPERSEDED
            }
            previous = directBroker
            directBroker = broker
            activeApkFingerprint = currentFp
            lastShizukuBindError = null
            waiterToWake = pendingBinderWaiters.remove(incomingToken)
            notifyBrokerWaitersLocked()
        }

        if (previous != null && previous.asBinder() !== binder) {
            destroyBrokerAsync(previous)
        }

        try {
            binder.linkToDeath({
                val cleared: Boolean
                synchronized(lock) {
                    if (directBroker?.asBinder() === binder) {
                        directBroker = null
                        cleared = true
                    } else {
                        cleared = false
                    }
                }
                if (cleared) {
                    notifyListeners()
                }
            }, 0)
        } catch (_: Throwable) {
            synchronized(lock) {
                if (directBroker?.asBinder() === binder) directBroker = null
            }
            return TokenCheckResult.REJECTED
        }

        waiterToWake?.countDown()
        notifyListeners()
        return TokenCheckResult.ACCEPTED
    }

    private fun onShizukuBindTimeout() {
        val timedOut: Boolean
        synchronized(lock) {
            if (!shizukuBinding) return
            shizukuBinding = false
            shizukuRetryAfterMs = SystemClock.elapsedRealtime() + 15_000L
            lastShizukuBindError = "Privileged broker did not start. Open Privileged access setup in SIMP"
            timedOut = true
        }
        if (timedOut) {
            unbindShizukuFallbackQuietly()
            notifyListeners()
        }
    }

    private fun unbindShizukuFallbackQuietly() {
        val args: Shizuku.UserServiceArgs?
        synchronized(lock) {
            args = shizukuArgs
            shizukuArgs = null
        }
        if (args != null) {
            try {
                if (Shizuku.pingBinder()) {
                    Shizuku.unbindUserService(args, shizukuConnection, true)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun bindShizukuFallbackIfNeeded() {
        val ctx = appContext ?: return
        mainPoster(Runnable {
            val now = SystemClock.elapsedRealtime()
            synchronized(lock) {
                if (shizukuBinding ||
                    shizukuFallbackBroker?.asBinder()?.pingBinder() == true ||
                    now < shizukuRetryAfterMs ||
                    !isExternalShizukuAllowed()
                ) {
                    return@Runnable
                }
                shizukuBinding = true
                shizukuRetryAfterMs = now + 15_000L
            }
            val args = Shizuku.UserServiceArgs(
                ComponentName(ctx.packageName, PrivilegedBroker::class.java.name),
            )
                .daemon(false)
                .processNameSuffix("simp_priv_shizuku")
                .debuggable(false)
                .version(2)
            synchronized(lock) {
                shizukuArgs = args
            }
            mainHandler?.postDelayed(shizukuBindTimeout, 35_000L)
            try {
                Shizuku.bindUserService(args, shizukuConnection)
            } catch (t: Throwable) {
                mainHandler?.removeCallbacks(shizukuBindTimeout)
                Log.w(TAG, "External Shizuku fallback bind failed", t)
                synchronized(lock) {
                    shizukuBinding = false
                    shizukuRetryAfterMs = SystemClock.elapsedRealtime() + 15_000L
                    lastShizukuBindError = "Unable to start the privileged broker. Open Privileged access setup in SIMP"
                }
                unbindShizukuFallbackQuietly()
                notifyListeners()
            }
        })
    }

    companion object {
        private const val TAG = "SIMP-PrivRuntime"
        internal const val PREFS_NAME = "simp_privileged"
        internal const val KEY_PAIRED = "paired"
        internal const val KEY_AUTO_START = "auto_start"
        internal const val KEY_ACTIVE_TOKEN = "active_launch_token"
        internal const val KEY_ACTIVE_APK_FINGERPRINT = "active_apk_fingerprint"
        internal const val KEY_SIMP_TOGGLED_ADB_WIFI = "simp_toggled_adb_wifi"
        internal const val KEY_SIMP_TOGGLED_USB_ADB = "simp_toggled_usb_adb"

        internal fun shellSingleQuote(value: String): String {
            require(!value.contains('\u0000')) { "Shell argument must not contain NUL" }
            return "'${value.replace("'", "'\\''")}'"
        }

        /**
         * Builds the detached shell command executed over `adbd`'s `shell:` PTY service:
         * - `trap '' HUP` ignores `SIGHUP` before forking so PTY teardown cannot race the child.
         * - `cd /` detaches working directory.
         * - `setsid` creates a new session with no controlling terminal (falling back to `nohup`
         *   on minimal toybox images without `setsid`, and `SimpBrokerMain.main` also calls
         *   `Os.setsid()` / `Os.chdir("/")`).
         * - `</dev/null >/dev/null 2>&1` detaches all stdio descriptors immediately on the
         *   background subshell so `adbd` closes the shell channel right after `SIMP_BROKER_SPAWNED`.
         */
        internal fun buildBrokerShellCommand(
            apkPath: String,
            niceName: String,
            ownerPackage: String,
            ownerUid: Int,
            token: String,
            apkFingerprint: String,
        ): String {
            require(apkPath.isNotBlank()) { "APK path must not be blank" }
            require(niceName.isNotBlank()) { "Process niceName must not be blank" }
            require(ownerPackage.isNotBlank()) { "Owner package must not be blank" }
            require(ownerUid > 0) { "Invalid ownerUid: $ownerUid" }
            require(token.isNotBlank()) { "Launch token must not be blank" }
            require(apkFingerprint.isNotBlank()) { "APK fingerprint must not be blank" }

            val quotedApk = shellSingleQuote(apkPath)
            val quotedNice = shellSingleQuote(niceName)
            val quotedPkg = shellSingleQuote(ownerPackage)
            val quotedToken = shellSingleQuote(token)
            val quotedFp = shellSingleQuote(apkFingerprint)

            val appProcessCmd =
                "/system/bin/app_process /system/bin " +
                    "--nice-name=$quotedNice com.anytech.simp.privileged.SimpBrokerMain " +
                    "--package=$quotedPkg --uid=$ownerUid --token=$quotedToken " +
                    "--apk-fingerprint=$quotedFp"

            return "trap '' HUP; " +
                "(cd / && export CLASSPATH=$quotedApk && " +
                "if command -v setsid >/dev/null 2>&1; then " +
                "exec setsid $appProcessCmd; " +
                "elif command -v nohup >/dev/null 2>&1; then " +
                "exec nohup $appProcessCmd; " +
                "else " +
                "exec $appProcessCmd; " +
                "fi) </dev/null >/dev/null 2>&1 & " +
                "echo SIMP_BROKER_SPAWNED"
        }

        internal fun constantTimeEquals(a: String, b: String): Boolean = MessageDigest.isEqual(
            a.toByteArray(StandardCharsets.UTF_8),
            b.toByteArray(StandardCharsets.UTF_8),
        )

        internal fun computeApkFingerprint(
            sourceDir: String?,
            lastUpdateTime: Long,
            longVersionCode: Long,
        ): String {
            val raw = "${sourceDir.orEmpty()}|$lastUpdateTime|$longVersionCode"
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(raw.toByteArray(StandardCharsets.UTF_8))
            return toLowerHex(digest)
        }

        @Suppress("DEPRECATION")
        private fun readInstalledApkFingerprint(context: Context): String {
            val sourceDir = context.applicationInfo?.sourceDir.orEmpty()
            val pkgInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode
            } else {
                pkgInfo.versionCode.toLong()
            }
            return computeApkFingerprint(sourceDir, pkgInfo.lastUpdateTime, versionCode)
        }

        private fun toLowerHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
            for (b in bytes) {
                val v = b.toInt() and 0xff
                append(HEX_DIGITS[v ushr 4])
                append(HEX_DIGITS[v and 0x0f])
            }
        }

        private const val HEX_DIGITS = "0123456789abcdef"

        @Volatile
        private var singleton: PrivilegedRuntime? = null

        @JvmStatic
        fun get(context: Context): PrivilegedRuntime = singleton ?: synchronized(this) {
            singleton ?: PrivilegedRuntime(context.applicationContext).also { singleton = it }
        }
    }
}
