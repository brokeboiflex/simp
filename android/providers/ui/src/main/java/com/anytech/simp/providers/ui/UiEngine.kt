package com.anytech.simp.providers.ui

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.PowerManager
import android.util.Base64
import com.anytech.simp.core.CapabilityProvider
import com.anytech.simp.core.GatewayRuntime
import com.anytech.simp.core.SetupAlerts
import com.anytech.simp.privileged.PrivilegedRuntime
import com.anytech.simp.providers.ui.vendor.IntBox
import com.anytech.simp.providers.ui.vendor.OcclusionCalculator
import com.google.gson.JsonObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal interface UiStorage {
    fun isEnabled(): Boolean
    fun setEnabled(value: Boolean)
    fun isStealthDisabled(): Boolean = false
    fun setStealthDisabled(value: Boolean) {}
}

/**
 * Owns local UI automation consent, AccessibilityService connection state, bounded snapshot
 * cache, cooperative abort signaling, and serial FIFO command execution off GatewayRuntime's
 * heartbeat thread.
 */
class UiEngine internal constructor(
    private val selfPackage: String,
    private val storage: UiStorage,
    private val accessCheck: () -> Boolean,
    private val alertSink: (Boolean) -> Unit,
    private val activeBackendProvider: () -> UiBackend? = { null },
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    private val nanoClock: () -> Long = { System.nanoTime() },
    private val base64Encoder: (ByteArray) -> String = { bytes -> Base64.encodeToString(bytes, Base64.NO_WRAP) },
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "simp-ui-exec").apply { isDaemon = true }
    },
    private val apiLevelProvider: () -> Int = { Build.VERSION.SDK_INT },
    private val isDisplayInteractive: () -> Boolean = { false },
    private val privilegedReadyCheck: () -> Boolean = { false },
    private val writeSecureSettingsCheck: () -> Boolean = { false },
    private val privilegedWakeScreen: () -> Boolean = {
        throw IllegalStateException("Privileged broker is not connected")
    },
    private val serviceToggleController: (Boolean) -> Boolean = {
        throw IllegalStateException("Requires WRITE_SECURE_SETTINGS or an active privileged broker")
    },
    private val onStartHook: () -> Unit = {},
    private val stealthDisabledProvider: () -> Boolean = { storage.isStealthDisabled() },
    private val stealthDisabledConsumer: (Boolean) -> Unit = { storage.setStealthDisabled(it) },
) {
    companion object {
        private const val ALERT_KEY = "ui.access"
        private const val DOUBLE_TAP_GAP_MS = 120L
        private const val WAKE_POLL_TIMEOUT_MS = 1_500L
        private const val SERVICE_TOGGLE_TIMEOUT_MS = 5_000L
        private const val SCAN_MAX_DEPTH = 40
        private const val SCAN_MAX_NODES = 2_000
        private const val MAX_ANCESTOR_WALK = 5
        private const val EDGE_INSET_MAX_PX = 48

        @Volatile
        private var singleton: UiEngine? = null

        @JvmStatic
        fun get(context: Context): UiEngine = singleton ?: synchronized(this) {
            singleton ?: UiEngine(context.applicationContext).also { singleton = it }
        }
    }

    internal class PrefsStorage(private val prefs: SharedPreferences) : UiStorage {
        override fun isEnabled(): Boolean = UiSetup.isUserEnabled(prefs)
        override fun setEnabled(value: Boolean) {
            UiSetup.setUserEnabled(prefs, value)
        }
        override fun isStealthDisabled(): Boolean = UiSetup.isStealthDisabled(prefs)
        override fun setStealthDisabled(value: Boolean) {
            UiSetup.setStealthDisabled(prefs, value)
        }
    }

    private class ContextSetupStorage(private val context: Context) : UiStorage {
        override fun isEnabled(): Boolean =
            UiSetup.prefsOrNull(context)?.let { UiSetup.isUserEnabled(it) } ?: false

        override fun setEnabled(value: Boolean) {
            UiSetup.prefsOrNull(context)?.let { UiSetup.setUserEnabled(it, value) }
        }

        override fun isStealthDisabled(): Boolean = UiSetup.isStealthDisabled(context)

        override fun setStealthDisabled(value: Boolean) {
            UiSetup.setStealthDisabled(context, value)
        }
    }

    private constructor(context: Context) : this(
        selfPackage = context.packageName,
        storage = ContextSetupStorage(context),
        accessCheck = { UiSetup.hasAccessibilityAccess(context) },
        alertSink = { show ->
            if (show) {
                val text = if (Build.VERSION.SDK_INT >= 33) {
                    "Turn on SIMP UI automation in Accessibility settings. On sideloaded APKs, allow restricted settings from App info first."
                } else {
                    "Turn on SIMP UI automation in Accessibility settings."
                }
                SetupAlerts.show(
                    context,
                    SetupAlerts.Alert(
                        ALERT_KEY,
                        "Allow accessibility access",
                        text,
                        "Open settings",
                        UiSetup.openAccessibilitySettingsIntent(),
                    ),
                )
            } else {
                SetupAlerts.clear(context, ALERT_KEY)
            }
        },
        activeBackendProvider = { SimpAccessibilityService.activeService.get()?.backend },
        isDisplayInteractive = {
            (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive == true
        },
        privilegedReadyCheck = { PrivilegedRuntime.get(context).isReady() },
        writeSecureSettingsCheck = { PrivilegedRuntime.get(context).hasWriteSecureSettings() },
        privilegedWakeScreen = { PrivilegedRuntime.get(context).wakeScreen() },
        serviceToggleController = { en ->
            PrivilegedRuntime.get(context).setOwnAccessibilityServiceEnabled(
                SimpAccessibilityService::class.java,
                en,
            )
        },
        onStartHook = { PrivilegedRuntime.get(context).ensureStartedAsync() },
    )

    private val lock = Any()
    private val cache = SnapshotCache()
    private var running = false
    private var granted = false
    private var backendRef: UiBackend? = activeBackendProvider()
    private var serviceConnected = backendRef != null
    private var stealthDisabled = if (serviceConnected) {
        false
    } else {
        try {
            stealthDisabledProvider()
        } catch (_: Throwable) {
            false
        }
    }
    private var stealthToggleInProgress = false
    private var epoch = 0L
    private var activeAbortFlag: AtomicBoolean? = null
    private var activeRequiresService = true
    private var activeAbortReason: String = "UI command aborted"
    private var workerActiveCount = 0

    private fun setStealthDisabledLocked(value: Boolean, forcePersist: Boolean = false) {
        val changed = stealthDisabled != value
        stealthDisabled = value
        if (changed || forcePersist) {
            try {
                stealthDisabledConsumer(value)
            } catch (_: Throwable) {
            }
        }
    }

    fun start(@Suppress("UNUSED_PARAMETER") host: GatewayRuntime) {
        onStarted()
    }

    internal fun onStarted() {
        synchronized(lock) {
            running = true
            if (backendRef == null) {
                activeBackendProvider()?.let {
                    backendRef = it
                    serviceConnected = it.isConnected()
                }
            }
            if (serviceConnected) {
                setStealthDisabledLocked(false)
            } else {
                stealthDisabled = try {
                    stealthDisabledProvider()
                } catch (_: Throwable) {
                    stealthDisabled
                }
            }
        }
        try {
            onStartHook()
        } catch (_: Throwable) {
        }
        refreshAlert()
    }

    fun enabled(): Boolean = storage.isEnabled()

    fun setEnabled(value: Boolean) {
        storage.setEnabled(value)
        synchronized(lock) {
            setStealthDisabledLocked(false, forcePersist = !value)
        }
        if (!value) {
            abortInFlightAndClear("UI automation disabled locally")
        }
        updateAlert(forceCheck = value)
    }

    fun grants(granted: Boolean) {
        val revoked: Boolean
        synchronized(lock) {
            revoked = !granted
            this.granted = granted
        }
        if (revoked) {
            abortInFlightAndClear("ui scope revoked")
        }
        refreshAlert()
    }

    internal fun onServiceConnected(backend: UiBackend) {
        synchronized(lock) {
            backendRef = backend
            serviceConnected = true
            setStealthDisabledLocked(false, forcePersist = true)
            notifyLock()
        }
        refreshAlert()
    }

    internal fun onServiceDisconnected(backend: UiBackend) {
        var immediateRecycle: List<SnapshotRecord> = emptyList()
        synchronized(lock) {
            if (backendRef === backend) {
                backendRef = null
                serviceConnected = false
                if (activeRequiresService) {
                    epoch++
                    activeAbortReason = "Accessibility service disconnected"
                    activeAbortFlag?.set(true)
                }
                immediateRecycle = cache.detachAll(deferRecycle = workerActiveCount > 0)
                notifyLock()
            }
        }
        for (record in immediateRecycle) record.recycleAll()
        refreshAlert()
    }

    private fun isServiceIndependentCommand(type: String, params: JsonObject): Boolean {
        if (type == "ui.service") return true
        if (type == "ui.global") {
            val actionEl = params.get("action")
            if (actionEl != null && actionEl.isJsonPrimitive && actionEl.asJsonPrimitive.isString &&
                actionEl.asString == "wake"
            ) {
                return true
            }
        }
        return false
    }

    internal fun executeAsync(type: String, params: JsonObject, callback: CapabilityProvider.ResultCallback) {
        val submittedEpoch = synchronized(lock) { epoch }
        val paramsCopy = params.deepCopy()
        val requiresService = !isServiceIndependentCommand(type, paramsCopy)
        try {
            executor.execute {
                val cmdAbort = AtomicBoolean(false)
                val preError = synchronized(lock) {
                    when {
                        epoch != submittedEpoch -> activeAbortReason
                        !granted || !enabled() -> "Enable UI automation locally and grant ui on the server"
                        requiresService && !accessCheck() -> "Accessibility access is not granted in system settings"
                        requiresService && (!serviceConnected || backendRef == null) -> "Accessibility service is not connected"
                        else -> {
                            activeAbortFlag = cmdAbort
                            activeRequiresService = requiresService
                            workerActiveCount++
                            null
                        }
                    }
                }
                if (preError != null) {
                    callback.failed(preError)
                    return@execute
                }
                try {
                    val output = executeOnWorker(type, paramsCopy, cmdAbort)
                    if (cmdAbort.get()) {
                        callback.failed(synchronized(lock) { activeAbortReason })
                    } else {
                        callback.succeeded(output)
                    }
                } catch (e: AbortedCommandException) {
                    callback.failed(e.message ?: "UI command aborted")
                } catch (e: Exception) {
                    callback.failed(e.message ?: e.javaClass.simpleName)
                } finally {
                    val toRecycle: List<SnapshotRecord>
                    synchronized(lock) {
                        if (activeAbortFlag === cmdAbort) {
                            activeAbortFlag = null
                            activeRequiresService = true
                        }
                        workerActiveCount--
                        toRecycle = if (workerActiveCount == 0) cache.drainPending() else emptyList()
                    }
                    for (record in toRecycle) record.recycleAll()
                }
            }
        } catch (e: Exception) {
            callback.failed("UI executor unavailable: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun execute(type: String, params: JsonObject): JsonObject {
        val cmdAbort = AtomicBoolean(false)
        val requiresService = !isServiceIndependentCommand(type, params)
        val preError = synchronized(lock) {
            when {
                !granted || !enabled() -> "Enable UI automation locally and grant ui on the server"
                requiresService && !accessCheck() -> "Accessibility access is not granted in system settings"
                requiresService && (!serviceConnected || backendRef == null) -> "Accessibility service is not connected"
                else -> {
                    activeAbortFlag = cmdAbort
                    activeRequiresService = requiresService
                    workerActiveCount++
                    null
                }
            }
        }
        check(preError == null) { preError!! }
        return try {
            executeOnWorker(type, params, cmdAbort)
        } finally {
            val toRecycle: List<SnapshotRecord>
            synchronized(lock) {
                if (activeAbortFlag === cmdAbort) {
                    activeAbortFlag = null
                    activeRequiresService = true
                }
                workerActiveCount--
                toRecycle = if (workerActiveCount == 0) cache.drainPending() else emptyList()
            }
            for (record in toRecycle) record.recycleAll()
        }
    }

    fun health(): JsonObject {
        val isEnabled = enabled()
        val accessGranted = accessCheck()
        val (connected, backend) = synchronized(lock) {
            (serviceConnected && backendRef != null) to backendRef
        }
        val activeConnected = accessGranted && connected && backend != null && backend.isConnected()
        val apiLevel = backend?.apiLevel() ?: apiLevelProvider()
        val privReady = try {
            privilegedReadyCheck()
        } catch (_: Throwable) {
            false
        }
        val wssGranted = try {
            writeSecureSettingsCheck()
        } catch (_: Throwable) {
            false
        }
        val status = when {
            !isEnabled -> "disabled"
            !accessGranted -> "access_denied"
            !activeConnected -> "disconnected"
            else -> "ready"
        }
        val activePkg = if (isEnabled && activeConnected && backend != null) {
            try {
                backend.activeForegroundPackage()?.takeIf { it.isNotEmpty() }?.take(256)
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
        return JsonObject().apply {
            addProperty("enabled", isEnabled)
            addProperty("accessibilityGranted", accessGranted)
            addProperty("serviceConnected", activeConnected)
            addProperty("screenshotSupported", apiLevel >= 30)
            addProperty("privilegedReady", privReady)
            addProperty("writeSecureSettings", wssGranted)
            addProperty("apiLevel", apiLevel)
            addProperty("status", status)
            if (activePkg != null) addProperty("activePackage", activePkg)
            else add("activePackage", com.google.gson.JsonNull.INSTANCE)
        }
    }

    fun refreshAlert() {
        updateAlert(forceCheck = false)
    }

    fun stop() {
        synchronized(lock) {
            running = false
            granted = false
        }
        abortInFlightAndClear("Gateway stopped")
        alertSink(false)
    }

    internal fun cachedSnapshotCount(): Int = cache.size()

    internal fun isCachedNodePresent(snapshotId: String, nodeId: Int): Boolean =
        cache.getNode(snapshotId, nodeId) != null

    private class AbortedCommandException(message: String) : RuntimeException(message)

    private fun abortInFlightAndClear(reason: String) {
        val immediateRecycle: List<SnapshotRecord>
        synchronized(lock) {
            epoch++
            activeAbortReason = reason
            activeAbortFlag?.set(true)
            // Detach immediately so lookups fail right away, while deferring AccessibilityNodeInfo
            // recycling until any in-flight worker exits (preventing cross-thread API 24-32 recycle races).
            immediateRecycle = cache.detachAll(deferRecycle = workerActiveCount > 0)
            notifyLock()
        }
        for (record in immediateRecycle) record.recycleAll()
    }

    private fun requireReadyBackend(abortFlag: AtomicBoolean): UiBackend {
        if (abortFlag.get()) throw AbortedCommandException(synchronized(lock) { activeAbortReason })
        val backend = synchronized(lock) {
            check(granted && enabled()) { "Enable UI automation locally and grant ui on the server" }
            check(accessCheck()) { "Accessibility access is not granted in system settings" }
            check(serviceConnected && backendRef != null) { "Accessibility service is not connected" }
            backendRef!!
        }
        check(backend.isConnected()) { "Accessibility service is not connected" }
        return backend
    }

    private fun checkNotAborted(abortFlag: AtomicBoolean) {
        if (abortFlag.get()) throw AbortedCommandException(synchronized(lock) { activeAbortReason })
    }

    private fun requireConsentAndGrant(abortFlag: AtomicBoolean) {
        if (abortFlag.get()) throw AbortedCommandException(synchronized(lock) { activeAbortReason })
        synchronized(lock) {
            check(granted && enabled()) { "Enable UI automation locally and grant ui on the server" }
        }
    }

    private fun executeOnWorker(type: String, params: JsonObject, abortFlag: AtomicBoolean): JsonObject {
        if (type == "ui.service") {
            requireConsentAndGrant(abortFlag)
            return runService(UiValidation.parseService(params), abortFlag)
        }
        if (type == "ui.global") {
            requireConsentAndGrant(abortFlag)
            val parsed = UiValidation.parseGlobal(params)
            if (parsed.action == "wake") {
                return runGlobalWake(abortFlag)
            }
            val backend = requireReadyBackend(abortFlag)
            return runGlobal(backend, parsed, abortFlag)
        }
        val backend = requireReadyBackend(abortFlag)
        return when (type) {
            "ui.tree" -> runTree(backend, UiValidation.parseTree(params), abortFlag)
            "ui.find" -> runFind(backend, UiValidation.parseFind(params), abortFlag)
            "ui.tap" -> runTap(backend, UiValidation.parseTap(params), abortFlag)
            "ui.type" -> runType(backend, UiValidation.parseType(params), abortFlag)
            "ui.scroll" -> runScroll(backend, UiValidation.parseScroll(params), abortFlag)
            "ui.gesture" -> runGesture(backend, UiValidation.parseGesture(params), abortFlag)
            "ui.wait" -> runWait(backend, UiValidation.parseWait(params), abortFlag)
            "ui.screenshot" -> runScreenshot(backend, UiValidation.parseScreenshot(params), abortFlag)
            else -> throw IllegalArgumentException("Unknown ui command: $type")
        }
    }

    private fun runTree(backend: UiBackend, params: TreeParams, abortFlag: AtomicBoolean): JsonObject {
        checkNotAborted(abortFlag)
        val display = backend.displayInfo()
        val built = UiSnapshotBuilder.buildSnapshot(
            backend = backend,
            selfPackage = selfPackage,
            singleWindow = params.singleWindow,
            includeInvisible = params.includeInvisible,
            includeOccluded = params.includeOccluded,
            maxDepth = params.maxDepth,
            maxNodes = params.maxNodes,
            retainRefs = true,
            packageFilter = params.packageName,
            collapseWrappers = params.format == "compact",
        )
        checkNotAborted(abortFlag)
        return UiSnapshotBuilder.formatTreeResult(params, built, display, wallClockMs(), cache)
    }

    private fun runFind(backend: UiBackend, params: FindParams, abortFlag: AtomicBoolean): JsonObject {
        checkNotAborted(abortFlag)
        val built = UiSnapshotBuilder.buildSnapshot(
            backend = backend,
            selfPackage = selfPackage,
            singleWindow = params.singleWindow,
            includeInvisible = params.includeInvisible,
            includeOccluded = params.includeOccluded,
            maxDepth = SCAN_MAX_DEPTH,
            maxNodes = SCAN_MAX_NODES,
            retainRefs = true,
            packageFilter = null,
            collapseWrappers = false,
        )
        checkNotAborted(abortFlag)
        return UiSnapshotBuilder.formatFindResult(built, params.selector, params.limit, wallClockMs(), cache)
    }

    private fun runTap(backend: UiBackend, params: TapParams, abortFlag: AtomicBoolean): JsonObject {
        val display = backend.displayInfo()
        val displayBox = IntBox(0, 0, display.width.coerceAtLeast(1), display.height.coerceAtLeast(1))

        if (params.target is TapTarget.Coords) {
            val (x, y) = params.target
            requireNotSelfForeground(backend, x, y)
            UiValidation.requireInDisplay(x, y, display)
            val method = dispatchCoordinateTap(backend, x, y, params, abortFlag)
            return JsonObject().apply {
                addProperty("tapped", true)
                addProperty("method", method)
                addProperty("x", x)
                addProperty("y", y)
            }
        }

        val resolved = when (val target = params.target) {
            is TapTarget.Node -> resolveCachedNode(backend, target.snapshotId, target.nodeId)
            is TapTarget.Selector -> selectNodeFromFreshSnapshot(backend, target.selector, target.index, abortFlag)
            is TapTarget.Coords -> error("unreachable")
        }

        checkNotAborted(abortFlag)
        val ref = resolved.ref
        val refreshedBounds = ref?.boundsInScreen?.clipTo(displayBox) ?: resolved.bounds.clipTo(displayBox)
            ?: throw IllegalStateException("Target node has no visible bounds on screen")

        if (params.doubleTap) {
            requirePointOutsideSelfRects(backend.visibleSelfRects(selfPackage), refreshedBounds.centerX, refreshedBounds.centerY)
            val method = dispatchCoordinateTap(backend, refreshedBounds.centerX, refreshedBounds.centerY, params, abortFlag)
            return JsonObject().apply {
                addProperty("tapped", true)
                addProperty("method", method)
                addProperty("x", refreshedBounds.centerX)
                addProperty("y", refreshedBounds.centerY)
                addProperty("nodeId", resolved.nodeId)
                addProperty("snapshotId", resolved.snapshotId)
            }
        }

        val actionId = if (params.longPress) UiActions.ACTION_LONG_CLICK else UiActions.ACTION_CLICK
        val actionMethod = if (params.longPress) "action_long_click" else "action_click"
        if (ref != null && tryActionWithAncestorWalk(ref, actionId, params.longPress)) {
            return JsonObject().apply {
                addProperty("tapped", true)
                addProperty("method", actionMethod)
                addProperty("nodeId", resolved.nodeId)
                addProperty("snapshotId", resolved.snapshotId)
            }
        }

        if (!params.fallbackToGesture) {
            throw IllegalStateException("Target node refused ${if (params.longPress) "long click" else "click"} action")
        }
        requirePointOutsideSelfRects(backend.visibleSelfRects(selfPackage), refreshedBounds.centerX, refreshedBounds.centerY)
        val method = dispatchCoordinateTap(backend, refreshedBounds.centerX, refreshedBounds.centerY, params, abortFlag)
        return JsonObject().apply {
            addProperty("tapped", true)
            addProperty("method", method)
            addProperty("x", refreshedBounds.centerX)
            addProperty("y", refreshedBounds.centerY)
            addProperty("nodeId", resolved.nodeId)
            addProperty("snapshotId", resolved.snapshotId)
        }
    }

    private fun dispatchCoordinateTap(
        backend: UiBackend,
        x: Int,
        y: Int,
        params: TapParams,
        abortFlag: AtomicBoolean,
    ): String {
        val point = listOf(PointSpec(x, y))
        if (params.doubleTap) {
            val tap = listOf(StrokeSpec(point, 0L, 50L))
            awaitGesture(backend, tap, 1_500L, abortFlag)
            sleepInterruptible(DOUBLE_TAP_GAP_MS, abortFlag)
            awaitGesture(backend, tap, 1_500L, abortFlag)
            return "gesture_double_tap"
        }
        val stroke = listOf(StrokeSpec(point, 0L, params.durationMs))
        awaitGesture(backend, stroke, params.durationMs + 2_000L, abortFlag)
        return if (params.longPress) "gesture_long_press" else "gesture_tap"
    }

    private fun tryActionWithAncestorWalk(start: UiNodeRef, actionId: Int, longPress: Boolean): Boolean {
        var current: UiNodeRef? = start
        val allocated = ArrayList<UiNodeRef>()
        try {
            for (step in 0..MAX_ANCESTOR_WALK) {
                val node = current ?: return false
                if (node.packageName == selfPackage) return false
                val capable = if (longPress) node.longClickable else node.clickable
                if (capable && node.performAction(actionId)) {
                    return true
                }
                if (step == MAX_ANCESTOR_WALK) return false
                val parent = try {
                    node.parent()
                } catch (_: Exception) {
                    null
                } ?: return false
                allocated.add(parent)
                current = parent
            }
            return false
        } finally {
            for (parent in allocated) UiSnapshotBuilder.safeRecycle(parent)
        }
    }

    private fun runType(backend: UiBackend, params: TypeParams, abortFlag: AtomicBoolean): JsonObject {
        checkNotAborted(abortFlag)
        if (params.submit && backend.apiLevel() < 30) {
            throw IllegalStateException("ui.type with submit requires Android 11 (API 30) or higher")
        }

        val resolved: ResolvedNode
        val ownedRef: UiNodeRef?
        when (val target = params.target) {
            is TypeTarget.Node -> {
                resolved = resolveCachedNode(backend, target.snapshotId, target.nodeId)
                ownedRef = null
            }
            is TypeTarget.Selector -> {
                resolved = selectNodeFromFreshSnapshot(backend, target.selector, target.index, abortFlag)
                ownedRef = null
            }
            is TypeTarget.Focused -> {
                val focused = findFocusedEditable(backend)
                    ?: throw IllegalStateException("No focused editable field found")
                resolved = ResolvedNode(focused, IntBox(0, 0, 0, 0), null, null)
                ownedRef = focused
            }
        }

        try {
            checkNotAborted(abortFlag)
            val node = resolved.ref ?: throw IllegalStateException("Target node is unavailable")
            if (node.packageName == selfPackage) {
                throw IllegalStateException("Refusing to type into SIMP's own window")
            }
            if (params.mode == "append" && node.password) {
                throw IllegalStateException("Cannot append to a password field")
            }

            val finalText = when (params.mode) {
                "clear" -> ""
                "replace" -> params.text!!
                "append" -> {
                    val existing = if (backend.apiLevel() >= 26 && node.showingHintText) {
                        ""
                    } else {
                        node.rawText.orEmpty()
                    }
                    existing + params.text!!
                }
                else -> throw IllegalArgumentException("Invalid mode: ${params.mode}")
            }

            if (!node.focused) {
                try {
                    node.performAction(UiActions.ACTION_FOCUS)
                } catch (_: Exception) {
                }
            }
            val updated = node.performAction(UiActions.ACTION_SET_TEXT, finalText)
            check(updated) { "Target node refused text entry" }
            if (resolved.snapshotNode != null && !node.password) {
                resolved.snapshotNode.mutatedText = finalText.takeIf { it.isNotEmpty() }
                resolved.snapshotNode.hasMutatedText = true
            }

            var submitted = false
            if (params.submit) {
                submitted = node.performAction(UiActions.ACTION_IME_ENTER)
            }

            return JsonObject().apply {
                addProperty("updated", true)
                addProperty("mode", params.mode)
                addProperty("submitted", submitted)
                addProperty("length", finalText.codePointCount(0, finalText.length))
                if (resolved.nodeId != null) addProperty("nodeId", resolved.nodeId)
                if (resolved.snapshotId != null) addProperty("snapshotId", resolved.snapshotId)
            }
        } finally {
            ownedRef?.let { UiSnapshotBuilder.safeRecycle(it) }
        }
    }

    private fun findFocusedEditable(backend: UiBackend): UiNodeRef? {
        val display = backend.displayInfo()
        val displayBox = IntBox(0, 0, display.width.coerceAtLeast(1), display.height.coerceAtLeast(1))
        val direct = try {
            backend.focusedInputNode()
        } catch (_: Exception) {
            null
        }
        if (direct != null) {
            val onDisplay = direct.boundsInScreen.clipTo(displayBox) != null
            val allowed = direct.packageName != selfPackage &&
                direct.editable &&
                onDisplay &&
                (direct.visibleToUser || isInsideWebView(direct))
            if (allowed) return direct
            UiSnapshotBuilder.safeRecycle(direct)
        }

        val toRecycle = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<UiNodeRef, Boolean>())
        val visited = HashSet<Any>()
        var found: UiNodeRef? = null
        try {
            val roots = ArrayList<UiNodeRef>()
            backend.rootInActiveWindow()?.let { roots.add(it); toRecycle.add(it) }
            for (w in backend.windows().sortedByDescending { it.layer }) {
                w.root?.let { roots.add(it); toRecycle.add(it) }
            }
            for (root in roots) {
                if (root.packageName == selfPackage) continue
                found = findFocusedEditableRec(root, displayBox, insideWebView = false, visited, toRecycle, 0)
                if (found != null) break
            }
        } finally {
            for (ref in toRecycle) {
                if (ref !== found) UiSnapshotBuilder.safeRecycle(ref)
            }
        }
        return found
    }

    private fun isInsideWebView(node: UiNodeRef): Boolean {
        val visited = HashSet<Any>().apply { add(node.cycleKey) }
        val toRecycle = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<UiNodeRef, Boolean>())
        var current: UiNodeRef = node
        return try {
            for (step in 0 until 32) {
                val parent = try {
                    current.parent()
                } catch (_: Exception) {
                    null
                } ?: return false
                toRecycle.add(parent)
                if (!visited.add(parent.cycleKey)) return false
                if (parent.className == "android.webkit.WebView") return true
                current = parent
            }
            false
        } finally {
            for (ref in toRecycle) UiSnapshotBuilder.safeRecycle(ref)
        }
    }

    private fun findFocusedEditableRec(
        node: UiNodeRef,
        displayBox: IntBox,
        insideWebView: Boolean,
        visited: HashSet<Any>,
        toRecycle: MutableSet<UiNodeRef>,
        depth: Int,
    ): UiNodeRef? {
        toRecycle.add(node)
        if (depth > SCAN_MAX_DEPTH || !visited.add(node.cycleKey)) return null
        if (node.packageName == selfPackage) return null
        val visible = node.visibleToUser || insideWebView
        if (visible && node.focused && node.editable && node.boundsInScreen.clipTo(displayBox) != null) {
            return node
        }
        val childInWebView = insideWebView || node.className == "android.webkit.WebView"
        for (i in 0 until node.childCount) {
            val child = try {
                node.getChild(i)
            } catch (_: Exception) {
                null
            } ?: continue
            val found = findFocusedEditableRec(child, displayBox, childInWebView, visited, toRecycle, depth + 1)
            if (found != null) return found
        }
        return null
    }

    private fun runScroll(backend: UiBackend, params: ScrollParams, abortFlag: AtomicBoolean): JsonObject {
        val display = backend.displayInfo()
        val displayBox = IntBox(0, 0, display.width.coerceAtLeast(1), display.height.coerceAtLeast(1))
        val deadlineNs = nanoClock() + TimeUnit.MILLISECONDS.toNanos(params.timeoutMs)

        val explicitTarget = if (params.snapshotId != null && params.nodeId != null) {
            resolveCachedNode(backend, params.snapshotId, params.nodeId)
        } else {
            null
        }

        val findSelector = if (params.hasFind) {
            NodeSelector(
                textContains = params.findTextContains,
                descriptionContains = params.findDescriptionContains,
                resourceId = params.findResourceId,
            )
        } else {
            null
        }

        var stepsPerformed = 0
        var scrolledAny = false
        var timedOut = false
        var foundSnapshotId: String? = null
        var foundMatch: SnapshotNode? = null

        while (true) {
            checkNotAborted(abortFlag)
            var stepSnapshot: BuiltSnapshot? = null
            if (findSelector != null) {
                val built = captureScanSnapshot(backend, abortFlag)
                val chosen = built.flatNodes.firstOrNull { findSelector.matches(it) }
                if (chosen != null) {
                    val cached = retainSingleMatch(built, chosen)
                    foundSnapshotId = cached.first
                    foundMatch = cached.second
                    break
                }
                stepSnapshot = built
            }
            if (stepsPerformed >= params.steps) {
                stepSnapshot?.let { recycleAllNodes(it) }
                break
            }
            if (nanoClock() >= deadlineNs) {
                stepSnapshot?.let { recycleAllNodes(it) }
                timedOut = true
                break
            }

            val didScroll = try {
                performOneScrollStep(backend, params, explicitTarget, stepSnapshot, stepsPerformed, displayBox, abortFlag)
            } finally {
                stepSnapshot?.let { recycleAllNodes(it) }
            }
            stepsPerformed++
            if (didScroll) scrolledAny = true

            if (findSelector != null || stepsPerformed < params.steps) {
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - nanoClock())
                if (remainingMs <= 0L) {
                    timedOut = true
                    break
                }
                sleepInterruptible(minOf(params.settleMs, remainingMs), abortFlag)
                if (nanoClock() >= deadlineNs) {
                    timedOut = true
                    break
                }
            }
        }

        return JsonObject().apply {
            addProperty("scrolled", scrolledAny)
            addProperty("direction", params.direction)
            addProperty("stepsPerformed", stepsPerformed)
            addProperty("timedOut", timedOut)
            if (findSelector != null) {
                addProperty("found", foundMatch != null)
                if (foundSnapshotId != null && foundMatch != null) {
                    addProperty("snapshotId", foundSnapshotId)
                    add("match", foundMatch.toVerboseJson(includeChildren = false))
                }
            }
        }
    }

    private fun performOneScrollStep(
        backend: UiBackend,
        params: ScrollParams,
        explicitTarget: ResolvedNode?,
        preCapturedSnapshot: BuiltSnapshot?,
        stepIndex: Int,
        displayBox: IntBox,
        abortFlag: AtomicBoolean,
    ): Boolean {
        val targetNode = explicitTarget?.ref
        val containerBounds: IntBox
        if (targetNode != null) {
            if (stepIndex > 0) {
                val refreshed = try {
                    targetNode.refresh()
                } catch (_: Exception) {
                    false
                }
                check(refreshed) { "Scroll container node is stale; re-run ui.tree or ui.find" }
                if (explicitTarget.snapshotNode != null) {
                    verifyNodeIdentity(
                        backend = backend,
                        node = explicitTarget.snapshotNode,
                        ref = targetNode,
                        verifyContent = false,
                        staleMessage = "Scroll container node is stale; re-run ui.tree or ui.find",
                    )
                }
            }
            if (targetNode.packageName == selfPackage) {
                throw IllegalStateException("Refusing to scroll SIMP's own window")
            }
            if (tryScrollAction(targetNode, params.direction)) {
                return true
            }
            containerBounds = targetNode.boundsInScreen.clipTo(displayBox)
                ?: explicitTarget.bounds.clipTo(displayBox)
                ?: displayBox
        } else if (preCapturedSnapshot != null) {
            val best = pickLargestScrollable(preCapturedSnapshot, displayBox)
            if (best?.ref != null && tryScrollAction(best.ref, params.direction)) {
                return true
            }
            containerBounds = best?.bounds ?: displayBox
        } else {
            val built = captureScanSnapshot(backend, abortFlag)
            containerBounds = try {
                val best = pickLargestScrollable(built, displayBox)
                if (best?.ref != null && tryScrollAction(best.ref, params.direction)) {
                    return true
                }
                best?.bounds ?: displayBox
            } finally {
                recycleAllNodes(built)
            }
        }

        val insetX = minOf(EDGE_INSET_MAX_PX, (containerBounds.width / 6).coerceAtLeast(1))
        val insetY = minOf(EDGE_INSET_MAX_PX, (containerBounds.height / 6).coerceAtLeast(1))
        val safeLeft = (containerBounds.left + insetX).coerceIn(displayBox.left, displayBox.right - 1)
        val safeRight = (containerBounds.right - insetX).coerceIn(safeLeft, displayBox.right - 1)
        val safeTop = (containerBounds.top + insetY).coerceIn(displayBox.top, displayBox.bottom - 1)
        val safeBottom = (containerBounds.bottom - insetY).coerceIn(safeTop, displayBox.bottom - 1)
        val midX = (safeLeft + safeRight) / 2
        val midY = (safeTop + safeBottom) / 2

        val spanX = ((safeRight - safeLeft) * 0.7f).toInt().coerceAtLeast(1)
        val spanY = ((safeBottom - safeTop) * 0.7f).toInt().coerceAtLeast(1)
        // Content-movement direction: "down" reveals lower content => finger drags upward.
        val (p1, p2) = when (params.direction) {
            "down" -> PointSpec(midX, (midY + spanY / 2).coerceIn(safeTop, safeBottom)) to
                PointSpec(midX, (midY - spanY / 2).coerceIn(safeTop, safeBottom))
            "up" -> PointSpec(midX, (midY - spanY / 2).coerceIn(safeTop, safeBottom)) to
                PointSpec(midX, (midY + spanY / 2).coerceIn(safeTop, safeBottom))
            "right" -> PointSpec((midX + spanX / 2).coerceIn(safeLeft, safeRight), midY) to
                PointSpec((midX - spanX / 2).coerceIn(safeLeft, safeRight), midY)
            "left" -> PointSpec((midX - spanX / 2).coerceIn(safeLeft, safeRight), midY) to
                PointSpec((midX + spanX / 2).coerceIn(safeLeft, safeRight), midY)
            else -> throw IllegalArgumentException("Invalid scroll direction: ${params.direction}")
        }

        val selfRects = backend.visibleSelfRects(selfPackage)
        if (selfRects.any { OcclusionCalculator.segmentIntersects(it, p1.x, p1.y, p2.x, p2.y) }) {
            throw IllegalStateException("Refusing scroll gesture over SIMP's own window")
        }

        val stroke = listOf(StrokeSpec(listOf(p1, p2), 0L, params.durationMs))
        return when (val outcome = backend.dispatchGesture(stroke, params.durationMs + 2_000L, abortFlag)) {
            is GestureOutcome.Completed -> true
            is GestureOutcome.Cancelled -> false
            is GestureOutcome.Aborted -> throw AbortedCommandException(outcome.reason)
            is GestureOutcome.Failed -> false
        }
    }

    private fun tryScrollAction(node: UiNodeRef, direction: String): Boolean {
        if (!node.scrollable || node.packageName == selfPackage) return false
        return when (direction) {
            "down" -> node.performAction(UiActions.ACTION_SCROLL_FORWARD)
            "up" -> node.performAction(UiActions.ACTION_SCROLL_BACKWARD)
            else -> false
        }
    }

    private fun pickLargestScrollable(built: BuiltSnapshot, displayBox: IntBox): SnapshotNode? {
        var best: SnapshotNode? = null
        var bestArea = 0L
        for (node in built.flatNodes) {
            if (!node.scrollable || node.ref == null) continue
            val clipped = node.bounds.clipTo(displayBox) ?: continue
            if (clipped.area > bestArea) {
                bestArea = clipped.area
                best = node
            }
        }
        return best
    }

    private fun captureScanSnapshot(backend: UiBackend, abortFlag: AtomicBoolean): BuiltSnapshot {
        checkNotAborted(abortFlag)
        return UiSnapshotBuilder.buildSnapshot(
            backend = backend,
            selfPackage = selfPackage,
            singleWindow = false,
            includeInvisible = false,
            includeOccluded = false,
            maxDepth = SCAN_MAX_DEPTH,
            maxNodes = SCAN_MAX_NODES,
            retainRefs = true,
            collapseWrappers = false,
        )
    }

    private fun retainSingleMatch(built: BuiltSnapshot, chosen: SnapshotNode): Pair<String, SnapshotNode> {
        val assignedId = 1
        chosen.id = assignedId
        val recycled = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<UiNodeRef, Boolean>())
        for (n in built.flatNodes) {
            val ref = n.ref ?: continue
            if (ref !== chosen.ref && recycled.add(ref)) UiSnapshotBuilder.safeRecycle(ref)
        }
        val snapshotId = cache.store(mapOf(assignedId to chosen))
        return snapshotId to chosen
    }

    private fun recycleAllNodes(built: BuiltSnapshot) {
        val recycled = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<UiNodeRef, Boolean>())
        for (n in built.flatNodes) {
            val ref = n.ref ?: continue
            if (recycled.add(ref)) UiSnapshotBuilder.safeRecycle(ref)
        }
    }

    private fun runGesture(backend: UiBackend, params: GestureParams, abortFlag: AtomicBoolean): JsonObject {
        requireNotSelfForeground(backend, null, null)
        val maxStrokes = backend.maxGestureStrokeCount()
        require(params.strokes.size <= maxStrokes) {
            "Gesture has ${params.strokes.size} strokes; device supports at most $maxStrokes"
        }
        val display = backend.displayInfo()
        val selfRects = backend.visibleSelfRects(selfPackage)
        for (stroke in params.strokes) {
            for (i in stroke.points.indices) {
                val pt = stroke.points[i]
                UiValidation.requireInDisplay(pt.x, pt.y, display)
                if (selfRects.any { OcclusionCalculator.containsPoint(it, pt.x, pt.y) }) {
                    throw IllegalStateException("Refusing gesture targeting SIMP's own window")
                }
                if (i > 0) {
                    val prev = stroke.points[i - 1]
                    if (selfRects.any { OcclusionCalculator.segmentIntersects(it, prev.x, prev.y, pt.x, pt.y) }) {
                        throw IllegalStateException("Refusing gesture crossing SIMP's own window")
                    }
                }
            }
        }
        awaitGesture(backend, params.strokes, params.totalDurationMs + 2_000L, abortFlag)
        return JsonObject().apply {
            addProperty("dispatched", true)
            addProperty("strokeCount", params.strokes.size)
            addProperty("durationMs", params.totalDurationMs)
        }
    }

    private fun runGlobal(backend: UiBackend, params: GlobalParams, abortFlag: AtomicBoolean): JsonObject {
        checkNotAborted(abortFlag)
        val api = backend.apiLevel()
        if (api < params.minApiLevel) {
            throw IllegalStateException("Global action ${params.action} requires API ${params.minApiLevel} (device is API $api)")
        }
        check(backend.performGlobalAction(params.actionId)) {
            "Global action refused: ${params.action}"
        }
        return JsonObject().apply {
            addProperty("performed", true)
            addProperty("action", params.action)
        }
    }

    private fun runGlobalWake(abortFlag: AtomicBoolean): JsonObject {
        checkNotAborted(abortFlag)
        if (isDisplayInteractive()) {
            return JsonObject().apply {
                addProperty("performed", true)
                addProperty("action", "wake")
                addProperty("awake", true)
            }
        }
        val invoked = privilegedWakeScreen()
        checkNotAborted(abortFlag)
        if (isDisplayInteractive()) {
            return JsonObject().apply {
                addProperty("performed", true)
                addProperty("action", "wake")
                addProperty("awake", true)
            }
        }
        val deadlineNs = nanoClock() + TimeUnit.MILLISECONDS.toNanos(WAKE_POLL_TIMEOUT_MS)
        while (true) {
            checkNotAborted(abortFlag)
            if (isDisplayInteractive()) {
                return JsonObject().apply {
                    addProperty("performed", true)
                    addProperty("action", "wake")
                    addProperty("awake", true)
                }
            }
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - nanoClock())
            if (remainingMs <= 0L) break
            sleepInterruptible(minOf(50L, remainingMs), abortFlag)
        }
        throw IllegalStateException(
            if (invoked) "Display did not become interactive within ${WAKE_POLL_TIMEOUT_MS} ms"
            else "Privileged broker could not wake display",
        )
    }

    private fun runService(params: ServiceParams, abortFlag: AtomicBoolean): JsonObject {
        checkNotAborted(abortFlag)
        check(writeSecureSettingsCheck() || privilegedReadyCheck()) {
            "ui.service requires WRITE_SECURE_SETTINGS or an active privileged broker"
        }

        if (!params.enabled) {
            synchronized(lock) {
                stealthToggleInProgress = true
            }
        }
        var immediateRecycle: List<SnapshotRecord> = emptyList()
        val updated: Boolean
        try {
            updated = serviceToggleController(params.enabled)
            if (updated) {
                if (!params.enabled) {
                    synchronized(lock) {
                        setStealthDisabledLocked(true, forcePersist = true)
                        // Safe to recycle synchronously here because FIFO execution guarantees this worker is the sole user.
                        immediateRecycle = cache.detachAll(deferRecycle = false)
                    }
                } else {
                    synchronized(lock) {
                        setStealthDisabledLocked(false, forcePersist = true)
                    }
                }
            }
        } finally {
            if (!params.enabled) {
                synchronized(lock) {
                    stealthToggleInProgress = false
                }
            }
        }
        for (record in immediateRecycle) record.recycleAll()

        check(updated) {
            "Failed to ${if (params.enabled) "enable" else "disable"} SimpAccessibilityService"
        }
        checkNotAborted(abortFlag)

        val currentConnected = awaitServiceConnectionState(
            targetConnected = params.enabled,
            timeoutMs = SERVICE_TOGGLE_TIMEOUT_MS,
            abortFlag = abortFlag,
        )
        refreshAlert()
        return JsonObject().apply {
            addProperty("enabled", params.enabled)
            addProperty("serviceConnected", currentConnected)
        }
    }

    private fun isCurrentlyServiceConnected(): Boolean {
        val (connected, backend) = synchronized(lock) {
            (serviceConnected && backendRef != null) to backendRef
        }
        return connected && backend != null && backend.isConnected()
    }

    private fun awaitServiceConnectionState(
        targetConnected: Boolean,
        timeoutMs: Long,
        abortFlag: AtomicBoolean,
    ): Boolean {
        val deadlineNs = nanoClock() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            checkNotAborted(abortFlag)
            val nowConnected = if (targetConnected) {
                accessCheck() && isCurrentlyServiceConnected()
            } else {
                !isCurrentlyServiceConnected()
            }
            if (nowConnected) {
                return targetConnected
            }
            val remainingNs = deadlineNs - nanoClock()
            if (remainingNs <= 0L) {
                return isCurrentlyServiceConnected() && (!targetConnected || accessCheck())
            }
            synchronized(lock) {
                if (abortFlag.get()) {
                    throw AbortedCommandException(activeAbortReason)
                }
                val sliceNs = minOf(remainingNs, TimeUnit.MILLISECONDS.toNanos(50L))
                val ms = sliceNs / 1_000_000L
                val ns = (sliceNs % 1_000_000L).toInt()
                try {
                    waitLock(ms, ns)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw AbortedCommandException("UI command interrupted")
                }
            }
        }
    }

    private fun runWait(backend: UiBackend, params: WaitParams, abortFlag: AtomicBoolean): JsonObject {
        val startNs = nanoClock()
        val deadlineNs = startNs + TimeUnit.MILLISECONDS.toNanos(params.timeoutMs)

        if (params.state == "idle") {
            val waitStartMs = backend.monotonicTimeMs()
            while (true) {
                checkNotAborted(abortFlag)
                val nowMs = backend.monotonicTimeMs()
                val lastEventMs = backend.lastActivityEventTimeMs()
                // Never treat lastActivityEventTimeMs == 0L (no event observed yet) as instant settle.
                val effectiveLastMs = if (lastEventMs <= 0L) waitStartMs else lastEventMs
                val quietMs = (nowMs - effectiveLastMs).coerceAtLeast(0L)
                if (quietMs >= params.quietPeriodMs) {
                    return JsonObject().apply {
                        addProperty("satisfied", true)
                        addProperty("state", "idle")
                        addProperty("waitedMs", TimeUnit.NANOSECONDS.toMillis(nanoClock() - startNs).coerceAtLeast(0L))
                    }
                }
                val remainingDeadlineMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - nanoClock())
                if (remainingDeadlineMs <= 0L) {
                    return JsonObject().apply {
                        addProperty("satisfied", false)
                        addProperty("state", "idle")
                        addProperty("waitedMs", TimeUnit.NANOSECONDS.toMillis(nanoClock() - startNs).coerceAtLeast(0L))
                    }
                }
                val neededQuietMs = (params.quietPeriodMs - quietMs).coerceAtLeast(1L)
                sleepInterruptible(minOf(50L, neededQuietMs, remainingDeadlineMs), abortFlag)
            }
        }

        val selector = params.selector!!
        while (true) {
            checkNotAborted(abortFlag)
            val match = findFirstMatch(backend, selector, abortFlag, retain = params.state == "present")
            if (params.state == "present" && match != null) {
                return JsonObject().apply {
                    addProperty("satisfied", true)
                    addProperty("state", "present")
                    addProperty("waitedMs", TimeUnit.NANOSECONDS.toMillis(nanoClock() - startNs).coerceAtLeast(0L))
                    addProperty("snapshotId", match.first)
                    add("match", match.second.toVerboseJson(includeChildren = false))
                }
            }
            if (params.state == "gone" && match == null) {
                return JsonObject().apply {
                    addProperty("satisfied", true)
                    addProperty("state", "gone")
                    addProperty("waitedMs", TimeUnit.NANOSECONDS.toMillis(nanoClock() - startNs).coerceAtLeast(0L))
                }
            }
            val remainingDeadlineMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - nanoClock())
            if (remainingDeadlineMs <= 0L) {
                return JsonObject().apply {
                    addProperty("satisfied", false)
                    addProperty("state", params.state)
                    addProperty("waitedMs", TimeUnit.NANOSECONDS.toMillis(nanoClock() - startNs).coerceAtLeast(0L))
                }
            }
            sleepInterruptible(minOf(params.pollIntervalMs, remainingDeadlineMs), abortFlag)
        }
    }

    private fun runScreenshot(backend: UiBackend, params: ScreenshotParams, abortFlag: AtomicBoolean): JsonObject {
        val api = backend.apiLevel()
        if (api < 30) {
            throw IllegalStateException("ui.screenshot requires Android 11 (API 30) or higher")
        }
        if (backend.activeForegroundPackage() == selfPackage || backend.isSelfPackageVisibleOnScreen(selfPackage)) {
            throw IllegalStateException("Refusing screenshot while SIMP is visible on screen")
        }
        checkNotAborted(abortFlag)
        val outcome = backend.takeScreenshot(
            format = params.format,
            maxDimension = params.maxDimension,
            quality = params.quality,
            maxBytes = params.maxBytes,
            abortFlag = abortFlag,
        )
        return when (outcome) {
            is ScreenshotOutcome.Aborted -> throw AbortedCommandException(outcome.reason)
            is ScreenshotOutcome.Failed -> throw IllegalStateException(outcome.reason)
            is ScreenshotOutcome.Captured -> {
                check(outcome.bytes.size <= params.maxBytes) {
                    "Encoded screenshot exceeded maxBytes (${params.maxBytes})"
                }
                val b64 = base64Encoder(outcome.bytes)
                JsonObject().apply {
                    addProperty("format", outcome.format)
                    addProperty("mimeType", outcome.mimeType)
                    addProperty("width", outcome.width)
                    addProperty("height", outcome.height)
                    addProperty("originalWidth", outcome.originalWidth)
                    addProperty("originalHeight", outcome.originalHeight)
                    addProperty("quality", outcome.quality)
                    addProperty("byteLength", outcome.bytes.size)
                    addProperty("collectedAt", outcome.collectedAt)
                    addProperty("data", b64)
                }
            }
        }
    }

    private fun requireNotSelfForeground(backend: UiBackend, x: Int?, y: Int?) {
        if (backend.activeForegroundPackage() == selfPackage) {
            throw IllegalStateException("Refusing action while SIMP is the foreground app")
        }
        if (x != null && y != null) {
            requirePointOutsideSelfRects(backend.visibleSelfRects(selfPackage), x, y)
        }
    }

    private fun requirePointOutsideSelfRects(selfRects: List<IntBox>, x: Int, y: Int) {
        if (selfRects.any { OcclusionCalculator.containsPoint(it, x, y) }) {
            throw IllegalStateException("Refusing coordinate action targeting SIMP's own window")
        }
    }

    private data class ResolvedNode(
        val ref: UiNodeRef?,
        val bounds: IntBox,
        val snapshotId: String?,
        val nodeId: Int?,
        val snapshotNode: SnapshotNode? = null,
    )

    private fun verifyNodeIdentity(
        backend: UiBackend,
        node: SnapshotNode,
        ref: UiNodeRef,
        verifyContent: Boolean,
        staleMessage: String = "Snapshot node is stale; re-run ui.tree or ui.find",
    ) {
        if (ref.packageName == selfPackage) {
            throw IllegalStateException("Refusing to target SIMP's own window")
        }
        val curResourceId = ref.resourceId?.takeIf { it.isNotEmpty() }
        val structuralMatch = ref.packageName == node.packageName &&
            ref.className == node.className &&
            curResourceId == node.resourceId &&
            ref.password == node.password &&
            (!node.wasVisible || ref.visibleToUser || isInsideWebView(ref))
        if (!structuralMatch) {
            throw IllegalStateException(staleMessage)
        }
        if (verifyContent) {
            val apiLevel = backend.apiLevel()
            val curDesc = UiSnapshotBuilder.extractNormalizedDesc(ref)
            val curHint = UiSnapshotBuilder.extractNormalizedHint(ref, apiLevel)
            val curText = UiSnapshotBuilder.extractNormalizedText(ref, apiLevel)
            val expectedTextMatch = if (node.password) {
                true
            } else if (node.hasMutatedText) {
                curText == node.mutatedText || curText == node.text
            } else {
                curText == node.text
            }
            if (!expectedTextMatch || curDesc != node.contentDescription || curHint != node.hintText) {
                throw IllegalStateException(staleMessage)
            }
        }
    }

    private fun resolveCachedNode(
        backend: UiBackend,
        snapshotId: String,
        nodeId: Int,
        verifyContent: Boolean = true,
    ): ResolvedNode {
        val node = cache.getNode(snapshotId, nodeId)
            ?: throw IllegalStateException("Stale or unknown snapshotId/nodeId; re-run ui.tree or ui.find")
        val ref = node.ref ?: throw IllegalStateException("Snapshot node reference is no longer available")
        val refreshed = try {
            ref.refresh()
        } catch (_: Exception) {
            false
        }
        check(refreshed) { "Snapshot node is stale; re-run ui.tree or ui.find" }
        verifyNodeIdentity(backend, node, ref, verifyContent)
        return ResolvedNode(ref, ref.boundsInScreen, snapshotId, nodeId, node)
    }

    private fun selectNodeFromFreshSnapshot(
        backend: UiBackend,
        selector: NodeSelector,
        index: Int,
        abortFlag: AtomicBoolean,
    ): ResolvedNode {
        val built = captureScanSnapshot(backend, abortFlag)
        val chosen = built.flatNodes.filter { selector.matches(it) }.getOrNull(index)
        if (chosen == null) {
            recycleAllNodes(built)
            throw IllegalStateException("No matching element found at index $index")
        }
        val (snapshotId, retained) = retainSingleMatch(built, chosen)
        return ResolvedNode(retained.ref, retained.bounds, snapshotId, retained.id, retained)
    }

    private fun findFirstMatch(
        backend: UiBackend,
        selector: NodeSelector,
        abortFlag: AtomicBoolean,
        retain: Boolean = true,
    ): Pair<String, SnapshotNode>? {
        val built = captureScanSnapshot(backend, abortFlag)
        val chosen = built.flatNodes.firstOrNull { selector.matches(it) }
        if (chosen == null) {
            recycleAllNodes(built)
            return null
        }
        if (!retain) {
            recycleAllNodes(built)
            return "" to chosen
        }
        return retainSingleMatch(built, chosen)
    }

    private fun awaitGesture(
        backend: UiBackend,
        strokes: List<StrokeSpec>,
        timeoutMs: Long,
        abortFlag: AtomicBoolean,
    ) {
        when (val outcome = backend.dispatchGesture(strokes, timeoutMs, abortFlag)) {
            is GestureOutcome.Completed -> return
            is GestureOutcome.Cancelled -> throw IllegalStateException("Gesture was cancelled")
            is GestureOutcome.Aborted -> throw AbortedCommandException(outcome.reason)
            is GestureOutcome.Failed -> throw IllegalStateException(outcome.reason)
        }
    }

    private fun sleepInterruptible(durationMs: Long, abortFlag: AtomicBoolean) {
        if (durationMs <= 0L) return
        val deadlineNs = nanoClock() + TimeUnit.MILLISECONDS.toNanos(durationMs)
        synchronized(lock) {
            while (!abortFlag.get()) {
                val remainingNs = deadlineNs - nanoClock()
                if (remainingNs <= 0L) return
                val ms = remainingNs / 1_000_000L
                val ns = (remainingNs % 1_000_000L).toInt()
                try {
                    waitLock(ms, ns)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw AbortedCommandException("UI command interrupted")
                }
            }
        }
        throw AbortedCommandException(synchronized(lock) { activeAbortReason })
    }

    internal fun isStealthDisabledForTest(): Boolean = synchronized(lock) { stealthDisabled }

    private fun updateAlert(forceCheck: Boolean) {
        val isEnabled = enabled()
        val hasAccess = accessCheck()
        val (isRunning, suppressForStealth) = synchronized(lock) {
            if (hasAccess && stealthDisabled) {
                setStealthDisabledLocked(false, forcePersist = true)
            }
            running to (stealthDisabled || stealthToggleInProgress)
        }
        if (isEnabled && !hasAccess && !suppressForStealth && (isRunning || forceCheck)) {
            alertSink(true)
        } else if (!isEnabled || hasAccess || suppressForStealth) {
            alertSink(false)
        }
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
