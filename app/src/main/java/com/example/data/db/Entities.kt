package com.example.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "scan_projects")
data class ScanProjectEntity(
    @PrimaryKey val id: String,
    val name: String,
    val createdAt: Long,
    val updatedAt: Long,
    val thumbnailPath: String? = null,
    val photoCount: Int = 0,
    val zoneCount: Int = 0,
    val vertexCount: Int = 0,
    val triangleCount: Int = 0,
    val originalTriangleCount: Int = 0,
    val decimationPercent: Int = 100,
    val renderMode: String = "TEXTURED", // TEXTURED, SOLID, WIREFRAME, ZONE_MAP
    val showGrid: Boolean = true,
    val cameraStateJson: String = "",
    /** Account that owns the project: Firebase uid, or [LOCAL_OWNER_ID] for device-only mode. */
    @ColumnInfo(defaultValue = "") val ownerId: String = "",
)

/** Owner id used for projects created without a Google account (device-only mode). */
const val LOCAL_OWNER_ID = "local"


@Entity(
    tableName = "spatial_zones",
    foreignKeys = [
        ForeignKey(
            entity = ScanProjectEntity::class,
            parentColumns = ["id"],
            childColumns = ["projectId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("projectId")]
)
data class SpatialZoneEntity(
    @PrimaryKey val id: String,
    val projectId: String,
    val name: String,
    val zoneType: String, // HABITACION, PASILLO, BIFURCACION, PISO, EXTERIOR
    val floorLevel: Int = 0,
    val colorHex: String = "#06B6D4",
    val originX: Float = 0f,
    val originY: Float = 0f,
    val originZ: Float = 0f,
    val width: Float = 4.2f,
    val height: Float = 2.8f,
    val length: Float = 5.4f,
    val headingDeg: Float = 0f,
    val parentZoneId: String? = null,
    val connectionType: String = "DETACHED", // CONTINUOUS, DETACHED
    val isVisible: Boolean = true,
    val isIsolated: Boolean = false,
    val floorMaterial: String = "Superficie estándar",
    val wallMaterial: String = "Muro arquitectónico",
    val ceilingMaterial: String = "Techo liso",
    val elementsJson: String = "[]", // JSON array of 3D openings (DOOR, WINDOW) and volumetric objects
    val orderIndex: Int = 0,
)

@Entity(
    tableName = "project_photos",
    foreignKeys = [
        ForeignKey(
            entity = ScanProjectEntity::class,
            parentColumns = ["id"],
            childColumns = ["projectId"],
            onDelete = ForeignKey.CASCADE
        ),
        ForeignKey(
            entity = SpatialZoneEntity::class,
            parentColumns = ["id"],
            childColumns = ["zoneId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("projectId"), Index("zoneId")]
)
data class ProjectPhotoEntity(
    @PrimaryKey val id: String,
    val projectId: String,
    val zoneId: String,
    val fileName: String,
    val texturePath: String,
    val thumbPath: String,
    val floorTexturePath: String = "",
    val ceilingTexturePath: String = "",
    val depthGridJson: String = "", // Quantized 16x16 (256 integers 0..255) monocular relief map
    val horizonY: Float = 0.50f,
    val floorSplitY: Float = 0.72f,
    val ceilSplitY: Float = 0.24f,
    val widthPx: Int,
    val heightPx: Int,
    val assignedSide: String, // FRONTAL, TRASERA, IZQUIERDA, DERECHA, SUELO, TECHO
    val continuityScore: Float,
    val sharpnessScore: Float,
    val dominantHue: Float,
    val edgeDensity: Float,
    val vanishingX: Float,
    val vanishingY: Float,
    val featureVectorJson: String,
    val meshSegmentIdsJson: String,
    val aiZoneLabel: String = "",
    val aiMaterialsSummary: String = "",
    val aiSummary: String = "",
    val hasDoorway: Boolean = false,
    val hasWindow: Boolean = false,
    val isBlurry: Boolean = false,
    val sequenceIndex: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "spatial_notes",
    foreignKeys = [
        ForeignKey(
            entity = ScanProjectEntity::class,
            parentColumns = ["id"],
            childColumns = ["projectId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("projectId"), Index("zoneId")]
)
data class SpatialNoteEntity(
    @PrimaryKey val id: String,
    val projectId: String,
    val zoneId: String = "",
    val title: String,
    val description: String = "",
    val category: String = "LUGAR", // LUGAR, ACCESO, MEDIDA, OBJETO, AVISO
    val colorHex: String = "#06B6D4",
    val posX: Float = 0f,
    val posY: Float = 2.0f,
    val posZ: Float = 0f,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)
