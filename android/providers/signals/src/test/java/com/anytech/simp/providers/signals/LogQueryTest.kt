package com.anytech.simp.providers.signals

import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.charset.StandardCharsets

class LogQueryTest {
    private fun json(raw: String): JsonObject = JsonParser.parseString(raw).asJsonObject

    private fun assertIllegal(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun statusParamsAcceptsEmptyAndRejectsUnknownKeys() {
        LogQuery.validateStatusParams(JsonObject())
        assertIllegal { LogQuery.validateStatusParams(json("""{"extra":1}""")) }
    }

    @Test
    fun callLogQueryParsesDefaultsAndFullValidParams() {
        val defaults = LogQuery.parseCallLogQuery(JsonObject())
        assertNull(defaults.since)
        assertNull(defaults.until)
        assertNull(defaults.afterId)
        assertEquals("all", defaults.type)
        assertNull(defaults.number)
        assertEquals(50, defaults.limit)
        assertEquals("desc", defaults.order)

        val full = LogQuery.parseCallLogQuery(
            json("""{"since":1000,"until":2000,"afterId":42,"type":"missed","number":"+15551234567","limit":100,"order":"asc"}"""),
        )
        assertEquals(1000L, full.since)
        assertEquals(2000L, full.until)
        assertEquals(42L, full.afterId)
        assertEquals("missed", full.type)
        assertEquals("+15551234567", full.number)
        assertEquals(100, full.limit)
        assertEquals("asc", full.order)

        for (type in listOf("incoming", "outgoing", "missed", "rejected", "blocked", "voicemail", "all")) {
            assertEquals(type, LogQuery.parseCallLogQuery(json("""{"type":"$type"}""")).type)
        }
    }

    @Test
    fun callLogQueryRejectsInvalidParams() {
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"since":2000,"until":1000}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"since":-1}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"until":-5}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"afterId":-1}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"since":12.5}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"since":12.0}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"since":1e3}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"since":"1000"}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"since":null}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"limit":0}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"limit":101}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"limit":10.5}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(JsonObject().apply { addProperty("limit", 10.0) }) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"order":"newest"}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"type":"unknown"}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"number":""}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"number":"${"1".repeat(65)}"}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(JsonObject().apply { addProperty("number", "+123\n456") }) }
        assertIllegal { LogQuery.parseCallLogQuery(JsonObject().apply { addProperty("number", "+123\r456") }) }
        assertIllegal { LogQuery.parseCallLogQuery(JsonObject().apply { addProperty("number", "+123\u0000456") }) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"number":123}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"type":null}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"order":42}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"since":99999999999999999999999}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"until":99999999999999999999999}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"afterId":99999999999999999999999}""")) }
        assertIllegal { LogQuery.parseCallLogQuery(json("""{"unknownKey":true}""")) }
    }

    @Test
    fun smsLogQueryParsesValidAndRejectsInvalidParams() {
        val defaults = LogQuery.parseSmsLogQuery(JsonObject())
        assertEquals("all", defaults.box)
        assertNull(defaults.address)
        assertEquals(50, defaults.limit)
        assertEquals("desc", defaults.order)
        assertEquals(1000, defaults.maxBodyLength)

        val zeroBody = LogQuery.parseSmsLogQuery(json("""{"maxBodyLength":0,"box":"inbox","address":"+1555","limit":1,"order":"asc"}"""))
        assertEquals(0, zeroBody.maxBodyLength)
        assertEquals("inbox", zeroBody.box)
        assertEquals("+1555", zeroBody.address)
        assertEquals(1, zeroBody.limit)
        assertEquals("asc", zeroBody.order)

        assertEquals(2000, LogQuery.parseSmsLogQuery(json("""{"maxBodyLength":2000}""")).maxBodyLength)

        for (box in listOf("inbox", "sent", "draft", "outbox", "failed", "all")) {
            assertEquals(box, LogQuery.parseSmsLogQuery(json("""{"box":"$box"}""")).box)
        }

        assertIllegal { LogQuery.parseSmsLogQuery(json("""{"box":"queued"}""")) }
        assertIllegal { LogQuery.parseSmsLogQuery(json("""{"maxBodyLength":-1}""")) }
        assertIllegal { LogQuery.parseSmsLogQuery(json("""{"maxBodyLength":2001}""")) }
        assertIllegal { LogQuery.parseSmsLogQuery(json("""{"maxBodyLength":10.5}""")) }
        assertIllegal { LogQuery.parseSmsLogQuery(json("""{"since":500,"until":499}""")) }
        assertIllegal { LogQuery.parseSmsLogQuery(json("""{"limit":0}""")) }
        assertIllegal { LogQuery.parseSmsLogQuery(json("""{"limit":101}""")) }
        assertIllegal { LogQuery.parseSmsLogQuery(json("""{"address":""}""")) }
        assertIllegal { LogQuery.parseSmsLogQuery(json("""{"address":"${"a".repeat(65)}"}""")) }
        assertIllegal { LogQuery.parseSmsLogQuery(JsonObject().apply { addProperty("address", "foo\nbar") }) }
        assertIllegal { LogQuery.parseSmsLogQuery(JsonObject().apply { addProperty("address", "foo\rbar") }) }
        assertIllegal { LogQuery.parseSmsLogQuery(JsonObject().apply { addProperty("address", "foo\u0000bar") }) }
        assertIllegal { LogQuery.parseSmsLogQuery(json("""{"address":true}""")) }
        assertIllegal { LogQuery.parseSmsLogQuery(json("""{"box":null}""")) }
        assertIllegal { LogQuery.parseSmsLogQuery(json("""{"box":[]}""")) }
        assertIllegal { LogQuery.parseSmsLogQuery(json("""{"since":99999999999999999999999}""")) }
        assertIllegal { LogQuery.parseSmsLogQuery(json("""{"until":99999999999999999999999}""")) }
        assertIllegal { LogQuery.parseSmsLogQuery(json("""{"afterId":99999999999999999999999}""")) }
        assertIllegal { LogQuery.parseSmsLogQuery(json("""{"bogus":1}""")) }
    }

    @Test
    fun sqlBuildersUseParameterizedPlaceholdersAndDeterministicSortOrder() {
        val emptySql = LogQuery.buildCallLogSql(LogQuery.CallLogQuery())
        assertNull(emptySql.selection)
        assertTrue(emptySql.selectionArgs.isEmpty())
        assertNull(emptySql.selectionArgsArray())
        assertEquals("date DESC, _id DESC", emptySql.sortOrder)

        val inclusive = LogQuery.buildCallLogSql(LogQuery.CallLogQuery(since = 1000L, until = 2000L, order = "asc"))
        assertEquals("date >= ? AND date <= ?", inclusive.selection)
        assertEquals(listOf("1000", "2000"), inclusive.selectionArgs)
        assertEquals("date ASC, _id ASC", inclusive.sortOrder)

        val composite = LogQuery.buildCallLogSql(
            LogQuery.CallLogQuery(
                since = 1000L,
                until = 2000L,
                afterId = 77L,
                type = "outgoing",
                number = "' OR 1=1 --",
                order = "asc",
            ),
        )
        assertEquals("(date > ? OR (date = ? AND _id > ?)) AND date <= ? AND type = ? AND number = ?", composite.selection)
        assertEquals(listOf("1000", "1000", "77", "2000", "2", "' OR 1=1 --"), composite.selectionArgs)
        assertFalse(composite.selection!!.contains("OR 1=1"))

        val afterIdOnly = LogQuery.buildSmsLogSql(
            LogQuery.SmsLogQuery(
                afterId = 55L,
                box = "sent",
                address = "'; DROP TABLE sms;--",
                order = "desc",
            ),
        )
        assertEquals("_id > ? AND type = ? AND address = ?", afterIdOnly.selection)
        assertEquals(listOf("55", "2", "'; DROP TABLE sms;--"), afterIdOnly.selectionArgs)
        assertEquals("date DESC, _id DESC", afterIdOnly.sortOrder)
        assertFalse(afterIdOnly.selection!!.contains("DROP TABLE"))
    }

    @Test
    fun androidTypeAndBoxMappersMatchSpec() {
        assertEquals("incoming", LogQuery.mapCallType(1))
        assertEquals("outgoing", LogQuery.mapCallType(2))
        assertEquals("missed", LogQuery.mapCallType(3))
        assertEquals("voicemail", LogQuery.mapCallType(4))
        assertEquals("rejected", LogQuery.mapCallType(5))
        assertEquals("blocked", LogQuery.mapCallType(6))
        assertEquals("unknown", LogQuery.mapCallType(99))

        assertEquals(1, LogQuery.callTypeCode("incoming"))
        assertEquals(2, LogQuery.callTypeCode("outgoing"))
        assertEquals(3, LogQuery.callTypeCode("missed"))
        assertEquals(4, LogQuery.callTypeCode("voicemail"))
        assertEquals(5, LogQuery.callTypeCode("rejected"))
        assertEquals(6, LogQuery.callTypeCode("blocked"))
        assertNull(LogQuery.callTypeCode("all"))

        assertEquals("inbox", LogQuery.mapSmsBox(1))
        assertEquals("sent", LogQuery.mapSmsBox(2))
        assertEquals("draft", LogQuery.mapSmsBox(3))
        assertEquals("outbox", LogQuery.mapSmsBox(4))
        assertEquals("failed", LogQuery.mapSmsBox(5))
        assertEquals("queued", LogQuery.mapSmsBox(6))
        assertEquals("unknown", LogQuery.mapSmsBox(99))

        assertEquals(1, LogQuery.smsBoxCode("inbox"))
        assertEquals(2, LogQuery.smsBoxCode("sent"))
        assertEquals(3, LogQuery.smsBoxCode("draft"))
        assertEquals(4, LogQuery.smsBoxCode("outbox"))
        assertEquals(5, LogQuery.smsBoxCode("failed"))
        assertNull(LogQuery.smsBoxCode("all"))
    }

    @Test
    fun paginationAdvancesCompositeCursorAcrossSameMillisecondBoundaries() {
        val rows = listOf(
            LogQuery.CallLogRow(10L, "+1111", "Alice", LogQuery.CALL_INCOMING, 1000L, 12L, 1, 1, true),
            LogQuery.CallLogRow(11L, "+2222", null, LogQuery.CALL_OUTGOING, 1000L, 30L, 2, 2, true),
            LogQuery.CallLogRow(12L, "+3333", "Bob", LogQuery.CALL_MISSED, 1000L, 0L, 1, 1, false),
            LogQuery.CallLogRow(13L, "+4444", null, LogQuery.CALL_REJECTED, 2000L, 0L, null, null, false),
        )

        // Ascending pagination with limit=2 splits same-millisecond rows across pages cleanly.
        val page1 = LogQuery.queryCallLogInMemory(rows, LogQuery.CallLogQuery(limit = 2, order = "asc"))
        assertEquals(2, page1.getAsJsonArray("entries").size())
        assertTrue(page1.get("hasMore").asBoolean)
        assertFalse(page1.get("truncated").asBoolean)
        assertEquals(1000L, page1.get("latestDate").asLong)
        assertEquals(11L, page1.get("latestId").asLong)
        assertEquals(10L, page1.getAsJsonArray("entries")[0].asJsonObject.get("id").asLong)
        assertEquals(11L, page1.getAsJsonArray("entries")[1].asJsonObject.get("id").asLong)

        val page2 = LogQuery.queryCallLogInMemory(
            rows,
            LogQuery.CallLogQuery(
                since = page1.get("latestDate").asLong,
                afterId = page1.get("latestId").asLong,
                limit = 2,
                order = "asc",
            ),
        )
        assertEquals(2, page2.getAsJsonArray("entries").size())
        assertFalse(page2.get("hasMore").asBoolean)
        assertFalse(page2.get("truncated").asBoolean)
        assertEquals(2000L, page2.get("latestDate").asLong)
        assertEquals(13L, page2.get("latestId").asLong)
        assertEquals(12L, page2.getAsJsonArray("entries")[0].asJsonObject.get("id").asLong)
        assertEquals(13L, page2.getAsJsonArray("entries")[1].asJsonObject.get("id").asLong)

        val page3 = LogQuery.queryCallLogInMemory(
            rows,
            LogQuery.CallLogQuery(
                since = page2.get("latestDate").asLong,
                afterId = page2.get("latestId").asLong,
                limit = 2,
                order = "asc",
            ),
        )
        assertEquals(0, page3.getAsJsonArray("entries").size())
        assertFalse(page3.get("hasMore").asBoolean)
        assertFalse(page3.get("truncated").asBoolean)
        assertEquals(JsonNull.INSTANCE, page3.get("latestDate"))
        assertEquals(JsonNull.INSTANCE, page3.get("latestId"))

        // Descending order still reports the highest (date, id) — the first entry.
        val desc = LogQuery.queryCallLogInMemory(rows, LogQuery.CallLogQuery(limit = 3, order = "desc"))
        assertEquals(3, desc.getAsJsonArray("entries").size())
        assertTrue(desc.get("hasMore").asBoolean)
        assertEquals(2000L, desc.get("latestDate").asLong)
        assertEquals(13L, desc.get("latestId").asLong)
        assertEquals(13L, desc.getAsJsonArray("entries")[0].asJsonObject.get("id").asLong)
        assertEquals(12L, desc.getAsJsonArray("entries")[1].asJsonObject.get("id").asLong)
        assertEquals(11L, desc.getAsJsonArray("entries")[2].asJsonObject.get("id").asLong)
    }

    @Test
    fun inclusiveBoundsAndFiltersWorkForBothCallAndSmsLogs() {
        val calls = listOf(
            LogQuery.CallLogRow(1L, "+1000", null, LogQuery.CALL_INCOMING, 999L, 5L, 1, 1, true),
            LogQuery.CallLogRow(2L, "+1000", "Exact", LogQuery.CALL_INCOMING, 1000L, 10L, 1, 1, true),
            LogQuery.CallLogRow(3L, "+2000", null, LogQuery.CALL_INCOMING, 1500L, 15L, 1, 1, true),
            LogQuery.CallLogRow(4L, "+1000", null, LogQuery.CALL_OUTGOING, 2000L, 20L, 1, 1, true),
            LogQuery.CallLogRow(5L, "+1000", null, LogQuery.CALL_INCOMING, 2000L, 25L, 1, 1, true),
            LogQuery.CallLogRow(6L, "+1000", null, LogQuery.CALL_INCOMING, 2001L, 30L, 1, 1, true),
        )
        val filtered = LogQuery.queryCallLogInMemory(
            calls,
            LogQuery.CallLogQuery(since = 1000L, until = 2000L, type = "incoming", number = "+1000", order = "asc"),
        )
        val entries = filtered.getAsJsonArray("entries")
        assertEquals(2, entries.size())
        assertEquals(2L, entries[0].asJsonObject.get("id").asLong)
        assertEquals(5L, entries[1].asJsonObject.get("id").asLong)
        assertEquals("Exact", entries[0].asJsonObject.get("cachedName").asString)
        assertFalse(entries[1].asJsonObject.has("cachedName"))
    }

    @Test
    fun byteBudgetTruncatesOversizedSmsResultSafelyUnder100KiB() {
        val bigBody = "x".repeat(2000)
        val rows = (1L..80L).map { id ->
            LogQuery.SmsLogRow(
                id = id,
                threadId = 10L,
                address = "+15550001111",
                body = bigBody,
                boxCode = LogQuery.SMS_INBOX,
                date = 1_700_000_000_000L + id,
                dateSent = 1_700_000_000_000L + id - 10,
                read = true,
                seen = true,
                simNumber = 1,
                subscriptionId = 1,
            )
        }

        val page1 = LogQuery.querySmsLogInMemory(
            rows,
            LogQuery.SmsLogQuery(limit = 100, order = "asc", maxBodyLength = 2000),
        )
        val bytes = page1.toString().toByteArray(StandardCharsets.UTF_8).size
        assertTrue("Expected <= 102400 bytes, got $bytes", bytes <= LogQuery.MAX_RESULT_BYTES)
        assertTrue("Expected well below 128 KiB wire cap, got $bytes", bytes < 131_072)
        assertTrue(page1.get("hasMore").asBoolean)
        assertTrue(page1.get("truncated").asBoolean)

        val entries1 = page1.getAsJsonArray("entries")
        assertTrue(entries1.size() in 1..79)
        assertNotNull(page1.get("latestDate").asLong)
        assertNotNull(page1.get("latestId").asLong)

        // Advancing with (latestDate, latestId) retrieves the remaining entries without loss.
        val page2 = LogQuery.querySmsLogInMemory(
            rows,
            LogQuery.SmsLogQuery(
                since = page1.get("latestDate").asLong,
                afterId = page1.get("latestId").asLong,
                limit = 100,
                order = "asc",
                maxBodyLength = 2000,
            ),
        )
        val bytes2 = page2.toString().toByteArray(StandardCharsets.UTF_8).size
        assertTrue(bytes2 <= LogQuery.MAX_RESULT_BYTES)
        assertFalse(page2.get("hasMore").asBoolean)
        assertFalse(page2.get("truncated").asBoolean)
        assertEquals(80, entries1.size() + page2.getAsJsonArray("entries").size())
    }

    @Test
    fun smsBodyTruncationIsSurrogatePairSafeIncludingZeroLength() {
        assertEquals("" to true, LogQuery.truncateBody("hello", 0))
        assertEquals("" to false, LogQuery.truncateBody("", 0))
        assertEquals("hello" to false, LogQuery.truncateBody("hello", 5))
        assertEquals("hello" to true, LogQuery.truncateBody("hello world", 5))

        val emoji = "\uD83D\uDE00" // 2 UTF-16 code units (high + low surrogate)
        val mixed = "a${emoji}b" // length 4: 'a', high, low, 'b'
        val cutInsideEmoji = LogQuery.truncateBody(mixed, 2)
        assertEquals("a", cutInsideEmoji.first)
        assertTrue(cutInsideEmoji.second)
        assertFalse(Character.isHighSurrogate(cutInsideEmoji.first.last()))

        val cutAfterEmoji = LogQuery.truncateBody(mixed, 3)
        assertEquals("a$emoji", cutAfterEmoji.first)
        assertTrue(cutAfterEmoji.second)

        val emojiOnlyMax1 = LogQuery.truncateBody(emoji, 1)
        assertEquals("", emojiOnlyMax1.first)
        assertTrue(emojiOnlyMax1.second)

        val row = LogQuery.SmsLogRow(
            id = 1L,
            threadId = 2L,
            address = "+1555",
            body = mixed,
            boxCode = LogQuery.SMS_INBOX,
            date = 1000L,
            dateSent = null,
            read = false,
            seen = false,
            simNumber = 1,
            subscriptionId = 1,
        )
        val serializedZero = LogQuery.serializeSmsLogRow(row, 0)
        assertEquals("", serializedZero.get("body").asString)
        assertTrue(serializedZero.get("bodyTruncated").asBoolean)
        assertFalse(serializedZero.has("dateSent"))
    }

    @Test
    fun simMappingsResolveSubIdIccIdAndPhoneAccountHandleId() {
        val mappings = SignalsCollector.SimMappings(
            subIdToSimNumber = mapOf(3 to 1, 7 to 2),
            iccIdToSubAndSlot = mapOf("89014103211118510720" to (3 to 1)),
            accountIdToSubAndSlot = mapOf("telecom-handle-sim2" to (7 to 2)),
        )
        assertEquals(1 to 3, mappings.resolvePhoneAccountId("3"))
        assertEquals(2 to 7, mappings.resolvePhoneAccountId("telecom-handle-sim2"))
        assertEquals(1 to 3, mappings.resolvePhoneAccountId("89014103211118510720F"))
        assertEquals(null to 99, mappings.resolvePhoneAccountId("99"))
        assertEquals(null to null, mappings.resolvePhoneAccountId("unknown-account"))
        assertEquals(null to null, mappings.resolvePhoneAccountId(null))
        assertEquals(2, mappings.simNumberForSubId(7))
        assertNull(mappings.simNumberForSubId(99))
    }

    @Test
    fun smsLogInMemoryFiltersBoxAddressInclusiveBoundsAfterIdAndDescCompositeCursor() {
        val smsRows = listOf(
            LogQuery.SmsLogRow(1L, 10L, "+1000", "m1", LogQuery.SMS_INBOX, 0L, null, true, true, 1, 1),
            LogQuery.SmsLogRow(2L, 10L, "+1000", "m2", LogQuery.SMS_INBOX, 1000L, 999L, true, true, 1, 1),
            LogQuery.SmsLogRow(3L, 10L, "+1000", "m3", LogQuery.SMS_SENT, 1000L, 1000L, true, true, 1, 1),
            LogQuery.SmsLogRow(4L, 10L, "+2000", "m4", LogQuery.SMS_INBOX, 1000L, 1000L, true, true, 2, 2),
            LogQuery.SmsLogRow(5L, 10L, "+1000", "m5", LogQuery.SMS_INBOX, 1000L, 1000L, false, false, 1, 1),
            LogQuery.SmsLogRow(6L, 10L, "+1000", "m6", LogQuery.SMS_INBOX, 2000L, 2000L, false, false, 1, 1),
        )

        // Box + address + inclusive since == until == 1000
        val sameInstant = LogQuery.querySmsLogInMemory(
            smsRows,
            LogQuery.SmsLogQuery(since = 1000L, until = 1000L, box = "inbox", address = "+1000", order = "asc"),
        )
        assertEquals(listOf(2L, 5L), sameInstant.getAsJsonArray("entries").map { it.asJsonObject.get("id").asLong })
        assertFalse(sameInstant.get("hasMore").asBoolean)

        // Boundary zero values: since = 0, until = 0 matches row at date = 0
        val zeroWindow = LogQuery.querySmsLogInMemory(
            smsRows,
            LogQuery.SmsLogQuery(since = 0L, until = 0L, order = "asc"),
        )
        assertEquals(listOf(1L), zeroWindow.getAsJsonArray("entries").map { it.asJsonObject.get("id").asLong })

        // afterId = 0 matches all rows with id > 0; afterId = 3 matches ids > 3
        val afterZero = LogQuery.querySmsLogInMemory(smsRows, LogQuery.SmsLogQuery(afterId = 0L, order = "asc"))
        assertEquals(6, afterZero.getAsJsonArray("entries").size())
        val afterIdOnly = LogQuery.querySmsLogInMemory(smsRows, LogQuery.SmsLogQuery(afterId = 3L, box = "inbox", order = "asc"))
        assertEquals(listOf(4L, 5L, 6L), afterIdOnly.getAsJsonArray("entries").map { it.asJsonObject.get("id").asLong })

        // order = "desc" combined with composite (since = 1000, afterId = 2) matches (1000, 3..5) and (2000, 6) in desc order
        val descComposite = LogQuery.querySmsLogInMemory(
            smsRows,
            LogQuery.SmsLogQuery(since = 1000L, afterId = 2L, box = "inbox", address = "+1000", order = "desc"),
        )
        assertEquals(listOf(6L, 5L), descComposite.getAsJsonArray("entries").map { it.asJsonObject.get("id").asLong })
        assertEquals(2000L, descComposite.get("latestDate").asLong)
        assertEquals(6L, descComposite.get("latestId").asLong)
    }

    @Test
    fun exactLimitVsLimitPlusOneDoesNotDeserializeLookaheadRowAndCallLogByteBudgetTruncates() {
        val rows = (1L..4L).map { id ->
            LogQuery.CallLogRow(id, "+1555000000$id", "Contact $id", LogQuery.CALL_INCOMING, 1000L + id, 15L, 1, 1, true)
        }

        // Exact limit: hasMore = false, truncated = false
        val exact = LogQuery.assembleCallLogResult(rows.iterator(), limit = 4)
        assertEquals(4, exact.getAsJsonArray("entries").size())
        assertFalse(exact.get("hasMore").asBoolean)
        assertFalse(exact.get("truncated").asBoolean)

        // limit + 1: hasMore = true, truncated = false, AND iterator.next() called ONLY `limit` times (lookahead row not deserialized)
        var nextCalls = 0
        val delegate = rows.iterator()
        val countingIterator = object : Iterator<LogQuery.CallLogRow> {
            override fun hasNext(): Boolean = delegate.hasNext()
            override fun next(): LogQuery.CallLogRow {
                nextCalls++
                return delegate.next()
            }
        }
        val limited = LogQuery.assembleCallLogResult(countingIterator, limit = 3)
        assertEquals(3, limited.getAsJsonArray("entries").size())
        assertTrue(limited.get("hasMore").asBoolean)
        assertFalse(limited.get("truncated").asBoolean)
        assertEquals("Lookahead row must not be deserialized", 3, nextCalls)

        // Tight maxBytes on assembleCallLogResult truncates cleanly within budget
        val tightBudget = 320
        val truncated = LogQuery.assembleCallLogResult(rows.iterator(), limit = 10, maxBytes = tightBudget)
        val bytes = truncated.toString().toByteArray(StandardCharsets.UTF_8).size
        assertTrue("Expected <= $tightBudget bytes, got $bytes", bytes <= tightBudget)
        assertTrue(truncated.get("hasMore").asBoolean)
        assertTrue(truncated.get("truncated").asBoolean)
        assertTrue(truncated.getAsJsonArray("entries").size() in 1..3)
    }
}
