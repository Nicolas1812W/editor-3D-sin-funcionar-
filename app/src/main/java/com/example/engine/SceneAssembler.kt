package com.example.engine

import com.example.data.db.ProjectPhotoEntity
import com.example.data.db.SpatialZoneEntity
import com.example.engine.core.VisualDescriptor
import org.json.JSONArray
import java.util.UUID
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** One freshly analyzed photo waiting to be placed in the scene. */
data class AnalyzedPhoto(
    val photoId: String,
    val analysis: GeometricPhotoAnalysis,
    val captureTimeMs: Long? = null,
    val inputIndex: Int,
    /**
     * Room the person marked while capturing ("Nueva habitación" in the camera session). Photos with
     * the same hint always share a zone and a change of hint always starts a new one; null means the
     * room is detected automatically from the photo's appearance.
     */
    val roomHint: Int? = null,
)

/** Where a new photo ended up. */
data class PhotoPlacement(
    val photoId: String,
    val zoneId: String,
    val assignedSide: String,
    val bayIndex: Int,
    val continuityScore: Float,
    val sequenceIndex: Int,
)

data class SceneAssembly(
    /** Every zone of the project after the assembly (existing and new). */
    val zones: List<SpatialZoneEntity>,
    /** Ids of zones that were created or modified and must be saved. */
    val changedZoneIds: Set<String>,
    /** One entry per new photo, in processing order. */
    val placements: List<PhotoPlacement>,
    val createdZoneCount: Int,
)

/**
 * Pure (Android-free) second phase of the scan pipeline: groups analyzed photos into rooms,
 * distributes them over the walls, sizes and places every zone without overlaps and links
 * consecutive zones with doorways.
 *
 * Segmentation follows how people photograph a place: photos are processed in capture order, a photo
 * stays in the current room while it looks like it, may return to a room seen before, and otherwise
 * opens a new room connected to the previous one. Isolated uncertain photos are folded back into the
 * room they came from so one odd close-up never becomes a room of its own.
 */
class SceneAssembler(
    private val projectId: String,
    private val palette: List<String> = DEFAULT_PALETTE,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {

    companion object {
        const val STAY_THRESHOLD = 0.63f
        const val REVISIT_THRESHOLD = 0.70f
        const val SINGLETON_MERGE_THRESHOLD = 0.48f

        /** A lone photo not followed by a return to its room needs to be this close to merge with a neighbour. */
        const val LONE_TAIL_MERGE_THRESHOLD = 0.57f
        const val MAX_DISPLAYED_BAYS = 8
        const val ZONE_GAP_METERS = 0.46f
        const val FLOOR_HEIGHT_METERS = 3.4f

        val WALL_ROTATION = listOf("FRONTAL", "DERECHA", "TRASERA", "IZQUIERDA")
        val SURFACE_SIDES = setOf("SUELO", "TECHO")

        val DEFAULT_PALETTE = listOf(
            "#06B6D4", "#F59E0B", "#10B981", "#8B5CF6",
            "#EC4899", "#3B82F6", "#84CC16", "#F97316",
        )

        fun isCorridor(zoneType: String) = zoneType == "PASILLO" || zoneType == "BIFURCACION"

        /** Interior size (width along local X, length along local Z) for the given photo counts per wall. */
        fun dimensionsFor(zoneType: String, sideCounts: Map<String, Int>): Pair<Float, Float> {
            val f = min(MAX_DISPLAYED_BAYS, sideCounts["FRONTAL"] ?: 0)
            val b = min(MAX_DISPLAYED_BAYS, sideCounts["TRASERA"] ?: 0)
            val l = min(MAX_DISPLAYED_BAYS, sideCounts["IZQUIERDA"] ?: 0)
            val r = min(MAX_DISPLAYED_BAYS, sideCounts["DERECHA"] ?: 0)
            return if (isCorridor(zoneType)) {
                val along = max(l, r)
                2.3f to (3.2f + along * 1.6f).coerceIn(4.5f, 24f)
            } else {
                (2.4f + max(f, b) * 1.25f).coerceIn(3.4f, 11f) to (2.4f + max(l, r) * 1.25f).coerceIn(3.4f, 13f)
            }
        }

        /**
         * Assigns [count] new wall photos of one zone to walls. Rooms are filled in turning order
         * (front, right, back, left) with contiguous runs, so photos taken while turning around keep
         * their neighbors; corridors alternate between the two long walls.
         */
        fun distributeWallSides(zoneType: String, existingCounts: Map<String, Int>, count: Int): List<String> {
            if (count <= 0) return emptyList()
            if (isCorridor(zoneType)) {
                var left = existingCounts["IZQUIERDA"] ?: 0
                var right = existingCounts["DERECHA"] ?: 0
                return List(count) {
                    if (left <= right) {
                        left++; "IZQUIERDA"
                    } else {
                        right++; "DERECHA"
                    }
                }
            }
            val total = WALL_ROTATION.sumOf { existingCounts[it] ?: 0 } + count
            val base = total / 4
            val extra = total % 4
            val result = ArrayList<String>(count)
            for ((i, side) in WALL_ROTATION.withIndex()) {
                val quota = base + if (i < extra) 1 else 0
                val need = max(0, quota - (existingCounts[side] ?: 0))
                repeat(need) { if (result.size < count) result.add(side) }
            }
            // Defensive: cannot happen mathematically, keeps the contract even if counts are odd
            while (result.size < count) {
                val counts = WALL_ROTATION.associateWith { s -> (existingCounts[s] ?: 0) + result.count { it == s } }
                result.add(WALL_ROTATION.minByOrNull { counts[it] ?: 0 } ?: "FRONTAL")
            }
            return result
        }

        fun parseVector(json: String): FloatArray? = try {
            val arr = JSONArray(json)
            FloatArray(arr.length()) { i -> arr.optDouble(i, 0.0).toFloat() }
        } catch (_: Exception) {
            null
        }
    }

    private class Group(
        val zoneId: String,
        val existing: SpatialZoneEntity?,
        var parentId: String?,
        val createdOrder: Int, // -1 for existing zones
    ) {
        val members = mutableListOf<FloatArray>()
        val wallPhotos = mutableListOf<Int>() // indices into the ordered list
        val surfacePhotos = mutableListOf<Int>()
        /** Built from a room the person marked explicitly: never folded into a neighbour. */
        var userMarked = false
        val isNew get() = existing == null
    }

    private enum class Slot(val parentSide: String, val localX: Float, val localZ: Float, val turnDeg: Float) {
        FRONT("FRONTAL", 0f, -1f, 0f),
        RIGHT("DERECHA", 1f, 0f, -90f),
        LEFT("IZQUIERDA", -1f, 0f, 90f),
        BACK("TRASERA", 0f, 1f, 180f),
    }

    fun assemble(
        existingZones: List<SpatialZoneEntity>,
        existingPhotos: List<ProjectPhotoEntity>,
        newPhotos: List<AnalyzedPhoto>,
    ): SceneAssembly {
        val ordered = orderPhotos(newPhotos)
        val scores = FloatArray(ordered.size)
        val groups = LinkedHashMap<String, Group>()
        for (zone in existingZones.sortedBy { it.orderIndex }) {
            groups[zone.id] = Group(zone.id, zone, zone.parentZoneId, -1)
        }
        for (photo in existingPhotos) {
            val vec = parseVector(photo.featureVectorJson)
            if (VisualDescriptor.isComparable(vec)) groups[photo.zoneId]?.members?.add(vec!!)
        }

        var current: Group? = existingPhotos.maxByOrNull { it.sequenceIndex }?.let { groups[it.zoneId] }
            ?: groups.values.lastOrNull()
        var createdCount = 0
        val pendingSurface = mutableListOf<Int>()

        fun createGroup(parent: Group?): Group {
            val g = Group(newId(), null, parent?.zoneId, createdCount++)
            groups[g.zoneId] = g
            return g
        }

        // 1. Sequential segmentation
        val hintGroups = HashMap<Int, Group>()
        var lastHint: Int? = null
        for ((i, photo) in ordered.withIndex()) {
            val features = photo.analysis.features
            val desc = features.featureVector
            val hint = photo.roomHint
            val hinted = hint?.let { hintGroups[it] }
            if (features.inferredSide in SURFACE_SIDES) {
                val host = hinted ?: current
                if (host == null) {
                    pendingSurface.add(i)
                } else {
                    scores[i] = zoneSimilarity(host, desc)
                    host.surfacePhotos.add(i)
                    if (VisualDescriptor.isComparable(desc)) host.members.add(desc)
                }
                continue
            }
            val cur = current
            val target: Group
            when {
                hinted != null -> {
                    target = hinted
                    scores[i] = zoneSimilarity(hinted, desc)
                }
                hint != null && lastHint != null && hint != lastHint -> {
                    // The person pressed "Nueva habitación": always a new room next to the previous one
                    target = createGroup(cur)
                    scores[i] = cur?.let { zoneSimilarity(it, desc) } ?: 0f
                }
                cur == null -> {
                    target = createGroup(null)
                    scores[i] = 0f
                }
                else -> {
                    val simCurrent = zoneSimilarity(cur, desc)
                    if (simCurrent >= STAY_THRESHOLD && !(hint != null && cur.userMarked)) {
                        target = cur
                        scores[i] = simCurrent
                    } else {
                        // Going back to the room we just stepped out of (after one odd photo) only needs
                        // the "stay" similarity; any other earlier room needs the stricter revisit one.
                        val justLeft = if (cur.isNew && cur.wallPhotos.size <= 1) cur.parentId else null
                        var best: Group? = null
                        var bestSim = 0f
                        var bestMargin = Float.NEGATIVE_INFINITY
                        for (g in groups.values) {
                            if (g === cur || (hint != null && g.userMarked)) continue
                            val s = zoneSimilarity(g, desc)
                            val needed = if (g.zoneId == justLeft) STAY_THRESHOLD else REVISIT_THRESHOLD
                            if (s - needed > bestMargin) {
                                bestMargin = s - needed
                                bestSim = s
                                best = g
                            }
                        }
                        if (best != null && bestMargin >= 0f) {
                            target = best
                            scores[i] = bestSim
                        } else {
                            target = createGroup(cur)
                            scores[i] = simCurrent
                        }
                    }
                }
            }
            if (hint != null) {
                hintGroups[hint] = target
                target.userMarked = true
                lastHint = hint
            }
            target.wallPhotos.add(i)
            if (VisualDescriptor.isComparable(desc)) target.members.add(desc)
            current = target
        }
        if (pendingSurface.isNotEmpty()) {
            val host = groups.values.firstOrNull { it.isNew } ?: groups.values.lastOrNull() ?: createGroup(null)
            host.surfacePhotos.addAll(0, pendingSurface)
        }

        // 2. Fold uncertain single-photo rooms back into the room they came from
        mergeUncertainSingletons(groups, ordered)

        // 3. Size every touched zone and assign walls
        val sideByPhoto = arrayOfNulls<String>(ordered.size)
        val bayByPhoto = IntArray(ordered.size)
        val zonesById = LinkedHashMap<String, SpatialZoneEntity>()
        existingZones.forEach { zonesById[it.id] = it }
        val changed = LinkedHashSet<String>()
        val existingSideCounts = existingPhotos.groupBy { it.zoneId }
            .mapValues { (_, photos) -> photos.groupingBy { it.assignedSide }.eachCount() }
        val totalBySide = HashMap<String, Map<String, Int>>()

        var zoneCounter = existingZones.size
        for (g in groups.values) {
            if (g.wallPhotos.isEmpty() && g.surfacePhotos.isEmpty()) continue
            val baseCounts = existingSideCounts[g.zoneId] ?: emptyMap()
            val zoneType = g.existing?.zoneType ?: majorityZoneType(g, ordered)
            val sides = distributeWallSides(zoneType, baseCounts, g.wallPhotos.size)
            val running = baseCounts.toMutableMap()
            for ((k, idx) in g.wallPhotos.withIndex()) {
                val side = sides[k]
                sideByPhoto[idx] = side
                bayByPhoto[idx] = running[side] ?: 0
                running[side] = (running[side] ?: 0) + 1
            }
            for (idx in g.surfacePhotos) {
                val side = ordered[idx].analysis.features.inferredSide
                sideByPhoto[idx] = side
                bayByPhoto[idx] = running[side] ?: 0
                running[side] = (running[side] ?: 0) + 1
            }
            totalBySide[g.zoneId] = running
            val (w, l) = dimensionsFor(zoneType, running)

            val zone = if (g.existing != null) {
                val old = g.existing
                val newW = max(old.width, w)
                val newL = max(old.length, l)
                old.copy(
                    width = newW,
                    length = newL,
                    elementsJson = GeometricReconstructionAnalyzer.reanchorElements(old.elementsJson, old.width, old.length, newW, newL)
                )
            } else {
                val firstAnalysis = (g.wallPhotos.firstOrNull() ?: g.surfacePhotos.first()).let { ordered[it].analysis }
                val heights = g.wallPhotos.map { ordered[it].analysis.estimatedHeightMeters }.sorted()
                val height = if (heights.isEmpty()) 2.8f else heights[heights.size / 2]
                val index = zoneCounter++
                SpatialZoneEntity(
                    id = g.zoneId,
                    projectId = projectId,
                    name = defaultZoneName(zoneType, index),
                    zoneType = zoneType,
                    floorLevel = 0,
                    colorHex = palette[index % palette.size],
                    width = w,
                    height = (height * 100f).roundToInt() / 100f,
                    length = l,
                    headingDeg = 0f,
                    parentZoneId = g.parentId,
                    connectionType = if (g.parentId != null) "CONTINUOUS" else "DETACHED",
                    floorMaterial = firstAnalysis.floorMaterialHint,
                    wallMaterial = firstAnalysis.wallMaterialHint,
                    ceilingMaterial = firstAnalysis.ceilingMaterialHint,
                    elementsJson = "[]",
                    orderIndex = index
                )
            }
            zonesById[g.zoneId] = zone
            changed.add(g.zoneId)
        }

        // 4. Place new zones next to their parents (a parent is always placed before its children)
        val placed = zonesById.values.filter { groups[it.id]?.isNew != true }.toMutableList()
        val placedIds = placed.map { it.id }.toMutableSet()
        val pending = groups.values.filter { it.isNew && zonesById.containsKey(it.zoneId) }
            .sortedBy { it.createdOrder }.toMutableList()
        val newZoneCount = pending.size
        while (pending.isNotEmpty()) {
            val next = pending.firstOrNull { g -> g.parentId == null || g.parentId in placedIds || !zonesById.containsKey(g.parentId!!) }
                ?: pending.first()
            pending.remove(next)
            val zone = zonesById.getValue(next.zoneId)
            val parent = next.parentId?.takeIf { it in placedIds }?.let { zonesById[it] }
            val positioned = if (parent == null) {
                placeDetached(zone.copy(parentZoneId = null, connectionType = "DETACHED"), placed)
            } else {
                val (child, slot) = placeNextTo(parent, zone, placed)
                val linkedParent = GeometricReconstructionAnalyzer.addConnectingDoor(
                    parent, slot.parentSide, 0.5f, "link_${child.id}", "Paso a ${child.name}"
                )
                if (linkedParent != parent) {
                    zonesById[parent.id] = linkedParent
                    changed.add(parent.id)
                    val pi = placed.indexOfFirst { it.id == parent.id }
                    if (pi >= 0) placed[pi] = linkedParent
                }
                GeometricReconstructionAnalyzer.addConnectingDoor(
                    child, "TRASERA", 0.5f, "link_${parent.id}_${child.id}", "Paso a ${parent.name}"
                )
            }
            zonesById[next.zoneId] = positioned
            placed.add(positioned)
            placedIds.add(positioned.id)
        }

        val zoneOfPhoto = HashMap<Int, String>()
        for (g in groups.values) {
            g.wallPhotos.forEach { zoneOfPhoto[it] = g.zoneId }
            g.surfacePhotos.forEach { zoneOfPhoto[it] = g.zoneId }
        }

        // 5. Openings and objects seen in the photos
        val baseSeq = (existingPhotos.maxOfOrNull { it.sequenceIndex } ?: -1) + 1
        for ((i, photo) in ordered.withIndex()) {
            val side = sideByPhoto[i] ?: continue
            if (side in SURFACE_SIDES) continue
            val zoneId = zoneOfPhoto.getValue(i)
            val bay = bayByPhoto[i]
            if (bay >= MAX_DISPLAYED_BAYS) continue
            val bayCount = min(MAX_DISPLAYED_BAYS, totalBySide[zoneId]?.get(side) ?: 1)
            val zone = zonesById.getValue(zoneId)
            zonesById[zoneId] = GeometricReconstructionAnalyzer.mergeDetectedElementsIntoZone(
                zone = zone,
                assignedSide = side,
                analysis = photo.analysis,
                photoSeq = baseSeq + i,
                bayIndex = bay,
                bayCount = bayCount
            )
        }

        // 6. Final collision pass (existing zones that grew may now touch their neighbors)
        val before = zonesById.values.toList()
        val resolved = GeometricReconstructionAnalyzer.resolveZoneOverlaps(before)
        for ((a, b) in before.zip(resolved)) {
            if (a != b) changed.add(b.id)
        }

        val placements = ordered.mapIndexed { i, photo ->
            PhotoPlacement(
                photoId = photo.photoId,
                zoneId = zoneOfPhoto.getValue(i),
                assignedSide = sideByPhoto[i] ?: "FRONTAL",
                bayIndex = bayByPhoto[i],
                continuityScore = scores[i],
                sequenceIndex = baseSeq + i
            )
        }
        // Only report zones that are really different from what was stored
        val originalById = existingZones.associateBy { it.id }
        val reallyChanged = changed.filter { id -> originalById[id] != resolved.first { it.id == id } }.toSet()
        return SceneAssembly(
            zones = resolved,
            changedZoneIds = reallyChanged,
            placements = placements,
            createdZoneCount = newZoneCount
        )
    }

    private fun orderPhotos(photos: List<AnalyzedPhoto>): List<AnalyzedPhoto> {
        val byInput = photos.sortedBy { it.inputIndex }
        // A capture session marked by the person is already in walking order.
        if (byInput.any { it.roomHint != null }) return byInput
        return if (byInput.isNotEmpty() && byInput.all { it.captureTimeMs != null }) {
            byInput.sortedWith(compareBy<AnalyzedPhoto>({ it.captureTimeMs }, { it.inputIndex }))
        } else {
            byInput
        }
    }

    private fun zoneSimilarity(g: Group, desc: FloatArray): Float {
        var best = 0f
        for (m in g.members) {
            val s = VisualDescriptor.similarity(m, desc)
            if (s > best) best = s
        }
        return best
    }

    /**
     * A new room that ended up with a single wall photo is usually not a room: it is either an odd
     * shot inside the previous room (close-up, different light) or the first, still uncertain photo
     * of the next room. Fold it into whichever neighbour it resembles enough.
     */
    private fun mergeUncertainSingletons(groups: LinkedHashMap<String, Group>, ordered: List<AnalyzedPhoto>) {
        val candidates = groups.values.filter { it.isNew && !it.userMarked && it.wallPhotos.size == 1 }.sortedBy { it.createdOrder }
        for (g in candidates) {
            if (!groups.containsKey(g.zoneId)) continue
            val photoIdx = g.wallPhotos.first()
            val desc = ordered[photoIdx].analysis.features.featureVector
            val parent = g.parentId?.let { groups[it] }
            // Room of the next wall photo taken after this one
            val next = groups.values.filter { it !== g }
                .mapNotNull { other -> other.wallPhotos.filter { idx -> idx > photoIdx }.minOrNull()?.let { it to other } }
                .minByOrNull { it.first }?.second

            var target: Group? = null
            var bestMargin = Float.NEGATIVE_INFINITY
            fun consider(option: Group?, required: Float) {
                if (option == null) return
                // Compare against the option's own photos only (g's member is not part of it)
                val margin = zoneSimilarity(option, desc) - required
                if (margin >= 0f && margin > bestMargin) {
                    bestMargin = margin
                    target = option
                }
            }
            // Back into the room it came from: easy when the walk returns there right after it.
            consider(parent, if (next === parent) SINGLETON_MERGE_THRESHOLD else LONE_TAIL_MERGE_THRESHOLD)
            // Forward into the room that follows: it was that room's first, less typical photo.
            if (next !== parent) consider(next, LONE_TAIL_MERGE_THRESHOLD)

            val into = target ?: continue
            into.wallPhotos.add(photoIdx)
            into.wallPhotos.sort()
            into.surfacePhotos.addAll(g.surfacePhotos)
            into.surfacePhotos.sort()
            into.members.addAll(g.members)
            groups.remove(g.zoneId)
            for (other in groups.values) {
                if (other.parentId == g.zoneId) other.parentId = if (into.zoneId == other.zoneId) g.parentId else into.zoneId
            }
        }
        // Children whose parent became themselves after merges lose the link
        for (other in groups.values) if (other.parentId == other.zoneId) other.parentId = null
    }

    private fun majorityZoneType(g: Group, ordered: List<AnalyzedPhoto>): String {
        val votes = g.wallPhotos.map { ordered[it].analysis.features.inferredZoneType }
        if (votes.isEmpty()) return "HABITACION"
        val counts = votes.groupingBy { it }.eachCount()
        val top = counts.maxByOrNull { it.value } ?: return "HABITACION"
        // Special types need a clear majority; otherwise it is a regular room
        return if (top.key != "HABITACION" && top.value * 2 <= votes.size) "HABITACION" else top.key
    }

    private fun defaultZoneName(zoneType: String, index: Int): String = when (zoneType) {
        "PASILLO" -> "Pasillo ${index + 1}"
        "BIFURCACION" -> "Bifurcación ${index + 1}"
        "EXTERIOR" -> "Exterior ${index + 1}"
        else -> "Habitación ${index + 1}"
    }

    private fun placeDetached(zone: SpatialZoneEntity, placed: List<SpatialZoneEntity>): SpatialZoneEntity {
        val sameFloor = placed.filter { it.floorLevel == zone.floorLevel }
        if (sameFloor.isEmpty()) return zone.copy(originX = 0f, originY = zone.floorLevel * FLOOR_HEIGHT_METERS, originZ = 0f)
        var maxX = Float.NEGATIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY
        for (p in sameFloor) {
            val (hx, hz) = GeometricReconstructionAnalyzer.rotatedHalfExtents(p.width, p.length, p.headingDeg)
            maxX = max(maxX, p.originX + hx)
            minZ = min(minZ, p.originZ - hz)
            maxZ = max(maxZ, p.originZ + hz)
        }
        return zone.copy(
            originX = maxX + 1.5f + zone.width * 0.5f,
            originY = zone.floorLevel * FLOOR_HEIGHT_METERS,
            originZ = (minZ + maxZ) * 0.5f
        )
    }

    /**
     * Puts [child] against one side of [parent] (front, right, left, then back) with its back wall
     * facing the parent, choosing the first slot that does not collide with any placed zone.
     */
    private fun placeNextTo(
        parent: SpatialZoneEntity,
        child: SpatialZoneEntity,
        placed: List<SpatialZoneEntity>,
    ): Pair<SpatialZoneEntity, Slot> {
        val rad = Math.toRadians(parent.headingDeg.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        fun candidate(slot: Slot, extra: Float): SpatialZoneEntity {
            val parentHalf = if (slot.localZ != 0f) parent.length * 0.5f else parent.width * 0.5f
            val dist = parentHalf + child.length * 0.5f + ZONE_GAP_METERS + extra
            // Same local -> world transform as the WebGL viewer
            val wx = slot.localX * c + slot.localZ * s
            val wz = -slot.localX * s + slot.localZ * c
            val heading = normalizeHeading(parent.headingDeg + slot.turnDeg)
            return child.copy(
                originX = parent.originX + wx * dist,
                originY = parent.originY,
                originZ = parent.originZ + wz * dist,
                headingDeg = heading,
                floorLevel = parent.floorLevel,
                parentZoneId = parent.id,
                connectionType = "CONTINUOUS"
            )
        }

        val others = placed.filter { it.id != parent.id && it.id != child.id }
        for (slot in Slot.values()) {
            val cand = candidate(slot, 0f)
            if (others.none { GeometricReconstructionAnalyzer.zonesOverlap(it, cand) }) return cand to slot
        }
        // Every side is taken: walk further out in front until there is room
        var extra = 1f
        while (extra < 200f) {
            val cand = candidate(Slot.FRONT, extra)
            if (others.none { GeometricReconstructionAnalyzer.zonesOverlap(it, cand) }) return cand to Slot.FRONT
            extra += 1f
        }
        return candidate(Slot.FRONT, extra) to Slot.FRONT
    }

    private fun normalizeHeading(deg: Float): Float {
        var h = deg % 360f
        if (h < 0f) h += 360f
        if (abs(h - 360f) < 1e-3f) h = 0f
        return h
    }
}
