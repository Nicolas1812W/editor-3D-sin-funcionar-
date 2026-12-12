package com.example.engine.core

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Compact appearance descriptor (version 2, 58 floats) used to decide whether consecutive photos
 * belong to the same room.
 *
 * Layout:
 *  - [0, 28)  color histogram: 12 soft hue bins x 2 saturation levels + 4 achromatic value bins (sums to 1)
 *  - [28, 44) 4x4 luminance layout, z-scored (zero mean / unit variance)
 *  - [44, 52) gradient orientation histogram over [0, PI), magnitude weighted (sums to 1)
 *  - [52, 58) dominant wall RGB and floor RGB in 0..1
 *
 * Legacy descriptors (25 floats, written by older versions of the app) have a different size and are
 * reported as non-comparable (similarity 0) so they never cause wrong zone merges.
 */
object VisualDescriptor {
    const val HUE_BINS = 12
    const val COLOR_BINS = HUE_BINS * 2 + 4
    const val LAYOUT_SIDE = 4
    const val LAYOUT_CELLS = LAYOUT_SIDE * LAYOUT_SIDE
    const val EDGE_BINS = 8
    const val SURFACE_DIMS = 6

    const val COLOR_OFFSET = 0
    const val LAYOUT_OFFSET = COLOR_OFFSET + COLOR_BINS
    const val EDGE_OFFSET = LAYOUT_OFFSET + LAYOUT_CELLS
    const val SURFACE_OFFSET = EDGE_OFFSET + EDGE_BINS
    const val SIZE = SURFACE_OFFSET + SURFACE_DIMS

    private const val ACHROMATIC_SAT = 0.18f
    private const val ACHROMATIC_VALUE = 0.12f
    private const val EDGE_MAG_MIN = 0.10f

    fun isComparable(v: FloatArray?): Boolean = v != null && v.size == SIZE

    /**
     * @param hue hue per pixel in degrees, [sat] and [value] in 0..1, [luma] in 0..1
     * @param gx horizontal Sobel response, [gy] vertical Sobel response, [mag] gradient magnitude
     */
    fun compute(
        width: Int,
        height: Int,
        hue: FloatArray,
        sat: FloatArray,
        value: FloatArray,
        luma: FloatArray,
        gx: FloatArray,
        gy: FloatArray,
        mag: FloatArray,
        wallRgb: IntArray,
        floorRgb: IntArray,
    ): FloatArray {
        val out = FloatArray(SIZE)
        val n = width * height

        // 1. Soft color histogram
        for (i in 0 until n) {
            val s = sat[i]
            val v = value[i]
            if (s < ACHROMATIC_SAT || v < ACHROMATIC_VALUE) {
                val bin = when {
                    v < 0.30f -> 0
                    v < 0.55f -> 1
                    v < 0.80f -> 2
                    else -> 3
                }
                out[COLOR_OFFSET + HUE_BINS * 2 + bin] += 1f
            } else {
                val level = if (s < 0.45f) 0 else 1
                val pos = hue[i] / 360f * HUE_BINS - 0.5f
                val base = floor(pos)
                val frac = pos - base
                val b0 = ((base.toInt() % HUE_BINS) + HUE_BINS) % HUE_BINS
                val b1 = (b0 + 1) % HUE_BINS
                out[COLOR_OFFSET + level * HUE_BINS + b0] += 1f - frac
                out[COLOR_OFFSET + level * HUE_BINS + b1] += frac
            }
        }
        normalizeSum(out, COLOR_OFFSET, COLOR_BINS)

        // 2. 4x4 luminance layout, z-scored so global exposure changes do not matter
        val cellSum = FloatArray(LAYOUT_CELLS)
        val cellCount = IntArray(LAYOUT_CELLS)
        for (y in 0 until height) {
            val cy = min(LAYOUT_SIDE - 1, y * LAYOUT_SIDE / height)
            val off = y * width
            for (x in 0 until width) {
                val cx = min(LAYOUT_SIDE - 1, x * LAYOUT_SIDE / width)
                val c = cy * LAYOUT_SIDE + cx
                cellSum[c] += luma[off + x]
                cellCount[c]++
            }
        }
        var mean = 0f
        for (c in 0 until LAYOUT_CELLS) {
            cellSum[c] /= max(1, cellCount[c])
            mean += cellSum[c]
        }
        mean /= LAYOUT_CELLS
        var variance = 0f
        for (c in 0 until LAYOUT_CELLS) {
            val d = cellSum[c] - mean
            variance += d * d
        }
        val std = sqrt(variance / LAYOUT_CELLS)
        if (std > 0.02f) {
            for (c in 0 until LAYOUT_CELLS) out[LAYOUT_OFFSET + c] = (cellSum[c] - mean) / std
        }

        // 3. Gradient orientation histogram (structure of the scene: tiles, furniture, perspective lines)
        var edgeWeight = 0f
        for (i in 0 until n) {
            val m = mag[i]
            if (m < EDGE_MAG_MIN) continue
            var theta = atan2(gy[i], gx[i])
            if (theta < 0f) theta += PI.toFloat()
            val bin = min(EDGE_BINS - 1, (theta / PI.toFloat() * EDGE_BINS).toInt())
            out[EDGE_OFFSET + bin] += m
            edgeWeight += m
        }
        if (edgeWeight <= 1e-6f) {
            for (b in 0 until EDGE_BINS) out[EDGE_OFFSET + b] = 1f / EDGE_BINS
        } else {
            normalizeSum(out, EDGE_OFFSET, EDGE_BINS)
        }

        // 4. Dominant surface colors
        out[SURFACE_OFFSET] = wallRgb[0] / 255f
        out[SURFACE_OFFSET + 1] = wallRgb[1] / 255f
        out[SURFACE_OFFSET + 2] = wallRgb[2] / 255f
        out[SURFACE_OFFSET + 3] = floorRgb[0] / 255f
        out[SURFACE_OFFSET + 4] = floorRgb[1] / 255f
        out[SURFACE_OFFSET + 5] = floorRgb[2] / 255f
        return out
    }

    /**
     * Appearance similarity in 0..1 (1 = identical). Returns 0 when either descriptor is legacy or malformed.
     */
    fun similarity(a: FloatArray?, b: FloatArray?): Float {
        if (!isComparable(a) || !isComparable(b)) return 0f
        a!!
        b!!
        var color = 0f
        for (i in COLOR_OFFSET until COLOR_OFFSET + COLOR_BINS) color += min(a[i], b[i])

        var corr = 0f
        for (i in LAYOUT_OFFSET until LAYOUT_OFFSET + LAYOUT_CELLS) corr += a[i] * b[i]
        corr = (corr / LAYOUT_CELLS).coerceIn(-1f, 1f)
        val layout = (corr + 1f) * 0.5f

        var edge = 0f
        for (i in EDGE_OFFSET until EDGE_OFFSET + EDGE_BINS) edge += min(a[i], b[i])

        val dWall = rgbDistance(a, b, SURFACE_OFFSET)
        val dFloor = rgbDistance(a, b, SURFACE_OFFSET + 3)
        val surface = 0.6f * exp(-(dWall / 0.16f) * (dWall / 0.16f)) +
            0.4f * exp(-(dFloor / 0.20f) * (dFloor / 0.20f))

        return (0.40f * color.coerceIn(0f, 1f) +
            0.15f * layout +
            0.15f * edge.coerceIn(0f, 1f) +
            0.30f * surface).coerceIn(0f, 1f)
    }

    private fun rgbDistance(a: FloatArray, b: FloatArray, offset: Int): Float {
        val dr = a[offset] - b[offset]
        val dg = a[offset + 1] - b[offset + 1]
        val db = a[offset + 2] - b[offset + 2]
        return sqrt((dr * dr + dg * dg + db * db) / 3f)
    }

    private fun normalizeSum(arr: FloatArray, offset: Int, count: Int) {
        var sum = 0f
        for (i in offset until offset + count) sum += arr[i]
        if (sum <= 1e-9f) return
        for (i in offset until offset + count) arr[i] /= sum
    }
}
