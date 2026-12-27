package com.anytech.simp.providers.ui

import com.anytech.simp.providers.ui.vendor.IntBox
import com.google.gson.JsonObject
import java.util.concurrent.atomic.AtomicBoolean

/** Pure abstraction over AccessibilityNodeInfo so tree logic and actions are JVM-unit-testable. */
internal interface UiNodeRef {
    val packageName: String
    val className: String
    val rawText: String?
    val contentDescription: String?
    val rawHintText: String?
    val showingHintText: Boolean
    val resourceId: String?
    val boundsInScreen: IntBox
    val childCount: Int
    val visibleToUser: Boolean
    val clickable: Boolean
    val longClickable: Boolean
    val editable: Boolean
    val scrollable: Boolean
    val focusable: Boolean
    val focused: Boolean
    val checkable: Boolean
    val checked: Boolean
    val selected: Boolean
    val enabled: Boolean
    val password: Boolean

    /** Identity/cycle key; real Android wraps AccessibilityNodeInfo equality (windowId + sourceNodeId). */
    val cycleKey: Any get() = this

    fun getChild(index: Int): UiNodeRef?
    fun parent(): UiNodeRef?
    fun refresh(): Boolean
    fun performAction(action: Int, textArg: String? = null): Boolean
    fun recycle()
}

/** Well-known AccessibilityNodeInfo action IDs kept constant here so JVM tests never hit stubbed framework fields. */
internal object UiActions {
    const val ACTION_FOCUS = 0x00000001
    const val ACTION_CLICK = 0x00000010
    const val ACTION_LONG_CLICK = 0x00000020
    const val ACTION_SCROLL_FORWARD = 0x00001000
    const val ACTION_SCROLL_BACKWARD = 0x00002000
    const val ACTION_SET_TEXT = 0x00200000
    const val ACTION_IME_ENTER = 0x01020054

    const val GLOBAL_ACTION_BACK = 1
    const val GLOBAL_ACTION_HOME = 2
    const val GLOBAL_ACTION_RECENTS = 3
    const val GLOBAL_ACTION_NOTIFICATIONS = 4
    const val GLOBAL_ACTION_QUICK_SETTINGS = 5
    const val GLOBAL_ACTION_POWER_DIALOG = 6
    const val GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN = 7
    const val GLOBAL_ACTION_LOCK_SCREEN = 8
    const val GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE = 15
    const val GLOBAL_ACTION_WAKE = -1

    const val WINDOW_TYPE_APPLICATION = 1
    const val WINDOW_TYPE_INPUT_METHOD = 2
    const val WINDOW_TYPE_SYSTEM = 3
    const val WINDOW_TYPE_ACCESSIBILITY_OVERLAY = 4
    const val WINDOW_TYPE_SPLIT_SCREEN_DIVIDER = 5

    fun windowTypeLabel(type: Int): String = when (type) {
        WINDOW_TYPE_APPLICATION -> "application"
        WINDOW_TYPE_INPUT_METHOD -> "input_method"
        WINDOW_TYPE_SYSTEM -> "system"
        WINDOW_TYPE_ACCESSIBILITY_OVERLAY -> "a11y_overlay"
        WINDOW_TYPE_SPLIT_SCREEN_DIVIDER -> "split_divider"
        else -> "other"
    }
}

internal data class UiWindowRef(
    val windowId: Int,
    val type: Int,
    val bounds: IntBox,
    val layer: Int,
    val title: String?,
    val active: Boolean,
    val focused: Boolean,
    val root: UiNodeRef?,
)

internal data class DisplayInfo(
    val width: Int,
    val height: Int,
    val rotation: Int,
)

internal data class PointSpec(val x: Int, val y: Int)

internal data class StrokeSpec(
    val points: List<PointSpec>,
    val startTimeMs: Long,
    val durationMs: Long,
)

internal sealed class GestureOutcome {
    object Completed : GestureOutcome()
    object Cancelled : GestureOutcome()
    data class Aborted(val reason: String) : GestureOutcome()
    data class Failed(val reason: String) : GestureOutcome()
}

internal sealed class ScreenshotOutcome {
    data class Captured(
        val format: String,
        val mimeType: String,
        val width: Int,
        val height: Int,
        val originalWidth: Int,
        val originalHeight: Int,
        val quality: Int,
        val bytes: ByteArray,
        val collectedAt: Long,
    ) : ScreenshotOutcome()

    data class Aborted(val reason: String) : ScreenshotOutcome()
    data class Failed(val reason: String) : ScreenshotOutcome()
}

/** Platform seam decoupling [UiEngine] from [SimpAccessibilityService]. */
internal interface UiBackend {
    fun isConnected(): Boolean
    fun apiLevel(): Int
    fun displayInfo(): DisplayInfo
    fun windows(): List<UiWindowRef>
    fun rootInActiveWindow(): UiNodeRef?
    fun focusedInputNode(): UiNodeRef? = null
    fun maxGestureStrokeCount(): Int

    /**
     * Monotonic timestamp (ms) of the last relevant accessibility event, or 0L if no
     * event has been observed since the service connected.
     */
    fun lastActivityEventTimeMs(): Long

    /** Current monotonic clock value in milliseconds, sharing epoch with [lastActivityEventTimeMs]. */
    fun monotonicTimeMs(): Long

    fun activeForegroundPackage(): String?
    /** Returns the visible, unoccluded screen rectangles occupied by [selfPackage] in a single window query. */
    fun visibleSelfRects(selfPackage: String): List<IntBox>
    fun isSelfPackageVisibleOnScreen(selfPackage: String): Boolean = visibleSelfRects(selfPackage).isNotEmpty()
    fun dispatchGesture(strokes: List<StrokeSpec>, timeoutMs: Long, abortFlag: AtomicBoolean): GestureOutcome
    fun performGlobalAction(globalActionId: Int): Boolean
    fun takeScreenshot(
        format: String,
        maxDimension: Int,
        quality: Int,
        maxBytes: Int,
        abortFlag: AtomicBoolean,
    ): ScreenshotOutcome
}

/** Redacted, immutable representation of one node captured inside a snapshot. */
internal class SnapshotNode(
    var id: Int,
    val windowType: String,
    val packageName: String,
    val className: String,
    val text: String?,
    val contentDescription: String?,
    val hintText: String?,
    val resourceId: String?,
    val bounds: IntBox,
    val clickable: Boolean,
    val longClickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val focused: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val selected: Boolean,
    val enabled: Boolean,
    val password: Boolean,
    val children: MutableList<SnapshotNode> = ArrayList(),
    val ref: UiNodeRef? = null,
    val wasVisible: Boolean = true,
) {
    @Volatile var mutatedText: String? = null
    @Volatile var hasMutatedText: Boolean = false

    fun simpleClassName(): String = className.substringAfterLast('.').ifEmpty { className }

    fun shortResourceId(): String? = resourceId?.substringAfterLast(":id/")?.takeIf { it.isNotEmpty() }

    fun toVerboseJson(includeChildren: Boolean): JsonObject = JsonObject().apply {
        addProperty("id", id)
        addProperty("windowType", windowType)
        addProperty("packageName", packageName)
        addProperty("className", className)
        if (!password && text != null) addProperty("text", text)
        if (contentDescription != null) addProperty("contentDescription", contentDescription)
        if (hintText != null) addProperty("hintText", hintText)
        if (resourceId != null) addProperty("resourceId", resourceId)
        add("bounds", JsonObject().apply {
            addProperty("left", bounds.left)
            addProperty("top", bounds.top)
            addProperty("right", bounds.right)
            addProperty("bottom", bounds.bottom)
        })
        addProperty("clickable", clickable)
        addProperty("longClickable", longClickable)
        addProperty("editable", editable)
        addProperty("scrollable", scrollable)
        addProperty("focused", focused)
        addProperty("checkable", checkable)
        addProperty("checked", checked)
        addProperty("selected", selected)
        addProperty("enabled", enabled)
        addProperty("password", password)
        if (includeChildren) {
            val arr = com.google.gson.JsonArray()
            for (child in children) arr.add(child.toVerboseJson(true))
            add("children", arr)
        }
    }

    fun toCompactJson(parentPackage: String?, childrenArray: com.google.gson.JsonArray?): JsonObject = JsonObject().apply {
        addProperty("id", id)
        add("b", com.google.gson.JsonArray().apply {
            add(bounds.left)
            add(bounds.top)
            add(bounds.right)
            add(bounds.bottom)
        })
        if (!password && text != null) addProperty("txt", text)
        if (contentDescription != null) addProperty("desc", contentDescription)
        if (hintText != null) addProperty("hint", hintText)
        shortResourceId()?.let { addProperty("rid", it) }
        val simple = simpleClassName()
        if (simple.isNotEmpty()) addProperty("cls", simple)
        if (packageName.isNotEmpty() && packageName != parentPackage) addProperty("pkg", packageName)
        if (clickable) addProperty("click", true)
        if (longClickable) addProperty("longClick", true)
        if (scrollable) addProperty("scroll", true)
        if (editable) addProperty("edit", true)
        if (checkable) addProperty("check", true)
        if (checked) addProperty("checked", true)
        if (focused) addProperty("focus", true)
        if (selected) addProperty("selected", true)
        if (!enabled) addProperty("enabled", false)
        if (password) addProperty("pwd", true)
        if (childrenArray != null && childrenArray.size() > 0) add("c", childrenArray)
    }

    fun toTextLine(indent: Int): String {
        val sb = StringBuilder()
        repeat(indent) { sb.append("  ") }
        sb.append('[').append(id).append("] ")
        sb.append(simpleClassName().ifEmpty { "Node" })
        if (!password && text != null) {
            sb.append(" \"").append(text.replace("\n", "\\n").replace("\r", "\\r")).append('"')
        }
        if (contentDescription != null) {
            sb.append(" desc=\"").append(contentDescription.replace("\n", "\\n").replace("\r", "\\r")).append('"')
        }
        if (hintText != null) {
            sb.append(" hint=\"").append(hintText.replace("\n", "\\n").replace("\r", "\\r")).append('"')
        }
        shortResourceId()?.let { sb.append(" rid=").append(it) }
        val tags = ArrayList<String>(8)
        if (clickable) tags.add("click")
        if (longClickable) tags.add("longClick")
        if (editable) tags.add("edit")
        if (scrollable) tags.add("scroll")
        if (checkable) tags.add(if (checked) "checked" else "unchecked")
        if (focused) tags.add("focus")
        if (selected) tags.add("selected")
        if (!enabled) tags.add("disabled")
        if (password) tags.add("pwd")
        if (tags.isNotEmpty()) sb.append(" [").append(tags.joinToString(",")).append(']')
        sb.append(" [").append(bounds.left).append(',').append(bounds.top).append(',')
            .append(bounds.right).append(',').append(bounds.bottom).append(']')
        return sb.toString()
    }
}
