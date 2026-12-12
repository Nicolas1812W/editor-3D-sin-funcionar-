package com.example.data.cloud

import android.content.Context
import com.example.R
import com.example.data.db.ScanProjectEntity
import com.example.data.db.SpatialNoteEntity
import com.example.data.db.SpatialZoneEntity
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

private val VALID_RENDER_MODES = setOf("TEXTURED", "SOLID", "WIREFRAME", "ZONE_MAP")
private val VALID_ZONE_TYPES = setOf(
    "HABITACION", "PASILLO", "BIFURCACION", "PISO", "EXTERIOR",
    "SALA", "COCINA", "BANO", "OFICINA", "ESCALERA", "GARAJE", "PATIO", "OBJETO"
)
private val VALID_CONNECTION_TYPES = setOf("CONTINUOUS", "DETACHED")
private val VALID_NOTE_CATEGORIES = setOf("LUGAR", "ACCESO", "MEDIDA", "OBJETO", "AVISO")

/**
 * Authenticated Firestore repository syncing per-user scan projects and spatial zone topology
 * against the provisioned named database (`R.string.firestore_database_id`).
 */
class CloudSyncRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth,
) {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        )
    )

    private fun requireUserId(): String {
        return auth.currentUser?.uid?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("El usuario debe iniciar sesión con Google antes de acceder a Firestore.")
    }

    fun observeUserProjects(userId: String): Flow<List<CloudScanProject>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "La sesión activa cambió; lectura cancelada." }
        val path = "users/$uid/projects"
        emitAll(
            db.collection("users").document(uid).collection("projects")
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        CloudScanProject::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    fun observeProjectZones(userId: String, projectId: String): Flow<List<CloudSpatialZone>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "La sesión activa cambió; lectura cancelada." }
        require(projectId.isNotBlank()) { "projectId no puede estar vacío." }
        val path = "users/$uid/projects/$projectId/zones"
        emitAll(
            db.collection("users").document(uid)
                .collection("projects").document(projectId)
                .collection("zones")
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        CloudSpatialZone::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    suspend fun upsertProject(userId: String, project: ScanProjectEntity): Result<Unit> {
        val docPath = "users/$userId/projects/${project.id}"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "No se permite escribir proyectos de otro usuario." }
            require(project.id.isNotBlank()) { "El identificador del proyecto es obligatorio." }

            val docRef = db.collection("users").document(uid)
                .collection("projects").document(project.id)

            val cleanName = project.name.trim().ifBlank { "Proyecto 3D" }.take(120)
            val cleanRenderMode = project.renderMode.takeIf { it in VALID_RENDER_MODES } ?: "TEXTURED"
            val cleanCamera = project.cameraStateJson.take(2000)

            val existingSnap = docRef.get().await()
            if (existingSnap.exists()) {
                // Partial update preserving immutable userId and createdAt
                val updatePayload = mapOf<String, Any>(
                    "name" to cleanName,
                    "photoCount" to project.photoCount.coerceIn(0, 100_000).toLong(),
                    "zoneCount" to project.zoneCount.coerceIn(0, 10_000).toLong(),
                    "vertexCount" to project.vertexCount.coerceIn(0, 50_000_000).toLong(),
                    "triangleCount" to project.triangleCount.coerceIn(0, 50_000_000).toLong(),
                    "originalTriangleCount" to project.originalTriangleCount.coerceIn(0, 50_000_000).toLong(),
                    "decimationPercent" to project.decimationPercent.coerceIn(15, 100).toLong(),
                    "renderMode" to cleanRenderMode,
                    "showGrid" to project.showGrid,
                    "cameraStateJson" to cleanCamera,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                docRef.update(updatePayload).await()
            } else {
                // Create payload matching firestore.rules exact allowlist (no 'id' field)
                val createPayload = mapOf<String, Any>(
                    "userId" to uid,
                    "name" to cleanName,
                    "photoCount" to project.photoCount.coerceIn(0, 100_000).toLong(),
                    "zoneCount" to project.zoneCount.coerceIn(0, 10_000).toLong(),
                    "vertexCount" to project.vertexCount.coerceIn(0, 50_000_000).toLong(),
                    "triangleCount" to project.triangleCount.coerceIn(0, 50_000_000).toLong(),
                    "originalTriangleCount" to project.originalTriangleCount.coerceIn(0, 50_000_000).toLong(),
                    "decimationPercent" to project.decimationPercent.coerceIn(15, 100).toLong(),
                    "renderMode" to cleanRenderMode,
                    "showGrid" to project.showGrid,
                    "cameraStateJson" to cleanCamera,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                docRef.set(createPayload).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteProject(userId: String, projectId: String): Result<Unit> {
        val docPath = "users/$userId/projects/$projectId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "No se permite eliminar proyectos de otro usuario." }
            val projRef = db.collection("users").document(uid)
                .collection("projects").document(projectId)
            val zonesSnap = projRef.collection("zones").get().await()
            for (zDoc in zonesSnap.documents) {
                zDoc.reference.delete().await()
            }
            val notesSnap = projRef.collection("notes").get().await()
            for (nDoc in notesSnap.documents) {
                nDoc.reference.delete().await()
            }
            projRef.delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    suspend fun upsertZones(
        userId: String,
        projectId: String,
        zones: List<SpatialZoneEntity>
    ): Result<Unit> {
        val basePath = "users/$userId/projects/$projectId/zones"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "No se permite escribir zonas de otro usuario." }
            val zonesCol = db.collection("users").document(uid)
                .collection("projects").document(projectId)
                .collection("zones")

            for (zone in zones) {
                val docRef = zonesCol.document(zone.id)
                val cleanName = zone.name.trim().ifBlank { "Zona" }.take(120)
                val cleanType = zone.zoneType.takeIf { it in VALID_ZONE_TYPES } ?: "HABITACION"
                val cleanConn = zone.connectionType.takeIf { it in VALID_CONNECTION_TYPES } ?: "DETACHED"
                val cleanColor = zone.colorHex.takeIf { it.length in 4..9 } ?: "#06B6D4"

                val existingSnap = docRef.get().await()
                if (existingSnap.exists()) {
                    docRef.update(
                        mapOf<String, Any>(
                            "name" to cleanName,
                            "zoneType" to cleanType,
                            "floorLevel" to zone.floorLevel.coerceIn(-10, 200).toLong(),
                            "colorHex" to cleanColor,
                            "originX" to zone.originX.toDouble(),
                            "originY" to zone.originY.toDouble(),
                            "originZ" to zone.originZ.toDouble(),
                            "width" to zone.width.coerceIn(0.5f, 200f).toDouble(),
                            "height" to zone.height.coerceIn(0.5f, 100f).toDouble(),
                            "length" to zone.length.coerceIn(0.5f, 200f).toDouble(),
                            "headingDeg" to zone.headingDeg.toDouble(),
                            "connectionType" to cleanConn,
                            "visible" to zone.isVisible,
                            "isolated" to zone.isIsolated,
                            "floorMaterial" to zone.floorMaterial.take(120),
                            "wallMaterial" to zone.wallMaterial.take(120),
                            "ceilingMaterial" to zone.ceilingMaterial.take(120),
                            "orderIndex" to zone.orderIndex.coerceIn(0, 10_000).toLong(),
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                } else {
                    docRef.set(
                        mapOf<String, Any>(
                            "userId" to uid,
                            "projectId" to projectId,
                            "name" to cleanName,
                            "zoneType" to cleanType,
                            "floorLevel" to zone.floorLevel.coerceIn(-10, 200).toLong(),
                            "colorHex" to cleanColor,
                            "originX" to zone.originX.toDouble(),
                            "originY" to zone.originY.toDouble(),
                            "originZ" to zone.originZ.toDouble(),
                            "width" to zone.width.coerceIn(0.5f, 200f).toDouble(),
                            "height" to zone.height.coerceIn(0.5f, 100f).toDouble(),
                            "length" to zone.length.coerceIn(0.5f, 200f).toDouble(),
                            "headingDeg" to zone.headingDeg.toDouble(),
                            "connectionType" to cleanConn,
                            "visible" to zone.isVisible,
                            "isolated" to zone.isIsolated,
                            "floorMaterial" to zone.floorMaterial.take(120),
                            "wallMaterial" to zone.wallMaterial.take(120),
                            "ceilingMaterial" to zone.ceilingMaterial.take(120),
                            "orderIndex" to zone.orderIndex.coerceIn(0, 10_000).toLong(),
                            "createdAt" to FieldValue.serverTimestamp(),
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, basePath)
            Result.failure(e)
        }
    }

    suspend fun deleteZone(userId: String, projectId: String, zoneId: String): Result<Unit> {
        val docPath = "users/$userId/projects/$projectId/zones/$zoneId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "No se permite eliminar zonas de otro usuario." }
            db.collection("users").document(uid)
                .collection("projects").document(projectId)
                .collection("zones").document(zoneId)
                .delete()
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    /** Deletes cloud zones of the project that no longer exist on this device. */
    suspend fun pruneZones(userId: String, projectId: String, keepIds: Set<String>): Result<Unit> =
        pruneCollection(userId, projectId, "zones", keepIds)

    /** Deletes cloud notes of the project that no longer exist on this device. */
    suspend fun pruneNotes(userId: String, projectId: String, keepIds: Set<String>): Result<Unit> =
        pruneCollection(userId, projectId, "notes", keepIds)

    private suspend fun pruneCollection(
        userId: String,
        projectId: String,
        collection: String,
        keepIds: Set<String>,
    ): Result<Unit> {
        val basePath = "users/$userId/projects/$projectId/$collection"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "No se permite modificar datos de otro usuario." }
            val snap = db.collection("users").document(uid)
                .collection("projects").document(projectId)
                .collection(collection)
                .get()
                .await()
            for (doc in snap.documents) {
                if (doc.id !in keepIds) doc.reference.delete().await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, basePath)
            Result.failure(e)
        }
    }

    fun observeProjectNotes(userId: String, projectId: String): Flow<List<CloudSpatialNote>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "La sesión activa cambió; lectura cancelada." }
        require(projectId.isNotBlank()) { "projectId no puede estar vacío." }
        val path = "users/$uid/projects/$projectId/notes"
        emitAll(
            db.collection("users").document(uid)
                .collection("projects").document(projectId)
                .collection("notes")
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        CloudSpatialNote::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    suspend fun upsertNotes(
        userId: String,
        projectId: String,
        notes: List<SpatialNoteEntity>
    ): Result<Unit> {
        val basePath = "users/$userId/projects/$projectId/notes"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "No se permite escribir notas de otro usuario." }
            val notesCol = db.collection("users").document(uid)
                .collection("projects").document(projectId)
                .collection("notes")

            for (note in notes) {
                val docRef = notesCol.document(note.id)
                val cleanTitle = note.title.trim().ifBlank { "Nota 3D" }.take(80)
                val cleanDesc = note.description.trim().take(300)
                val cleanCat = note.category.takeIf { it in VALID_NOTE_CATEGORIES } ?: "LUGAR"
                val cleanColor = note.colorHex.takeIf { it.length in 4..9 } ?: "#06B6D4"
                val cleanZoneId = note.zoneId.take(128)

                val existingSnap = docRef.get().await()
                if (existingSnap.exists()) {
                    docRef.update(
                        mapOf<String, Any>(
                            "zoneId" to cleanZoneId,
                            "title" to cleanTitle,
                            "description" to cleanDesc,
                            "category" to cleanCat,
                            "colorHex" to cleanColor,
                            "posX" to note.posX.toDouble(),
                            "posY" to note.posY.toDouble(),
                            "posZ" to note.posZ.toDouble(),
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                } else {
                    docRef.set(
                        mapOf<String, Any>(
                            "userId" to uid,
                            "projectId" to projectId,
                            "zoneId" to cleanZoneId,
                            "title" to cleanTitle,
                            "description" to cleanDesc,
                            "category" to cleanCat,
                            "colorHex" to cleanColor,
                            "posX" to note.posX.toDouble(),
                            "posY" to note.posY.toDouble(),
                            "posZ" to note.posZ.toDouble(),
                            "createdAt" to FieldValue.serverTimestamp(),
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, basePath)
            Result.failure(e)
        }
    }

    suspend fun deleteNote(userId: String, projectId: String, noteId: String): Result<Unit> {
        val docPath = "users/$userId/projects/$projectId/notes/$noteId"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "No se permite eliminar notas de otro usuario." }
            db.collection("users").document(uid)
                .collection("projects").document(projectId)
                .collection("notes").document(noteId)
                .delete()
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }
}
