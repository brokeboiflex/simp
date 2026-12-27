package com.anytech.simp.providers.notifications

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import android.service.notification.NotificationListenerService
import com.google.gson.JsonObject
import com.anytech.simp.core.GatewayRuntime
import com.anytech.simp.core.SetupAlerts
import java.util.concurrent.TimeUnit

/** Persistence seam for opt-in consent and notification filter settings. */
internal interface NotificationsStorage {
    fun isEnabled(): Boolean
    fun setEnabled(value: Boolean)
    fun readFilter(): String?
    fun writeFilter(raw: String): Boolean
}

/** Owns local notification mirroring consent, filter persistence, listener state, and command execution. */
class NotificationsEngine internal constructor(
    private val selfPackage: String,
    private val storage: NotificationsStorage,
    private val accessCheck: () -> Boolean,
    private val alertSink: (Boolean) -> Unit,
    private val activeListenerProvider: () -> NotificationListenerBridge? = { null },
    private val requestRebind: () -> Unit = {},
    private val listenerWaitTimeoutMs: Long = DEFAULT_LISTENER_WAIT_TIMEOUT_MS,
    private val nanoClock: () -> Long = { System.nanoTime() },
    private val onEnteringListenerWait: (() -> Unit)? = null,
) {
    companion object {
        private const val PREFS_NAME = "simp_notifications"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_FILTER = "filter"
        private const val ALERT_KEY = "notifications.access"
        private const val DEFAULT_LISTENER_WAIT_TIMEOUT_MS = 2_000L
        private val REBIND_THROTTLE_NS = TimeUnit.SECONDS.toNanos(10L)

        @Volatile
        private var singleton: NotificationsEngine? = null

        @JvmStatic
        fun get(context: Context): NotificationsEngine = singleton ?: synchronized(this) {
            singleton ?: NotificationsEngine(context.applicationContext).also { singleton = it }
        }
    }

    private class PrefsStorage(private val prefs: SharedPreferences) : NotificationsStorage {
        override fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, false)
        override fun setEnabled(value: Boolean) {
            prefs.edit().putBoolean(KEY_ENABLED, value).apply()
        }
        override fun readFilter(): String? = prefs.getString(KEY_FILTER, null)
        override fun writeFilter(raw: String): Boolean = prefs.edit().putString(KEY_FILTER, raw).commit()
    }

    private constructor(context: Context) : this(
        selfPackage = context.packageName,
        storage = PrefsStorage(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)),
        accessCheck = { NotificationsSetup.hasNotificationAccess(context) },
        alertSink = { show ->
            if (show) {
                SetupAlerts.show(
                    context,
                    SetupAlerts.Alert(
                        ALERT_KEY,
                        "Allow notification access",
                        "Turn on notification access for SIMP to mirror notifications.",
                        "Open settings",
                        NotificationsSetup.openAccessSettingsIntent(),
                    ),
                )
            } else {
                SetupAlerts.clear(context, ALERT_KEY)
            }
        },
        activeListenerProvider = { SimpNotificationListenerService.activeService.get()?.bridge },
        requestRebind = {
            try {
                NotificationListenerService.requestRebind(
                    ComponentName(context, SimpNotificationListenerService::class.java),
                )
            } catch (_: Exception) {
            }
        },
        listenerWaitTimeoutMs = DEFAULT_LISTENER_WAIT_TIMEOUT_MS,
    )

    private data class EventState(
        val eventSink: ((String, JsonObject) -> Unit)?,
        val running: Boolean,
        val granted: Boolean,
        val filter: FilterConfig,
    )

    private data class HealthState(
        val running: Boolean,
        val granted: Boolean,
        val listenerConnected: Boolean,
        val service: NotificationListenerBridge?,
        val filter: FilterConfig,
    )

    private val lock = Any()
    private var eventSink: ((String, JsonObject) -> Unit)? = null
    private var running = false
    private var granted = false
    private var listenerRef: NotificationListenerBridge? = activeListenerProvider()
    private var listenerConnected = listenerRef != null
    private var lastRebindRequestAt: Long? = null
    private var filterConfig: FilterConfig = NotificationFilter.fromJson(storage.readFilter())

    fun start(host: GatewayRuntime) {
        startWithEventSink { type, data -> host.event(type, data) }
    }

    internal fun startWithEventSink(sink: (String, JsonObject) -> Unit) {
        synchronized(lock) {
            this.eventSink = sink
            this.running = true
            if (listenerRef == null) {
                activeListenerProvider()?.let {
                    listenerRef = it
                    listenerConnected = true
                    notifyLock()
                }
            }
        }
        refreshAlert()
    }

    fun enabled(): Boolean = storage.isEnabled()

    fun setEnabled(value: Boolean) {
        storage.setEnabled(value)
        synchronized(lock) { notifyLock() }
        updateAlert(forceCheck = value)
    }

    fun filter(): FilterConfig = synchronized(lock) { filterConfig }

    fun grants(granted: Boolean) {
        synchronized(lock) {
            this.granted = granted
            notifyLock()
        }
        refreshAlert()
    }

    internal fun onListenerConnected(bridge: NotificationListenerBridge) {
        synchronized(lock) {
            listenerRef = bridge
            listenerConnected = true
            notifyLock()
        }
        refreshAlert()
    }

    internal fun onListenerDisconnected(bridge: NotificationListenerBridge) {
        synchronized(lock) {
            if (listenerRef === bridge) {
                listenerRef = null
                listenerConnected = false
            }
        }
        refreshAlert()
    }

    fun onNotificationPosted(record: NotificationRecord) {
        val state = synchronized(lock) { EventState(eventSink, running, granted, filterConfig) }
        if (!state.running || !enabled() || !state.granted || state.eventSink == null) return
        if (!NotificationFilter.isValidKey(record.key)) return
        if (!NotificationFilter.matchesNotification(selfPackage, record.packageName, record.ongoing, state.filter)) {
            return
        }
        val data = NotificationPayload.buildPostedEventData(record, state.filter.maxTextLength)
        state.eventSink.invoke("notifications.posted", data)
    }

    fun onNotificationRemoved(record: RemovedRecord, ongoing: Boolean = false) {
        val state = synchronized(lock) { EventState(eventSink, running, granted, filterConfig) }
        if (!state.running || !enabled() || !state.granted || state.eventSink == null) return
        if (!NotificationFilter.isValidKey(record.key)) return
        if (!NotificationFilter.matchesNotification(selfPackage, record.packageName, ongoing, state.filter)) {
            return
        }
        val data = NotificationPayload.buildRemovedEventData(record)
        state.eventSink.invoke("notifications.removed", data)
    }

    fun execute(type: String, params: JsonObject): JsonObject {
        val isGranted = synchronized(lock) { granted }
        check(isGranted && enabled()) {
            "Enable notification mirroring locally and grant notifications on the server"
        }
        return when (type) {
            "notifications.configure" -> configure(params)
            "notifications.list" -> listNotifications(params)
            "notifications.dismiss" -> dismissNotification(params)
            "notifications.action" -> invokeNotificationAction(params)
            else -> throw IllegalArgumentException("Unknown notifications command")
        }
    }

    fun health(): JsonObject {
        val isEnabled = enabled()
        val accessGranted = accessCheck()
        val state = synchronized(lock) {
            HealthState(running, granted, listenerConnected, listenerRef, filterConfig)
        }
        val connected = accessGranted && state.listenerConnected && state.service != null
        if (state.running && state.granted && isEnabled && accessGranted && !connected) {
            requestRebindThrottled()
        }
        val activeCount = if (isEnabled && state.granted && connected && state.service != null) {
            try {
                state.service.activeHeaders().count { header ->
                    NotificationFilter.isValidKey(header.key) &&
                        NotificationFilter.matchesNotification(
                            selfPackage = selfPackage,
                            packageName = header.packageName,
                            ongoing = header.ongoing,
                            config = state.filter,
                        )
                }
            } catch (_: Exception) {
                0
            }
        } else {
            0
        }
        val status = when {
            !isEnabled -> "disabled"
            !accessGranted -> "access_required"
            !connected -> "listener_disconnected"
            !state.granted -> "grant_required"
            else -> "ready"
        }
        return JsonObject().apply {
            addProperty("enabled", isEnabled)
            addProperty("accessGranted", accessGranted)
            addProperty("listenerConnected", connected)
            addProperty("activeCount", activeCount)
            addProperty("status", status)
            add("filter", JsonObject().apply {
                addProperty("allowPackagesCount", state.filter.allowPackages.size)
                addProperty("denyPackagesCount", state.filter.denyPackages.size)
                addProperty("includeOngoing", state.filter.includeOngoing)
                addProperty("maxTextLength", state.filter.maxTextLength)
            })
        }
    }

    fun refreshAlert() {
        updateAlert(forceCheck = false)
    }

    fun stop() {
        synchronized(lock) {
            running = false
            granted = false
            eventSink = null
            notifyLock()
        }
        alertSink(false)
    }

    private fun updateAlert(forceCheck: Boolean) {
        val isEnabled = enabled()
        val hasAccess = accessCheck()
        val (isRunning, isConnected) = synchronized(lock) {
            running to (listenerConnected && listenerRef != null)
        }
        if (isEnabled && !hasAccess && (isRunning || forceCheck)) {
            alertSink(true)
        } else if (!isEnabled || hasAccess) {
            alertSink(false)
        }
        if (isRunning && isEnabled && hasAccess && !isConnected) {
            requestRebindThrottled()
        }
    }

    private fun configure(params: JsonObject): JsonObject {
        val updated = synchronized(lock) {
            val merged = NotificationFilter.validateAndMerge(filterConfig, params)
            val serialized = NotificationFilter.toJson(merged).toString()
            check(storage.writeFilter(serialized)) {
                "Could not save notification filter"
            }
            filterConfig = merged
            merged
        }
        return JsonObject().apply {
            addProperty("configured", true)
            add("filter", NotificationFilter.toJson(updated))
        }
    }

    private fun listNotifications(params: JsonObject): JsonObject {
        val listParams = NotificationFilter.validateListParams(params)
        val service = requireConnectedListener()
        val cfg = synchronized(lock) { filterConfig }
        val records = try {
            service.activeRecords { header ->
                NotificationFilter.isValidKey(header.key) &&
                    NotificationFilter.allowsPackage(selfPackage, header.packageName, cfg) &&
                    (listParams.packageName == null || header.packageName == listParams.packageName) &&
                    (!header.ongoing || listParams.includeOngoing)
            }
        } catch (_: SecurityException) {
            throw IllegalStateException("Notification access is not granted")
        } catch (_: RuntimeException) {
            throw IllegalStateException("Notification listener is unavailable")
        }.sortedWith(compareByDescending<NotificationRecord> { it.postTime }.thenBy { it.key })

        return NotificationPayload.buildListResult(
            records = records,
            selfPackage = selfPackage,
            config = cfg,
            packageNameFilter = listParams.packageName,
            includeOngoing = listParams.includeOngoing,
            limit = listParams.limit,
        )
    }

    private fun dismissNotification(params: JsonObject): JsonObject {
        val key = NotificationFilter.validateDismissKey(params)
        val service = requireConnectedListener()
        val cfg = synchronized(lock) { filterConfig }
        val target = try {
            service.findHeader(key)
        } catch (_: SecurityException) {
            throw IllegalStateException("Notification access is not granted")
        } catch (_: RuntimeException) {
            throw IllegalStateException("Notification listener is unavailable")
        } ?: throw IllegalStateException("Notification not found or blocked by filter")

        check(NotificationFilter.allowsPackage(selfPackage, target.packageName, cfg)) {
            "Notification not found or blocked by filter"
        }
        check(target.clearable) { "Notification is not clearable" }
        try {
            service.cancel(key)
        } catch (_: SecurityException) {
            throw IllegalStateException("Notification access is not granted")
        } catch (_: RuntimeException) {
            throw IllegalStateException("Notification listener is unavailable")
        }
        return JsonObject().apply {
            addProperty("dismissed", true)
            addProperty("key", key)
        }
    }

    private fun invokeNotificationAction(params: JsonObject): JsonObject {
        val actionParams = NotificationFilter.validateActionParams(params)
        val service = requireConnectedListener()
        val cfg = synchronized(lock) { filterConfig }
        val target = try {
            service.findHeader(actionParams.key)
        } catch (_: SecurityException) {
            throw IllegalStateException("Notification access is not granted")
        } catch (_: RuntimeException) {
            throw IllegalStateException("Notification listener is unavailable")
        } ?: throw IllegalStateException("Notification not found or blocked by filter")

        check(NotificationFilter.allowsPackage(selfPackage, target.packageName, cfg)) {
            "Notification not found or blocked by filter"
        }
        val replied = try {
            service.invokeAction(actionParams.key, actionParams.actionIndex, actionParams.replyText)
        } catch (e: IllegalStateException) {
            throw e
        } catch (_: SecurityException) {
            throw IllegalStateException("Notification access is not granted")
        } catch (_: RuntimeException) {
            throw IllegalStateException("Notification listener is unavailable")
        }
        return JsonObject().apply {
            addProperty("invoked", true)
            addProperty("key", actionParams.key)
            addProperty("actionIndex", actionParams.actionIndex)
            addProperty("replied", replied)
        }
    }

    private fun requireConnectedListener(): NotificationListenerBridge {
        check(accessCheck()) {
            "Notification access is not granted in system settings"
        }
        synchronized(lock) {
            check(granted && enabled()) {
                "Enable notification mirroring locally and grant notifications on the server"
            }
            if (listenerConnected) listenerRef?.let { return it }
        }
        requestRebindNow()
        val waitMs = listenerWaitTimeoutMs
        val bridge = if (waitMs > 0L && !isMainThread()) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs)
            synchronized(lock) {
                var notifiedEnteringWait = false
                while (granted && enabled() && (!listenerConnected || listenerRef == null)) {
                    val remainingNs = deadline - System.nanoTime()
                    if (remainingNs <= 0L) break
                    val sleepMs = remainingNs / 1_000_000L
                    val sleepNs = (remainingNs % 1_000_000L).toInt()
                    if (!notifiedEnteringWait) {
                        notifiedEnteringWait = true
                        onEnteringListenerWait?.invoke()
                    }
                    try {
                        waitLock(sleepMs, sleepNs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
                check(granted && enabled()) {
                    "Enable notification mirroring locally and grant notifications on the server"
                }
                if (listenerConnected) listenerRef else null
            }
        } else {
            synchronized(lock) {
                check(granted && enabled()) {
                    "Enable notification mirroring locally and grant notifications on the server"
                }
                if (listenerConnected) listenerRef else null
            }
        }
        val service = checkNotNull(bridge) { "Notification listener is not connected" }
        check(accessCheck()) {
            "Notification access is not granted in system settings"
        }
        return service
    }

    private fun requestRebindThrottled() {
        val shouldRequest = synchronized(lock) {
            if (!running || (listenerConnected && listenerRef != null)) {
                false
            } else {
                val now = nanoClock()
                val last = lastRebindRequestAt
                if (last == null || now - last >= REBIND_THROTTLE_NS) {
                    lastRebindRequestAt = now
                    true
                } else {
                    false
                }
            }
        }
        if (shouldRequest) {
            invokeRequestRebind()
        }
    }

    private fun requestRebindNow() {
        synchronized(lock) {
            lastRebindRequestAt = nanoClock()
        }
        invokeRequestRebind()
    }

    private fun invokeRequestRebind() {
        try {
            requestRebind()
        } catch (_: Exception) {
        }
    }

    private fun isMainThread(): Boolean = try {
        val mainLooper = Looper.getMainLooper()
        mainLooper != null && (Looper.myLooper() == mainLooper || mainLooper.thread === Thread.currentThread())
    } catch (_: Throwable) {
        false
    }

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private fun notifyLock() {
        (lock as java.lang.Object).notifyAll()
    }

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private fun waitLock(millis: Long, nanos: Int) {
        (lock as java.lang.Object).wait(millis, nanos)
    }
}
