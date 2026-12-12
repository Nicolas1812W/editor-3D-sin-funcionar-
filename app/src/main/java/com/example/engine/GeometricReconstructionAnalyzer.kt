package com.example.engine

import com.example.data.db.SpatialZoneEntity
import com.example.engine.core.PixelMath
import com.example.engine.core.RgbImage
import com.example.engine.core.VisualDescriptor
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.cos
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
    val isOpening: Boolean get() = kind == "DOOR" || kind == "WINDOW"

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

/**
 * Local visual descriptor of one photo. [featureVector] is a [VisualDescriptor] (version 2).
 */
data class LocalVisualFeatures(
    val sharpnessScore: Float,
    val edgeDensity: Float,
    val cornerDensity: Float,
    val dominantHue: Float,
    val vanishingX: Float,
    val vanishingY: Float,
    val vanishingStrength: Float,
    val leftEdgeEnergy: Float,
    val rightEdgeEnergy: Float,
    val topLuminance: Float,
    val bottomLuminance: Float,
    val verticalLineRatio: Float,
    val inferredSide: String,
    val inferredZoneType: String,
    val featureVector: FloatArray,
)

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
    val estimatedHeightMeters: Float = 2.8f,
    val ceilingSeamFound: Boolean = false,
    val floorSeamFound: Boolean = false,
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

/** Integer pixel rectangle that is always non-empty and inside the source image. */
data class PixelRect(val x: Int, val y: Int, val w: Int, val h: Int)

/** Where to cut the wall band, floor tile and ceiling tile out of one photo. */
data class TextureCropPlan(val wall: PixelRect, val floor: PixelRect, val ceiling: PixelRect)

/**
 * 100% on-device geometric analyzer. Works on a plain [RgbImage] so the exact same code runs on the
 * phone and in JVM unit tests:
 * 1. Ceiling-wall and floor-wall seam detection (edge energy + color contrast between bands).
 * 2. Vanishing point voting from oblique line segments (corridor / room cues and horizon).
 * 3. Monocular 16x16 depth relief field over the wall band.
 * 4. Doorway, window and foreground object detection.
 * 5. Appearance descriptor used for room segmentation ([VisualDescriptor]).
 * Plus pure-geometry helpers for element merging and a collision-free floor-plan solver.
 */
object GeometricReconstructionAnalyzer {

    const val ANALYSIS_MAX_DIM = 192
    const val MIN_ANALYSIS_DIM = 16
    const val BLUR_SHARPNESS_THRESHOLD = 14.0f

    private const val GRID_SIZE = 16
    private const val WALL_CLEARANCE_METERS = 0.42f // Two 0.18 m walls + visual separation
    private val WALL_SIDES = listOf("FRONTAL", "DERECHA", "TRASERA", "IZQUIERDA")

    /**
     * Analyzes one photo. The image is internally reduced so that its longest side is at most
     * [ANALYSIS_MAX_DIM]; callers may pass the full working image.
     */
    fun analyzePhoto(source: RgbImage): GeometricPhotoAnalysis {
        val img = prepareAnalysisImage(source)
        val w = img.width
        val h = img.height
        val n = w * h
        val pixels = img.pixels

        val luma = FloatArray(n)
        val hue = FloatArray(n)
        val sat = FloatArray(n)
        val value = FloatArray(n)
        val hsv = FloatArray(3)
        val hueBins = FloatArray(16)

        var topLumaSum = 0f
        var topCount = 0
        var bottomLumaSum = 0f
        var bottomCount = 0
        var globalLumaSum = 0f

        for (y in 0 until h) {
            for (x in 0 until w) {
                val idx = y * w + x
                val px = pixels[idx]
                val r = PixelMath.red(px)
                val g = PixelMath.green(px)
                val b = PixelMath.blue(px)
                val lum = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
                luma[idx] = lum
                globalLumaSum += lum
                PixelMath.rgbToHsv(r, g, b, hsv)
                hue[idx] = hsv[0]
                sat[idx] = hsv[1]
                value[idx] = hsv[2]
                if (hsv[1] > 0.12f) {
                    val bin = ((hsv[0] / 360f) * 16f).toInt().coerceIn(0, 15)
                    hueBins[bin] += hsv[1]
                }
                if (y < h / 4) {
                    topLumaSum += lum; topCount++
                } else if (y >= (h * 3) / 4) {
                    bottomLumaSum += lum; bottomCount++
                }
            }
        }
        val meanLuma = globalLumaSum / max(1, n)

        // Sobel gradients and Laplacian sharpness
        val gxArr = FloatArray(n)
        val gyArr = FloatArray(n)
        val gradMag = FloatArray(n)
        val rowHorizEnergy = FloatArray(h)
        var lapSum = 0.0
        var lapSqSum = 0.0
        var lapCount = 0
        var edgeCount = 0
        var cornerCount = 0
        var verticalEdges = 0f
        var horizontalEdges = 0f
        var leftEdgeEnergy = 0f
        var rightEdgeEnergy = 0f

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
                val mag = sqrt(gx * gx + gy * gy)
                gxArr[idx] = gx
                gyArr[idx] = gy
                gradMag[idx] = mag
                val absGx = abs(gx)
                val absGy = abs(gy)
                rowHorizEnergy[y] += absGy

                if (mag > 0.20f) {
                    edgeCount++
                    verticalEdges += absGx
                    horizontalEdges += absGy
                    if (x < w / 2) leftEdgeEnergy += mag else rightEdgeEnergy += mag
                    if (absGx > 0.23f && absGy > 0.23f) cornerCount++
                }
            }
        }
        for (y in 0 until h) rowHorizEnergy[y] /= max(1, w - 2)

        val meanLap = lapSum / max(1, lapCount)
        val lapVariance = (lapSqSum / max(1, lapCount)) - (meanLap * meanLap)
        val sharpness = sqrt(max(0.0, lapVariance)).toFloat()

        val totalInner = max(1, (w - 2) * (h - 2)).toFloat()
        val edgeDensity = (edgeCount / totalInner).coerceIn(0f, 1f)
        val cornerDensity = (cornerCount / totalInner * 4f).coerceIn(0f, 1f)
        val verticalRatio = if (verticalEdges + horizontalEdges < 0.5f) 0.5f
        else verticalEdges / (verticalEdges + horizontalEdges)

        // 1. Vanishing point voting
        val vp = estimateVanishingPoint(gxArr, gyArr, gradMag, w, h)

        // 2. Ceiling/wall and floor/wall seams
        val rowColor = computeRowMeanColors(pixels, w, h)
        val ceilSeam = findSeam(rowHorizEnergy, rowColor, h, 0.08f, 0.40f)
        val floorSeam = findSeam(rowHorizEnergy, rowColor, h, 0.56f, 0.92f)
        val ceilSplitY = if (ceilSeam.found) ceilSeam.row.toFloat() / h else 0.22f
        val floorSplitY = if (floorSeam.found) floorSeam.row.toFloat() / h else 0.76f
        val ceilSplit = ceilSplitY.coerceIn(0.08f, 0.40f)
        val floorSplit = floorSplitY.coerceIn(max(0.56f, ceilSplit + 0.2f), 0.92f)

        val horizonY = if (vp.strength > 0.18f) vp.y.coerceIn(0.30f, 0.70f) else ((ceilSplit + floorSplit) * 0.5f).coerceIn(0.36f, 0.64f)

        // 3. Robust surface colors
        val ceilRgb = robustBandAverageRgb(pixels, w, h, 0.02f, ceilSplit, 0.12f, 0.88f)
        val wallRgb = robustBandAverageRgb(pixels, w, h, ceilSplit, floorSplit, 0.10f, 0.90f)
        val floorRgb = robustBandAverageRgb(pixels, w, h, floorSplit, 0.98f, 0.15f, 0.85f)

        // 4. Depth relief grid over the wall band
        val depthGrid = computeMonocularDepthGrid(
            luma = luma,
            gradMag = gradMag,
            sat = sat,
            w = w,
            h = h,
            yStartNorm = ceilSplit,
            yEndNorm = floorSplit,
            meanWallLuma = (0.299f * wallRgb[0] + 0.587f * wallRgb[1] + 0.114f * wallRgb[2]) / 255f
        )

        // 5. Openings and objects
        val door = detectDoorway(luma, gradMag, w, h, ceilSplit, floorSplit, meanLuma)
        val window = detectWindow(luma, sat, w, h, ceilSplit, floorSplit, meanLuma)
        val salientObjects = detectForegroundObjects(
            pixels = pixels,
            gradMag = gradMag,
            w = w,
            h = h,
            ceilSplitY = ceilSplit,
            floorSplitY = floorSplit,
            wallRgb = wallRgb,
            doorwayU = if (door.found) door.u else -1f,
            windowU = if (window.found) window.u else -1f
        )

        // 6. Appearance descriptor
        val descriptor = VisualDescriptor.compute(
            width = w,
            height = h,
            hue = hue,
            sat = sat,
            value = value,
            luma = luma,
            gx = gxArr,
            gy = gyArr,
            mag = gradMag,
            wallRgb = wallRgb,
            floorRgb = floorRgb
        )

        var dominantBin = 0
        for (i in 1 until 16) if (hueBins[i] > hueBins[dominantBin]) dominantBin = i

        val topLum = topLumaSum / max(1, topCount)
        val botLum = bottomLumaSum / max(1, bottomCount)
        val seamsFound = ceilSeam.found || floorSeam.found

        val inferredSide = inferSurfaceSide(
            seamsFound = seamsFound,
            edgeDensity = edgeDensity,
            verticalRatio = verticalRatio,
            vp = vp,
            meanLuma = meanLuma,
            meanSat = average(sat)
        )

        val skyLike = isSkyLike(pixels, gradMag, w, h, meanLuma)
        val inferredZoneType = when {
            skyLike -> "EXTERIOR"
            vp.strength > 0.30f && abs(vp.x - 0.5f) < 0.16f && vp.leftShare in 0.25f..0.75f &&
                (floorSplit - ceilSplit) < 0.62f -> "PASILLO"
            else -> "HABITACION"
        }

        val wallSpan = (floorSplit - ceilSplit).coerceIn(0.32f, 0.80f)
        val estimatedHeight = (2.55f + wallSpan * 0.95f).coerceIn(2.5f, 3.4f)

        val features = LocalVisualFeatures(
            sharpnessScore = sharpness,
            edgeDensity = edgeDensity,
            cornerDensity = cornerDensity,
            dominantHue = dominantBin * 22.5f,
            vanishingX = vp.x.coerceIn(0f, 1f),
            vanishingY = vp.y.coerceIn(0f, 1f),
            vanishingStrength = vp.strength,
            leftEdgeEnergy = leftEdgeEnergy,
            rightEdgeEnergy = rightEdgeEnergy,
            topLuminance = topLum,
            bottomLuminance = botLum,
            verticalLineRatio = verticalRatio,
            inferredSide = inferredSide,
            inferredZoneType = inferredZoneType,
            featureVector = descriptor
        )

        return GeometricPhotoAnalysis(
            features = features,
            horizonY = horizonY,
            ceilSplitY = ceilSplit,
            floorSplitY = floorSplit,
            depthGrid = depthGrid,
            hasDoorway = door.found,
            hasWindow = window.found,
            doorwayU = door.u,
            doorwayWidthU = door.width,
            windowU = window.u,
            windowWidthU = window.width,
            foregroundSalience = salientObjects,
            wallColorHex = PixelMath.hex(wallRgb[0], wallRgb[1], wallRgb[2]),
            floorColorHex = PixelMath.hex(floorRgb[0], floorRgb[1], floorRgb[2]),
            ceilingColorHex = PixelMath.hex(ceilRgb[0], ceilRgb[1], ceilRgb[2]),
            floorMaterialHint = describeMaterialFromRgb("Suelo", floorRgb),
            wallMaterialHint = describeMaterialFromRgb("Muro", wallRgb),
            ceilingMaterialHint = describeMaterialFromRgb("Techo", ceilRgb),
            estimatedHeightMeters = estimatedHeight,
            ceilingSeamFound = ceilSeam.found,
            floorSeamFound = floorSeam.found,
        )
    }

    private fun prepareAnalysisImage(source: RgbImage): RgbImage {
        val fitted = RgbImage.fitWithin(source, ANALYSIS_MAX_DIM)
        if (fitted.width >= MIN_ANALYSIS_DIM && fitted.height >= MIN_ANALYSIS_DIM) return fitted
        // Extremely thin images (panorama strips): stretch the short side so all detectors have room.
        return source.resized(max(MIN_ANALYSIS_DIM, fitted.width), max(MIN_ANALYSIS_DIM, fitted.height))
    }

    /**
     * Computes safe crop rectangles for the wall band, floor tile and ceiling tile of one photo.
     * Never returns an empty or out-of-bounds rectangle, whatever the image size.
     */
    fun planTextureCrops(
        width: Int,
        height: Int,
        ceilSplitY: Float,
        floorSplitY: Float,
        side: String,
    ): TextureCropPlan {
        require(width > 0 && height > 0)
        val ceil = (if (ceilSplitY.isNaN()) 0.22f else ceilSplitY).coerceIn(0.05f, 0.45f)
        val floor = (if (floorSplitY.isNaN()) 0.76f else floorSplitY).coerceIn(max(0.55f, ceil + 0.1f), 0.95f)
        val full = PixelRect(0, 0, width, height)
        return when (side) {
            "SUELO" -> TextureCropPlan(
                wall = full,
                floor = rectFromNorm(width, height, 0.08f, 0.08f, 0.92f, 0.92f),
                ceiling = rectFromNorm(width, height, 0.14f, 0.02f, 0.86f, ceil)
            )
            "TECHO" -> TextureCropPlan(
                wall = full,
                floor = rectFromNorm(width, height, 0.16f, floor, 0.84f, 0.98f),
                ceiling = rectFromNorm(width, height, 0.08f, 0.08f, 0.92f, 0.92f)
            )
            else -> TextureCropPlan(
                wall = rectFromNorm(width, height, 0.05f, min(ceil * 0.85f, 0.33f), 0.95f, min(0.96f, floor + 0.04f)),
                floor = rectFromNorm(width, height, 0.16f, floor, 0.84f, 0.98f),
                ceiling = rectFromNorm(width, height, 0.14f, 0.02f, 0.86f, ceil)
            )
        }
    }

    private fun rectFromNorm(w: Int, h: Int, x0n: Float, y0n: Float, x1n: Float, y1n: Float): PixelRect {
        val x0 = (x0n * w).toInt().coerceIn(0, w - 1)
        val y0 = (y0n * h).toInt().coerceIn(0, h - 1)
        val x1 = (x1n * w).roundToInt().coerceIn(x0 + 1, w)
        val y1 = (y1n * h).roundToInt().coerceIn(y0 + 1, h)
        return PixelRect(x0, y0, x1 - x0, y1 - y0)
    }

    // ---------------------------------------------------------------------------------------------
    // Zone element helpers
    // ---------------------------------------------------------------------------------------------

    fun parseElements(json: String): List<ReconstructedElement> {
        return try {
            val arr = JSONArray(json)
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { ReconstructedElement.fromJson(it) }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun serializeElements(elements: List<ReconstructedElement>): String {
        val arr = JSONArray()
        for (el in elements) arr.put(el.toJson())
        return arr.toString()
    }

    /**
     * Converts a photo's detected openings and foreground objects into zone-local 3D elements
     * and merges them into existing zone elements while preventing duplicate overlaps.
     */
    fun mergeDetectedElementsIntoZone(
        zone: SpatialZoneEntity,
        assignedSide: String,
        analysis: GeometricPhotoAnalysis,
        photoSeq: Int,
        bayIndex: Int = 0,
        bayCount: Int = 1,
    ): SpatialZoneEntity {
        if (assignedSide !in WALL_SIDES) return zone
        val existing = parseElements(zone.elementsJson).toMutableList()
        val hw = zone.width * 0.5f
        val hl = zone.length * 0.5f
        val h = zone.height
        val wallLen = if (assignedSide == "FRONTAL" || assignedSide == "TRASERA") zone.width else zone.length

        // A photo covers one bay of the wall: map photo U (0..1) into the bay's span of the wall.
        val bays = max(1, bayCount)
        val bay = bayIndex.coerceIn(0, bays - 1)
        fun photoUToWallU(u: Float): Float = (bay + u.coerceIn(0f, 1f)) / bays
        val uScale = 1f / bays

        fun overlapsExisting(candidate: ReconstructedElement): Boolean {
            for (el in existing) {
                if (candidate.isOpening && el.isOpening && el.wallSide == candidate.wallSide) {
                    if (abs(el.uCenter - candidate.uCenter) < (el.uWidth + candidate.uWidth) * 0.55f) return true
                } else if (!candidate.isOpening && !el.isOpening) {
                    val dx = abs(el.x - candidate.x)
                    val dz = abs(el.z - candidate.z)
                    if (dx < (el.w + candidate.w) * 0.52f && dz < (el.d + candidate.d) * 0.52f) return true
                } else if (candidate.isOpening != el.isOpening && el.wallSide == candidate.wallSide) {
                    // Keep furniture from blocking doors on the same wall
                    val opening = if (candidate.isOpening) candidate else el
                    val obj = if (candidate.isOpening) el else candidate
                    if (opening.kind == "DOOR") {
                        val objU = objectWallU(obj, zone)
                        if (abs(objU - opening.uCenter) < opening.uWidth * 0.5f + 0.06f) return true
                    }
                }
            }
            return false
        }

        if (analysis.hasDoorway && existing.count { it.kind == "DOOR" } < 4) {
            val uWidth = (analysis.doorwayWidthU * uScale).clampSafe(0.9f / wallLen, min(0.45f, 1.3f / wallLen))
            val doorEl = ReconstructedElement(
                id = "door_${photoSeq}_${assignedSide}",
                kind = "DOOR",
                wallSide = assignedSide,
                label = "Puerta",
                x = 0f, y = 0f, z = 0f,
                w = (uWidth * wallLen).coerceIn(0.8f, 1.35f),
                h = min(2.1f, h * 0.78f),
                d = 0.22f,
                uCenter = photoUToWallU(analysis.doorwayU).coerceIn(0.08f + uWidth / 2f, 0.92f - uWidth / 2f),
                uWidth = uWidth,
                vBottom = 0.0f,
                vHeight = (min(2.1f, h * 0.78f) / h).coerceIn(0.5f, 0.85f),
                colorHex = "#3F3F46"
            )
            if (!overlapsExisting(doorEl)) existing.add(doorEl)
        }

        if (analysis.hasWindow && existing.count { it.kind == "WINDOW" } < 6) {
            val uWidth = (analysis.windowWidthU * uScale).clampSafe(0.7f / wallLen, min(0.5f, 2.2f / wallLen))
            val winEl = ReconstructedElement(
                id = "win_${photoSeq}_${assignedSide}",
                kind = "WINDOW",
                wallSide = assignedSide,
                label = "Ventana",
                x = 0f, y = h * 0.36f, z = 0f,
                w = (uWidth * wallLen).coerceIn(0.7f, 2.2f),
                h = (h * 0.40f).coerceIn(0.85f, 1.45f),
                d = 0.20f,
                uCenter = photoUToWallU(analysis.windowU).coerceIn(0.08f + uWidth / 2f, 0.92f - uWidth / 2f),
                uWidth = uWidth,
                vBottom = 0.36f,
                vHeight = 0.40f,
                colorHex = "#38BDF8"
            )
            if (!overlapsExisting(winEl)) existing.add(winEl)
        }

        val currentObjects = existing.count { !it.isOpening }
        var addedObjs = 0
        for ((idx, cand) in analysis.foregroundSalience.withIndex()) {
            if (currentObjects + addedObjs >= 8) break
            val objAlong = (cand.widthNorm * uScale * wallLen * 0.9f).clampSafe(0.45f, min(2.1f, wallLen * 0.42f))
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
            val wallU = photoUToWallU(cand.uCenter)
            val (lx, lz, bw, bd) = placeAgainstWall(assignedSide, wallU, objAlong, objDepth, hw, hl)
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

        return zone.copy(elementsJson = serializeElements(existing))
    }

    /** Adds a connecting doorway on [side] at [uCenter] unless an opening already sits there. */
    fun addConnectingDoor(zone: SpatialZoneEntity, side: String, uCenter: Float, linkId: String, label: String): SpatialZoneEntity {
        if (side !in WALL_SIDES) return zone
        val existing = parseElements(zone.elementsJson).toMutableList()
        if (existing.any { it.id == linkId }) return zone
        val wallLen = if (side == "FRONTAL" || side == "TRASERA") zone.width else zone.length
        val uWidth = (1.0f / max(1f, wallLen)).coerceIn(0.12f, 0.45f)
        val u = uCenter.coerceIn(0.08f + uWidth / 2f, 0.92f - uWidth / 2f)
        // Reuse a detected door that is already close to the connection point
        val nearDoor = existing.indexOfFirst {
            it.kind == "DOOR" && it.wallSide == side && abs(it.uCenter - u) < (it.uWidth + uWidth) * 0.6f
        }
        if (nearDoor >= 0) return zone
        // Remove furniture that would block the passage
        existing.removeAll { !it.isOpening && it.wallSide == side && abs(objectWallU(it, zone) - u) < uWidth * 0.5f + 0.08f }
        existing.removeAll { it.isOpening && it.wallSide == side && abs(it.uCenter - u) < (it.uWidth + uWidth) * 0.55f }
        val doorH = min(2.1f, zone.height * 0.78f)
        existing.add(
            ReconstructedElement(
                id = linkId,
                kind = "DOOR",
                wallSide = side,
                label = label,
                x = 0f, y = 0f, z = 0f,
                w = uWidth * wallLen,
                h = doorH,
                d = 0.22f,
                uCenter = u,
                uWidth = uWidth,
                vBottom = 0f,
                vHeight = (doorH / zone.height).coerceIn(0.5f, 0.85f),
                colorHex = "#3F3F46"
            )
        )
        return zone.copy(elementsJson = serializeElements(existing))
    }

    /**
     * Keeps furniture flush against its wall when a zone is resized (openings use normalized U and
     * need no change).
     */
    fun reanchorElements(json: String, oldWidth: Float, oldLength: Float, newWidth: Float, newLength: Float): String {
        if (abs(oldWidth - newWidth) < 1e-3f && abs(oldLength - newLength) < 1e-3f) return json
        val elements = parseElements(json)
        if (elements.isEmpty()) return json
        val ohw = max(0.1f, oldWidth * 0.5f)
        val ohl = max(0.1f, oldLength * 0.5f)
        val nhw = newWidth * 0.5f
        val nhl = newLength * 0.5f
        val moved = elements.map { el ->
            if (el.isOpening) {
                el
            } else {
                when (el.wallSide) {
                    "FRONTAL" -> el.copy(x = el.x / ohw * nhw, z = -nhl + (el.z + ohl))
                    "TRASERA" -> el.copy(x = el.x / ohw * nhw, z = nhl - (ohl - el.z))
                    "IZQUIERDA" -> el.copy(x = -nhw + (el.x + ohw), z = el.z / ohl * nhl)
                    "DERECHA" -> el.copy(x = nhw - (ohw - el.x), z = el.z / ohl * nhl)
                    else -> el.copy(x = el.x / ohw * nhw, z = el.z / ohl * nhl)
                }
            }
        }
        return serializeElements(moved)
    }

    private fun objectWallU(obj: ReconstructedElement, zone: SpatialZoneEntity): Float {
        val hw = max(0.1f, zone.width * 0.5f)
        val hl = max(0.1f, zone.length * 0.5f)
        return when (obj.wallSide) {
            "FRONTAL" -> (obj.x / hw + 1f) * 0.5f
            "TRASERA" -> (-obj.x / hw + 1f) * 0.5f
            "IZQUIERDA" -> (-obj.z / hl + 1f) * 0.5f
            "DERECHA" -> (obj.z / hl + 1f) * 0.5f
            else -> 0.5f
        }
    }

    /**
     * Zone-local placement for an object of size [along] x [depth] standing against [side] at the
     * normalized wall coordinate [wallU] (same U convention as the viewer's wall panels).
     */
    private fun placeAgainstWall(side: String, wallU: Float, along: Float, depth: Float, hw: Float, hl: Float): Quad4 {
        val inset = 0.10f
        val t = wallU.coerceIn(0f, 1f) - 0.5f
        return when (side) {
            "FRONTAL" -> Quad4(
                clampCentered(t * hw * 2f, hw - along * 0.5f - 0.14f),
                -hl + depth * 0.5f + inset,
                along,
                depth
            )
            "TRASERA" -> Quad4(
                clampCentered(-t * hw * 2f, hw - along * 0.5f - 0.14f),
                hl - depth * 0.5f - inset,
                along,
                depth
            )
            "IZQUIERDA" -> Quad4(
                -hw + depth * 0.5f + inset,
                clampCentered(-t * hl * 2f, hl - along * 0.5f - 0.14f),
                depth,
                along
            )
            else -> Quad4(
                hw - depth * 0.5f - inset,
                clampCentered(t * hl * 2f, hl - along * 0.5f - 0.14f),
                depth,
                along
            )
        }
    }

    /** coerceIn that never throws: when the bounds cross (tiny zones) the upper bound wins. */
    private fun Float.clampSafe(lo: Float, hi: Float): Float = if (lo <= hi) coerceIn(lo, hi) else hi

    private fun clampCentered(v: Float, limit: Float): Float {
        val l = max(0f, limit)
        return v.coerceIn(-l, l)
    }

    /**
     * Iterative 2D XZ AABB minimum-translation-vector solver. Guarantees that no two zones on the
     * same floor level overlap (including wall thickness clearance).
     */
    fun resolveZoneOverlaps(zones: List<SpatialZoneEntity>, maxIterations: Int = 64): List<SpatialZoneEntity> {
        if (zones.size <= 1) return zones
        val mutable = zones.toMutableList()
        val floorGroups = mutable.indices.groupBy { mutable[it].floorLevel }

        for ((_, indices) in floorGroups) {
            if (indices.size <= 1) continue
            for (iteration in 0 until maxIterations) {
                var movedAny = false
                for (aPos in indices.indices) {
                    val i = indices[aPos]
                    for (bPos in (aPos + 1) until indices.size) {
                        val j = indices[bPos]
                        val za = mutable[i]
                        val zb = mutable[j]
                        val (haX, haZ) = rotatedHalfExtents(za.width, za.length, za.headingDeg)
                        val (hbX, hbZ) = rotatedHalfExtents(zb.width, zb.length, zb.headingDeg)
                        var dx = zb.originX - za.originX
                        var dz = zb.originZ - za.originZ
                        if (abs(dx) < 1e-4f && abs(dz) < 1e-4f) {
                            // Perfectly coincident: separate deterministically along X
                            dx = 1e-3f
                        }
                        val overlapX = haX + hbX + WALL_CLEARANCE_METERS - abs(dx)
                        val overlapZ = haZ + hbZ + WALL_CLEARANCE_METERS - abs(dz)
                        if (overlapX > 0.005f && overlapZ > 0.005f) {
                            movedAny = true
                            // Earlier zones stay more anchored than later ones
                            if (overlapX <= overlapZ) {
                                val dir = if (dx >= 0f) 1f else -1f
                                val push = overlapX + 0.02f
                                mutable[i] = za.copy(originX = za.originX - dir * push * 0.25f)
                                mutable[j] = zb.copy(originX = zb.originX + dir * push * 0.75f)
                            } else {
                                val dir = if (dz >= 0f) 1f else -1f
                                val push = overlapZ + 0.02f
                                mutable[i] = za.copy(originZ = za.originZ - dir * push * 0.25f)
                                mutable[j] = zb.copy(originZ = zb.originZ + dir * push * 0.75f)
                            }
                        }
                    }
                }
                if (!movedAny) break
            }
            settleRemainingOverlaps(mutable, indices)
        }
        return mutable
    }

    /**
     * Fallback for crowded layouts the iterative solver could not untangle: zones are re-placed one by
     * one, each sliding along +X past whatever already-settled zone it still touches. Terminates
     * because every slide moves a zone strictly beyond another zone's right edge.
     */
    private fun settleRemainingOverlaps(zones: MutableList<SpatialZoneEntity>, indices: List<Int>) {
        val settled = ArrayList<Int>(indices.size)
        for (i in indices) {
            var guard = 0
            while (guard++ <= indices.size * indices.size + 4) {
                val blocker = settled.firstOrNull { zonesOverlap(zones[it], zones[i]) } ?: break
                val (hbX, _) = rotatedHalfExtents(zones[blocker].width, zones[blocker].length, zones[blocker].headingDeg)
                val (hiX, _) = rotatedHalfExtents(zones[i].width, zones[i].length, zones[i].headingDeg)
                zones[i] = zones[i].copy(originX = zones[blocker].originX + hbX + hiX + WALL_CLEARANCE_METERS + 0.02f)
            }
            settled.add(i)
        }
    }

    /** True when the two zones' footprints (plus wall clearance) intersect. */
    fun zonesOverlap(a: SpatialZoneEntity, b: SpatialZoneEntity, clearance: Float = WALL_CLEARANCE_METERS): Boolean {
        if (a.floorLevel != b.floorLevel) return false
        val (haX, haZ) = rotatedHalfExtents(a.width, a.length, a.headingDeg)
        val (hbX, hbZ) = rotatedHalfExtents(b.width, b.length, b.headingDeg)
        return haX + hbX + clearance - abs(b.originX - a.originX) > 0.005f &&
            haZ + hbZ + clearance - abs(b.originZ - a.originZ) > 0.005f
    }

    fun rotatedHalfExtents(width: Float, length: Float, headingDeg: Float): Pair<Float, Float> {
        val rad = Math.toRadians(headingDeg.toDouble())
        val c = abs(cos(rad)).toFloat()
        val s = abs(sin(rad)).toFloat()
        val hx = (width * c + length * s) * 0.5f
        val hz = (width * s + length * c) * 0.5f
        return hx to hz
    }

    fun serializeDepthGrid(grid: IntArray): String {
        val arr = JSONArray()
        for (v in grid) arr.put(v.coerceIn(0, 255))
        return arr.toString()
    }

    // ---------------------------------------------------------------------------------------------
    // Detectors
    // ---------------------------------------------------------------------------------------------

    private class VanishingPoint(val x: Float, val y: Float, val strength: Float, val leftShare: Float)

    /**
     * Votes for the vanishing point: every oblique edge pixel defines a line (perpendicular to its
     * gradient) and votes for candidate points lying on it. The winner is the point most lines meet.
     */
    private fun estimateVanishingPoint(gx: FloatArray, gy: FloatArray, mag: FloatArray, w: Int, h: Int): VanishingPoint {
        val candCols = 21
        val candRows = 15
        val candX = FloatArray(candCols) { (-0.25f + 1.5f * it / (candCols - 1)) * w }
        val candY = FloatArray(candRows) { (0.05f + 0.9f * it / (candRows - 1)) * h }
        val votes = FloatArray(candCols * candRows)
        val leftVotes = FloatArray(candCols * candRows)
        var totalWeight = 0f
        val step = if (w * h > 20000) 2 else 1
        val cosThreshold = 0.985f

        var y = 1
        while (y < h - 1) {
            var x = 1
            while (x < w - 1) {
                val idx = y * w + x
                val m = mag[idx]
                if (m > 0.25f) {
                    // Edge direction is perpendicular to the gradient
                    val dx = -gy[idx] / m
                    val dy = gx[idx] / m
                    val adx = abs(dx)
                    val ady = abs(dy)
                    // Oblique only (15..75 degrees): vertical and horizontal lines carry no VP info here
                    if (adx > 0.26f && ady > 0.26f) {
                        totalWeight += m
                        for (cy in 0 until candRows) {
                            val vy = candY[cy] - y
                            for (cx in 0 until candCols) {
                                val vx = candX[cx] - x
                                val len = sqrt(vx * vx + vy * vy)
                                if (len < 4f) continue
                                val cosA = abs(dx * vx + dy * vy) / len
                                if (cosA > cosThreshold) {
                                    val vote = m * (cosA - cosThreshold) / (1f - cosThreshold)
                                    val c = cy * candCols + cx
                                    votes[c] += vote
                                    if (x < candX[cx]) leftVotes[c] += vote
                                }
                            }
                        }
                    }
                }
                x += step
            }
            y += step
        }

        if (totalWeight < 1e-3f) return VanishingPoint(0.5f, 0.5f, 0f, 0.5f)
        var best = 0
        for (c in 1 until votes.size) if (votes[c] > votes[best]) best = c
        val bx = best % candCols
        val by = best / candCols
        // Normalize: a perfect VP collects ~half of each voting line's max weight on average
        val strength = (votes[best] / (totalWeight * 0.5f)).coerceIn(0f, 1f)
        val leftShare = if (votes[best] > 1e-6f) leftVotes[best] / votes[best] else 0.5f
        return VanishingPoint(candX[bx] / w, candY[by] / h, strength, leftShare)
    }

    private class Seam(val row: Int, val found: Boolean)

    private fun computeRowMeanColors(pixels: IntArray, w: Int, h: Int): Array<FloatArray> {
        val out = Array(h) { FloatArray(3) }
        val x0 = (w * 0.1f).toInt()
        val x1 = max(x0 + 1, (w * 0.9f).toInt())
        for (y in 0 until h) {
            var r = 0f
            var g = 0f
            var b = 0f
            val off = y * w
            for (x in x0 until x1) {
                val c = pixels[off + x]
                r += PixelMath.red(c)
                g += PixelMath.green(c)
                b += PixelMath.blue(c)
            }
            val cnt = (x1 - x0).toFloat()
            out[y][0] = r / cnt / 255f
            out[y][1] = g / cnt / 255f
            out[y][2] = b / cnt / 255f
        }
        return out
    }

    /**
     * Finds the strongest horizontal boundary between [fromNorm] and [toNorm] of the image height,
     * combining horizontal edge energy with the color contrast between the bands above and below.
     */
    private fun findSeam(rowEnergy: FloatArray, rowColor: Array<FloatArray>, h: Int, fromNorm: Float, toNorm: Float): Seam {
        val k = max(2, h / 20)
        val y0 = max(k, (h * fromNorm).toInt())
        val y1 = min(h - k - 1, (h * toNorm).toInt())
        if (y1 <= y0) return Seam((h * (fromNorm + toNorm) / 2f).toInt().coerceIn(0, h - 1), false)

        var medianEnergy: Float
        run {
            val sorted = rowEnergy.copyOfRange(1, max(2, h - 1)).sorted()
            medianEnergy = sorted[sorted.size / 2]
        }
        var bestRow = (y0 + y1) / 2
        var bestScore = -1f
        var bestContrast = 0f
        var bestEnergy = 0f
        for (y in y0..y1) {
            val energy = (rowEnergy[y] + 0.5f * rowEnergy[y - 1] + 0.5f * rowEnergy[y + 1]) / 2f
            var dr = 0f
            var dg = 0f
            var db = 0f
            for (t in 1..k) {
                dr += rowColor[y + t - 1][0] - rowColor[y - t][0]
                dg += rowColor[y + t - 1][1] - rowColor[y - t][1]
                db += rowColor[y + t - 1][2] - rowColor[y - t][2]
            }
            val contrast = sqrt((dr * dr + dg * dg + db * db) / 3f) / k
            val score = energy * 1.0f + contrast * 2.2f
            if (score > bestScore) {
                bestScore = score
                bestRow = y
                bestContrast = contrast
                bestEnergy = energy
            }
        }
        val found = bestContrast > 0.045f || (bestEnergy > 0.06f && bestEnergy > medianEnergy * 2.2f)
        return Seam(bestRow, found)
    }

    private fun inferSurfaceSide(
        seamsFound: Boolean,
        edgeDensity: Float,
        verticalRatio: Float,
        vp: VanishingPoint,
        meanLuma: Float,
        meanSat: Float,
    ): String {
        // Conservative: only flag pure floor/ceiling close-ups when perspective evidence is strong.
        if (seamsFound || edgeDensity < 0.05f || vp.strength < 0.35f || verticalRatio > 0.60f) return "FRONTAL"
        return when {
            vp.y < 0.12f -> "SUELO" // floor lines converge above the frame: camera pointing down
            vp.y > 0.88f && meanLuma > 0.55f && meanSat < 0.25f -> "TECHO"
            else -> "FRONTAL"
        }
    }

    /**
     * Sky = a smooth, bluish top band that is bright in absolute terms and clearly brighter than the
     * photo as a whole (daylight sky is the brightest region outdoors). Pale blue painted walls have
     * the same hue but not that brightness margin, so they stay indoors.
     */
    private fun isSkyLike(pixels: IntArray, gradMag: FloatArray, w: Int, h: Int, meanLuma: Float): Boolean {
        val yEnd = max(1, h / 4)
        var r = 0L
        var g = 0L
        var b = 0L
        var grad = 0f
        var cnt = 0
        for (y in 0 until yEnd) {
            val off = y * w
            for (x in 0 until w) {
                val c = pixels[off + x]
                r += PixelMath.red(c)
                g += PixelMath.green(c)
                b += PixelMath.blue(c)
                grad += gradMag[off + x]
                cnt++
            }
        }
        if (cnt == 0) return false
        val mr = r.toFloat() / cnt
        val mg = g.toFloat() / cnt
        val mb = b.toFloat() / cnt
        val lum = (0.299f * mr + 0.587f * mg + 0.114f * mb) / 255f
        val meanGrad = grad / cnt
        return mb > mr + 18f && mb >= mg && lum > 0.62f && lum > meanLuma + 0.10f && meanGrad < 0.10f
    }

    private fun average(arr: FloatArray): Float {
        if (arr.isEmpty()) return 0f
        var s = 0f
        for (v in arr) s += v
        return s / arr.size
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
        val y0 = (h * yStartNorm).toInt().coerceIn(0, h - 1)
        val y1 = (h * yEndNorm).toInt().coerceIn(y0 + 1, h)
        val bandH = max(1, y1 - y0)

        for (gy in 0 until GRID_SIZE) {
            val py0 = y0 + (gy * bandH) / GRID_SIZE
            val py1 = max(py0 + 1, y0 + ((gy + 1) * bandH) / GRID_SIZE)
            val vNorm = gy.toFloat() / (GRID_SIZE - 1)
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
                // Dark shadowed cavities recess (<0); bright detailed foreground protrudes (>0)
                val shadeCue = (cellLum - meanWallLuma) * 0.85f
                val edgeRelief = (cellGrad - 0.16f) * 0.65f
                val satCue = (cellSat - 0.22f) * 0.30f
                val lowerForegroundBias = (vNorm - 0.5f) * 0.22f
                raw[gy * GRID_SIZE + gx] = shadeCue + edgeRelief + satCue + lowerForegroundBias
            }
        }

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

        // Flat walls stay flat: the range floor keeps tiny noise from being stretched to full relief
        val range = max(0.25f, maxV - minV)
        val mid = (minV + maxV) * 0.5f
        val out = IntArray(GRID_SIZE * GRID_SIZE)
        for (i in smooth.indices) {
            val norm01 = (0.5f + (smooth[i] - mid) / range).coerceIn(0f, 1f)
            out[i] = (norm01 * 255f).roundToInt().coerceIn(0, 255)
        }
        return out
    }

    private class Opening(val found: Boolean, val u: Float, val width: Float)

    private fun detectDoorway(
        luma: FloatArray,
        gradMag: FloatArray,
        w: Int,
        h: Int,
        ceilSplitY: Float,
        floorSplitY: Float,
        meanLuma: Float,
    ): Opening {
        val yTop = (h * (ceilSplitY + (floorSplitY - ceilSplitY) * 0.16f)).toInt().coerceIn(1, h - 2)
        val yBot = (h * floorSplitY).toInt().coerceIn(yTop + 1, h - 1)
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

        val winW = max(3, (w * 0.20f).toInt())
        var bestX = -1
        var bestScore = 0f
        val xStart = max(1, (w * 0.14f).toInt())
        val xEnd = min(w - 2 - winW, (w * 0.86f - winW).toInt())
        for (x in xStart..xEnd) {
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
            Opening(true, (bestX + winW * 0.5f) / w.toFloat(), (winW.toFloat() / w).coerceIn(0.18f, 0.30f))
        } else {
            Opening(false, 0.5f, 0.22f)
        }
    }

    private fun detectWindow(
        luma: FloatArray,
        sat: FloatArray,
        w: Int,
        h: Int,
        ceilSplitY: Float,
        floorSplitY: Float,
        meanLuma: Float,
    ): Opening {
        val yTop = (h * (ceilSplitY + (floorSplitY - ceilSplitY) * 0.10f)).toInt().coerceIn(1, h - 2)
        val yBot = (h * (ceilSplitY + (floorSplitY - ceilSplitY) * 0.62f)).toInt().coerceIn(yTop + 1, h - 1)

        val winW = max(3, (w * 0.24f).toInt())
        var bestX = -1
        var bestScore = 0f
        val xStart = max(0, (w * 0.12f).toInt())
        val xEnd = min(w - winW, (w * 0.88f - winW).toInt())
        var x = xStart
        while (x <= xEnd) {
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
            if (avgBright > 0.58f && delta > 0.17f) {
                val score = delta * 1.5f + avgLowSat * 0.25f
                if (score > bestScore) {
                    bestScore = score
                    bestX = x
                }
            }
            x += 2
        }
        return if (bestX >= 0 && bestScore > 0.32f) {
            Opening(true, (bestX + winW * 0.5f) / w.toFloat(), (winW.toFloat() / w).coerceIn(0.20f, 0.38f))
        } else {
            Opening(false, 0.5f, 0.26f)
        }
    }

    private fun detectForegroundObjects(
        pixels: IntArray,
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
        val yEnd = (h * min(0.92f, floorSplitY + 0.06f)).toInt().coerceIn(yStart + 1, h)
        val results = mutableListOf<SalientObjectCandidate>()

        for (s in 0 until slots) {
            val uCenter = (s + 0.5f) / slots.toFloat()
            if (doorwayU >= 0f && abs(uCenter - doorwayU) < 0.18f) continue

            val x0 = (s * w) / slots
            val x1 = max(x0 + 1, ((s + 1) * w) / slots)
            var rSum = 0L
            var gSum = 0L
            var bSum = 0L
            var colorDiffSum = 0f
            var gradSum = 0f
            var cnt = 0
            for (y in yStart until yEnd) {
                val off = y * w
                for (x in x0 until x1) {
                    val px = pixels[off + x]
                    val r = PixelMath.red(px)
                    val g = PixelMath.green(px)
                    val b = PixelMath.blue(px)
                    rSum += r; gSum += g; bSum += b
                    colorDiffSum += (abs(r - wallRgb[0]) + abs(g - wallRgb[1]) + abs(b - wallRgb[2])) / (3f * 255f)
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

                val upperY0 = (h * ceilSplitY).toInt().coerceIn(0, max(0, yStart - 1))
                var upperDiff = 0f
                var uCnt = 0
                for (y in upperY0 until yStart) {
                    val off = y * w
                    for (x in x0 until x1) {
                        val px = pixels[off + x]
                        upperDiff += (abs(PixelMath.red(px) - wallRgb[0]) + abs(PixelMath.green(px) - wallRgb[1]) +
                            abs(PixelMath.blue(px) - wallRgb[2])) / (3f * 255f)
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
                        colorHex = PixelMath.hex(r, g, b),
                        prominence = prominence
                    )
                )
            }
        }
        return results.sortedByDescending { it.prominence }.take(2)
    }

    /**
     * Band average with one trimming pass: pixels far from the first mean (furniture, frames,
     * shadows) are discarded so the result reflects the dominant surface color.
     */
    private fun robustBandAverageRgb(
        pixels: IntArray, w: Int, h: Int,
        y0Norm: Float, y1Norm: Float, x0Norm: Float, x1Norm: Float,
    ): IntArray {
        val x0 = (w * x0Norm).toInt().coerceIn(0, w - 1)
        val x1 = (w * x1Norm).toInt().coerceIn(x0 + 1, w)
        val y0 = (h * y0Norm).toInt().coerceIn(0, h - 1)
        val y1 = (h * y1Norm).toInt().coerceIn(y0 + 1, h)
        var r = 0L
        var g = 0L
        var b = 0L
        var cnt = 0
        for (y in y0 until y1) {
            val off = y * w
            for (x in x0 until x1) {
                val px = pixels[off + x]
                r += PixelMath.red(px); g += PixelMath.green(px); b += PixelMath.blue(px)
                cnt++
            }
        }
        if (cnt == 0) return intArrayOf(96, 102, 112)
        val mr = r.toFloat() / cnt
        val mg = g.toFloat() / cnt
        val mb = b.toFloat() / cnt

        var tr = 0L
        var tg = 0L
        var tb = 0L
        var tc = 0
        val limit = 48f
        for (y in y0 until y1) {
            val off = y * w
            for (x in x0 until x1) {
                val px = pixels[off + x]
                val pr = PixelMath.red(px)
                val pg = PixelMath.green(px)
                val pb = PixelMath.blue(px)
                if (abs(pr - mr) + abs(pg - mg) + abs(pb - mb) < limit * 3f) {
                    tr += pr; tg += pg; tb += pb
                    tc++
                }
            }
        }
        return if (tc >= cnt / 4 && tc > 0) {
            intArrayOf((tr / tc).toInt(), (tg / tc).toInt(), (tb / tc).toInt())
        } else {
            intArrayOf(mr.roundToInt(), mg.roundToInt(), mb.roundToInt())
        }
    }

    fun describeMaterialFromRgb(prefix: String, rgb: IntArray): String {
        val r = rgb[0]
        val g = rgb[1]
        val b = rgb[2]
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

    private data class Quad4(val a: Float, val b: Float, val c: Float, val d: Float)
    private data class QuadObj(val kind: String, val label: String, val hNorm: Float, val wNorm: Float)
}
