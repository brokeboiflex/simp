package com.anytech.simp.providers.sms

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import com.anytech.simp.privileged.PrivilegedBroker
import com.anytech.simp.privileged.PrivilegedRuntime
import com.anytech.simp.privileged.PrivilegedSetupActivity
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import java.math.BigDecimal
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Manages Android's outgoing SMS confirmation thresholds (`Settings.Global`:
 * `sms_outgoing_check_max_count` and `sms_outgoing_check_interval_ms`), tracks
 * whether `com.android.phone` (`SmsUsageMonitor`) needs a reboot to reload modified
 * thresholds on the current `BOOT_COUNT`, and enforces explicit local consent for
 * remote `sms.unseal` commands.
 *
 * Concurrency: [stateLock] protects only fast preference/baseline metadata and is
 * never held across [Environment.applySettings] or [Environment.scheduleRebootOnly],
 * so UI `status()` and heartbeat `populateHealth()` reads never block on Binder/ADB IPC.
 * Mutations serialize independently on [applyLock] (lock order: `applyLock` -> `stateLock`).
 */
class SmsRateLimitManager internal constructor(
    private val env: Environment,
    private val store: StateStore,
) {
    interface Environment {
        fun readMaxCount(): Int?
        fun readIntervalMs(): Int?
        fun currentBootId(): Long
        fun hasWriteSecureSettings(): Boolean
        fun isPrivilegedReady(): Boolean
        fun applySettings(
            enabled: Boolean,
            maxCount: Int,
            intervalMs: Int,
            scheduleReboot: Boolean,
        ): PrivilegedRuntime.SmsRateLimitApplyOutcome

        fun scheduleRebootOnly(): Boolean
    }

    interface StateStore {
        var remoteUnsealAllowed: Boolean
        var remoteRebootAllowed: Boolean
        fun readBootBaseline(): BootBaseline?
        fun writeBootBaseline(baseline: BootBaseline)
    }

    data class BootBaseline(
        val bootId: Long,
        val maxCount: Int?,
        val intervalMs: Int?,
    )

    data class Status(
        val unsealed: Boolean,
        val maxCount: Int?,
        val intervalMs: Int?,
        val rebootRequired: Boolean,
        val remoteUnsealAllowed: Boolean,
        val remoteRebootAllowed: Boolean,
        val privilegedReady: Boolean,
        val writeSecureSettings: Boolean,
    ) {
        val canModifyOnDevice: Boolean
            get() = writeSecureSettings || privilegedReady
    }

    private val stateLock = Any()
    private val applyLock = Any()
    private val listeners = CopyOnWriteArraySet<Runnable>()

    fun addListener(listener: Runnable) {
        listeners.add(listener)
    }

    fun removeListener(listener: Runnable) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        if (listeners.isEmpty()) return
        val dispatch = Runnable {
            for (l in listeners) {
                try {
                    l.run()
                } catch (_: Throwable) {
                }
            }
        }
        val looper = try {
            Looper.getMainLooper()
        } catch (_: Throwable) {
            null
        }
        if (looper != null) {
            Handler(looper).post(dispatch)
        } else {
            dispatch.run()
        }
    }

    /**
     * Records the `Settings.Global` outgoing SMS thresholds observed on the current boot if not
     * already captured for [Environment.currentBootId], so subsequent mutations accurately report
     * whether `com.android.phone` still holds pre-change values in memory.
     */
    fun recordBootBaselineIfNeeded(): BootBaseline {
        val bootId = env.currentBootId()
        synchronized(stateLock) {
            val existing = store.readBootBaseline()
            if (existing != null && existing.bootId == bootId) {
                return existing
            }
        }
        val observedMax = env.readMaxCount()
        val observedInterval = env.readIntervalMs()
        return synchronized(stateLock) {
            val existing = store.readBootBaseline()
            if (existing != null && existing.bootId == bootId) {
                existing
            } else {
                BootBaseline(
                    bootId = bootId,
                    maxCount = observedMax,
                    intervalMs = observedInterval,
                ).also { store.writeBootBaseline(it) }
            }
        }
    }

    fun isRemoteUnsealAllowed(): Boolean = synchronized(stateLock) {
        store.remoteUnsealAllowed
    }

    fun setRemoteUnsealAllowed(allowed: Boolean) {
        synchronized(stateLock) {
            store.remoteUnsealAllowed = allowed
            if (!allowed) {
                store.remoteRebootAllowed = false
            }
        }
        notifyListeners()
    }

    fun isRemoteRebootAllowed(): Boolean = synchronized(stateLock) {
        store.remoteUnsealAllowed && store.remoteRebootAllowed
    }

    fun setRemoteRebootAllowed(allowed: Boolean) {
        synchronized(stateLock) {
            store.remoteRebootAllowed = allowed && store.remoteUnsealAllowed
        }
        notifyListeners()
    }

    fun status(): Status {
        val baseline = recordBootBaselineIfNeeded()
        val currentMax = env.readMaxCount()
        val currentInterval = env.readIntervalMs()
        val unsealed = currentMax != null && currentMax > STOCK_DEFAULT_MAX_COUNT
        val rebootRequired = currentMax != baseline.maxCount || currentInterval != baseline.intervalMs
        val remoteUnseal: Boolean
        val remoteReboot: Boolean
        synchronized(stateLock) {
            remoteUnseal = store.remoteUnsealAllowed
            remoteReboot = remoteUnseal && store.remoteRebootAllowed
        }
        return Status(
            unsealed = unsealed,
            maxCount = currentMax,
            intervalMs = currentInterval,
            rebootRequired = rebootRequired,
            remoteUnsealAllowed = remoteUnseal,
            remoteRebootAllowed = remoteReboot,
            privilegedReady = env.isPrivilegedReady(),
            writeSecureSettings = env.hasWriteSecureSettings(),
        )
    }

    fun populateHealth(target: JsonObject) {
        val s = status()
        target.addProperty("rateLimitUnsealed", s.unsealed)
        if (s.maxCount != null) {
            target.addProperty("outgoingCheckMaxCount", s.maxCount)
        } else {
            target.add("outgoingCheckMaxCount", JsonNull.INSTANCE)
        }
        if (s.intervalMs != null) {
            target.addProperty("outgoingCheckIntervalMs", s.intervalMs)
        } else {
            target.add("outgoingCheckIntervalMs", JsonNull.INSTANCE)
        }
        target.addProperty("rateLimitRebootRequired", s.rebootRequired)
        target.addProperty("remoteUnsealAllowed", s.remoteUnsealAllowed)
        target.addProperty("remoteRebootAllowed", s.remoteRebootAllowed)
        target.addProperty("privilegedReady", s.privilegedReady)
        target.addProperty("writeSecureSettings", s.writeSecureSettings)
    }

    /** Direct on-device action initiated by the user in [SmsSettingsActivity]. */
    fun applyOnDevice(
        enabled: Boolean,
        maxCount: Int = UNSEAL_DEFAULT_MAX_COUNT,
        intervalMs: Int = UNSEAL_DEFAULT_INTERVAL_MS,
        scheduleReboot: Boolean = false,
    ): JsonObject {
        if (enabled) {
            require(maxCount >= 1) { "Invalid maxCount" }
            require(intervalMs in 1..MAX_INTERVAL_MS) { "Invalid intervalMs" }
        }
        val result = synchronized(applyLock) {
            recordBootBaselineIfNeeded()
            val outcome = env.applySettings(enabled, maxCount, intervalMs, scheduleReboot)
            buildResultJson(status(), outcome.rebootScheduled)
        }
        notifyListeners()
        return result
    }

    /** Schedules a pure `uid 2000` device reboot without modifying `Settings.Global`. */
    fun scheduleRebootOnDevice(): JsonObject {
        val result = synchronized(applyLock) {
            recordBootBaselineIfNeeded()
            val scheduled = env.scheduleRebootOnly()
            buildResultJson(status(), scheduled)
        }
        notifyListeners()
        return result
    }

    /** Executes a remote `sms.unseal` command after validating parameters, grant/abort state, and local consent. */
    @JvmOverloads
    fun executeRemote(params: JsonObject?, abortCheck: Runnable? = null): JsonObject {
        val p = params ?: JsonObject()
        for ((key, value) in p.entrySet()) {
            if (key !in ALLOWED_PARAM_KEYS) {
                throw IllegalArgumentException("Unknown sms.unseal parameter: $key")
            }
            if (value == null || value.isJsonNull) {
                throw IllegalArgumentException("Invalid $key")
            }
        }

        val enabled = if (p.has("enabled")) parseStrictBoolean(p.get("enabled"), "enabled") else true
        val hasMax = p.has("maxCount")
        val hasInterval = p.has("intervalMs")
        if (!enabled && (hasMax || hasInterval)) {
            throw IllegalArgumentException("maxCount and intervalMs must be omitted when enabled is false")
        }

        val maxCount = if (hasMax) {
            parseStrictIntInRange(p.get("maxCount"), "maxCount", 1, Int.MAX_VALUE)
        } else {
            UNSEAL_DEFAULT_MAX_COUNT
        }
        val intervalMs = if (hasInterval) {
            parseStrictIntInRange(p.get("intervalMs"), "intervalMs", 1, MAX_INTERVAL_MS)
        } else {
            UNSEAL_DEFAULT_INTERVAL_MS
        }
        val reboot = if (p.has("reboot")) parseStrictBoolean(p.get("reboot"), "reboot") else false

        abortCheck?.run()
        enforceLocalConsent(reboot)

        val result = synchronized(applyLock) {
            abortCheck?.run()
            enforceLocalConsent(reboot)
            recordBootBaselineIfNeeded()
            val outcome = env.applySettings(enabled, maxCount, intervalMs, reboot)
            buildResultJson(status(), outcome.rebootScheduled)
        }
        notifyListeners()
        return result
    }

    private fun enforceLocalConsent(reboot: Boolean) = synchronized(stateLock) {
        if (!store.remoteUnsealAllowed) {
            throw IllegalStateException(
                "Remote SMS limit changes are disabled on this phone (enable in SIMP -> SMS rate limit)",
            )
        }
        if (reboot && !store.remoteRebootAllowed) {
            throw IllegalStateException(
                "Remote reboot for SMS limit changes is disabled on this phone (enable in SIMP -> SMS rate limit)",
            )
        }
    }

    private fun buildResultJson(current: Status, rebootScheduled: Boolean): JsonObject =
        JsonObject().apply {
            addProperty("unsealed", current.unsealed)
            if (current.maxCount != null) {
                addProperty("maxCount", current.maxCount)
            } else {
                add("maxCount", JsonNull.INSTANCE)
            }
            if (current.intervalMs != null) {
                addProperty("intervalMs", current.intervalMs)
            } else {
                add("intervalMs", JsonNull.INSTANCE)
            }
            addProperty("rebootRequired", current.rebootRequired || rebootScheduled)
            addProperty("rebootScheduled", rebootScheduled)
        }

    companion object {
        const val STOCK_DEFAULT_MAX_COUNT = 30
        const val STOCK_DEFAULT_INTERVAL_MS = 1_800_000
        const val UNSEAL_DEFAULT_MAX_COUNT = 999_999
        const val UNSEAL_DEFAULT_INTERVAL_MS = 1
        const val MAX_INTERVAL_MS = 86_400_000

        private const val PREFS_NAME = "simp_sms_rate_limit"
        private const val KEY_REMOTE_UNSEAL_ALLOWED = "remote_unseal_allowed"
        private const val KEY_REMOTE_REBOOT_ALLOWED = "remote_reboot_allowed"
        private const val KEY_BOOT_ID = "boot_baseline_id"
        private const val KEY_BOOT_HAS_MAX = "boot_baseline_has_max"
        private const val KEY_BOOT_MAX = "boot_baseline_max"
        private const val KEY_BOOT_HAS_INTERVAL = "boot_baseline_has_interval"
        private const val KEY_BOOT_INTERVAL = "boot_baseline_interval"

        private val ALLOWED_PARAM_KEYS = setOf("enabled", "maxCount", "intervalMs", "reboot")

        @JvmStatic
        fun formatStatusTitle(s: Status): String {
            val hasCustomOverrides = s.maxCount != null || s.intervalMs != null
            return when {
                s.unsealed && !s.rebootRequired -> "Unsealed \u00B7 Active"
                s.unsealed && s.rebootRequired -> "Unsealed \u00B7 Reboot required"
                hasCustomOverrides && !s.rebootRequired -> "Custom limit \u00B7 Active"
                hasCustomOverrides && s.rebootRequired -> "Custom limit \u00B7 Reboot required"
                s.rebootRequired -> "Defaults restored \u00B7 Reboot required"
                else -> "Android default (30 SMS / 30 min)"
            }
        }

        private fun parseStrictBoolean(el: JsonElement, name: String): Boolean {
            if (!el.isJsonPrimitive || !el.asJsonPrimitive.isBoolean) {
                throw IllegalArgumentException("Invalid $name")
            }
            return el.asBoolean
        }

        private fun parseStrictIntInRange(el: JsonElement, name: String, min: Int, max: Int): Int {
            if (!el.isJsonPrimitive || !el.asJsonPrimitive.isNumber) {
                throw IllegalArgumentException("Invalid $name")
            }
            val dec: BigDecimal = try {
                el.asBigDecimal
            } catch (_: Throwable) {
                throw IllegalArgumentException("Invalid $name")
            }
            val exact: Int = try {
                dec.intValueExact()
            } catch (_: ArithmeticException) {
                throw IllegalArgumentException("Invalid $name")
            }
            if (exact < min || exact > max) {
                throw IllegalArgumentException("Invalid $name")
            }
            return exact
        }

        @JvmStatic
        fun openPrivilegedSetupIntent(context: Context): Intent =
            Intent(context, PrivilegedSetupActivity::class.java)

        @Volatile
        private var singleton: SmsRateLimitManager? = null

        @JvmStatic
        fun get(context: Context): SmsRateLimitManager = singleton ?: synchronized(this) {
            singleton ?: createAndroid(context.applicationContext ?: context).also { singleton = it }
        }

        private fun createAndroid(appCtx: Context): SmsRateLimitManager {
            val priv = PrivilegedRuntime.get(appCtx)
            val env = object : Environment {
                override fun readMaxCount(): Int? =
                    readGlobalInt(appCtx, PrivilegedBroker.GLOBAL_SMS_OUTGOING_CHECK_MAX_COUNT)

                override fun readIntervalMs(): Int? =
                    readGlobalInt(appCtx, PrivilegedBroker.GLOBAL_SMS_OUTGOING_CHECK_INTERVAL_MS)

                override fun currentBootId(): Long {
                    try {
                        val bootCount = Settings.Global.getInt(
                            appCtx.contentResolver,
                            Settings.Global.BOOT_COUNT,
                        )
                        if (bootCount >= 0) return bootCount.toLong()
                    } catch (_: Throwable) {
                    }
                    return (System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 5_000L
                }

                override fun hasWriteSecureSettings(): Boolean = priv.hasWriteSecureSettings()
                override fun isPrivilegedReady(): Boolean = priv.isReady()

                override fun applySettings(
                    enabled: Boolean,
                    maxCount: Int,
                    intervalMs: Int,
                    scheduleReboot: Boolean,
                ): PrivilegedRuntime.SmsRateLimitApplyOutcome =
                    priv.configureSmsRateLimit(enabled, maxCount, intervalMs, scheduleReboot)

                override fun scheduleRebootOnly(): Boolean = priv.scheduleReboot()
            }

            val store = object : StateStore {
                private fun prefs() = try {
                    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                } catch (_: Throwable) {
                    null
                }

                override var remoteUnsealAllowed: Boolean
                    get() = prefs()?.getBoolean(KEY_REMOTE_UNSEAL_ALLOWED, false) ?: false
                    set(value) {
                        prefs()?.edit()?.putBoolean(KEY_REMOTE_UNSEAL_ALLOWED, value)?.apply()
                    }

                override var remoteRebootAllowed: Boolean
                    get() = prefs()?.getBoolean(KEY_REMOTE_REBOOT_ALLOWED, false) ?: false
                    set(value) {
                        prefs()?.edit()?.putBoolean(KEY_REMOTE_REBOOT_ALLOWED, value)?.apply()
                    }

                override fun readBootBaseline(): BootBaseline? {
                    val p = prefs() ?: return null
                    if (!p.contains(KEY_BOOT_ID)) return null
                    val id = p.getLong(KEY_BOOT_ID, Long.MIN_VALUE)
                    val max = if (p.getBoolean(KEY_BOOT_HAS_MAX, false)) p.getInt(KEY_BOOT_MAX, 0) else null
                    val interval = if (p.getBoolean(KEY_BOOT_HAS_INTERVAL, false)) {
                        p.getInt(KEY_BOOT_INTERVAL, 0)
                    } else {
                        null
                    }
                    return BootBaseline(bootId = id, maxCount = max, intervalMs = interval)
                }

                override fun writeBootBaseline(baseline: BootBaseline) {
                    val editor = prefs()?.edit() ?: return
                    editor.putLong(KEY_BOOT_ID, baseline.bootId)
                    if (baseline.maxCount != null) {
                        editor.putBoolean(KEY_BOOT_HAS_MAX, true)
                        editor.putInt(KEY_BOOT_MAX, baseline.maxCount)
                    } else {
                        editor.putBoolean(KEY_BOOT_HAS_MAX, false)
                        editor.remove(KEY_BOOT_MAX)
                    }
                    if (baseline.intervalMs != null) {
                        editor.putBoolean(KEY_BOOT_HAS_INTERVAL, true)
                        editor.putInt(KEY_BOOT_INTERVAL, baseline.intervalMs)
                    } else {
                        editor.putBoolean(KEY_BOOT_HAS_INTERVAL, false)
                        editor.remove(KEY_BOOT_INTERVAL)
                    }
                    editor.apply()
                }
            }
            return SmsRateLimitManager(env, store)
        }

        private fun readGlobalInt(context: Context, key: String): Int? {
            val raw = try {
                Settings.Global.getString(context.contentResolver, key)
            } catch (_: Throwable) {
                null
            } ?: return null
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) return null
            return trimmed.toIntOrNull()
        }
    }
}
