package com.anytech.simp.providers.ui

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import java.math.BigDecimal

internal data class NodeSelector(
    val text: String? = null,
    val textContains: String? = null,
    val description: String? = null,
    val descriptionContains: String? = null,
    val hint: String? = null,
    val resourceId: String? = null,
    val className: String? = null,
    val packageName: String? = null,
    val clickable: Boolean? = null,
    val editable: Boolean? = null,
    val scrollable: Boolean? = null,
    val focused: Boolean? = null,
    val checked: Boolean? = null,
    val enabled: Boolean? = null,
) {
    fun hasAnyField(): Boolean =
        text != null || textContains != null || description != null || descriptionContains != null ||
            hint != null || resourceId != null || className != null || packageName != null ||
            clickable != null || editable != null || scrollable != null || focused != null ||
            checked != null || enabled != null

    /** Matches a redacted [SnapshotNode]. Raw password node text is already null and never matched. */
    fun matches(node: SnapshotNode): Boolean {
        if (text != null) {
            if (node.password || node.text != text) return false
        }
        if (textContains != null) {
            if (node.password || node.text == null || !node.text.contains(textContains, ignoreCase = true)) {
                return false
            }
        }
        if (description != null && node.contentDescription != description) return false
        if (descriptionContains != null) {
            if (node.contentDescription == null || !node.contentDescription.contains(descriptionContains, ignoreCase = true)) {
                return false
            }
        }
        if (hint != null && node.hintText != hint) return false
        if (resourceId != null && !matchesResourceId(node.resourceId, resourceId)) return false
        if (className != null && !matchesClassName(node.className, className)) return false
        if (packageName != null && node.packageName != packageName) return false
        if (clickable != null && node.clickable != clickable) return false
        if (editable != null && node.editable != editable) return false
        if (scrollable != null && node.scrollable != scrollable) return false
        if (focused != null && node.focused != focused) return false
        if (checked != null && node.checked != checked) return false
        if (enabled != null && node.enabled != enabled) return false
        return true
    }

    companion object {
        fun matchesResourceId(actual: String?, query: String): Boolean {
            if (actual.isNullOrEmpty()) return false
            if (query.contains(':')) return actual == query
            return actual == query || actual.substringAfterLast(":id/") == query
        }

        fun matchesClassName(actual: String?, query: String): Boolean {
            if (actual.isNullOrEmpty()) return false
            return actual == query || actual.substringAfterLast('.') == query
        }
    }
}

internal data class TreeParams(
    val format: String,
    val singleWindow: Boolean,
    val includeInvisible: Boolean,
    val includeOccluded: Boolean,
    val maxDepth: Int,
    val maxNodes: Int,
    val packageName: String?,
)

internal data class FindParams(
    val selector: NodeSelector,
    val singleWindow: Boolean,
    val includeInvisible: Boolean,
    val includeOccluded: Boolean,
    val limit: Int,
)

internal sealed class TapTarget {
    data class Node(val snapshotId: String, val nodeId: Int) : TapTarget()
    data class Coords(val x: Int, val y: Int) : TapTarget()
    data class Selector(val selector: NodeSelector, val index: Int) : TapTarget()
}

internal data class TapParams(
    val target: TapTarget,
    val longPress: Boolean,
    val doubleTap: Boolean,
    val durationMs: Long,
    val fallbackToGesture: Boolean,
)

internal sealed class TypeTarget {
    object Focused : TypeTarget()
    data class Node(val snapshotId: String, val nodeId: Int) : TypeTarget()
    data class Selector(val selector: NodeSelector, val index: Int) : TypeTarget()
}

internal data class TypeParams(
    val target: TypeTarget,
    val mode: String,
    val text: String?,
    val submit: Boolean,
)

internal data class ScrollParams(
    val direction: String,
    val snapshotId: String?,
    val nodeId: Int?,
    val findTextContains: String?,
    val findDescriptionContains: String?,
    val findResourceId: String?,
    val steps: Int,
    val durationMs: Long,
    val settleMs: Long,
    val timeoutMs: Long,
) {
    val hasFind: Boolean get() =
        findTextContains != null || findDescriptionContains != null || findResourceId != null
}

internal data class GestureParams(
    val strokes: List<StrokeSpec>,
    val totalDurationMs: Long,
)

internal data class GlobalParams(val action: String, val actionId: Int, val minApiLevel: Int)

internal data class WaitParams(
    val state: String,
    val selector: NodeSelector?,
    val timeoutMs: Long,
    val pollIntervalMs: Long,
    val quietPeriodMs: Long,
)

internal data class ScreenshotParams(
    val format: String,
    val maxDimension: Int,
    val quality: Int,
    val maxBytes: Int,
)

internal data class ServiceParams(
    val enabled: Boolean,
)

/** Strict parameter validation mirroring spec/modules/ui/README.md. */
internal object UiValidation {
    private val PACKAGE_REGEX = Regex("^[a-zA-Z0-9._-]{1,256}$")
    private val SELECTOR_KEYS = setOf(
        "text", "textContains", "description", "descriptionContains", "hint",
        "resourceId", "className", "packageName",
        "clickable", "editable", "scrollable", "focused", "checked", "enabled",
    )
    private val TYPE_SELECTOR_KEYS = SELECTOR_KEYS - "text"
    private val TREE_FORMATS = setOf("compact", "text", "json")
    private val TYPE_MODES = setOf("replace", "append", "clear")
    private val SCROLL_DIRECTIONS = setOf("up", "down", "left", "right")
    private val WAIT_STATES = setOf("present", "gone", "idle")
    private val SCREENSHOT_FORMATS = setOf("webp", "jpeg")

    private val GLOBAL_ACTIONS = mapOf(
        "back" to (UiActions.GLOBAL_ACTION_BACK to 24),
        "home" to (UiActions.GLOBAL_ACTION_HOME to 24),
        "recents" to (UiActions.GLOBAL_ACTION_RECENTS to 24),
        "notifications" to (UiActions.GLOBAL_ACTION_NOTIFICATIONS to 24),
        "quick_settings" to (UiActions.GLOBAL_ACTION_QUICK_SETTINGS to 24),
        "power_dialog" to (UiActions.GLOBAL_ACTION_POWER_DIALOG to 24),
        "toggle_split_screen" to (UiActions.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN to 24),
        "lock_screen" to (UiActions.GLOBAL_ACTION_LOCK_SCREEN to 28),
        "dismiss_notification_shade" to (UiActions.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE to 31),
        "wake" to (UiActions.GLOBAL_ACTION_WAKE to 24),
    )

    fun parseTree(params: JsonObject): TreeParams {
        val allowed = setOf(
            "format", "singleWindow", "includeInvisible", "includeOccluded",
            "maxDepth", "maxNodes", "packageName",
        )
        rejectUnknownAndNull(params, allowed)
        val format = optionalString(params, "format") ?: "compact"
        require(format in TREE_FORMATS) { "Invalid format" }
        val pkg = optionalString(params, "packageName")?.also { validatePackageName(it) }
        return TreeParams(
            format = format,
            singleWindow = optionalBoolean(params, "singleWindow") ?: false,
            includeInvisible = optionalBoolean(params, "includeInvisible") ?: false,
            includeOccluded = optionalBoolean(params, "includeOccluded") ?: false,
            maxDepth = optionalInt(params, "maxDepth", 1, 50) ?: 30,
            maxNodes = optionalInt(params, "maxNodes", 1, 500) ?: 250,
            packageName = pkg,
        )
    }

    fun parseFind(params: JsonObject): FindParams {
        val allowed = SELECTOR_KEYS + setOf("singleWindow", "includeInvisible", "includeOccluded", "limit")
        rejectUnknownAndNull(params, allowed)
        val selector = parseSelector(params, allowText = true)
        require(selector.hasAnyField()) { "At least one selector field is required" }
        return FindParams(
            selector = selector,
            singleWindow = optionalBoolean(params, "singleWindow") ?: false,
            includeInvisible = optionalBoolean(params, "includeInvisible") ?: false,
            includeOccluded = optionalBoolean(params, "includeOccluded") ?: false,
            limit = optionalInt(params, "limit", 1, 100) ?: 25,
        )
    }

    fun parseTap(params: JsonObject): TapParams {
        val allowed = SELECTOR_KEYS + setOf(
            "snapshotId", "nodeId", "x", "y", "index",
            "longPress", "doubleTap", "durationMs", "fallbackToGesture",
        )
        rejectUnknownAndNull(params, allowed)

        val snapshotId = optionalString(params, "snapshotId")
        val nodeId = optionalInt(params, "nodeId", 1, 100_000)
        require((snapshotId != null) == (nodeId != null)) { "snapshotId and nodeId must be provided together" }
        snapshotId?.let { validateSnapshotId(it) }

        val x = optionalInt(params, "x", 0, 32_767)
        val y = optionalInt(params, "y", 0, 32_767)
        require((x != null) == (y != null)) { "x and y must be provided together" }

        val selector = parseSelector(params, allowText = true)
        val hasIndex = params.has("index")
        val index = optionalInt(params, "index", 0, 499) ?: 0

        val hasNode = snapshotId != null
        val hasCoords = x != null
        val hasSelector = selector.hasAnyField()
        val modes = (if (hasNode) 1 else 0) + (if (hasCoords) 1 else 0) + (if (hasSelector) 1 else 0)
        require(modes == 1) { "Specify exactly one target: snapshotId+nodeId, x+y, or selector fields" }
        if (hasIndex && !hasSelector) throw IllegalArgumentException("index is only valid with selector targeting")

        val longPress = optionalBoolean(params, "longPress") ?: false
        val doubleTap = optionalBoolean(params, "doubleTap") ?: false
        require(!(longPress && doubleTap)) { "longPress and doubleTap cannot both be true" }

        val hasDuration = params.has("durationMs")
        if (doubleTap && hasDuration) throw IllegalArgumentException("durationMs is not allowed with doubleTap")
        val durationMs = if (longPress) {
            (optionalInt(params, "durationMs", 400, 10_000) ?: 600).toLong()
        } else {
            (optionalInt(params, "durationMs", 1, 10_000) ?: 50).toLong()
        }

        if (hasCoords && params.has("fallbackToGesture")) {
            throw IllegalArgumentException("fallbackToGesture is not allowed with coordinate targeting")
        }
        val fallbackToGesture = optionalBoolean(params, "fallbackToGesture") ?: true

        val target = when {
            hasNode -> TapTarget.Node(snapshotId!!, nodeId!!)
            hasCoords -> TapTarget.Coords(x!!, y!!)
            else -> TapTarget.Selector(selector, index)
        }
        return TapParams(target, longPress, doubleTap, durationMs, fallbackToGesture)
    }

    fun parseType(params: JsonObject): TypeParams {
        val allowed = TYPE_SELECTOR_KEYS + setOf("snapshotId", "nodeId", "index", "text", "mode", "submit")
        rejectUnknownAndNull(params, allowed)

        val mode = optionalString(params, "mode") ?: "replace"
        require(mode in TYPE_MODES) { "Invalid mode" }

        val hasText = params.has("text")
        val text = if (hasText) {
            val raw = requiredString(params, "text")
            if (mode == "clear") throw IllegalArgumentException("text is forbidden when mode is clear")
            require(!raw.contains('\u0000') && isWellFormedUtf16(raw)) { "text must be well-formed UTF-16 without NUL" }
            val cp = raw.codePointCount(0, raw.length)
            if (mode == "append") require(cp in 1..4000) { "text must be 1..4000 Unicode code points for append" }
            else require(cp in 0..4000) { "text must be 0..4000 Unicode code points for replace" }
            raw
        } else {
            if (mode != "clear") throw IllegalArgumentException("text is required when mode is $mode")
            null
        }

        val snapshotId = optionalString(params, "snapshotId")
        val nodeId = optionalInt(params, "nodeId", 1, 100_000)
        require((snapshotId != null) == (nodeId != null)) { "snapshotId and nodeId must be provided together" }
        snapshotId?.let { validateSnapshotId(it) }

        val selector = parseSelector(params, allowText = false)
        val hasIndex = params.has("index")
        val index = optionalInt(params, "index", 0, 499) ?: 0

        val hasNode = snapshotId != null
        val hasSelector = selector.hasAnyField()
        require(!(hasNode && hasSelector)) { "snapshotId+nodeId and selector fields are mutually exclusive" }
        if (hasIndex && !hasSelector) throw IllegalArgumentException("index is only valid with selector targeting")

        val target = when {
            hasNode -> TypeTarget.Node(snapshotId!!, nodeId!!)
            hasSelector -> TypeTarget.Selector(selector, index)
            else -> TypeTarget.Focused
        }
        return TypeParams(
            target = target,
            mode = mode,
            text = text,
            submit = optionalBoolean(params, "submit") ?: false,
        )
    }

    fun parseScroll(params: JsonObject): ScrollParams {
        val allowed = setOf(
            "direction", "snapshotId", "nodeId", "steps", "durationMs", "settleMs", "timeoutMs",
            "findTextContains", "findDescriptionContains", "findResourceId",
        )
        rejectUnknownAndNull(params, allowed)
        val direction = requiredString(params, "direction")
        require(direction in SCROLL_DIRECTIONS) { "Invalid direction" }

        val snapshotId = optionalString(params, "snapshotId")
        val nodeId = optionalInt(params, "nodeId", 1, 100_000)
        require((snapshotId != null) == (nodeId != null)) { "snapshotId and nodeId must be provided together" }
        snapshotId?.let { validateSnapshotId(it) }

        val findText = optionalString(params, "findTextContains")?.also { validateTextPredicate(it, "findTextContains") }
        val findDesc = optionalString(params, "findDescriptionContains")?.also { validateTextPredicate(it, "findDescriptionContains") }
        val findRid = optionalString(params, "findResourceId")?.also { validateLineSafeString(it, "findResourceId", 256) }
        val hasFind = findText != null || findDesc != null || findRid != null

        return ScrollParams(
            direction = direction,
            snapshotId = snapshotId,
            nodeId = nodeId,
            findTextContains = findText,
            findDescriptionContains = findDesc,
            findResourceId = findRid,
            steps = optionalInt(params, "steps", 1, 20) ?: if (hasFind) 10 else 1,
            durationMs = (optionalInt(params, "durationMs", 100, 2000) ?: 300).toLong(),
            settleMs = (optionalInt(params, "settleMs", 100, 2000) ?: 400).toLong(),
            timeoutMs = (optionalInt(params, "timeoutMs", 1000, 30_000) ?: 15_000).toLong(),
        )
    }

    fun parseGesture(params: JsonObject): GestureParams {
        rejectUnknownAndNull(params, setOf("strokes"))
        val strokesEl = params.get("strokes")
            ?: throw IllegalArgumentException("strokes is required")
        require(strokesEl.isJsonArray) { "strokes must be an array" }
        val strokesArr = strokesEl.asJsonArray
        require(strokesArr.size() in 1..10) { "strokes must contain 1..10 items" }

        val strokes = ArrayList<StrokeSpec>(strokesArr.size())
        var maxEnd = 0L
        for (i in 0 until strokesArr.size()) {
            val el = strokesArr.get(i)
            require(el != null && el !is JsonNull && el.isJsonObject) { "Each stroke must be an object" }
            val obj = el.asJsonObject
            rejectUnknownAndNull(obj, setOf("points", "startTimeMs", "durationMs"))
            val pointsEl = obj.get("points") ?: throw IllegalArgumentException("stroke.points is required")
            require(pointsEl.isJsonArray) { "stroke.points must be an array" }
            val pointsArr = pointsEl.asJsonArray
            require(pointsArr.size() in 1..64) { "stroke.points must contain 1..64 points" }
            val points = ArrayList<PointSpec>(pointsArr.size())
            for (j in 0 until pointsArr.size()) {
                val pEl = pointsArr.get(j)
                require(pEl != null && pEl !is JsonNull && pEl.isJsonObject) { "Each point must be an object" }
                val pObj = pEl.asJsonObject
                rejectUnknownAndNull(pObj, setOf("x", "y"))
                val x = requiredInt(pObj, "x", 0, 32_767)
                val y = requiredInt(pObj, "y", 0, 32_767)
                points.add(PointSpec(x, y))
            }
            val startTimeMs = (optionalInt(obj, "startTimeMs", 0, 10_000) ?: 0).toLong()
            val durationMs = requiredInt(obj, "durationMs", 1, 10_000).toLong()
            val end = startTimeMs + durationMs
            if (end > maxEnd) maxEnd = end
            strokes.add(StrokeSpec(points, startTimeMs, durationMs))
        }
        require(maxEnd <= 15_000L) { "Gesture total end time must be <= 15000 ms" }
        return GestureParams(strokes, maxEnd)
    }

    fun parseGlobal(params: JsonObject): GlobalParams {
        rejectUnknownAndNull(params, setOf("action"))
        val action = requiredString(params, "action")
        val spec = GLOBAL_ACTIONS[action] ?: throw IllegalArgumentException("Unknown global action: $action")
        return GlobalParams(action, spec.first, spec.second)
    }

    fun parseWait(params: JsonObject): WaitParams {
        val allowed = SELECTOR_KEYS + setOf("state", "timeoutMs", "pollIntervalMs", "quietPeriodMs")
        rejectUnknownAndNull(params, allowed)
        val state = optionalString(params, "state") ?: "present"
        require(state in WAIT_STATES) { "Invalid wait state" }
        val timeoutMs = (optionalInt(params, "timeoutMs", 100, 30_000) ?: 5000).toLong()
        val selector = parseSelector(params, allowText = true)
        return if (state == "idle") {
            require(!selector.hasAnyField()) { "Selector fields are not allowed when state is idle" }
            require(!params.has("pollIntervalMs")) { "pollIntervalMs is not allowed when state is idle" }
            val quietMs = (optionalInt(params, "quietPeriodMs", 100, 5000) ?: 500).toLong()
            require(quietMs <= timeoutMs) { "quietPeriodMs must be <= timeoutMs" }
            WaitParams(state, null, timeoutMs, 50L, quietMs)
        } else {
            require(selector.hasAnyField()) { "At least one selector field is required for state $state" }
            require(!params.has("quietPeriodMs")) { "quietPeriodMs is only allowed when state is idle" }
            val pollMs = (optionalInt(params, "pollIntervalMs", 100, 2000) ?: 250).toLong()
            WaitParams(state, selector, timeoutMs, pollMs, 0L)
        }
    }

    fun parseScreenshot(params: JsonObject): ScreenshotParams {
        rejectUnknownAndNull(params, setOf("format", "maxDimension", "quality", "maxBytes"))
        val format = optionalString(params, "format") ?: "webp"
        require(format in SCREENSHOT_FORMATS) { "Invalid screenshot format" }
        return ScreenshotParams(
            format = format,
            maxDimension = optionalInt(params, "maxDimension", 160, 2048) ?: 1024,
            quality = optionalInt(params, "quality", 10, 95) ?: 70,
            maxBytes = optionalInt(params, "maxBytes", 4096, 90_000) ?: 72_000,
        )
    }

    fun parseService(params: JsonObject): ServiceParams {
        rejectUnknownAndNull(params, setOf("enabled"))
        val enabled = optionalBoolean(params, "enabled")
            ?: throw IllegalArgumentException("enabled is required")
        return ServiceParams(enabled)
    }

    fun requireInDisplay(x: Int, y: Int, display: DisplayInfo) {
        require(display.width > 0 && display.height > 0) { "Display dimensions are unavailable" }
        require(x in 0 until display.width && y in 0 until display.height) {
            "Coordinates ($x, $y) are outside display bounds ${display.width}x${display.height}"
        }
    }

    private fun parseSelector(params: JsonObject, allowText: Boolean): NodeSelector = NodeSelector(
        text = if (allowText) optionalString(params, "text")?.also { validateTextPredicate(it, "text") } else null,
        textContains = optionalString(params, "textContains")?.also { validateTextPredicate(it, "textContains") },
        description = optionalString(params, "description")?.also { validateTextPredicate(it, "description") },
        descriptionContains = optionalString(params, "descriptionContains")?.also { validateTextPredicate(it, "descriptionContains") },
        hint = optionalString(params, "hint")?.also { validateTextPredicate(it, "hint") },
        resourceId = optionalString(params, "resourceId")?.also { validateLineSafeString(it, "resourceId", 256) },
        className = optionalString(params, "className")?.also { validateLineSafeString(it, "className", 256) },
        packageName = optionalString(params, "packageName")?.also { validatePackageName(it) },
        clickable = optionalBoolean(params, "clickable"),
        editable = optionalBoolean(params, "editable"),
        scrollable = optionalBoolean(params, "scrollable"),
        focused = optionalBoolean(params, "focused"),
        checked = optionalBoolean(params, "checked"),
        enabled = optionalBoolean(params, "enabled"),
    )

    private fun validateSnapshotId(value: String) {
        validateLineSafeString(value, "snapshotId", 128)
    }

    private fun validateTextPredicate(value: String, field: String) {
        require(!value.contains('\u0000') && isWellFormedUtf16(value)) { "$field must be well-formed UTF-16 without NUL" }
        val cp = value.codePointCount(0, value.length)
        require(cp in 1..512) { "$field must be 1..512 Unicode code points" }
    }

    private fun isWellFormedUtf16(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch.isHighSurrogate()) {
                if (i + 1 >= value.length || !value[i + 1].isLowSurrogate()) return false
                i += 2
            } else if (ch.isLowSurrogate()) {
                return false
            } else {
                i++
            }
        }
        return true
    }

    private fun validateLineSafeString(value: String, field: String, maxLen: Int) {
        require(value.isNotBlank() && value.length <= maxLen) { "$field must be non-blank and at most $maxLen characters" }
        require(!value.contains('\r') && !value.contains('\n') && !value.contains('\u0000')) {
            "$field cannot contain CR, LF, or NUL"
        }
    }

    private fun validatePackageName(value: String) {
        require(PACKAGE_REGEX.matches(value)) { "Invalid packageName" }
    }

    private fun rejectUnknownAndNull(obj: JsonObject, allowed: Set<String>) {
        for ((key, value) in obj.entrySet()) {
            require(key in allowed) { "Unknown parameter: $key" }
            require(value != null && !value.isJsonNull) { "Parameter $key cannot be null" }
        }
    }

    private fun optionalString(obj: JsonObject, key: String): String? {
        val el = obj.get(key) ?: return null
        require(el.isJsonPrimitive && el.asJsonPrimitive.isString) { "$key must be a string" }
        return el.asString
    }

    private fun requiredString(obj: JsonObject, key: String): String =
        optionalString(obj, key) ?: throw IllegalArgumentException("$key is required")

    private fun optionalBoolean(obj: JsonObject, key: String): Boolean? {
        val el = obj.get(key) ?: return null
        require(el.isJsonPrimitive && el.asJsonPrimitive.isBoolean) { "$key must be a boolean" }
        return el.asBoolean
    }

    private fun optionalInt(obj: JsonObject, key: String, min: Int, max: Int): Int? {
        val el = obj.get(key) ?: return null
        val value = exactInt(el, key)
        require(value in min..max) { "$key must be between $min and $max" }
        return value
    }

    private fun requiredInt(obj: JsonObject, key: String, min: Int, max: Int): Int =
        optionalInt(obj, key, min, max) ?: throw IllegalArgumentException("$key is required")

    private fun exactInt(el: JsonElement, key: String): Int {
        require(el.isJsonPrimitive && el.asJsonPrimitive.isNumber) { "$key must be an integer" }
        return try {
            val bd: BigDecimal = el.asBigDecimal
            require(bd.stripTrailingZeros().scale() <= 0) { "$key must be an integer" }
            bd.intValueExact()
        } catch (e: RuntimeException) {
            throw IllegalArgumentException("$key must be an integer")
        }
    }
}
