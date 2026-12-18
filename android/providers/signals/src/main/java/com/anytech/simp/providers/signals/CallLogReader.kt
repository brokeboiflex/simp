package com.anytech.simp.providers.signals

import android.annotation.SuppressLint
import android.content.Context
import android.database.Cursor
import android.provider.CallLog
import com.google.gson.JsonObject

/** Reads Android CallLog entries using parameterized SQL queries and bounded pagination. */
internal object CallLogReader {
    private val PROJECTION = arrayOf(
        CallLog.Calls._ID,
        CallLog.Calls.NUMBER,
        CallLog.Calls.CACHED_NAME,
        CallLog.Calls.TYPE,
        CallLog.Calls.DATE,
        CallLog.Calls.DURATION,
        CallLog.Calls.PHONE_ACCOUNT_ID,
        CallLog.Calls.IS_READ,
    )

    @SuppressLint("MissingPermission")
    fun read(context: Context, query: LogQuery.CallLogQuery): JsonObject {
        if (!SignalsSetup.hasCallLogPermission(context)) {
            throw SecurityException("READ_CALL_LOG permission is required")
        }
        val sql = LogQuery.buildCallLogSql(query)
        val simMappings = SignalsCollector.resolveActiveSimMappings(context)
        val cursor = context.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            PROJECTION,
            sql.selection,
            sql.selectionArgsArray(),
            sql.sortOrder,
        ) ?: return LogQuery.assembleCallLogResult(emptyList<LogQuery.CallLogRow>().iterator(), query.limit)

        return cursor.use { c ->
            val idIdx = c.getColumnIndex(CallLog.Calls._ID)
            val numberIdx = c.getColumnIndex(CallLog.Calls.NUMBER)
            val cachedNameIdx = c.getColumnIndex(CallLog.Calls.CACHED_NAME)
            val typeIdx = c.getColumnIndex(CallLog.Calls.TYPE)
            val dateIdx = c.getColumnIndex(CallLog.Calls.DATE)
            val durationIdx = c.getColumnIndex(CallLog.Calls.DURATION)
            val accountIdIdx = c.getColumnIndex(CallLog.Calls.PHONE_ACCOUNT_ID)
            val isReadIdx = c.getColumnIndex(CallLog.Calls.IS_READ)

            val iterator = object : Iterator<LogQuery.CallLogRow> {
                private var moved = false
                private var hasRow = false

                override fun hasNext(): Boolean {
                    if (!moved) {
                        hasRow = c.moveToNext()
                        moved = true
                    }
                    return hasRow
                }

                override fun next(): LogQuery.CallLogRow {
                    if (!hasNext()) throw NoSuchElementException()
                    moved = false
                    return readRow(c, idIdx, numberIdx, cachedNameIdx, typeIdx, dateIdx, durationIdx, accountIdIdx, isReadIdx, simMappings)
                }
            }
            LogQuery.assembleCallLogResult(iterator, query.limit)
        }
    }

    private fun readRow(
        c: Cursor,
        idIdx: Int,
        numberIdx: Int,
        cachedNameIdx: Int,
        typeIdx: Int,
        dateIdx: Int,
        durationIdx: Int,
        accountIdIdx: Int,
        isReadIdx: Int,
        simMappings: SignalsCollector.SimMappings,
    ): LogQuery.CallLogRow {
        val id = if (idIdx >= 0 && !c.isNull(idIdx)) c.getLong(idIdx).coerceAtLeast(0L) else 0L
        val number = if (numberIdx >= 0 && !c.isNull(numberIdx)) c.getString(numberIdx).orEmpty() else ""
        val cachedName = if (cachedNameIdx >= 0 && !c.isNull(cachedNameIdx)) c.getString(cachedNameIdx) else null
        val typeCode = if (typeIdx >= 0 && !c.isNull(typeIdx)) c.getInt(typeIdx) else 0
        val date = if (dateIdx >= 0 && !c.isNull(dateIdx)) c.getLong(dateIdx).coerceAtLeast(0L) else 0L
        val durationSec = if (durationIdx >= 0 && !c.isNull(durationIdx)) c.getLong(durationIdx).coerceAtLeast(0L) else 0L
        val accountId = if (accountIdIdx >= 0 && !c.isNull(accountIdIdx)) c.getString(accountIdIdx) else null
        val (simNumber, subscriptionId) = simMappings.resolvePhoneAccountId(accountId)
        val isRead = if (isReadIdx >= 0 && !c.isNull(isReadIdx)) c.getInt(isReadIdx) != 0 else false
        return LogQuery.CallLogRow(
            id = id,
            number = number,
            cachedName = cachedName,
            typeCode = typeCode,
            date = date,
            durationSec = durationSec,
            simNumber = simNumber,
            subscriptionId = subscriptionId,
            isRead = isRead,
        )
    }
}
