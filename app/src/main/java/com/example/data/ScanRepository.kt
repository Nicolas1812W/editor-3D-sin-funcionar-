package com.example.data

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.room.withTransaction
import com.example.data.cloud.CloudEvent
import com.example.data.cloud.CloudScanProject
import com.example.data.cloud.CloudSpatialNote
import com.example.data.cloud.CloudSpatialZone
import com.example.data.cloud.CloudSyncQueue
import com.example.data.cloud.CloudSyncRepository
import com.example.data.db.AppDatabase
import com.example.data.db.ProjectPhotoEntity
import com.example.data.db.ScanProjectEntity
import com.example.data.db.SpatialNoteEntity
import com.example.data.db.SpatialZoneEntity
import com.example.engine.BatchIngestionResult
import com.example.engine.BatchProgress
import com.example.engine.GeometricReconstructionAnalyzer
import com.example.engine.SpatialPhotogrammetryEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Collections
import java.util.UUID

/**
 * Single source of truth for projects, zones, photos and notes.
 *
 * Room is authoritative: every operation completes locally first and the UI updates immediately,
 * also without network or without a Google account ([cloudSync] == null, device-only mode).
 * When signed in, changes are mirrored to Firestore through a background [CloudSyncQueue]; cloud
 * snapshots are merged back only for projects that have no newer local changes.
 */
class ScanRepository(
    private val context: Context,
    private val cloudSync: CloudSyncRepository?,
    private val ownerId: String,
) {

    private val db = AppDatabase.getInstance(context)
    private val dao = db.scanDao()
    private val engine = SpatialPhotogrammetryEngine(context)
    private val backupExporter = ProjectBackupExporter(context)
    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val retryInFlight: MutableSet<String> = Collections.synchronizedSet(HashSet())

    private val queue: CloudSyncQueue? = cloudSync?.let {
        CloudSyncQueue(
            prefs = context.getSharedPreferences("cloud_sync_${ownerId.hashCode()}", Context.MODE_PRIVATE),
            scope = syncScope
        ).also { q -> q.onRecovered = { retryPendingCloudSync() } }
    }

    val isCloudEnabled: Boolean get() = cloudSync != null

    /** Background sync status (empty flow in device-only mode). */
    val cloudEvents: Flow<CloudEvent> = queue?.events ?: emptyFlow()

    // ---------------------------------------------------------------------------------------------
    // Observation
    // ---------------------------------------------------------------------------------------------

    /** Projects of the current owner, straight from Room (works offline). */
    fun observeUserProjects(): Flow<List<ScanProjectEntity>> = dao.observeProjectsForOwner(ownerId)

    /**
     * Mirrors the owner's cloud project list into Room. Emits the number of cloud projects each time
     * the cloud list changes; errors propagate to the collector.
     */
    fun syncCloudProjectsIntoRoom(): Flow<Int> {
        val cloud = cloudSync ?: return emptyFlow()
        return cloud.observeUserProjects(ownerId).map { cloudProjects ->
            withContext(Dispatchers.IO) {
                for (cp in cloudProjects) {
                    if (queue?.isLocallyAhead(cp.id) == true) continue
                    mergeCloudProjectIntoRoom(cp)
                }
                cloudProjects.size
            }
        }
    }

    fun observeAndSyncCloudZones(projectId: String): Flow<Int> {
        val cloud = cloudSync ?: return emptyFlow()
        return cloud.observeProjectZones(ownerId, projectId).map { cloudZones ->
            withContext(Dispatchers.IO) {
                if (dao.getProjectById(projectId) != null && queue?.isLocallyAhead(projectId) != true) {
                    for (cz in cloudZones) mergeCloudZoneIntoRoom(projectId, cz)
                }
                cloudZones.size
            }
        }
    }

    fun observeAndSyncCloudNotes(projectId: String): Flow<Int> {
        val cloud = cloudSync ?: return emptyFlow()
        return cloud.observeProjectNotes(ownerId, projectId).map { cloudNotes ->
            withContext(Dispatchers.IO) {
                if (dao.getProjectById(projectId) != null && queue?.isLocallyAhead(projectId) != true) {
                    for (cn in cloudNotes) mergeCloudNoteIntoRoom(projectId, cn)
                }
                cloudNotes.size
            }
        }
    }

    fun observeProject(projectId: String): Flow<ScanProjectEntity?> = dao.observeProject(projectId)

    fun observeZones(projectId: String): Flow<List<SpatialZoneEntity>> = dao.observeZonesForProject(projectId)

    fun observePhotos(projectId: String): Flow<List<ProjectPhotoEntity>> = dao.observePhotosForProject(projectId)

    fun observeNotes(projectId: String): Flow<List<SpatialNoteEntity>> = dao.observeNotesForProject(projectId)

    // ---------------------------------------------------------------------------------------------
    // Cloud helpers
    // ---------------------------------------------------------------------------------------------

    private fun enqueueCloud(projectId: String, label: String, block: suspend (CloudSyncRepository) -> Result<Unit>) {
        val cloud = cloudSync ?: return
        val q = queue ?: return
        q.enqueue(projectId, label) { block(cloud) }
    }

    private fun enqueueProjectUpsert(project: ScanProjectEntity) {
        enqueueCloud(project.id, "proyecto") { it.upsertProject(ownerId, project) }
    }

    /**
     * Re-uploads every project whose last cloud write failed and retries pending deletions.
     * Safe to call often: projects already being retried are skipped.
     */
    /** Re-sends every project that failed to sync. Returns how many uploads were (re)queued or are in flight. */
    fun retryPendingCloudSync(): Int {
        val q = queue ?: return 0
        var scheduled = 0
        for (projectId in q.pendingDeletes()) {
            scheduled++
            if (!retryInFlight.add("del:$projectId")) continue
            enqueueCloud(projectId, "borrado") { cloud ->
                try {
                    val res = cloud.deleteProject(ownerId, projectId)
                    if (res.isSuccess) q.clearDeleted(projectId)
                    res
                } finally {
                    retryInFlight.remove("del:$projectId")
                }
            }
        }
        for (projectId in q.dirtyProjects()) {
            scheduled++
            if (!retryInFlight.add(projectId)) continue
            enqueueCloud(projectId, "reintento") { cloud ->
                try {
                    val res = pushWholeProject(cloud, projectId)
                    if (res.isSuccess) q.clearDirty(projectId)
                    res
                } finally {
                    retryInFlight.remove(projectId)
                }
            }
        }
        return scheduled
    }

    private suspend fun pushWholeProject(cloud: CloudSyncRepository, projectId: String): Result<Unit> {
        val project = dao.getProjectById(projectId) ?: return Result.success(Unit)
        if (project.ownerId != ownerId) return Result.success(Unit)
        val zones = dao.getZonesForProject(projectId)
        val notes = dao.getNotesForProject(projectId)
        cloud.upsertProject(ownerId, project).onFailure { return Result.failure(it) }
        if (zones.isNotEmpty()) cloud.upsertZones(ownerId, projectId, zones).onFailure { return Result.failure(it) }
        cloud.pruneZones(ownerId, projectId, zones.map { it.id }.toSet()).onFailure { return Result.failure(it) }
        if (notes.isNotEmpty()) cloud.upsertNotes(ownerId, projectId, notes).onFailure { return Result.failure(it) }
        cloud.pruneNotes(ownerId, projectId, notes.map { it.id }.toSet()).onFailure { return Result.failure(it) }
        return Result.success(Unit)
    }

    // ---------------------------------------------------------------------------------------------
    // Projects
    // ---------------------------------------------------------------------------------------------

    suspend fun createProject(name: String): ScanProjectEntity = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val project = ScanProjectEntity(
            id = UUID.randomUUID().toString(),
            name = name.trim().ifBlank { "Proyecto 3D" }.take(120),
            createdAt = now,
            updatedAt = now,
            ownerId = ownerId,
        )
        dao.upsertProject(project)
        enqueueProjectUpsert(project)
        project
    }

    suspend fun renameProject(projectId: String, newName: String) = withContext(Dispatchers.IO) {
        val existing = dao.getProjectById(projectId) ?: return@withContext
        val clean = newName.trim().take(120)
        if (clean.isEmpty()) return@withContext
        val updated = existing.copy(name = clean, updatedAt = System.currentTimeMillis())
        dao.updateProject(updated)
        enqueueProjectUpsert(updated)
    }

    suspend fun deleteProject(projectId: String) = withContext(Dispatchers.IO) {
        dao.deleteProjectById(projectId)
        File(context.filesDir, "projects/$projectId").deleteRecursively()
        val q = queue ?: return@withContext
        q.markDeleted(projectId)
        enqueueCloud(projectId, "borrado") { cloud ->
            val res = cloud.deleteProject(ownerId, projectId)
            if (res.isSuccess) q.clearDeleted(projectId)
            res
        }
    }

    suspend fun updateProjectViewportState(
        projectId: String,
        decimationPercent: Int? = null,
        renderMode: String? = null,
        showGrid: Boolean? = null,
        cameraStateJson: String? = null,
        vertexCount: Int? = null,
        triangleCount: Int? = null,
        originalTriangleCount: Int? = null,
        syncToCloud: Boolean = true,
    ) = withContext(Dispatchers.IO) {
        val current = dao.getProjectById(projectId) ?: return@withContext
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
        if (syncToCloud) enqueueProjectUpsert(updated)
    }

    suspend fun saveProjectThumbnailBase64(projectId: String, dataUrl: String) = withContext(Dispatchers.IO) {
        val pureBase64 = dataUrl.substringAfter(",", dataUrl)
        if (pureBase64.isBlank()) return@withContext
        val bytes = try {
            Base64.decode(pureBase64, Base64.DEFAULT)
        } catch (_: IllegalArgumentException) {
            return@withContext
        }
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

    private suspend fun refreshProjectCounters(projectId: String): ScanProjectEntity? {
        val proj = dao.getProjectById(projectId) ?: return null
        val updated = proj.copy(
            photoCount = dao.getPhotosForProject(projectId).size,
            zoneCount = dao.getZonesForProject(projectId).size,
            updatedAt = System.currentTimeMillis()
        )
        dao.updateProject(updated)
        return updated
    }

    // ---------------------------------------------------------------------------------------------
    // Zones
    // ---------------------------------------------------------------------------------------------

    suspend fun toggleZoneVisibility(zone: SpatialZoneEntity) = withContext(Dispatchers.IO) {
        val current = dao.getZoneById(zone.id) ?: zone
        val updated = current.copy(isVisible = !current.isVisible, isIsolated = false)
        saveZoneSafe(updated)
        enqueueCloud(zone.projectId, "zona") { it.upsertZones(ownerId, zone.projectId, listOf(updated)) }
    }

    suspend fun isolateZone(projectId: String, targetZoneId: String) = withContext(Dispatchers.IO) {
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
        enqueueCloud(projectId, "zonas") { it.upsertZones(ownerId, projectId, updated) }
    }

    suspend fun showAllZones(projectId: String) = withContext(Dispatchers.IO) {
        val zones = dao.getZonesForProject(projectId)
        val updated = zones.map { it.copy(isVisible = true, isIsolated = false) }
        saveZonesSafe(updated)
        enqueueCloud(projectId, "zonas") { it.upsertZones(ownerId, projectId, updated) }
    }

    suspend fun createManualZone(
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
    ): SpatialZoneEntity = withContext(Dispatchers.IO) {
        val existingZones = dao.getZonesForProject(projectId)
        val orderIdx = existingZones.size
        val safeWidth = width.coerceIn(1.0f, 50f)
        val maxX = existingZones.maxOfOrNull { z ->
            val (hx, _) = GeometricReconstructionAnalyzer.rotatedHalfExtents(z.width, z.length, z.headingDeg)
            z.originX + hx
        }
        val originX = if (maxX == null) 0f else maxX + safeWidth * 0.5f + 1.2f
        val level = floorLevel.coerceIn(-10, 200)
        val newZone = SpatialZoneEntity(
            id = UUID.randomUUID().toString(),
            projectId = projectId,
            name = name.trim().ifBlank { "Zona ${orderIdx + 1}" }.take(120),
            zoneType = zoneType,
            floorLevel = level,
            colorHex = colorHex,
            originX = originX,
            originY = level * 3.1f,
            originZ = 0f,
            width = safeWidth,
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
        val proj = refreshProjectCounters(projectId)
        if (proj != null) {
            enqueueProjectUpsert(proj)
            enqueueCloud(projectId, "zona") { it.upsertZones(ownerId, projectId, listOf(newZone)) }
        }
        newZone
    }

    suspend fun updateZoneDetails(zone: SpatialZoneEntity) = withContext(Dispatchers.IO) {
        val current = dao.getZoneById(zone.id)
        val level = zone.floorLevel.coerceIn(-10, 200)
        val newWidth = zone.width.coerceIn(1.0f, 50f)
        val newLength = zone.length.coerceIn(1.0f, 50f)
        val elements = if (current != null) {
            GeometricReconstructionAnalyzer.reanchorElements(zone.elementsJson, current.width, current.length, newWidth, newLength)
        } else {
            zone.elementsJson
        }
        val sanitized = zone.copy(
            name = zone.name.trim().ifBlank { "Zona" }.take(120),
            floorLevel = level,
            originY = level * 3.1f,
            width = newWidth,
            height = zone.height.coerceIn(1.5f, 15f),
            length = newLength,
            floorMaterial = zone.floorMaterial.trim().ifBlank { "Pavimento arquitectónico" }.take(120),
            wallMaterial = zone.wallMaterial.trim().ifBlank { "Muro estructural" }.take(120),
            ceilingMaterial = zone.ceilingMaterial.trim().ifBlank { "Techo plano" }.take(120),
            elementsJson = elements,
        )
        saveZoneSafe(sanitized)
        enqueueCloud(sanitized.projectId, "zona") { it.upsertZones(ownerId, sanitized.projectId, listOf(sanitized)) }
    }

    suspend fun deleteZone(zone: SpatialZoneEntity) = withContext(Dispatchers.IO) {
        val photosInZone = dao.getPhotosForZone(zone.id)
        val notesInZone = dao.getNotesForProject(zone.projectId).filter { it.zoneId == zone.id }
        db.withTransaction {
            dao.deleteNotesForZone(zone.id)
            dao.deleteZoneById(zone.id)
        }
        photosInZone.forEach { deletePhotoFiles(it) }
        val proj = refreshProjectCounters(zone.projectId)
        enqueueCloud(zone.projectId, "borrar zona") { cloud ->
            for (n in notesInZone) {
                val r = cloud.deleteNote(ownerId, zone.projectId, n.id)
                if (r.isFailure) return@enqueueCloud r
            }
            cloud.deleteZone(ownerId, zone.projectId, zone.id)
        }
        if (proj != null) enqueueProjectUpsert(proj)
    }

    // ---------------------------------------------------------------------------------------------
    // Notes
    // ---------------------------------------------------------------------------------------------

    suspend fun createNote(
        projectId: String,
        zoneId: String,
        title: String,
        description: String,
        category: String,
        colorHex: String,
        posX: Float,
        posY: Float,
        posZ: Float,
    ): SpatialNoteEntity = withContext(Dispatchers.IO) {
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
        dao.getProjectById(projectId)?.let { enqueueProjectUpsert(it) }
        enqueueCloud(projectId, "nota") { it.upsertNotes(ownerId, projectId, listOf(note)) }
        note
    }

    suspend fun updateNote(note: SpatialNoteEntity) = withContext(Dispatchers.IO) {
        val sanitized = note.copy(
            title = note.title.trim().ifBlank { "Nota 3D" }.take(80),
            description = note.description.trim().take(300),
            updatedAt = System.currentTimeMillis()
        )
        if (dao.getNoteById(sanitized.id) != null) dao.updateNote(sanitized) else dao.upsertNote(sanitized)
        enqueueCloud(sanitized.projectId, "nota") { it.upsertNotes(ownerId, sanitized.projectId, listOf(sanitized)) }
    }

    suspend fun deleteNote(note: SpatialNoteEntity) = withContext(Dispatchers.IO) {
        dao.deleteNoteById(note.id)
        enqueueCloud(note.projectId, "borrar nota") { it.deleteNote(ownerId, note.projectId, note.id) }
    }

    // ---------------------------------------------------------------------------------------------
    // Photos
    // ---------------------------------------------------------------------------------------------

    /**
     * Runs the photo-to-3D pipeline and stores the result atomically. Returns as soon as the data is
     * saved on the device; the cloud copy is updated in the background.
     */
    suspend fun ingestPhotosToProject(
        projectId: String,
        uris: List<Uri>,
        onProgress: (BatchProgress) -> Unit,
        roomHints: List<Int>? = null,
    ): BatchIngestionResult {
        val existingZones = withContext(Dispatchers.IO) { dao.getZonesForProject(projectId) }
        val existingPhotos = withContext(Dispatchers.IO) { dao.getPhotosForProject(projectId) }

        val result = engine.ingestPhotoBatch(
            projectId = projectId,
            uris = uris,
            existingZones = existingZones,
            existingPhotos = existingPhotos,
            onProgress = onProgress,
            roomHints = roomHints
        )
        if (result.addedPhotos.isEmpty() && result.updatedZones.isEmpty()) return result

        val updatedProject = withContext(Dispatchers.IO) {
            if (dao.getProjectById(projectId) == null) {
                // The project was deleted while the photos were being processed
                result.addedPhotos.forEach { deletePhotoFiles(it) }
                return@withContext null
            }
            try {
                db.withTransaction {
                    saveZonesSafe(result.updatedZones)
                    if (result.addedPhotos.isNotEmpty()) dao.upsertPhotos(result.addedPhotos)
                }
            } catch (e: Exception) {
                result.addedPhotos.forEach { deletePhotoFiles(it) }
                throw e
            }
            refreshProjectCounters(projectId)
        } ?: return result.copy(updatedZones = emptyList(), addedPhotos = emptyList())

        enqueueProjectUpsert(updatedProject)
        if (result.updatedZones.isNotEmpty()) {
            val zones = result.updatedZones
            enqueueCloud(projectId, "zonas escaneadas") { it.upsertZones(ownerId, projectId, zones) }
        }
        return result
    }

    /**
     * Deletes a photo, its texture files, and regenerates only the affected zone (removing the zone
     * when it becomes empty).
     */
    suspend fun deletePhotoAndRegenerateZone(photo: ProjectPhotoEntity) = withContext(Dispatchers.IO) {
        dao.deletePhotoById(photo.id)
        deletePhotoFiles(photo)

        val remainingInZone = dao.getPhotosForZone(photo.zoneId)
        if (remainingInZone.isEmpty()) {
            dao.deleteZoneById(photo.zoneId)
            enqueueCloud(photo.projectId, "borrar zona") { it.deleteZone(ownerId, photo.projectId, photo.zoneId) }
        } else {
            val zone = dao.getZoneById(photo.zoneId)
            if (zone != null) {
                val (updatedZone, updatedPhotos) = engine.recalculateZoneAfterPhotoRemoval(zone, remainingInZone, photo)
                db.withTransaction {
                    saveZoneSafe(updatedZone)
                    dao.upsertPhotos(updatedPhotos)
                }
                enqueueCloud(photo.projectId, "zona") { it.upsertZones(ownerId, photo.projectId, listOf(updatedZone)) }
            }
        }
        refreshProjectCounters(photo.projectId)?.let { enqueueProjectUpsert(it) }
    }

    private fun deletePhotoFiles(p: ProjectPhotoEntity) {
        File(p.texturePath).delete()
        File(p.thumbPath).delete()
        if (p.floorTexturePath.isNotBlank()) File(p.floorTexturePath).delete()
        if (p.ceilingTexturePath.isNotBlank()) File(p.ceilingTexturePath).delete()
    }

    // ---------------------------------------------------------------------------------------------
    // Import / export
    // ---------------------------------------------------------------------------------------------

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

    suspend fun importJson(sourceUri: Uri): ScanProjectEntity {
        val bundle = backupExporter.importProjectJson(sourceUri)
        val project = bundle.project.copy(ownerId = ownerId)
        withContext(Dispatchers.IO) {
            db.withTransaction {
                dao.upsertProject(project)
                if (bundle.zones.isNotEmpty()) dao.upsertZones(bundle.zones)
                if (bundle.photos.isNotEmpty()) dao.upsertPhotos(bundle.photos)
                if (bundle.notes.isNotEmpty()) dao.upsertNotes(bundle.notes)
            }
        }
        enqueueProjectUpsert(project)
        if (bundle.zones.isNotEmpty()) enqueueCloud(project.id, "zonas") { it.upsertZones(ownerId, project.id, bundle.zones) }
        if (bundle.notes.isNotEmpty()) enqueueCloud(project.id, "notas") { it.upsertNotes(ownerId, project.id, bundle.notes) }
        return project
    }

    // ---------------------------------------------------------------------------------------------
    // Room helpers and cloud merges
    // ---------------------------------------------------------------------------------------------

    private suspend fun saveZoneSafe(zone: SpatialZoneEntity) {
        // UPDATE keeps child photos; REPLACE would cascade-delete them
        if (dao.getZoneById(zone.id) != null) dao.updateZone(zone) else dao.upsertZone(zone)
    }

    private suspend fun saveZonesSafe(zones: List<SpatialZoneEntity>) {
        for (z in zones) saveZoneSafe(z)
    }

    private suspend fun mergeCloudProjectIntoRoom(cloud: CloudScanProject) {
        val existing = dao.getProjectById(cloud.id)
        if (existing != null && existing.ownerId.isNotBlank() && existing.ownerId != ownerId) return
        val createdMs = cloud.createdAt?.toDate()?.time ?: existing?.createdAt ?: System.currentTimeMillis()
        val updatedMs = cloud.updatedAt?.toDate()?.time ?: existing?.updatedAt ?: System.currentTimeMillis()

        if (existing != null) {
            val merged = existing.copy(
                name = cloud.name.ifBlank { existing.name },
                updatedAt = maxOf(existing.updatedAt, updatedMs),
                decimationPercent = cloud.decimationPercent.toInt().coerceIn(15, 100),
                renderMode = cloud.renderMode.ifBlank { existing.renderMode },
                showGrid = cloud.showGrid,
                cameraStateJson = cloud.cameraStateJson.ifBlank { existing.cameraStateJson },
                ownerId = ownerId,
            )
            if (merged != existing) dao.updateProject(merged)
        } else {
            dao.upsertProject(
                ScanProjectEntity(
                    id = cloud.id,
                    name = cloud.name.ifBlank { "Proyecto 3D" },
                    createdAt = createdMs,
                    updatedAt = updatedMs,
                    thumbnailPath = null,
                    photoCount = 0,
                    zoneCount = cloud.zoneCount.toInt(),
                    vertexCount = cloud.vertexCount.toInt(),
                    triangleCount = cloud.triangleCount.toInt(),
                    originalTriangleCount = cloud.originalTriangleCount.toInt(),
                    decimationPercent = cloud.decimationPercent.toInt().coerceIn(15, 100),
                    renderMode = cloud.renderMode.ifBlank { "TEXTURED" },
                    showGrid = cloud.showGrid,
                    cameraStateJson = cloud.cameraStateJson,
                    ownerId = ownerId,
                )
            )
        }
    }

    private suspend fun mergeCloudZoneIntoRoom(projectId: String, cloud: CloudSpatialZone) {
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
        if (merged != existing) saveZoneSafe(merged)
    }

    private suspend fun mergeCloudNoteIntoRoom(projectId: String, cloud: CloudSpatialNote) {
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
        if (existing == null) dao.upsertNote(merged) else if (merged != existing) dao.updateNote(merged)
    }
}
