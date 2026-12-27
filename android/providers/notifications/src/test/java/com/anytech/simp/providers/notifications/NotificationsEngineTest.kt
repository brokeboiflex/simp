package com.anytech.simp.providers.notifications

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class NotificationsEngineTest {
    private val selfPkg = "com.anytech.simp"

    private class FakeStorage(
        @Volatile private var enabled: Boolean = false,
        private var filterRaw: String? = null,
        var failWrite: Boolean = false,
    ) : NotificationsStorage {
        override fun isEnabled(): Boolean = enabled
        override fun setEnabled(value: Boolean) {
            enabled = value
        }
        override fun readFilter(): String? = filterRaw
        override fun writeFilter(raw: String): Boolean {
            if (failWrite) return false
            filterRaw = raw
            return true
        }
    }

    private data class InvokedActionCall(
        val key: String,
        val actionIndex: Int,
        val replyText: String?,
    )

    private class FakeListenerBridge(
        val records: MutableList<NotificationRecord> = mutableListOf(),
    ) : NotificationListenerBridge {
        val extractedKeys = mutableListOf<String>()
        val canceledKeys = mutableListOf<String>()
        val invokedActions = mutableListOf<InvokedActionCall>()
        val activeRecordsCalls = AtomicInteger(0)
        val findHeaderCalls = AtomicInteger(0)
        var throwOnRead: RuntimeException? = null
        var throwOnCancel: RuntimeException? = null
        var throwOnAction: RuntimeException? = null
        var canceledActionKeys = mutableSetOf<String>()

        override fun activeHeaders(): List<ActiveNotificationHeader> {
            throwOnRead?.let { throw it }
            return records.map { ActiveNotificationHeader(it.key, it.packageName, it.ongoing, it.clearable) }
        }

        override fun activeRecords(predicate: (ActiveNotificationHeader) -> Boolean): List<NotificationRecord> {
            activeRecordsCalls.incrementAndGet()
            throwOnRead?.let { throw it }
            val out = mutableListOf<NotificationRecord>()
            for (record in records) {
                val header = ActiveNotificationHeader(record.key, record.packageName, record.ongoing, record.clearable)
                if (predicate(header)) {
                    extractedKeys.add(record.key)
                    out.add(record)
                }
            }
            return out
        }

        override fun findHeader(key: String): ActiveNotificationHeader? {
            findHeaderCalls.incrementAndGet()
            throwOnRead?.let { throw it }
            val match = records.firstOrNull { it.key == key } ?: return null
            return ActiveNotificationHeader(match.key, match.packageName, match.ongoing, match.clearable)
        }

        override fun cancel(key: String) {
            throwOnCancel?.let { throw it }
            canceledKeys.add(key)
        }

        override fun invokeAction(key: String, actionIndex: Int, replyText: String?): Boolean {
            invokedActions.add(InvokedActionCall(key, actionIndex, replyText))
            throwOnAction?.let { throw it }
            val match = records.firstOrNull { it.key == key }
                ?: throw IllegalStateException("Notification not found or blocked by filter")
            val action = match.actions.firstOrNull { it.index == actionIndex }
                ?: throw IllegalStateException("Notification action not found")
            if (key in canceledActionKeys) {
                throw IllegalStateException("Notification action is no longer valid")
            }
            if (replyText != null) {
                if (!action.replyable) {
                    throw IllegalStateException("Notification action does not support inline reply")
                }
                return true
            }
            if (action.replyable) {
                throw IllegalStateException("Notification action requires replyText")
            }
            return false
        }
    }

    private fun record(
        key: String,
        packageName: String = "com.example.chat",
        id: Int = 1,
        postTime: Long = 1_700_000_000_000L,
        ongoing: Boolean = false,
        clearable: Boolean = true,
        title: String? = "Title",
        text: String? = "Body",
        actions: List<NotificationActionItem> = emptyList(),
    ) = NotificationRecord(
        key = key,
        packageName = packageName,
        appName = "App",
        id = id,
        postTime = postTime,
        ongoing = ongoing,
        clearable = clearable,
        title = title,
        text = text,
        actions = actions,
    )

    private fun removed(
        key: String,
        packageName: String = "com.example.chat",
        id: Int = 1,
        removedAt: Long = 1_700_000_005_000L,
        reason: String? = "cancel",
    ) = RemovedRecord(
        key = key,
        packageName = packageName,
        id = id,
        removedAt = removedAt,
        reason = reason,
    )

    private fun json(raw: String): JsonObject = JsonParser.parseString(raw).asJsonObject

    @Test
    fun configureCommandValidatesPersistsAndRollsBackOnStorageFailure() {
        val storage = FakeStorage(enabled = true)
        val engine = NotificationsEngine(
            selfPackage = selfPkg,
            storage = storage,
            accessCheck = { false },
            alertSink = {},
        )
        engine.startWithEventSink { _, _ -> }
        engine.grants(true)

        // notifications.configure works even without Notification Access or connected listener.
        val res = engine.execute(
            "notifications.configure",
            json("""{"allowPackages": ["com.example.chat"], "denyPackages": ["com.example.spam"], "includeOngoing": true, "maxTextLength": 1000}"""),
        )
        assertTrue(res.get("configured").asBoolean)
        val filter = res.getAsJsonObject("filter")
        assertEquals(1, filter.getAsJsonArray("allowPackages").size())
        assertEquals("com.example.chat", filter.getAsJsonArray("allowPackages")[0].asString)
        assertEquals(1, filter.getAsJsonArray("denyPackages").size())
        assertEquals("com.example.spam", filter.getAsJsonArray("denyPackages")[0].asString)
        assertTrue(filter.get("includeOngoing").asBoolean)
        assertEquals(1000, filter.get("maxTextLength").asInt)

        // Persisted across a fresh engine instance on the same storage.
        val reloaded = NotificationsEngine(selfPkg, storage, { false }, {})
        assertEquals(engine.filter(), reloaded.filter())

        // Invalid params rejected without mutating state.
        assertFails<IllegalArgumentException> { engine.execute("notifications.configure", JsonObject()) }
        assertEquals(1000, engine.filter().maxTextLength)

        // Storage write failure leaves in-memory filter untouched.
        storage.failWrite = true
        assertFails<IllegalStateException>("Could not save notification filter") {
            engine.execute("notifications.configure", json("""{"maxTextLength": 256}"""))
        }
        assertEquals(1000, engine.filter().maxTextLength)
    }

    @Test
    fun dualAuthorityGatingAppliesToAllFourCommands() {
        val storage = FakeStorage(enabled = false)
        var hasAccess = true
        val bridge = FakeListenerBridge(
            mutableListOf(
                record("k-1", actions = listOf(NotificationActionItem(0, "Mark read", replyable = false))),
            ),
        )
        val engine = NotificationsEngine(selfPkg, storage, { hasAccess }, {}, listenerWaitTimeoutMs = 20L)
        engine.startWithEventSink { _, _ -> }
        engine.onListenerConnected(bridge)

        // Locally disabled + server granted -> all 4 commands rejected.
        engine.grants(true)
        assertFails<IllegalStateException> { engine.execute("notifications.configure", json("""{"maxTextLength": 300}""")) }
        assertFails<IllegalStateException> { engine.execute("notifications.list", JsonObject()) }
        assertFails<IllegalStateException> { engine.execute("notifications.dismiss", json("""{"key": "k-1"}""")) }
        assertFails<IllegalStateException> { engine.execute("notifications.action", json("""{"key": "k-1", "actionIndex": 0}""")) }

        // Locally enabled + server ungranted -> all 4 commands rejected.
        engine.setEnabled(true)
        engine.grants(false)
        assertFails<IllegalStateException> { engine.execute("notifications.configure", json("""{"maxTextLength": 300}""")) }
        assertFails<IllegalStateException> { engine.execute("notifications.list", JsonObject()) }
        assertFails<IllegalStateException> { engine.execute("notifications.dismiss", json("""{"key": "k-1"}""")) }
        assertFails<IllegalStateException> { engine.execute("notifications.action", json("""{"key": "k-1", "actionIndex": 0}""")) }

        // Enabled + granted, but Notification Access missing -> configure succeeds, list/dismiss/action fail.
        engine.grants(true)
        hasAccess = false
        assertTrue(engine.execute("notifications.configure", json("""{"maxTextLength": 300}""")).get("configured").asBoolean)
        assertFails<IllegalStateException>("Notification access is not granted") {
            engine.execute("notifications.list", JsonObject())
        }
        assertFails<IllegalStateException>("Notification access is not granted") {
            engine.execute("notifications.dismiss", json("""{"key": "k-1"}"""))
        }
        assertFails<IllegalStateException>("Notification access is not granted") {
            engine.execute("notifications.action", json("""{"key": "k-1", "actionIndex": 0}"""))
        }

        // Access granted, but listener disconnected -> configure succeeds, list/dismiss/action fail.
        hasAccess = true
        engine.onListenerDisconnected(bridge)
        assertTrue(engine.execute("notifications.configure", json("""{"maxTextLength": 400}""")).get("configured").asBoolean)
        assertFails<IllegalStateException>("Notification listener is not connected") {
            engine.execute("notifications.list", JsonObject())
        }
        assertFails<IllegalStateException>("Notification listener is not connected") {
            engine.execute("notifications.dismiss", json("""{"key": "k-1"}"""))
        }
        assertFails<IllegalStateException>("Notification listener is not connected") {
            engine.execute("notifications.action", json("""{"key": "k-1", "actionIndex": 0}"""))
        }
        assertTrue(bridge.invokedActions.isEmpty())

        // Unknown command fails cleanly.
        assertFails<IllegalArgumentException> { engine.execute("notifications.unknown", JsonObject()) }
    }

    @Test
    fun listCommandPreFiltersBeforeExtractionSortsAndHandlesBinderErrors() {
        val storage = FakeStorage(enabled = true)
        val bridge = FakeListenerBridge(
            mutableListOf(
                record(key = "k-self", packageName = selfPkg, postTime = 5000L),
                record(key = "k-denied", packageName = "com.example.denied", postTime = 4000L),
                record(key = "k-other", packageName = "com.example.other", postTime = 3500L),
                record(key = "bad\nkey", packageName = "com.example.chat", postTime = 3400L),
                record(key = "k-ongoing", packageName = "com.example.chat", postTime = 3000L, ongoing = true),
                record(key = "k-old", packageName = "com.example.chat", postTime = 1000L),
                record(key = "k-new", packageName = "com.example.chat", postTime = 2000L),
            ),
        )
        val engine = NotificationsEngine(selfPkg, storage, { true }, {})
        engine.startWithEventSink { _, _ -> }
        engine.grants(true)
        engine.onListenerConnected(bridge)
        engine.execute(
            "notifications.configure",
            json("""{"allowPackages": ["com.example.chat", "com.example.denied", "$selfPkg"], "denyPackages": ["com.example.denied"], "includeOngoing": true}"""),
        )

        // Default list (includeOngoing = false despite persisted includeOngoing = true).
        val listed = engine.execute("notifications.list", JsonObject())
        val items = listed.getAsJsonArray("notifications")
        assertEquals(2, items.size())
        assertEquals("k-new", items[0].asJsonObject.get("key").asString)
        assertEquals("k-old", items[1].asJsonObject.get("key").asString)
        assertFalse(listed.get("truncated").asBoolean)
        // Pre-filtering skipped self, denied, non-allowed, invalid key, and ongoing BEFORE extraction.
        assertEquals(setOf("k-new", "k-old"), bridge.extractedKeys.toSet())

        // Requesting denied/self package never bypasses persisted filter or triggers extraction.
        bridge.extractedKeys.clear()
        val deniedList = engine.execute("notifications.list", json("""{"packageName": "com.example.denied", "includeOngoing": true}"""))
        assertEquals(0, deniedList.getAsJsonArray("notifications").size())
        assertTrue(bridge.extractedKeys.isEmpty())

        // includeOngoing = true returns ongoing notifications from allowed packages.
        val withOngoing = engine.execute("notifications.list", json("""{"includeOngoing": true}"""))
        assertEquals(3, withOngoing.getAsJsonArray("notifications").size())
        assertEquals("k-ongoing", withOngoing.getAsJsonArray("notifications")[0].asJsonObject.get("key").asString)

        // SecurityException and RuntimeException (dead binder) wrapped cleanly.
        bridge.throwOnRead = SecurityException("revoked")
        assertFails<IllegalStateException>("Notification access is not granted") {
            engine.execute("notifications.list", JsonObject())
        }
        bridge.throwOnRead = RuntimeException("DeadObjectException")
        assertFails<IllegalStateException>("Notification listener is unavailable") {
            engine.execute("notifications.list", JsonObject())
        }
    }

    @Test
    fun dismissCommandEnforcesFilterClearableAndBinderErrors() {
        val storage = FakeStorage(enabled = true)
        val bridge = FakeListenerBridge(
            mutableListOf(
                record(key = "k-self", packageName = selfPkg, clearable = true),
                record(key = "k-denied", packageName = "com.example.denied", clearable = true),
                record(key = "k-unlisted", packageName = "com.example.other", clearable = true),
                record(key = "k-sticky", packageName = "com.example.chat", clearable = false),
                record(key = "k-ok", packageName = "com.example.chat", clearable = true),
            ),
        )
        val engine = NotificationsEngine(selfPkg, storage, { true }, {})
        engine.startWithEventSink { _, _ -> }
        engine.grants(true)
        engine.onListenerConnected(bridge)
        engine.execute(
            "notifications.configure",
            json("""{"allowPackages": ["com.example.chat", "com.example.denied", "$selfPkg"], "denyPackages": ["com.example.denied"]}"""),
        )

        // Self, denied, unlisted, and missing all fail with the same message and never cancel.
        for (key in listOf("k-self", "k-denied", "k-unlisted", "k-missing")) {
            assertFails<IllegalStateException>("Notification not found or blocked by filter") {
                engine.execute("notifications.dismiss", json("""{"key": "$key"}"""))
            }
        }
        // Non-clearable fails clearly and never cancels.
        assertFails<IllegalStateException>("Notification is not clearable") {
            engine.execute("notifications.dismiss", json("""{"key": "k-sticky"}"""))
        }
        assertTrue(bridge.canceledKeys.isEmpty())

        // Allowed clearable succeeds and invokes cancel.
        val dismissed = engine.execute("notifications.dismiss", json("""{"key": "k-ok"}"""))
        assertTrue(dismissed.get("dismissed").asBoolean)
        assertEquals("k-ok", dismissed.get("key").asString)
        assertEquals(listOf("k-ok"), bridge.canceledKeys)

        // Binder errors on findHeader and cancel wrapped cleanly.
        bridge.throwOnRead = SecurityException("revoked")
        assertFails<IllegalStateException>("Notification access is not granted") {
            engine.execute("notifications.dismiss", json("""{"key": "k-ok"}"""))
        }
        bridge.throwOnRead = RuntimeException("binder died")
        assertFails<IllegalStateException>("Notification listener is unavailable") {
            engine.execute("notifications.dismiss", json("""{"key": "k-ok"}"""))
        }
        bridge.throwOnRead = null
        bridge.throwOnCancel = SecurityException("revoked")
        assertFails<IllegalStateException>("Notification access is not granted") {
            engine.execute("notifications.dismiss", json("""{"key": "k-ok"}"""))
        }
        bridge.throwOnCancel = RuntimeException("binder died")
        assertFails<IllegalStateException>("Notification listener is unavailable") {
            engine.execute("notifications.dismiss", json("""{"key": "k-ok"}"""))
        }
    }

    @Test
    fun actionCommandEnforcesFilterSupportsButtonAndReplyAndWrapsErrors() {
        val storage = FakeStorage(enabled = true)
        val chatActions = listOf(
            NotificationActionItem(index = 0, title = "Mark read", replyable = false),
            NotificationActionItem(index = 2, title = "Reply", replyable = true, replyLabel = "Type message"),
        )
        val bridge = FakeListenerBridge(
            mutableListOf(
                record(key = "k-self", packageName = selfPkg, actions = chatActions),
                record(key = "k-denied", packageName = "com.example.denied", actions = chatActions),
                record(key = "k-unlisted", packageName = "com.example.other", actions = chatActions),
                record(key = "k-ongoing", packageName = "com.example.chat", ongoing = true, clearable = false, actions = chatActions),
                record(key = "k-ok", packageName = "com.example.chat", actions = chatActions),
                record(key = "k-canceled", packageName = "com.example.chat", actions = chatActions),
            ),
        )
        bridge.canceledActionKeys.add("k-canceled")
        val engine = NotificationsEngine(selfPkg, storage, { true }, {})
        engine.startWithEventSink { _, _ -> }
        engine.grants(true)
        engine.onListenerConnected(bridge)
        engine.execute(
            "notifications.configure",
            json("""{"allowPackages": ["com.example.chat", "com.example.denied", "$selfPkg"], "denyPackages": ["com.example.denied"]}"""),
        )

        // Self, denied, unlisted, and missing all fail identically and NEVER invoke bridge.invokeAction.
        for (key in listOf("k-self", "k-denied", "k-unlisted", "k-missing")) {
            assertFails<IllegalStateException>("Notification not found or blocked by filter") {
                engine.execute("notifications.action", json("""{"key": "$key", "actionIndex": 0}"""))
            }
        }
        assertTrue(bridge.invokedActions.isEmpty())

        // Invalid params fail before bridge access.
        assertFails<IllegalArgumentException> {
            engine.execute("notifications.action", json("""{"key": "k-ok", "actionIndex": 20}"""))
        }
        assertFails<IllegalArgumentException> {
            engine.execute("notifications.action", json("""{"key": "k-ok", "actionIndex": 2, "replyText": "   "}"""))
        }
        assertTrue(bridge.invokedActions.isEmpty())

        // Button invoke succeeds with replied = false (including on ongoing allowed notifications).
        val buttonResult = engine.execute("notifications.action", json("""{"key": "k-ok", "actionIndex": 0}"""))
        assertEquals(setOf("invoked", "key", "actionIndex", "replied"), buttonResult.keySet())
        assertTrue(buttonResult.get("invoked").asBoolean)
        assertEquals("k-ok", buttonResult.get("key").asString)
        assertEquals(0, buttonResult.get("actionIndex").asInt)
        assertFalse(buttonResult.get("replied").asBoolean)

        val ongoingResult = engine.execute("notifications.action", json("""{"key": "k-ongoing", "actionIndex": 0}"""))
        assertTrue(ongoingResult.get("invoked").asBoolean)
        assertFalse(ongoingResult.get("replied").asBoolean)

        // Inline reply succeeds with replied = true and forwards exact multi-line replyText.
        val replyParams = JsonObject().apply {
            addProperty("key", "k-ok")
            addProperty("actionIndex", 2)
            addProperty("replyText", "On my way!\nSee you in 5")
        }
        val replyResult = engine.execute("notifications.action", replyParams)
        assertEquals(setOf("invoked", "key", "actionIndex", "replied"), replyResult.keySet())
        assertTrue(replyResult.get("invoked").asBoolean)
        assertEquals("k-ok", replyResult.get("key").asString)
        assertEquals(2, replyResult.get("actionIndex").asInt)
        assertTrue(replyResult.get("replied").asBoolean)
        assertEquals(
            InvokedActionCall("k-ok", 2, "On my way!\nSee you in 5"),
            bridge.invokedActions.last(),
        )

        // Non-replyable action with replyText fails cleanly without swallowing IllegalStateException.
        assertFails<IllegalStateException>("Notification action does not support inline reply") {
            engine.execute("notifications.action", json("""{"key": "k-ok", "actionIndex": 0, "replyText": "Hi"}"""))
        }

        // Replyable action without replyText fails cleanly without swallowing IllegalStateException.
        assertFails<IllegalStateException>("Notification action requires replyText") {
            engine.execute("notifications.action", json("""{"key": "k-ok", "actionIndex": 2}"""))
        }

        // Invalid action index and canceled PendingIntent fail cleanly.
        assertFails<IllegalStateException>("Notification action not found") {
            engine.execute("notifications.action", json("""{"key": "k-ok", "actionIndex": 5}"""))
        }
        assertFails<IllegalStateException>("Notification action is no longer valid") {
            engine.execute("notifications.action", json("""{"key": "k-canceled", "actionIndex": 0}"""))
        }

        // Binder errors on findHeader and invokeAction wrapped cleanly.
        bridge.throwOnRead = SecurityException("revoked")
        assertFails<IllegalStateException>("Notification access is not granted") {
            engine.execute("notifications.action", json("""{"key": "k-ok", "actionIndex": 0}"""))
        }
        bridge.throwOnRead = RuntimeException("binder died")
        assertFails<IllegalStateException>("Notification listener is unavailable") {
            engine.execute("notifications.action", json("""{"key": "k-ok", "actionIndex": 0}"""))
        }
        bridge.throwOnRead = null
        bridge.throwOnAction = SecurityException("revoked")
        assertFails<IllegalStateException>("Notification access is not granted") {
            engine.execute("notifications.action", json("""{"key": "k-ok", "actionIndex": 0}"""))
        }
        bridge.throwOnAction = RuntimeException("binder died")
        assertFails<IllegalStateException>("Notification listener is unavailable") {
            engine.execute("notifications.action", json("""{"key": "k-ok", "actionIndex": 0}"""))
        }
    }

    @Test
    fun postedAndRemovedEventsRespectLifecycleGrantsConsentAndFilter() {
        val storage = FakeStorage(enabled = true)
        val emitted = mutableListOf<Pair<String, JsonObject>>()
        val engine = NotificationsEngine(selfPkg, storage, { true }, {})

        // Not started -> emits nothing.
        engine.grants(true)
        engine.onNotificationPosted(record("k-1"))
        engine.onNotificationRemoved(removed("k-1"), ongoing = false)
        assertTrue(emitted.isEmpty())

        // Started + enabled + granted -> emits allowed non-ongoing posted & removed.
        engine.startWithEventSink { type, data -> emitted.add(type to data) }
        engine.execute("notifications.configure", json("""{"denyPackages": ["com.example.denied"]}"""))

        engine.onNotificationPosted(record("k-self", packageName = selfPkg))
        engine.onNotificationPosted(record("k-denied", packageName = "com.example.denied"))
        engine.onNotificationPosted(record("k-ongoing", ongoing = true))
        engine.onNotificationRemoved(removed("k-ongoing"), ongoing = true)
        engine.onNotificationPosted(record("bad\nkey"))
        engine.onNotificationRemoved(removed("   "), ongoing = false)
        assertTrue(emitted.isEmpty())

        engine.onNotificationPosted(
            record(
                "k-ok",
                actions = listOf(NotificationActionItem(index = 1, title = "Reply", replyable = true, replyLabel = "Reply")),
            ),
        )
        engine.onNotificationRemoved(removed("k-ok"), ongoing = false)
        assertEquals(listOf("notifications.posted", "notifications.removed"), emitted.map { it.first })
        assertEquals("k-ok", emitted[0].second.get("key").asString)
        assertEquals(1, emitted[0].second.getAsJsonArray("actions").size())
        assertEquals("Reply", emitted[0].second.getAsJsonArray("actions")[0].asJsonObject.get("title").asString)
        assertEquals("k-ok", emitted[1].second.get("key").asString)

        // Enabling includeOngoing mirrors ongoing posted & removed too.
        emitted.clear()
        engine.execute("notifications.configure", json("""{"includeOngoing": true}"""))
        engine.onNotificationPosted(record("k-on", ongoing = true))
        engine.onNotificationRemoved(removed("k-on"), ongoing = true)
        assertEquals(2, emitted.size)

        // Revoking grant stops events immediately.
        emitted.clear()
        engine.grants(false)
        engine.onNotificationPosted(record("k-after-revoke"))
        engine.onNotificationRemoved(removed("k-after-revoke"), ongoing = false)
        assertTrue(emitted.isEmpty())

        // Re-granting works, then disabling locally stops events immediately.
        engine.grants(true)
        engine.setEnabled(false)
        engine.onNotificationPosted(record("k-after-disable"))
        engine.onNotificationRemoved(removed("k-after-disable"), ongoing = false)
        assertTrue(emitted.isEmpty())
    }

    @Test
    fun healthReportsExactSpecShapeAllStatusesAndFilteredActiveCountWithoutGrantLeak() {
        val storage = FakeStorage(enabled = false)
        var hasAccess = false
        val bridge = FakeListenerBridge(
            mutableListOf(
                record(key = "k-self", packageName = selfPkg),
                record(key = "k-denied", packageName = "com.example.denied"),
                record(key = "bad\nkey", packageName = "com.example.chat"),
                record(key = "k-ongoing", packageName = "com.example.chat", ongoing = true),
                record(key = "k-valid-1", packageName = "com.example.chat", ongoing = false),
                record(key = "k-valid-2", packageName = "com.example.mail", ongoing = false),
            ),
        )
        val engine = NotificationsEngine(selfPkg, storage, { hasAccess }, {}, listenerWaitTimeoutMs = 20L)
        engine.startWithEventSink { _, _ -> }

        // 1. disabled -> activeCount == 0
        val hDisabled = engine.health()
        assertEquals(setOf("enabled", "accessGranted", "listenerConnected", "activeCount", "status", "filter"), hDisabled.keySet())
        assertEquals("disabled", hDisabled.get("status").asString)
        assertFalse(hDisabled.get("enabled").asBoolean)
        assertEquals(0, hDisabled.get("activeCount").asInt)
        val fObj = hDisabled.getAsJsonObject("filter")
        assertEquals(setOf("allowPackagesCount", "denyPackagesCount", "includeOngoing", "maxTextLength"), fObj.keySet())
        assertEquals(500, fObj.get("maxTextLength").asInt)

        // 2. access_required -> activeCount == 0
        engine.setEnabled(true)
        val hAccess = engine.health()
        assertEquals("access_required", hAccess.get("status").asString)
        assertFalse(hAccess.get("accessGranted").asBoolean)
        assertEquals(0, hAccess.get("activeCount").asInt)

        // 3. listener_disconnected -> activeCount == 0
        hasAccess = true
        val hDisconnected = engine.health()
        assertEquals("listener_disconnected", hDisconnected.get("status").asString)
        assertTrue(hDisconnected.get("accessGranted").asBoolean)
        assertFalse(hDisconnected.get("listenerConnected").asBoolean)
        assertEquals(0, hDisconnected.get("activeCount").asInt)

        // 4. grant_required -> listener connected with 6 notifications, MUST still report activeCount == 0!
        engine.onListenerConnected(bridge)
        val hGrantRequired = engine.health()
        assertEquals("grant_required", hGrantRequired.get("status").asString)
        assertTrue(hGrantRequired.get("listenerConnected").asBoolean)
        assertEquals(0, hGrantRequired.get("activeCount").asInt)

        // 5. ready -> counts ONLY valid filter-matched notifications (k-valid-1 and k-valid-2).
        engine.grants(true)
        engine.execute("notifications.configure", json("""{"denyPackages": ["com.example.denied"]}"""))
        val hReady = engine.health()
        assertEquals("ready", hReady.get("status").asString)
        assertEquals(2, hReady.get("activeCount").asInt)
        assertEquals(0, hReady.getAsJsonObject("filter").get("allowPackagesCount").asInt)
        assertEquals(1, hReady.getAsJsonObject("filter").get("denyPackagesCount").asInt)

        // Turning includeOngoing = true includes k-ongoing (now 3 matching).
        engine.execute("notifications.configure", json("""{"includeOngoing": true}"""))
        assertEquals(3, engine.health().get("activeCount").asInt)

        // Restricting allowPackages to com.example.chat excludes com.example.mail (now 2 matching: k-valid-1 + k-ongoing).
        engine.execute("notifications.configure", json("""{"allowPackages": ["com.example.chat"]}"""))
        assertEquals(2, engine.health().get("activeCount").asInt)
    }

    @Test
    fun listenerLifecycleRacesAcrossStartStopAndServiceRecreation() {
        val storage = FakeStorage(enabled = true)
        val s1 = FakeListenerBridge(mutableListOf(record("k-s1")))
        val s2 = FakeListenerBridge(mutableListOf(record("k-s2")))
        var activeGlobal: NotificationListenerBridge? = s1

        // Listener already connected BEFORE engine construction / start.
        val engine = NotificationsEngine(
            selfPackage = selfPkg,
            storage = storage,
            accessCheck = { true },
            alertSink = {},
            activeListenerProvider = { activeGlobal },
        )
        engine.startWithEventSink { _, _ -> }
        engine.grants(true)
        assertEquals("ready", engine.health().get("status").asString)
        assertEquals("k-s1", engine.execute("notifications.list", JsonObject()).getAsJsonArray("notifications")[0].asJsonObject.get("key").asString)

        // stop() preserves connected listener across gateway restart.
        engine.stop()
        assertEquals("grant_required", engine.health().get("status").asString)
        assertTrue(engine.health().get("listenerConnected").asBoolean)
        engine.startWithEventSink { _, _ -> }
        engine.grants(true)
        assertEquals("ready", engine.health().get("status").asString)

        // Service recreation race: S2 connects, then stale S1 disconnects -> S2 MUST NOT be clobbered!
        activeGlobal = s2
        engine.onListenerConnected(s2)
        engine.onListenerDisconnected(s1)
        assertTrue(engine.health().get("listenerConnected").asBoolean)
        assertEquals("ready", engine.health().get("status").asString)
        val listFromS2 = engine.execute("notifications.list", JsonObject()).getAsJsonArray("notifications")
        assertEquals(1, listFromS2.size())
        assertEquals("k-s2", listFromS2[0].asJsonObject.get("key").asString)

        // Disconnecting S2 clears connection cleanly.
        activeGlobal = null
        engine.onListenerDisconnected(s2)
        assertFalse(engine.health().get("listenerConnected").asBoolean)
        assertEquals("listener_disconnected", engine.health().get("status").asString)
    }

    @Test
    fun setupAlertsLifecycle() {
        val storage = FakeStorage(enabled = false)
        var hasAccess = false
        val alerts = mutableListOf<Boolean>()
        val bridge = FakeListenerBridge()
        val engine = NotificationsEngine(selfPkg, storage, { hasAccess }, { alerts.add(it) })

        // Start while disabled -> cleared (false).
        engine.startWithEventSink { _, _ -> }
        assertEquals(false, alerts.last())

        // Enable while access is missing -> shown (true).
        alerts.clear()
        engine.setEnabled(true)
        assertEquals(listOf(true), alerts)

        // Grant access and connect listener -> cleared (false).
        alerts.clear()
        hasAccess = true
        engine.onListenerConnected(bridge)
        assertEquals(listOf(false), alerts)

        // Revoke access + disconnect while running & enabled -> shown (true).
        alerts.clear()
        hasAccess = false
        engine.onListenerDisconnected(bridge)
        assertEquals(listOf(true), alerts)

        // Stop clears alert (false).
        alerts.clear()
        engine.stop()
        assertEquals(listOf(false), alerts)

        // Re-start while still enabled without access -> shown (true); disabling clears (false).
        alerts.clear()
        engine.startWithEventSink { _, _ -> }
        assertEquals(listOf(true), alerts)
        alerts.clear()
        engine.setEnabled(false)
        assertEquals(listOf(false), alerts)
    }

    @Test
    fun coldBootCommandWaitsForListenerRebindAndSucceeds() {
        val storage = FakeStorage(enabled = true)
        val bridge = FakeListenerBridge(
            mutableListOf(
                record(
                    key = "k-boot",
                    clearable = true,
                    actions = listOf(NotificationActionItem(0, "Reply", replyable = true, replyLabel = "Reply")),
                ),
            ),
        )
        val rebindCalls = AtomicInteger(0)
        val connectOnRebind = AtomicBoolean(false)
        val spawned = mutableListOf<Thread>()
        lateinit var engine: NotificationsEngine
        engine = NotificationsEngine(
            selfPackage = selfPkg,
            storage = storage,
            accessCheck = { true },
            alertSink = {},
            requestRebind = {
                rebindCalls.incrementAndGet()
                if (connectOnRebind.compareAndSet(true, false)) {
                    val thread = Thread {
                        Thread.sleep(30L)
                        engine.onListenerConnected(bridge)
                    }
                    synchronized(spawned) { spawned.add(thread) }
                    thread.start()
                }
            },
            listenerWaitTimeoutMs = 500L,
        )

        // Start requests rebind once; repeated refreshAlert/grants calls are throttled (10s).
        engine.startWithEventSink { _, _ -> }
        engine.grants(true)
        engine.refreshAlert()
        engine.refreshAlert()
        assertEquals(1, rebindCalls.get())
        assertEquals("listener_disconnected", engine.health().get("status").asString)

        // notifications.list while disconnected triggers rebind, waits ~30 ms, and succeeds.
        connectOnRebind.set(true)
        val listed = engine.execute("notifications.list", JsonObject())
        val items = listed.getAsJsonArray("notifications")
        assertEquals(1, items.size())
        assertEquals("k-boot", items[0].asJsonObject.get("key").asString)
        assertEquals(2, rebindCalls.get())

        // Disconnect again, then notifications.dismiss while disconnected waits ~30 ms and succeeds.
        engine.onListenerDisconnected(bridge)
        assertEquals("listener_disconnected", engine.health().get("status").asString)
        connectOnRebind.set(true)
        val dismissed = engine.execute("notifications.dismiss", json("""{"key": "k-boot"}"""))
        assertTrue(dismissed.get("dismissed").asBoolean)
        assertEquals("k-boot", dismissed.get("key").asString)
        assertEquals(listOf("k-boot"), bridge.canceledKeys)
        assertEquals(3, rebindCalls.get())

        // Disconnect again, then notifications.action while disconnected waits ~30 ms and succeeds.
        engine.onListenerDisconnected(bridge)
        assertEquals("listener_disconnected", engine.health().get("status").asString)
        connectOnRebind.set(true)
        val acted = engine.execute(
            "notifications.action",
            json("""{"key": "k-boot", "actionIndex": 0, "replyText": "Hello after boot"}"""),
        )
        assertTrue(acted.get("invoked").asBoolean)
        assertEquals("k-boot", acted.get("key").asString)
        assertEquals(0, acted.get("actionIndex").asInt)
        assertTrue(acted.get("replied").asBoolean)
        assertEquals(listOf(InvokedActionCall("k-boot", 0, "Hello after boot")), bridge.invokedActions)
        assertEquals(4, rebindCalls.get())

        spawned.forEach { it.join(1_000L) }
    }

    @Test
    fun disconnectedListenerTimesOutCleanly() {
        val storage = FakeStorage(enabled = true)
        val rebindCalls = AtomicInteger(0)
        val engine = NotificationsEngine(
            selfPackage = selfPkg,
            storage = storage,
            accessCheck = { true },
            alertSink = {},
            requestRebind = { rebindCalls.incrementAndGet() },
            listenerWaitTimeoutMs = 60L,
        )
        engine.startWithEventSink { _, _ -> }
        engine.grants(true)
        val callsBefore = rebindCalls.get()
        assertEquals(1, callsBefore)

        val startNs = System.nanoTime()
        assertFails<IllegalStateException>("Notification listener is not connected") {
            engine.execute("notifications.list", JsonObject())
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
        assertTrue("Expected wait near 60ms timeout, got ${elapsedMs}ms", elapsedMs >= 45L)
        assertEquals(callsBefore + 1, rebindCalls.get())

        assertFails<IllegalStateException>("Notification listener is not connected") {
            engine.execute("notifications.dismiss", json("""{"key": "k-missing"}"""))
        }
        assertEquals(callsBefore + 2, rebindCalls.get())

        assertFails<IllegalStateException>("Notification listener is not connected") {
            engine.execute("notifications.action", json("""{"key": "k-missing", "actionIndex": 0}"""))
        }
        assertEquals(callsBefore + 3, rebindCalls.get())
    }

    @Test
    fun revocationOrStopDuringListenerWaitAbortsPromptlyAndNeverInvokesBridge() {
        fun verifyAbortDuringWait(
            command: String,
            params: JsonObject,
            expectedMessage: String,
            onWaitAction: (NotificationsEngine, FakeListenerBridge, AtomicBoolean) -> Unit,
        ) {
            val storage = FakeStorage(enabled = true)
            val hasAccess = AtomicBoolean(true)
            val bridge = FakeListenerBridge(mutableListOf(record(key = "k-1", clearable = true)))
            val triggerOnExecute = AtomicBoolean(false)
            val enteredWaitLatch = CountDownLatch(1)
            val spawned = mutableListOf<Thread>()
            lateinit var engine: NotificationsEngine
            engine = NotificationsEngine(
                selfPackage = selfPkg,
                storage = storage,
                accessCheck = { hasAccess.get() },
                alertSink = {},
                requestRebind = {
                    if (triggerOnExecute.compareAndSet(true, false)) {
                        val thread = Thread {
                            enteredWaitLatch.await(1L, TimeUnit.SECONDS)
                            onWaitAction(engine, bridge, hasAccess)
                        }
                        synchronized(spawned) { spawned.add(thread) }
                        thread.start()
                    }
                },
                listenerWaitTimeoutMs = 2_000L,
                onEnteringListenerWait = { enteredWaitLatch.countDown() },
            )
            engine.startWithEventSink { _, _ -> }
            engine.grants(true)
            triggerOnExecute.set(true)

            val startNs = System.nanoTime()
            assertFails<IllegalStateException>(expectedMessage) {
                engine.execute(command, params)
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
            assertTrue("Expected prompt abort well under 2000ms, got ${elapsedMs}ms", elapsedMs < 1_500L)
            spawned.forEach { it.join(1_000L) }
            assertEquals(0, bridge.activeRecordsCalls.get())
            assertEquals(0, bridge.findHeaderCalls.get())
            assertTrue(bridge.canceledKeys.isEmpty())
            assertTrue(bridge.invokedActions.isEmpty())
        }

        // 1. setEnabled(false) alone wakes the waiter promptly without onListenerConnected.
        verifyAbortDuringWait(
            command = "notifications.list",
            params = JsonObject(),
            expectedMessage = "Enable notification mirroring locally and grant notifications on the server",
        ) { engine, _, _ ->
            engine.setEnabled(false)
        }

        // 2. grants(false) alone wakes the waiter promptly without onListenerConnected.
        verifyAbortDuringWait(
            command = "notifications.dismiss",
            params = json("""{"key": "k-1"}"""),
            expectedMessage = "Enable notification mirroring locally and grant notifications on the server",
        ) { engine, _, _ ->
            engine.grants(false)
        }

        // 3. stop() alone wakes the waiter promptly without onListenerConnected.
        verifyAbortDuringWait(
            command = "notifications.dismiss",
            params = json("""{"key": "k-1"}"""),
            expectedMessage = "Enable notification mirroring locally and grant notifications on the server",
        ) { engine, _, _ ->
            engine.stop()
        }

        // 4. Even if onListenerConnected fires right after disable/revocation during wait, bridge is never invoked.
        verifyAbortDuringWait(
            command = "notifications.list",
            params = JsonObject(),
            expectedMessage = "Enable notification mirroring locally and grant notifications on the server",
        ) { engine, bridge, _ ->
            engine.setEnabled(false)
            engine.onListenerConnected(bridge)
        }
        verifyAbortDuringWait(
            command = "notifications.dismiss",
            params = json("""{"key": "k-1"}"""),
            expectedMessage = "Enable notification mirroring locally and grant notifications on the server",
        ) { engine, bridge, _ ->
            engine.grants(false)
            engine.onListenerConnected(bridge)
        }

        // 5. System Notification Access revoked during wait right before listener connects.
        verifyAbortDuringWait(
            command = "notifications.list",
            params = JsonObject(),
            expectedMessage = "Notification access is not granted in system settings",
        ) { engine, bridge, hasAccess ->
            hasAccess.set(false)
            engine.onListenerConnected(bridge)
        }

        // 6. Revocation during wait for notifications.action aborts promptly and never invokes bridge.
        verifyAbortDuringWait(
            command = "notifications.action",
            params = json("""{"key": "k-1", "actionIndex": 0}"""),
            expectedMessage = "Enable notification mirroring locally and grant notifications on the server",
        ) { engine, bridge, _ ->
            engine.grants(false)
            engine.onListenerConnected(bridge)
        }
    }

    @Test
    fun interruptionDuringListenerWaitExitsPromptlyAndPreservesInterruptFlag() {
        val storage = FakeStorage(enabled = true)
        val rebindOnExecute = AtomicBoolean(false)
        val rebindLatch = CountDownLatch(1)
        val enteredWaitLatch = CountDownLatch(1)
        val engine = NotificationsEngine(
            selfPackage = selfPkg,
            storage = storage,
            accessCheck = { true },
            alertSink = {},
            requestRebind = {
                if (rebindOnExecute.compareAndSet(true, false)) {
                    rebindLatch.countDown()
                }
            },
            listenerWaitTimeoutMs = 2_000L,
            onEnteringListenerWait = { enteredWaitLatch.countDown() },
        )
        engine.startWithEventSink { _, _ -> }
        engine.grants(true)
        rebindOnExecute.set(true)

        val thrown = AtomicReference<Throwable?>(null)
        val interruptedAfter = AtomicBoolean(false)
        val startNs = System.nanoTime()
        val worker = Thread {
            try {
                engine.execute("notifications.list", JsonObject())
            } catch (t: Throwable) {
                thrown.set(t)
                interruptedAfter.set(Thread.currentThread().isInterrupted)
            }
        }
        worker.start()

        assertTrue("Expected execute to request rebind", rebindLatch.await(1L, TimeUnit.SECONDS))
        assertTrue("Expected worker to enter listener wait", enteredWaitLatch.await(1L, TimeUnit.SECONDS))
        worker.interrupt()
        worker.join(1_500L)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)

        assertFalse("Worker thread should exit promptly after interruption", worker.isAlive)
        assertTrue("Expected prompt exit well under 2000ms, got ${elapsedMs}ms", elapsedMs < 1_500L)
        assertTrue("Expected interrupt flag to be preserved", interruptedAfter.get())
        val error = thrown.get()
        assertTrue("Expected IllegalStateException, got $error", error is IllegalStateException)
        assertTrue(
            "Expected message containing 'Notification listener is not connected', got '${error?.message}'",
            error?.message?.contains("Notification listener is not connected") == true,
        )
    }

    @Test
    fun healthRequestsThrottledRebindOnlyWhenRunningGrantedEnabledAccessibleAndDisconnected() {
        val storage = FakeStorage(enabled = false)
        var hasAccess = false
        val clockNs = AtomicLong(1_000_000_000L)
        val rebindCalls = AtomicInteger(0)
        val bridge = FakeListenerBridge()
        lateinit var engine: NotificationsEngine
        val lockFreeVerified = AtomicBoolean(false)
        engine = NotificationsEngine(
            selfPackage = selfPkg,
            storage = storage,
            accessCheck = { hasAccess },
            alertSink = {},
            requestRebind = {
                rebindCalls.incrementAndGet()
                // Verify requestRebind runs outside NotificationsEngine's lock by acquiring the lock on a worker thread.
                val probe = Thread { engine.filter() }
                probe.start()
                probe.join(500L)
                lockFreeVerified.set(!probe.isAlive)
            },
            nanoClock = { clockNs.get() },
        )

        // Not running, disabled, ungranted, no access -> no rebind.
        assertEquals("disabled", engine.health().get("status").asString)
        assertEquals(0, rebindCalls.get())

        // Enabled + access + granted, but NOT running -> no rebind.
        storage.setEnabled(true)
        hasAccess = true
        engine.grants(true)
        assertEquals("listener_disconnected", engine.health().get("status").asString)
        assertEquals(0, rebindCalls.get())

        // Start while access=false -> no rebind from start or health.
        hasAccess = false
        engine.startWithEventSink { _, _ -> }
        assertEquals("access_required", engine.health().get("status").asString)
        assertEquals(0, rebindCalls.get())

        // Locally disabled while running + granted + access -> no rebind.
        hasAccess = true
        storage.setEnabled(false)
        assertEquals("disabled", engine.health().get("status").asString)
        assertEquals(0, rebindCalls.get())

        // Ungranted while running + enabled + access -> no rebind from health().
        storage.setEnabled(true)
        engine.grants(false)
        // Clear any rebind recorded by grants(false) -> refreshAlert().
        rebindCalls.set(0)
        clockNs.addAndGet(TimeUnit.SECONDS.toNanos(11L))
        assertEquals("listener_disconnected", engine.health().get("status").asString)
        assertEquals(0, rebindCalls.get())

        // Running + granted + enabled + access + disconnected -> triggers throttled rebind without holding lock.
        engine.grants(true)
        rebindCalls.set(0)
        clockNs.addAndGet(TimeUnit.SECONDS.toNanos(11L))
        assertEquals("listener_disconnected", engine.health().get("status").asString)
        assertEquals(1, rebindCalls.get())
        assertTrue("Expected requestRebind to execute without holding engine lock", lockFreeVerified.get())

        // Within the 10-second throttle window -> second health() call does NOT trigger rebind.
        clockNs.addAndGet(TimeUnit.SECONDS.toNanos(9L))
        assertEquals("listener_disconnected", engine.health().get("status").asString)
        assertEquals(1, rebindCalls.get())

        // Past the 10-second throttle window -> next health() call triggers rebind again.
        clockNs.addAndGet(TimeUnit.SECONDS.toNanos(1L))
        assertEquals("listener_disconnected", engine.health().get("status").asString)
        assertEquals(2, rebindCalls.get())

        // Once listener connects -> health() does NOT trigger rebind even after throttle expires.
        engine.onListenerConnected(bridge)
        clockNs.addAndGet(TimeUnit.SECONDS.toNanos(30L))
        assertEquals("ready", engine.health().get("status").asString)
        assertEquals(2, rebindCalls.get())

        // After stop() and disconnect -> not running, so health() does NOT trigger rebind.
        engine.stop()
        engine.onListenerDisconnected(bridge)
        clockNs.addAndGet(TimeUnit.SECONDS.toNanos(30L))
        assertEquals("listener_disconnected", engine.health().get("status").asString)
        assertEquals(2, rebindCalls.get())
    }

    private inline fun <reified T : Throwable> assertFails(expectedSubstring: String? = null, block: () -> Unit) {
        try {
            block()
            fail("Expected ${T::class.java.simpleName}")
        } catch (e: Throwable) {
            if (e !is T) {
                fail("Expected ${T::class.java.simpleName}, got ${e.javaClass.simpleName}: ${e.message}")
            }
            if (expectedSubstring != null) {
                assertTrue(
                    "Expected message containing '$expectedSubstring', got '${e.message}'",
                    e.message?.contains(expectedSubstring) == true,
                )
            }
        }
    }
}
