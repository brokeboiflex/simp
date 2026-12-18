package com.anytech.simp.providers.signals

import android.annotation.SuppressLint
import android.content.Context
import android.database.Cursor
import android.provider.Telephony
import com.google.gson.JsonObject

/** Reads Android Telephony.Sms entries using parameterized SQL queries and bounded pagination. */
internal object SmsLogReader {
    private val PROJECTION_WITH_SUB = arrayOf(
        Telephony.Sms._ID,
        Telephony.Sms.THREAD_ID,
        Telephony.Sms.ADDRESS,
        Telephony.Sms.BODY,
        Telephony.Sms.TYPE,
        Telephony.Sms.DATE,
        Telephony.Sms.DATE_SENT,
        Telephony.Sms.READ,
        Telephony.Sms.SEEN,
        Telephony.Sms.SUBSCRIPTION_ID,
    )

    private val PROJECTION_FALLBACK = arrayOf(
        Telephony.Sms._ID,
        Telephony.Sms.THREAD_ID,
        Telephony.Sms.ADDRESS,
        Telephony.Sms.BODY,
        Telephony.Sms.TYPE,
        Telephony.Sms.DATE,
        Telephony.Sms.DATE_SENT,
        Telephony.Sms.READ,
        Telephony.Sms.SEEN,
    )

    @SuppressLint("MissingPermission")
    fun read(context: Context, query: LogQuery.SmsLogQuery): JsonObject {
        if (!SignalsSetup.hasSmsLogPermission(context)) {
            throw SecurityException("READ_SMS permission is required")
        }
        val sql = LogQuery.buildSmsLogSql(query)
        val simMappings = SignalsCollector.resolveActiveSimMappings(context)
        val cursor = queryCursor(context, sql)
            ?: return LogQuery.assembleSmsLogResult(emptyList<LogQuery.SmsLogRow>().iterator(), query.limit, query.maxBodyLength)

        return cursor.use { c ->
            val idIdx = c.getColumnIndex(Telephony.Sms._ID)
            val threadIdIdx = c.getColumnIndex(Telephony.Sms.THREAD_ID)
            val addressIdx = c.getColumnIndex(Telephony.Sms.ADDRESS)
            val bodyIdx = c.getColumnIndex(Telephony.Sms.BODY)
            val typeIdx = c.getColumnIndex(Telephony.Sms.TYPE)
            val dateIdx = c.getColumnIndex(Telephony.Sms.DATE)
            val dateSentIdx = c.getColumnIndex(Telephony.Sms.DATE_SENT)
            val readIdx = c.getColumnIndex(Telephony.Sms.READ)
            val seenIdx = c.getColumnIndex(Telephony.Sms.SEEN)
            val subIdIdx = c.getColumnIndex(Telephony.Sms.SUBSCRIPTION_ID)

            val iterator = object : Iterator<LogQuery.SmsLogRow> {
                private var moved = false
                private var hasRow = false

                override fun hasNext(): Boolean {
                    if (!moved) {
                        hasRow = c.moveToNext()
                        moved = true
                    }
                    return hasRow
                }

                override fun next(): LogQuery.SmsLogRow {
                    if (!hasNext()) throw NoSuchElementException()
                    moved = false
                    return readRow(
                        c,
                        idIdx,
                        threadIdIdx,
                        addressIdx,
                        bodyIdx,
                        typeIdx,
                        dateIdx,
                        dateSentIdx,
                        readIdx,
                        seenIdx,
                        subIdIdx,
                        simMappings,
                    )
                }
            }
            LogQuery.assembleSmsLogResult(iterator, query.limit, query.maxBodyLength)
        }
    }

    private fun queryCursor(context: Context, sql: LogQuery.SqlQuery): Cursor? {
        return try {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                PROJECTION_WITH_SUB,
                sql.selection,
                sql.selectionArgsArray(),
                sql.sortOrder,
            )
        } catch (e: Exception) {
            if (e is SecurityException) throw e
            // Some customized OEM SMS providers omit the sub_id column.
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                PROJECTION_FALLBACK,
                sql.selection,
                sql.selectionArgsArray(),
                sql.sortOrder,
            )
        }
    }

    private fun readRow(
        c: Cursor,
        idIdx: Int,
        threadIdIdx: Int,
        addressIdx: Int,
        bodyIdx: Int,
        typeIdx: Int,
        dateIdx: Int,
        dateSentIdx: Int,
        readIdx: Int,
        seenIdx: Int,
        subIdIdx: Int,
        simMappings: SignalsCollector.SimMappings,
    ): LogQuery.SmsLogRow {
        val id = if (idIdx >= 0 && !c.isNull(idIdx)) c.getLong(idIdx).coerceAtLeast(0L) else 0L
        val threadId = if (threadIdIdx >= 0 && !c.isNull(threadIdIdx)) c.getLong(threadIdIdx).coerceAtLeast(0L) else 0L
        val address = if (addressIdx >= 0 && !c.isNull(addressIdx)) c.getString(addressIdx).orEmpty() else ""
        val body = if (bodyIdx >= 0 && !c.isNull(bodyIdx)) c.getString(bodyIdx).orEmpty() else ""
        val boxCode = if (typeIdx >= 0 && !c.isNull(typeIdx)) c.getInt(typeIdx) else 0
        val date = if (dateIdx >= 0 && !c.isNull(dateIdx)) c.getLong(dateIdx).coerceAtLeast(0L) else 0L
        val dateSent = if (dateSentIdx >= 0 && !c.isNull(dateSentIdx)) {
            c.getLong(dateSentIdx).takeIf { it > 0L }
        } else {
            null
        }
        val read = if (readIdx >= 0 && !c.isNull(readIdx)) c.getInt(readIdx) != 0 else false
        val seen = if (seenIdx >= 0 && !c.isNull(seenIdx)) c.getInt(seenIdx) != 0 else false
        val subscriptionId = if (subIdIdx >= 0 && !c.isNull(subIdIdx)) {
            c.getInt(subIdIdx).takeIf { it >= 0 }
        } else {
            null
        }
        val simNumber = simMappings.simNumberForSubId(subscriptionId)
        return LogQuery.SmsLogRow(
            id = id,
            threadId = threadId,
            address = address,
            body = body,
            boxCode = boxCode,
            date = date,
            dateSent = dateSent,
            read = read,
            seen = seen,
            simNumber = simNumber,
            subscriptionId = subscriptionId,
        )
    }
}
