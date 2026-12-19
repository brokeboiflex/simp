package com.anytech.simp.providers.ui

import kotlin.math.max
import kotlin.math.roundToInt

/** Result of deterministic dimension/quality stepping to satisfy a screenshot byte cap. */
internal data class EncodedScreenshot(
    val bytes: ByteArray,
    val width: Int,
    val height: Int,
    val quality: Int,
)

/** Pure JVM-testable screenshot sizing and quality step-down engine. */
internal object ScreenshotEncoder {
    private const val MIN_DIMENSION = 160
    private const val MIN_QUALITY = 10
    private const val DIMENSION_STEP_FACTOR = 0.8

    fun scaledDimensions(origWidth: Int, origHeight: Int, maxDimension: Int): Pair<Int, Int> {
        val longEdge = max(origWidth, origHeight)
        if (longEdge <= maxDimension || longEdge <= 0) return origWidth.coerceAtLeast(1) to origHeight.coerceAtLeast(1)
        val scale = maxDimension.toDouble() / longEdge.toDouble()
        val w = (origWidth * scale).roundToInt().coerceAtLeast(1)
        val h = (origHeight * scale).roundToInt().coerceAtLeast(1)
        return w to h
    }

    /** Steps long edge down by 0.8x until reaching [MIN_DIMENSION] (never upscales). */
    fun dimensionLadder(origWidth: Int, origHeight: Int, maxDimension: Int): List<Pair<Int, Int>> {
        val longEdge = max(origWidth, origHeight).coerceAtLeast(1)
        val startLong = minOf(maxDimension, longEdge).coerceAtLeast(1)
        val minLong = minOf(MIN_DIMENSION, startLong)
        val out = ArrayList<Pair<Int, Int>>()
        var currentLong = startLong
        while (true) {
            val dims = scaledDimensions(origWidth, origHeight, currentLong)
            if (out.isEmpty() || out.last() != dims) out.add(dims)
            if (currentLong <= minLong) break
            val next = (currentLong * DIMENSION_STEP_FACTOR).toInt().coerceAtLeast(minLong)
            if (next >= currentLong) {
                if (minLong < currentLong) {
                    val minDims = scaledDimensions(origWidth, origHeight, minLong)
                    if (out.last() != minDims) out.add(minDims)
                }
                break
            }
            currentLong = next
        }
        return out
    }

    fun qualityLadder(initialQuality: Int): List<Int> {
        val clamped = initialQuality.coerceIn(MIN_QUALITY, 95)
        val candidates = listOf(clamped, clamped - 15, clamped - 30, 35, 25, 15, MIN_QUALITY)
        val out = ArrayList<Int>(candidates.size)
        for (q in candidates) {
            val bounded = q.coerceIn(MIN_QUALITY, clamped)
            if (out.isEmpty() || out.last() > bounded) out.add(bounded)
        }
        return out
    }

    /**
     * Scales once per `(width, height)` step via [prepareScaled], tries qualities descending via
     * [compress], and always releases the scaled surface via [releaseScaled] in `finally`.
     */
    fun <T> encodeToBudget(
        origWidth: Int,
        origHeight: Int,
        maxDimension: Int,
        initialQuality: Int,
        maxBytes: Int,
        isAborted: () -> Boolean = { false },
        prepareScaled: (width: Int, height: Int) -> T?,
        compress: (scaled: T, quality: Int) -> ByteArray?,
        releaseScaled: (scaled: T) -> Unit = {},
    ): EncodedScreenshot? {
        val dims = dimensionLadder(origWidth, origHeight, maxDimension)
        val qualities = qualityLadder(initialQuality)
        for ((w, h) in dims) {
            if (isAborted()) return null
            val scaled = prepareScaled(w, h) ?: continue
            try {
                for (q in qualities) {
                    if (isAborted()) return null
                    val bytes = compress(scaled, q) ?: continue
                    if (bytes.size <= maxBytes) {
                        return EncodedScreenshot(bytes, w, h, q)
                    }
                }
            } finally {
                releaseScaled(scaled)
            }
        }
        return null
    }
}
