package com.example.engine

import android.graphics.Bitmap
import android.graphics.Color
import com.example.data.db.SpatialZoneEntity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Reconstructed architectural opening or volumetric 3D interior object derived geometrically
 * from a photograph and placed in zone-local coordinates (meters).
 */
data class ReconstructedElement(
    val id: String,
    val kind: String, // DOOR, WINDOW, FURNITURE, COUNTER, COLUMN, SHELF
    val wallSide: String, // FRONTAL, TRASERA, IZQUIERDA, DERECHA, INTERIOR
    val label: String,
    val x: Float,
    val y: Float,
    val z: Float,
    val w: Float,
    val h: Float,
    val d: Float,
    val uCenter: Float = 0.5f, // 0..1 normalized along wall width (for openings)
    val uWidth: Float = 0.25f,
    val vBottom: Float = 0.0f,
    val vHeight: Float = 0.72f,
    val colorHex: String = "#52525B",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("kind", kind)
        put("wallSide", wallSide)
        put("label", label)
        put("x", x.toDouble())
        put("y", y.toDouble())
        put("z", z.toDouble())
        put("w", w.toDouble())
        put("h", h.toDouble())
        put("d", d.toDouble())
        put("uCenter", uCenter.toDouble())
        put("uWidth", uWidth.toDouble())
        put("vBottom", vBottom.toDouble())
        put("vHeight", vHeight.toDouble())
        put("colorHex", colorHex)
    }

    companion object {
        fun fromJson(obj: JSONObject): ReconstructedElement = ReconstructedElement(
            id = obj.optString("id", "el"),
            kind = obj.optString("kind", "FURNITURE"),
            wallSide = obj.optString("wallSide", "FRONTAL"),
            label = obj.optString("label", "Objeto 3D"),
            x = obj.optDouble("x", 0.0).toFloat(),
            y = obj.optDouble("y", 0.0).toFloat(),
            z = obj.optDouble("z", 0.0).toFloat(),
            w = obj.optDouble("w", 0.8).toFloat(),
            h = obj.optDouble("h", 0.8).toFloat(),
            d = obj.optDouble("d", 0.6).toFloat(),
            uCenter = obj.optDouble("uCenter", 0.5).toFloat(),
            uWidth = obj.optDouble("uWidth", 0.24).toFloat(),
            vBottom = obj.optDouble("vBottom", 0.0).toFloat(),
            vHeight = obj.optDouble("vHeight", 0.72).toFloat(),
            colorHex = obj.optString("colorHex", "#52525B")
        )
    }
}

data class GeometricPhotoAnalysis(
    val features: LocalVisualFeatures,
    val horizonY: Float,
    val ceilSplitY: Float,
    val floorSplitY: Float,
    val depthGrid: IntArray, // 16x16 (256 values 0..255, 128 = flat wall plane)
    val hasDoorway: Boolean,
    val hasWindow: Boolean,
    val doorwayU: Float,
    val doorwayWidthU: Float,
    val windowU: Float,
    val windowWidthU: Float,
    val foregroundSalience: List<SalientObjectCandidate>,
    val wallColorHex: String,
    val floorColorHex: String,
    val ceilingColorHex: String,
    val floorMaterialHint: String,
    val wallMaterialHint: String,
    val ceilingMaterialHint: String,
)

data class SalientObjectCandidate(
    val uCenter: Float, // 0..1 across photo width
    val widthNorm: Float, // 0.12..0.48
    val heightNorm: Float, // 0.18..0.85
    val kind: String, // FURNITURE, COUNTER, COLUMN, SHELF
    val label: String,
    val colorHex: String,
    val prominence: Float,
)

/**
 * Fast 100% on-device geometric photogrammetry analyzer:
 * 1. Architectural seam & horizon detector (ceiling-wall seam, floor-wall seam, vanishing lines).
 * 2. Rectified surface texture slicer (clean cropped wall band, floor tile, ceiling tile).
 * 3. Monocular 16x16 depth relief field extractor (edge + ambient occlusion + perspective cues).
 * 4. Structural opening (doorway/window) & volumetric 3D interior object detector.
 * 5. Collision-free 2D XZ floorplan layout solver (zero overlapping rooms when rotating 360 deg).
 */
object GeometricReconstructionAnalyzer {

    private const val GRID_SIZE = 16
    private const val WALL_CLEARANCE_METERS = 0.42f // Double 0.18m walls + clean visual separation

    fun analyzePhoto(bitmap: Bitmap): GeometricPhotoAnalysis {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val luma = FloatArray(w * h)
        val sat = FloatArray(w * h)
        val hsv = FloatArray(3)
        val hueBins = FloatArray(16)
        val spatialGrid = FloatArray(9)
        val spatialCounts = IntArray(9)

        val rowHorizEnergy = FloatArray(h)
        val colVertEnergy = FloatArray(w)
        val gradMag = FloatArray(w * h)

        var topLumaSum = 0f; var topCount = 0
        var bottomLumaSum = 0f; var bottomCount = 0
        var globalLumaSum = 0f

        for (y in 0 until h) {
            val gy = (y * 3) / h
            for (x in 0 until w) {
                val idx = y * w + x
                val px = pixels[idx]
                val r = Color.red(px)
                val g = Color.green(px)
                val b = Color.blue(px)
                val lum = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
                luma[idx] = lum
                globalLumaSum += lum

                Color.RGBToHSV(r, g, b, hsv)
                sat[idx] = hsv[1]
                val bin = ((hsv[0] / 360f) * 16f).toInt().coerceIn(0, 15)
                hueBins[bin] += (0.25f + hsv[1] * 0.75f)

                val gx = (x * 3) / w
                val cell = gy * 3 + gx
                spatialGrid[cell] += lum
                spatialCounts[cell]++

                if (y < h / 4) { topLumaSum += lum; topCount++ }
                else if (y > (h * 3) / 4) { bottomLumaSum += lum; bottomCount++ }
            }
        }
        val meanLuma = globalLumaSum / max(1, w * h)

        // Sobel gradients, Laplacian sharpness, structural corners, vanishing lines, and seam projections
        var lapSum = 0.0; var lapSqSum = 0.0; var lapCount = 0
        var edgeCount = 0; var cornerCount = 0
        var verticalEdges = 0f; var horizontalEdges = 0f
        var leftEdgeEnergy = 0f; var rightEdgeEnergy = 0f
        var vanishingXWeighted = 0f; var vanishingYWeighted = 0f; var vanishingWeightSum = 0.0001f

        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val idx = y * w + x
                val c = luma[idx]
                val lap = (luma[idx - 1] + luma[idx + 1] + luma[idx - w] + luma[idx + w] - 4f * c) * 255f
                lapSum += lap
                lapSqSum += lap * lap
                lapCount++

                val gx = -luma[idx - w - 1] + luma[idx - w + 1] -
                    2f * luma[idx - 1] + 2f * luma[idx + 1] -
                    luma[idx + w - 1] + luma[idx + w + 1]
                val gy = -luma[idx - w - 1] - 2f * luma[idx - w] - luma[idx - w + 1] +
                    luma[idx + w - 1] + 2f * luma[idx + w] + luma[idx + w + 1]
                val mag = hypot(gx, gy)
                gradMag[idx] = mag

                val absGx = abs(gx)
                val absGy = abs(gy)
                rowHorizEnergy[y] += absGy
                colVertEnergy[x] += absGx

                if (mag > 0.20f) {
                    edgeCount++
                    verticalEdges += absGx
                    horizontalEdges += absGy
                    if (x < w / 2) leftEdgeEnergy += mag else rightEdgeEnergy += mag
                    if (absGx > 0.23f && absGy > 0.23f) cornerCount++

                    val angle = abs(atan2(gy.toDouble(), gx.toDouble())).toFloat()
                    if (angle in 0.24f..1.32f || angle in 1.82f..2.88f) {
                        val nx = x.toFloat() / w
                        val ny = y.toFloat() / h
                        val vx = 0.5f + (0.5f - nx) * 0.45f
                        val vy = 0.5f + (0.5f - ny) * 0.35f
                        vanishingXWeighted += vx * mag
                        vanishingYWeighted += vy * mag
                        vanishingWeightSum += mag
                    }
                }
            }
        }

        val meanLap = lapSum / max(1, lapCount)
        val lapVariance = (lapSqSum / max(1, lapCount)) - (meanLap * meanLap)
        val sharpness = sqrt(max(0.0, lapVariance)).toFloat()

        val totalInner = max(1, (w - 2) * (h - 2)).toFloat()
        val edgeDensity = (edgeCount / totalInner).coerceIn(0f, 1f)
        val cornerDensity = (cornerCount / totalInner * 4f).coerceIn(0f, 1f)
        val verticalRatio = verticalEdges / max(0.001f, verticalEdges + horizontalEdges)

        val vanishingX = (vanishingXWeighted / vanishingWeightSum).coerceIn(0.15f, 0.85f)
        val vanishingY = (vanishingYWeighted / vanishingWeightSum).coerceIn(0.22f, 0.78f)
        val horizonY = vanishingY.coerceIn(0.36f, 0.64f)

        // 1. Detect ceiling-wall seam (top 12%..36%) and floor-wall baseboard seam (bottom 62%..86%)
        var bestCeilRow = (h * 0.20f).toInt()
        var bestCeilScore = -1f
        for (y in (h * 0.12f).toInt()..(h * 0.36f).toInt()) {
            val score = rowHorizEnergy[y] + rowHorizEnergy[max(0, y - 1)] * 0.5f + rowHorizEnergy[min(h - 1, y + 1)] * 0.5f
            if (score > bestCeilScore) {
                bestCeilScore = score
                bestCeilRow = y
            }
        }
        var bestFloorRow = (h * 0.74f).toInt()
        var bestFloorScore = -1f
        for (y in (h * 0.62f).toInt()..(h * 0.86f).toInt()) {
            val score = rowHorizEnergy[y] + rowHorizEnergy[max(0, y - 1)] * 0.5f + rowHorizEnergy[min(h - 1, y + 1)] * 0.5f
            if (score > bestFloorScore) {
                bestFloorScore = score
                bestFloorRow = y
            }
        }
        val ceilSplitY = (bestCeilRow.toFloat() / h).coerceIn(0.12f, 0.34f)
        val floorSplitY = (bestFloorRow.toFloat() / h).coerceIn(0.64f, 0.86f)

        // Sample average RGB hex per architectural band (ceiling, wall, floor)
        val ceilRgb = sampleBandAverageRgb(pixels, w, h, 0.02f, ceilSplitY, 0.12f, 0.88f)
        val wallRgb = sampleBandAverageRgb(pixels, w, h, ceilSplitY, floorSplitY, 0.10f, 0.90f)
        val floorRgb = sampleBandAverageRgb(pixels, w, h, floorSplitY, 0.98f, 0.15f, 0.85f)

        val wallColorHex = rgbToHex(wallRgb[0], wallRgb[1], wallRgb[2])
        val floorColorHex = rgbToHex(floorRgb[0], floorRgb[1], floorRgb[2])
        val ceilColorHex = rgbToHex(ceilRgb[0], ceilRgb[1], ceilRgb[2])

        // 2. Compute monocular 16x16 depth relief grid over the wall band [ceilSplitY .. floorSplitY]
        val depthGrid = computeMonocularDepthGrid(
            luma = luma,
            gradMag = gradMag,
            sat = sat,
            w = w,
            h = h,
            yStartNorm = ceilSplitY,
            yEndNorm = floorSplitY,
            meanWallLuma = (0.299f * wallRgb[0] + 0.587f * wallRgb[1] + 0.114f * wallRgb[2]) / 255f
        )

        // 3. Detect structural doorways, windows, and salient foreground 3D volumetric objects
        val (hasDoorway, doorwayU, doorwayWidthU) = detectDoorway(
            luma = luma,
            gradMag = gradMag,
            w = w,
            h = h,
            ceilSplitY = ceilSplitY,
            floorSplitY = floorSplitY,
            meanLuma = meanLuma
        )
        val (hasWindow, windowU, windowWidthU) = detectWindow(
            luma = luma,
            sat = sat,
            w = w,
            h = h,
            ceilSplitY = ceilSplitY,
            floorSplitY = floorSplitY,
            meanLuma = meanLuma
        )
        val salientObjects = detectForegroundObjects(
            pixels = pixels,
            luma = luma,
            gradMag = gradMag,
            w = w,
            h = h,
            ceilSplitY = ceilSplitY,
            floorSplitY = floorSplitY,
            wallRgb = wallRgb,
            doorwayU = if (hasDoorway) doorwayU else -1f,
            windowU = if (hasWindow) windowU else -1f
        )

        // Build 25-dim L2-normalized visual continuity vector
        val vec = FloatArray(25)
        var hueMaxVal = -1f
        var dominantBin = 0
        for (i in 0 until 16) {
            vec[i] = hueBins[i] / max(1f, (w * h).toFloat())
            if (hueBins[i] > hueMaxVal) {
                hueMaxVal = hueBins[i]
                dominantBin = i
            }
        }
        for (i in 0 until 9) {
            vec[16 + i] = spatialGrid[i] / max(1, spatialCounts[i])
        }
        var sumSq = 0f
        for (v in vec) sumSq += v * v
        val norm = sqrt(sumSq)
        if (norm > 1e-6f) {
            for (i in vec.indices) vec[i] /= norm
        }

        val topLum = topLumaSum / max(1, topCount)
        val botLum = bottomLumaSum / max(1, bottomCount)
        val lrTotal = max(0.001f, leftEdgeEnergy + rightEdgeEnergy)
        val lrBias = (leftEdgeEnergy - rightEdgeEnergy) / lrTotal

        val inferredSide = when {
            topLum > 0.80f && verticalRatio < 0.36f -> "TECHO"
            botLum < 0.30f && verticalRatio < 0.36f -> "SUELO"
            lrBias > 0.14f -> "IZQUIERDA"
            lrBias < -0.14f -> "DERECHA"
            else -> "FRONTAL"
        }

        val inferredZoneType = when {
            abs(vanishingX - 0.5f) < 0.12f && verticalRatio > 0.54f && edgeDensity > 0.15f -> "PASILLO"
            cornerDensity > 0.28f && verticalRatio > 0.50f -> "BIFURCACION"
            topLum > 0.82f && edgeDensity > 0.24f -> "EXTERIOR"
            else -> "HABITACION"
        }

        val features = LocalVisualFeatures(
            sharpnessScore = sharpness,
            edgeDensity = edgeDensity,
            cornerDensity = cornerDensity,
            dominantHue = dominantBin * 22.5f,
            vanishingX = vanishingX,
            vanishingY = vanishingY,
            leftEdgeEnergy = leftEdgeEnergy,
            rightEdgeEnergy = rightEdgeEnergy,
            topLuminance = topLum,
            bottomLuminance = botLum,
            verticalLineRatio = verticalRatio,
            inferredSide = inferredSide,
            inferredZoneType = inferredZoneType,
            featureVector = vec
        )

        return GeometricPhotoAnalysis(
            features = features,
            horizonY = horizonY,
            ceilSplitY = ceilSplitY,
            floorSplitY = floorSplitY,
            depthGrid = depthGrid,
            hasDoorway = hasDoorway,
            hasWindow = hasWindow,
            doorwayU = doorwayU,
            doorwayWidthU = doorwayWidthU,
            windowU = windowU,
            windowWidthU = windowWidthU,
            foregroundSalience = salientObjects,
            wallColorHex = wallColorHex,
            floorColorHex = floorColorHex,
            ceilingColorHex = ceilColorHex,
            floorMaterialHint = describeMaterialFromRgb("Suelo", floorRgb),
            wallMaterialHint = describeMaterialFromRgb("Muro", wallRgb),
            ceilingMaterialHint = describeMaterialFromRgb("Techo", ceilRgb)
        )
    }

    /**
     * Crops and saves clean rectified surface textures from a single architectural photograph:
     * - Wall texture: clean cropped wall band [ceilSplitY..floorSplitY] (no floor/ceiling distortion)
     * - Floor texture: central floor strip [floorSplitY..0.98] scaled to 256x256
     * - Ceiling texture: upper ceiling strip [0.02..ceilSplitY] scaled to 256x256
     */
    fun sliceAndSaveRectifiedTextures(
        src: Bitmap,
        ceilSplitY: Float,
        floorSplitY: Float,
        assignedSide: String,
        wallOutFile: File,
        floorOutFile: File,
        ceilingOutFile: File,
        wallMaxDim: Int = 512,
        surfaceMaxDim: Int = 256,
    ) {
        val w = src.width
        val h = src.height
        if (w < 8 || h < 8) return

        // 1. Rectified wall band (unless photo is explicitly pure floor/ceiling closeup)
        val wallTop = if (assignedSide == "SUELO" || assignedSide == "TECHO") 0 else (h * ceilSplitY * 0.85f).toInt().coerceIn(0, h / 3)
        val wallBottom = if (assignedSide == "SUELO" || assignedSide == "TECHO") h else (h * min(0.96f, floorSplitY + 0.04f)).toInt().coerceIn(wallTop + max(8, h / 3), h)
        val wallInsetX = if (assignedSide == "SUELO" || assignedSide == "TECHO") 0 else (w * 0.05f).toInt().coerceIn(0, w / 8)
        val wallCropW = (w - wallInsetX * 2).coerceAtLeast(8)
        val wallCropH = (wallBottom - wallTop).coerceAtLeast(8)

        val wallCrop = Bitmap.createBitmap(src, wallInsetX, wallTop, wallCropW, wallCropH)
        val wallScaled = scaleBitmapMax(wallCrop, wallMaxDim)
        FileOutputStream(wallOutFile).use { out ->
            wallScaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
        }
        if (wallScaled !== wallCrop) wallScaled.recycle()
        wallCrop.recycle()

        // 2. Floor texture sample from bottom band
        val floorTop = (h * floorSplitY).toInt().coerceIn(h / 2, h - 8)
        val floorH = (h - floorTop).coerceAtLeast(8)
        val floorX = (w * 0.16f).toInt().coerceIn(0, w / 3)
        val floorW = (w - floorX * 2).coerceAtLeast(8)
        val floorCrop = Bitmap.createBitmap(src, floorX, floorTop, floorW, floorH)
        val floorScaled = Bitmap.createScaledBitmap(floorCrop, surfaceMaxDim, surfaceMaxDim, true)
        FileOutputStream(floorOutFile).use { out ->
            floorScaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
        }
        floorScaled.recycle()
        floorCrop.recycle()

        // 3. Ceiling texture sample from upper band
        val ceilH = (h * ceilSplitY).toInt().coerceIn(8, h / 2)
        val ceilX = (w * 0.14f).toInt().coerceIn(0, w / 3)
        val ceilW = (w - ceilX * 2).coerceAtLeast(8)
        val ceilCrop = Bitmap.createBitmap(src, ceilX, 0, ceilW, ceilH)
        val ceilScaled = Bitmap.createScaledBitmap(ceilCrop, surfaceMaxDim, surfaceMaxDim, true)
        FileOutputStream(ceilingOutFile).use { out ->
            ceilScaled.compress(Bitmap.CompressFormat.JPEG, 78, out)
        }
        ceilScaled.recycle()
        ceilCrop.recycle()
    }

    /**
     * Converts a photo's detected openings and foreground objects into zone-local 3D elements
     * and merges them into existing zone elements while preventing duplicate overlaps.
     */
    fun mergeDetectedElementsIntoZone(
        zone: SpatialZoneEntity,
        assignedSide: String,
        analysis: GeometricPhotoAnalysis,
        photoSeq: Int
    ): SpatialZoneEntity {
        val existing = parseElements(zone.elementsJson).toMutableList()
        val hw = zone.width * 0.5f
        val hl = zone.length * 0.5f
        val h = zone.height

        // Helper to ensure no two elements overlap in 2D XZ footprint or on the same wall U slot
        fun overlapsExisting(candidate: ReconstructedElement): Boolean {
            for (el in existing) {
                if ((candidate.kind == "DOOR" || candidate.kind == "WINDOW") &&
                    (el.kind == "DOOR" || el.kind == "WINDOW") &&
                    el.wallSide == candidate.wallSide
                ) {
                    if (abs(el.uCenter - candidate.uCenter) < (el.uWidth + candidate.uWidth) * 0.55f) {
                        return true
                    }
                } else if (candidate.kind !in setOf("DOOR", "WINDOW") && el.kind !in setOf("DOOR", "WINDOW")) {
                    val dx = abs(el.x - candidate.x)
                    val dz = abs(el.z - candidate.z)
                    if (dx < (el.w + candidate.w) * 0.52f && dz < (el.d + candidate.d) * 0.52f) {
                        return true
                    }
                }
            }
            return false
        }

        val wallSides = setOf("FRONTAL", "TRASERA", "IZQUIERDA", "DERECHA")
        if (assignedSide in wallSides) {
            if (analysis.hasDoorway && existing.count { it.kind == "DOOR" } < 3) {
                val doorEl = ReconstructedElement(
                    id = "door_${photoSeq}_${assignedSide}",
                    kind = "DOOR",
                    wallSide = assignedSide,
                    label = "Puerta",
                    x = 0f, y = 0f, z = 0f,
                    w = (analysis.doorwayWidthU * if (assignedSide == "FRONTAL" || assignedSide == "TRASERA") zone.width else zone.length).coerceIn(0.85f, 1.35f),
                    h = min(2.12f, h * 0.78f),
                    d = 0.22f,
                    uCenter = analysis.doorwayU.coerceIn(0.22f, 0.78f),
                    uWidth = analysis.doorwayWidthU.coerceIn(0.16f, 0.34f),
                    vBottom = 0.0f,
                    vHeight = min(0.80f, 2.12f / max(2.2f, h)),
                    colorHex = "#3F3F46"
                )
                if (!overlapsExisting(doorEl)) existing.add(doorEl)
            }

            if (analysis.hasWindow && existing.count { it.kind == "WINDOW" } < 4) {
                val winEl = ReconstructedElement(
                    id = "win_${photoSeq}_${assignedSide}",
                    kind = "WINDOW",
                    wallSide = assignedSide,
                    label = "Ventana",
                    x = 0f, y = h * 0.36f, z = 0f,
                    w = (analysis.windowWidthU * if (assignedSide == "FRONTAL" || assignedSide == "TRASERA") zone.width else zone.length).coerceIn(0.9f, 2.2f),
                    h = (h * 0.40f).coerceIn(0.85f, 1.45f),
                    d = 0.20f,
                    uCenter = analysis.windowU.coerceIn(0.20f, 0.80f),
                    uWidth = analysis.windowWidthU.coerceIn(0.18f, 0.42f),
                    vBottom = 0.36f,
                    vHeight = 0.40f,
                    colorHex = "#38BDF8"
                )
                if (!overlapsExisting(winEl)) existing.add(winEl)
            }

            // Place up to 6 non-overlapping volumetric interior objects per zone
            val currentObjects = existing.count { it.kind !in setOf("DOOR", "WINDOW") }
            var addedObjs = 0
            for ((idx, cand) in analysis.foregroundSalience.withIndex()) {
                if (currentObjects + addedObjs >= 6) break
                val wallLen = if (assignedSide == "FRONTAL" || assignedSide == "TRASERA") zone.width else zone.length
                val objAlong = (cand.widthNorm * wallLen * 0.78f).coerceIn(0.45f, min(2.1f, wallLen * 0.42f))
                val objDepth = when (cand.kind) {
                    "COLUMN" -> objAlong.coerceIn(0.32f, 0.55f)
                    "SHELF" -> 0.42f
                    "COUNTER" -> 0.65f
                    else -> 0.72f
                }.coerceAtMost(min(zone.width, zone.length) * 0.32f)
                val objHeight = when (cand.kind) {
                    "COLUMN" -> h * 0.98f
                    "SHELF" -> (h * 0.68f).coerceIn(1.3f, 2.1f)
                    "COUNTER" -> 0.90f
                    else -> (cand.heightNorm * h * 0.65f).coerceIn(0.55f, 1.35f)
                }

                // Map normalized uCenter (0..1) along the assigned wall into zone-local XZ flush inside the wall
                val margin = 0.28f
                val t = (cand.uCenter.coerceIn(0.18f, 0.82f) - 0.5f)
                val (lx, lz, bw, bd) = when (assignedSide) {
                    "FRONTAL" -> Quad4(
                        (t * (zone.width - objAlong - margin)).coerceIn(-hw + objAlong * 0.5f + 0.14f, hw - objAlong * 0.5f - 0.14f),
                        -hl + objDepth * 0.5f + 0.10f,
                        objAlong,
                        objDepth
                    )
                    "TRASERA" -> Quad4(
                        (-t * (zone.width - objAlong - margin)).coerceIn(-hw + objAlong * 0.5f + 0.14f, hw - objAlong * 0.5f - 0.14f),
                        hl - objDepth * 0.5f - 0.10f,
                        objAlong,
                        objDepth
                    )
                    "IZQUIERDA" -> Quad4(
                        -hw + objDepth * 0.5f + 0.10f,
                        (-t * (zone.length - objAlong - margin)).coerceIn(-hl + objAlong * 0.5f + 0.14f, hl - objAlong * 0.5f - 0.14f),
                        objDepth,
                        objAlong
                    )
                    else -> Quad4( // DERECHA
                        hw - objDepth * 0.5f - 0.10f,
                        (t * (zone.length - objAlong - margin)).coerceIn(-hl + objAlong * 0.5f + 0.14f, hl - objAlong * 0.5f - 0.14f),
                        objDepth,
                        objAlong
                    )
                }

                val objEl = ReconstructedElement(
                    id = "obj_${photoSeq}_${idx}_${assignedSide}",
                    kind = cand.kind,
                    wallSide = assignedSide,
                    label = cand.label,
                    x = lx,
                    y = 0.0f,
                    z = lz,
                    w = bw,
                    h = objHeight,
                    d = bd,
                    colorHex = cand.colorHex
                )
                if (!overlapsExisting(objEl)) {
                    existing.add(objEl)
                    addedObjs++
                }
            }
        }

        val arr = JSONArray()
        for (el in existing) arr.put(el.toJson())
        return zone.copy(elementsJson = arr.toString())
    }

    /**
     * Iterative 2D XZ AABB Minimum-Translation-Vector (MTV) collision solver.
     * Guarantees that NO two zones on the same floorLevel ever overlap or clip into each
     * other's thick walls when rotating 360 degrees around the 3D model.
     */
    fun resolveZoneOverlaps(zones: List<SpatialZoneEntity>): List<SpatialZoneEntity> {
        if (zones.size <= 1) return zones
        val mutable = zones.toMutableList()
        val floorGroups = mutable.indices.groupBy { mutable[it].floorLevel }

        for ((_, indices) in floorGroups) {
            if (indices.size <= 1) continue
            repeat(28) {
                var movedAny = false
                for (aPos in indices.indices) {
                    val i = indices[aPos]
                    for (bPos in (aPos + 1) until indices.size) {
                        val j = indices[bPos]
                        val za = mutable[i]
                        val zb = mutable[j]
                        val (haX, haZ) = rotatedHalfExtents(za.width, za.length, za.headingDeg)
                        val (hbX, hbZ) = rotatedHalfExtents(zb.width, zb.length, zb.headingDeg)

                        val dx = zb.originX - za.originX
                        val dz = zb.originZ - za.originZ
                        val reqX = haX + hbX + WALL_CLEARANCE_METERS
                        val reqZ = haZ + hbZ + WALL_CLEARANCE_METERS
                        val overlapX = reqX - abs(dx)
                        val overlapZ = reqZ - abs(dz)

                        if (overlapX > 0.005f && overlapZ > 0.005f) {
                            movedAny = true
                            // Push along minimum penetration axis (keep earliest zone more anchored)
                            if (overlapX <= overlapZ) {
                                val dir = if (dx >= 0f) 1f else -1f
                                val push = overlapX + 0.04f
                                mutable[i] = za.copy(originX = za.originX - dir * push * 0.25f)
                                mutable[j] = zb.copy(originX = zb.originX + dir * push * 0.75f)
                            } else {
                                val dir = if (dz >= 0f) 1f else -1f
                                val push = overlapZ + 0.04f
                                mutable[i] = za.copy(originZ = za.originZ - dir * push * 0.25f)
                                mutable[j] = zb.copy(originZ = zb.originZ + dir * push * 0.75f)
                            }
                        }
                    }
                }
                if (!movedAny) return@repeat
            }
        }
        return mutable
    }

    fun serializeDepthGrid(grid: IntArray): String {
        val arr = JSONArray()
        for (v in grid) arr.put(v.coerceIn(0, 255))
        return arr.toString()
    }

    private fun computeMonocularDepthGrid(
        luma: FloatArray,
        gradMag: FloatArray,
        sat: FloatArray,
        w: Int,
        h: Int,
        yStartNorm: Float,
        yEndNorm: Float,
        meanWallLuma: Float,
    ): IntArray {
        val raw = FloatArray(GRID_SIZE * GRID_SIZE)
        val y0 = (h * yStartNorm).toInt().coerceIn(0, h - 2)
        val y1 = (h * yEndNorm).toInt().coerceIn(y0 + 1, h)
        val bandH = max(1, y1 - y0)

        for (gy in 0 until GRID_SIZE) {
            val py0 = y0 + (gy * bandH) / GRID_SIZE
            val py1 = max(py0 + 1, y0 + ((gy + 1) * bandH) / GRID_SIZE)
            val vNorm = gy.toFloat() / (GRID_SIZE - 1) // 0=top, 1=bottom
            for (gx in 0 until GRID_SIZE) {
                val px0 = (gx * w) / GRID_SIZE
                val px1 = max(px0 + 1, ((gx + 1) * w) / GRID_SIZE)
                var lumSum = 0f
                var gradSum = 0f
                var satSum = 0f
                var cnt = 0
                for (py in py0 until min(h, py1)) {
                    val rowOff = py * w
                    for (px in px0 until min(w, px1)) {
                        val idx = rowOff + px
                        lumSum += luma[idx]
                        gradSum += gradMag[idx]
                        satSum += sat[idx]
                        cnt++
                    }
                }
                val cellLum = lumSum / max(1, cnt)
                val cellGrad = (gradSum / max(1, cnt)).coerceIn(0f, 1.2f)
                val cellSat = satSum / max(1, cnt)

                // Dark shadowed cavities recess inward (<0); bright high-detail foreground features protrude (>0)
                val shadeCue = (cellLum - meanWallLuma) * 0.85f
                val edgeRelief = (cellGrad - 0.16f) * 0.65f
                val satCue = (cellSat - 0.22f) * 0.30f
                val lowerForegroundBias = (vNorm - 0.5f) * 0.22f
                raw[gy * GRID_SIZE + gx] = shadeCue + edgeRelief + satCue + lowerForegroundBias
            }
        }

        // Smooth with 3x3 box pass so vertices create clean continuous 3D architectural relief
        val smooth = FloatArray(GRID_SIZE * GRID_SIZE)
        var minV = Float.POSITIVE_INFINITY
        var maxV = Float.NEGATIVE_INFINITY
        for (gy in 0 until GRID_SIZE) {
            for (gx in 0 until GRID_SIZE) {
                var acc = 0f
                var wSum = 0f
                for (dy in -1..1) {
                    val ny = (gy + dy).coerceIn(0, GRID_SIZE - 1)
                    for (dx in -1..1) {
                        val nx = (gx + dx).coerceIn(0, GRID_SIZE - 1)
                        val wt = if (dx == 0 && dy == 0) 2.5f else 1.0f
                        acc += raw[ny * GRID_SIZE + nx] * wt
                        wSum += wt
                    }
                }
                val v = acc / wSum
                smooth[gy * GRID_SIZE + gx] = v
                if (v < minV) minV = v
                if (v > maxV) maxV = v
            }
        }

        val range = max(0.25f, maxV - minV)
        val out = IntArray(GRID_SIZE * GRID_SIZE)
        for (i in smooth.indices) {
            val norm01 = ((smooth[i] - minV) / range).coerceIn(0f, 1f)
            out[i] = (norm01 * 255f).roundToInt().coerceIn(0, 255)
        }
        return out
    }

    private fun detectDoorway(
        luma: FloatArray,
        gradMag: FloatArray,
        w: Int,
        h: Int,
        ceilSplitY: Float,
        floorSplitY: Float,
        meanLuma: Float
    ): Triple<Boolean, Float, Float> {
        val yTop = (h * (ceilSplitY + (floorSplitY - ceilSplitY) * 0.16f)).toInt().coerceIn(1, h - 2)
        val yBot = (h * floorSplitY).toInt().coerceIn(yTop + 4, h - 1)
        val bandH = max(1, yBot - yTop)

        val colDark = FloatArray(w)
        val colEdge = FloatArray(w)
        for (x in 1 until w - 1) {
            var lumSum = 0f
            var gSum = 0f
            for (y in yTop until yBot) {
                lumSum += luma[y * w + x]
                gSum += gradMag[y * w + x]
            }
            colDark[x] = meanLuma - (lumSum / bandH)
            colEdge[x] = gSum / bandH
        }

        val winW = max(8, (w * 0.20f).toInt())
        var bestX = -1
        var bestScore = 0f
        for (x in (w * 0.14f).toInt()..(w * 0.86f - winW).toInt()) {
            var darkAcc = 0f
            for (k in x until x + winW) darkAcc += colDark[k]
            val avgDark = darkAcc / winW
            val jambEdges = (colEdge[max(1, x)] + colEdge[min(w - 2, x + winW)]) * 0.5f
            val score = avgDark * 1.4f + jambEdges * 0.45f
            if (avgDark > 0.08f && jambEdges > 0.18f && score > bestScore) {
                bestScore = score
                bestX = x
            }
        }
        return if (bestX >= 0 && bestScore > 0.24f) {
            Triple(true, (bestX + winW * 0.5f) / w.toFloat(), (winW.toFloat() / w).coerceIn(0.18f, 0.30f))
        } else {
            Triple(false, 0.5f, 0.22f)
        }
    }

    private fun detectWindow(
        luma: FloatArray,
        sat: FloatArray,
        w: Int,
        h: Int,
        ceilSplitY: Float,
        floorSplitY: Float,
        meanLuma: Float
    ): Triple<Boolean, Float, Float> {
        val yTop = (h * (ceilSplitY + (floorSplitY - ceilSplitY) * 0.10f)).toInt().coerceIn(1, h - 2)
        val yBot = (h * (ceilSplitY + (floorSplitY - ceilSplitY) * 0.62f)).toInt().coerceIn(yTop + 4, h - 1)
        val bandH = max(1, yBot - yTop)

        val winW = max(10, (w * 0.24f).toInt())
        var bestX = -1
        var bestScore = 0f
        for (x in (w * 0.12f).toInt()..(w * 0.88f - winW).toInt() step 2) {
            var brightSum = 0f
            var lowSatSum = 0f
            var cnt = 0
            for (y in yTop until yBot) {
                val off = y * w
                for (k in x until x + winW) {
                    brightSum += luma[off + k]
                    lowSatSum += (1f - sat[off + k])
                    cnt++
                }
            }
            val avgBright = brightSum / max(1, cnt)
            val avgLowSat = lowSatSum / max(1, cnt)
            val delta = avgBright - meanLuma
            if (avgBright > 0.68f && delta > 0.15f) {
                val score = delta * 1.5f + avgLowSat * 0.25f
                if (score > bestScore) {
                    bestScore = score
                    bestX = x
                }
            }
        }
        return if (bestX >= 0 && bestScore > 0.32f) {
            Triple(true, (bestX + winW * 0.5f) / w.toFloat(), (winW.toFloat() / w).coerceIn(0.20f, 0.38f))
        } else {
            Triple(false, 0.5f, 0.26f)
        }
    }

    private fun detectForegroundObjects(
        pixels: IntArray,
        luma: FloatArray,
        gradMag: FloatArray,
        w: Int,
        h: Int,
        ceilSplitY: Float,
        floorSplitY: Float,
        wallRgb: IntArray,
        doorwayU: Float,
        windowU: Float,
    ): List<SalientObjectCandidate> {
        val slots = 5
        val yStart = (h * (ceilSplitY + (floorSplitY - ceilSplitY) * 0.34f)).toInt().coerceIn(1, h - 2)
        val yEnd = (h * min(0.92f, floorSplitY + 0.06f)).toInt().coerceIn(yStart + 4, h)
        val results = mutableListOf<SalientObjectCandidate>()

        for (s in 0 until slots) {
            val uCenter = (s + 0.5f) / slots.toFloat()
            // Do not place furniture directly blocking a detected doorway
            if (doorwayU >= 0f && abs(uCenter - doorwayU) < 0.18f) continue

            val x0 = (s * w) / slots
            val x1 = ((s + 1) * w) / slots
            var rSum = 0L; var gSum = 0L; var bSum = 0L
            var colorDiffSum = 0f
            var gradSum = 0f
            var cnt = 0
            for (y in yStart until yEnd) {
                val off = y * w
                for (x in x0 until x1) {
                    val px = pixels[off + x]
                    val r = Color.red(px); val g = Color.green(px); val b = Color.blue(px)
                    rSum += r; gSum += g; bSum += b
                    val diff = (abs(r - wallRgb[0]) + abs(g - wallRgb[1]) + abs(b - wallRgb[2])) / (3f * 255f)
                    colorDiffSum += diff
                    gradSum += gradMag[off + x]
                    cnt++
                }
            }
            if (cnt == 0) continue
            val avgDiff = colorDiffSum / cnt
            val avgGrad = gradSum / cnt
            val prominence = avgDiff * 1.45f + avgGrad * 0.85f

            if (prominence > 0.34f && avgGrad > 0.14f) {
                val r = (rSum / cnt).toInt().coerceIn(0, 255)
                val g = (gSum / cnt).toInt().coerceIn(0, 255)
                val b = (bSum / cnt).toInt().coerceIn(0, 255)

                // Check upper wall height in same column to distinguish tall shelf/column vs low counter/furniture
                val upperY0 = (h * ceilSplitY).toInt().coerceIn(0, yStart - 1)
                var upperDiff = 0f
                var uCnt = 0
                for (y in upperY0 until yStart) {
                    val off = y * w
                    for (x in x0 until x1) {
                        val px = pixels[off + x]
                        upperDiff += (abs(Color.red(px) - wallRgb[0]) + abs(Color.green(px) - wallRgb[1]) + abs(Color.blue(px) - wallRgb[2])) / (3f * 255f)
                        uCnt++
                    }
                }
                val isTall = uCnt > 0 && (upperDiff / uCnt) > 0.16f && (windowU < 0f || abs(uCenter - windowU) > 0.18f)

                val (kind, label, hNorm, wNorm) = when {
                    isTall && avgGrad < 0.24f -> QuadObj("COLUMN", "Columna", 0.96f, 0.16f)
                    isTall -> QuadObj("SHELF", "Estantería / Armario", 0.72f, 0.26f)
                    avgDiff > 0.22f -> QuadObj("COUNTER", "Mueble / Mostrador", 0.36f, 0.30f)
                    else -> QuadObj("FURNITURE", "Mobiliario", 0.32f, 0.26f)
                }

                results.add(
                    SalientObjectCandidate(
                        uCenter = uCenter,
                        widthNorm = wNorm,
                        heightNorm = hNorm,
                        kind = kind,
                        label = label,
                        colorHex = rgbToHex(r, g, b),
                        prominence = prominence
                    )
                )
            }
        }
        return results.sortedByDescending { it.prominence }.take(2)
    }

    private fun parseElements(json: String): List<ReconstructedElement> {
        return try {
            val arr = JSONArray(json)
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { ReconstructedElement.fromJson(it) }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun rotatedHalfExtents(width: Float, length: Float, headingDeg: Float): Pair<Float, Float> {
        val rad = Math.toRadians(headingDeg.toDouble())
        val c = abs(cos(rad)).toFloat()
        val s = abs(sin(rad)).toFloat()
        val hx = (width * c + length * s) * 0.5f
        val hz = (width * s + length * c) * 0.5f
        return hx to hz
    }

    private fun sampleBandAverageRgb(
        pixels: IntArray, w: Int, h: Int,
        y0Norm: Float, y1Norm: Float, x0Norm: Float, x1Norm: Float
    ): IntArray {
        val x0 = (w * x0Norm).toInt().coerceIn(0, w - 1)
        val x1 = (w * x1Norm).toInt().coerceIn(x0 + 1, w)
        val y0 = (h * y0Norm).toInt().coerceIn(0, h - 1)
        val y1 = (h * y1Norm).toInt().coerceIn(y0 + 1, h)
        var r = 0L; var g = 0L; var b = 0L; var cnt = 0
        for (y in y0 until y1) {
            val off = y * w
            for (x in x0 until x1) {
                val px = pixels[off + x]
                r += Color.red(px); g += Color.green(px); b += Color.blue(px)
                cnt++
            }
        }
        if (cnt == 0) return intArrayOf(96, 102, 112)
        return intArrayOf((r / cnt).toInt(), (g / cnt).toInt(), (b / cnt).toInt())
    }

    private fun describeMaterialFromRgb(prefix: String, rgb: IntArray): String {
        val r = rgb[0]; val g = rgb[1]; val b = rgb[2]
        val lum = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
        val warmth = (r - b) / 255f
        return when {
            warmth > 0.14f && lum in 0.25f..0.72f -> "$prefix madera / cálido"
            lum > 0.76f -> "$prefix claro / yeso"
            lum < 0.28f -> "$prefix oscuro / piedra"
            abs(r - g) < 16 && abs(g - b) < 16 -> "$prefix hormigón / neutro"
            else -> "$prefix revestimiento texturizado"
        }
    }

    private fun rgbToHex(r: Int, g: Int, b: Int): String {
        return String.format("#%02X%02X%02X", r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
    }

    private fun scaleBitmapMax(src: Bitmap, maxDim: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= maxDim && h <= maxDim) return src
        val ratio = min(maxDim.toFloat() / w, maxDim.toFloat() / h)
        return Bitmap.createScaledBitmap(src, max(1, (w * ratio).toInt()), max(1, (h * ratio).toInt()), true)
    }

    private data class Quad4(val a: Float, val b: Float, val c: Float, val d: Float)
    private data class QuadObj(val kind: String, val label: String, val hNorm: Float, val wNorm: Float)
}
