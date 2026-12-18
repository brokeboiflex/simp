package com.anytech.simp.providers.notifications

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.LruCache
import com.anytech.simp.AppConstants
import com.anytech.simp.SimpUtils
import com.anytech.simp.core.GatewayRuntime
import com.anytech.simp.helpers.SharedPreferenceHelper
import java.util.concurrent.atomic.AtomicReference

/** Lightweight header for pre-filtering and activeCount without extras or PackageManager IPC. */
internal data class ActiveNotificationHeader(
    val key: String,
    val packageName: String,
    val ongoing: Boolean,
    val clearable: Boolean,
)

/** Seam decoupling [NotificationsEngine] from Android's [NotificationListenerService] binder. */
internal interface NotificationListenerBridge {
    fun activeHeaders(): List<ActiveNotificationHeader>
    fun activeRecords(predicate: (ActiveNotificationHeader) -> Boolean): List<NotificationRecord>
    fun findHeader(key: String): ActiveNotificationHeader?
    fun cancel(key: String)
    fun invokeAction(key: String, actionIndex: Int, replyText: String?): Boolean
}

/** System-bound listener forwarding posted/removed status-bar notifications to [NotificationsEngine]. */
class SimpNotificationListenerService : NotificationListenerService() {
    companion object {
        internal val activeService = AtomicReference<SimpNotificationListenerService?>(null)

        internal fun isOngoing(sbn: StatusBarNotification): Boolean =
            sbn.isOngoing || ((sbn.notification?.flags ?: 0) and Notification.FLAG_FOREGROUND_SERVICE) != 0
    }

    private val appNameCache = LruCache<String, String>(128)

    internal val bridge: NotificationListenerBridge = object : NotificationListenerBridge {
        override fun activeHeaders(): List<ActiveNotificationHeader> {
            val active = activeNotifications ?: return emptyList()
            val headers = ArrayList<ActiveNotificationHeader>(active.size)
            for (sbn in active) {
                if (sbn != null) headers.add(toHeader(sbn))
            }
            return headers
        }

        override fun activeRecords(predicate: (ActiveNotificationHeader) -> Boolean): List<NotificationRecord> {
            val active = activeNotifications ?: return emptyList()
            val records = ArrayList<NotificationRecord>()
            for (sbn in active) {
                if (sbn == null) continue
                if (predicate(toHeader(sbn))) {
                    records.add(extractRecord(sbn))
                }
            }
            return records
        }

        override fun findHeader(key: String): ActiveNotificationHeader? {
            val active = activeNotifications ?: return null
            for (sbn in active) {
                if (sbn != null && sbn.key == key) {
                    return toHeader(sbn)
                }
            }
            return null
        }

        override fun cancel(key: String) {
            cancelNotification(key)
        }

        override fun invokeAction(key: String, actionIndex: Int, replyText: String?): Boolean {
            val active = try {
                activeNotifications
            } catch (_: SecurityException) {
                throw IllegalStateException("Notification access is not granted")
            } catch (_: RuntimeException) {
                throw IllegalStateException("Notification listener is unavailable")
            }
            val sbn = active?.firstOrNull { it != null && it.key == key }
                ?: throw IllegalStateException("Notification not found or blocked by filter")
            val actions = sbn.notification?.actions
            if (actions == null || actionIndex !in 0..NotificationFilter.MAX_ACTION_INDEX || actionIndex >= actions.size) {
                throw IllegalStateException("Notification action not found")
            }
            val action = actions[actionIndex]
            val actionIntent = action?.actionIntent
            if (action == null || actionIntent == null || action.title.isNullOrBlank()) {
                throw IllegalStateException("Notification action is not invocable")
            }
            val freeFormInputs = action.remoteInputs
                ?.filter { it != null && it.allowFreeFormInput }
                .orEmpty()
            if (replyText != null) {
                val primaryInput = freeFormInputs.firstOrNull()
                    ?: throw IllegalStateException("Notification action does not support inline reply")
                val resultKey = primaryInput.resultKey
                    ?: throw IllegalStateException("Notification action does not support inline reply")
                val fillIn = Intent()
                val results = Bundle().apply {
                    putCharSequence(resultKey, replyText)
                }
                RemoteInput.addResultsToIntent(arrayOf(primaryInput), fillIn, results)
                try {
                    actionIntent.send(this@SimpNotificationListenerService, 0, fillIn)
                } catch (_: PendingIntent.CanceledException) {
                    throw IllegalStateException("Notification action is no longer valid")
                }
                return true
            } else {
                if (freeFormInputs.isNotEmpty()) {
                    throw IllegalStateException("Notification action requires replyText")
                }
                try {
                    actionIntent.send()
                } catch (_: PendingIntent.CanceledException) {
                    throw IllegalStateException("Notification action is no longer valid")
                }
                return false
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        try {
            activeService.set(this)
            NotificationsEngine.get(this).onListenerConnected(bridge)
            if (SimpUtils.isUserUnlocked(this) &&
                SharedPreferenceHelper.getSharedPreferenceBoolean(
                    this,
                    AppConstants.SHARED_PREFS_GATEWAY_ENABLED_KEY,
                    false,
                )
            ) {
                GatewayRuntime.get(this).connect()
                try {
                    SimpUtils.startStickyNotificationService(this)
                } catch (_: IllegalStateException) {
                } catch (_: SecurityException) {
                }
            }
        } catch (_: Exception) {
        }
    }

    override fun onListenerDisconnected() {
        try {
            activeService.compareAndSet(this, null)
            NotificationsEngine.get(this).onListenerDisconnected(bridge)
        } catch (_: Exception) {
        }
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        try {
            activeService.compareAndSet(this, null)
            NotificationsEngine.get(this).onListenerDisconnected(bridge)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        try {
            val record = extractRecord(sbn)
            NotificationsEngine.get(this).onNotificationPosted(record)
        } catch (_: Exception) {
        }
    }

    override fun onNotificationRemoved(
        sbn: StatusBarNotification?,
        rankingMap: RankingMap?,
        reason: Int,
    ) {
        if (sbn == null) return
        try {
            handleRemoved(sbn, NotificationPayload.mapRemoveReason(reason))
        } catch (_: Exception) {
        }
    }

    @Deprecated("API 24-25 fallback; API 26+ uses the three-argument overload.")
    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O || sbn == null) return
        try {
            handleRemoved(sbn, "other")
        } catch (_: Exception) {
        }
    }

    private fun toHeader(sbn: StatusBarNotification): ActiveNotificationHeader = ActiveNotificationHeader(
        key = sbn.key ?: "",
        packageName = sbn.packageName ?: "",
        ongoing = isOngoing(sbn),
        clearable = sbn.isClearable,
    )

    private fun handleRemoved(sbn: StatusBarNotification, reason: String) {
        val record = RemovedRecord(
            key = sbn.key ?: "",
            packageName = sbn.packageName ?: "",
            id = sbn.id,
            tag = sbn.tag?.takeIf { it.isNotEmpty() },
            postTime = sbn.postTime.takeIf { it >= 0L },
            removedAt = System.currentTimeMillis().coerceAtLeast(0L),
            reason = reason,
        )
        NotificationsEngine.get(this).onNotificationRemoved(record, isOngoing(sbn))
    }

    internal fun extractRecord(sbn: StatusBarNotification): NotificationRecord {
        val notification = sbn.notification
        val extras = notification?.extras
        val pkg = sbn.packageName ?: ""
        val channelId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notification?.channelId?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        return NotificationRecord(
            key = sbn.key ?: "",
            packageName = pkg,
            appName = resolveAppName(pkg),
            id = sbn.id,
            tag = sbn.tag?.takeIf { it.isNotEmpty() },
            postTime = sbn.postTime.coerceAtLeast(0L),
            ongoing = isOngoing(sbn),
            clearable = sbn.isClearable,
            category = notification?.category?.takeIf { it.isNotEmpty() },
            channelId = channelId,
            groupKey = sbn.groupKey?.takeIf { it.isNotEmpty() },
            title = readExtra(extras, Notification.EXTRA_TITLE),
            text = readExtra(extras, Notification.EXTRA_TEXT),
            subText = readExtra(extras, Notification.EXTRA_SUB_TEXT),
            bigText = readExtra(extras, Notification.EXTRA_BIG_TEXT),
            summaryText = readExtra(extras, Notification.EXTRA_SUMMARY_TEXT),
            actions = extractActions(notification),
        )
    }

    internal fun extractActions(notification: Notification?): List<NotificationActionItem> {
        val actions = notification?.actions ?: return emptyList()
        val scanLimit = minOf(actions.size, NotificationFilter.MAX_ACTION_INDEX + 1)
        val out = ArrayList<NotificationActionItem>(minOf(scanLimit, NotificationPayload.MAX_ACTIONS))
        for (index in 0 until scanLimit) {
            val action = actions[index] ?: continue
            if (action.actionIntent == null) continue
            val title = try {
                action.title?.toString()?.takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            } ?: continue
            val freeFormInput = try {
                action.remoteInputs?.firstOrNull { it != null && it.allowFreeFormInput }
            } catch (_: Exception) {
                null
            }
            val replyLabel = try {
                freeFormInput?.label?.toString()?.takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            }
            out.add(
                NotificationActionItem(
                    index = index,
                    title = title,
                    replyable = freeFormInput != null,
                    replyLabel = replyLabel,
                ),
            )
            if (out.size >= NotificationPayload.MAX_ACTIONS) break
        }
        return out
    }

    private fun readExtra(extras: Bundle?, key: String): String? = try {
        extras?.getCharSequence(key)?.toString()?.takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
        null
    }

    private fun resolveAppName(packageName: String): String? {
        if (packageName.isBlank()) return null
        appNameCache.get(packageName)?.let { return it }
        return try {
            val pm = packageManager
            val info = pm.getApplicationInfo(packageName, 0)
            val label = pm.getApplicationLabel(info).toString().takeIf { it.isNotBlank() }
            if (label != null) appNameCache.put(packageName, label)
            label
        } catch (_: Exception) {
            null
        }
    }
}
