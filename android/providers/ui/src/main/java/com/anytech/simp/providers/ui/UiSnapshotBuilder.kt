package com.anytech.simp.providers.ui

import com.anytech.simp.providers.ui.vendor.IntBox
import com.anytech.simp.providers.ui.vendor.OcclusionCalculator
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.IdentityHashMap

internal data class BuiltSnapshot(
    val rootPackage: String,
    val windowTitle: String?,
    val keyboardVisible: Boolean,
    val roots: List<SnapshotNode>,
    val flatNodes: List<SnapshotNode>,
    val totalScanned: Int,
    val truncatedByLimit: Boolean,
)

/**
 * Single-pass, zero-XML UI hierarchy snapshot builder.
 *
 * Implements:
 * - Pre-order traversal within each window (top-of-z window first).
 * - Deferred recycling after traversal completes so API 24-32 AccessibilityNodeInfo pooling
 *   cannot alias objects stored in the `visited` cycle guard.
 * - Multi-window z-order occlusion subtraction (via vendored [OcclusionCalculator]).
 * - Exclusion of SIMP's own package from trees, selectors, and occlusion masks.
 * - `insideWebView` bypass of false `isVisibleToUser == false` reporting.
 * - API 26+ `isShowingHintText` / `hintText` separation and password redaction/oracle protection.
 * - Linear-time single-pass JSON/text serialization strictly within 100 KiB (102400 bytes).
 */
internal object UiSnapshotBuilder {
    const val INNER_RESULT_BUDGET_BYTES = 102_400
    private const val MIN_VISIBLE_FRACTION = 0.01f

    private fun compactSchema(): JsonObject = JsonObject().apply {
        addProperty("platform", "android")
        add("abbreviations", JsonObject().apply {
            addProperty("id", "nodeId")
            addProperty("b", "bounds [left, top, right, bottom]")
            addProperty("txt", "text")
            addProperty("desc", "contentDescription")
            addProperty("hint", "hintText")
            addProperty("rid", "resourceId")
            addProperty("cls", "className")
            addProperty("pkg", "packageName")
            addProperty("click", "clickable")
            addProperty("longClick", "longClickable")
            addProperty("scroll", "scrollable")
            addProperty("edit", "editable")
            addProperty("check", "checkable")
            addProperty("checked", "checked")
            addProperty("focus", "focused")
            addProperty("selected", "selected")
            addProperty("enabled", "enabled")
            addProperty("pwd", "password")
            addProperty("c", "children")
        })
        add("defaults", JsonObject().apply {
            addProperty("click", false)
            addProperty("longClick", false)
            addProperty("scroll", false)
            addProperty("edit", false)
            addProperty("check", false)
            addProperty("checked", false)
            addProperty("focus", false)
            addProperty("selected", false)
            addProperty("enabled", true)
            addProperty("pwd", false)
        })
    }

    fun utf8Bytes(obj: JsonObject): Int = obj.toString().toByteArray(StandardCharsets.UTF_8).size

    fun extractNormalizedHint(node: UiNodeRef, apiLevel: Int): String? =
        if (apiLevel >= 26) node.rawHintText?.takeIf { it.isNotEmpty() } else null

    fun extractNormalizedText(node: UiNodeRef, apiLevel: Int): String? =
        if (node.password) {
            null // Password redaction & oracle protection: raw text is never stored or matched.
        } else if (apiLevel >= 26 && node.showingHintText) {
            null
        } else {
            node.rawText?.takeIf { it.isNotEmpty() }
        }

    fun extractNormalizedDesc(node: UiNodeRef): String? =
        node.contentDescription?.takeIf { it.isNotEmpty() }

    fun buildSnapshot(
        backend: UiBackend,
        selfPackage: String,
        singleWindow: Boolean,
        includeInvisible: Boolean,
        includeOccluded: Boolean,
        maxDepth: Int,
        maxNodes: Int,
        retainRefs: Boolean,
        packageFilter: String? = null,
        collapseWrappers: Boolean = false,
    ): BuiltSnapshot {
        val display = backend.displayInfo()
        val displayBox = IntBox(0, 0, display.width.coerceAtLeast(1), display.height.coerceAtLeast(1))
        val apiLevel = backend.apiLevel()

        val allWindows = try {
            backend.windows()
        } catch (_: Exception) {
            emptyList()
        }

        val keyboardVisible = allWindows.any { w ->
            w.type == UiActions.WINDOW_TYPE_INPUT_METHOD &&
                w.bounds.clipTo(displayBox) != null &&
                (w.root?.packageName != selfPackage)
        }

        val orderedWindows: List<UiWindowRef> = if (singleWindow || allWindows.isEmpty()) {
            val activeRoot = backend.rootInActiveWindow()
            if (activeRoot != null) {
                val winMatch = allWindows.firstOrNull { it.active }
                listOf(
                    UiWindowRef(
                        windowId = winMatch?.windowId ?: -1,
                        type = winMatch?.type ?: UiActions.WINDOW_TYPE_APPLICATION,
                        bounds = winMatch?.bounds?.clipTo(displayBox) ?: displayBox,
                        layer = winMatch?.layer ?: 0,
                        title = winMatch?.title,
                        active = true,
                        focused = true,
                        root = activeRoot,
                    ),
                )
            } else if (singleWindow && allWindows.isNotEmpty()) {
                val chosen = allWindows.sortedByDescending { it.layer }
                    .firstOrNull { it.active && it.root != null && it.root.packageName != selfPackage }
                    ?: allWindows.sortedByDescending { it.layer }
                        .firstOrNull { it.type == UiActions.WINDOW_TYPE_APPLICATION && it.root != null && it.root.packageName != selfPackage }
                listOfNotNull(chosen)
            } else {
                emptyList()
            }
        } else {
            allWindows.sortedByDescending { it.layer }
        }

        // Collect all visited/skipped refs and recycle non-retained ones ONLY after traversal
        // completes, avoiding API 24-32 AccessibilityNodeInfo pool aliasing inside `visited`.
        val toRecycle = Collections.newSetFromMap(IdentityHashMap<UiNodeRef, Boolean>())
        val retainedRefs = Collections.newSetFromMap(IdentityHashMap<UiNodeRef, Boolean>())
        val occluders = ArrayList<IntBox>()
        val roots = ArrayList<SnapshotNode>()
        val flat = ArrayList<SnapshotNode>()
        val visited = HashSet<Any>()
        val state = TraversalState(nextId = 1, totalScanned = 0, truncated = false)
        var rootPackage = ""
        var windowTitle: String? = null

        try {
            // Track any window roots that won't even be entered (e.g., if maxNodes hit or singleWindow skipped others).
            for (window in allWindows) {
                window.root?.let { toRecycle.add(it) }
            }
            for (window in orderedWindows) {
                val root = window.root ?: continue
                toRecycle.add(root)
                if (flat.size >= maxNodes) {
                    state.truncated = true
                    break
                }
                val winPkg = root.packageName
                if (winPkg == selfPackage) {
                    // Never include SIMP's own window and never let it occlude underlying windows.
                    continue
                }
                val clippedWinBounds = window.bounds.clipTo(displayBox)
                if (clippedWinBounds == null || clippedWinBounds.area <= 0L) {
                    continue
                }
                if (!includeInvisible && !root.visibleToUser && window.type != UiActions.WINDOW_TYPE_INPUT_METHOD) {
                    continue
                }

                if (rootPackage.isEmpty() && window.type == UiActions.WINDOW_TYPE_APPLICATION) {
                    rootPackage = winPkg
                    windowTitle = window.title?.takeIf { it.isNotBlank() }
                }

                state.windowHasMeaningfulContent = false
                val windowNodes = traverse(
                    node = root,
                    windowType = UiActions.windowTypeLabel(window.type),
                    displayBox = displayBox,
                    occluders = if (includeOccluded) emptyList() else occluders,
                    selfPackage = selfPackage,
                    apiLevel = apiLevel,
                    includeInvisible = includeInvisible,
                    includeOccluded = includeOccluded,
                    insideWebView = false,
                    depth = 0,
                    maxDepth = maxDepth,
                    maxNodes = maxNodes,
                    retainRefs = retainRefs,
                    packageFilter = packageFilter,
                    collapseWrappers = collapseWrappers,
                    visited = visited,
                    flat = flat,
                    retainedRefs = retainedRefs,
                    toRecycle = toRecycle,
                    state = state,
                )
                roots.addAll(windowNodes)

                // Determine occluder eligibility independently of `packageFilter` so a higher-z
                // non-matching window (e.g. a permission dialog) still occludes filtered nodes below.
                val isOverlay = window.type == UiActions.WINDOW_TYPE_ACCESSIBILITY_OVERLAY
                val isAppOrIme = window.type == UiActions.WINDOW_TYPE_APPLICATION ||
                    window.type == UiActions.WINDOW_TYPE_INPUT_METHOD
                val isLargeEmptySystem = window.type == UiActions.WINDOW_TYPE_SYSTEM &&
                    !state.windowHasMeaningfulContent &&
                    clippedWinBounds.area >= displayBox.area * 9L / 10L
                if (!isOverlay && !isLargeEmptySystem && (isAppOrIme || state.windowHasMeaningfulContent)) {
                    occluders.add(clippedWinBounds)
                }
            }
        } finally {
            for (ref in toRecycle) {
                if (ref !in retainedRefs) safeRecycle(ref)
            }
        }

        if (rootPackage.isEmpty()) {
            rootPackage = flat.firstOrNull { it.packageName.isNotEmpty() }?.packageName.orEmpty()
        }

        return BuiltSnapshot(
            rootPackage = rootPackage,
            windowTitle = windowTitle,
            keyboardVisible = keyboardVisible,
            roots = roots,
            flatNodes = flat,
            totalScanned = state.totalScanned,
            truncatedByLimit = state.truncated,
        )
    }

    private class TraversalState(
        var nextId: Int,
        var totalScanned: Int,
        var truncated: Boolean,
        var windowHasMeaningfulContent: Boolean = false,
    )

    private fun traverse(
        node: UiNodeRef,
        windowType: String,
        displayBox: IntBox,
        occluders: List<IntBox>,
        selfPackage: String,
        apiLevel: Int,
        includeInvisible: Boolean,
        includeOccluded: Boolean,
        insideWebView: Boolean,
        depth: Int,
        maxDepth: Int,
        maxNodes: Int,
        retainRefs: Boolean,
        packageFilter: String?,
        collapseWrappers: Boolean,
        visited: HashSet<Any>,
        flat: MutableList<SnapshotNode>,
        retainedRefs: MutableSet<UiNodeRef>,
        toRecycle: MutableSet<UiNodeRef>,
        state: TraversalState,
    ): List<SnapshotNode> {
        toRecycle.add(node)
        if (flat.size >= maxNodes) {
            state.truncated = true
            return emptyList()
        }
        val cycleKey = node.cycleKey
        if (!visited.add(cycleKey)) {
            return emptyList()
        }
        val pkg = node.packageName
        if (pkg == selfPackage) {
            return emptyList()
        }

        val isWebView = node.className == "android.webkit.WebView"
        val childInsideWebView = insideWebView || isWebView
        val visible = node.visibleToUser || insideWebView
        if (!includeInvisible && !visible) {
            return emptyList()
        }

        val rawBounds = node.boundsInScreen
        val clipped = rawBounds.clipTo(displayBox)
        val hasBounds = clipped != null && clipped.area > 0L
        val effectiveBounds = clipped ?: IntBox(0, 0, 0, 0)

        if (!includeOccluded && occluders.isNotEmpty() && hasBounds) {
            if (OcclusionCalculator.visibleFraction(effectiveBounds, occluders) < MIN_VISIBLE_FRACTION) {
                return emptyList()
            }
        }

        state.totalScanned++

        val hintText = extractNormalizedHint(node, apiLevel)
        val isPassword = node.password
        val cleanText = extractNormalizedText(node, apiLevel)
        val desc = extractNormalizedDesc(node)
        val rid = node.resourceId?.takeIf { it.isNotEmpty() }
        val cls = node.className
        val clickable = node.clickable
        val longClickable = node.longClickable
        val editable = node.editable
        val scrollable = node.scrollable
        val focused = node.focused
        val checkable = node.checkable
        val checked = node.checked
        val selected = node.selected
        val enabled = node.enabled

        val matchesPkg = packageFilter == null || pkg == packageFilter
        val isInteractive = clickable || longClickable || scrollable || editable || checkable || focused || selected || isPassword
        val hasContent = cleanText != null || desc != null || hintText != null || rid != null
        if (isInteractive || hasContent) {
            state.windowHasMeaningfulContent = true
        }

        val emitEagerly = matchesPkg && (!collapseWrappers || isInteractive || hasContent)
        val childNodes = ArrayList<SnapshotNode>()
        var selfNode: SnapshotNode? = null
        val preOrderInsertIndex = flat.size

        if (emitEagerly) {
            selfNode = SnapshotNode(
                id = state.nextId++,
                windowType = windowType,
                packageName = pkg,
                className = cls,
                text = cleanText,
                contentDescription = desc,
                hintText = hintText,
                resourceId = rid,
                bounds = effectiveBounds,
                clickable = clickable,
                longClickable = longClickable,
                editable = editable,
                scrollable = scrollable,
                focused = focused,
                checkable = checkable,
                checked = checked,
                selected = selected,
                enabled = enabled,
                password = isPassword,
                children = childNodes,
                ref = if (retainRefs) node else null,
                wasVisible = visible,
            )
            if (retainRefs) retainedRefs.add(node)
            flat.add(selfNode) // Pre-order: parent strictly precedes children.
        }

        if (depth < maxDepth) {
            val count = node.childCount
            for (i in 0 until count) {
                if (flat.size >= maxNodes) {
                    state.truncated = true
                    break
                }
                val child = try {
                    node.getChild(i)
                } catch (_: Exception) {
                    null
                } ?: continue
                val sub = traverse(
                    node = child,
                    windowType = windowType,
                    displayBox = displayBox,
                    occluders = occluders,
                    selfPackage = selfPackage,
                    apiLevel = apiLevel,
                    includeInvisible = includeInvisible,
                    includeOccluded = includeOccluded,
                    insideWebView = childInsideWebView,
                    depth = depth + 1,
                    maxDepth = maxDepth,
                    maxNodes = maxNodes,
                    retainRefs = retainRefs,
                    packageFilter = packageFilter,
                    collapseWrappers = collapseWrappers,
                    visited = visited,
                    flat = flat,
                    retainedRefs = retainedRefs,
                    toRecycle = toRecycle,
                    state = state,
                )
                childNodes.addAll(sub)
            }
        } else if (node.childCount > 0) {
            state.truncated = true
        }

        if (selfNode != null) {
            return listOf(selfNode)
        }

        // Potential grouping wrapper under collapseWrappers: keep only if non-zero bounds and >= 2 meaningful children.
        if (collapseWrappers && matchesPkg && hasBounds && childNodes.size > 1) {
            if (flat.size < maxNodes) {
                val wrapper = SnapshotNode(
                    id = state.nextId++,
                    windowType = windowType,
                    packageName = pkg,
                    className = cls,
                    text = cleanText,
                    contentDescription = desc,
                    hintText = hintText,
                    resourceId = rid,
                    bounds = effectiveBounds,
                    clickable = clickable,
                    longClickable = longClickable,
                    editable = editable,
                    scrollable = scrollable,
                    focused = focused,
                    checkable = checkable,
                    checked = checked,
                    selected = selected,
                    enabled = enabled,
                    password = isPassword,
                    children = childNodes,
                    ref = if (retainRefs) node else null,
                )
                if (retainRefs) retainedRefs.add(node)
                flat.add(preOrderInsertIndex, wrapper) // Insert at pre-order slot before its children.
                return listOf(wrapper)
            }
            state.truncated = true
        }

        return childNodes
    }

    /** Formats a `ui.tree` result strictly within [INNER_RESULT_BUDGET_BYTES] and caches retained nodes. */
    fun formatTreeResult(
        params: TreeParams,
        built: BuiltSnapshot,
        display: DisplayInfo,
        collectedAt: Long,
        cache: SnapshotCache,
    ): JsonObject {
        val base = JsonObject().apply {
            addProperty("snapshotId", "00000000-0000-0000-0000-000000000000")
            addProperty("collectedAt", collectedAt)
            add("screen", JsonObject().apply {
                addProperty("width", display.width)
                addProperty("height", display.height)
                addProperty("rotation", display.rotation)
            })
            addProperty("packageName", built.rootPackage)
            if (built.windowTitle != null) addProperty("windowTitle", built.windowTitle)
            addProperty("keyboardVisible", built.keyboardVisible)
            addProperty("format", params.format)
            addProperty("truncated", built.truncatedByLimit)
            addProperty("nodeCount", 0)
        }

        val retainedById = LinkedHashMap<Int, SnapshotNode>()
        var truncated = built.truncatedByLimit
        var nextAssignedId = 1

        when (params.format) {
            "compact" -> {
                base.add("ui_schema", compactSchema())
                val elements = JsonArray()
                base.add("elements", elements)
                var currentBytes = utf8Bytes(base)
                val budget = INNER_RESULT_BUDGET_BYTES - 32
                for (root in built.roots) {
                    val comma = if (elements.size() > 0) 1 else 0
                    val result = encodeCompactNode(
                        node = root,
                        parentPkg = built.rootPackage,
                        remainingBytes = budget - currentBytes - comma,
                        retainedById = retainedById,
                        nextId = nextAssignedId,
                    )
                    nextAssignedId = result.nextId
                    if (result.truncated) truncated = true
                    val encoded = result.json ?: break
                    elements.add(encoded)
                    currentBytes += result.bytes + comma
                    if (result.truncated) break
                }
            }
            "json" -> {
                val elements = JsonArray()
                base.add("elements", elements)
                var currentBytes = utf8Bytes(base)
                val budget = INNER_RESULT_BUDGET_BYTES - 32
                for (root in built.roots) {
                    val comma = if (elements.size() > 0) 1 else 0
                    val result = encodeVerboseNode(
                        node = root,
                        remainingBytes = budget - currentBytes - comma,
                        retainedById = retainedById,
                        nextId = nextAssignedId,
                    )
                    nextAssignedId = result.nextId
                    if (result.truncated) truncated = true
                    val encoded = result.json ?: break
                    elements.add(encoded)
                    currentBytes += result.bytes + comma
                    if (result.truncated) break
                }
            }
            "text" -> {
                val sb = StringBuilder()
                val headerBytes = utf8Bytes(base.deepCopy().apply { addProperty("text", "") })
                val budget = INNER_RESULT_BUDGET_BYTES - 64
                val textState = TextBudgetState(
                    usedBytes = 0,
                    maxTextBytes = (budget - headerBytes).coerceAtLeast(0),
                    nextId = 1,
                    retainedById = retainedById,
                    stopped = false,
                )
                for (root in built.roots) {
                    appendTextNode(root, 0, sb, textState)
                    if (textState.stopped) {
                        truncated = true
                        break
                    }
                }
                base.addProperty("text", sb.toString())
            }
        }

        // Recycle any built nodes not retained into the cache.
        val retainedRefs = Collections.newSetFromMap(IdentityHashMap<UiNodeRef, Boolean>())
        for (n in retainedById.values) n.ref?.let { retainedRefs.add(it) }
        val recycled = Collections.newSetFromMap(IdentityHashMap<UiNodeRef, Boolean>())
        for (n in built.flatNodes) {
            val ref = n.ref ?: continue
            if (ref !in retainedRefs && recycled.add(ref)) safeRecycle(ref)
        }

        val snapshotId = cache.store(retainedById)
        base.addProperty("snapshotId", snapshotId)
        base.addProperty("truncated", truncated)
        base.addProperty("nodeCount", retainedById.size)
        return base
    }

    /** Formats a `ui.find` result strictly within [INNER_RESULT_BUDGET_BYTES] and caches matched nodes. */
    fun formatFindResult(
        built: BuiltSnapshot,
        selector: NodeSelector,
        limit: Int,
        collectedAt: Long,
        cache: SnapshotCache,
    ): JsonObject {
        val matches = JsonArray()
        val base = JsonObject().apply {
            addProperty("snapshotId", "00000000-0000-0000-0000-000000000000")
            addProperty("collectedAt", collectedAt)
            addProperty("count", 0)
            addProperty("totalScanned", built.totalScanned)
            addProperty("truncated", built.truncatedByLimit)
            add("matches", matches)
        }

        val retainedById = LinkedHashMap<Int, SnapshotNode>()
        var truncated = built.truncatedByLimit
        val budget = INNER_RESULT_BUDGET_BYTES - 32
        var currentBytes = utf8Bytes(base)
        var nextId = 1

        for (node in built.flatNodes) {
            if (!selector.matches(node)) continue
            if (retainedById.size >= limit) {
                truncated = true
                break
            }
            val assigned = nextId++
            node.id = assigned
            val summary = node.toVerboseJson(includeChildren = false)
            val added = summary.toString().toByteArray(StandardCharsets.UTF_8).size + (if (matches.size() > 0) 1 else 0)
            if (currentBytes + added > budget) {
                truncated = true
                break
            }
            matches.add(summary)
            retainedById[assigned] = node
            currentBytes += added
        }

        val retainedRefs = Collections.newSetFromMap(IdentityHashMap<UiNodeRef, Boolean>())
        for (n in retainedById.values) n.ref?.let { retainedRefs.add(it) }
        val recycled = Collections.newSetFromMap(IdentityHashMap<UiNodeRef, Boolean>())
        for (n in built.flatNodes) {
            val ref = n.ref ?: continue
            if (ref !in retainedRefs && recycled.add(ref)) safeRecycle(ref)
        }

        val snapshotId = cache.store(retainedById)
        base.addProperty("snapshotId", snapshotId)
        base.addProperty("count", retainedById.size)
        base.addProperty("truncated", truncated)
        return base
    }

    private data class EncodeResult(
        val json: JsonObject?,
        val bytes: Int,
        val nextId: Int,
        val truncated: Boolean,
    )

    private fun encodeCompactNode(
        node: SnapshotNode,
        parentPkg: String?,
        remainingBytes: Int,
        retainedById: MutableMap<Int, SnapshotNode>,
        nextId: Int,
    ): EncodeResult {
        if (remainingBytes < 24) return EncodeResult(null, 0, nextId, true)
        val myId = nextId
        node.id = myId
        val obj = node.toCompactJson(parentPkg, null)
        val shellBytes = obj.toString().toByteArray(StandardCharsets.UTF_8).size
        if (shellBytes > remainingBytes) return EncodeResult(null, 0, nextId, true)

        retainedById[myId] = node
        var curId = myId + 1
        var used = shellBytes
        var truncated = false
        val childrenArr = JsonArray()
        for (child in node.children) {
            val overhead = if (childrenArr.size() == 0) 7 else 1 // ,"c":[] or ,
            val childBudget = remainingBytes - used - overhead
            if (childBudget < 24) {
                truncated = true
                break
            }
            val sub = encodeCompactNode(
                node = child,
                parentPkg = node.packageName,
                remainingBytes = childBudget,
                retainedById = retainedById,
                nextId = curId,
            )
            curId = sub.nextId
            if (sub.truncated) truncated = true
            val encodedChild = sub.json ?: break
            childrenArr.add(encodedChild)
            used += overhead + sub.bytes
            if (sub.truncated) break
        }
        if (childrenArr.size() > 0) obj.add("c", childrenArr)
        return EncodeResult(obj, used, curId, truncated)
    }

    private fun encodeVerboseNode(
        node: SnapshotNode,
        remainingBytes: Int,
        retainedById: MutableMap<Int, SnapshotNode>,
        nextId: Int,
    ): EncodeResult {
        if (remainingBytes < 120) return EncodeResult(null, 0, nextId, true)
        val myId = nextId
        node.id = myId
        val obj = node.toVerboseJson(includeChildren = false)
        val childrenArr = JsonArray()
        obj.add("children", childrenArr)
        val baseBytes = obj.toString().toByteArray(StandardCharsets.UTF_8).size
        if (baseBytes > remainingBytes) return EncodeResult(null, 0, nextId, true)

        retainedById[myId] = node
        var curId = myId + 1
        var used = baseBytes
        var truncated = false
        for (child in node.children) {
            val comma = if (childrenArr.size() > 0) 1 else 0
            val childBudget = remainingBytes - used - comma
            if (childBudget < 120) {
                truncated = true
                break
            }
            val sub = encodeVerboseNode(
                node = child,
                remainingBytes = childBudget,
                retainedById = retainedById,
                nextId = curId,
            )
            curId = sub.nextId
            if (sub.truncated) truncated = true
            val encodedChild = sub.json ?: break
            childrenArr.add(encodedChild)
            used += comma + sub.bytes
            if (sub.truncated) break
        }
        return EncodeResult(obj, used, curId, truncated)
    }

    private class TextBudgetState(
        var usedBytes: Int,
        val maxTextBytes: Int,
        var nextId: Int,
        val retainedById: MutableMap<Int, SnapshotNode>,
        var stopped: Boolean,
    )

    private fun appendTextNode(
        node: SnapshotNode,
        indent: Int,
        out: StringBuilder,
        state: TextBudgetState,
    ) {
        if (state.stopped) return
        val myId = state.nextId
        node.id = myId
        val line = (if (out.isNotEmpty()) "\n" else "") + node.toTextLine(indent)
        val escapedBytes = JsonPrimitive(line).toString().toByteArray(StandardCharsets.UTF_8).size - 2
        if (state.usedBytes + escapedBytes > state.maxTextBytes) {
            state.stopped = true
            return
        }
        out.append(line)
        state.usedBytes += escapedBytes
        state.retainedById[myId] = node
        state.nextId = myId + 1
        for (child in node.children) {
            appendTextNode(child, indent + 1, out, state)
            if (state.stopped) break
        }
    }

    internal fun safeRecycle(ref: UiNodeRef) {
        try {
            ref.recycle()
        } catch (_: Exception) {
        }
    }
}
