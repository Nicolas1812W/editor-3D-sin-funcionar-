package com.example.data.cloud

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

@Keep
@IgnoreExtraProperties
data class CloudScanProject(
    @DocumentId val id: String = "",
    val userId: String = "",
    val name: String = "",
    val photoCount: Long = 0L,
    val zoneCount: Long = 0L,
    val vertexCount: Long = 0L,
    val triangleCount: Long = 0L,
    val originalTriangleCount: Long = 0L,
    val decimationPercent: Long = 100L,
    val renderMode: String = "TEXTURED",
    val showGrid: Boolean = true,
    val cameraStateJson: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class CloudSpatialZone(
    @DocumentId val id: String = "",
    val userId: String = "",
    val projectId: String = "",
    val name: String = "",
    val zoneType: String = "HABITACION",
    val floorLevel: Long = 0L,
    val colorHex: String = "#06B6D4",
    val originX: Double = 0.0,
    val originY: Double = 0.0,
    val originZ: Double = 0.0,
    val width: Double = 4.2,
    val height: Double = 2.8,
    val length: Double = 5.4,
    val headingDeg: Double = 0.0,
    val connectionType: String = "DETACHED",
    val visible: Boolean = true,
    val isolated: Boolean = false,
    val floorMaterial: String = "Pavimento arquitectónico",
    val wallMaterial: String = "Muro estructural",
    val ceilingMaterial: String = "Techo plano",
    val orderIndex: Long = 0L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class CloudSpatialNote(
    @DocumentId val id: String = "",
    val userId: String = "",
    val projectId: String = "",
    val zoneId: String = "",
    val title: String = "",
    val description: String = "",
    val category: String = "LUGAR",
    val colorHex: String = "#06B6D4",
    val posX: Double = 0.0,
    val posY: Double = 2.0,
    val posZ: Double = 0.0,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)
