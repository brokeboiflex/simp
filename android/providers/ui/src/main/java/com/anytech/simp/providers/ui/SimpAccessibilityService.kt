package com.anytech.simp.providers.ui

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.anytech.simp.AppConstants
import com.anytech.simp.SimpUtils
import com.anytech.simp.core.GatewayRuntime
import com.anytech.simp.helpers.SharedPreferenceHelper
import com.anytech.simp.providers.ui.vendor.IntBox
import com.anytech.simp.providers.ui.vendor.OcclusionCalculator
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Android AccessibilityNodeInfo wrapper implementing [UiNodeRef]. */
private class AndroidNodeRef(private val info: AccessibilityNodeInfo) : UiNodeRef {
    private data class NodeCycleKey(val node: AccessibilityNodeInfo) {
        override fun equals(other: Any?): Boolean = other is NodeCycleKey && node == other.node
        override fun hashCode(): Int = node.hashCode()
    }

    override val packageName: String get() = info.packageName?.toString().orEmpty()
    override val className: String get() = info.className?.toString().orEmpty()
    override val rawText: String? get() = info.text?.toString()
    override val contentDescription: String? get() = info.contentDescription?.toString()
    override val rawHintText: String?
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) info.hintText?.toString() else null
    override val showingHintText: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && info.isShowingHintText
    override val resourceId: String? get() = info.viewIdResourceName
    override val boundsInScreen: IntBox
        get() {
            val rect = Rect()
            info.getBoundsInScreen(rect)
            return IntBox(rect.left, rect.top, rect.right, rect.bottom)
        }
    override val childCount: Int get() = info.childCount
    override val visibleToUser: Boolean get() = info.isVisibleToUser
    override val clickable: Boolean get() = info.isClickable
    override val longClickable: Boolean get() = info.isLongClickable
    override val editable: Boolean
        get() = info.isEditable || className.contains("EditText", ignoreCase = true)
    override val scrollable: Boolean get() = info.isScrollable
    override val focusable: Boolean get() = info.isFocusable
    override val focused: Boolean get() = info.isFocused
    override val checkable: Boolean get() = info.isCheckable
    override val checked: Boolean get() = info.isChecked
    override val selected: Boolean get() = info.isSelected
    override val enabled: Boolean get() = info.isEnabled
    override val password: Boolean get() = info.isPassword
    override val cycleKey: Any get() = NodeCycleKey(info)

    override fun getChild(index: Int): UiNodeRef? = try {
        info.getChild(index)?.let { AndroidNodeRef(it) }
    } catch (_: Exception) {
        null
    }

    override fun parent(): UiNodeRef? = try {
        info.parent?.let { AndroidNodeRef(it) }
    } catch (_: Exception) {
        null
    }

    override fun refresh(): Boolean = try {
        info.refresh()
    } catch (_: Exception) {
        false
    }

    override fun performAction(action: Int, textArg: String?): Boolean = try {
        if (action == UiActions.ACTION_SET_TEXT) {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, textArg.orEmpty())
            }
            info.performAction(action, args)
        } else {
            info.performAction(action)
        }
    } catch (_: Exception) {
        false
    }

    @Suppress("DEPRECATION")
    override fun recycle() {
        try {
            if (Build.VERSION.SDK_INT < 33) {
                info.recycle()
            }
        } catch (_: Exception) {
        }
    }
}

/** System-bound AccessibilityService powering SIMP's on-demand `ui` scope. */
class SimpAccessibilityService : AccessibilityService() {
    companion object {
        internal val activeService = AtomicReference<SimpAccessibilityService?>(null)

        @JvmStatic
        fun instance(): SimpAccessibilityService? = activeService.get()
    }

    private val connected = AtomicBoolean(false)
    private val lastActivityEventTimeMs = AtomicLong(0L)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val screenshotExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "simp-ui-shot").apply { isDaemon = true }
    }

    internal val backend: UiBackend = object : UiBackend {
        override fun isConnected(): Boolean = connected.get()

        override fun apiLevel(): Int = Build.VERSION.SDK_INT

        @Suppress("DEPRECATION")
        override fun displayInfo(): DisplayInfo {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val defaultDisplay = try {
                dm?.getDisplay(Display.DEFAULT_DISPLAY)
            } catch (_: Exception) {
                null
            }
            val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            val rotation = try {
                defaultDisplay?.rotation ?: wm?.defaultDisplay?.rotation ?: 0
            } catch (_: Exception) {
                0
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && defaultDisplay != null) {
                val metricsBounds = try {
                    createDisplayContext(defaultDisplay)
                        .getSystemService(WindowManager::class.java)
                        ?.currentWindowMetrics
                        ?.bounds
                } catch (_: Exception) {
                    null
                }
                if (metricsBounds != null && metricsBounds.width() > 0 && metricsBounds.height() > 0) {
                    return DisplayInfo(metricsBounds.width(), metricsBounds.height(), rotation)
                }
            }
            val metrics = DisplayMetrics()
            try {
                if (defaultDisplay != null) {
                    defaultDisplay.getRealMetrics(metrics)
                } else {
                    wm?.defaultDisplay?.getRealMetrics(metrics)
                }
            } catch (_: Exception) {
            }
            return DisplayInfo(metrics.widthPixels, metrics.heightPixels, rotation)
        }

        override fun windows(): List<UiWindowRef> {
            val raw = try {
                this@SimpAccessibilityService.windows ?: return emptyList()
            } catch (_: Exception) {
                return emptyList()
            }
            val out = ArrayList<UiWindowRef>(raw.size)
            for (win in raw) {
                if (win == null) continue
                try {
                    val rect = Rect()
                    win.getBoundsInScreen(rect)
                    val title = try {
                        win.title?.toString()
                    } catch (_: Exception) {
                        null
                    }
                    out.add(
                        UiWindowRef(
                            windowId = win.id,
                            type = win.type,
                            bounds = IntBox(rect.left, rect.top, rect.right, rect.bottom),
                            layer = win.layer,
                            title = title,
                            active = win.isActive,
                            focused = win.isFocused,
                            root = try {
                                win.root?.let { AndroidNodeRef(it) }
                            } catch (_: Exception) {
                                null
                            },
                        ),
                    )
                } finally {
                    safeRecycleWindow(win)
                }
            }
            return out
        }

        override fun rootInActiveWindow(): UiNodeRef? = try {
            this@SimpAccessibilityService.rootInActiveWindow?.let { AndroidNodeRef(it) }
        } catch (_: Exception) {
            null
        }

        override fun focusedInputNode(): UiNodeRef? = try {
            this@SimpAccessibilityService.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { AndroidNodeRef(it) }
        } catch (_: Exception) {
            null
        }

        override fun maxGestureStrokeCount(): Int = try {
            GestureDescription.getMaxStrokeCount().coerceAtLeast(1)
        } catch (_: Exception) {
            10
        }

        override fun lastActivityEventTimeMs(): Long = lastActivityEventTimeMs.get()

        override fun monotonicTimeMs(): Long = SystemClock.elapsedRealtime()

        override fun activeForegroundPackage(): String? {
            val activeRoot = try {
                this@SimpAccessibilityService.rootInActiveWindow
            } catch (_: Exception) {
                null
            }
            if (activeRoot != null) {
                val pkg = try {
                    activeRoot.packageName?.toString()
                } finally {
                    safeRecycleNode(activeRoot)
                }
                if (!pkg.isNullOrEmpty()) return pkg
            }
            val wins = try {
                this@SimpAccessibilityService.windows.orEmpty()
            } catch (_: Exception) {
                emptyList()
            }
            return try {
                val appWindows = wins
                    .filter { it != null && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                    .sortedByDescending { it.layer }
                val chosen = appWindows.firstOrNull { it.isActive || it.isFocused } ?: appWindows.firstOrNull()
                val root = try {
                    chosen?.root
                } catch (_: Exception) {
                    null
                } ?: return null
                val pkg = try {
                    root.packageName?.toString()
                } finally {
                    safeRecycleNode(root)
                }
                pkg?.takeIf { it.isNotEmpty() }
            } finally {
                for (win in wins) if (win != null) safeRecycleWindow(win)
            }
        }

        override fun visibleSelfRects(selfPackage: String): List<IntBox> {
            val display = displayInfo()
            val displayBox = IntBox(0, 0, display.width.coerceAtLeast(1), display.height.coerceAtLeast(1))
            val wins = try {
                this@SimpAccessibilityService.windows.orEmpty()
            } catch (_: Exception) {
                emptyList()
            }
            if (wins.isEmpty()) {
                val activeRoot = try {
                    this@SimpAccessibilityService.rootInActiveWindow
                } catch (_: Exception) {
                    null
                } ?: return emptyList()
                val pkg = try {
                    activeRoot.packageName?.toString()
                } finally {
                    safeRecycleNode(activeRoot)
                }
                return if (pkg == selfPackage) listOf(displayBox) else emptyList()
            }
            val selfRects = ArrayList<IntBox>()
            val occluders = ArrayList<IntBox>()
            try {
                val ordered = wins.filterNotNull().sortedByDescending { it.layer }
                for (win in ordered) {
                    if (win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                    val rect = Rect()
                    win.getBoundsInScreen(rect)
                    val clipped = IntBox(rect.left, rect.top, rect.right, rect.bottom).clipTo(displayBox) ?: continue
                    val root = try {
                        win.root
                    } catch (_: Exception) {
                        null
                    } ?: continue
                    val pkg: String?
                    val visible: Boolean
                    try {
                        pkg = root.packageName?.toString()
                        visible = root.isVisibleToUser
                    } finally {
                        safeRecycleNode(root)
                    }
                    if (!visible && win.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                    if (pkg == selfPackage) {
                        selfRects.addAll(OcclusionCalculator.remainingRects(clipped, occluders))
                    } else if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                        win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                    ) {
                        occluders.add(clipped)
                    }
                }
            } finally {
                for (win in wins) if (win != null) safeRecycleWindow(win)
            }
            return selfRects
        }

        override fun dispatchGesture(
            strokes: List<StrokeSpec>,
            timeoutMs: Long,
            abortFlag: AtomicBoolean,
        ): GestureOutcome {
            if (abortFlag.get()) return GestureOutcome.Aborted("UI command aborted")
            val builder = GestureDescription.Builder()
            for (stroke in strokes) {
                val path = Path()
                val first = stroke.points.first()
                path.moveTo(first.x.toFloat(), first.y.toFloat())
                for (i in 1 until stroke.points.size) {
                    val pt = stroke.points[i]
                    path.lineTo(pt.x.toFloat(), pt.y.toFloat())
                }
                builder.addStroke(
                    GestureDescription.StrokeDescription(path, stroke.startTimeMs, stroke.durationMs),
                )
            }
            val gesture = builder.build()
            val latch = CountDownLatch(1)
            val resultRef = AtomicReference<GestureOutcome>(GestureOutcome.Cancelled)
            val accepted = try {
                this@SimpAccessibilityService.dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            resultRef.set(GestureOutcome.Completed)
                            latch.countDown()
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            resultRef.set(GestureOutcome.Cancelled)
                            latch.countDown()
                        }
                    },
                    mainHandler,
                )
            } catch (e: Exception) {
                return GestureOutcome.Failed(e.message ?: "dispatchGesture failed")
            }
            if (!accepted) {
                return GestureOutcome.Failed("AccessibilityService refused gesture")
            }
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(100L))
            while (true) {
                if (abortFlag.get()) return GestureOutcome.Aborted("UI command aborted")
                val remainingNs = deadlineNs - System.nanoTime()
                if (remainingNs <= 0L) return GestureOutcome.Failed("Gesture completion timed out")
                val sliceMs = minOf(25L, (remainingNs / 1_000_000L).coerceAtLeast(1L))
                try {
                    if (latch.await(sliceMs, TimeUnit.MILLISECONDS)) {
                        return resultRef.get()
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return GestureOutcome.Aborted("UI command interrupted")
                }
            }
        }

        override fun performGlobalAction(globalActionId: Int): Boolean = try {
            this@SimpAccessibilityService.performGlobalAction(globalActionId)
        } catch (_: Exception) {
            false
        }

        override fun takeScreenshot(
            format: String,
            maxDimension: Int,
            quality: Int,
            maxBytes: Int,
            abortFlag: AtomicBoolean,
        ): ScreenshotOutcome {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                return ScreenshotOutcome.Failed("ui.screenshot requires Android 11 (API 30) or higher")
            }
            if (abortFlag.get()) return ScreenshotOutcome.Aborted("UI command aborted")

            val latch = CountDownLatch(1)
            val bitmapRef = AtomicReference<Bitmap?>(null)
            val errorRef = AtomicReference<String?>(null)
            val consumerDone = AtomicBoolean(false)

            try {
                this@SimpAccessibilityService.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    screenshotExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            var hwBitmap: Bitmap? = null
                            try {
                                if (abortFlag.get() || consumerDone.get()) return
                                hwBitmap = Bitmap.wrapHardwareBuffer(
                                    screenshot.hardwareBuffer,
                                    screenshot.colorSpace,
                                )
                                val swCopy = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                                if (swCopy == null) {
                                    errorRef.set("Could not copy screenshot framebuffer")
                                } else if (abortFlag.get() || consumerDone.get()) {
                                    swCopy.recycle()
                                } else if (!bitmapRef.compareAndSet(null, swCopy)) {
                                    swCopy.recycle()
                                } else if (abortFlag.get() || consumerDone.get()) {
                                    bitmapRef.getAndSet(null)?.recycle()
                                }
                            } catch (e: Exception) {
                                errorRef.set(e.message ?: "Screenshot conversion failed")
                            } finally {
                                try {
                                    hwBitmap?.recycle()
                                } catch (_: Exception) {
                                }
                                try {
                                    screenshot.hardwareBuffer.close()
                                } catch (_: Exception) {
                                }
                                latch.countDown()
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            errorRef.set(describeScreenshotError(errorCode))
                            latch.countDown()
                        }
                    },
                )
            } catch (e: Exception) {
                consumerDone.set(true)
                return ScreenshotOutcome.Failed(e.message ?: "takeScreenshot failed")
            }

            val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L)
            while (true) {
                if (abortFlag.get()) {
                    consumerDone.set(true)
                    bitmapRef.getAndSet(null)?.recycle()
                    return ScreenshotOutcome.Aborted("UI command aborted")
                }
                val remainingNs = deadlineNs - System.nanoTime()
                if (remainingNs <= 0L) {
                    consumerDone.set(true)
                    bitmapRef.getAndSet(null)?.recycle()
                    return ScreenshotOutcome.Failed("Screenshot capture timed out")
                }
                val sliceMs = minOf(25L, (remainingNs / 1_000_000L).coerceAtLeast(1L))
                try {
                    if (latch.await(sliceMs, TimeUnit.MILLISECONDS)) break
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    consumerDone.set(true)
                    bitmapRef.getAndSet(null)?.recycle()
                    return ScreenshotOutcome.Aborted("UI command interrupted")
                }
            }

            consumerDone.set(true)
            val software = bitmapRef.getAndSet(null)
                ?: return ScreenshotOutcome.Failed(errorRef.get() ?: "Screenshot failed")

            val compressFormat = if (format == "jpeg") {
                Bitmap.CompressFormat.JPEG
            } else {
                Bitmap.CompressFormat.WEBP_LOSSY
            }
            val mimeType = if (format == "jpeg") "image/jpeg" else "image/webp"
            val origW = software.width
            val origH = software.height
            val collectedAt = System.currentTimeMillis()
            try {
                val encoded = ScreenshotEncoder.encodeToBudget(
                    origWidth = origW,
                    origHeight = origH,
                    maxDimension = maxDimension,
                    initialQuality = quality,
                    maxBytes = maxBytes,
                    isAborted = { abortFlag.get() },
                    prepareScaled = { w, h ->
                        if (w == origW && h == origH) software
                        else Bitmap.createScaledBitmap(software, w, h, true)
                    },
                    compress = { scaled, q ->
                        val out = ByteArrayOutputStream()
                        if (scaled.compress(compressFormat, q, out)) out.toByteArray() else null
                    },
                    releaseScaled = { scaled ->
                        if (scaled !== software) {
                            try {
                                scaled.recycle()
                            } catch (_: Exception) {
                            }
                        }
                    },
                )
                if (abortFlag.get()) return ScreenshotOutcome.Aborted("UI command aborted")
                if (encoded == null) {
                    return ScreenshotOutcome.Failed("Could not compress screenshot within maxBytes ($maxBytes)")
                }
                return ScreenshotOutcome.Captured(
                    format = format,
                    mimeType = mimeType,
                    width = encoded.width,
                    height = encoded.height,
                    originalWidth = origW,
                    originalHeight = origH,
                    quality = encoded.quality,
                    bytes = encoded.bytes,
                    collectedAt = collectedAt,
                )
            } finally {
                try {
                    software.recycle()
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        try {
            lastActivityEventTimeMs.set(0L)
            connected.set(true)
            activeService.set(this)
            UiSetup.setStealthDisabled(this, false)
            UiEngine.get(this).onServiceConnected(backend)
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

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            -> lastActivityEventTimeMs.set(SystemClock.elapsedRealtime())
        }
    }

    override fun onInterrupt() {
        // Service remains bound; Android may interrupt feedback without unbinding.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnect()
        screenshotExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun disconnect() {
        try {
            connected.set(false)
            activeService.compareAndSet(this, null)
            UiEngine.get(this).onServiceDisconnected(backend)
        } catch (_: Exception) {
        }
    }

    private fun describeScreenshotError(errorCode: Int): String = when (errorCode) {
        ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR -> "Screenshot failed (internal error)"
        ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "Screenshot failed (no accessibility access)"
        ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "Screenshot rate-limited; retry shortly"
        ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> "Screenshot failed (invalid display)"
        ERROR_TAKE_SCREENSHOT_INVALID_WINDOW -> "Screenshot failed (invalid window)"
        6 -> "Screenshot blocked by secure window (FLAG_SECURE)"
        else -> "Screenshot failed (errorCode=$errorCode)"
    }

    @Suppress("DEPRECATION")
    private fun safeRecycleNode(node: AccessibilityNodeInfo) {
        try {
            if (Build.VERSION.SDK_INT < 33) node.recycle()
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun safeRecycleWindow(win: AccessibilityWindowInfo) {
        try {
            if (Build.VERSION.SDK_INT < 33) win.recycle()
        } catch (_: Exception) {
        }
    }
}
