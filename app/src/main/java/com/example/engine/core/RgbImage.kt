package com.example.engine.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Plain ARGB_8888 pixel buffer with zero Android dependencies.
 *
 * The whole geometric analysis core works on this type so it runs identically on the device
 * (fed from an android.graphics.Bitmap) and inside plain JVM unit tests.
 */
class RgbImage(val width: Int, val height: Int, val pixels: IntArray) {

    init {
        require(width > 0 && height > 0) { "Dimensiones de imagen inválidas: ${width}x$height" }
        require(pixels.size >= width * height) { "Buffer de píxeles incompleto" }
    }

    /**
     * Area-averaging resample (box filter) to an exact target size. Downscaling averages every
     * source pixel that falls into the destination cell, so fine textures do not alias.
     */
    fun resized(targetW: Int, targetH: Int): RgbImage {
        require(targetW > 0 && targetH > 0)
        if (targetW == width && targetH == height) return this
        val out = IntArray(targetW * targetH)
        for (ty in 0 until targetH) {
            val sy0 = (ty.toLong() * height / targetH).toInt()
            val sy1 = max(sy0 + 1, ((ty + 1).toLong() * height / targetH).toInt()).coerceAtMost(height)
            for (tx in 0 until targetW) {
                val sx0 = (tx.toLong() * width / targetW).toInt()
                val sx1 = max(sx0 + 1, ((tx + 1).toLong() * width / targetW).toInt()).coerceAtMost(width)
                var r = 0L
                var g = 0L
                var b = 0L
                var n = 0
                for (sy in sy0 until sy1) {
                    val off = sy * width
                    for (sx in sx0 until sx1) {
                        val c = pixels[off + sx]
                        r += (c ushr 16) and 0xFF
                        g += (c ushr 8) and 0xFF
                        b += c and 0xFF
                        n++
                    }
                }
                val d = max(1, n)
                out[ty * targetW + tx] = PixelMath.argb((r / d).toInt(), (g / d).toInt(), (b / d).toInt())
            }
        }
        return RgbImage(targetW, targetH, out)
    }

    /** Returns a sub-rectangle copy. Bounds are clamped so callers can never crash on tiny images. */
    fun crop(x: Int, y: Int, w: Int, h: Int): RgbImage {
        val x0 = x.coerceIn(0, width - 1)
        val y0 = y.coerceIn(0, height - 1)
        val cw = w.coerceIn(1, width - x0)
        val ch = h.coerceIn(1, height - y0)
        val out = IntArray(cw * ch)
        for (row in 0 until ch) {
            System.arraycopy(pixels, (y0 + row) * width + x0, out, row * cw, cw)
        }
        return RgbImage(cw, ch, out)
    }

    companion object {
        /** Scales so the longest side is at most [maxDim], keeping the aspect ratio. */
        fun fitWithin(src: RgbImage, maxDim: Int): RgbImage {
            if (src.width <= maxDim && src.height <= maxDim) return src
            val ratio = min(maxDim.toFloat() / src.width, maxDim.toFloat() / src.height)
            return src.resized(
                max(1, (src.width * ratio).roundToInt()),
                max(1, (src.height * ratio).roundToInt())
            )
        }
    }
}

/** Color helpers equivalent to android.graphics.Color but usable on any JVM. */
object PixelMath {
    fun red(c: Int): Int = (c ushr 16) and 0xFF
    fun green(c: Int): Int = (c ushr 8) and 0xFF
    fun blue(c: Int): Int = c and 0xFF

    fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    /** Luma in 0..1 (Rec.601 weights). */
    fun luma(c: Int): Float = (0.299f * red(c) + 0.587f * green(c) + 0.114f * blue(c)) / 255f

    /**
     * RGB (0..255) to HSV with hue in [0, 360), saturation and value in [0, 1].
     * Same convention as android.graphics.Color.RGBToHSV.
     */
    fun rgbToHsv(r: Int, g: Int, b: Int, out: FloatArray) {
        val rf = r / 255f
        val gf = g / 255f
        val bf = b / 255f
        val maxC = max(rf, max(gf, bf))
        val minC = min(rf, min(gf, bf))
        val delta = maxC - minC
        var h = 0f
        if (delta > 1e-6f) {
            h = when (maxC) {
                rf -> 60f * (((gf - bf) / delta) % 6f)
                gf -> 60f * (((bf - rf) / delta) + 2f)
                else -> 60f * (((rf - gf) / delta) + 4f)
            }
            if (h < 0f) h += 360f
            if (h >= 360f) h -= 360f
        }
        out[0] = h
        out[1] = if (maxC <= 1e-6f) 0f else delta / maxC
        out[2] = maxC
    }

    fun hex(r: Int, g: Int, b: Int): String {
        val v = (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
        return "#" + v.toString(16).uppercase().padStart(6, '0')
    }
}
