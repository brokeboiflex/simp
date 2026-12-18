package com.anytech.simp.providers.signals

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import java.math.BigDecimal
import java.nio.charset.StandardCharsets

/** Pure, JUnit-testable parameter validation, SQL builders, pagination, and byte-budget assembly for signals log commands. */
object LogQuery {
    const val MAX_RESULT_BYTES = 102_400
    const val DEFAULT_LIMIT = 50
    const val MAX_LIMIT = 100
    const val DEFAULT_MAX_BODY_LENGTH = 1000
    const val MAX_BODY_LENGTH = 2000

    // Android CallLog.Calls.TYPE constants (pure ints so JVM unit tests have zero framework coupling).
    const val CALL_INCOMING = 1
    const val CALL_OUTGOING = 2
    const val CALL_MISSED = 3
    const val CALL_VOICEMAIL = 4
    const val CALL_REJECTED = 5
    const val CALL_BLOCKED = 6

    // Android Telephony.TextBasedSmsColumns.MESSAGE_TYPE_* constants.
    const val SMS_INBOX = 1
    const val SMS_SENT = 2
    const val SMS_DRAFT = 3
    const val SMS_OUTBOX = 4
    const val SMS_FAILED = 5
    const val SMS_QUEUED = 6

    private val CALL_LOG_ALLOWED_KEYS = setOf("since", "until", "afterId", "type", "number", "limit", "order")
    private val SMS_LOG_ALLOWED_KEYS = setOf("since", "until", "afterId", "box", "address", "limit", "order", "maxBodyLength")
    private val CALL_LOG_TYPES = setOf("incoming", "outgoing", "missed", "rejected", "blocked", "voicemail", "all")
    private val SMS_LOG_BOXES = setOf("inbox", "sent", "draft", "outbox", "failed", "all")
    private val ORDERS = setOf("asc", "desc")

    data class CallLogQuery(
        val since: Long? = null,
        val until: Long? = null,
        val afterId: Long? = null,
        val type: String = "all",
        val number: String? = null,
        val limit: Int = DEFAULT_LIMIT,
        val order: String = "desc",
    )

    data class SmsLogQuery(
        val since: Long? = null,
        val until: Long? = null,
        val afterId: Long? = null,
        val box: String = "all",
        val address: String? = null,
        val limit: Int = DEFAULT_LIMIT,
        val order: String = "desc",
        val maxBodyLength: Int = DEFAULT_MAX_BODY_LENGTH,
    )

    data class SqlQuery(
        val selection: String?,
        val selectionArgs: List<String>,
        val sortOrder: String,
    ) {
        fun selectionArgsArray(): Array<String>? = if (selectionArgs.isEmpty()) null else selectionArgs.toTypedArray()
    }

    data class CallLogRow(
        val id: Long,
        val number: String,
        val cachedName: String?,
        val typeCode: Int,
        val date: Long,
        val durationSec: Long,
        val simNumber: Int?,
        val subscriptionId: Int?,
        val isRead: Boolean,
    )

    data class SmsLogRow(
        val id: Long,
        val threadId: Long,
        val address: String,
        val body: String,
        val boxCode: Int,
        val date: Long,
        val dateSent: Long?,
        val read: Boolean,
        val seen: Boolean,
        val simNumber: Int?,
        val subscriptionId: Int?,
    )

    fun validateStatusParams(params: JsonObject) {
        for (key in params.keySet()) {
            throw IllegalArgumentException("Unknown signals.status parameter: $key")
        }
    }

    fun parseCallLogQuery(params: JsonObject): CallLogQuery {
        checkAllowedKeys(params, CALL_LOG_ALLOWED_KEYS, "signals.call_log")
        val since = optionalNonNegLong(params, "since")
        val until = optionalNonNegLong(params, "until")
        if (since != null && until != null && since > until) {
            throw IllegalArgumentException("since must be <= until")
        }
        val afterId = optionalNonNegLong(params, "afterId")
        val type = optionalEnum(params, "type", CALL_LOG_TYPES, "all", "call log type")
        val number = optionalCleanString(params, "number", 1, 64)
        val limit = optionalIntInRange(params, "limit", 1, MAX_LIMIT, DEFAULT_LIMIT)
        val order = optionalEnum(params, "order", ORDERS, "desc", "order")
        return CallLogQuery(since, until, afterId, type, number, limit, order)
    }

    fun parseSmsLogQuery(params: JsonObject): SmsLogQuery {
        checkAllowedKeys(params, SMS_LOG_ALLOWED_KEYS, "signals.sms_log")
        val since = optionalNonNegLong(params, "since")
        val until = optionalNonNegLong(params, "until")
        if (since != null && until != null && since > until) {
            throw IllegalArgumentException("since must be <= until")
        }
        val afterId = optionalNonNegLong(params, "afterId")
        val box = optionalEnum(params, "box", SMS_LOG_BOXES, "all", "SMS log box")
        val address = optionalCleanString(params, "address", 1, 64)
        val limit = optionalIntInRange(params, "limit", 1, MAX_LIMIT, DEFAULT_LIMIT)
        val order = optionalEnum(params, "order", ORDERS, "desc", "order")
        val maxBodyLength = optionalIntInRange(params, "maxBodyLength", 0, MAX_BODY_LENGTH, DEFAULT_MAX_BODY_LENGTH)
        return SmsLogQuery(since, until, afterId, box, address, limit, order, maxBodyLength)
    }

    fun buildCallLogSql(query: CallLogQuery): SqlQuery {
        val clauses = ArrayList<String>()
        val args = ArrayList<String>()
        appendWindowClauses(clauses, args, query.since, query.until, query.afterId)
        val typeCode = callTypeCode(query.type)
        if (typeCode != null) {
            clauses.add("type = ?")
            args.add(typeCode.toString())
        }
        if (query.number != null) {
            clauses.add("number = ?")
            args.add(query.number)
        }
        return SqlQuery(
            selection = if (clauses.isEmpty()) null else clauses.joinToString(" AND "),
            selectionArgs = args,
            sortOrder = sortOrderFor(query.order),
        )
    }

    fun buildSmsLogSql(query: SmsLogQuery): SqlQuery {
        val clauses = ArrayList<String>()
        val args = ArrayList<String>()
        appendWindowClauses(clauses, args, query.since, query.until, query.afterId)
        val boxCode = smsBoxCode(query.box)
        if (boxCode != null) {
            clauses.add("type = ?")
            args.add(boxCode.toString())
        }
        if (query.address != null) {
            clauses.add("address = ?")
            args.add(query.address)
        }
        return SqlQuery(
            selection = if (clauses.isEmpty()) null else clauses.joinToString(" AND "),
            selectionArgs = args,
            sortOrder = sortOrderFor(query.order),
        )
    }

    fun mapCallType(code: Int): String = when (code) {
        CALL_INCOMING -> "incoming"
        CALL_OUTGOING -> "outgoing"
        CALL_MISSED -> "missed"
        CALL_VOICEMAIL -> "voicemail"
        CALL_REJECTED -> "rejected"
        CALL_BLOCKED -> "blocked"
        else -> "unknown"
    }

    fun callTypeCode(type: String): Int? = when (type) {
        "incoming" -> CALL_INCOMING
        "outgoing" -> CALL_OUTGOING
        "missed" -> CALL_MISSED
        "voicemail" -> CALL_VOICEMAIL
        "rejected" -> CALL_REJECTED
        "blocked" -> CALL_BLOCKED
        "all" -> null
        else -> throw IllegalArgumentException("Invalid call log type")
    }

    fun mapSmsBox(code: Int): String = when (code) {
        SMS_INBOX -> "inbox"
        SMS_SENT -> "sent"
        SMS_DRAFT -> "draft"
        SMS_OUTBOX -> "outbox"
        SMS_FAILED -> "failed"
        SMS_QUEUED -> "queued"
        else -> "unknown"
    }

    fun smsBoxCode(box: String): Int? = when (box) {
        "inbox" -> SMS_INBOX
        "sent" -> SMS_SENT
        "draft" -> SMS_DRAFT
        "outbox" -> SMS_OUTBOX
        "failed" -> SMS_FAILED
        "all" -> null
        else -> throw IllegalArgumentException("Invalid SMS log box")
    }

    /** Truncates a string to at most [maxLength] UTF-16 chars without splitting surrogate pairs. */
    fun truncateBody(body: String, maxLength: Int): Pair<String, Boolean> {
        require(maxLength >= 0) { "maxLength must be >= 0" }
        if (maxLength == 0) return "" to body.isNotEmpty()
        if (body.length <= maxLength) return body to false
        var end = maxLength
        if (end > 0 && Character.isHighSurrogate(body[end - 1])) {
            end--
        }
        return body.substring(0, end) to true
    }

    fun matchesCallLog(row: CallLogRow, query: CallLogQuery): Boolean {
        if (!matchesWindow(row.date, row.id, query.since, query.until, query.afterId)) return false
        val wantedType = callTypeCode(query.type)
        if (wantedType != null && row.typeCode != wantedType) return false
        if (query.number != null && row.number != query.number) return false
        return true
    }

    fun matchesSmsLog(row: SmsLogRow, query: SmsLogQuery): Boolean {
        if (!matchesWindow(row.date, row.id, query.since, query.until, query.afterId)) return false
        val wantedBox = smsBoxCode(query.box)
        if (wantedBox != null && row.boxCode != wantedBox) return false
        if (query.address != null && row.address != query.address) return false
        return true
    }

    fun queryCallLogInMemory(
        rows: List<CallLogRow>,
        query: CallLogQuery,
        maxBytes: Int = MAX_RESULT_BYTES,
    ): JsonObject {
        val comparator = if (query.order == "asc") {
            compareBy<CallLogRow>({ it.date }, { it.id })
        } else {
            compareByDescending<CallLogRow>({ it.date }).thenByDescending { it.id }
        }
        val filtered = rows.filter { matchesCallLog(it, query) }.sortedWith(comparator)
        return assembleCallLogResult(filtered.iterator(), query.limit, maxBytes)
    }

    fun querySmsLogInMemory(
        rows: List<SmsLogRow>,
        query: SmsLogQuery,
        maxBytes: Int = MAX_RESULT_BYTES,
    ): JsonObject {
        val comparator = if (query.order == "asc") {
            compareBy<SmsLogRow>({ it.date }, { it.id })
        } else {
            compareByDescending<SmsLogRow>({ it.date }).thenByDescending { it.id }
        }
        val filtered = rows.filter { matchesSmsLog(it, query) }.sortedWith(comparator)
        return assembleSmsLogResult(filtered.iterator(), query.limit, query.maxBodyLength, maxBytes)
    }

    fun assembleCallLogResult(
        rows: Iterator<CallLogRow>,
        limit: Int,
        maxBytes: Int = MAX_RESULT_BYTES,
    ): JsonObject = assemblePagedResult(
        rows = rows,
        limit = limit,
        maxBytes = maxBytes,
        dateOf = { it.date },
        idOf = { it.id },
        serialize = ::serializeCallLogRow,
    )

    fun assembleSmsLogResult(
        rows: Iterator<SmsLogRow>,
        limit: Int,
        maxBodyLength: Int = DEFAULT_MAX_BODY_LENGTH,
        maxBytes: Int = MAX_RESULT_BYTES,
    ): JsonObject = assemblePagedResult(
        rows = rows,
        limit = limit,
        maxBytes = maxBytes,
        dateOf = { it.date },
        idOf = { it.id },
        serialize = { serializeSmsLogRow(it, maxBodyLength) },
    )

    fun serializeCallLogRow(row: CallLogRow): JsonObject = JsonObject().apply {
        addProperty("id", row.id)
        addProperty("number", row.number)
        if (!row.cachedName.isNullOrEmpty()) addProperty("cachedName", row.cachedName)
        addProperty("type", mapCallType(row.typeCode))
        addProperty("date", row.date)
        addProperty("durationSec", row.durationSec.coerceAtLeast(0L))
        if (row.simNumber != null && row.simNumber in 1..8) addProperty("simNumber", row.simNumber)
        if (row.subscriptionId != null) addProperty("subscriptionId", row.subscriptionId)
        addProperty("isRead", row.isRead)
    }

    fun serializeSmsLogRow(row: SmsLogRow, maxBodyLength: Int): JsonObject {
        val (body, bodyTruncated) = truncateBody(row.body, maxBodyLength)
        return JsonObject().apply {
            addProperty("id", row.id)
            addProperty("threadId", row.threadId)
            addProperty("address", row.address)
            addProperty("body", body)
            addProperty("box", mapSmsBox(row.boxCode))
            addProperty("date", row.date)
            if (row.dateSent != null && row.dateSent > 0L) addProperty("dateSent", row.dateSent)
            addProperty("read", row.read)
            addProperty("seen", row.seen)
            if (row.simNumber != null && row.simNumber in 1..8) addProperty("simNumber", row.simNumber)
            if (row.subscriptionId != null) addProperty("subscriptionId", row.subscriptionId)
            addProperty("bodyTruncated", bodyTruncated)
        }
    }

    private fun <T> assemblePagedResult(
        rows: Iterator<T>,
        limit: Int,
        maxBytes: Int,
        dateOf: (T) -> Long,
        idOf: (T) -> Long,
        serialize: (T) -> JsonObject,
    ): JsonObject {
        val entries = JsonArray()
        var entriesContentBytes = 0
        var hasMore = false
        var truncated = false
        var latestDate: Long? = null
        var latestId: Long? = null

        while (rows.hasNext()) {
            if (entries.size() >= limit) {
                hasMore = true
                break
            }
            val row = rows.next()
            val entryJson = serialize(row)
            val entryBytes = entryJson.toString().toByteArray(StandardCharsets.UTF_8).size
            val addedBytes = entryBytes + if (entries.size() > 0) 1 else 0
            val rowDate = dateOf(row)
            val rowId = idOf(row)
            val (candDate, candId) = if (isHigher(rowDate, rowId, latestDate, latestId)) {
                rowDate to rowId
            } else {
                latestDate!! to latestId!!
            }
            val wrapperBytes = maxWrapperBytes(candDate, candId)
            if (wrapperBytes + entriesContentBytes + addedBytes > maxBytes) {
                hasMore = true
                truncated = true
                break
            }
            entries.add(entryJson)
            entriesContentBytes += addedBytes
            latestDate = candDate
            latestId = candId
        }

        return JsonObject().apply {
            add("entries", entries)
            addProperty("hasMore", hasMore)
            addProperty("truncated", truncated)
            if (latestDate != null) addProperty("latestDate", latestDate) else add("latestDate", JsonNull.INSTANCE)
            if (latestId != null) addProperty("latestId", latestId) else add("latestId", JsonNull.INSTANCE)
        }
    }

    private fun maxWrapperBytes(latestDate: Long, latestId: Long): Int =
        """{"entries":[],"hasMore":false,"truncated":false,"latestDate":$latestDate,"latestId":$latestId}""".length

    private fun isHigher(date: Long, id: Long, currentDate: Long?, currentId: Long?): Boolean {
        if (currentDate == null || currentId == null) return true
        return date > currentDate || (date == currentDate && id > currentId)
    }

    private fun matchesWindow(date: Long, id: Long, since: Long?, until: Long?, afterId: Long?): Boolean {
        if (since != null && afterId != null) {
            if (!(date > since || (date == since && id > afterId))) return false
        } else if (since != null) {
            if (date < since) return false
        } else if (afterId != null) {
            if (id <= afterId) return false
        }
        if (until != null && date > until) return false
        return true
    }

    private fun appendWindowClauses(
        clauses: MutableList<String>,
        args: MutableList<String>,
        since: Long?,
        until: Long?,
        afterId: Long?,
    ) {
        if (since != null && afterId != null) {
            clauses.add("(date > ? OR (date = ? AND _id > ?))")
            args.add(since.toString())
            args.add(since.toString())
            args.add(afterId.toString())
        } else if (since != null) {
            clauses.add("date >= ?")
            args.add(since.toString())
        } else if (afterId != null) {
            clauses.add("_id > ?")
            args.add(afterId.toString())
        }
        if (until != null) {
            clauses.add("date <= ?")
            args.add(until.toString())
        }
    }

    private fun sortOrderFor(order: String): String =
        if (order == "asc") "date ASC, _id ASC" else "date DESC, _id DESC"

    private fun checkAllowedKeys(params: JsonObject, allowed: Set<String>, label: String) {
        for (key in params.keySet()) {
            if (key !in allowed) throw IllegalArgumentException("Unknown $label parameter: $key")
        }
    }

    private fun optionalNonNegLong(params: JsonObject, key: String): Long? {
        if (!params.has(key)) return null
        val value = parseExactLong(params.get(key), key)
        if (value < 0L) throw IllegalArgumentException("Invalid $key")
        return value
    }

    private fun optionalIntInRange(params: JsonObject, key: String, min: Int, max: Int, defaultValue: Int): Int {
        if (!params.has(key)) return defaultValue
        val value = parseExactLong(params.get(key), key)
        if (value < min.toLong() || value > max.toLong()) throw IllegalArgumentException("Invalid $key")
        return value.toInt()
    }

    private fun optionalEnum(
        params: JsonObject,
        key: String,
        allowed: Set<String>,
        defaultValue: String,
        label: String,
    ): String {
        if (!params.has(key)) return defaultValue
        val el = params.get(key)
        if (el == null || !el.isJsonPrimitive || !el.asJsonPrimitive.isString) {
            throw IllegalArgumentException("Invalid $label")
        }
        val value = el.asString
        if (value !in allowed) throw IllegalArgumentException("Invalid $label")
        return value
    }

    private fun optionalCleanString(params: JsonObject, key: String, min: Int, max: Int): String? {
        if (!params.has(key)) return null
        val el = params.get(key)
        if (el == null || !el.isJsonPrimitive || !el.asJsonPrimitive.isString) {
            throw IllegalArgumentException("Invalid $key")
        }
        val value = el.asString
        if (value.length < min || value.length > max || value.any { it == '\r' || it == '\n' || it == '\u0000' }) {
            throw IllegalArgumentException("Invalid $key")
        }
        return value
    }

    private fun parseExactLong(el: JsonElement?, key: String): Long {
        if (el == null || el.isJsonNull || !el.isJsonPrimitive || !el.asJsonPrimitive.isNumber) {
            throw IllegalArgumentException("Invalid $key")
        }
        val num = el.asJsonPrimitive.asNumber
        if (num is Float || num is Double) {
            throw IllegalArgumentException("Invalid $key")
        }
        val raw = num.toString()
        if (raw.contains('.') || raw.contains('e') || raw.contains('E')) {
            throw IllegalArgumentException("Invalid $key")
        }
        return try {
            BigDecimal(raw).longValueExact()
        } catch (_: Exception) {
            throw IllegalArgumentException("Invalid $key")
        }
    }
}
