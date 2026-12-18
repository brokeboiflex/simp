package com.anytech.simp.providers.notifications

import android.service.notification.NotificationListenerService
import com.google.gson.JsonObject
import com.anytech.simp.core.EventJournal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationPayloadTest {
    private val selfPkg = "com.anytech.simp"

    private fun sampleRecord(
        key: String = "0|com.example.chat|7|dm|10001",
        packageName: String = "com.example.chat",
        appName: String? = "Chat",
        id: Int = 7,
        tag: String? = "dm",
        postTime: Long = 1_700_000_000_000L,
        ongoing: Boolean = false,
        clearable: Boolean = true,
        category: String? = "msg",
        channelId: String? = "messages",
        groupKey: String? = "0|com.example.chat|g:threads",
        title: String? = "Alice",
        text: String? = "Hello world",
        subText: String? = "Work",
        bigText: String? = "Hello world extended",
        summaryText: String? = "2 messages",
        actions: List<NotificationActionItem> = emptyList(),
    ) = NotificationRecord(
        key = key,
        packageName = packageName,
        appName = appName,
        id = id,
        tag = tag,
        postTime = postTime,
        ongoing = ongoing,
        clearable = clearable,
        category = category,
        channelId = channelId,
        groupKey = groupKey,
        title = title,
        text = text,
        subText = subText,
        bigText = bigText,
        summaryText = summaryText,
        actions = actions,
    )

    @Test
    fun truncateRespectsSurrogatePairs() {
        assertNull(NotificationPayload.truncate(null, 10))
        assertEquals("", NotificationPayload.truncate("abc", 0))
        assertEquals("abc", NotificationPayload.truncate("abc", 3))
        assertEquals("ab", NotificationPayload.truncate("abc", 2))

        val emoji = "\uD83D\uDE00" // U+1F600 (2 UTF-16 code units, 4 UTF-8 bytes)
        val mixed = "a${emoji}b"
        assertEquals(4, mixed.length)
        assertEquals(mixed, NotificationPayload.truncate(mixed, 4))
        assertEquals("a$emoji", NotificationPayload.truncate(mixed, 3))
        assertEquals("a", NotificationPayload.truncate(mixed, 2))
        assertEquals("a", NotificationPayload.truncate(mixed, 1))

        val pairs = "$emoji$emoji"
        assertEquals("", NotificationPayload.truncate(pairs, 1))
        assertEquals(emoji, NotificationPayload.truncate(pairs, 2))
        assertEquals(emoji, NotificationPayload.truncate(pairs, 3))
        assertEquals(pairs, NotificationPayload.truncate(pairs, 4))
    }

    @Test
    fun buildPostedEventDataEmitsExactSpecFieldsAndOmitsNullOptionals() {
        val full = NotificationPayload.buildPostedEventData(sampleRecord(), 500)
        assertEquals(
            setOf(
                "key", "packageName", "appName", "id", "tag", "postTime", "ongoing", "clearable",
                "category", "channelId", "groupKey", "title", "text", "subText", "bigText", "summaryText",
            ),
            full.keySet(),
        )
        assertEquals("0|com.example.chat|7|dm|10001", full.get("key").asString)
        assertEquals("com.example.chat", full.get("packageName").asString)
        assertEquals("Chat", full.get("appName").asString)
        assertEquals(7, full.get("id").asInt)
        assertEquals("dm", full.get("tag").asString)
        assertEquals(1_700_000_000_000L, full.get("postTime").asLong)
        assertFalse(full.get("ongoing").asBoolean)
        assertTrue(full.get("clearable").asBoolean)
        assertEquals("Alice", full.get("title").asString)
        assertEquals("Hello world", full.get("text").asString)

        val minimal = NotificationPayload.buildPostedEventData(
            NotificationRecord(
                key = "0|com.example.chat|1|null|10001",
                packageName = "com.example.chat",
                id = 1,
                postTime = -5L,
                ongoing = true,
                clearable = false,
            ),
            500,
        )
        assertEquals(setOf("key", "packageName", "id", "postTime", "ongoing", "clearable"), minimal.keySet())
        assertEquals(0L, minimal.get("postTime").asLong)
    }

    @Test
    fun buildPostedEventDataEnforces8KiBWireBudgetWithHugeMultiByteText() {
        val emojiChunk = "\uD83D\uDE80".repeat(1000) // 2000 UTF-16 chars = 4000 UTF-8 bytes
        val cjkChunk = "漢".repeat(2000) // 2000 UTF-16 chars = 6000 UTF-8 bytes
        val record = sampleRecord(
            key = "0|" + "k".repeat(500),
            packageName = "com." + "p".repeat(252),
            appName = "App" + "\uD83D\uDD25".repeat(200),
            tag = "t".repeat(500),
            channelId = "ch_" + "c".repeat(300),
            groupKey = "grp_" + "g".repeat(300),
            title = emojiChunk,
            text = cjkChunk,
            subText = emojiChunk,
            bigText = cjkChunk,
            summaryText = emojiChunk,
        )

        val data = NotificationPayload.buildPostedEventData(record, NotificationFilter.MAX_TEXT_LENGTH)
        val envelopeBytes = NotificationPayload.eventEnvelopeBytes("notifications.posted", data)
        assertTrue("Expected <= 8192 bytes, got $envelopeBytes", envelopeBytes <= NotificationPayload.MAX_EVENT_BYTES)
        assertTrue(EventJournal.isValidEvent(eventFrame("notifications.posted", data)))

        // Required fields remain intact.
        assertEquals(record.key, data.get("key").asString)
        assertEquals(record.packageName, data.get("packageName").asString)
        assertEquals(record.id, data.get("id").asInt)
        assertEquals(record.postTime, data.get("postTime").asLong)

        // Verify no dangling UTF-16 surrogates in any retained string field.
        for (field in data.keySet()) {
            val el = data.get(field)
            if (el.isJsonPrimitive && el.asJsonPrimitive.isString) {
                assertNoBrokenSurrogates(field, el.asString)
            }
        }
    }

    @Test
    fun buildPostedEventDataEnforces8KiBWireBudgetWithJsonEscapedCharacters() {
        val escapedHeavy = "\u0001\"\\\t".repeat(500) // 2000 chars -> 6000 UTF-8 bytes per field once JSON-escaped
        val record = sampleRecord(
            title = escapedHeavy,
            text = escapedHeavy,
            subText = null,
            bigText = escapedHeavy,
            summaryText = null,
        )
        val untrimmed = JsonObject().apply {
            addProperty("key", record.key)
            addProperty("packageName", record.packageName)
            addProperty("id", record.id)
            addProperty("postTime", record.postTime)
            addProperty("ongoing", record.ongoing)
            addProperty("clearable", record.clearable)
            addProperty("title", escapedHeavy)
            addProperty("text", escapedHeavy)
            addProperty("bigText", escapedHeavy)
        }
        val rawBytes = NotificationPayload.eventEnvelopeBytes("notifications.posted", untrimmed)
        assertTrue("Expected untrimmed escaped payload > 8192 bytes, got $rawBytes", rawBytes > NotificationPayload.MAX_EVENT_BYTES)

        val data = NotificationPayload.buildPostedEventData(record, NotificationFilter.MAX_TEXT_LENGTH)
        val bytes = NotificationPayload.eventEnvelopeBytes("notifications.posted", data)
        assertTrue("Expected <= 8192 bytes, got $bytes", bytes <= NotificationPayload.MAX_EVENT_BYTES)
        assertTrue(EventJournal.isValidEvent(eventFrame("notifications.posted", data)))
        assertFalse("Expected bigText trimmed away before title", data.has("bigText"))
        assertEquals(escapedHeavy, data.get("title").asString)
        assertTrue("Expected text trimmed shorter than original", !data.has("text") || data.get("text").asString.length < escapedHeavy.length)
    }

    @Test
    fun buildListResultSkipsInvalidKeysAndPackagesBeforeLimitAndTruncated() {
        val records = listOf(
            sampleRecord(key = "", packageName = "com.example.chat"),
            sampleRecord(key = "   ", packageName = "com.example.chat"),
            sampleRecord(key = "bad\nkey", packageName = "com.example.chat"),
            sampleRecord(key = "bad\rkey", packageName = "com.example.chat"),
            sampleRecord(key = "bad\u0000key", packageName = "com.example.chat"),
            sampleRecord(key = "k".repeat(513), packageName = "com.example.chat"),
            sampleRecord(key = "k-bad-pkg", packageName = "bad pkg"),
            sampleRecord(key = "k-valid-1", packageName = "com.example.chat", id = 1),
            sampleRecord(key = "k-valid-2", packageName = "com.example.chat", id = 2),
        )
        val result = NotificationPayload.buildListResult(
            records = records,
            selfPackage = selfPkg,
            config = FilterConfig(),
            packageNameFilter = null,
            includeOngoing = false,
            limit = 2,
        )
        val items = result.getAsJsonArray("notifications")
        assertEquals(2, items.size())
        assertEquals("k-valid-1", items[0].asJsonObject.get("key").asString)
        assertEquals("k-valid-2", items[1].asJsonObject.get("key").asString)
        assertFalse("Invalid records must not trigger truncated", result.get("truncated").asBoolean)
    }

    @Test
    fun buildPostedEventDataTrimsBigTextBeforeTitleAndText() {
        val record = sampleRecord(
            title = "Important title",
            text = "Short body",
            subText = null,
            summaryText = null,
            bigText = "漢".repeat(3000), // 6000 UTF-8 bytes after 2000-char cap; push past 8 KiB with tag
            tag = "t".repeat(3000),
        )
        val data = NotificationPayload.buildPostedEventData(record, NotificationFilter.MAX_TEXT_LENGTH)
        val bytes = NotificationPayload.eventEnvelopeBytes("notifications.posted", data)
        assertTrue("Expected <= 8192 bytes, got $bytes", bytes <= NotificationPayload.MAX_EVENT_BYTES)
        assertEquals("Important title", data.get("title").asString)
        assertEquals("Short body", data.get("text").asString)
    }

    @Test
    fun buildRemovedEventDataMapsReasonsAndEnforces8KiBWireBudget() {
        assertEquals("click", NotificationPayload.mapRemoveReason(NotificationListenerService.REASON_CLICK))
        assertEquals("cancel", NotificationPayload.mapRemoveReason(NotificationListenerService.REASON_CANCEL))
        assertEquals("cancel_all", NotificationPayload.mapRemoveReason(NotificationListenerService.REASON_CANCEL_ALL))
        assertEquals("app_cancel", NotificationPayload.mapRemoveReason(NotificationListenerService.REASON_APP_CANCEL))
        assertEquals("app_cancel", NotificationPayload.mapRemoveReason(NotificationListenerService.REASON_APP_CANCEL_ALL))
        assertEquals("timeout", NotificationPayload.mapRemoveReason(NotificationListenerService.REASON_TIMEOUT))
        assertEquals("listener_cancel", NotificationPayload.mapRemoveReason(NotificationListenerService.REASON_LISTENER_CANCEL))
        assertEquals("listener_cancel", NotificationPayload.mapRemoveReason(NotificationListenerService.REASON_LISTENER_CANCEL_ALL))
        assertEquals("other", NotificationPayload.mapRemoveReason(NotificationListenerService.REASON_SNOOZED))
        assertEquals("other", NotificationPayload.mapRemoveReason(9999))

        val normal = NotificationPayload.buildRemovedEventData(
            RemovedRecord(
                key = "0|com.example.chat|7|dm|10001",
                packageName = "com.example.chat",
                id = 7,
                tag = "dm",
                postTime = 1_700_000_000_000L,
                removedAt = 1_700_000_005_000L,
                reason = "click",
            ),
        )
        assertEquals(setOf("key", "packageName", "id", "tag", "postTime", "removedAt", "reason"), normal.keySet())
        assertEquals("click", normal.get("reason").asString)
        assertTrue(EventJournal.isValidEvent(eventFrame("notifications.removed", normal)))

        val normalizedUnknown = NotificationPayload.buildRemovedEventData(
            RemovedRecord(
                key = "0|com.example.chat|8|null|10001",
                packageName = "com.example.chat",
                id = 8,
                removedAt = 1_700_000_005_000L,
                reason = "unexpected_vendor_reason",
            ),
        )
        assertEquals(setOf("key", "packageName", "id", "removedAt", "reason"), normalizedUnknown.keySet())
        assertEquals("other", normalizedUnknown.get("reason").asString)

        val hugeTag = NotificationPayload.buildRemovedEventData(
            RemovedRecord(
                key = "0|com.example.chat|9|huge|10001",
                packageName = "com.example.chat",
                id = 9,
                tag = "\uD83D\uDE00".repeat(3000),
                postTime = 1_700_000_000_000L,
                removedAt = 1_700_000_005_000L,
                reason = "cancel",
            ),
        )
        val removedBytes = NotificationPayload.eventEnvelopeBytes("notifications.removed", hugeTag)
        assertTrue("Expected <= 8192 bytes, got $removedBytes", removedBytes <= NotificationPayload.MAX_EVENT_BYTES)
        assertTrue(EventJournal.isValidEvent(eventFrame("notifications.removed", hugeTag)))
        if (hugeTag.has("tag")) {
            assertNoBrokenSurrogates("tag", hugeTag.get("tag").asString)
        }
    }

    @Test
    fun buildListResultIntersectsPackageFilterAndNeverBypassesPersistedPolicy() {
        val config = FilterConfig(
            allowPackages = listOf("com.example.chat", "com.example.mail", selfPkg),
            denyPackages = listOf("com.example.mail"),
            includeOngoing = true,
            maxTextLength = 500,
        )
        val records = listOf(
            sampleRecord(key = "k-self", packageName = selfPkg, ongoing = false),
            sampleRecord(key = "k-denied", packageName = "com.example.mail", ongoing = false),
            sampleRecord(key = "k-unlisted", packageName = "com.example.other", ongoing = false),
            sampleRecord(key = "k-chat-1", packageName = "com.example.chat", ongoing = false),
            sampleRecord(key = "k-chat-ongoing", packageName = "com.example.chat", ongoing = true),
        )

        // Default includeOngoing = false even when persisted config.includeOngoing = true.
        val defaultList = NotificationPayload.buildListResult(
            records = records,
            selfPackage = selfPkg,
            config = config,
            packageNameFilter = null,
            includeOngoing = false,
            limit = 50,
        )
        assertFalse(defaultList.get("truncated").asBoolean)
        val items = defaultList.getAsJsonArray("notifications")
        assertEquals(1, items.size())
        assertEquals("k-chat-1", items[0].asJsonObject.get("key").asString)

        // Requesting denied or self or non-allowed package yields empty list (never bypasses filter).
        for (blocked in listOf(selfPkg, "com.example.mail", "com.example.other")) {
            val res = NotificationPayload.buildListResult(
                records = records,
                selfPackage = selfPkg,
                config = config,
                packageNameFilter = blocked,
                includeOngoing = true,
                limit = 50,
            )
            assertEquals("Expected empty list for $blocked", 0, res.getAsJsonArray("notifications").size())
            assertFalse(res.get("truncated").asBoolean)
        }

        // includeOngoing = true includes allowed ongoing notifications.
        val withOngoing = NotificationPayload.buildListResult(
            records = records,
            selfPackage = selfPkg,
            config = config,
            packageNameFilter = "com.example.chat",
            includeOngoing = true,
            limit = 50,
        )
        assertEquals(2, withOngoing.getAsJsonArray("notifications").size())
        assertFalse(withOngoing.get("truncated").asBoolean)
    }

    @Test
    fun buildListResultSetsTruncatedOnLimit() {
        val records = (1..5).map { i -> sampleRecord(key = "k-$i", id = i) }
        val exact = NotificationPayload.buildListResult(records, selfPkg, FilterConfig(), null, false, limit = 5)
        assertEquals(5, exact.getAsJsonArray("notifications").size())
        assertFalse(exact.get("truncated").asBoolean)

        val capped = NotificationPayload.buildListResult(records, selfPkg, FilterConfig(), null, false, limit = 3)
        assertEquals(3, capped.getAsJsonArray("notifications").size())
        assertTrue(capped.get("truncated").asBoolean)
    }

    @Test
    fun buildListResultEnforces100KiBByteBudgetAndSetsTruncated() {
        val config = FilterConfig(maxTextLength = NotificationFilter.MAX_TEXT_LENGTH)
        val largeBody = "A".repeat(1800)
        val records = (1..100).map { i ->
            sampleRecord(
                key = "0|com.example.chat|$i|bulk|10001",
                id = i,
                title = "Message $i",
                text = largeBody,
                bigText = largeBody,
            )
        }

        val result = NotificationPayload.buildListResult(
            records = records,
            selfPackage = selfPkg,
            config = config,
            packageNameFilter = null,
            includeOngoing = false,
            limit = 100,
        )
        val resultBytes = NotificationPayload.utf8ByteLength(result)
        val count = result.getAsJsonArray("notifications").size()
        assertTrue("Expected result <= 102400 bytes, got $resultBytes", resultBytes <= NotificationPayload.MAX_LIST_RESULT_BYTES)
        assertTrue("Expected partial fit under byte budget, got count=$count", count in 1..99)
        assertTrue("Expected truncated=true when stopped by byte budget", result.get("truncated").asBoolean)
    }

    @Test
    fun buildPostedEventDataAndListResultSerializeTruncateAndOmitEmptyActions() {
        val emoji = "\uD83D\uDE80"
        val longTitleWithBoundaryEmoji = "a".repeat(127) + emoji + "tail"
        val longLabelWithBoundaryEmoji = "b".repeat(63) + emoji + "tail"
        val record = sampleRecord(
            actions = listOf(
                NotificationActionItem(index = -1, title = "Invalid negative", replyable = false),
                NotificationActionItem(index = 0, title = "   ", replyable = false),
                NotificationActionItem(index = 2, title = "Mark read", replyable = false, replyLabel = "Ignored"),
                NotificationActionItem(index = 5, title = longTitleWithBoundaryEmoji, replyable = true, replyLabel = longLabelWithBoundaryEmoji),
                NotificationActionItem(index = 7, title = "Quick reply", replyable = true, replyLabel = "   "),
                NotificationActionItem(index = 9, title = "Mute", replyable = false),
                NotificationActionItem(index = 12, title = "Archive", replyable = false),
                NotificationActionItem(index = 19, title = "Pin", replyable = false),
                NotificationActionItem(index = 20, title = "Out of range", replyable = false),
            ),
        )

        val posted = NotificationPayload.buildPostedEventData(record, 500)
        assertTrue(posted.has("actions"))
        val actions = posted.getAsJsonArray("actions")
        assertEquals(5, actions.size())

        val first = actions[0].asJsonObject
        assertEquals(setOf("index", "title", "replyable"), first.keySet())
        assertEquals(2, first.get("index").asInt)
        assertEquals("Mark read", first.get("title").asString)
        assertFalse(first.get("replyable").asBoolean)

        val second = actions[1].asJsonObject
        assertEquals(setOf("index", "title", "replyable", "replyLabel"), second.keySet())
        assertEquals(5, second.get("index").asInt)
        assertEquals("a".repeat(127), second.get("title").asString)
        assertTrue(second.get("replyable").asBoolean)
        assertEquals(longLabelWithBoundaryEmoji, second.get("replyLabel").asString)
        assertNoBrokenSurrogates("action.title", second.get("title").asString)
        assertNoBrokenSurrogates("action.replyLabel", second.get("replyLabel").asString)

        val third = actions[2].asJsonObject
        assertEquals(setOf("index", "title", "replyable"), third.keySet())
        assertEquals(7, third.get("index").asInt)
        assertTrue(third.get("replyable").asBoolean)

        assertEquals(9, actions[3].asJsonObject.get("index").asInt)
        assertEquals(12, actions[4].asJsonObject.get("index").asInt)

        // When maxTextLength < 128 (e.g. 64), action title & replyLabel use minOf(maxTextLength, 128) safely.
        val compact = NotificationPayload.buildPostedEventData(record, NotificationFilter.MIN_TEXT_LENGTH)
        val compactSecond = compact.getAsJsonArray("actions")[1].asJsonObject
        assertEquals("a".repeat(64), compactSecond.get("title").asString)
        assertEquals("b".repeat(63), compactSecond.get("replyLabel").asString)
        assertNoBrokenSurrogates("compact.replyLabel", compactSecond.get("replyLabel").asString)

        // buildListResult includes actions on each item.
        val list = NotificationPayload.buildListResult(
            records = listOf(record),
            selfPackage = selfPkg,
            config = FilterConfig(maxTextLength = 500),
        )
        val listedItem = list.getAsJsonArray("notifications")[0].asJsonObject
        assertEquals(actions, listedItem.getAsJsonArray("actions"))

        // Empty or all-invalid actions omit the actions key completely.
        val emptyActions = NotificationPayload.buildPostedEventData(
            sampleRecord(actions = listOf(NotificationActionItem(index = 20, title = "Too high", replyable = false))),
            500,
        )
        assertFalse(emptyActions.has("actions"))
    }

    @Test
    fun buildPostedEventDataEnforces8KiBWireBudgetWithHugeActionsAndText() {
        val controlHeavy = "\u0001\u0002\u0003\u0004".repeat(40) // 160 chars -> truncated to 128 -> 768 UTF-8 bytes JSON-escaped
        val emojiHeavy = "\uD83D\uDE80\u0001".repeat(80)
        val hugeActions = (0 until 5).map { idx ->
            NotificationActionItem(
                index = idx,
                title = if (idx % 2 == 0) controlHeavy else emojiHeavy,
                replyable = true,
                replyLabel = controlHeavy,
            )
        }
        val hugeText = "\u0001\"\\\t".repeat(500)
        val record = sampleRecord(
            key = "0|" + "\u0001".repeat(480), // 2882 UTF-8 bytes JSON-escaped (valid key: <= 512 chars, no \r/\n/\0)
            packageName = "com." + "p".repeat(252),
            title = hugeText,
            text = hugeText,
            subText = hugeText,
            bigText = hugeText,
            summaryText = hugeText,
            actions = hugeActions,
        )

        val data = NotificationPayload.buildPostedEventData(record, NotificationFilter.MAX_TEXT_LENGTH)
        val bytes = NotificationPayload.eventEnvelopeBytes("notifications.posted", data)
        assertTrue("Expected <= 8192 bytes, got $bytes", bytes <= NotificationPayload.MAX_EVENT_BYTES)
        assertTrue(EventJournal.isValidEvent(eventFrame("notifications.posted", data)))
        assertEquals(record.key, data.get("key").asString)
        assertEquals(record.packageName, data.get("packageName").asString)
        if (data.has("actions")) {
            val keptActions = data.getAsJsonArray("actions")
            assertTrue("Expected non-empty actions array when present", keptActions.size() > 0)
            for (el in keptActions) {
                val obj = el.asJsonObject
                assertNoBrokenSurrogates("action.title", obj.get("title").asString)
                if (obj.has("replyLabel")) {
                    assertNoBrokenSurrogates("action.replyLabel", obj.get("replyLabel").asString)
                }
            }
        }

        // Tight remaining budget drops replyLabel and trailing actions cleanly.
        val tightRecord = sampleRecord(
            key = "0|" + "\u0001".repeat(1000), // 6002 UTF-8 bytes JSON-escaped
            actions = hugeActions,
        )
        val tightData = NotificationPayload.buildPostedEventData(tightRecord, NotificationFilter.MAX_TEXT_LENGTH)
        val tightBytes = NotificationPayload.eventEnvelopeBytes("notifications.posted", tightData)
        assertTrue("Expected <= 8192 bytes, got $tightBytes", tightBytes <= NotificationPayload.MAX_EVENT_BYTES)
        assertTrue("Expected partial actions retained", tightData.has("actions"))
        assertTrue("Expected fewer than 5 actions after trimming", tightData.getAsJsonArray("actions").size() in 1..4)

        // When no actions can fit, the actions key is removed completely (never emitted as empty array).
        val zeroActionRoomRecord = sampleRecord(
            key = "0|" + "\u0001".repeat(1300), // 7802 UTF-8 bytes JSON-escaped
            actions = hugeActions,
        )
        val zeroActionRoomData = NotificationPayload.buildPostedEventData(zeroActionRoomRecord, NotificationFilter.MAX_TEXT_LENGTH)
        val zeroActionRoomBytes = NotificationPayload.eventEnvelopeBytes("notifications.posted", zeroActionRoomData)
        assertTrue("Expected <= 8192 bytes, got $zeroActionRoomBytes", zeroActionRoomBytes <= NotificationPayload.MAX_EVENT_BYTES)
        assertFalse("Expected actions key omitted when all actions trimmed", zeroActionRoomData.has("actions"))
    }

    @Test
    fun buildListResultAccountsForActionsIn100KiBByteBudget() {
        val heavy = "\u0001".repeat(128) // 768 bytes each in JSON
        val actions = (0 until 5).map { idx ->
            NotificationActionItem(index = idx, title = heavy, replyable = true, replyLabel = heavy)
        }
        val records = (1..40).map { i ->
            sampleRecord(
                key = "0|com.example.chat|$i|act|10001",
                id = i,
                title = "Msg $i",
                text = "Short",
                subText = null,
                bigText = null,
                summaryText = null,
                actions = actions,
            )
        }

        val result = NotificationPayload.buildListResult(
            records = records,
            selfPackage = selfPkg,
            config = FilterConfig(maxTextLength = 500),
            limit = 40,
        )
        val resultBytes = NotificationPayload.utf8ByteLength(result)
        val count = result.getAsJsonArray("notifications").size()
        assertTrue("Expected <= 102400 bytes, got $resultBytes", resultBytes <= NotificationPayload.MAX_LIST_RESULT_BYTES)
        assertTrue("Expected actions to trigger partial fit, got count=$count", count in 1..39)
        assertTrue("Expected truncated=true when actions exceed 100 KiB budget", result.get("truncated").asBoolean)
    }

    private fun eventFrame(type: String, data: JsonObject): JsonObject = JsonObject().apply {
        addProperty("id", "12345678-1234-4123-8123-123456789abc")
        addProperty("type", type)
        add("data", data)
    }

    private fun assertNoBrokenSurrogates(field: String, value: String) {
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (Character.isHighSurrogate(ch)) {
                assertTrue("Dangling high surrogate in $field at $i", i + 1 < value.length && Character.isLowSurrogate(value[i + 1]))
                i += 2
            } else {
                assertFalse("Unexpected lone low surrogate in $field at $i", Character.isLowSurrogate(ch))
                i += 1
            }
        }
    }
}
