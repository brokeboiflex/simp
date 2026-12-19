package com.anytech.simp.providers.ui.vendor

/**
 * Axis-aligned integer screen rectangle used by [OcclusionCalculator] and UI snapshots.
 * Uses [Long] area calculation to avoid 32-bit overflow on large virtual display bounds.
 */
data class IntBox(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val area: Long get() = width.toLong() * height.toLong()
    val centerX: Int get() = left + width / 2
    val centerY: Int get() = top + height / 2

    fun intersects(other: IntBox): Boolean =
        left < other.right && right > other.left && top < other.bottom && bottom > other.top

    fun clipTo(bounds: IntBox): IntBox? {
        val l = maxOf(left, bounds.left)
        val t = maxOf(top, bounds.top)
        val r = minOf(right, bounds.right)
        val b = minOf(bottom, bounds.bottom)
        return if (r > l && b > t) IntBox(l, t, r, b) else null
    }
}

/**
 * Pure geometry: how much of a box remains visible after higher-z occluder boxes are
 * drawn over it. Uses iterative rectangle subtraction so overlapping occluders are
 * counted once (no double-subtraction). Framework-free and JVM-unit-testable.
 *
 * Adapted from 8crsk/openclaw-android (MIT, commit 5ef37c882ad9b0831220856df0c942e2db93fd61).
 */
object OcclusionCalculator {

    /** @return visible fraction in [0, 1]; 0 for a zero-area box. */
    fun visibleFraction(box: IntBox, occluders: List<IntBox>): Float {
        val totalArea = box.area
        if (totalArea <= 0L) return 0f
        val relevant = occluders.filter { it.area > 0L && it.intersects(box) }
        if (relevant.isEmpty()) return 1f
        val visibleArea = subtractAll(box, relevant).sumOf { it.area }
        return (visibleArea.toDouble() / totalArea.toDouble()).toFloat().coerceIn(0f, 1f)
    }

    /** Returns the disjoint visible pieces of [box] remaining after subtracting [occluders]. */
    fun remainingRects(box: IntBox, occluders: List<IntBox>): List<IntBox> {
        if (box.area <= 0L) return emptyList()
        val relevant = occluders.filter { it.area > 0L && it.intersects(box) }
        if (relevant.isEmpty()) return listOf(box)
        return subtractAll(box, relevant)
    }

    /** True when pixel `(x, y)` lies inside half-open screen rectangle `[left, right) x [top, bottom)`. */
    fun containsPoint(box: IntBox, x: Int, y: Int): Boolean =
        box.area > 0L && x in box.left until box.right && y in box.top until box.bottom

    /**
     * Exact Liang-Barsky intersection test between line segment `(x1, y1) -> (x2, y2)` and
     * integer pixel rectangle `[left, right - 1] x [top, bottom - 1]`. Zero sampling gaps.
     */
    fun segmentIntersects(box: IntBox, x1: Int, y1: Int, x2: Int, y2: Int): Boolean {
        if (box.area <= 0L) return false
        if (x1 == x2 && y1 == y2) return containsPoint(box, x1, y1)
        val minX = box.left.toDouble()
        val maxX = (box.right - 1).toDouble()
        val minY = box.top.toDouble()
        val maxY = (box.bottom - 1).toDouble()
        val dx = (x2 - x1).toDouble()
        val dy = (y2 - y1).toDouble()

        var t0 = 0.0
        var t1 = 1.0
        val p = doubleArrayOf(-dx, dx, -dy, dy)
        val q = doubleArrayOf(x1 - minX, maxX - x1, y1 - minY, maxY - y1)
        for (i in 0 until 4) {
            if (p[i] == 0.0) {
                if (q[i] < 0.0) return false
            } else {
                val r = q[i] / p[i]
                if (p[i] < 0.0) {
                    if (r > t1) return false
                    if (r > t0) t0 = r
                } else {
                    if (r < t0) return false
                    if (r < t1) t1 = r
                }
            }
        }
        return t0 <= t1
    }

    /** Subtract every occluder from [box], returning disjoint visible remainder rectangles. */
    private fun subtractAll(box: IntBox, occluders: List<IntBox>): List<IntBox> {
        var pieces = listOf(box)
        for (occ in occluders) {
            pieces = pieces.flatMap { subtract(it, occ) }
            if (pieces.isEmpty()) break
        }
        return pieces
    }

    /** Subtract one occluder from one box -> up to 4 non-overlapping remainder boxes. */
    private fun subtract(box: IntBox, occ: IntBox): List<IntBox> {
        if (!box.intersects(occ)) return listOf(box)
        val ix1 = maxOf(box.left, occ.left)
        val iy1 = maxOf(box.top, occ.top)
        val ix2 = minOf(box.right, occ.right)
        val iy2 = minOf(box.bottom, occ.bottom)
        val out = ArrayList<IntBox>(4)
        if (box.top < iy1) out.add(IntBox(box.left, box.top, box.right, iy1))
        if (iy2 < box.bottom) out.add(IntBox(box.left, iy2, box.right, box.bottom))
        if (box.left < ix1) out.add(IntBox(box.left, iy1, ix1, iy2))
        if (ix2 < box.right) out.add(IntBox(ix2, iy1, box.right, iy2))
        return out.filter { it.area > 0L }
    }
}
