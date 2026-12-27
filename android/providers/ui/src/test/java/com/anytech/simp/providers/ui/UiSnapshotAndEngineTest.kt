package com.anytech.simp.providers.ui

import android.content.SharedPreferences
import com.anytech.simp.core.CapabilityProvider
import com.anytech.simp.providers.ui.vendor.IntBox
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class UiSnapshotAndEngineTest {
    private val selfPkg = "com.anytech.simp"
    private fun obj(json: String) = JsonParser.parseString(json).asJsonObject

    private class FakeNode(
        override val packageName: String = "com.example.app",
        override val className: String = "android.widget.FrameLayout",
        override var rawText: String? = null,
        override var contentDescription: String? = null,
        override var rawHintText: String? = null,
        override var showingHintText: Boolean = false,
        override var resourceId: String? = null,
        override var boundsInScreen: IntBox = IntBox(0, 0, 1080, 1920),
        override var visibleToUser: Boolean = true,
        override var clickable: Boolean = false,
        override var longClickable: Boolean = false,
        override var editable: Boolean = false,
        override var scrollable: Boolean = false,
        override var focusable: Boolean = false,
        override var focused: Boolean = false,
        override var checkable: Boolean = false,
        override var checked: Boolean = false,
        override var selected: Boolean = false,
        override var enabled: Boolean = true,
        override var password: Boolean = false,
        val children: MutableList<FakeNode> = ArrayList(),
        var parentNode: FakeNode? = null,
        var refreshResult: Boolean = true,
        var onAction: ((Int, String?) -> Boolean)? = null,
        override val cycleKey: Any = Any(),
    ) : UiNodeRef {
        val actions = ArrayList<Pair<Int, String?>>()
        var recycledCount = 0

        fun add(child: FakeNode): FakeNode {
            child.parentNode = this
            children.add(child)
            return child
        }

        override val childCount: Int get() = children.size
        override fun getChild(index: Int): UiNodeRef? = children.getOrNull(index)
        override fun parent(): UiNodeRef? = parentNode
        override fun refresh(): Boolean = refreshResult
        override fun performAction(action: Int, textArg: String?): Boolean {
            actions.add(action to textArg)
            return onAction?.invoke(action, textArg) ?: when (action) {
                UiActions.ACTION_FOCUS -> true
                UiActions.ACTION_CLICK -> clickable
                UiActions.ACTION_LONG_CLICK -> longClickable
                UiActions.ACTION_SET_TEXT -> {
                    rawText = textArg
                    showingHintText = false
                    editable
                }
                UiActions.ACTION_IME_ENTER -> true
                UiActions.ACTION_SCROLL_FORWARD, UiActions.ACTION_SCROLL_BACKWARD -> scrollable
                else -> false
            }
        }

        override fun recycle() {
            recycledCount++
        }
    }

    private class FakeBackend(
        var connected: Boolean = true,
        var api: Int = 34,
        var display: DisplayInfo = DisplayInfo(1080, 1920, 0),
        var windowList: List<UiWindowRef> = emptyList(),
        var activeRoot: UiNodeRef? = null,
        var maxStrokes: Int = 10,
        var foregroundPkg: String? = "com.example.app",
        var selfVisibleOnScreen: Boolean = false,
        var selfRects: List<IntBox> = emptyList(),
        var lastEventMs: AtomicLong = AtomicLong(0L),
        var monoMs: AtomicLong = AtomicLong(1_000L),
        var focusedNode: UiNodeRef? = null,
    ) : UiBackend {
        val windowsCallCount = AtomicInteger(0)
        @Volatile var onWindowsPolled: (() -> Unit)? = null
        val selfRectsCallCount = AtomicInteger(0)
        val gestures = ArrayList<List<StrokeSpec>>()
        val globalActions = ArrayList<Int>()
        var gestureHandler: (List<StrokeSpec>, Long, AtomicBoolean) -> GestureOutcome = { _, _, _ -> GestureOutcome.Completed }
        var globalHandler: (Int) -> Boolean = { true }
        var screenshotHandler: (String, Int, Int, Int, AtomicBoolean) -> ScreenshotOutcome = { fmt, _, q, _, _ ->
            ScreenshotOutcome.Captured(
                format = fmt,
                mimeType = if (fmt == "jpeg") "image/jpeg" else "image/webp",
                width = 540,
                height = 960,
                originalWidth = 1080,
                originalHeight = 1920,
                quality = q,
                bytes = ByteArray(1024) { 42 },
                collectedAt = 123_456L,
            )
        }

        override fun isConnected() = connected
        override fun apiLevel() = api
        override fun displayInfo() = display
        override fun windows(): List<UiWindowRef> {
            windowsCallCount.incrementAndGet()
            onWindowsPolled?.invoke()
            return windowList
        }
        override fun rootInActiveWindow() = activeRoot
        override fun focusedInputNode() = focusedNode
        override fun maxGestureStrokeCount() = maxStrokes
        override fun lastActivityEventTimeMs() = lastEventMs.get()
        override fun monotonicTimeMs() = monoMs.get()
        override fun activeForegroundPackage() = foregroundPkg
        override fun visibleSelfRects(selfPackage: String): List<IntBox> {
            selfRectsCallCount.incrementAndGet()
            return selfRects
        }
        override fun isSelfPackageVisibleOnScreen(selfPackage: String) = selfVisibleOnScreen || selfRects.isNotEmpty()
        override fun dispatchGesture(strokes: List<StrokeSpec>, timeoutMs: Long, abortFlag: AtomicBoolean): GestureOutcome {
            synchronized(gestures) { gestures.add(strokes) }
            return gestureHandler(strokes, timeoutMs, abortFlag)
        }
        override fun performGlobalAction(globalActionId: Int): Boolean {
            globalActions.add(globalActionId)
            return globalHandler(globalActionId)
        }
        override fun takeScreenshot(format: String, maxDimension: Int, quality: Int, maxBytes: Int, abortFlag: AtomicBoolean): ScreenshotOutcome =
            screenshotHandler(format, maxDimension, quality, maxBytes, abortFlag)
    }

    private class FakeStorage(var on: Boolean = true, var stealth: Boolean = false) : UiStorage {
        override fun isEnabled() = on
        override fun setEnabled(value: Boolean) {
            on = value
            if (!value) stealth = false
        }
        override fun isStealthDisabled() = stealth
        override fun setStealthDisabled(value: Boolean) { stealth = value }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val map = ConcurrentHashMap<String, Any>()

        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? =
            (key?.let { map[it] } as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (key?.let { map[it] } as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String?, defValue: Int): Int =
            (key?.let { map[it] } as? Int) ?: defValue

        override fun getLong(key: String?, defValue: Long): Long =
            (key?.let { map[it] } as? Long) ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float =
            (key?.let { map[it] } as? Float) ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (key?.let { map[it] } as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = key != null && map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) {}
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) {}

        private inner class EditorImpl : SharedPreferences.Editor {
            private val staged = HashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor {
                staged[key] = value
                return this
            }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor {
                staged[key] = values?.toSet()
                return this
            }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor {
                staged[key] = value
                return this
            }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor {
                staged[key] = value
                return this
            }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor {
                staged[key] = value
                return this
            }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
                staged[key] = value
                return this
            }
            override fun remove(key: String): SharedPreferences.Editor {
                staged[key] = null
                return this
            }
            override fun clear(): SharedPreferences.Editor {
                clearAll = true
                return this
            }
            override fun commit(): Boolean {
                if (clearAll) map.clear()
                for ((k, v) in staged) {
                    if (v == null) map.remove(k) else map[k] = v
                }
                return true
            }
            override fun apply() {
                commit()
            }
        }
    }

    private fun newEngine(
        backend: FakeBackend,
        storage: FakeStorage = FakeStorage(true),
        accessGranted: () -> Boolean = { true },
        granted: Boolean = true,
        apiLevel: () -> Int = { backend.api },
        executor: java.util.concurrent.ExecutorService = Executors.newSingleThreadExecutor(),
        nanoClock: () -> Long = { System.nanoTime() },
    ): UiEngine {
        val engine = UiEngine(
            selfPackage = selfPkg,
            storage = storage,
            accessCheck = accessGranted,
            alertSink = {},
            activeBackendProvider = { backend },
            wallClockMs = { 1_700_000_000_000L },
            nanoClock = nanoClock,
            base64Encoder = { java.util.Base64.getEncoder().encodeToString(it) },
            executor = executor,
            apiLevelProvider = apiLevel,
        )
        engine.onServiceConnected(backend)
        engine.grants(granted)
        return engine
    }

    @Test fun treeFormatsCollapseWrappersEnforceBudgetAndRedactPasswords() {
        val root = FakeNode(className = "android.widget.FrameLayout", boundsInScreen = IntBox(0, 0, 1080, 1920))
        val zeroWrapper = FakeNode(className = "android.widget.LinearLayout", boundsInScreen = IntBox(0, 0, 0, 0))
        root.add(zeroWrapper)
        zeroWrapper.add(FakeNode(
            className = "android.widget.Button",
            rawText = "Submit",
            resourceId = "com.example.app:id/submit_btn",
            boundsInScreen = IntBox(100, 200, 400, 300),
            clickable = true,
        ))
        zeroWrapper.add(FakeNode(
            className = "android.widget.EditText",
            rawText = "super-secret-password",
            rawHintText = "Password",
            showingHintText = false,
            resourceId = "com.example.app:id/pw",
            boundsInScreen = IntBox(100, 350, 900, 450),
            editable = true,
            password = true,
        ))
        zeroWrapper.add(FakeNode(
            className = "android.widget.EditText",
            rawText = "Enter email",
            rawHintText = "Enter email",
            showingHintText = true,
            boundsInScreen = IntBox(100, 500, 900, 600),
            editable = true,
        ))
        val backend = FakeBackend(
            windowList = listOf(UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "Login", true, true, root)),
        )
        val engine = newEngine(backend)

        val compact = engine.execute("ui.tree", obj("""{"format":"compact"}"""))
        assertTrue(compact.has("ui_schema"))
        assertEquals("compact", compact.get("format").asString)
        val compactStr = compact.toString()
        assertFalse("Password text must be redacted", compactStr.contains("super-secret-password"))
        assertTrue("Password flag must be emitted", compactStr.contains("\"pwd\":true"))
        assertFalse("showingHintText must not duplicate hint into txt", compactStr.contains("\"txt\":\"Enter email\""))
        assertTrue("Hint text must be preserved on API 26+", compactStr.contains("\"hint\":\"Enter email\""))
        assertTrue("Child matching root package should elide pkg", !compact.getAsJsonArray("elements").toString().contains("\"pkg\""))
        assertFalse("Zero-size wrapper must be collapsed", compact.getAsJsonArray("elements").toString().contains("LinearLayout"))
        assertEquals("Root grouping frame plus 3 meaningful children", 4, compact.get("nodeCount").asInt)

        val textTree = engine.execute("ui.tree", obj("""{"format":"text"}"""))
        assertTrue(textTree.get("text").asString.contains("Button \"Submit\" rid=submit_btn"))
        assertFalse(textTree.get("text").asString.contains("super-secret-password"))

        val jsonTree = engine.execute("ui.tree", obj("""{"format":"json"}"""))
        assertFalse(jsonTree.toString().contains("super-secret-password"))
        assertEquals("android.widget.FrameLayout", jsonTree.getAsJsonArray("elements").get(0).asJsonObject.get("className").asString)

        // Password oracle protection: text/textContains MUST never match raw password text, while hint matches.
        val oracle = engine.execute("ui.find", obj("""{"textContains":"super-secret"}"""))
        assertEquals(0, oracle.get("count").asInt)
        val byHint = engine.execute("ui.find", obj("""{"hint":"Password"}"""))
        assertEquals(1, byHint.get("count").asInt)
        assertTrue(byHint.getAsJsonArray("matches").get(0).asJsonObject.get("password").asBoolean)

        // API 25 omits hintText disambiguation cleanly.
        backend.api = 25
        val legacyTree = engine.execute("ui.tree", obj("""{"format":"compact"}"""))
        val legacyElements = legacyTree.getAsJsonArray("elements").toString()
        assertFalse(legacyElements.contains("\"hint\""))
        assertTrue(legacyElements.contains("\"txt\":\"Enter email\""))
    }

    @Test fun treeEnforces100KiBByteBudgetAcrossFormatsAndFind() {
        val root = FakeNode(boundsInScreen = IntBox(0, 0, 1080, 1920))
        val bigText = "X".repeat(900)
        for (i in 0 until 220) {
            root.add(FakeNode(
                className = "android.widget.TextView",
                rawText = "item-$i-$bigText",
                resourceId = "com.example.app:id/item_$i",
                boundsInScreen = IntBox(0, i % 1000, 1000, (i % 1000) + 100),
            ))
        }
        val backend = FakeBackend(
            windowList = listOf(UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "Big", true, true, root)),
        )
        val engine = newEngine(backend)

        for (fmt in listOf("compact", "text", "json")) {
            val res = engine.execute("ui.tree", obj("""{"format":"$fmt","maxNodes":500}"""))
            val bytes = res.toString().toByteArray(StandardCharsets.UTF_8).size
            assertTrue("$fmt exceeded 100 KiB budget: $bytes", bytes <= UiSnapshotBuilder.INNER_RESULT_BUDGET_BYTES)
            assertTrue("$fmt should mark truncated", res.get("truncated").asBoolean)
        }
        val found = engine.execute("ui.find", obj("""{"textContains":"item-","limit":100}"""))
        val findBytes = found.toString().toByteArray(StandardCharsets.UTF_8).size
        assertTrue("ui.find exceeded 100 KiB budget: $findBytes", findBytes <= UiSnapshotBuilder.INNER_RESULT_BUDGET_BYTES)
        assertTrue(found.get("truncated").asBoolean)
    }

    @Test fun occlusionSelfExclusionEmptyOverlayWebViewAndCycles() {
        // Underlying app window has a covered button (center), an uncovered button (top), and a WebView with invisible child.
        val appRoot = FakeNode(boundsInScreen = IntBox(0, 0, 1080, 1920))
        appRoot.add(FakeNode(className = "android.widget.Button", rawText = "TopVisible", boundsInScreen = IntBox(100, 50, 400, 150), clickable = true))
        appRoot.add(FakeNode(className = "android.widget.Button", rawText = "HiddenBehindDialog", boundsInScreen = IntBox(200, 700, 800, 900), clickable = true))
        val webView = appRoot.add(FakeNode(className = "android.webkit.WebView", boundsInScreen = IntBox(0, 1600, 1080, 1900)))
        webView.add(FakeNode(className = "android.widget.TextView", rawText = "WebViewLink", boundsInScreen = IntBox(20, 1650, 400, 1750), visibleToUser = false, clickable = true))
        // Add a parent-child cycle.
        val cyclic = FakeNode(className = "android.widget.TextView", rawText = "Cyclic", boundsInScreen = IntBox(0, 200, 200, 250))
        appRoot.add(cyclic)
        cyclic.add(cyclic)

        val dialogRoot = FakeNode(boundsInScreen = IntBox(100, 600, 980, 1200))
        dialogRoot.add(FakeNode(className = "android.widget.Button", rawText = "DialogOK", boundsInScreen = IntBox(300, 900, 700, 1050), clickable = true))

        // SIMP own window covering top area must be excluded AND must NOT occlude TopVisible.
        val simpRoot = FakeNode(packageName = selfPkg, boundsInScreen = IntBox(0, 0, 1080, 500))
        simpRoot.add(FakeNode(packageName = selfPkg, className = "android.widget.Button", rawText = "SimpSecret", boundsInScreen = IntBox(0, 0, 400, 200), clickable = true))

        // Fullscreen empty system overlay must NOT occlude underlying app.
        val emptySysRoot = FakeNode(packageName = "com.android.systemui", boundsInScreen = IntBox(0, 0, 1080, 1920), visibleToUser = true)

        val backend = FakeBackend(
            windowList = listOf(
                UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "App", false, false, appRoot),
                UiWindowRef(2, UiActions.WINDOW_TYPE_APPLICATION, IntBox(100, 600, 980, 1200), 2, "Dialog", true, true, dialogRoot),
                UiWindowRef(3, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 500), 3, "SIMP", false, false, simpRoot),
                UiWindowRef(4, UiActions.WINDOW_TYPE_SYSTEM, IntBox(0, 0, 1080, 1920), 4, null, false, false, emptySysRoot),
            ),
        )
        val engine = newEngine(backend)

        val found = engine.execute("ui.find", obj("""{"packageName":"com.example.app"}"""))
        val texts = found.getAsJsonArray("matches").mapNotNull { it.asJsonObject.get("text")?.asString }
        assertTrue(texts.contains("TopVisible"))
        assertTrue(texts.contains("DialogOK"))
        assertTrue("WebView child with isVisibleToUser=false must be kept", texts.contains("WebViewLink"))
        assertTrue("Cycle must terminate keeping single node", texts.count { it == "Cyclic" } == 1)
        assertFalse("Occluded button behind dialog must be hidden", texts.contains("HiddenBehindDialog"))
        assertFalse("SIMP node must be excluded", texts.contains("SimpSecret"))

        val withOccluded = engine.execute("ui.find", obj("""{"text":"HiddenBehindDialog","includeOccluded":true}"""))
        assertEquals(1, withOccluded.get("count").asInt)

        // Foreground SIMP blocks coordinate tap, gesture, and screenshot, while ui.global remains allowed.
        backend.foregroundPkg = selfPkg
        assertThrowsMsg("SIMP") { engine.execute("ui.tap", obj("""{"x":100,"y":100}""")) }
        assertThrowsMsg("SIMP") { engine.execute("ui.gesture", obj("""{"strokes":[{"points":[{"x":100,"y":100}],"durationMs":50}]}""")) }
        assertThrowsMsg("SIMP") { engine.execute("ui.screenshot", obj("{}")) }
        val global = engine.execute("ui.global", obj("""{"action":"home"}"""))
        assertTrue(global.get("performed").asBoolean)
    }

    @Test fun tapAncestorWalkGestureFallbackDoubleTapAndCacheEviction() {
        val row = FakeNode(className = "android.view.ViewGroup", boundsInScreen = IntBox(0, 100, 1000, 220), clickable = true, longClickable = true)
        var mid = row
        repeat(4) { mid = mid.add(FakeNode(className = "android.view.ViewGroup", boundsInScreen = IntBox(0, 100, 1000, 220))) }
        val label = mid.add(FakeNode(className = "android.widget.TextView", rawText = "NestedItem", boundsInScreen = IntBox(100, 120, 400, 200)))

        val root = FakeNode(boundsInScreen = IntBox(0, 0, 1080, 1920))
        root.add(row)
        val backend = FakeBackend(
            windowList = listOf(UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "Main", true, true, root)),
        )
        val engine = newEngine(backend)

        // 5-ancestor walk finds clickable row and invokes ACTION_CLICK.
        val tapRes = engine.execute("ui.tap", obj("""{"text":"NestedItem"}"""))
        assertEquals("action_click", tapRes.get("method").asString)
        assertTrue(row.actions.any { it.first == UiActions.ACTION_CLICK })

        // Long press walks to longClickable row.
        val longRes = engine.execute("ui.tap", obj("""{"text":"NestedItem","longPress":true}"""))
        assertEquals("action_long_click", longRes.get("method").asString)

        // Refused action falls back to gesture tap at center.
        row.onAction = { _, _ -> false }
        val fallbackRes = engine.execute("ui.tap", obj("""{"text":"NestedItem"}"""))
        assertEquals("gesture_tap", fallbackRes.get("method").asString)
        assertEquals(250, fallbackRes.get("x").asInt)
        assertEquals(160, fallbackRes.get("y").asInt)

        // fallbackToGesture: false fails instead of gesturing.
        assertThrowsMsg("refused") { engine.execute("ui.tap", obj("""{"text":"NestedItem","fallbackToGesture":false}""")) }

        // Double tap dispatches two 50ms taps.
        backend.gestures.clear()
        val dbl = engine.execute("ui.tap", obj("""{"x":300,"y":400,"doubleTap":true}"""))
        assertEquals("gesture_double_tap", dbl.get("method").asString)
        assertEquals(2, backend.gestures.size)
        assertEquals(50L, backend.gestures[0][0].durationMs)
        assertEquals(50L, backend.gestures[1][0].durationMs)

        // Out-of-bounds coords rejected.
        assertThrowsMsg("outside display") { engine.execute("ui.tap", obj("""{"x":2000,"y":100}""")) }

        // Stale snapshotId/nodeId rejected when refresh returns false.
        val find = engine.execute("ui.find", obj("""{"text":"NestedItem"}"""))
        val snapId = find.get("snapshotId").asString
        val nodeId = find.getAsJsonArray("matches").get(0).asJsonObject.get("id").asInt
        label.refreshResult = false
        assertThrowsMsg("stale") { engine.execute("ui.tap", obj("""{"snapshotId":"$snapId","nodeId":$nodeId}""")) }
        label.refreshResult = true

        // LRU cache evicts after 8 snapshots.
        val firstSnap = engine.execute("ui.find", obj("""{"text":"NestedItem"}""")).get("snapshotId").asString
        repeat(8) { engine.execute("ui.find", obj("""{"text":"NestedItem"}""")) }
        assertEquals(8, engine.cachedSnapshotCount())
        assertThrowsMsg("Stale or unknown") { engine.execute("ui.tap", obj("""{"snapshotId":"$firstSnap","nodeId":1}""")) }
    }

    @Test fun typeModesPasswordAppendGuardAndApi30Submit() {
        val email = FakeNode(
            className = "android.widget.EditText",
            rawText = "Email hint",
            rawHintText = "Email",
            showingHintText = true,
            boundsInScreen = IntBox(0, 100, 1000, 200),
            editable = true,
            focused = true,
        )
        val pw = FakeNode(
            className = "android.widget.EditText",
            rawText = "secret",
            rawHintText = "Password",
            showingHintText = false,
            boundsInScreen = IntBox(0, 300, 1000, 400),
            editable = true,
            password = true,
        )
        val root = FakeNode().apply { add(email); add(pw) }
        val backend = FakeBackend(
            api = 34,
            windowList = listOf(UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "Form", true, true, root)),
        )
        val engine = newEngine(backend)

        // Append on empty input showing hint skips hint text.
        val appended = engine.execute("ui.type", obj("""{"mode":"append","text":"a@b.com"}"""))
        assertEquals("a@b.com", email.rawText)
        assertEquals(7, appended.get("length").asInt)

        // Append again concatenates.
        engine.execute("ui.type", obj("""{"mode":"append","text":"!"}"""))
        assertEquals("a@b.com!", email.rawText)

        // Replace with submit invokes ACTION_IME_ENTER on API 30+.
        val submitted = engine.execute("ui.type", obj("""{"mode":"replace","text":"go","submit":true}"""))
        assertTrue(submitted.get("submitted").asBoolean)
        assertTrue(email.actions.any { it.first == UiActions.ACTION_IME_ENTER })

        // API 29 rejects submit before mutating field.
        backend.api = 29
        assertThrowsMsg("API 30") { engine.execute("ui.type", obj("""{"mode":"replace","text":"nope","submit":true}""")) }
        assertEquals("go", email.rawText)

        // Password append rejected; password clear via hint allowed.
        backend.api = 34
        assertThrowsMsg("password") { engine.execute("ui.type", obj("""{"hint":"Password","mode":"append","text":"x"}""")) }
        val cleared = engine.execute("ui.type", obj("""{"hint":"Password","mode":"clear"}"""))
        assertTrue(cleared.get("updated").asBoolean)
        assertEquals("", pw.rawText)
    }

    @Test fun scrollDirectionsAndedPredicatesAndTimeout() {
        val list = FakeNode(className = "androidx.recyclerview.widget.RecyclerView", boundsInScreen = IntBox(0, 100, 1080, 1800), scrollable = true)
        list.add(FakeNode(className = "android.widget.TextView", rawText = "Target", contentDescription = "Wrong", resourceId = "com.example.app:id/a", boundsInScreen = IntBox(0, 200, 500, 300)))
        list.add(FakeNode(className = "android.widget.TextView", rawText = "Secret", contentDescription = "Right", resourceId = "com.example.app:id/b", boundsInScreen = IntBox(0, 400, 500, 500), password = true))
        val root = FakeNode().apply { add(list) }
        val backend = FakeBackend(
            windowList = listOf(UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "List", true, true, root)),
        )
        val engine = newEngine(backend)

        // Vertical down uses ACTION_SCROLL_FORWARD.
        val down = engine.execute("ui.scroll", obj("""{"direction":"down"}"""))
        assertTrue(down.get("scrolled").asBoolean)
        assertEquals(UiActions.ACTION_SCROLL_FORWARD, list.actions.last().first)

        // Vertical up uses ACTION_SCROLL_BACKWARD.
        engine.execute("ui.scroll", obj("""{"direction":"up"}"""))
        assertEquals(UiActions.ACTION_SCROLL_BACKWARD, list.actions.last().first)

        // Horizontal right swipes finger leftward (x1 > x2), inset from screen edges.
        backend.gestures.clear()
        engine.execute("ui.scroll", obj("""{"direction":"right"}"""))
        val rightStroke = backend.gestures.single().single()
        assertTrue(rightStroke.points[0].x > rightStroke.points[1].x)
        assertTrue(rightStroke.points[1].x >= 48)

        // Horizontal left swipes finger rightward (x1 < x2).
        backend.gestures.clear()
        engine.execute("ui.scroll", obj("""{"direction":"left"}"""))
        val leftStroke = backend.gestures.single().single()
        assertTrue(leftStroke.points[0].x < leftStroke.points[1].x)

        // ANDed find* rejects partial match and password oracle.
        val notMatched = engine.execute("ui.scroll", obj("""{"direction":"down","findTextContains":"Target","findDescriptionContains":"Right","steps":1,"settleMs":100}"""))
        assertFalse(notMatched.get("found").asBoolean)
        val oracle = engine.execute("ui.scroll", obj("""{"direction":"down","findTextContains":"Secret","steps":1,"settleMs":100}"""))
        assertFalse(oracle.get("found").asBoolean)

        // Wall-clock timeout stops loop and sets timedOut: true.
        val fakeNs = AtomicLong(0L)
        val slowEngine = newEngine(backend, nanoClock = { fakeNs.getAndAdd(TimeUnit.MILLISECONDS.toNanos(600)) })
        val timedOut = slowEngine.execute("ui.scroll", obj("""{"direction":"down","findTextContains":"Missing","steps":10,"settleMs":200,"timeoutMs":1000}"""))
        assertTrue(timedOut.get("timedOut").asBoolean)
        assertFalse(timedOut.get("found").asBoolean)
    }

    @Test fun waitIdleHandlesZeroLastEventTimeAndPresentGoneStates() {
        val backend = FakeBackend(lastEventMs = AtomicLong(0L), monoMs = AtomicLong(1_000L))
        val root = FakeNode().apply {
            add(FakeNode(className = "android.widget.TextView", rawText = "Ready", boundsInScreen = IntBox(0, 0, 200, 100)))
        }
        backend.windowList = listOf(UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "Main", true, true, root))
        val engine = newEngine(backend)

        // lastEventTime == 0L must NOT settle immediately; should wait at least quietPeriodMs.
        val start = System.nanoTime()
        val ticker = Executors.newSingleThreadScheduledExecutor()
        ticker.scheduleAtFixedRate({ backend.monoMs.addAndGet(50L) }, 10, 10, TimeUnit.MILLISECONDS)
        try {
            val idle = engine.execute("ui.wait", obj("""{"state":"idle","quietPeriodMs":150,"timeoutMs":2000}"""))
            assertTrue(idle.get("satisfied").asBoolean)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            assertTrue("Expected idle wait to enforce quietPeriodMs when lastEventTime==0, elapsed=${elapsedMs}ms", elapsedMs >= 20L)
            assertTrue(backend.monoMs.get() >= 1_150L)
        } finally {
            ticker.shutdownNow()
        }

        // Real prior event already older than quietPeriodMs settles immediately.
        backend.lastEventMs.set(1_000L)
        backend.monoMs.set(2_000L)
        val settled = engine.execute("ui.wait", obj("""{"state":"idle","quietPeriodMs":300,"timeoutMs":1000}"""))
        assertTrue(settled.get("satisfied").asBoolean)

        val present = engine.execute("ui.wait", obj("""{"state":"present","text":"Ready","timeoutMs":500}"""))
        assertTrue(present.get("satisfied").asBoolean)
        assertNotNull(present.get("snapshotId"))

        val goneTimeout = engine.execute("ui.wait", obj("""{"state":"gone","text":"Ready","timeoutMs":150,"pollIntervalMs":100}"""))
        assertFalse(goneTimeout.get("satisfied").asBoolean)
    }

    @Test fun screenshotApiCheckAndEncoderStepDown() {
        val backend = FakeBackend(api = 29)
        val engine = newEngine(backend)
        assertThrowsMsg("API 30") { engine.execute("ui.screenshot", obj("{}")) }

        backend.api = 34
        val shot = engine.execute("ui.screenshot", obj("""{"format":"jpeg","maxBytes":4096}"""))
        assertEquals("jpeg", shot.get("format").asString)
        assertEquals("image/jpeg", shot.get("mimeType").asString)
        assertEquals(1024, shot.get("byteLength").asInt)
        assertEquals(1024, java.util.Base64.getDecoder().decode(shot.get("data").asString).size)

        val attempts = ArrayList<Triple<Int, Int, Int>>()
        val prepared = ArrayList<Pair<Int, Int>>()
        val released = ArrayList<Pair<Int, Int>>()
        val encoded = ScreenshotEncoder.encodeToBudget(
            origWidth = 2000,
            origHeight = 1000,
            maxDimension = 1024,
            initialQuality = 70,
            maxBytes = 5000,
            prepareScaled = { w, h ->
                val dim = w to h
                prepared.add(dim)
                dim
            },
            compress = { (w, h), q ->
                attempts.add(Triple(w, h, q))
                // Fit once dimensions drop <= 600 and quality <= 35.
                if (w <= 600 && q <= 35) ByteArray(4800) else ByteArray(12_000)
            },
            releaseScaled = { released.add(it) },
        )
        assertNotNull(encoded)
        assertTrue(encoded!!.bytes.size <= 5000)
        assertTrue(encoded.width <= 600)
        assertTrue(encoded.quality <= 35)
        assertEquals(1024, attempts.first().first)
        assertEquals("Each (w,h) must be scaled only once across quality retries", prepared.size, prepared.distinct().size)
        assertEquals("Every prepared scaled surface must be released", prepared.size, released.size)
        assertEquals("Dimension ladder must reach 160px long edge", 160, ScreenshotEncoder.dimensionLadder(2000, 1000, 1024).last().first)
    }

    @Test fun asyncExecutionIsFifoAndAbortsCooperativelyOnRevocation() {
        val root = FakeNode().apply {
            add(FakeNode(className = "android.widget.TextView", rawText = "Stay", boundsInScreen = IntBox(0, 0, 100, 100)))
        }
        val backend = FakeBackend(
            windowList = listOf(UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "Main", true, true, root)),
        )
        val engine = newEngine(backend)

        // Seed snapshot cache, verify revoke aborts in-flight ui.wait quickly and clears cache.
        engine.execute("ui.find", obj("""{"text":"Stay"}"""))
        assertEquals(1, engine.cachedSnapshotCount())

        val done = CountDownLatch(1)
        val firstWaitPoll = CountDownLatch(1)
        backend.onWindowsPolled = { firstWaitPoll.countDown() }
        val failedError = AtomicReference<String?>(null)
        val startNs = System.nanoTime()
        engine.executeAsync("ui.wait", obj("""{"state":"gone","text":"Stay","timeoutMs":10000,"pollIntervalMs":2000}"""), object : CapabilityProvider.ResultCallback {
            override fun succeeded(result: JsonObject) {
                failedError.set("UNEXPECTED_SUCCESS")
                done.countDown()
            }
            override fun failed(error: String) {
                failedError.set(error)
                done.countDown()
            }
        })
        assertTrue("Expected ui.wait to enter first windows() poll", firstWaitPoll.await(2, TimeUnit.SECONDS))
        backend.onWindowsPolled = null
        engine.grants(false)
        assertTrue("Expected fast cooperative abort on revocation", done.await(1, TimeUnit.SECONDS))
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
        assertTrue("Abort took too long: ${elapsedMs}ms", elapsedMs < 1500)
        assertTrue(failedError.get()!!.contains("revoked"))
        assertEquals(0, engine.cachedSnapshotCount())

        // FIFO order: first queued command finishes before second starts.
        engine.grants(true)
        val order = ArrayList<String>()
        val both = CountDownLatch(2)
        val firstGestureStarted = CountDownLatch(1)
        val releaseFirstGesture = CountDownLatch(1)
        val gestureInvocations = AtomicInteger(0)
        val activeCount = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        backend.gestureHandler = { _, _, _ ->
            val callNum = gestureInvocations.incrementAndGet()
            val cur = activeCount.incrementAndGet()
            maxConcurrent.updateAndGet { maxOf(it, cur) }
            if (callNum == 1) {
                firstGestureStarted.countDown()
                releaseFirstGesture.await(2, TimeUnit.SECONDS)
            }
            activeCount.decrementAndGet()
            GestureOutcome.Completed
        }
        engine.executeAsync("ui.gesture", obj("""{"strokes":[{"points":[{"x":10,"y":10}],"durationMs":50}]}"""), object : CapabilityProvider.ResultCallback {
            override fun succeeded(result: JsonObject) { synchronized(order) { order.add("first") }; both.countDown() }
            override fun failed(error: String) { synchronized(order) { order.add("fail1:$error") }; both.countDown() }
        })
        assertTrue(firstGestureStarted.await(2, TimeUnit.SECONDS))
        engine.executeAsync("ui.gesture", obj("""{"strokes":[{"points":[{"x":20,"y":20}],"durationMs":50}]}"""), object : CapabilityProvider.ResultCallback {
            override fun succeeded(result: JsonObject) { synchronized(order) { order.add("second") }; both.countDown() }
            override fun failed(error: String) { synchronized(order) { order.add("fail2:$error") }; both.countDown() }
        })
        releaseFirstGesture.countDown()
        assertTrue(both.await(2, TimeUnit.SECONDS))
        assertEquals(listOf("first", "second"), order)
        assertEquals(1, maxConcurrent.get())
    }

    @Test fun uiSetupComponentCheckAndHealthStatuses() {
        val pkg = "com.anytech.simp.dev"
        val cls = "com.anytech.simp.providers.ui.SimpAccessibilityService"
        assertTrue(UiSetup.isServiceListed("com.other/a.Svc:$pkg/$cls", pkg, cls))
        assertTrue(UiSetup.isServiceListed("$pkg/.Svc", pkg, "$pkg.Svc"))
        assertFalse(UiSetup.isServiceListed("$pkg/com.other.Svc", pkg, cls))
        assertFalse(UiSetup.isServiceListed("$pkg.evil/$cls", pkg, cls))
        assertFalse(UiSetup.isServiceListed("$pkg/$cls/extra", pkg, cls))
        assertFalse(UiSetup.isServiceListed("", pkg, cls))

        val storage = FakeStorage(false)
        var access = false
        val backend = FakeBackend(connected = false, api = 29, foregroundPkg = "com.example." + "x".repeat(300))
        val engine = newEngine(backend, storage = storage, accessGranted = { access })
        assertEquals("disabled", engine.health().get("status").asString)
        assertFalse(engine.health().get("screenshotSupported").asBoolean)

        storage.on = true
        assertEquals("access_denied", engine.health().get("status").asString)

        access = true
        assertEquals("disconnected", engine.health().get("status").asString)

        backend.connected = true
        val ready = engine.health()
        assertEquals("ready", ready.get("status").asString)
        assertEquals(256, ready.get("activePackage").asString.length)
        assertNull(ready.get("windowTitle"))
    }

    @Test fun maxNodesPreservesPartialTreeAndPreOrderIndexing() {
        val root = FakeNode(className = "android.widget.LinearLayout", boundsInScreen = IntBox(0, 0, 1080, 1920), clickable = true, rawText = "ItemParent")
        val matchingChild = root.add(FakeNode(className = "android.widget.TextView", boundsInScreen = IntBox(10, 10, 500, 100), clickable = true, rawText = "ItemChild"))
        for (i in 0 until 298) {
            root.add(FakeNode(className = "android.widget.TextView", rawText = "Row $i", boundsInScreen = IntBox(0, (i % 100) * 10, 800, (i % 100) * 10 + 10)))
        }
        val backend = FakeBackend(
            windowList = listOf(UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "Big", true, true, root)),
        )
        val engine = newEngine(backend)

        for (fmt in listOf("compact", "text", "json")) {
            val res = engine.execute("ui.tree", obj("""{"format":"$fmt","maxNodes":50}"""))
            assertEquals("$fmt nodeCount should be 50", 50, res.get("nodeCount").asInt)
            assertTrue("$fmt should mark truncated", res.get("truncated").asBoolean)
            if (fmt == "text") {
                assertTrue(res.get("text").asString.isNotEmpty())
            } else {
                assertTrue("$fmt elements must not be wiped out", res.getAsJsonArray("elements").size() > 0)
            }
        }

        // Pre-order selector indexing: parent precedes child.
        val found = engine.execute("ui.find", obj("""{"textContains":"Item"}"""))
        assertEquals("ItemParent", found.getAsJsonArray("matches").get(0).asJsonObject.get("text").asString)
        assertEquals("ItemChild", found.getAsJsonArray("matches").get(1).asJsonObject.get("text").asString)

        val tap0 = engine.execute("ui.tap", obj("""{"textContains":"Item","index":0}"""))
        assertEquals("action_click", tap0.get("method").asString)
        assertTrue(root.actions.any { it.first == UiActions.ACTION_CLICK })
        assertTrue(matchingChild.actions.isEmpty())

        val tap1 = engine.execute("ui.tap", obj("""{"textContains":"Item","index":1}"""))
        assertEquals("action_click", tap1.get("method").asString)
        assertTrue(matchingChild.actions.any { it.first == UiActions.ACTION_CLICK })
    }

    @Test fun deferredRecyclingPreventsMidTraversalRecyclingAndGestureBlocksVisibleSelfWindow() {
        var recycledDuringGetChild = false
        val skipped = FakeNode(className = "android.widget.TextView", rawText = "Hidden", visibleToUser = false, boundsInScreen = IntBox(0, 0, 100, 100))
        val visible = FakeNode(className = "android.widget.Button", rawText = "OK", boundsInScreen = IntBox(0, 100, 200, 200), clickable = true)
        val root = object : UiNodeRef by FakeNode(boundsInScreen = IntBox(0, 0, 1080, 1920)) {
            override val childCount = 2
            override fun getChild(index: Int): UiNodeRef? {
                if (index == 1 && skipped.recycledCount > 0) recycledDuringGetChild = true
                return if (index == 0) skipped else visible
            }
        }
        val backend = FakeBackend(
            foregroundPkg = "com.example.app",
            windowList = listOf(UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "App", true, true, root)),
            selfRects = listOf(IntBox(400, 400, 601, 601)),
        )
        val engine = newEngine(backend)

        val res = engine.execute("ui.find", obj("""{"text":"OK"}"""))
        assertEquals(1, res.get("count").asInt)
        assertFalse("Skipped node must not be recycled mid-traversal while visited set is live", recycledDuringGetChild)
        assertEquals("Skipped node must still be recycled after traversal finishes", 1, skipped.recycledCount)

        // Split-screen/overlay self-tap guard on ui.gesture even when another app is active foreground.
        backend.selfRectsCallCount.set(0)
        assertThrowsMsg("SIMP") {
            engine.execute("ui.gesture", obj("""{"strokes":[{"points":[{"x":500,"y":500}],"durationMs":50}]}"""))
        }
        assertEquals("Single visibleSelfRects query per gesture", 1, backend.selfRectsCallCount.get())

        // Swipe whose endpoints are outside SIMP's window (200 -> 800) but crosses (500, 500) must be rejected.
        backend.selfRects = listOf(IntBox(500, 500, 505, 505))
        backend.selfRectsCallCount.set(0)
        assertThrowsMsg("SIMP") {
            engine.execute("ui.gesture", obj("""{"strokes":[{"points":[{"x":100,"y":100},{"x":200,"y":100}],"durationMs":50},{"points":[{"x":495,"y":505},{"x":505,"y":495}],"durationMs":200}]}"""))
        }
        assertEquals("Multi-stroke gesture must query visibleSelfRects exactly once", 1, backend.selfRectsCallCount.get())

        // Safe multi-stroke gesture away from thin SIMP rect still succeeds with 1 query.
        backend.selfRectsCallCount.set(0)
        val safe = engine.execute("ui.gesture", obj("""{"strokes":[{"points":[{"x":100,"y":100},{"x":200,"y":100}],"durationMs":100},{"points":[{"x":490,"y":500},{"x":500,"y":490}],"durationMs":100}]}"""))
        assertTrue(safe.get("dispatched").asBoolean)
        assertEquals(1, backend.selfRectsCallCount.get())
    }

    @Test fun revocationInvalidatesCacheImmediatelyButDefersRecycleUntilWorkerExits() {
        val target = FakeNode(className = "android.widget.Button", rawText = "CachedBtn", boundsInScreen = IntBox(0, 0, 200, 100), clickable = true)
        val root = FakeNode().apply { add(target) }
        val backend = FakeBackend(
            windowList = listOf(UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "Main", true, true, root)),
        )
        val engine = newEngine(backend)

        val found = engine.execute("ui.find", obj("""{"text":"CachedBtn"}"""))
        val snapId = found.get("snapshotId").asString
        assertTrue(engine.isCachedNodePresent(snapId, 1))
        assertEquals(0, target.recycledCount)

        val enteredWorker = CountDownLatch(1)
        val releaseWorker = CountDownLatch(1)
        val done = CountDownLatch(1)
        backend.gestureHandler = { _, _, _ ->
            enteredWorker.countDown()
            releaseWorker.await(2, TimeUnit.SECONDS)
            GestureOutcome.Completed
        }
        engine.executeAsync("ui.gesture", obj("""{"strokes":[{"points":[{"x":10,"y":10}],"durationMs":50}]}"""), object : CapabilityProvider.ResultCallback {
            override fun succeeded(result: JsonObject) { done.countDown() }
            override fun failed(error: String) { done.countDown() }
        })
        assertTrue(enteredWorker.await(1, TimeUnit.SECONDS))

        // Revoke while worker is mid-execution: cache lookup must fail immediately, recycle must wait.
        engine.grants(false)
        assertFalse("Snapshot lookup must fail immediately on revocation", engine.isCachedNodePresent(snapId, 1))
        assertEquals(0, engine.cachedSnapshotCount())
        assertEquals("Cached node must not be recycled on another thread while worker is active", 0, target.recycledCount)

        releaseWorker.countDown()
        assertTrue(done.await(2, TimeUnit.SECONDS))
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
        while (target.recycledCount == 0 && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        assertEquals("Deferred node recycle must run once worker exits", 1, target.recycledCount)
    }

    @Test fun packageFilterRespectsHigherZPermissionDialogOcclusion() {
        val targetRoot = FakeNode(packageName = "com.example.target", boundsInScreen = IntBox(0, 0, 1080, 1920))
        targetRoot.add(FakeNode(packageName = "com.example.target", className = "android.widget.Button", rawText = "TopTarget", boundsInScreen = IntBox(100, 50, 400, 150), clickable = true))
        targetRoot.add(FakeNode(packageName = "com.example.target", className = "android.widget.Button", rawText = "CoveredTarget", boundsInScreen = IntBox(200, 700, 800, 900), clickable = true))

        val permDialog = FakeNode(packageName = "com.android.permissioncontroller", boundsInScreen = IntBox(100, 600, 980, 1200))
        permDialog.add(FakeNode(packageName = "com.android.permissioncontroller", className = "android.widget.Button", rawText = "Allow", boundsInScreen = IntBox(300, 900, 700, 1050), clickable = true))

        val backend = FakeBackend(
            windowList = listOf(
                UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "Target", false, false, targetRoot),
                UiWindowRef(2, UiActions.WINDOW_TYPE_APPLICATION, IntBox(100, 600, 980, 1200), 2, "Permission", true, true, permDialog),
            ),
        )
        val engine = newEngine(backend)

        val filtered = engine.execute("ui.tree", obj("""{"format":"compact","packageName":"com.example.target"}""")).toString()
        assertTrue(filtered.contains("TopTarget"))
        assertFalse("Permission dialog must occlude covered filtered nodes", filtered.contains("CoveredTarget"))
        assertFalse(filtered.contains("Allow"))

        val withOccluded = engine.execute("ui.tree", obj("""{"format":"compact","packageName":"com.example.target","includeOccluded":true}""")).toString()
        assertTrue(withOccluded.contains("CoveredTarget"))
    }

    @Test fun focusedInputFastPathAndSingleScanScrollLoop() {
        val focusedEdit = FakeNode(className = "android.widget.EditText", editable = true, focused = true, visibleToUser = true, boundsInScreen = IntBox(0, 0, 500, 100))
        val list = FakeNode(className = "androidx.recyclerview.widget.RecyclerView", boundsInScreen = IntBox(0, 100, 1080, 1800), scrollable = true)
        val root = FakeNode().apply { add(list) }
        val backend = FakeBackend(
            windowList = listOf(UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "Main", true, true, root)),
            focusedNode = focusedEdit,
        )
        val engine = newEngine(backend)

        // Fast-path findFocus(FOCUS_INPUT) avoids walking windows().
        backend.windowsCallCount.set(0)
        val typed = engine.execute("ui.type", obj("""{"text":"fast"}"""))
        assertTrue(typed.get("updated").asBoolean)
        assertEquals("fast", focusedEdit.rawText)
        assertEquals(0, backend.windowsCallCount.get())

        // 2-step scroll with findTextContains performs 1 scan per step + 1 final check (3 total, not 5).
        backend.windowsCallCount.set(0)
        val scrolled = engine.execute("ui.scroll", obj("""{"direction":"down","findTextContains":"Missing","steps":2,"settleMs":100}"""))
        assertFalse(scrolled.get("found").asBoolean)
        assertEquals(2, scrolled.get("stepsPerformed").asInt)
        assertEquals("Expected single snapshot scan per scroll step plus final check", 3, backend.windowsCallCount.get())
    }

    @Test fun webViewFocusedInputBypassAndScrollContainerRefresh() {
        val webView = FakeNode(className = "android.webkit.WebView", boundsInScreen = IntBox(0, 100, 1080, 1200), visibleToUser = true)
        val wrapper = webView.add(FakeNode(className = "android.view.View", boundsInScreen = IntBox(20, 200, 900, 400), visibleToUser = false))
        val webInput = wrapper.add(
            FakeNode(
                className = "android.widget.EditText",
                boundsInScreen = IntBox(40, 220, 800, 320),
                visibleToUser = false,
                editable = true,
                focused = true,
            ),
        )
        val root = FakeNode(boundsInScreen = IntBox(0, 0, 1080, 1920)).apply { add(webView) }
        val backend = FakeBackend(
            windowList = listOf(UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "Browser", true, true, root)),
            focusedNode = webInput,
        )
        val engine = newEngine(backend)

        // (a) focusedInputNode() fast path accepts WebView child with visibleToUser == false and recycles walked ancestors.
        val fastRes = engine.execute("ui.type", obj("""{"text":"query"}"""))
        assertTrue(fastRes.get("updated").asBoolean)
        assertEquals("query", webInput.rawText)
        assertEquals("Walked wrapper ancestor must be recycled", 1, wrapper.recycledCount)
        assertEquals("Walked WebView ancestor must be recycled", 1, webView.recycledCount)

        // (b) Fallback window walk also accepts focused editable WebView child with visibleToUser == false.
        backend.focusedNode = null
        val fallbackRes = engine.execute("ui.type", obj("""{"text":"query2"}"""))
        assertTrue(fallbackRes.get("updated").asBoolean)
        assertEquals("query2", webInput.rawText)

        // Multi-step ui.scroll refreshes explicit container bounds on step > 0 before swipe fallback.
        var nodeRefreshed = 0
        val scrollNode = FakeNode(
            className = "android.view.View",
            boundsInScreen = IntBox(0, 200, 1080, 1000),
            scrollable = false,
            resourceId = "com.example.app:id/box",
        )
        val wrappingScroll = object : UiNodeRef by scrollNode {
            override fun refresh(): Boolean {
                nodeRefreshed++
                return true
            }
        }
        val scrollRoot = object : UiNodeRef by FakeNode(boundsInScreen = IntBox(0, 0, 1080, 1920)) {
            override val childCount = 1
            override fun getChild(index: Int): UiNodeRef? = if (index == 0) wrappingScroll else null
        }
        val scrollEngine = newEngine(
            FakeBackend(
                windowList = listOf(UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "Scroll", true, true, scrollRoot)),
            ),
        )
        val findRes = scrollEngine.execute("ui.find", obj("""{"resourceId":"box"}"""))
        val snapId = findRes.get("snapshotId").asString
        val beforeScroll = nodeRefreshed
        scrollEngine.execute("ui.scroll", obj("""{"direction":"down","snapshotId":"$snapId","nodeId":1,"steps":2,"settleMs":100}"""))
        // resolveCachedNode calls refresh() once, and step 1 calls refresh() again before tryScrollAction/boundsInScreen.
        assertEquals("Expected refresh on resolve plus step > 0", beforeScroll + 2, nodeRefreshed)

        // When targetNode.refresh() returns false on step > 0, scroll fails cleanly instead of using stale node.
        var failAfterFirst = 0
        val disappearingScroll = object : UiNodeRef by FakeNode(
            className = "android.view.View",
            boundsInScreen = IntBox(0, 200, 1080, 1000),
            scrollable = true,
            resourceId = "com.example.app:id/gone_box",
        ) {
            override fun refresh(): Boolean {
                failAfterFirst++
                return failAfterFirst <= 1 // resolveCachedNode passes; step 1 refresh fails.
            }
        }
        val goneRoot = object : UiNodeRef by FakeNode(boundsInScreen = IntBox(0, 0, 1080, 1920)) {
            override val childCount = 1
            override fun getChild(index: Int): UiNodeRef? = if (index == 0) disappearingScroll else null
        }
        val goneEngine = newEngine(
            FakeBackend(
                windowList = listOf(UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "Scroll", true, true, goneRoot)),
            ),
        )
        val goneSnap = goneEngine.execute("ui.find", obj("""{"resourceId":"gone_box"}""")).get("snapshotId").asString
        assertThrowsMsg("stale") {
            goneEngine.execute("ui.scroll", obj("""{"direction":"down","snapshotId":"$goneSnap","nodeId":1,"steps":2,"settleMs":100}"""))
        }
    }

    @Test fun waitGonePreservesSnapshotCacheAndRecyclesSpinnerNodes() {
        val actionBtnS1 = FakeNode(
            className = "android.widget.Button",
            rawText = "Submit",
            boundsInScreen = IntBox(0, 100, 300, 200),
            clickable = true,
        )
        val baseRootS1 = FakeNode(boundsInScreen = IntBox(0, 0, 1080, 1920)).apply { add(actionBtnS1) }
        val polledSpinners = ArrayList<FakeNode>()
        val finalButtons = ArrayList<FakeNode>()
        val baseBackend = FakeBackend(windowList = emptyList())
        val pollsBeforeGone = 10
        var polls = -1
        val liveBackend = object : UiBackend by baseBackend {
            override fun windows(): List<UiWindowRef> {
                if (polls < 0) {
                    polls = 0
                    return listOf(UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "Ready", true, true, baseRootS1))
                }
                polls++
                return if (polls <= pollsBeforeGone) {
                    val s = FakeNode(className = "android.widget.ProgressBar", rawText = "Loading", boundsInScreen = IntBox(0, 300, 200, 400))
                    polledSpinners.add(s)
                    val root = FakeNode(boundsInScreen = IntBox(0, 0, 1080, 1920)).apply { add(s) }
                    listOf(UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "Busy", true, true, root))
                } else {
                    val b = FakeNode(className = "android.widget.Button", rawText = "Submit", boundsInScreen = IntBox(0, 100, 300, 200), clickable = true)
                    finalButtons.add(b)
                    val root = FakeNode(boundsInScreen = IntBox(0, 0, 1080, 1920)).apply { add(b) }
                    listOf(UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "Ready", true, true, root))
                }
            }
        }
        val liveEngine = UiEngine(
            selfPackage = selfPkg,
            storage = FakeStorage(true),
            accessCheck = { true },
            alertSink = {},
            activeBackendProvider = { liveBackend },
            wallClockMs = { 1_700_000_000_000L },
            nanoClock = { System.nanoTime() },
            base64Encoder = { java.util.Base64.getEncoder().encodeToString(it) },
            executor = Executors.newSingleThreadExecutor(),
            apiLevelProvider = { 34 },
        )
        liveEngine.onServiceConnected(liveBackend)
        liveEngine.grants(true)

        // Capture S1 before the spinner appears and verify ui.wait { state: "gone" } across 10 ticks preserves it.
        val savedS1 = liveEngine.execute("ui.tree", obj("""{"format":"compact"}""")).get("snapshotId").asString
        assertEquals(1, liveEngine.cachedSnapshotCount())
        val waited = liveEngine.execute("ui.wait", obj("""{"state":"gone","text":"Loading","timeoutMs":5000,"pollIntervalMs":100}"""))
        assertTrue(waited.get("satisfied").asBoolean)
        assertEquals(pollsBeforeGone + 1, polls)
        assertEquals(pollsBeforeGone, polledSpinners.size)
        assertTrue("Every scanned spinner node must be recycled immediately", polledSpinners.all { it.recycledCount == 1 })
        assertTrue("Final poll's non-retained nodes must be recycled", finalButtons.all { it.recycledCount == 1 })
        assertEquals("S1 must remain intact in SnapshotCache", 1, liveEngine.cachedSnapshotCount())
        assertEquals("Saved S1 actionBtn must not have been evicted/recycled", 0, actionBtnS1.recycledCount)
        assertTrue(liveEngine.isCachedNodePresent(savedS1, 1))
        val tapRes = liveEngine.execute("ui.tap", obj("""{"snapshotId":"$savedS1","nodeId":1}"""))
        assertEquals("action_click", tapRes.get("method").asString)
        assertTrue(actionBtnS1.actions.any { it.first == UiActions.ACTION_CLICK })
    }

    @Test fun globalWakeAndServiceStealthLifecycleWorkWhileUnboundAndFailClosedWithoutConsent() {
        val interactive = AtomicBoolean(true)
        val privReady = AtomicBoolean(false)
        val wssGranted = AtomicBoolean(false)
        val accessGranted = AtomicBoolean(true)
        val wakeInvocations = AtomicInteger(0)
        val alerts = ArrayList<Boolean>()

        val btn = FakeNode(
            className = "android.widget.Button",
            rawText = "Pay",
            boundsInScreen = IntBox(100, 200, 500, 320),
            clickable = true,
        )
        val root = FakeNode(boundsInScreen = IntBox(0, 0, 1080, 1920)).apply { add(btn) }
        val backend = FakeBackend(
            windowList = listOf(UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "Bank", true, true, root)),
        )
        val storage = FakeStorage(true)

        lateinit var engine: UiEngine
        engine = UiEngine(
            selfPackage = selfPkg,
            storage = storage,
            accessCheck = { accessGranted.get() },
            alertSink = { alerts.add(it) },
            activeBackendProvider = { if (accessGranted.get()) backend else null },
            wallClockMs = { 1_700_000_000_000L },
            nanoClock = { System.nanoTime() },
            base64Encoder = { java.util.Base64.getEncoder().encodeToString(it) },
            executor = Executors.newSingleThreadExecutor(),
            apiLevelProvider = { 34 },
            isDisplayInteractive = { interactive.get() },
            privilegedReadyCheck = { privReady.get() },
            writeSecureSettingsCheck = { wssGranted.get() },
            privilegedWakeScreen = {
                if (!privReady.get()) throw IllegalStateException("Privileged broker is not connected")
                wakeInvocations.incrementAndGet()
                interactive.set(true)
                true
            },
            serviceToggleController = { enabled ->
                if (!wssGranted.get() && !privReady.get()) {
                    throw IllegalStateException("Requires WRITE_SECURE_SETTINGS or an active privileged broker")
                }
                accessGranted.set(enabled)
                if (enabled) {
                    backend.connected = true
                    engine.onServiceConnected(backend)
                } else {
                    backend.connected = false
                    engine.onServiceDisconnected(backend)
                }
                true
            },
        )
        engine.onServiceConnected(backend)
        engine.grants(true)

        // health.ui reflects privilegedReady and writeSecureSettings
        assertFalse(engine.health().get("privilegedReady").asBoolean)
        assertFalse(engine.health().get("writeSecureSettings").asBoolean)

        // ui.service fails closed without WRITE_SECURE_SETTINGS or privilegedReady
        assertThrowsMsg("WRITE_SECURE_SETTINGS") {
            engine.execute("ui.service", obj("""{"enabled":false}"""))
        }

        wssGranted.set(true)
        assertTrue(engine.health().get("writeSecureSettings").asBoolean)

        // Populate snapshot cache, then toggle SimpAccessibilityService OFF (stealth mode)
        val snapBefore = engine.execute("ui.find", obj("""{"text":"Pay"}""")).get("snapshotId").asString
        assertTrue(engine.isCachedNodePresent(snapBefore, 1))

        val offRes = engine.execute("ui.service", obj("""{"enabled":false}"""))
        assertFalse(offRes.get("enabled").asBoolean)
        assertFalse(offRes.get("serviceConnected").asBoolean)
        assertFalse("Stealth mode must invalidate cached snapshot node refs", engine.isCachedNodePresent(snapBefore, 1))
        assertEquals("access_denied", engine.health().get("status").asString)
        assertFalse("Stealth mode must not fire missing-accessibility setup alert", alerts.lastOrNull() == true)

        // While SimpAccessibilityService is unbound:
        // 1. Hierarchy commands fail cleanly
        assertThrowsMsg("Accessibility access") {
            engine.execute("ui.tree", obj("{}"))
        }

        // 2. ui.global { action: "wake" } succeeds immediately if display is already interactive (even without broker)
        val alreadyAwake = engine.execute("ui.global", obj("""{"action":"wake"}"""))
        assertTrue(alreadyAwake.get("performed").asBoolean)
        assertEquals("wake", alreadyAwake.get("action").asString)
        assertTrue(alreadyAwake.get("awake").asBoolean)
        assertEquals(0, wakeInvocations.get())

        // 3. When display is asleep and broker is unavailable, wake fails cleanly
        interactive.set(false)
        assertThrowsMsg("Privileged broker") {
            engine.execute("ui.global", obj("""{"action":"wake"}"""))
        }

        // 4. When display is asleep and broker is connected, wake turns screen on even while AccessibilityService is unbound
        privReady.set(true)
        assertTrue(engine.health().get("privilegedReady").asBoolean)
        val wokeUp = engine.execute("ui.global", obj("""{"action":"wake"}"""))
        assertTrue(wokeUp.get("awake").asBoolean)
        assertEquals(1, wakeInvocations.get())

        // 5. Consent & grant gates fail closed even when privilegedReady & writeSecureSettings are true!
        engine.setEnabled(false)
        assertThrowsMsg("Enable UI automation locally") {
            engine.execute("ui.service", obj("""{"enabled":true}"""))
        }
        assertThrowsMsg("Enable UI automation locally") {
            engine.execute("ui.global", obj("""{"action":"wake"}"""))
        }
        engine.setEnabled(true)

        engine.grants(false)
        assertThrowsMsg("grant ui") {
            engine.execute("ui.service", obj("""{"enabled":true}"""))
        }
        engine.grants(true)

        // 6. ui.service { enabled: true } recovers from unbound state via executeAsync, restoring ui.tree!
        val latch = CountDownLatch(1)
        val asyncRes = AtomicReference<JsonObject?>(null)
        val asyncErr = AtomicReference<String?>(null)
        engine.executeAsync("ui.service", obj("""{"enabled":true}"""), object : CapabilityProvider.ResultCallback {
            override fun succeeded(result: JsonObject) {
                asyncRes.set(result)
                latch.countDown()
            }
            override fun failed(error: String) {
                asyncErr.set(error)
                latch.countDown()
            }
        })
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertNull(asyncErr.get())
        assertTrue(asyncRes.get()!!.get("enabled").asBoolean)
        assertTrue(asyncRes.get()!!.get("serviceConnected").asBoolean)
        assertEquals("ready", engine.health().get("status").asString)

        val recoveredFind = engine.execute("ui.find", obj("""{"text":"Pay"}"""))
        assertEquals(1, recoveredFind.get("count").asInt)
    }

    @Test fun runServicePreservesStealthStateAndSnapshotCacheWhenToggleFails() {
        val accessGranted = AtomicBoolean(true)
        val toggleOutcome = AtomicReference<Result<Boolean>>(Result.success(false))

        val btn = FakeNode(
            className = "android.widget.Button",
            rawText = "KeepCached",
            boundsInScreen = IntBox(100, 200, 500, 320),
            clickable = true,
        )
        val root = FakeNode(boundsInScreen = IntBox(0, 0, 1080, 1920)).apply { add(btn) }
        val backend = FakeBackend(
            windowList = listOf(UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "App", true, true, root)),
        )

        lateinit var engine: UiEngine
        engine = UiEngine(
            selfPackage = selfPkg,
            storage = FakeStorage(true),
            accessCheck = { accessGranted.get() },
            alertSink = {},
            activeBackendProvider = { if (accessGranted.get()) backend else null },
            wallClockMs = { 1_700_000_000_000L },
            nanoClock = { System.nanoTime() },
            base64Encoder = { java.util.Base64.getEncoder().encodeToString(it) },
            executor = Executors.newSingleThreadExecutor(),
            apiLevelProvider = { 34 },
            privilegedReadyCheck = { true },
            writeSecureSettingsCheck = { true },
            serviceToggleController = { enabled ->
                val res = toggleOutcome.get().getOrThrow()
                if (res) {
                    accessGranted.set(enabled)
                    if (enabled) {
                        backend.connected = true
                        engine.onServiceConnected(backend)
                    } else {
                        backend.connected = false
                        engine.onServiceDisconnected(backend)
                    }
                }
                res
            },
        )
        engine.onServiceConnected(backend)
        engine.grants(true)

        val snapId = engine.execute("ui.find", obj("""{"text":"KeepCached"}""")).get("snapshotId").asString
        assertTrue(engine.isCachedNodePresent(snapId, 1))
        assertFalse(engine.isStealthDisabledForTest())

        // 1. serviceToggleController(false) returning false must NOT set stealthDisabled or detach cached nodes.
        toggleOutcome.set(Result.success(false))
        assertThrowsMsg("Failed to disable") {
            engine.execute("ui.service", obj("""{"enabled":false}"""))
        }
        assertFalse("stealthDisabled must stay false when toggle returns false", engine.isStealthDisabledForTest())
        assertTrue("SnapshotCache must remain intact when toggle returns false", engine.isCachedNodePresent(snapId, 1))
        assertEquals(0, btn.recycledCount)

        // 2. serviceToggleController(false) throwing must ALSO preserve stealthDisabled == false and SnapshotCache.
        toggleOutcome.set(Result.failure(IllegalStateException("Broker RPC failed")))
        assertThrowsMsg("Broker RPC failed") {
            engine.execute("ui.service", obj("""{"enabled":false}"""))
        }
        assertFalse("stealthDisabled must stay false when toggle throws", engine.isStealthDisabledForTest())
        assertTrue("SnapshotCache must remain intact when toggle throws", engine.isCachedNodePresent(snapId, 1))
        assertEquals(0, btn.recycledCount)

        // Cached node is still usable after failed disable attempts.
        val tapRes = engine.execute("ui.tap", obj("""{"snapshotId":"$snapId","nodeId":1}"""))
        assertEquals("action_click", tapRes.get("method").asString)

        // 3. When serviceToggleController(false) succeeds, stealthDisabled becomes true and cache is detached/recycled.
        toggleOutcome.set(Result.success(true))
        val disabled = engine.execute("ui.service", obj("""{"enabled":false}"""))
        assertFalse(disabled.get("enabled").asBoolean)
        assertTrue(engine.isStealthDisabledForTest())
        assertFalse(engine.isCachedNodePresent(snapId, 1))
        assertEquals(0, engine.cachedSnapshotCount())

        // 4. While in stealth mode, if serviceToggleController(true) fails, stealthDisabled stays true.
        toggleOutcome.set(Result.success(false))
        assertThrowsMsg("Failed to enable") {
            engine.execute("ui.service", obj("""{"enabled":true}"""))
        }
        assertTrue("stealthDisabled must stay true if re-enabling fails", engine.isStealthDisabledForTest())
    }

    @Test fun stealthDisabledPersistsAcrossProcessRestartAndClearsOnEnableServiceBindOrUserDisable() {
        val prefs = InMemorySharedPreferences()
        UiSetup.setUserEnabled(prefs, true)
        assertFalse(UiSetup.isStealthDisabled(prefs))

        val accessGranted = AtomicBoolean(true)
        val backend = FakeBackend(connected = true)
        val callbackWrites = ArrayList<Boolean>()

        fun buildEngine(alertsOut: MutableList<Boolean>): UiEngine {
            lateinit var eng: UiEngine
            val storage = UiEngine.PrefsStorage(prefs)
            eng = UiEngine(
                selfPackage = selfPkg,
                storage = storage,
                accessCheck = { accessGranted.get() },
                alertSink = { alertsOut.add(it) },
                activeBackendProvider = { if (accessGranted.get() && backend.connected) backend else null },
                wallClockMs = { 1_700_000_000_000L },
                nanoClock = { System.nanoTime() },
                base64Encoder = { java.util.Base64.getEncoder().encodeToString(it) },
                executor = Executors.newSingleThreadExecutor(),
                apiLevelProvider = { 34 },
                privilegedReadyCheck = { true },
                writeSecureSettingsCheck = { true },
                serviceToggleController = { enabled ->
                    accessGranted.set(enabled)
                    backend.connected = enabled
                    if (enabled) {
                        eng.onServiceConnected(backend)
                    } else {
                        eng.onServiceDisconnected(backend)
                    }
                    true
                },
                stealthDisabledProvider = { storage.isStealthDisabled() },
                stealthDisabledConsumer = { value ->
                    callbackWrites.add(value)
                    storage.setStealthDisabled(value)
                },
            )
            return eng
        }

        // 1. Entering stealth mode persists stealth_disabled = true in UiSetup SharedPreferences.
        val alerts1 = ArrayList<Boolean>()
        val engine1 = buildEngine(alerts1)
        engine1.onStarted()
        engine1.onServiceConnected(backend)
        engine1.grants(true)

        engine1.execute("ui.service", obj("""{"enabled":false}"""))
        assertTrue(engine1.isStealthDisabledForTest())
        assertTrue("stealthDisabled must be persisted in UiSetup prefs", UiSetup.isStealthDisabled(prefs))
        assertEquals(true, callbackWrites.last())
        assertFalse("Stealth disable must not show missing-accessibility alert", alerts1.any { it })

        // 2. Simulate app process restart while stealth-disabled (enabled=true, accessGranted=false):
        //    new UiEngine loads persisted stealthDisabled=true and suppresses missing-accessibility alert!
        val alertsRestart1 = ArrayList<Boolean>()
        val restarted1 = buildEngine(alertsRestart1)
        assertTrue("Restarted engine must load persisted stealthDisabled=true", restarted1.isStealthDisabledForTest())
        restarted1.onStarted()
        restarted1.grants(true)
        restarted1.refreshAlert()
        assertFalse(
            "App process restart while stealth-disabled must NOT show missing-accessibility setup alert",
            alertsRestart1.any { it },
        )

        // 3. Clearing path A: runService(enabled = true) succeeds -> clears persisted stealthDisabled.
        restarted1.execute("ui.service", obj("""{"enabled":true}"""))
        assertFalse(restarted1.isStealthDisabledForTest())
        assertFalse("runService(enabled=true) must clear persisted stealthDisabled", UiSetup.isStealthDisabled(prefs))
        assertEquals(false, callbackWrites.last())

        // 4. Clearing path B: SimpAccessibilityService.onServiceConnected binds after restart -> clears persisted flag.
        restarted1.execute("ui.service", obj("""{"enabled":false}"""))
        assertTrue(UiSetup.isStealthDisabled(prefs))
        val alertsRestart2 = ArrayList<Boolean>()
        val restarted2 = buildEngine(alertsRestart2)
        restarted2.onStarted()
        assertTrue(restarted2.isStealthDisabledForTest())
        assertFalse(alertsRestart2.any { it })

        // Simulate user/system binding SimpAccessibilityService directly:
        accessGranted.set(true)
        backend.connected = true
        UiSetup.setStealthDisabled(prefs, false)
        restarted2.onServiceConnected(backend)
        assertFalse(restarted2.isStealthDisabledForTest())
        assertFalse("onServiceConnected must clear persisted stealthDisabled", UiSetup.isStealthDisabled(prefs))

        // Now an unprompted system revocation (not stealth) MUST show the setup alert!
        accessGranted.set(false)
        backend.connected = false
        restarted2.onServiceDisconnected(backend)
        assertEquals(true, alertsRestart2.last())

        // 5. Clearing path C: turning "Allow UI automation" off (UiSetup.setUserEnabled(..., false) / setEnabled(false))
        //    while stealth-disabled clears persisted stealthDisabled so turning it back on alerts when access is missing.
        accessGranted.set(true)
        backend.connected = true
        restarted2.onServiceConnected(backend)
        restarted2.grants(true)
        restarted2.execute("ui.service", obj("""{"enabled":false}"""))
        assertTrue(UiSetup.isStealthDisabled(prefs))

        val alertsRestart3 = ArrayList<Boolean>()
        val restarted3 = buildEngine(alertsRestart3)
        restarted3.onStarted()
        assertTrue(restarted3.isStealthDisabledForTest())
        assertFalse(alertsRestart3.any { it })

        UiSetup.setUserEnabled(prefs, false)
        restarted3.setEnabled(false)
        assertFalse("Disabling UI automation must clear stealthDisabled in memory", restarted3.isStealthDisabledForTest())
        assertFalse("Disabling UI automation must clear stealthDisabled in prefs", UiSetup.isStealthDisabled(prefs))

        // Re-enabling UI automation while accessibility is still off now properly shows the setup alert.
        restarted3.setEnabled(true)
        assertEquals(true, alertsRestart3.last())
    }

    @Test fun cachedNodeIdentityRejectsInPlaceMutatedRowAndAllowsSequentialTypeOnSameField() {
        val row = FakeNode(
            packageName = "com.app",
            className = "android.widget.TextView",
            rawText = "Alice",
            resourceId = "com.app:id/row_title",
            boundsInScreen = IntBox(0, 100, 1000, 220),
            clickable = true,
        )
        val input = FakeNode(
            packageName = "com.app",
            className = "android.widget.EditText",
            rawText = "Message",
            rawHintText = "Message",
            showingHintText = true,
            resourceId = "com.app:id/composer",
            boundsInScreen = IntBox(0, 300, 1000, 420),
            editable = true,
        )
        val root = FakeNode(packageName = "com.app", boundsInScreen = IntBox(0, 0, 1080, 1920)).apply {
            add(row)
            add(input)
        }
        val backend = FakeBackend(
            api = 34,
            foregroundPkg = "com.app",
            windowList = listOf(UiWindowRef(1, UiActions.WINDOW_TYPE_APPLICATION, IntBox(0, 0, 1080, 1920), 1, "Chat", true, true, root)),
        )
        val engine = newEngine(backend)

        // 1. Capture list row "Alice" via ui.find, then mutate it in place to "Bob" (refreshResult = true,
        //    same className and resourceId): ui.tap MUST throw "stale" and MUST NOT click "Bob"!
        val foundRow = engine.execute("ui.find", obj("""{"resourceId":"com.app:id/row_title"}"""))
        val rowSnapId = foundRow.get("snapshotId").asString
        val rowNodeId = foundRow.getAsJsonArray("matches").get(0).asJsonObject.get("id").asInt

        row.rawText = "Bob"
        row.refreshResult = true
        assertThrowsMsg("stale") {
            engine.execute("ui.tap", obj("""{"snapshotId":"$rowSnapId","nodeId":$rowNodeId}"""))
        }
        assertTrue("Mutated row 'Bob' must NEVER receive click actions", row.actions.isEmpty())
        assertTrue("Mutated row 'Bob' must NEVER receive fallback tap gestures", backend.gestures.isEmpty())

        // Structural visibility loss on a previously-visible node also fails as stale without clicking.
        row.rawText = "Alice"
        row.visibleToUser = false
        assertThrowsMsg("stale") {
            engine.execute("ui.tap", obj("""{"snapshotId":"$rowSnapId","nodeId":$rowNodeId}"""))
        }
        assertTrue(row.actions.isEmpty())
        row.visibleToUser = true

        // 2. Sequential ui.type calls (replace "hello" -> append " world" -> clear) on the SAME cached
        //    (snapshotId, nodeId) EditText succeed seamlessly, while unexpected external mutation fails stale.
        val foundInput = engine.execute("ui.find", obj("""{"resourceId":"com.app:id/composer"}"""))
        val inputSnapId = foundInput.get("snapshotId").asString
        val inputNodeId = foundInput.getAsJsonArray("matches").get(0).asJsonObject.get("id").asInt

        val rep = engine.execute("ui.type", obj("""{"snapshotId":"$inputSnapId","nodeId":$inputNodeId,"mode":"replace","text":"hello"}"""))
        assertTrue(rep.get("updated").asBoolean)
        assertEquals("hello", input.rawText)

        val app = engine.execute("ui.type", obj("""{"snapshotId":"$inputSnapId","nodeId":$inputNodeId,"mode":"append","text":" world"}"""))
        assertTrue(app.get("updated").asBoolean)
        assertEquals("hello world", input.rawText)

        val clr = engine.execute("ui.type", obj("""{"snapshotId":"$inputSnapId","nodeId":$inputNodeId,"mode":"clear"}"""))
        assertTrue(clr.get("updated").asBoolean)
        assertEquals("", input.rawText)

        // Unexpected external text mutation on the cached EditText must be rejected as stale.
        input.rawText = "unexpected-external-text"
        input.showingHintText = false
        assertThrowsMsg("stale") {
            engine.execute("ui.type", obj("""{"snapshotId":"$inputSnapId","nodeId":$inputNodeId,"mode":"append","text":"!"}"""))
        }
        assertEquals("unexpected-external-text", input.rawText)
    }

    private fun assertThrowsMsg(substring: String, block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected exception containing '$substring'")
        } catch (e: Exception) {
            assertTrue("Expected message containing '$substring', got '${e.message}'", (e.message ?: "").contains(substring, ignoreCase = true))
        }
    }
}
