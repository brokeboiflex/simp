package com.anytech.simp.providers.ui

import com.anytech.simp.providers.ui.vendor.IntBox
import com.anytech.simp.providers.ui.vendor.OcclusionCalculator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OcclusionCalculatorTest {
    private val box = IntBox(0, 0, 100, 100)

    @Test fun noOccludersFullyVisible() {
        assertEquals(1f, OcclusionCalculator.visibleFraction(box, emptyList()), 0.0001f)
    }

    @Test fun fullyCoveredIsZero() {
        assertEquals(0f, OcclusionCalculator.visibleFraction(box, listOf(IntBox(-10, -10, 110, 110))), 0.0001f)
    }

    @Test fun halfCoveredIsHalf() {
        assertEquals(0.5f, OcclusionCalculator.visibleFraction(box, listOf(IntBox(0, 50, 100, 100))), 0.0001f)
    }

    @Test fun overlappingOccludersCountedOnce() {
        val occ = listOf(IntBox(0, 0, 100, 50), IntBox(0, 0, 60, 50))
        assertEquals(0.5f, OcclusionCalculator.visibleFraction(box, occ), 0.0001f)
    }

    @Test fun zeroAreaBoxAndOccluderHandledCleanly() {
        assertEquals(0f, OcclusionCalculator.visibleFraction(IntBox(5, 5, 5, 5), emptyList()), 0.0001f)
        assertEquals(1f, OcclusionCalculator.visibleFraction(box, listOf(IntBox(10, 10, 10, 90))), 0.0001f)
    }

    @Test fun largeCoordinatesDoNotOverflowLongArea() {
        val huge = IntBox(0, 0, 100_000, 100_000)
        val half = IntBox(0, 0, 50_000, 100_000)
        assertEquals(0.5f, OcclusionCalculator.visibleFraction(huge, listOf(half)), 0.0001f)
    }

    @Test fun remainingRectsAndExactSegmentIntersection() {
        val pieces = OcclusionCalculator.remainingRects(box, listOf(IntBox(0, 0, 100, 40)))
        assertEquals(listOf(IntBox(0, 40, 100, 100)), pieces)

        val thin = IntBox(500, 500, 505, 505)
        assertTrue(OcclusionCalculator.containsPoint(thin, 500, 500))
        assertFalse(OcclusionCalculator.containsPoint(thin, 505, 500))
        // Diagonal clipping just the corner (500, 500).
        assertTrue(OcclusionCalculator.segmentIntersects(thin, 495, 505, 505, 495))
        // Diagonal grazing just outside top-left corner.
        assertFalse(OcclusionCalculator.segmentIntersects(thin, 490, 500, 500, 490))
        // Zero-length segment.
        assertTrue(OcclusionCalculator.segmentIntersects(thin, 502, 502, 502, 502))
        assertFalse(OcclusionCalculator.segmentIntersects(thin, 499, 502, 499, 502))
    }
}
