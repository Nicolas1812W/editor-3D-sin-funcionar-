package com.example.engine

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.example.engine.core.PixelMath
import com.example.engine.core.RgbImage
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val TAG = "PhotoDecoder"

/** Upright, opaque, sRGB pixels of one photo plus the metadata the scan pipeline needs. */
class DecodedPhoto(
    val image: RgbImage,
    val fileName: String,
    val originalWidth: Int,
    val originalHeight: Int,
    val captureTimeMs: Long?,
)

/**
 * Robust multi-format decoder for gallery, camera, file-manager and cloud URIs.
 *
 * 1. ImageDecoder (Android 9+): JPEG, PNG, WEBP, HEIF/HEIC, AVIF, GIF, BMP, DNG. Applies EXIF
 *    rotation and converts wide-gamut photos to sRGB.
 * 2. BitmapFactory with subsampling plus manual EXIF rotation (Android 7-8 and formats ImageDecoder rejects).
 * 3. Copy to a temporary file first, for providers that only offer one-shot streams.
 */
class PhotoDecoder(private val context: Context) {

    fun decode(uri: Uri, maxDim: Int): DecodedPhoto? {
        val resolver = context.contentResolver
        val fileName = queryDisplayName(resolver, uri) ?: uri.lastPathSegment?.substringAfterLast('/') ?: "foto.jpg"
        val bitmapResult = decodeWithImageDecoder(resolver, uri, maxDim)
            ?: decodeWithBitmapFactory(resolver, uri, maxDim)
            ?: decodeViaTempFile(resolver, uri, maxDim)
            ?: return null
        val (bitmap, origW, origH) = bitmapResult
        return try {
            val image = bitmapToOpaqueRgb(bitmap)
            DecodedPhoto(
                image = image,
                fileName = fileName.take(200),
                originalWidth = max(origW, image.width),
                originalHeight = max(origH, image.height),
                captureTimeMs = readCaptureTime(resolver, uri)
            )
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo convertir la imagen $uri", e)
            null
        } finally {
            bitmap.recycle()
        }
    }

    private fun decodeWithImageDecoder(resolver: ContentResolver, uri: Uri, maxDim: Int): Triple<Bitmap, Int, Int>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return try {
            decodeSourceWithImageDecoder(ImageDecoder.createSource(resolver, uri), maxDim)
        } catch (e: Exception) {
            Log.d(TAG, "ImageDecoder no pudo leer $uri: ${e.message}")
            null
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "Memoria insuficiente con ImageDecoder para $uri")
            null
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.P)
    private fun decodeSourceWithImageDecoder(source: ImageDecoder.Source, maxDim: Int): Triple<Bitmap, Int, Int>? {
        var origW = 0
        var origH = 0
        val bmp = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            origW = info.size.width
            origH = info.size.height
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            try {
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            } catch (_: Exception) {
                // Some sources do not support color conversion; sRGB math below still works
            }
            if (origW > maxDim || origH > maxDim) {
                val ratio = min(maxDim.toFloat() / max(1, origW), maxDim.toFloat() / max(1, origH))
                decoder.setTargetSize(max(1, (origW * ratio).roundToInt()), max(1, (origH * ratio).roundToInt()))
            }
        }
        if (bmp.width <= 0 || bmp.height <= 0) {
            bmp.recycle()
            return null
        }
        return Triple(bmp, if (origW > 0) origW else bmp.width, if (origH > 0) origH else bmp.height)
    }

    private fun decodeWithBitmapFactory(resolver: ContentResolver, uri: Uri, maxDim: Int): Triple<Bitmap, Int, Int>? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } ?: return null
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val opts = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
            val orientation = resolver.openInputStream(uri)?.use { readExifOrientation(it) } ?: ExifInterface.ORIENTATION_NORMAL
            val upright = applyOrientationAndLimit(decoded, orientation, maxDim)
            val (ow, oh) = orientedSize(bounds.outWidth, bounds.outHeight, orientation)
            Triple(upright, ow, oh)
        } catch (e: Exception) {
            Log.d(TAG, "BitmapFactory no pudo leer $uri: ${e.message}")
            null
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "Memoria insuficiente con BitmapFactory para $uri")
            null
        }
    }

    private fun decodeViaTempFile(resolver: ContentResolver, uri: Uri, maxDim: Int): Triple<Bitmap, Int, Int>? {
        var temp: File? = null
        return try {
            temp = File.createTempFile("scan_img_", ".tmp", context.cacheDir)
            val copied = resolver.openInputStream(uri)?.use { input ->
                FileOutputStream(temp).use { output -> input.copyTo(output, 64 * 1024) }
                true
            } ?: false
            if (!copied || temp.length() == 0L) return null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    decodeSourceWithImageDecoder(ImageDecoder.createSource(temp), maxDim)?.let { return it }
                } catch (_: Exception) {
                    // fall through to BitmapFactory
                }
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(temp.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val opts = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeFile(temp.absolutePath, opts) ?: return null
            val orientation = try {
                ExifInterface(temp.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            } catch (_: Exception) {
                ExifInterface.ORIENTATION_NORMAL
            }
            val (ow, oh) = orientedSize(bounds.outWidth, bounds.outHeight, orientation)
            Triple(applyOrientationAndLimit(decoded, orientation, maxDim), ow, oh)
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo leer $uri desde copia temporal", e)
            null
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "Memoria insuficiente leyendo $uri")
            null
        } finally {
            temp?.delete()
        }
    }

    private fun readExifOrientation(stream: InputStream): Int = try {
        ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (_: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    }

    private fun orientedSize(w: Int, h: Int, orientation: Int): Pair<Int, Int> = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90,
        ExifInterface.ORIENTATION_ROTATE_270,
        ExifInterface.ORIENTATION_TRANSPOSE,
        ExifInterface.ORIENTATION_TRANSVERSE -> h to w
        else -> w to h
    }

    /** Rotates/mirrors according to EXIF and makes sure the longest side is at most [maxDim]. */
    private fun applyOrientationAndLimit(src: Bitmap, orientation: Int, maxDim: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f); matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f); matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
        }
        val longest = max(src.width, src.height)
        if (longest > maxDim) {
            val s = maxDim.toFloat() / longest
            matrix.postScale(s, s)
        }
        if (matrix.isIdentity) return src
        val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
        if (out !== src) src.recycle()
        return out
    }

    private fun calculateInSampleSize(width: Int, height: Int, maxDim: Int): Int {
        var sample = 1
        while (max(width, height) / (sample * 2) >= maxDim) sample *= 2
        return sample
    }

    private fun queryDisplayName(resolver: ContentResolver, uri: Uri): String? {
        if (uri.scheme == ContentResolver.SCHEME_FILE) return uri.lastPathSegment
        return try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    /** EXIF DateTimeOriginal first (survives sharing and the photo picker), then MediaStore DATE_TAKEN. */
    private fun readCaptureTime(resolver: ContentResolver, uri: Uri): Long? {
        val exifTime = try {
            resolver.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                parseExifDate(
                    exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) ?: exif.getAttribute(ExifInterface.TAG_DATETIME),
                    exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL)
                )
            }
        } catch (_: Exception) {
            null
        }
        if (exifTime != null) return exifTime
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return null
        return try {
            @Suppress("DEPRECATION")
            resolver.query(uri, arrayOf(MediaStore.Images.ImageColumns.DATE_TAKEN), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0).takeIf { it > 0L } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        fun parseExifDate(value: String?, subSec: String? = null): Long? {
            val clean = value?.trim()?.takeIf { it.length >= 19 && !it.startsWith("0000") } ?: return null
            return try {
                val fmt = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).apply { isLenient = false }
                val base = fmt.parse(clean.substring(0, 19))?.time ?: return null
                val millis = subSec?.trim()?.takeWhile { it.isDigit() }?.take(3)?.padEnd(3, '0')?.toIntOrNull() ?: 0
                base + millis
            } catch (_: ParseException) {
                null
            } catch (_: IndexOutOfBoundsException) {
                null
            }
        }

        /**
         * Reads the bitmap as non-premultiplied ARGB and flattens transparency over the app's dark
         * background so PNG cut-outs do not turn black or white unpredictably.
         */
        fun bitmapToOpaqueRgb(src: Bitmap): RgbImage {
            val bmp = if (src.config == Bitmap.Config.ARGB_8888) src else src.copy(Bitmap.Config.ARGB_8888, false)
            try {
                val w = bmp.width
                val h = bmp.height
                val pixels = IntArray(w * h)
                bmp.getPixels(pixels, 0, w, 0, 0, w, h)
                if (bmp.hasAlpha()) {
                    val bgR = 24
                    val bgG = 24
                    val bgB = 27
                    for (i in pixels.indices) {
                        val c = pixels[i]
                        val a = (c ushr 24) and 0xFF
                        if (a == 255) continue
                        val r = (PixelMath.red(c) * a + bgR * (255 - a)) / 255
                        val g = (PixelMath.green(c) * a + bgG * (255 - a)) / 255
                        val b = (PixelMath.blue(c) * a + bgB * (255 - a)) / 255
                        pixels[i] = PixelMath.argb(r, g, b)
                    }
                } else {
                    for (i in pixels.indices) pixels[i] = pixels[i] or (0xFF shl 24)
                }
                return RgbImage(w, h, pixels)
            } finally {
                if (bmp !== src) bmp.recycle()
            }
        }

        fun writeJpeg(image: RgbImage, file: File, quality: Int) {
            val bmp = Bitmap.createBitmap(image.pixels, 0, image.width, image.width, image.height, Bitmap.Config.ARGB_8888)
            try {
                file.parentFile?.mkdirs()
                FileOutputStream(file).use { out ->
                    if (!bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                        throw IllegalStateException("No se pudo codificar ${file.name}")
                    }
                }
            } finally {
                bmp.recycle()
            }
        }
    }
}
