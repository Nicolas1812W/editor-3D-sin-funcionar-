package com.example.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.Log
import com.example.ai.ArchitecturalVisionAnalyzer
import com.example.data.db.ProjectPhotoEntity
import com.example.data.db.SpatialZoneEntity
import com.example.ui.theme.ZonePaletteHex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

private const val TAG = "SpatialPhotoEngine"

/**
 * Progress snapshot emitted during multi-stage +100 photo batch ingestion.
 */
data class BatchProgress(
    val stageTitle: String,
    val detail: String,
    val processedCount: Int,
    val totalCount: Int,
    val skippedCount: Int = 0,
    val aiWarning: String? = null,
) {
    val fraction: Float
        get() = if (totalCount <= 0) 0f else (processedCount.toFloat() / totalCount.toFloat()).coerceIn(0f, 1f)
}

data class BatchIngestionResult(
    val updatedZones: List<SpatialZoneEntity>,
    val addedPhotos: List<ProjectPhotoEntity>,
    val skippedInvalidCount: Int,
    val aiWarning: String? = null,
)

/**
 * Local visual descriptor computed on a compact 160x160 working buffer so +100
 * high-resolution photos can be analyzed rapidly on-device without OutOfMemory crashes.
 */
data class LocalVisualFeatures(
    val sharpnessScore: Float,
    val edgeDensity: Float,
    val cornerDensity: Float,
    val dominantHue: Float,
    val vanishingX: Float,
    val vanishingY: Float,
    val leftEdgeEnergy: Float,
    val rightEdgeEnergy: Float,
    val topLuminance: Float,
    val bottomLuminance: Float,
    val verticalLineRatio: Float,
    val inferredSide: String,
    val inferredZoneType: String,
    val featureVector: FloatArray, // 25-dim L2-normalized descriptor (16 HSV + 9 spatial grid)
)

/**
 * Fast On-Device Geometric Photogrammetry & Architectural Spatial Topology Engine.
 *
 * Pipeline guarantees:
 * 1. Universal multi-format decoding (JPG, PNG, WEBP, HEIC/HEIF, AVIF, BMP, GIF, DNG/RAW)
 *    with strict anti-OOM downsampling and immediate Bitmap recycling.
 * 2. Pure on-device geometric CV per photo: horizon & ceiling/floor seam extraction,
 *    rectified wall/floor/ceiling texture slicing, 16x16 monocular depth relief field,
 *    doorway/window detection, and foreground 3D volumetric object reconstruction.
 * 3. Balanced multi-photo wall distribution across FRONTAL, IZQUIERDA, DERECHA, TRASERA
 *    so every photo contributes to a distinct textured 3D wall bay rather than overwriting one plane.
 * 4. Iterative 2D XZ collision solver (resolveZoneOverlaps) guaranteeing zero overlapping
 *    rooms or Z-fighting when rotating 360 degrees.
 */
class SpatialPhotogrammetryEngine(
    private val context: Context,
    @Suppress("unused") private val visionAnalyzer: ArchitecturalVisionAnalyzer,
) {

    companion object {
        private const val BATCH_SIZE = 4
        private const val TEXTURE_MAX_DIM = 512
        private const val SURFACE_TILE_DIM = 256
        private const val THUMB_MAX_DIM = 256
        private const val ANALYSIS_DIM = 160
        private const val DECODE_WORK_MAX_DIM = 768
        private const val CONTINUITY_THRESHOLD = 0.64f
        private const val EXISTING_ZONE_MATCH_THRESHOLD = 0.74f
        private const val BLUR_SHARPNESS_THRESHOLD = 14.0f
    }

    suspend fun ingestPhotoBatch(
        projectId: String,
        uris: List<Uri>,
        existingZones: List<SpatialZoneEntity>,
        existingPhotos: List<ProjectPhotoEntity>,
        onProgress: (BatchProgress) -> Unit,
    ): BatchIngestionResult = withContext(Dispatchers.Default) {
        val total = uris.size
        val zonesMutable = existingZones.toMutableList()
        val existingPhotoVectors = existingPhotos.groupBy { it.zoneId }.mapValues { (_, photos) ->
            averageFeatureVectors(photos.map { parseFeatureVector(it.featureVectorJson) })
        }.toMutableMap()

        // Track side assignments per zone so multiple photos distribute cleanly across all 4 walls
        val sideCountsByZone = mutableMapOf<String, MutableMap<String, Int>>()
        for (p in existingPhotos) {
            val map = sideCountsByZone.getOrPut(p.zoneId) { mutableMapOf() }
            map[p.assignedSide] = (map[p.assignedSide] ?: 0) + 1
        }

        val projectDir = File(context.filesDir, "projects/$projectId")
        val texturesDir = File(projectDir, "textures").apply { mkdirs() }
        val thumbsDir = File(projectDir, "thumbs").apply { mkdirs() }

        val newPhotos = mutableListOf<ProjectPhotoEntity>()
        var skippedInvalid = 0
        var processed = 0
        var lastFeatureVector: FloatArray? = existingPhotos.lastOrNull()?.let { parseFeatureVector(it.featureVectorJson) }
        var currentZone: SpatialZoneEntity? = zonesMutable.lastOrNull()
        var sequenceCounter = (existingPhotos.maxOfOrNull { it.sequenceIndex } ?: -1) + 1

        onProgress(
            BatchProgress(
                stageTitle = "1/4 Decodificando fotos multi-formato",
                detail = "Preparando $total fotografías en motor geométrico local...",
                processedCount = 0,
                totalCount = total
            )
        )

        val chunks = uris.chunked(BATCH_SIZE)
        for (chunk in chunks) {
            currentCoroutineContext().ensureActive()

            for (uri in chunk) {
                currentCoroutineContext().ensureActive()

                val decoded = decodeWorkingBitmap(uri)
                if (decoded == null) {
                    skippedInvalid++
                    processed++
                    onProgress(
                        BatchProgress(
                            stageTitle = "1/4 Decodificando lote",
                            detail = "Archivo omitido por formato no válido o corrupto ($processed/$total)",
                            processedCount = processed,
                            totalCount = total,
                            skippedCount = skippedInvalid
                        )
                    )
                    continue
                }

                // Stage 2: Fast on-device geometric CV (horizon, seams, 16x16 relief map, openings & 3D objects)
                onProgress(
                    BatchProgress(
                        stageTitle = "2/4 Analizando horizonte, relieve 3D y objetos",
                        detail = "Extrayendo mapa de profundidad 16×16 y aberturas (${processed + 1}/$total)",
                        processedCount = processed,
                        totalCount = total,
                        skippedCount = skippedInvalid
                    )
                )

                val analysisBmp = Bitmap.createScaledBitmap(decoded.workingBitmap, ANALYSIS_DIM, ANALYSIS_DIM, true)
                val analysis = GeometricReconstructionAnalyzer.analyzePhoto(analysisBmp)
                analysisBmp.recycle()
                val features = analysis.features

                // Evaluate continuity against immediate previous frame & existing zones
                val prevSim = lastFeatureVector?.let { cosineSimilarity(it, features.featureVector) } ?: 0f
                val bestExistingMatch = existingPhotoVectors.entries
                    .map { (zoneId, avgVec) -> zoneId to cosineSimilarity(avgVec, features.featureVector) }
                    .maxByOrNull { it.second }

                val continuityScore: Float
                var assignedZone: SpatialZoneEntity

                if (currentZone != null && prevSim >= CONTINUITY_THRESHOLD) {
                    continuityScore = prevSim
                    assignedZone = expandZoneGeometry(currentZone, analysis)
                    val idx = zonesMutable.indexOfFirst { it.id == assignedZone.id }
                    if (idx >= 0) zonesMutable[idx] = assignedZone
                    currentZone = assignedZone
                } else if (bestExistingMatch != null && bestExistingMatch.second >= EXISTING_ZONE_MATCH_THRESHOLD) {
                    continuityScore = bestExistingMatch.second
                    val matched = zonesMutable.first { it.id == bestExistingMatch.first }
                    assignedZone = expandZoneGeometry(matched, analysis)
                    val idx = zonesMutable.indexOfFirst { it.id == assignedZone.id }
                    if (idx >= 0) zonesMutable[idx] = assignedZone
                    currentZone = assignedZone
                } else {
                    continuityScore = prevSim
                    val isAdjacent = prevSim >= 0.42f && currentZone != null
                    val created = createNewSpatialZone(
                        projectId = projectId,
                        existingZones = zonesMutable,
                        parentZone = if (isAdjacent) currentZone else null,
                        analysis = analysis
                    )
                    zonesMutable.add(created)
                    assignedZone = created
                    currentZone = created
                }

                // Balanced multi-photo wall assignment across all 4 walls (plus floor/ceiling closeups)
                val zoneSideMap = sideCountsByZone.getOrPut(assignedZone.id) { mutableMapOf() }
                val assignedSide = resolveBalancedWallSide(
                    inferredSide = features.inferredSide,
                    zoneSideCounts = zoneSideMap
                )
                zoneSideMap[assignedSide] = (zoneSideMap[assignedSide] ?: 0) + 1

                // Stage 3: Slice & persist clean rectified textures (wall band + floor tile + ceiling tile) & thumb
                onProgress(
                    BatchProgress(
                        stageTitle = "3/4 Extrayendo texturas rectificadas",
                        detail = "Recortando muro, suelo y techo para ${assignedZone.name} (${processed + 1}/$total)",
                        processedCount = processed,
                        totalCount = total,
                        skippedCount = skippedInvalid
                    )
                )

                val photoId = UUID.randomUUID().toString()
                val wallTexFile = File(texturesDir, "${photoId}_wall.jpg")
                val floorTexFile = File(texturesDir, "${photoId}_floor.jpg")
                val ceilTexFile = File(texturesDir, "${photoId}_ceil.jpg")
                val thumbFile = File(thumbsDir, "$photoId.jpg")

                GeometricReconstructionAnalyzer.sliceAndSaveRectifiedTextures(
                    src = decoded.workingBitmap,
                    ceilSplitY = analysis.ceilSplitY,
                    floorSplitY = analysis.floorSplitY,
                    assignedSide = assignedSide,
                    wallOutFile = wallTexFile,
                    floorOutFile = floorTexFile,
                    ceilingOutFile = ceilTexFile,
                    wallMaxDim = TEXTURE_MAX_DIM,
                    surfaceMaxDim = SURFACE_TILE_DIM
                )

                val thumbBmp = scaleMaintainingAspect(decoded.workingBitmap, THUMB_MAX_DIM)
                FileOutputStream(thumbFile).use { out ->
                    thumbBmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
                }
                if (thumbBmp !== decoded.workingBitmap) thumbBmp.recycle()
                decoded.workingBitmap.recycle()

                // Merge detected doorways, windows, and 3D interior volumes into the zone
                val zoneWithElements = GeometricReconstructionAnalyzer.mergeDetectedElementsIntoZone(
                    zone = assignedZone,
                    assignedSide = assignedSide,
                    analysis = analysis,
                    photoSeq = sequenceCounter
                )
                val zoneIdx = zonesMutable.indexOfFirst { it.id == zoneWithElements.id }
                if (zoneIdx >= 0) zonesMutable[zoneIdx] = zoneWithElements
                assignedZone = zoneWithElements
                currentZone = zoneWithElements

                val segIndex = (zoneSideMap[assignedSide] ?: 1) - 1
                val meshSegments = buildLinkedSegmentIds(assignedZone.id, assignedSide, segIndex)
                val isBlurry = features.sharpnessScore < BLUR_SHARPNESS_THRESHOLD
                val materialsSummary = "${analysis.floorMaterialHint} · ${analysis.wallMaterialHint}"

                val photoEntity = ProjectPhotoEntity(
                    id = photoId,
                    projectId = projectId,
                    zoneId = assignedZone.id,
                    fileName = decoded.fileName,
                    texturePath = wallTexFile.absolutePath,
                    thumbPath = thumbFile.absolutePath,
                    floorTexturePath = floorTexFile.absolutePath,
                    ceilingTexturePath = ceilTexFile.absolutePath,
                    depthGridJson = GeometricReconstructionAnalyzer.serializeDepthGrid(analysis.depthGrid),
                    horizonY = analysis.horizonY,
                    floorSplitY = analysis.floorSplitY,
                    ceilSplitY = analysis.ceilSplitY,
                    widthPx = decoded.origWidth,
                    heightPx = decoded.origHeight,
                    assignedSide = assignedSide,
                    continuityScore = continuityScore,
                    sharpnessScore = features.sharpnessScore,
                    dominantHue = features.dominantHue,
                    edgeDensity = features.edgeDensity,
                    vanishingX = features.vanishingX,
                    vanishingY = features.vanishingY,
                    featureVectorJson = serializeFeatureVector(features.featureVector),
                    meshSegmentIdsJson = JSONArray(meshSegments).toString(),
                    aiZoneLabel = assignedZone.name,
                    aiMaterialsSummary = materialsSummary,
                    aiSummary = buildLocalGeometricSummary(assignedZone.zoneType, assignedSide, analysis),
                    hasDoorway = analysis.hasDoorway,
                    hasWindow = analysis.hasWindow,
                    isBlurry = isBlurry,
                    sequenceIndex = sequenceCounter++,
                    createdAt = System.currentTimeMillis()
                )

                newPhotos.add(photoEntity)
                lastFeatureVector = features.featureVector

                val prevVec = existingPhotoVectors[assignedZone.id]
                existingPhotoVectors[assignedZone.id] = if (prevVec == null) {
                    features.featureVector
                } else {
                    averageFeatureVectors(listOf(prevVec, features.featureVector))
                }

                processed++
                onProgress(
                    BatchProgress(
                        stageTitle = "4/4 Ensamblando malla volumétrica sin colisiones",
                        detail = "Procesadas $processed de $total fotos · ${zonesMutable.size} zonas 3D",
                        processedCount = processed,
                        totalCount = total,
                        skippedCount = skippedInvalid
                    )
                )
            }
        }

        // Final collision-free 2D XZ pass guaranteeing zero overlapping zones or wall clipping
        val resolvedZones = GeometricReconstructionAnalyzer.resolveZoneOverlaps(zonesMutable)

        BatchIngestionResult(
            updatedZones = resolvedZones,
            addedPhotos = newPhotos,
            skippedInvalidCount = skippedInvalid,
            aiWarning = null
        )
    }

    /**
     * Recomputes zone dimensions and linked mesh segment IDs after deleting a defective photo.
     */
    fun recalculateZoneAfterPhotoRemoval(
        zone: SpatialZoneEntity,
        remainingPhotosInZone: List<ProjectPhotoEntity>
    ): Pair<SpatialZoneEntity, List<ProjectPhotoEntity>> {
        val count = remainingPhotosInZone.size.coerceAtLeast(1)
        val newLength = if (zone.zoneType == "PASILLO" || zone.zoneType == "BIFURCACION") {
            (3.6f + count * 1.15f).coerceIn(3.6f, 22.0f)
        } else {
            (4.0f + count * 0.45f).coerceIn(3.4f, 12.0f)
        }
        val updatedZone = zone.copy(length = newLength)
        val sideCounters = mutableMapOf<String, Int>()
        val updatedPhotos = remainingPhotosInZone.map { photo ->
            val idx = sideCounters[photo.assignedSide] ?: 0
            sideCounters[photo.assignedSide] = idx + 1
            val segs = buildLinkedSegmentIds(zone.id, photo.assignedSide, idx)
            photo.copy(meshSegmentIdsJson = JSONArray(segs).toString())
        }
        return updatedZone to updatedPhotos
    }

    private data class DecodedWorkingImage(
        val fileName: String,
        val origWidth: Int,
        val origHeight: Int,
        val workingBitmap: Bitmap,
    )

    private fun decodeWorkingBitmap(uri: Uri): DecodedWorkingImage? {
        return try {
            val fileName = queryFileName(uri) ?: "imagen_${System.currentTimeMillis()}.jpg"
            val (decodedRaw, origW, origH) = decodeUniversalBitmap(uri) ?: return null
            val workingBitmap = normalizeToOpaqueSoftwareBitmap(decodedRaw)
            if (workingBitmap !== decodedRaw) decodedRaw.recycle()

            DecodedWorkingImage(
                fileName = fileName,
                origWidth = origW.coerceAtLeast(workingBitmap.width),
                origHeight = origH.coerceAtLeast(workingBitmap.height),
                workingBitmap = workingBitmap
            )
        } catch (e: Exception) {
            Log.w(TAG, "Skipping unreadable or corrupted image URI: $uri", e)
            null
        }
    }

    /**
     * Universal multi-format Android image decoder supporting JPG, JPEG, PNG, WEBP, HEIC/HEIF,
     * AVIF, BMP, GIF, DNG/RAW, wide-gamut HDR, Photo Picker URIs, and cloud/SAF streams.
     */
    private fun decodeUniversalBitmap(uri: Uri): Triple<Bitmap, Int, Int>? {
        val resolver = context.contentResolver

        // Strategy 1: Android 9+ native ImageDecoder (HEIC, HEIF, AVIF, WEBP, PNG, JPG, GIF, BMP, DNG + EXIF)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                var origW = 0
                var origH = 0
                val source = ImageDecoder.createSource(resolver, uri)
                val bmp = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    origW = info.size.width
                    origH = info.size.height
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    if (origW > DECODE_WORK_MAX_DIM || origH > DECODE_WORK_MAX_DIM) {
                        val ratio = min(
                            DECODE_WORK_MAX_DIM.toFloat() / max(1, origW),
                            DECODE_WORK_MAX_DIM.toFloat() / max(1, origH)
                        )
                        decoder.setTargetSize(
                            max(1, (origW * ratio).toInt()),
                            max(1, (origH * ratio).toInt())
                        )
                    }
                }
                if (bmp.width > 0 && bmp.height > 0) {
                    return Triple(bmp, origW.takeIf { it > 0 } ?: bmp.width, origH.takeIf { it > 0 } ?: bmp.height)
                }
            } catch (e: Exception) {
                Log.d(TAG, "ImageDecoder direct URI fallback for $uri: ${e.message}")
            }
        }

        // Strategy 2: ParcelFileDescriptor + BitmapFactory (ARGB_8888)
        try {
            resolver.openFileDescriptor(uri, "r")?.use { pfd ->
                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFileDescriptor(pfd.fileDescriptor, null, boundsOpts)
                val origW = boundsOpts.outWidth
                val origH = boundsOpts.outHeight
                if (origW > 0 && origH > 0) {
                    val sampleSize = calculateInSampleSize(origW, origH, DECODE_WORK_MAX_DIM, DECODE_WORK_MAX_DIM)
                    val decodeOpts = BitmapFactory.Options().apply {
                        inSampleSize = sampleSize
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    val bmp = BitmapFactory.decodeFileDescriptor(pfd.fileDescriptor, null, decodeOpts)
                    if (bmp != null && bmp.width > 0 && bmp.height > 0) {
                        return Triple(bmp, origW, origH)
                    }
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "FileDescriptor decode fallback for $uri: ${e.message}")
        }

        // Strategy 3: Single-pass copy to app temp cache (Drive / non-seekable streams)
        var tempFile: File? = null
        return try {
            tempFile = File.createTempFile("scan_img_", ".tmp", context.cacheDir)
            val copied = resolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { output ->
                    input.copyTo(output, bufferSize = 16 * 1024)
                }
                true
            } ?: false
            if (!copied || tempFile.length() == 0L) return null

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    var origW = 0
                    var origH = 0
                    val source = ImageDecoder.createSource(tempFile)
                    val bmp = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        origW = info.size.width
                        origH = info.size.height
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        if (origW > DECODE_WORK_MAX_DIM || origH > DECODE_WORK_MAX_DIM) {
                            val ratio = min(
                                DECODE_WORK_MAX_DIM.toFloat() / max(1, origW),
                                DECODE_WORK_MAX_DIM.toFloat() / max(1, origH)
                            )
                            decoder.setTargetSize(
                                max(1, (origW * ratio).toInt()),
                                max(1, (origH * ratio).toInt())
                            )
                        }
                    }
                    if (bmp.width > 0 && bmp.height > 0) {
                        return Triple(bmp, origW.takeIf { it > 0 } ?: bmp.width, origH.takeIf { it > 0 } ?: bmp.height)
                    }
                } catch (_: Exception) {
                    // Continue to BitmapFactory file decode
                }
            }

            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(tempFile.absolutePath, boundsOpts)
            val origW = boundsOpts.outWidth
            val origH = boundsOpts.outHeight
            if (origW > 0 && origH > 0) {
                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = calculateInSampleSize(origW, origH, DECODE_WORK_MAX_DIM, DECODE_WORK_MAX_DIM)
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val bmp = BitmapFactory.decodeFile(tempFile.absolutePath, decodeOpts)
                if (bmp != null && bmp.width > 0 && bmp.height > 0) {
                    return Triple(bmp, origW, origH)
                }
            }
            null
        } catch (e: Exception) {
            Log.w(TAG, "Temp-file image decode failed for $uri", e)
            null
        } finally {
            tempFile?.delete()
        }
    }

    private fun normalizeToOpaqueSoftwareBitmap(src: Bitmap): Bitmap {
        val needsAlphaFlatten = src.hasAlpha()
        val needsConfigCopy = src.config != Bitmap.Config.ARGB_8888
        if (!needsAlphaFlatten && !needsConfigCopy) return src

        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        if (needsAlphaFlatten) {
            canvas.drawColor(Color.rgb(24, 24, 27))
        }
        canvas.drawBitmap(src, 0f, 0f, null)
        return out
    }

    private fun expandZoneGeometry(
        zone: SpatialZoneEntity,
        analysis: GeometricPhotoAnalysis
    ): SpatialZoneEntity {
        val isCorridor = zone.zoneType == "PASILLO" || zone.zoneType == "BIFURCACION"
        val lengthDelta = if (isCorridor) 1.15f else 0.35f
        val maxLen = if (isCorridor) 22.0f else 10.5f
        val newLength = (zone.length + lengthDelta).coerceAtMost(maxLen)

        return zone.copy(
            length = newLength,
            floorMaterial = if (zone.floorMaterial.startsWith("Pavimento")) analysis.floorMaterialHint else zone.floorMaterial,
            wallMaterial = if (zone.wallMaterial.startsWith("Muro")) analysis.wallMaterialHint else zone.wallMaterial,
            ceilingMaterial = if (zone.ceilingMaterial.startsWith("Techo")) analysis.ceilingMaterialHint else zone.ceilingMaterial,
        )
    }

    private fun createNewSpatialZone(
        projectId: String,
        existingZones: List<SpatialZoneEntity>,
        parentZone: SpatialZoneEntity?,
        analysis: GeometricPhotoAnalysis,
    ): SpatialZoneEntity {
        val index = existingZones.size
        val zoneType = analysis.features.inferredZoneType
        val colorHex = ZonePaletteHex[index % ZonePaletteHex.size]
        val isCorridor = zoneType == "PASILLO" || zoneType == "BIFURCACION"

        // Estimate room proportions geometrically from floor/ceiling seam span
        val wallSpan = (analysis.floorSplitY - analysis.ceilSplitY).coerceIn(0.32f, 0.72f)
        val width = if (isCorridor) 2.3f else (3.8f + (0.72f - wallSpan) * 4.5f).coerceIn(3.6f, 6.8f)
        val length = if (isCorridor) 6.2f else (4.4f + analysis.features.edgeDensity * 2.8f).coerceIn(4.2f, 7.6f)
        val height = (2.55f + wallSpan * 0.95f).coerceIn(2.6f, 3.4f)

        val floorLevel = if (zoneType == "PISO" && existingZones.isNotEmpty()) {
            (existingZones.maxOfOrNull { it.floorLevel } ?: 0) + 1
        } else {
            parentZone?.floorLevel ?: 0
        }

        val (originX, originY, originZ, headingDeg) = if (parentZone != null) {
            val turnDeg = if (zoneType == "BIFURCACION") 90f else 0f
            val newHeading = (parentZone.headingDeg + turnDeg) % 360f
            val rad = Math.toRadians(parentZone.headingDeg.toDouble())
            // Include full 0.44m double-wall clearance so connected rooms never intersect
            val offsetDist = (parentZone.length * 0.5f) + (length * 0.5f) + 0.46f
            val ox = parentZone.originX + (sin(rad) * offsetDist).toFloat()
            val oz = parentZone.originZ - (cos(rad) * offsetDist).toFloat()
            Quad(ox, floorLevel * 3.4f, oz, newHeading)
        } else {
            val col = index % 3
            val row = index / 3
            Quad(col * 9.5f, floorLevel * 3.4f, -row * 9.8f, 0f)
        }

        val defaultName = when (zoneType) {
            "PASILLO" -> "Pasillo ${index + 1}"
            "BIFURCACION" -> "Bifurcación ${index + 1}"
            "PISO" -> "Planta ${floorLevel + 1}"
            "EXTERIOR" -> "Exterior ${index + 1}"
            else -> "Habitación ${index + 1}"
        }

        return SpatialZoneEntity(
            id = UUID.randomUUID().toString(),
            projectId = projectId,
            name = defaultName,
            zoneType = zoneType,
            floorLevel = floorLevel,
            colorHex = colorHex,
            originX = originX,
            originY = originY,
            originZ = originZ,
            width = width,
            height = height,
            length = length,
            headingDeg = headingDeg,
            parentZoneId = parentZone?.id,
            connectionType = if (parentZone != null) "CONTINUOUS" else "DETACHED",
            isVisible = true,
            isIsolated = false,
            floorMaterial = analysis.floorMaterialHint,
            wallMaterial = analysis.wallMaterialHint,
            ceilingMaterial = analysis.ceilingMaterialHint,
            elementsJson = "[]",
            orderIndex = index
        )
    }

    /**
     * Distributes photos intelligently across all 4 walls (FRONTAL, IZQUIERDA, DERECHA, TRASERA)
     * plus pure SUELO/TECHO shots so every uploaded photo contributes to a real 3D mesh bay.
     */
    private fun resolveBalancedWallSide(
        inferredSide: String,
        zoneSideCounts: Map<String, Int>
    ): String {
        if (inferredSide == "SUELO" || inferredSide == "TECHO") {
            return inferredSide
        }
        val wallOrder = listOf("FRONTAL", "IZQUIERDA", "DERECHA", "TRASERA")
        val inferredCount = zoneSideCounts[inferredSide] ?: 0
        val minWall = wallOrder.minByOrNull { zoneSideCounts[it] ?: 0 } ?: "FRONTAL"
        val minCount = zoneSideCounts[minWall] ?: 0

        // Prefer the geometrically inferred side unless another wall has fewer photos by >= 1
        return if (inferredSide in wallOrder && inferredCount <= minCount) {
            inferredSide
        } else {
            minWall
        }
    }

    private fun buildLinkedSegmentIds(zoneId: String, side: String, segIndex: Int): List<String> {
        val normalized = when (side) {
            "IZQUIERDA" -> "wall_left"
            "DERECHA" -> "wall_right"
            "FRONTAL" -> "wall_front"
            "TRASERA" -> "wall_back"
            "SUELO" -> "floor"
            "TECHO" -> "ceiling"
            else -> "wall_front"
        }
        return listOf("${zoneId}_${normalized}_bay_${segIndex}", "${zoneId}_${normalized}")
    }

    private fun buildLocalGeometricSummary(
        zoneType: String,
        side: String,
        analysis: GeometricPhotoAnalysis
    ): String {
        val features = analysis.features
        val blurTag = if (features.sharpnessScore < BLUR_SHARPNESS_THRESHOLD) "Enfoque bajo" else "Relieve 3D activo"
        val extras = buildList {
            if (analysis.hasDoorway) add("puerta")
            if (analysis.hasWindow) add("ventana")
            if (analysis.foregroundSalience.isNotEmpty()) add("${analysis.foregroundSalience.size} obj.")
        }.joinToString(", ")
        val extraSuffix = if (extras.isNotBlank()) " · $extras" else ""
        return "$zoneType · Muro $side · $blurTag$extraSuffix"
    }

    private fun queryFileName(uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun calculateInSampleSize(width: Int, height: Int, reqW: Int, reqH: Int): Int {
        var inSampleSize = 1
        if (height > reqH || width > reqW) {
            val halfH = height / 2
            val halfW = width / 2
            while ((halfH / inSampleSize) >= reqH && (halfW / inSampleSize) >= reqW) {
                inSampleSize *= 2
            }
        }
        return inSampleSize.coerceAtLeast(1)
    }

    private fun scaleMaintainingAspect(src: Bitmap, maxDim: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= maxDim && h <= maxDim) return src
        val ratio = min(maxDim.toFloat() / w, maxDim.toFloat() / h)
        val nw = max(1, (w * ratio).toInt())
        val nh = max(1, (h * ratio).toInt())
        return Bitmap.createScaledBitmap(src, nw, nh, true)
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0f
        for (i in a.indices) dot += a[i] * b[i]
        return dot.coerceIn(0f, 1f)
    }

    private fun averageFeatureVectors(vectors: List<FloatArray>): FloatArray {
        val valid = vectors.filter { it.size == 25 }
        if (valid.isEmpty()) return FloatArray(25)
        val out = FloatArray(25)
        for (v in valid) {
            for (i in 0 until 25) out[i] += v[i]
        }
        var sumSq = 0f
        for (v in out) sumSq += v * v
        val norm = sqrt(sumSq)
        if (norm > 1e-6f) {
            for (i in out.indices) out[i] /= norm
        }
        return out
    }

    private fun serializeFeatureVector(vec: FloatArray): String {
        val arr = JSONArray()
        for (v in vec) arr.put(v.toDouble())
        return arr.toString()
    }

    private fun parseFeatureVector(json: String): FloatArray {
        return try {
            val arr = JSONArray(json)
            FloatArray(arr.length()) { i -> arr.optDouble(i, 0.0).toFloat() }
        } catch (_: Exception) {
            FloatArray(25)
        }
    }

    private data class Quad(val x: Float, val y: Float, val z: Float, val heading: Float)
}
