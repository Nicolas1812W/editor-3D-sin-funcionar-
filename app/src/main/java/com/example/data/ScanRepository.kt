package com.example.data

import android.content.Context
import android.net.Uri
import android.util.Base64
import com.example.ai.ArchitecturalVisionAnalyzer
import com.example.data.cloud.CloudScanProject
import com.example.data.cloud.CloudSpatialNote
import com.example.data.cloud.CloudSpatialZone
import com.example.data.cloud.CloudSyncRepository
import com.example.data.db.AppDatabase
import com.example.data.db.ProjectPhotoEntity
import com.example.data.db.ScanProjectEntity
import com.example.data.db.SpatialNoteEntity
import com.example.data.db.SpatialZoneEntity
import com.example.engine.BatchIngestionResult
import com.example.engine.BatchProgress
import com.example.engine.SpatialPhotogrammetryEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Single source of truth coordinating Firestore cloud sync (per authenticated user),
 * Room local persistence for compressed textures/thumbnails, spatial photogrammetry batch
 * ingestion, Gemini architectural analysis, and .json/.glb export.
 */
class ScanRepository(
    private val context: Context,
    private val cloudSync: CloudSyncRepository,
) {

    private val db = AppDatabase.getInstance(context)
    private val dao = db.scanDao()
    private val visionAnalyzer = ArchitecturalVisionAnalyzer()
    private val engine = SpatialPhotogrammetryEngine(context, visionAnalyzer)
    private val backupExporter = ProjectBackupExporter(context)

    /**
     * Streams the authenticated user's projects from Firestore, merging them safely into local
     * Room storage without triggering SQLite CASCADE deletes on local photos/zones.
     */
    fun observeUserProjects(userId: String): Flow<List<ScanProjectEntity>> =
        cloudSync.observeUserProjects(userId).map { cloudProjects ->
            withContext(Dispatchers.IO) {
                cloudProjects.map { cloud ->
                    mergeCloudProjectIntoRoom(cloud)
                }.sortedByDescending { it.updatedAt }
            }
        }

    /**
     * Streams spatial zones for an open project from Firestore and merges them safely into Room
     * so cross-device sign-in immediately reconstructs the 3D topology in the WebGL2 viewport.
     */
    fun observeAndSyncCloudZones(userId: String, projectId: String): Flow<List<SpatialZoneEntity>> =
        cloudSync.observeProjectZones(userId, projectId).map { cloudZones ->
            withContext(Dispatchers.IO) {
                if (dao.getProjectById(projectId) != null) {
                    cloudZones.map { cz ->
                        mergeCloudZoneIntoRoom(projectId, cz)
                    }
                } else {
                    emptyList()
                }
            }
        }

    fun observeAndSyncCloudNotes(userId: String, projectId: String): Flow<List<SpatialNoteEntity>> =
        cloudSync.observeProjectNotes(userId, projectId).map { cloudNotes ->
            withContext(Dispatchers.IO) {
                if (dao.getProjectById(projectId) != null) {
                    cloudNotes.map { cn ->
                        mergeCloudNoteIntoRoom(projectId, cn)
                    }
                } else {
                    emptyList()
                }
            }
        }

    fun observeProject(projectId: String): Flow<ScanProjectEntity?> = dao.observeProject(projectId)

    fun observeZones(projectId: String): Flow<List<SpatialZoneEntity>> = dao.observeZonesForProject(projectId)

    fun observePhotos(projectId: String): Flow<List<ProjectPhotoEntity>> = dao.observePhotosForProject(projectId)

    fun observeNotes(projectId: String): Flow<List<SpatialNoteEntity>> = dao.observeNotesForProject(projectId)

    suspend fun createProject(userId: String, name: String): Pair<ScanProjectEntity, Result<Unit>> {
        val now = System.currentTimeMillis()
        val project = ScanProjectEntity(
            id = UUID.randomUUID().toString(),
            name = name.trim().ifBlank { "Proyecto 3D" }.take(120),
            createdAt = now,
            updatedAt = now,
        )
        dao.upsertProject(project)
        val cloudResult = cloudSync.upsertProject(userId, project)
        return project to cloudResult
    }

    suspend fun renameProject(userId: String, projectId: String, newName: String): Result<Unit> {
        val existing = dao.getProjectById(projectId) ?: return Result.success(Unit)
        val clean = newName.trim().take(120)
        if (clean.isEmpty()) return Result.success(Unit)
        val updated = existing.copy(name = clean, updatedAt = System.currentTimeMillis())
        dao.updateProject(updated)
        return cloudSync.upsertProject(userId, updated)
    }

    suspend fun deleteProject(userId: String, projectId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val cloudResult = cloudSync.deleteProject(userId, projectId)
        dao.deleteProjectById(projectId)
        File(context.filesDir, "projects/$projectId").deleteRecursively()
        cloudResult
    }

    suspend fun updateProjectViewportState(
        userId: String,
        projectId: String,
        decimationPercent: Int? = null,
        renderMode: String? = null,
        showGrid: Boolean? = null,
        cameraStateJson: String? = null,
        vertexCount: Int? = null,
        triangleCount: Int? = null,
        originalTriangleCount: Int? = null,
        syncToCloud: Boolean = true,
    ): Result<Unit> {
        val current = dao.getProjectById(projectId) ?: return Result.success(Unit)
        val updated = current.copy(
            decimationPercent = decimationPercent ?: current.decimationPercent,
            renderMode = renderMode ?: current.renderMode,
            showGrid = showGrid ?: current.showGrid,
            cameraStateJson = cameraStateJson ?: current.cameraStateJson,
            vertexCount = vertexCount ?: current.vertexCount,
            triangleCount = triangleCount ?: current.triangleCount,
            originalTriangleCount = originalTriangleCount ?: current.originalTriangleCount,
            updatedAt = System.currentTimeMillis()
        )
        dao.updateProject(updated)
        return if (syncToCloud) {
            cloudSync.upsertProject(userId, updated)
        } else {
            Result.success(Unit)
        }
    }

    suspend fun saveProjectThumbnailBase64(projectId: String, dataUrl: String) = withContext(Dispatchers.IO) {
        val pureBase64 = dataUrl.substringAfter(",", dataUrl)
        if (pureBase64.isBlank()) return@withContext
        val bytes = Base64.decode(pureBase64, Base64.DEFAULT)
        val dir = File(context.filesDir, "projects/$projectId").apply { mkdirs() }
        val thumbFile = File(dir, "preview_3d.jpg")
        thumbFile.writeBytes(bytes)
        val project = dao.getProjectById(projectId) ?: return@withContext
        dao.updateProject(
            project.copy(
                thumbnailPath = thumbFile.absolutePath,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun toggleZoneVisibility(userId: String, zone: SpatialZoneEntity): Result<Unit> {
        val updated = zone.copy(isVisible = !zone.isVisible, isIsolated = false)
        saveZoneSafe(updated)
        return cloudSync.upsertZones(userId, zone.projectId, listOf(updated))
    }

    suspend fun isolateZone(userId: String, projectId: String, targetZoneId: String): Result<Unit> {
        val zones = dao.getZonesForProject(projectId)
        val alreadyIsolated = zones.firstOrNull { it.id == targetZoneId }?.isIsolated == true
        val updated = if (alreadyIsolated) {
            zones.map { it.copy(isVisible = true, isIsolated = false) }
        } else {
            zones.map {
                val isTarget = it.id == targetZoneId
                it.copy(isVisible = isTarget, isIsolated = isTarget)
            }
        }
        saveZonesSafe(updated)
        return cloudSync.upsertZones(userId, projectId, updated)
    }

    suspend fun showAllZones(userId: String, projectId: String): Result<Unit> {
        val zones = dao.getZonesForProject(projectId)
        val updated = zones.map { it.copy(isVisible = true, isIsolated = false) }
        saveZonesSafe(updated)
        return cloudSync.upsertZones(userId, projectId, updated)
    }

    suspend fun createManualZone(
        userId: String,
        projectId: String,
        name: String,
        zoneType: String,
        width: Float,
        length: Float,
        height: Float,
        floorLevel: Int,
        headingDeg: Float,
        colorHex: String,
        floorMaterial: String,
        wallMaterial: String,
        ceilingMaterial: String,
    ): Pair<SpatialZoneEntity, Result<Unit>> = withContext(Dispatchers.IO) {
        val existingZones = dao.getZonesForProject(projectId)
        val orderIdx = existingZones.size
        // Position new manual zone neatly adjacent to existing zones without overlapping
        val maxX = existingZones.maxOfOrNull { it.originX + it.width * 0.5f } ?: (-width * 0.5f - 1.2f)
        val originX = if (existingZones.isEmpty()) 0f else maxX + width * 0.5f + 1.2f
        val originY = floorLevel * 3.1f
        val newZone = SpatialZoneEntity(
            id = UUID.randomUUID().toString(),
            projectId = projectId,
            name = name.trim().ifBlank { "Zona ${orderIdx + 1}" }.take(120),
            zoneType = zoneType,
            floorLevel = floorLevel.coerceIn(-10, 200),
            colorHex = colorHex,
            originX = originX,
            originY = originY,
            originZ = 0f,
            width = width.coerceIn(1.0f, 50f),
            height = height.coerceIn(1.5f, 15f),
            length = length.coerceIn(1.0f, 50f),
            headingDeg = headingDeg,
            parentZoneId = null,
            connectionType = "DETACHED",
            isVisible = true,
            isIsolated = false,
            floorMaterial = floorMaterial.trim().ifBlank { "Pavimento arquitectónico" }.take(120),
            wallMaterial = wallMaterial.trim().ifBlank { "Muro estructural" }.take(120),
            ceilingMaterial = ceilingMaterial.trim().ifBlank { "Techo plano" }.take(120),
            orderIndex = orderIdx
        )
        saveZoneSafe(newZone)

        var cloudResult: Result<Unit> = Result.success(Unit)
        val proj = dao.getProjectById(projectId)
        if (proj != null) {
            val allZones = dao.getZonesForProject(projectId)
            val updatedProj = proj.copy(zoneCount = allZones.size, updatedAt = System.currentTimeMillis())
            dao.updateProject(updatedProj)
            cloudResult = cloudSync.upsertProject(userId, updatedProj)
            if (cloudResult.isSuccess) {
                cloudResult = cloudSync.upsertZones(userId, projectId, listOf(newZone))
            }
        }
        newZone to cloudResult
    }

    suspend fun updateZoneDetails(
        userId: String,
        zone: SpatialZoneEntity
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val sanitized = zone.copy(
            name = zone.name.trim().ifBlank { "Zona" }.take(120),
            floorLevel = zone.floorLevel.coerceIn(-10, 200),
            originY = zone.floorLevel.coerceIn(-10, 200) * 3.1f,
            width = zone.width.coerceIn(1.0f, 50f),
            height = zone.height.coerceIn(1.5f, 15f),
            length = zone.length.coerceIn(1.0f, 50f),
            floorMaterial = zone.floorMaterial.trim().ifBlank { "Pavimento arquitectónico" }.take(120),
            wallMaterial = zone.wallMaterial.trim().ifBlank { "Muro estructural" }.take(120),
            ceilingMaterial = zone.ceilingMaterial.trim().ifBlank { "Techo plano" }.take(120),
        )
        saveZoneSafe(sanitized)
        cloudSync.upsertZones(userId, sanitized.projectId, listOf(sanitized))
    }

    suspend fun deleteZone(
        userId: String,
        zone: SpatialZoneEntity
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val photosInZone = dao.getPhotosForZone(zone.id)
        for (p in photosInZone) {
            File(p.texturePath).delete()
            File(p.thumbPath).delete()
            if (p.floorTexturePath.isNotBlank()) File(p.floorTexturePath).delete()
            if (p.ceilingTexturePath.isNotBlank()) File(p.ceilingTexturePath).delete()
        }
        val notesInZone = dao.getNotesForProject(zone.projectId).filter { it.zoneId == zone.id }
        for (n in notesInZone) {
            cloudSync.deleteNote(userId, zone.projectId, n.id)
        }
        dao.deleteNotesForZone(zone.id)
        dao.deleteZoneById(zone.id)

        var cloudResult = cloudSync.deleteZone(userId, zone.projectId, zone.id)
        val proj = dao.getProjectById(zone.projectId)
        if (proj != null) {
            val allPhotos = dao.getPhotosForProject(zone.projectId)
            val allZones = dao.getZonesForProject(zone.projectId)
            val updatedProj = proj.copy(
                photoCount = allPhotos.size,
                zoneCount = allZones.size,
                updatedAt = System.currentTimeMillis()
            )
            dao.updateProject(updatedProj)
            val projRes = cloudSync.upsertProject(userId, updatedProj)
            if (cloudResult.isSuccess) cloudResult = projRes
        }
        cloudResult
    }

    suspend fun createNote(
        userId: String,
        projectId: String,
        zoneId: String,
        title: String,
        description: String,
        category: String,
        colorHex: String,
        posX: Float,
        posY: Float,
        posZ: Float,
    ): Pair<SpatialNoteEntity, Result<Unit>> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val note = SpatialNoteEntity(
            id = UUID.randomUUID().toString(),
            projectId = projectId,
            zoneId = zoneId,
            title = title.trim().ifBlank { "Nota 3D" }.take(80),
            description = description.trim().take(300),
            category = category,
            colorHex = colorHex,
            posX = posX,
            posY = posY,
            posZ = posZ,
            createdAt = now,
            updatedAt = now
        )
        dao.upsertNote(note)
        val proj = dao.getProjectById(projectId)
        var cloudResult: Result<Unit> = Result.success(Unit)
        if (proj != null) {
            cloudResult = cloudSync.upsertProject(userId, proj)
        }
        if (cloudResult.isSuccess) {
            cloudResult = cloudSync.upsertNotes(userId, projectId, listOf(note))
        }
        note to cloudResult
    }

    suspend fun updateNote(
        userId: String,
        note: SpatialNoteEntity
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val sanitized = note.copy(
            title = note.title.trim().ifBlank { "Nota 3D" }.take(80),
            description = note.description.trim().take(300),
            updatedAt = System.currentTimeMillis()
        )
        if (dao.getNoteById(sanitized.id) != null) {
            dao.updateNote(sanitized)
        } else {
            dao.upsertNote(sanitized)
        }
        cloudSync.upsertNotes(userId, sanitized.projectId, listOf(sanitized))
    }

    suspend fun deleteNote(
        userId: String,
        note: SpatialNoteEntity
    ): Result<Unit> = withContext(Dispatchers.IO) {
        dao.deleteNoteById(note.id)
        cloudSync.deleteNote(userId, note.projectId, note.id)
    }

    suspend fun ingestPhotosToProject(
        userId: String,
        projectId: String,
        uris: List<Uri>,
        onProgress: (BatchProgress) -> Unit,
    ): Pair<BatchIngestionResult, Result<Unit>> {
        val existingZones = dao.getZonesForProject(projectId)
        val existingPhotos = dao.getPhotosForProject(projectId)

        val result = engine.ingestPhotoBatch(
            projectId = projectId,
            uris = uris,
            existingZones = existingZones,
            existingPhotos = existingPhotos,
            onProgress = onProgress
        )

        if (result.updatedZones.isNotEmpty()) {
            saveZonesSafe(result.updatedZones)
        }
        if (result.addedPhotos.isNotEmpty()) {
            dao.upsertPhotos(result.addedPhotos)
        }

        var cloudResult: Result<Unit> = Result.success(Unit)
        val currentProject = dao.getProjectById(projectId)
        if (currentProject != null) {
            val allPhotos = dao.getPhotosForProject(projectId)
            val allZones = dao.getZonesForProject(projectId)
            val updatedProject = currentProject.copy(
                photoCount = allPhotos.size,
                zoneCount = allZones.size,
                updatedAt = System.currentTimeMillis()
            )
            dao.updateProject(updatedProject)
            // Ensure parent project exists in Firestore before syncing child zones
            cloudResult = cloudSync.upsertProject(userId, updatedProject)
            if (cloudResult.isSuccess && result.updatedZones.isNotEmpty()) {
                cloudResult = cloudSync.upsertZones(userId, projectId, result.updatedZones)
            }
        }
        return result to cloudResult
    }

    /**
     * Deletes a defective/blurry photo, cleans its local texture files, regenerates only the
     * affected zone (or removes it if empty), and syncs updated topology to Firestore.
     */
    suspend fun deletePhotoAndRegenerateZone(
        userId: String,
        photo: ProjectPhotoEntity
    ): Result<Unit> = withContext(Dispatchers.IO) {
        dao.deletePhotoById(photo.id)
        File(photo.texturePath).delete()
        File(photo.thumbPath).delete()
        if (photo.floorTexturePath.isNotBlank()) File(photo.floorTexturePath).delete()
        if (photo.ceilingTexturePath.isNotBlank()) File(photo.ceilingTexturePath).delete()

        var cloudResult: Result<Unit> = Result.success(Unit)
        val remainingInZone = dao.getPhotosForZone(photo.zoneId)
        if (remainingInZone.isEmpty()) {
            dao.deleteZoneById(photo.zoneId)
            cloudResult = cloudSync.deleteZone(userId, photo.projectId, photo.zoneId)
        } else {
            val zone = dao.getZonesForProject(photo.projectId).firstOrNull { it.id == photo.zoneId }
            if (zone != null) {
                val (updatedZone, updatedPhotos) = engine.recalculateZoneAfterPhotoRemoval(zone, remainingInZone)
                saveZoneSafe(updatedZone)
                dao.upsertPhotos(updatedPhotos)
                cloudResult = cloudSync.upsertZones(userId, photo.projectId, listOf(updatedZone))
            }
        }

        val project = dao.getProjectById(photo.projectId)
        if (project != null) {
            val allPhotos = dao.getPhotosForProject(photo.projectId)
            val allZones = dao.getZonesForProject(photo.projectId)
            val updatedProject = project.copy(
                photoCount = allPhotos.size,
                zoneCount = allZones.size,
                updatedAt = System.currentTimeMillis()
            )
            dao.updateProject(updatedProject)
            val projRes = cloudSync.upsertProject(userId, updatedProject)
            if (cloudResult.isSuccess) cloudResult = projRes
        }
        cloudResult
    }

    suspend fun exportJson(projectId: String, targetUri: Uri) {
        val project = dao.getProjectById(projectId) ?: throw IllegalStateException("Proyecto no encontrado.")
        val zones = dao.getZonesForProject(projectId)
        val photos = dao.getPhotosForProject(projectId)
        val notes = dao.getNotesForProject(projectId)
        backupExporter.exportProjectJson(targetUri, project, zones, photos, notes)
    }

    suspend fun exportGlb(projectId: String, targetUri: Uri) {
        val project = dao.getProjectById(projectId) ?: throw IllegalStateException("Proyecto no encontrado.")
        val zones = dao.getZonesForProject(projectId)
        backupExporter.exportProjectGlb(targetUri, project, zones)
    }

    suspend fun importJson(userId: String, sourceUri: Uri): Pair<ScanProjectEntity, Result<Unit>> {
        val bundle = backupExporter.importProjectJson(sourceUri)
        val existing = dao.getProjectById(bundle.project.id)
        if (existing != null) {
            dao.updateProject(bundle.project)
        } else {
            dao.upsertProject(bundle.project)
        }
        if (bundle.zones.isNotEmpty()) saveZonesSafe(bundle.zones)
        if (bundle.photos.isNotEmpty()) dao.upsertPhotos(bundle.photos)
        if (bundle.notes.isNotEmpty()) dao.upsertNotes(bundle.notes)

        var cloudResult = cloudSync.upsertProject(userId, bundle.project)
        if (cloudResult.isSuccess && bundle.zones.isNotEmpty()) {
            cloudResult = cloudSync.upsertZones(userId, bundle.project.id, bundle.zones)
        }
        if (cloudResult.isSuccess && bundle.notes.isNotEmpty()) {
            cloudResult = cloudSync.upsertNotes(userId, bundle.project.id, bundle.notes)
        }
        return bundle.project to cloudResult
    }

    private suspend fun saveZoneSafe(zone: SpatialZoneEntity) {
        if (dao.getZoneById(zone.id) != null) {
            dao.updateZone(zone)
        } else {
            dao.upsertZone(zone)
        }
    }

    private suspend fun saveZonesSafe(zones: List<SpatialZoneEntity>) {
        for (z in zones) {
            saveZoneSafe(z)
        }
    }

    private suspend fun mergeCloudProjectIntoRoom(cloud: CloudScanProject): ScanProjectEntity {
        val existing = dao.getProjectById(cloud.id)
        val createdMs = cloud.createdAt?.toDate()?.time ?: existing?.createdAt ?: System.currentTimeMillis()
        val updatedMs = cloud.updatedAt?.toDate()?.time ?: existing?.updatedAt ?: System.currentTimeMillis()

        val merged = if (existing != null) {
            existing.copy(
                name = cloud.name.ifBlank { existing.name },
                updatedAt = maxOf(existing.updatedAt, updatedMs),
                photoCount = cloud.photoCount.toInt(),
                zoneCount = cloud.zoneCount.toInt(),
                vertexCount = cloud.vertexCount.toInt(),
                triangleCount = cloud.triangleCount.toInt(),
                originalTriangleCount = cloud.originalTriangleCount.toInt(),
                decimationPercent = cloud.decimationPercent.toInt().coerceIn(15, 100),
                renderMode = cloud.renderMode.ifBlank { existing.renderMode },
                showGrid = cloud.showGrid,
                cameraStateJson = cloud.cameraStateJson.ifBlank { existing.cameraStateJson }
            )
        } else {
            ScanProjectEntity(
                id = cloud.id,
                name = cloud.name.ifBlank { "Proyecto 3D" },
                createdAt = createdMs,
                updatedAt = updatedMs,
                thumbnailPath = null,
                photoCount = cloud.photoCount.toInt(),
                zoneCount = cloud.zoneCount.toInt(),
                vertexCount = cloud.vertexCount.toInt(),
                triangleCount = cloud.triangleCount.toInt(),
                originalTriangleCount = cloud.originalTriangleCount.toInt(),
                decimationPercent = cloud.decimationPercent.toInt().coerceIn(15, 100),
                renderMode = cloud.renderMode.ifBlank { "TEXTURED" },
                showGrid = cloud.showGrid,
                cameraStateJson = cloud.cameraStateJson
            )
        }

        if (existing != null) {
            dao.updateProject(merged)
        } else {
            dao.upsertProject(merged)
        }
        return merged
    }

    private suspend fun mergeCloudZoneIntoRoom(
        projectId: String,
        cloud: CloudSpatialZone
    ): SpatialZoneEntity {
        val existing = dao.getZoneById(cloud.id)
        val merged = SpatialZoneEntity(
            id = cloud.id,
            projectId = projectId,
            name = cloud.name.ifBlank { "Zona" },
            zoneType = cloud.zoneType.ifBlank { "HABITACION" },
            floorLevel = cloud.floorLevel.toInt(),
            colorHex = cloud.colorHex.ifBlank { "#06B6D4" },
            originX = cloud.originX.toFloat(),
            originY = cloud.originY.toFloat(),
            originZ = cloud.originZ.toFloat(),
            width = cloud.width.toFloat().coerceAtLeast(0.5f),
            height = cloud.height.toFloat().coerceAtLeast(0.5f),
            length = cloud.length.toFloat().coerceAtLeast(0.5f),
            headingDeg = cloud.headingDeg.toFloat(),
            parentZoneId = existing?.parentZoneId,
            connectionType = cloud.connectionType.ifBlank { "DETACHED" },
            isVisible = cloud.visible,
            isIsolated = cloud.isolated,
            floorMaterial = cloud.floorMaterial.ifBlank { "Superficie estándar" },
            wallMaterial = cloud.wallMaterial.ifBlank { "Muro arquitectónico" },
            ceilingMaterial = cloud.ceilingMaterial.ifBlank { "Techo liso" },
            elementsJson = existing?.elementsJson ?: "[]",
            orderIndex = cloud.orderIndex.toInt()
        )
        saveZoneSafe(merged)
        return merged
    }

    private suspend fun mergeCloudNoteIntoRoom(
        projectId: String,
        cloud: CloudSpatialNote
    ): SpatialNoteEntity {
        val existing = dao.getNoteById(cloud.id)
        val createdMs = cloud.createdAt?.toDate()?.time ?: existing?.createdAt ?: System.currentTimeMillis()
        val updatedMs = cloud.updatedAt?.toDate()?.time ?: existing?.updatedAt ?: System.currentTimeMillis()
        val merged = SpatialNoteEntity(
            id = cloud.id,
            projectId = projectId,
            zoneId = cloud.zoneId,
            title = cloud.title.ifBlank { "Nota 3D" },
            description = cloud.description,
            category = cloud.category.ifBlank { "LUGAR" },
            colorHex = cloud.colorHex.ifBlank { "#06B6D4" },
            posX = cloud.posX.toFloat(),
            posY = cloud.posY.toFloat(),
            posZ = cloud.posZ.toFloat(),
            createdAt = createdMs,
            updatedAt = maxOf(existing?.updatedAt ?: 0L, updatedMs)
        )
        if (existing != null) {
            dao.updateNote(merged)
        } else {
            dao.upsertNote(merged)
        }
        return merged
    }
}
