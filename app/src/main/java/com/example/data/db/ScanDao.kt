package com.example.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface ScanDao {

    // Projects
    @Query("SELECT * FROM scan_projects ORDER BY updatedAt DESC")
    fun observeAllProjects(): Flow<List<ScanProjectEntity>>

    @Query("SELECT * FROM scan_projects WHERE ownerId = :ownerId ORDER BY updatedAt DESC")
    fun observeProjectsForOwner(ownerId: String): Flow<List<ScanProjectEntity>>

    @Query("SELECT * FROM scan_projects WHERE id = :projectId")
    fun observeProject(projectId: String): Flow<ScanProjectEntity?>

    @Query("SELECT * FROM scan_projects WHERE id = :projectId")
    suspend fun getProjectById(projectId: String): ScanProjectEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertProject(project: ScanProjectEntity)

    @Update
    suspend fun updateProject(project: ScanProjectEntity)

    @Query("DELETE FROM scan_projects WHERE id = :projectId")
    suspend fun deleteProjectById(projectId: String)

    // Zones
    @Query("SELECT * FROM spatial_zones WHERE projectId = :projectId ORDER BY floorLevel ASC, orderIndex ASC")
    fun observeZonesForProject(projectId: String): Flow<List<SpatialZoneEntity>>

    @Query("SELECT * FROM spatial_zones WHERE projectId = :projectId ORDER BY floorLevel ASC, orderIndex ASC")
    suspend fun getZonesForProject(projectId: String): List<SpatialZoneEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertZones(zones: List<SpatialZoneEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertZone(zone: SpatialZoneEntity)

    @Update
    suspend fun updateZone(zone: SpatialZoneEntity)

    @Update
    suspend fun updateZones(zones: List<SpatialZoneEntity>)

    @Query("SELECT * FROM spatial_zones WHERE id = :zoneId")
    suspend fun getZoneById(zoneId: String): SpatialZoneEntity?

    @Query("DELETE FROM spatial_zones WHERE id = :zoneId")
    suspend fun deleteZoneById(zoneId: String)

    @Query("DELETE FROM spatial_zones WHERE projectId = :projectId")
    suspend fun deleteZonesForProject(projectId: String)

    // Photos
    @Query("SELECT * FROM project_photos WHERE projectId = :projectId ORDER BY sequenceIndex ASC, createdAt ASC")
    fun observePhotosForProject(projectId: String): Flow<List<ProjectPhotoEntity>>

    @Query("SELECT * FROM project_photos WHERE projectId = :projectId ORDER BY sequenceIndex ASC, createdAt ASC")
    suspend fun getPhotosForProject(projectId: String): List<ProjectPhotoEntity>

    @Query("SELECT * FROM project_photos WHERE zoneId = :zoneId ORDER BY sequenceIndex ASC")
    suspend fun getPhotosForZone(zoneId: String): List<ProjectPhotoEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPhotos(photos: List<ProjectPhotoEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPhoto(photo: ProjectPhotoEntity)

    @Query("DELETE FROM project_photos WHERE id = :photoId")
    suspend fun deletePhotoById(photoId: String)

    // Floating 3D Spatial Notes
    @Query("SELECT * FROM spatial_notes WHERE projectId = :projectId ORDER BY createdAt ASC")
    fun observeNotesForProject(projectId: String): Flow<List<SpatialNoteEntity>>

    @Query("SELECT * FROM spatial_notes WHERE projectId = :projectId ORDER BY createdAt ASC")
    suspend fun getNotesForProject(projectId: String): List<SpatialNoteEntity>

    @Query("SELECT * FROM spatial_notes WHERE id = :noteId")
    suspend fun getNoteById(noteId: String): SpatialNoteEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertNote(note: SpatialNoteEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertNotes(notes: List<SpatialNoteEntity>)

    @Update
    suspend fun updateNote(note: SpatialNoteEntity)

    @Query("DELETE FROM spatial_notes WHERE id = :noteId")
    suspend fun deleteNoteById(noteId: String)

    @Query("DELETE FROM spatial_notes WHERE zoneId = :zoneId")
    suspend fun deleteNotesForZone(zoneId: String)
}
