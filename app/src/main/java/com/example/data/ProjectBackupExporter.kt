package com.example.data

import android.content.Context
import android.net.Uri
import android.util.Base64
import com.example.data.db.ProjectPhotoEntity
import com.example.data.db.ScanProjectEntity
import com.example.data.db.SpatialNoteEntity
import com.example.data.db.SpatialZoneEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

data class ImportedProjectBundle(
    val project: ScanProjectEntity,
    val zones: List<SpatialZoneEntity>,
    val photos: List<ProjectPhotoEntity>,
    val notes: List<SpatialNoteEntity> = emptyList(),
)

/**
 * Handles portable full-project JSON backup/restore and standard binary glTF 2.0 (.glb) 3D model export.
 */
class ProjectBackupExporter(private val context: Context) {

    /**
     * Exports the full project (metadata, spatial zones, camera settings, photo descriptors and
     * compressed thumbnails/textures) to a portable JSON file via Android SAF Uri.
     */
    suspend fun exportProjectJson(
        targetUri: Uri,
        project: ScanProjectEntity,
        zones: List<SpatialZoneEntity>,
        photos: List<ProjectPhotoEntity>,
        notes: List<SpatialNoteEntity> = emptyList(),
    ) = withContext(Dispatchers.IO) {
        val root = JSONObject().apply {
            put("format", "editor3d_planos_backup")
            put("version", 2)
            put("exportedAt", System.currentTimeMillis())

            put("project", JSONObject().apply {
                put("name", project.name)
                put("decimationPercent", project.decimationPercent)
                put("renderMode", project.renderMode)
                put("showGrid", project.showGrid)
                put("cameraStateJson", project.cameraStateJson)
                put("vertexCount", project.vertexCount)
                put("triangleCount", project.triangleCount)
                put("originalTriangleCount", project.originalTriangleCount)
            })

            val zonesArr = JSONArray()
            for (z in zones) {
                zonesArr.put(JSONObject().apply {
                    put("id", z.id)
                    put("name", z.name)
                    put("zoneType", z.zoneType)
                    put("floorLevel", z.floorLevel)
                    put("colorHex", z.colorHex)
                    put("originX", z.originX.toDouble())
                    put("originY", z.originY.toDouble())
                    put("originZ", z.originZ.toDouble())
                    put("width", z.width.toDouble())
                    put("height", z.height.toDouble())
                    put("length", z.length.toDouble())
                    put("headingDeg", z.headingDeg.toDouble())
                    put("parentZoneId", z.parentZoneId ?: JSONObject.NULL)
                    put("connectionType", z.connectionType)
                    put("isVisible", z.isVisible)
                    put("floorMaterial", z.floorMaterial)
                    put("wallMaterial", z.wallMaterial)
                    put("ceilingMaterial", z.ceilingMaterial)
                    put("elementsJson", z.elementsJson)
                    put("orderIndex", z.orderIndex)
                })
            }
            put("zones", zonesArr)

            val photosArr = JSONArray()
            for (p in photos) {
                val texBytes = File(p.texturePath).takeIf { it.exists() }?.readBytes()
                val thumbBytes = File(p.thumbPath).takeIf { it.exists() }?.readBytes()
                val floorTexBytes = p.floorTexturePath.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.exists() }?.readBytes()
                val ceilTexBytes = p.ceilingTexturePath.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.exists() }?.readBytes()
                photosArr.put(JSONObject().apply {
                    put("zoneId", p.zoneId)
                    put("fileName", p.fileName)
                    put("widthPx", p.widthPx)
                    put("heightPx", p.heightPx)
                    put("assignedSide", p.assignedSide)
                    put("continuityScore", p.continuityScore.toDouble())
                    put("sharpnessScore", p.sharpnessScore.toDouble())
                    put("dominantHue", p.dominantHue.toDouble())
                    put("edgeDensity", p.edgeDensity.toDouble())
                    put("vanishingX", p.vanishingX.toDouble())
                    put("vanishingY", p.vanishingY.toDouble())
                    put("horizonY", p.horizonY.toDouble())
                    put("floorSplitY", p.floorSplitY.toDouble())
                    put("ceilSplitY", p.ceilSplitY.toDouble())
                    put("depthGridJson", p.depthGridJson)
                    put("featureVectorJson", p.featureVectorJson)
                    put("meshSegmentIdsJson", p.meshSegmentIdsJson)
                    put("aiZoneLabel", p.aiZoneLabel)
                    put("aiMaterialsSummary", p.aiMaterialsSummary)
                    put("aiSummary", p.aiSummary)
                    put("hasDoorway", p.hasDoorway)
                    put("hasWindow", p.hasWindow)
                    put("isBlurry", p.isBlurry)
                    put("sequenceIndex", p.sequenceIndex)
                    if (texBytes != null) {
                        put("textureBase64", Base64.encodeToString(texBytes, Base64.NO_WRAP))
                    }
                    if (thumbBytes != null) {
                        put("thumbBase64", Base64.encodeToString(thumbBytes, Base64.NO_WRAP))
                    }
                    if (floorTexBytes != null) {
                        put("floorTextureBase64", Base64.encodeToString(floorTexBytes, Base64.NO_WRAP))
                    }
                    if (ceilTexBytes != null) {
                        put("ceilingTextureBase64", Base64.encodeToString(ceilTexBytes, Base64.NO_WRAP))
                    }
                })
            }
            put("photos", photosArr)

            val notesArr = JSONArray()
            for (n in notes) {
                notesArr.put(JSONObject().apply {
                    put("zoneId", n.zoneId)
                    put("title", n.title)
                    put("description", n.description)
                    put("category", n.category)
                    put("colorHex", n.colorHex)
                    put("posX", n.posX.toDouble())
                    put("posY", n.posY.toDouble())
                    put("posZ", n.posZ.toDouble())
                })
            }
            put("notes", notesArr)
        }

        context.contentResolver.openOutputStream(targetUri)?.use { out ->
            out.write(root.toString(2).toByteArray(Charsets.UTF_8))
        } ?: throw IllegalStateException("No se pudo abrir el destino para guardar el archivo JSON.")
    }

    /**
     * Imports a JSON project backup, recreating local textures and generating fresh local IDs.
     */
    suspend fun importProjectJson(sourceUri: Uri): ImportedProjectBundle = withContext(Dispatchers.IO) {
        val raw = context.contentResolver.openInputStream(sourceUri)?.use {
            it.bufferedReader(Charsets.UTF_8).readText()
        } ?: throw IllegalArgumentException("No se pudo leer el archivo seleccionado.")

        val root = JSONObject(raw)
        if (root.optString("format") != "editor3d_planos_backup") {
            throw IllegalArgumentException("Formato de respaldo no reconocido.")
        }

        val now = System.currentTimeMillis()
        val newProjectId = UUID.randomUUID().toString()
        val projObj = root.getJSONObject("project")

        val projectDir = File(context.filesDir, "projects/$newProjectId")
        val texturesDir = File(projectDir, "textures").apply { mkdirs() }
        val thumbsDir = File(projectDir, "thumbs").apply { mkdirs() }

        val zoneIdMap = mutableMapOf<String, String>()
        val zonesJson = root.optJSONArray("zones") ?: JSONArray()
        for (i in 0 until zonesJson.length()) {
            val oldId = zonesJson.getJSONObject(i).getString("id")
            zoneIdMap[oldId] = UUID.randomUUID().toString()
        }

        val restoredZones = mutableListOf<SpatialZoneEntity>()
        for (i in 0 until zonesJson.length()) {
            val z = zonesJson.getJSONObject(i)
            val oldId = z.getString("id")
            val oldParent = if (z.isNull("parentZoneId")) null else z.optString("parentZoneId", "")
            restoredZones.add(
                SpatialZoneEntity(
                    id = zoneIdMap[oldId] ?: UUID.randomUUID().toString(),
                    projectId = newProjectId,
                    name = z.optString("name", "Zona ${i + 1}"),
                    zoneType = z.optString("zoneType", "HABITACION"),
                    floorLevel = z.optInt("floorLevel", 0),
                    colorHex = z.optString("colorHex", "#06B6D4"),
                    originX = z.optDouble("originX", 0.0).toFloat(),
                    originY = z.optDouble("originY", 0.0).toFloat(),
                    originZ = z.optDouble("originZ", 0.0).toFloat(),
                    width = z.optDouble("width", 4.2).toFloat(),
                    height = z.optDouble("height", 2.8).toFloat(),
                    length = z.optDouble("length", 5.4).toFloat(),
                    headingDeg = z.optDouble("headingDeg", 0.0).toFloat(),
                    parentZoneId = oldParent?.let { zoneIdMap[it] },
                    connectionType = z.optString("connectionType", "DETACHED"),
                    isVisible = z.optBoolean("isVisible", true),
                    isIsolated = false,
                    floorMaterial = z.optString("floorMaterial", "Superficie estándar"),
                    wallMaterial = z.optString("wallMaterial", "Muro arquitectónico"),
                    ceilingMaterial = z.optString("ceilingMaterial", "Techo liso"),
                    elementsJson = z.optString("elementsJson", "[]"),
                    orderIndex = z.optInt("orderIndex", i)
                )
            )
        }

        val restoredPhotos = mutableListOf<ProjectPhotoEntity>()
        val photosJson = root.optJSONArray("photos") ?: JSONArray()
        for (i in 0 until photosJson.length()) {
            val p = photosJson.getJSONObject(i)
            val oldZoneId = p.optString("zoneId")
            val mappedZoneId = zoneIdMap[oldZoneId] ?: restoredZones.firstOrNull()?.id ?: continue
            val photoId = UUID.randomUUID().toString()
            val texFile = File(texturesDir, "$photoId.jpg")
            val thumbFile = File(thumbsDir, "$photoId.jpg")
            var floorTexPath = ""
            var ceilTexPath = ""

            p.optString("textureBase64", "").takeIf { it.isNotBlank() }?.let { b64 ->
                texFile.writeBytes(Base64.decode(b64, Base64.DEFAULT))
            }
            p.optString("thumbBase64", "").takeIf { it.isNotBlank() }?.let { b64 ->
                thumbFile.writeBytes(Base64.decode(b64, Base64.DEFAULT))
            }
            p.optString("floorTextureBase64", "").takeIf { it.isNotBlank() }?.let { b64 ->
                val f = File(texturesDir, "${photoId}_floor.jpg")
                f.writeBytes(Base64.decode(b64, Base64.DEFAULT))
                floorTexPath = f.absolutePath
            }
            p.optString("ceilingTextureBase64", "").takeIf { it.isNotBlank() }?.let { b64 ->
                val f = File(texturesDir, "${photoId}_ceil.jpg")
                f.writeBytes(Base64.decode(b64, Base64.DEFAULT))
                ceilTexPath = f.absolutePath
            }

            restoredPhotos.add(
                ProjectPhotoEntity(
                    id = photoId,
                    projectId = newProjectId,
                    zoneId = mappedZoneId,
                    fileName = p.optString("fileName", "foto_${i + 1}.jpg"),
                    texturePath = texFile.absolutePath,
                    thumbPath = thumbFile.absolutePath,
                    floorTexturePath = floorTexPath,
                    ceilingTexturePath = ceilTexPath,
                    depthGridJson = p.optString("depthGridJson", ""),
                    horizonY = p.optDouble("horizonY", 0.50).toFloat(),
                    floorSplitY = p.optDouble("floorSplitY", 0.72).toFloat(),
                    ceilSplitY = p.optDouble("ceilSplitY", 0.24).toFloat(),
                    widthPx = p.optInt("widthPx", 512),
                    heightPx = p.optInt("heightPx", 512),
                    assignedSide = p.optString("assignedSide", "FRONTAL"),
                    continuityScore = p.optDouble("continuityScore", 0.8).toFloat(),
                    sharpnessScore = p.optDouble("sharpnessScore", 30.0).toFloat(),
                    dominantHue = p.optDouble("dominantHue", 180.0).toFloat(),
                    edgeDensity = p.optDouble("edgeDensity", 0.2).toFloat(),
                    vanishingX = p.optDouble("vanishingX", 0.5).toFloat(),
                    vanishingY = p.optDouble("vanishingY", 0.5).toFloat(),
                    featureVectorJson = p.optString("featureVectorJson", "[]"),
                    meshSegmentIdsJson = remapSegmentIds(p.optString("meshSegmentIdsJson", "[]"), oldZoneId, mappedZoneId),
                    aiZoneLabel = p.optString("aiZoneLabel", ""),
                    aiMaterialsSummary = p.optString("aiMaterialsSummary", ""),
                    aiSummary = p.optString("aiSummary", ""),
                    hasDoorway = p.optBoolean("hasDoorway", false),
                    hasWindow = p.optBoolean("hasWindow", false),
                    isBlurry = p.optBoolean("isBlurry", false),
                    sequenceIndex = p.optInt("sequenceIndex", i),
                    createdAt = now
                )
            )
        }

        val restoredNotes = mutableListOf<SpatialNoteEntity>()
        val notesJson = root.optJSONArray("notes") ?: JSONArray()
        for (i in 0 until notesJson.length()) {
            val n = notesJson.getJSONObject(i)
            val oldZoneId = n.optString("zoneId", "")
            val mappedZoneId = if (oldZoneId.isNotBlank()) zoneIdMap[oldZoneId].orEmpty() else ""
            restoredNotes.add(
                SpatialNoteEntity(
                    id = UUID.randomUUID().toString(),
                    projectId = newProjectId,
                    zoneId = mappedZoneId,
                    title = n.optString("title", "Nota ${i + 1}").take(80),
                    description = n.optString("description", "").take(300),
                    category = n.optString("category", "LUGAR"),
                    colorHex = n.optString("colorHex", "#06B6D4"),
                    posX = n.optDouble("posX", 0.0).toFloat(),
                    posY = n.optDouble("posY", 2.0).toFloat(),
                    posZ = n.optDouble("posZ", 0.0).toFloat(),
                    createdAt = now,
                    updatedAt = now
                )
            )
        }

        val restoredProject = ScanProjectEntity(
            id = newProjectId,
            name = projObj.optString("name", "Proyecto Importado"),
            createdAt = now,
            updatedAt = now,
            thumbnailPath = null,
            photoCount = restoredPhotos.size,
            zoneCount = restoredZones.size,
            vertexCount = projObj.optInt("vertexCount", 0),
            triangleCount = projObj.optInt("triangleCount", 0),
            originalTriangleCount = projObj.optInt("originalTriangleCount", 0),
            decimationPercent = projObj.optInt("decimationPercent", 100).coerceIn(15, 100),
            renderMode = projObj.optString("renderMode", "TEXTURED"),
            showGrid = projObj.optBoolean("showGrid", true),
            cameraStateJson = projObj.optString("cameraStateJson", "")
        )

        ImportedProjectBundle(
            project = restoredProject,
            zones = restoredZones,
            photos = restoredPhotos,
            notes = restoredNotes
        )
    }

    /** Segment ids embed the zone id; imported zones get new ids, so the prefix must follow. */
    private fun remapSegmentIds(json: String, oldZoneId: String, newZoneId: String): String {
        return try {
            val arr = JSONArray(json)
            val out = JSONArray()
            for (i in 0 until arr.length()) {
                val id = arr.optString(i, "")
                out.put(if (oldZoneId.isNotBlank() && id.startsWith(oldZoneId)) newZoneId + id.removePrefix(oldZoneId) else id)
            }
            out.toString()
        } catch (_: Exception) {
            "[]"
        }
    }

    /**
     * Generates a standards-compliant binary glTF 2.0 (.glb) 3D architectural model with
     * triangulated floors, walls, and ceilings subdivided according to decimationPercent.
     */
    suspend fun exportProjectGlb(
        targetUri: Uri,
        project: ScanProjectEntity,
        zones: List<SpatialZoneEntity>,
    ) = withContext(Dispatchers.IO) {
        val visibleZones = zones.filter { it.isVisible }.ifEmpty { zones }
        val positions = ArrayList<Float>()
        val normals = ArrayList<Float>()
        val indices = ArrayList<Int>()

        val subdiv = max(1, ((project.decimationPercent / 100f) * 6f).toInt())

        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY

        fun pushVertex(x: Float, y: Float, z: Float, nx: Float, ny: Float, nz: Float): Int {
            val idx = positions.size / 3
            positions.add(x); positions.add(y); positions.add(z)
            normals.add(nx); normals.add(ny); normals.add(nz)
            minX = min(minX, x); minY = min(minY, y); minZ = min(minZ, z)
            maxX = max(maxX, x); maxY = max(maxY, y); maxZ = max(maxZ, z)
            return idx
        }

        fun addSubdividedQuad(
            p0: FloatArray, p1: FloatArray, p2: FloatArray, p3: FloatArray,
            n: FloatArray, segU: Int, segV: Int
        ) {
            val baseIdx = positions.size / 3
            for (iv in 0..segV) {
                val v = iv.toFloat() / segV
                for (iu in 0..segU) {
                    val u = iu.toFloat() / segU
                    val x = (1 - u) * (1 - v) * p0[0] + u * (1 - v) * p1[0] + u * v * p2[0] + (1 - u) * v * p3[0]
                    val y = (1 - u) * (1 - v) * p0[1] + u * (1 - v) * p1[1] + u * v * p2[1] + (1 - u) * v * p3[1]
                    val z = (1 - u) * (1 - v) * p0[2] + u * (1 - v) * p1[2] + u * v * p2[2] + (1 - u) * v * p3[2]
                    pushVertex(x, y, z, n[0], n[1], n[2])
                }
            }
            val cols = segU + 1
            for (iv in 0 until segV) {
                for (iu in 0 until segU) {
                    val a = baseIdx + iv * cols + iu
                    val b = a + 1
                    val c = a + cols + 1
                    val d = a + cols
                    indices.add(a); indices.add(b); indices.add(c)
                    indices.add(a); indices.add(c); indices.add(d)
                }
            }
        }

        for (zone in visibleZones) {
            val hw = zone.width / 2f
            val hl = zone.length / 2f
            val h = zone.height
            val rad = Math.toRadians(zone.headingDeg.toDouble())
            val c = cos(rad).toFloat()
            val s = sin(rad).toFloat()

            fun xform(lx: Float, ly: Float, lz: Float): FloatArray = floatArrayOf(
                zone.originX + lx * c + lz * s,
                zone.originY + ly,
                zone.originZ - lx * s + lz * c
            )

            fun xformN(nx: Float, ny: Float, nz: Float): FloatArray = floatArrayOf(
                nx * c + nz * s,
                ny,
                -nx * s + nz * c
            )

            fun addBox(cx: Float, cy: Float, cz: Float, bw: Float, bh: Float, bd: Float) {
                val x0 = cx - bw * 0.5f; val x1 = cx + bw * 0.5f
                val y0 = cy - bh * 0.5f; val y1 = cy + bh * 0.5f
                val z0 = cz - bd * 0.5f; val z1 = cz + bd * 0.5f
                // Top (+Y)
                addSubdividedQuad(xform(x0, y1, z1), xform(x1, y1, z1), xform(x1, y1, z0), xform(x0, y1, z0), xformN(0f, 1f, 0f), 1, 1)
                // Bottom (-Y)
                addSubdividedQuad(xform(x0, y0, z0), xform(x1, y0, z0), xform(x1, y0, z1), xform(x0, y0, z1), xformN(0f, -1f, 0f), 1, 1)
                // Front (+Z)
                addSubdividedQuad(xform(x0, y0, z1), xform(x1, y0, z1), xform(x1, y1, z1), xform(x0, y1, z1), xformN(0f, 0f, 1f), 1, 1)
                // Back (-Z)
                addSubdividedQuad(xform(x1, y0, z0), xform(x0, y0, z0), xform(x0, y1, z0), xform(x1, y1, z0), xformN(0f, 0f, -1f), 1, 1)
                // Right (+X)
                addSubdividedQuad(xform(x1, y0, z1), xform(x1, y0, z0), xform(x1, y1, z0), xform(x1, y1, z1), xformN(1f, 0f, 0f), 1, 1)
                // Left (-X)
                addSubdividedQuad(xform(x0, y0, z0), xform(x0, y0, z1), xform(x0, y1, z1), xform(x0, y1, z0), xformN(-1f, 0f, 0f), 1, 1)
            }

            val wallT = 0.18f
            val slabT = 0.14f
            // Solid floor slab below y=0
            addBox(0f, -slabT * 0.5f, 0f, zone.width + wallT * 2f, slabT, zone.length + wallT * 2f)
            // 4 thick volumetric walls (Front -Z, Back +Z, Left -X, Right +X)
            addBox(0f, h * 0.5f, -hl - wallT * 0.5f, zone.width + wallT * 2f, h, wallT)
            addBox(0f, h * 0.5f, hl + wallT * 0.5f, zone.width + wallT * 2f, h, wallT)
            addBox(-hw - wallT * 0.5f, h * 0.5f, 0f, wallT, h, zone.length)
            addBox(hw + wallT * 0.5f, h * 0.5f, 0f, wallT, h, zone.length)
            // Ceiling slab for enclosed spaces
            if (zone.zoneType != "EXTERIOR" && zone.zoneType != "PATIO") {
                addBox(0f, h + 0.06f, 0f, zone.width + wallT * 2f, 0.12f, zone.length + wallT * 2f)
            }
            // Reconstructed 3D interior objects / furniture volumes
            try {
                val elems = JSONArray(zone.elementsJson)
                for (ei in 0 until elems.length()) {
                    val el = elems.optJSONObject(ei) ?: continue
                    val kind = el.optString("kind", "")
                    if (kind == "FURNITURE" || kind == "COUNTER" || kind == "COLUMN" || kind == "SHELF") {
                        val ex = el.optDouble("x", 0.0).toFloat()
                        val ey = el.optDouble("y", 0.0).toFloat()
                        val ez = el.optDouble("z", 0.0).toFloat()
                        val ew = el.optDouble("w", 0.8).toFloat().coerceIn(0.2f, zone.width * 0.8f)
                        val eh = el.optDouble("h", 0.8).toFloat().coerceIn(0.2f, h * 0.95f)
                        val ed = el.optDouble("d", 0.6).toFloat().coerceIn(0.2f, zone.length * 0.8f)
                        addBox(ex, ey + eh * 0.5f, ez, ew, eh, ed)
                    }
                }
            } catch (_: Exception) {
                // Ignore malformed elementsJson gracefully
            }
        }

        if (positions.isEmpty()) {
            pushVertex(-1f, 0f, 1f, 0f, 1f, 0f)
            pushVertex(1f, 0f, 1f, 0f, 1f, 0f)
            pushVertex(0f, 0f, -1f, 0f, 1f, 0f)
            indices.add(0); indices.add(1); indices.add(2)
        }

        val posBytes = positions.size * 4
        val normBytes = normals.size * 4
        val idxBytes = indices.size * 4
        val rawBinLen = posBytes + normBytes + idxBytes
        val paddedBinLen = (rawBinLen + 3) and 3.inv()

        val binBuffer = ByteBuffer.allocate(paddedBinLen).order(ByteOrder.LITTLE_ENDIAN)
        for (f in positions) binBuffer.putFloat(f)
        for (f in normals) binBuffer.putFloat(f)
        for (i in indices) binBuffer.putInt(i)

        val vertexCount = positions.size / 3
        val gltfJson = JSONObject().apply {
            put("asset", JSONObject().apply {
                put("version", "2.0")
                put("generator", "Editor 3D de Planos Android GLB Exporter")
            })
            put("scene", 0)
            put("scenes", JSONArray().put(JSONObject().put("nodes", JSONArray().put(0))))
            put("nodes", JSONArray().put(JSONObject().apply {
                put("name", project.name)
                put("mesh", 0)
            }))
            put("meshes", JSONArray().put(JSONObject().apply {
                put("name", "${project.name}_Mesh")
                put("primitives", JSONArray().put(JSONObject().apply {
                    put("attributes", JSONObject().apply {
                        put("POSITION", 0)
                        put("NORMAL", 1)
                    })
                    put("indices", 2)
                    put("mode", 4)
                }))
            }))
            put("buffers", JSONArray().put(JSONObject().put("byteLength", paddedBinLen)))
            put("bufferViews", JSONArray().apply {
                put(JSONObject().apply {
                    put("buffer", 0); put("byteOffset", 0); put("byteLength", posBytes); put("target", 34962)
                })
                put(JSONObject().apply {
                    put("buffer", 0); put("byteOffset", posBytes); put("byteLength", normBytes); put("target", 34962)
                })
                put(JSONObject().apply {
                    put("buffer", 0); put("byteOffset", posBytes + normBytes); put("byteLength", idxBytes); put("target", 34963)
                })
            })
            put("accessors", JSONArray().apply {
                put(JSONObject().apply {
                    put("bufferView", 0); put("componentType", 5126); put("count", vertexCount); put("type", "VEC3")
                    put("min", JSONArray().put(minX.toDouble()).put(minY.toDouble()).put(minZ.toDouble()))
                    put("max", JSONArray().put(maxX.toDouble()).put(maxY.toDouble()).put(maxZ.toDouble()))
                })
                put(JSONObject().apply {
                    put("bufferView", 1); put("componentType", 5126); put("count", vertexCount); put("type", "VEC3")
                })
                put(JSONObject().apply {
                    put("bufferView", 2); put("componentType", 5125); put("count", indices.size); put("type", "SCALAR")
                })
            })
        }.toString().toByteArray(Charsets.UTF_8)

        val paddedJsonLen = (gltfJson.size + 3) and 3.inv()
        val totalLen = 12 + 8 + paddedJsonLen + 8 + paddedBinLen

        val glb = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN)
        // GLB Header
        glb.putInt(0x46546C67) // "glTF"
        glb.putInt(2)          // version 2
        glb.putInt(totalLen)
        // JSON Chunk
        glb.putInt(paddedJsonLen)
        glb.putInt(0x4E4F534A) // "JSON"
        glb.put(gltfJson)
        repeat(paddedJsonLen - gltfJson.size) { glb.put(0x20.toByte()) }
        // BIN Chunk
        glb.putInt(paddedBinLen)
        glb.putInt(0x004E4942) // "BIN\0"
        glb.put(binBuffer.array())

        context.contentResolver.openOutputStream(targetUri)?.use { out ->
            out.write(glb.array())
        } ?: throw IllegalStateException("No se pudo escribir el archivo .glb.")
    }
}
