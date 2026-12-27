package com.anytech.simp.providers.signals

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.google.gson.JsonObject
import com.anytech.simp.core.GatewayRuntime
import com.anytech.simp.core.SetupAlerts
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Manages local consent, system signal listeners, periodic change detection, and signals commands. */
class SignalsEngine internal constructor(private val deps: Dependencies) {
    internal class Dependencies(
        val getEnabled: () -> Boolean,
        val setEnabled: (Boolean) -> Unit,
        val hasPhoneState: () -> Boolean,
        val hasPhonePermissions: () -> Boolean,
        val hasCallLogPermission: () -> Boolean,
        val hasSmsLogPermission: () -> Boolean,
        val collectSnapshot: () -> JsonObject,
        val readCallLog: (LogQuery.CallLogQuery) -> JsonObject,
        val readSmsLog: (LogQuery.SmsLogQuery) -> JsonObject,
        val elapsedRealtimeMs: () -> Long,
        val registerSystemListeners: (onSignalChanged: () -> Unit) -> () -> Unit,
        val showPermissionAlert: () -> Unit,
        val clearPermissionAlert: () -> Unit,
        val emitEvent: (GatewayRuntime?, String, JsonObject) -> Unit,
        val worker: Executor,
        val postMain: (Runnable) -> Unit,
        val postMainDelayed: (Runnable, Long) -> Unit,
        val removeMainCallbacks: (Runnable) -> Unit,
    )

    companion object {
        private const val PREFS_NAME = "simp_signals"
        private const val KEY_ENABLED = "enabled"
        private const val ALERT_KEY = "signals.permissions"
        internal const val PERIODIC_REFRESH_MS = 30_000L

        @Volatile
        private var singleton: SignalsEngine? = null

        @JvmStatic
        fun get(context: Context): SignalsEngine =
            singleton ?: synchronized(this) {
                singleton ?: SignalsEngine(androidDependencies(context.applicationContext)).also { singleton = it }
            }

        private fun androidDependencies(context: Context): Dependencies {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val main = Handler(Looper.getMainLooper())
            val worker = Executors.newSingleThreadExecutor()
            return Dependencies(
                getEnabled = { prefs.getBoolean(KEY_ENABLED, false) },
                setEnabled = { value -> prefs.edit().putBoolean(KEY_ENABLED, value).apply() },
                hasPhoneState = { SignalsSetup.hasPhoneState(context) },
                hasPhonePermissions = { SignalsSetup.hasPhonePermissions(context) },
                hasCallLogPermission = { SignalsSetup.hasCallLogPermission(context) },
                hasSmsLogPermission = { SignalsSetup.hasSmsLogPermission(context) },
                collectSnapshot = { SignalsCollector.collect(context) },
                readCallLog = { query -> CallLogReader.read(context, query) },
                readSmsLog = { query -> SmsLogReader.read(context, query) },
                elapsedRealtimeMs = { SystemClock.elapsedRealtime() },
                registerSystemListeners = { onChanged -> registerAndroidListeners(context, onChanged) },
                showPermissionAlert = {
                    SetupAlerts.show(
                        context,
                        SetupAlerts.Alert(
                            ALERT_KEY,
                            "Allow phone status for SIMP",
                            "Grant phone access to report SIM, carrier and signal status.",
                            "Open setup",
                            Intent(context, SignalsSettingsActivity::class.java),
                        ),
                    )
                },
                clearPermissionAlert = { SetupAlerts.clear(context, ALERT_KEY) },
                emitEvent = { host, type, data -> host?.event(type, data) },
                worker = worker,
                postMain = { r -> main.post(r) },
                postMainDelayed = { r, delayMs -> main.postDelayed(r, delayMs) },
                removeMainCallbacks = { r -> main.removeCallbacks(r) },
            )
        }

        private fun registerAndroidListeners(context: Context, onChanged: () -> Unit): () -> Unit {
            val batteryReceiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    onChanged()
                }
            }
            val networkCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { onChanged() }
                override fun onLost(network: Network) { onChanged() }
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) { onChanged() }
            }

            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_BATTERY_CHANGED)
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            }
            val receiverRegistered = try {
                ContextCompat.registerReceiver(context, batteryReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
                true
            } catch (_: Exception) {
                false
            }

            val networkRegistered = try {
                val cm = context.getSystemService(ConnectivityManager::class.java)
                if (cm != null) {
                    cm.registerDefaultNetworkCallback(networkCallback)
                    true
                } else {
                    false
                }
            } catch (_: Exception) {
                false
            }

            return {
                if (receiverRegistered) {
                    try { context.unregisterReceiver(batteryReceiver) } catch (_: Exception) {}
                }
                if (networkRegistered) {
                    try { context.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(networkCallback) } catch (_: Exception) {}
                }
            }
        }
    }

    private val lock = Any()
    private val detector = SignalsChangeDetector()
    private val checkQueued = AtomicBoolean(false)
    private val cacheRefreshQueued = AtomicBoolean(false)

    @Volatile
    private var cachedSnapshot: JsonObject? = null

    @Volatile
    private var cachedSnapshotAtMs: Long = Long.MIN_VALUE

    @Volatile
    private var host: GatewayRuntime? = null

    @Volatile
    private var running = false

    @Volatile
    private var granted = false

    private var unregisterListeners: (() -> Unit)? = null

    internal val periodicRefresh: Runnable = object : Runnable {
        override fun run() {
            val shouldCheck = synchronized(lock) {
                if (!running || !enabled()) {
                    false
                } else {
                    deps.postMainDelayed(this, PERIODIC_REFRESH_MS)
                    true
                }
            }
            if (shouldCheck) scheduleCheck()
        }
    }

    fun start(host: GatewayRuntime?) {
        this.host = host
        synchronized(lock) {
            running = true
            updateRegistrationLocked()
        }
        updateSetupAlert()
        if (enabled()) scheduleCheck()
    }

    fun enabled(): Boolean = deps.getEnabled()

    fun setEnabled(value: Boolean) {
        deps.setEnabled(value)
        synchronized(lock) {
            if (!value) {
                detector.reset()
                cachedSnapshot = null
                cachedSnapshotAtMs = Long.MIN_VALUE
            }
            updateRegistrationLocked()
        }
        updateSetupAlert()
        if (value) {
            if (running) scheduleCheck() else scheduleCacheRefreshAsync()
        }
    }

    fun grants(granted: Boolean) {
        val becameGranted: Boolean
        synchronized(lock) {
            becameGranted = !this.granted && granted
            this.granted = granted
            if (!granted || becameGranted) detector.reset()
        }
        if (becameGranted && running && enabled()) {
            scheduleCheck()
        }
    }

    fun refreshNow() {
        updateSetupAlert()
        if (running && enabled()) scheduleCheck()
    }

    /** Collects a live snapshot on the background worker and delivers it (or `null` on failure) on the main thread. */
    fun snapshotAsync(callback: (JsonObject?) -> Unit) {
        deps.worker.execute {
            val snap = try {
                deps.collectSnapshot().also { recordCachedSnapshot(it) }
            } catch (_: Exception) {
                null
            }
            deps.postMain(Runnable { callback(snap) })
        }
    }

    fun execute(type: String, params: JsonObject): JsonObject {
        check(granted && enabled()) { "Enable signals locally and grant signals on the server" }
        return when (type) {
            "signals.status" -> {
                LogQuery.validateStatusParams(params)
                deps.collectSnapshot().also { recordCachedSnapshot(it) }
            }
            "signals.call_log" -> {
                val query = LogQuery.parseCallLogQuery(params)
                deps.readCallLog(query)
            }
            "signals.sms_log" -> {
                val query = LogQuery.parseSmsLogQuery(params)
                deps.readSmsLog(query)
            }
            else -> throw IllegalArgumentException("Unknown signals command: $type")
        }
    }

    fun health(): JsonObject {
        val isEnabled = enabled()
        if (!isEnabled) {
            return JsonObject().apply {
                addProperty("enabled", false)
                addProperty("status", "disabled")
                add(
                    "permissions",
                    JsonObject().apply {
                        addProperty("phoneState", deps.hasPhoneState())
                        addProperty("callLog", deps.hasCallLogPermission())
                        addProperty("smsLog", deps.hasSmsLogPermission())
                    },
                )
            }
        }
        val nowMs = try { deps.elapsedRealtimeMs() } catch (_: Exception) { 0L }
        if (cachedSnapshot == null || nowMs - cachedSnapshotAtMs >= 20_000L) {
            if (running) scheduleCheck() else scheduleCacheRefreshAsync()
        }
        val hasPhonePerm = deps.hasPhoneState()
        val hasCallLogPerm = deps.hasCallLogPermission()
        val hasSmsLogPerm = deps.hasSmsLogPermission()
        val snap = cachedSnapshot ?: JsonObject()
        val status = when {
            !granted -> "waiting_for_grant"
            !hasPhonePerm -> "needs_phone_permission"
            else -> "ready"
        }
        return StatusModels.buildCompactHealth(true, status, snap).apply {
            add(
                "permissions",
                JsonObject().apply {
                    addProperty("phoneState", hasPhonePerm)
                    addProperty("callLog", hasCallLogPerm)
                    addProperty("smsLog", hasSmsLogPerm)
                },
            )
        }
    }

    fun stop() {
        synchronized(lock) {
            running = false
            granted = false
            cachedSnapshot = null
            cachedSnapshotAtMs = Long.MIN_VALUE
            detector.reset()
            updateRegistrationLocked()
        }
        deps.clearPermissionAlert()
    }

    private fun updateRegistrationLocked() {
        val active = running && enabled()
        if (active) {
            if (unregisterListeners == null) {
                unregisterListeners = deps.registerSystemListeners { scheduleCheck() }
            }
            deps.removeMainCallbacks(periodicRefresh)
            deps.postMainDelayed(periodicRefresh, PERIODIC_REFRESH_MS)
        } else {
            deps.removeMainCallbacks(periodicRefresh)
            unregisterListeners?.invoke()
            unregisterListeners = null
        }
    }

    private fun updateSetupAlert() {
        if (running && enabled() && !deps.hasPhonePermissions()) {
            deps.showPermissionAlert()
        } else {
            deps.clearPermissionAlert()
        }
    }

    private fun scheduleCheck() {
        if (!running || !enabled()) return
        if (checkQueued.compareAndSet(false, true)) {
            deps.worker.execute {
                checkQueued.set(false)
                try {
                    checkAndEmit()
                } catch (_: Exception) {
                    // Never crash background signal polling.
                }
            }
        }
    }

    private fun recordCachedSnapshot(snap: JsonObject) {
        if (!enabled()) return
        cachedSnapshot = snap
        cachedSnapshotAtMs = try { deps.elapsedRealtimeMs() } catch (_: Exception) { 0L }
    }

    private fun scheduleCacheRefreshAsync() {
        if (!enabled()) return
        if (cacheRefreshQueued.compareAndSet(false, true)) {
            deps.worker.execute {
                cacheRefreshQueued.set(false)
                if (!enabled()) return@execute
                try {
                    recordCachedSnapshot(deps.collectSnapshot())
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun checkAndEmit() {
        updateSetupAlert()
        if (!running || !enabled()) return
        val snap = deps.collectSnapshot()
        recordCachedSnapshot(snap)
        if (!granted) return
        val summary = SignalsChangeDetector.SnapshotSummary.fromSnapshot(snap)
        val nowMs = deps.elapsedRealtimeMs()
        val reason = synchronized(lock) {
            if (!running || !enabled() || !granted) null else detector.checkAndRecord(nowMs, summary)
        }
        if (reason != null) {
            val eventData = StatusModels.buildStatusEvent(snap, reason)
            deps.emitEvent(host, "signals.status", eventData)
        }
    }
}
