package com.example.engine

import android.content.Context
import android.net.Uri
import androidx.annotation.VisibleForTesting
import android.util.Log
import com.example.data.db.ProjectPhotoEntity
import com.example.data.db.SpatialZoneEntity
import com.example.engine.core.RgbImage
import com.example.ui.theme.ZonePaletteHex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "SpatialPhotoEngine"

/**
 * Progress snapshot emitted during batch ingestion.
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
    /** Zones created or modified by this batch (only these need to be saved). */
    val updatedZones: List<SpatialZoneEntity>,
    val addedPhotos: List<ProjectPhotoEntity>,
    val skippedInvalidCount: Int,
    val aiWarning: String? = null,
    val createdZoneCount: Int = 0,
)

/**
 * On-device photo-to-3D pipeline.
 *
 * Phase 1 (per photo, two photos in parallel, fault tolerant): decode upright sRGB pixels, analyze
 * geometry and appearance, cut wall/floor/ceiling textures and a thumbnail. A photo that cannot be
 * read is skipped and counted; it never aborts the batch.
 *
 * Phase 2 (whole batch, pure Kotlin in [SceneAssembler]): order by capture time, segment into rooms,
 * distribute photos over walls, size and place rooms without overlaps and link them with doorways.
 *
 * If the batch is cancelled or fails, every file written for it is deleted again.
 */
class SpatialPhotogrammetryEngine(private val context: Context) {

    companion object {
        const val WORK_MAX_DIM = 1024
        const val TEXTURE_MAX_DIM = 512
        const val SURFACE_TILE_DIM = 256
        const val THUMB_MAX_DIM = 256
        const val MIN_SOURCE_DIM = 32
        private const val PARALLELISM = 2

        /**
         * Tests only: the simulated graphics stack used by JVM tests is not thread-safe, real devices are.
         */
        @VisibleForTesting
        @Volatile
        var parallelismOverride: Int? = null

        fun buildLinkedSegmentIds(zoneId: String, side: String, segIndex: Int): List<String> {
            val normalized = when (side) {
                "IZQUIERDA" -> "wall_left"
                "DERECHA" -> "wall_right"
                "FRONTAL" -> "wall_front"
                "TRASERA" -> "wall_back"
                "SUELO" -> "floor"
                "TECHO" -> "ceiling"
                else -> "wall_front"
            }
            return if (normalized == "floor" || normalized == "ceiling") {
                listOf("${zoneId}_$normalized")
            } else {
                listOf("${zoneId}_${normalized}_bay_$segIndex", "${zoneId}_$normalized")
            }
        }

        fun serializeFeatureVector(vec: FloatArray): String {
            val arr = JSONArray()
            for (v in vec) arr.put((Math.round(v * 10000.0) / 10000.0))
            return arr.toString()
        }

        /**
         * Recomputes size, bay order and photo-derived elements of a zone after one of its photos
         * was deleted. Pure function (no Android APIs) so it is unit-testable.
         */
        fun recalculateZoneAfterPhotoRemoval(
            zone: SpatialZoneEntity,
            remainingPhotosInZone: List<ProjectPhotoEntity>,
            removedPhoto: ProjectPhotoEntity? = null,
        ): Pair<SpatialZoneEntity, List<ProjectPhotoEntity>> {
            val counts = remainingPhotosInZone.groupingBy { it.assignedSide }.eachCount()
            val (w, l) = SceneAssembler.dimensionsFor(zone.zoneType, counts)
            var elementsJson = zone.elementsJson
            if (removedPhoto != null) {
                val seq = removedPhoto.sequenceIndex
                val prefixes = listOf("door_${seq}_", "win_${seq}_", "obj_${seq}_")
                val kept = GeometricReconstructionAnalyzer.parseElements(elementsJson)
                    .filterNot { el -> prefixes.any { el.id.startsWith(it) } }
                elementsJson = GeometricReconstructionAnalyzer.serializeElements(kept)
            }
            elementsJson = GeometricReconstructionAnalyzer.reanchorElements(elementsJson, zone.width, zone.length, w, l)
            val updatedZone = zone.copy(width = w, length = l, elementsJson = elementsJson)
            val sideCounters = mutableMapOf<String, Int>()
            val updatedPhotos = remainingPhotosInZone.sortedBy { it.sequenceIndex }.map { photo ->
                val idx = sideCounters[photo.assignedSide] ?: 0
                sideCounters[photo.assignedSide] = idx + 1
                photo.copy(meshSegmentIdsJson = JSONArray(buildLinkedSegmentIds(zone.id, photo.assignedSide, idx)).toString())
            }
            return updatedZone to updatedPhotos
        }
    }

    private val decoder = PhotoDecoder(context)

    private class PreparedPhoto(
        val analyzed: AnalyzedPhoto,
        val fileName: String,
        val originalWidth: Int,
        val originalHeight: Int,
        val wallFile: File,
        val floorFile: File,
        val ceilingFile: File,
        val thumbFile: File,
    )

    suspend fun ingestPhotoBatch(
        projectId: String,
        uris: List<Uri>,
        existingZones: List<SpatialZoneEntity>,
        existingPhotos: List<ProjectPhotoEntity>,
        onProgress: (BatchProgress) -> Unit,
        roomHints: List<Int>? = null,
    ): BatchIngestionResult = withContext(Dispatchers.Default) {
        val total = uris.size
        val projectDir = File(context.filesDir, "projects/$projectId")
        val texturesDir = File(projectDir, "textures").apply { mkdirs() }
        val thumbsDir = File(projectDir, "thumbs").apply { mkdirs() }
        val createdFiles = ConcurrentLinkedQueue<File>()

        try {
            val processed = AtomicInteger(0)
            val skipped = AtomicInteger(0)
            onProgress(
                BatchProgress(
                    stageTitle = "1/3 Analizando fotos",
                    detail = "Preparando $total ${if (total == 1) "foto" else "fotos"} en el dispositivo…",
                    processedCount = 0,
                    totalCount = total
                )
            )

            val semaphore = Semaphore((parallelismOverride ?: PARALLELISM).coerceAtLeast(1))
            val prepared: List<PreparedPhoto?> = coroutineScope {
                uris.mapIndexed { index, uri ->
                    async {
                        semaphore.withPermit {
                            ensureActive()
                            val result = preparePhoto(uri, index, texturesDir, thumbsDir, createdFiles, roomHints?.getOrNull(index))
                            if (result == null) skipped.incrementAndGet()
                            val done = processed.incrementAndGet()
                            val skippedNow = skipped.get()
                            onProgress(
                                BatchProgress(
                                    stageTitle = "1/3 Analizando fotos",
                                    detail = "Foto $done de $total" + if (skippedNow > 0) " · $skippedNow omitidas" else "",
                                    processedCount = done,
                                    totalCount = total,
                                    skippedCount = skippedNow
                                )
                            )
                            result
                        }
                    }
                }.awaitAll()
            }
            ensureActive()

            val ok = prepared.filterNotNull()
            if (ok.isEmpty()) {
                return@withContext BatchIngestionResult(
                    updatedZones = emptyList(),
                    addedPhotos = emptyList(),
                    skippedInvalidCount = skipped.get()
                )
            }

            onProgress(
                BatchProgress(
                    stageTitle = "2/3 Detectando habitaciones",
                    detail = "Agrupando ${ok.size} fotos por continuidad visual…",
                    processedCount = total,
                    totalCount = total,
                    skippedCount = skipped.get()
                )
            )
            val assembly = SceneAssembler(projectId, ZonePaletteHex).assemble(
                existingZones = existingZones,
                existingPhotos = existingPhotos,
                newPhotos = ok.map { it.analyzed }
            )
            ensureActive()

            val zonesById = assembly.zones.associateBy { it.id }
            val preparedById = ok.associateBy { it.analyzed.photoId }
            val now = System.currentTimeMillis()
            val photos = assembly.placements.map { placement ->
                val p = preparedById.getValue(placement.photoId)
                val analysis = p.analyzed.analysis
                val zone = zonesById.getValue(placement.zoneId)
                val features = analysis.features
                ProjectPhotoEntity(
                    id = placement.photoId,
                    projectId = projectId,
                    zoneId = placement.zoneId,
                    fileName = p.fileName,
                    texturePath = p.wallFile.absolutePath,
                    thumbPath = p.thumbFile.absolutePath,
                    floorTexturePath = p.floorFile.absolutePath,
                    ceilingTexturePath = p.ceilingFile.absolutePath,
                    depthGridJson = GeometricReconstructionAnalyzer.serializeDepthGrid(analysis.depthGrid),
                    horizonY = analysis.horizonY,
                    floorSplitY = analysis.floorSplitY,
                    ceilSplitY = analysis.ceilSplitY,
                    widthPx = p.originalWidth,
                    heightPx = p.originalHeight,
                    assignedSide = placement.assignedSide,
                    continuityScore = placement.continuityScore,
                    sharpnessScore = features.sharpnessScore,
                    dominantHue = features.dominantHue,
                    edgeDensity = features.edgeDensity,
                    vanishingX = features.vanishingX,
                    vanishingY = features.vanishingY,
                    featureVectorJson = serializeFeatureVector(features.featureVector),
                    meshSegmentIdsJson = JSONArray(
                        buildLinkedSegmentIds(placement.zoneId, placement.assignedSide, placement.bayIndex)
                    ).toString(),
                    aiZoneLabel = zone.name,
                    aiMaterialsSummary = "${analysis.floorMaterialHint} · ${analysis.wallMaterialHint}",
                    aiSummary = buildLocalGeometricSummary(zone.zoneType, placement.assignedSide, analysis),
                    hasDoorway = analysis.hasDoorway,
                    hasWindow = analysis.hasWindow,
                    isBlurry = features.sharpnessScore < GeometricReconstructionAnalyzer.BLUR_SHARPNESS_THRESHOLD,
                    sequenceIndex = placement.sequenceIndex,
                    createdAt = now
                )
            }

            onProgress(
                BatchProgress(
                    stageTitle = "3/3 Construyendo modelo 3D",
                    detail = "${assembly.zones.size} zonas · ${photos.size} fotos colocadas",
                    processedCount = total,
                    totalCount = total,
                    skippedCount = skipped.get()
                )
            )

            BatchIngestionResult(
                updatedZones = assembly.zones.filter { it.id in assembly.changedZoneIds },
                addedPhotos = photos,
                skippedInvalidCount = skipped.get(),
                createdZoneCount = assembly.createdZoneCount
            )
        } catch (t: Throwable) {
            // Cancelled or failed: leave no orphan textures behind
            for (f in createdFiles) f.delete()
            throw t
        }
    }

    /** Phase 1 for one photo. Returns null (skip) for unreadable, tiny or failing images. */
    private suspend fun preparePhoto(
        uri: Uri,
        index: Int,
        texturesDir: File,
        thumbsDir: File,
        createdFiles: ConcurrentLinkedQueue<File>,
        roomHint: Int?,
    ): PreparedPhoto? {
        val photoId = UUID.randomUUID().toString()
        val wallFile = File(texturesDir, "${photoId}_wall.jpg")
        val floorFile = File(texturesDir, "${photoId}_floor.jpg")
        val ceilFile = File(texturesDir, "${photoId}_ceil.jpg")
        val thumbFile = File(thumbsDir, "$photoId.jpg")
        return try {
            val decoded = decoder.decode(uri, WORK_MAX_DIM) ?: return null
            val image = decoded.image
            if (image.width < MIN_SOURCE_DIM || image.height < MIN_SOURCE_DIM) {
                Log.i(TAG, "Foto demasiado pequeña (${image.width}x${image.height}), omitida: $uri")
                return null
            }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val analysis = GeometricReconstructionAnalyzer.analyzePhoto(image)
            val plan = GeometricReconstructionAnalyzer.planTextureCrops(
                image.width, image.height, analysis.ceilSplitY, analysis.floorSplitY, analysis.features.inferredSide
            )
            createdFiles.add(wallFile)
            createdFiles.add(floorFile)
            createdFiles.add(ceilFile)
            createdFiles.add(thumbFile)
            PhotoDecoder.writeJpeg(RgbImage.fitWithin(image.crop(plan.wall), TEXTURE_MAX_DIM), wallFile, 85)
            PhotoDecoder.writeJpeg(image.crop(plan.floor).resized(SURFACE_TILE_DIM, SURFACE_TILE_DIM), floorFile, 80)
            PhotoDecoder.writeJpeg(image.crop(plan.ceiling).resized(SURFACE_TILE_DIM, SURFACE_TILE_DIM), ceilFile, 78)
            PhotoDecoder.writeJpeg(RgbImage.fitWithin(image, THUMB_MAX_DIM), thumbFile, 80)
            PreparedPhoto(
                analyzed = AnalyzedPhoto(
                    photoId = photoId,
                    analysis = analysis,
                    captureTimeMs = decoded.captureTimeMs,
                    inputIndex = index,
                    roomHint = roomHint
                ),
                fileName = decoded.fileName,
                originalWidth = decoded.originalWidth,
                originalHeight = decoded.originalHeight,
                wallFile = wallFile,
                floorFile = floorFile,
                ceilingFile = ceilFile,
                thumbFile = thumbFile
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Foto omitida por error de procesamiento: $uri", e)
            listOf(wallFile, floorFile, ceilFile, thumbFile).forEach { it.delete() }
            null
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "Foto omitida por falta de memoria: $uri")
            listOf(wallFile, floorFile, ceilFile, thumbFile).forEach { it.delete() }
            null
        }
    }

    fun recalculateZoneAfterPhotoRemoval(
        zone: SpatialZoneEntity,
        remainingPhotosInZone: List<ProjectPhotoEntity>,
        removedPhoto: ProjectPhotoEntity? = null,
    ): Pair<SpatialZoneEntity, List<ProjectPhotoEntity>> =
        Companion.recalculateZoneAfterPhotoRemoval(zone, remainingPhotosInZone, removedPhoto)

    private fun buildLocalGeometricSummary(zoneType: String, side: String, analysis: GeometricPhotoAnalysis): String {
        val features = analysis.features
        val blurTag = if (features.sharpnessScore < GeometricReconstructionAnalyzer.BLUR_SHARPNESS_THRESHOLD) "Enfoque bajo" else "Relieve 3D activo"
        val sideLabel = when (side) {
            "SUELO" -> "Suelo"
            "TECHO" -> "Techo"
            else -> "Muro $side"
        }
        val extras = buildList {
            if (analysis.hasDoorway) add("puerta")
            if (analysis.hasWindow) add("ventana")
            if (analysis.foregroundSalience.isNotEmpty()) add("${analysis.foregroundSalience.size} obj.")
        }.joinToString(", ")
        val extraSuffix = if (extras.isNotBlank()) " · $extras" else ""
        return "$zoneType · $sideLabel · $blurTag$extraSuffix"
    }
}

private fun RgbImage.crop(rect: PixelRect): RgbImage = crop(rect.x, rect.y, rect.w, rect.h)
