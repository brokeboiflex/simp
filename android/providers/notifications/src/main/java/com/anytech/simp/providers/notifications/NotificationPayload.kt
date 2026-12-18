package com.anytech.simp.providers.notifications

import android.service.notification.NotificationListenerService
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.nio.charset.StandardCharsets

/** Platform-neutral snapshot of an invocable Android notification action. */
data class NotificationActionItem(
    val index: Int,
    val title: String,
    val replyable: Boolean,
    val replyLabel: String? = null,
)

/** Platform-neutral snapshot of an active or posted Android notification. */
data class NotificationRecord(
    val key: String,
    val packageName: String,
    val appName: String? = null,
    val id: Int,
    val tag: String? = null,
    val postTime: Long,
    val ongoing: Boolean,
    val clearable: Boolean,
    val category: String? = null,
    val channelId: String? = null,
    val groupKey: String? = null,
    val title: String? = null,
    val text: String? = null,
    val subText: String? = null,
    val bigText: String? = null,
    val summaryText: String? = null,
    val actions: List<NotificationActionItem> = emptyList(),
)

/** Platform-neutral snapshot of a removed Android notification. */
data class RemovedRecord(
    val key: String,
    val packageName: String,
    val id: Int,
    val tag: String? = null,
    val postTime: Long? = null,
    val removedAt: Long,
    val reason: String? = null,
)

/** Pure JSON payload builders, truncation, reason mapping, and UTF-8 wire byte-budgeting. */
object NotificationPayload {
    const val MAX_EVENT_BYTES = 8192
    const val MAX_LIST_RESULT_BYTES = 102400
    const val MAX_ACTIONS = 5
    const val MAX_ACTION_TEXT_LENGTH = 128

    private const val PLACEHOLDER_EVENT_ID = "00000000-0000-0000-0000-000000000000"
    private const val TYPE_POSTED = "notifications.posted"
    private const val TYPE_REMOVED = "notifications.removed"

    val REMOVED_REASONS = setOf(
        "click",
        "cancel",
        "cancel_all",
        "app_cancel",
        "timeout",
        "listener_cancel",
        "other",
    )

    private val POSTED_TRIM_ORDER = listOf(
        "bigText",
        "text",
        "subText",
        "summaryText",
        "title",
        "appName",
        "groupKey",
        "channelId",
        "tag",
        "category",
    )

    private val REMOVED_TRIM_ORDER = listOf("tag")

    /** Truncates to at most [maxChars] UTF-16 code units without splitting a surrogate pair. */
    fun truncate(text: String?, maxChars: Int): String? {
        if (text == null) return null
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        var end = maxChars
        if (Character.isHighSurrogate(text[end - 1])) {
            end--
        }
        return text.substring(0, end)
    }

    /** Maps Android `NotificationListenerService.REASON_*` constants to spec enum values. */
    fun mapRemoveReason(reason: Int): String = when (reason) {
        NotificationListenerService.REASON_CLICK -> "click"
        NotificationListenerService.REASON_CANCEL -> "cancel"
        NotificationListenerService.REASON_CANCEL_ALL -> "cancel_all"
        NotificationListenerService.REASON_APP_CANCEL,
        NotificationListenerService.REASON_APP_CANCEL_ALL -> "app_cancel"
        NotificationListenerService.REASON_TIMEOUT -> "timeout"
        NotificationListenerService.REASON_LISTENER_CANCEL,
        NotificationListenerService.REASON_LISTENER_CANCEL_ALL -> "listener_cancel"
        else -> "other"
    }

    fun utf8ByteLength(obj: JsonObject): Int =
        obj.toString().toByteArray(StandardCharsets.UTF_8).size

    /** Exact UTF-8 byte length of the `{id, type, data}` wire envelope for a 36-char UUID id. */
    fun eventEnvelopeBytes(type: String, data: JsonObject): Int {
        val envelope = JsonObject().apply {
            addProperty("id", PLACEHOLDER_EVENT_ID)
            addProperty("type", type)
            add("data", data)
        }
        return utf8ByteLength(envelope)
    }

    fun buildPostedEventData(record: NotificationRecord, maxTextLength: Int): JsonObject {
        val maxLen = maxTextLength.coerceAtLeast(0)
        val data = JsonObject().apply {
            addProperty("key", record.key)
            addProperty("packageName", record.packageName)
            record.appName?.let { addProperty("appName", it) }
            addProperty("id", record.id)
            record.tag?.let { addProperty("tag", it) }
            addProperty("postTime", record.postTime.coerceAtLeast(0L))
            addProperty("ongoing", record.ongoing)
            addProperty("clearable", record.clearable)
            record.category?.let { addProperty("category", it) }
            record.channelId?.let { addProperty("channelId", it) }
            record.groupKey?.let { addProperty("groupKey", it) }
            truncate(record.title, maxLen)?.let { addProperty("title", it) }
            truncate(record.text, maxLen)?.let { addProperty("text", it) }
            truncate(record.subText, maxLen)?.let { addProperty("subText", it) }
            truncate(record.bigText, maxLen)?.let { addProperty("bigText", it) }
            truncate(record.summaryText, maxLen)?.let { addProperty("summaryText", it) }
            val actions = buildActionsArray(record.actions, maxLen)
            if (actions.size() > 0) {
                add("actions", actions)
            }
        }
        fitToEventBudget(TYPE_POSTED, data, POSTED_TRIM_ORDER)
        return data
    }

    fun buildRemovedEventData(record: RemovedRecord): JsonObject {
        val data = JsonObject().apply {
            addProperty("key", record.key)
            addProperty("packageName", record.packageName)
            addProperty("id", record.id)
            record.tag?.let { addProperty("tag", it) }
            record.postTime?.let { addProperty("postTime", it.coerceAtLeast(0L)) }
            addProperty("removedAt", record.removedAt.coerceAtLeast(0L))
            record.reason?.let { reason ->
                addProperty("reason", if (reason in REMOVED_REASONS) reason else "other")
            }
        }
        fitToEventBudget(TYPE_REMOVED, data, REMOVED_TRIM_ORDER)
        return data
    }

    fun buildListResult(
        records: List<NotificationRecord>,
        selfPackage: String,
        config: FilterConfig,
        packageNameFilter: String? = null,
        includeOngoing: Boolean = false,
        limit: Int = NotificationFilter.DEFAULT_LIST_LIMIT,
        maxResultBytes: Int = MAX_LIST_RESULT_BYTES,
    ): JsonObject {
        val effectiveLimit = limit.coerceIn(1, NotificationFilter.MAX_LIST_LIMIT)
        val items = JsonArray()
        var truncated = false
        // Base size with "truncated":false (1 byte larger than "true") keeps the running count conservative.
        var runningBytes = utf8ByteLength(JsonObject().apply {
            add("notifications", JsonArray())
            addProperty("truncated", false)
        })

        for (record in records) {
            if (!NotificationFilter.isValidKey(record.key) || !NotificationFilter.isValidPackageName(record.packageName)) {
                continue
            }
            if (!NotificationFilter.matchesNotification(
                    selfPackage = selfPackage,
                    packageName = record.packageName,
                    ongoing = record.ongoing,
                    config = config,
                    includeOngoingOverride = includeOngoing,
                )
            ) {
                continue
            }
            if (packageNameFilter != null && record.packageName != packageNameFilter) {
                continue
            }
            if (items.size() >= effectiveLimit) {
                truncated = true
                break
            }
            val item = buildPostedEventData(record, config.maxTextLength)
            val itemBytes = utf8ByteLength(item)
            val separatorBytes = if (items.size() > 0) 1 else 0
            if (runningBytes + separatorBytes + itemBytes > maxResultBytes) {
                truncated = true
                break
            }
            items.add(item)
            runningBytes += separatorBytes + itemBytes
        }

        return JsonObject().apply {
            add("notifications", items)
            addProperty("truncated", truncated)
        }
    }

    private fun fitToEventBudget(type: String, data: JsonObject, trimOrder: List<String>) {
        if (eventEnvelopeBytes(type, data) <= MAX_EVENT_BYTES) return
        for (field in trimOrder) {
            if (eventEnvelopeBytes(type, data) <= MAX_EVENT_BYTES) return
            val el = data.get(field) ?: continue
            if (!el.isJsonPrimitive || !el.asJsonPrimitive.isString) continue
            val original = el.asString
            data.remove(field)
            if (eventEnvelopeBytes(type, data) > MAX_EVENT_BYTES) {
                continue
            }
            var lo = 0
            var hi = original.length
            var best: String? = null
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val candidate = truncate(original, mid) ?: ""
                if (candidate.isEmpty()) {
                    lo = mid + 1
                    continue
                }
                data.addProperty(field, candidate)
                if (eventEnvelopeBytes(type, data) <= MAX_EVENT_BYTES) {
                    best = candidate
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
                data.remove(field)
            }
            if (!best.isNullOrEmpty()) {
                data.addProperty(field, best)
            }
            return
        }
        trimActionsToFit(type, data)
    }

    private fun buildActionsArray(actions: List<NotificationActionItem>, maxTextLength: Int): JsonArray {
        val out = JsonArray()
        if (actions.isEmpty() || maxTextLength <= 0) return out
        val actionTextLimit = minOf(maxTextLength, MAX_ACTION_TEXT_LENGTH)
        for (action in actions) {
            if (out.size() >= MAX_ACTIONS) break
            if (action.index !in 0..NotificationFilter.MAX_ACTION_INDEX) continue
            val title = truncate(action.title, actionTextLimit)?.takeIf { it.isNotBlank() } ?: continue
            val item = JsonObject().apply {
                addProperty("index", action.index)
                addProperty("title", title)
                addProperty("replyable", action.replyable)
                if (action.replyable) {
                    truncate(action.replyLabel, actionTextLimit)?.takeIf { it.isNotBlank() }?.let {
                        addProperty("replyLabel", it)
                    }
                }
            }
            out.add(item)
        }
        return out
    }

    private fun trimActionsToFit(type: String, data: JsonObject) {
        if (eventEnvelopeBytes(type, data) <= MAX_EVENT_BYTES) return
        val actionsEl = data.get("actions") ?: return
        if (!actionsEl.isJsonArray) {
            data.remove("actions")
            return
        }
        val actions = actionsEl.asJsonArray
        for (i in actions.size() - 1 downTo 0) {
            if (eventEnvelopeBytes(type, data) <= MAX_EVENT_BYTES) return
            val obj = actions[i]?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            if (obj.has("replyLabel")) {
                obj.remove("replyLabel")
            }
        }
        while (actions.size() > 0 && eventEnvelopeBytes(type, data) > MAX_EVENT_BYTES) {
            actions.remove(actions.size() - 1)
        }
        if (actions.size() == 0) {
            data.remove("actions")
        }
    }
}
