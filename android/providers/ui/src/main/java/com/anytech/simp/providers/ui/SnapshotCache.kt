package com.anytech.simp.providers.ui

import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID

internal class SnapshotRecord(
    val snapshotId: String,
    val nodesById: Map<Int, SnapshotNode>,
    private val extraRetainedRefs: List<UiNodeRef>,
) {
    fun recycleAll() {
        val seen = Collections.newSetFromMap(IdentityHashMap<UiNodeRef, Boolean>())
        for (node in nodesById.values) {
            val ref = node.ref ?: continue
            if (seen.add(ref)) safeRecycle(ref)
        }
        for (ref in extraRetainedRefs) {
            if (seen.add(ref)) safeRecycle(ref)
        }
    }

    private fun safeRecycle(ref: UiNodeRef) {
        try {
            ref.recycle()
        } catch (_: Exception) {
        }
    }
}

/**
 * Thread-safe bounded LRU cache retaining the last [maxSnapshots] UI snapshots so overlapping
 * or sequential `ui.tree` / `ui.find` -> `ui.tap` / `ui.type` / `ui.scroll` calls address the
 * exact intended node. Supports immediate invalidation with deferred recycling so revocations
 * on another thread never recycle an API 24-32 AccessibilityNodeInfo still in use by the UI worker.
 */
internal class SnapshotCache(private val maxSnapshots: Int = DEFAULT_MAX_SNAPSHOTS) {
    companion object {
        const val DEFAULT_MAX_SNAPSHOTS = 8
    }

    private val lock = Any()
    private val entries = LinkedHashMap<String, SnapshotRecord>(maxSnapshots * 2, 0.75f, true)
    private val pendingRecycle = ArrayList<SnapshotRecord>()

    fun store(
        nodesById: Map<Int, SnapshotNode>,
        extraRetainedRefs: List<UiNodeRef> = emptyList(),
        snapshotId: String = UUID.randomUUID().toString(),
    ): String {
        val evicted = ArrayList<SnapshotRecord>()
        synchronized(lock) {
            entries.remove(snapshotId)?.let { evicted.add(it) }
            entries[snapshotId] = SnapshotRecord(snapshotId, nodesById, extraRetainedRefs)
            val iterator = entries.entries.iterator()
            while (entries.size > maxSnapshots && iterator.hasNext()) {
                evicted.add(iterator.next().value)
                iterator.remove()
            }
        }
        for (record in evicted) record.recycleAll()
        return snapshotId
    }

    fun getNode(snapshotId: String, nodeId: Int): SnapshotNode? = synchronized(lock) {
        entries[snapshotId]?.nodesById?.get(nodeId)
    }

    fun size(): Int = synchronized(lock) { entries.size }

    /**
     * Immediately removes all active entries so subsequent [getNode] calls return `null`.
     * When [deferRecycle] is true, detached records are held in [pendingRecycle] until
     * [drainPending] is invoked by the worker thread; otherwise they are returned for
     * immediate recycling outside the caller's lock.
     */
    fun detachAll(deferRecycle: Boolean): List<SnapshotRecord> {
        synchronized(lock) {
            val drained = entries.values.toList()
            entries.clear()
            return if (deferRecycle) {
                pendingRecycle.addAll(drained)
                emptyList()
            } else {
                val all = ArrayList<SnapshotRecord>(pendingRecycle.size + drained.size)
                all.addAll(pendingRecycle)
                pendingRecycle.clear()
                all.addAll(drained)
                all
            }
        }
    }

    fun drainPending(): List<SnapshotRecord> {
        synchronized(lock) {
            if (pendingRecycle.isEmpty()) return emptyList()
            val drained = ArrayList(pendingRecycle)
            pendingRecycle.clear()
            return drained
        }
    }

    fun clear() {
        val toRecycle = detachAll(deferRecycle = false)
        for (record in toRecycle) record.recycleAll()
    }
}
