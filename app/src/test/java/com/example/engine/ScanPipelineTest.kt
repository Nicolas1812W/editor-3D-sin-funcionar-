package com.example.engine

import com.example.data.db.ProjectPhotoEntity
import com.example.data.db.SpatialZoneEntity
import com.example.engine.core.PixelMath
import com.example.engine.core.RgbImage
import com.example.engine.core.VisualDescriptor
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class ScanPipelineTest {

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private data class Photo(val room: String, val analysis: GeometricPhotoAnalysis)

    private fun shoot(room: SyntheticRoom, shots: List<Shot>, seedBase: Long): List<Photo> =
        shots.mapIndexed { i, shot ->
            Photo(room.name, GeometricReconstructionAnalyzer.analyzePhoto(SyntheticCamera.render(room, shot, seed = seedBase + i)))
        }

    private fun roomPhotos(room: SyntheticRoom, count: Int, seed: Long): List<Photo> =
        if (room === SampleHouse.corridor) shoot(room, SyntheticCamera.corridorShots(room, count, seed), seed * 10)
        else shoot(room, SyntheticCamera.walkAround(room, count, seed), seed * 10)

    private fun toAnalyzed(photos: List<Photo>, offset: Int = 0): List<AnalyzedPhoto> =
        photos.mapIndexed { i, p -> AnalyzedPhoto("p${offset + i}", p.analysis, captureTimeMs = null, inputIndex = i) }

    private fun counterIds(): () -> String {
        var n = 0
        return { "z${n++}" }
    }

    private fun assertNoOverlaps(zones: List<SpatialZoneEntity>) {
        for (i in zones.indices) for (j in i + 1 until zones.size) {
            assertFalse(
                "zones ${zones[i].name} and ${zones[j].name} overlap",
                GeometricReconstructionAnalyzer.zonesOverlap(zones[i], zones[j], clearance = 0.40f)
            )
        }
    }

    /** Builds the stored photo rows the repository would save, so a second batch can see them. */
    private fun storedPhotos(assembly: SceneAssembly, photos: List<AnalyzedPhoto>): List<ProjectPhotoEntity> {
        val byId = photos.associateBy { it.photoId }
        return assembly.placements.map { pl ->
            val a = byId.getValue(pl.photoId).analysis
            ProjectPhotoEntity(
                id = pl.photoId,
                projectId = "project",
                zoneId = pl.zoneId,
                fileName = "${pl.photoId}.jpg",
                texturePath = "",
                thumbPath = "",
                widthPx = 320,
                heightPx = 240,
                assignedSide = pl.assignedSide,
                continuityScore = pl.continuityScore,
                sharpnessScore = a.features.sharpnessScore,
                dominantHue = a.features.dominantHue,
                edgeDensity = a.features.edgeDensity,
                vanishingX = a.features.vanishingX,
                vanishingY = a.features.vanishingY,
                featureVectorJson = JSONArray().apply { a.features.featureVector.forEach { put(it.toDouble()) } }.toString(),
                meshSegmentIdsJson = "[]",
                sequenceIndex = pl.sequenceIndex
            )
        }
    }

    private fun zoneOf(assembly: SceneAssembly, photoId: String) =
        assembly.placements.first { it.photoId == photoId }.zoneId

    // ---------------------------------------------------------------------------------------------
    // Robustness of the analyzer
    // ---------------------------------------------------------------------------------------------

    @Test
    fun analyzerSurvivesDegenerateImages() {
        val rnd = Random(3)
        val cases = listOf(
            RgbImage(1, 1, intArrayOf(PixelMath.argb(10, 20, 30))),
            RgbImage(2, 3, IntArray(6) { PixelMath.argb(255, 255, 255) }),
            RgbImage(16, 16, IntArray(256) { PixelMath.argb(0, 0, 0) }),
            RgbImage(31, 500, IntArray(31 * 500) { PixelMath.argb(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256)) }),
            RgbImage(3000, 4, IntArray(3000 * 4) { if (it % 2 == 0) PixelMath.argb(255, 0, 0) else PixelMath.argb(0, 0, 255) }),
            RgbImage(200, 150, IntArray(200 * 150) { PixelMath.argb(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256)) }),
            RgbImage(64, 64, IntArray(64 * 64) { i -> if (((i % 64) / 8 + (i / 64) / 8) % 2 == 0) -1 else PixelMath.argb(0, 0, 0) }),
        )
        for (img in cases) {
            val a = GeometricReconstructionAnalyzer.analyzePhoto(img)
            val label = "${img.width}x${img.height}"
            assertTrue("$label ceil<floor", a.ceilSplitY < a.floorSplitY)
            assertTrue("$label ceil range", a.ceilSplitY in 0f..1f)
            assertTrue("$label floor range", a.floorSplitY in 0f..1f)
            assertEquals("$label depth grid", 256, a.depthGrid.size)
            assertTrue("$label depth values", a.depthGrid.all { it in 0..255 })
            assertEquals("$label descriptor", VisualDescriptor.SIZE, a.features.featureVector.size)
            assertTrue("$label finite descriptor", a.features.featureVector.all { it.isFinite() })
            assertTrue("$label height", a.estimatedHeightMeters in 2.4f..3.5f)
            assertTrue("$label sharpness finite", a.features.sharpnessScore.isFinite())
            assertTrue("$label door u", a.doorwayU in 0f..1f)
            assertTrue("$label window u", a.windowU in 0f..1f)
            a.foregroundSalience.forEach { assertTrue(it.uCenter in 0f..1f) }
        }
    }

    @Test
    fun textureCropPlansAreAlwaysInsideTheImage() {
        val rnd = Random(42)
        val sides = listOf("FRONTAL", "TRASERA", "IZQUIERDA", "DERECHA", "SUELO", "TECHO", "???")
        repeat(4000) {
            val w = 1 + rnd.nextInt(if (it % 10 == 0) 6 else 5000)
            val h = 1 + rnd.nextInt(if (it % 7 == 0) 6 else 5000)
            val ceil = when (it % 5) { 0 -> Float.NaN; 1 -> -1f; 2 -> 3f; else -> rnd.nextFloat() }
            val floor = when (it % 6) { 0 -> Float.NaN; 1 -> 0f; 2 -> 5f; else -> rnd.nextFloat() }
            val plan = GeometricReconstructionAnalyzer.planTextureCrops(w, h, ceil, floor, sides[it % sides.size])
            for (r in listOf(plan.wall, plan.floor, plan.ceiling)) {
                assertTrue("rect $r in ${w}x$h", r.x >= 0 && r.y >= 0 && r.w >= 1 && r.h >= 1 && r.x + r.w <= w && r.y + r.h <= h)
            }
        }
    }

    @Test
    fun imageCropAndResizeNeverThrow() {
        val img = RgbImage(10, 6, IntArray(60) { it })
        val c1 = img.crop(-5, -5, 100, 100)
        assertTrue(c1.width in 1..10 && c1.height in 1..6)
        val c2 = img.crop(9, 5, 0, 0)
        assertTrue(c2.width >= 1 && c2.height >= 1)
        val r = img.resized(1, 1)
        assertEquals(1, r.pixels.size)
        val big = img.resized(40, 24)
        assertEquals(40 * 24, big.pixels.size)
        val fit = RgbImage.fitWithin(RgbImage(4000, 10, IntArray(40000)), 512)
        assertTrue(fit.width <= 512 && fit.height >= 1)
    }

    // ---------------------------------------------------------------------------------------------
    // Descriptor
    // ---------------------------------------------------------------------------------------------

    @Test
    fun descriptorSimilarityBasics() {
        val a = roomPhotos(SampleHouse.living, 2, 5).map { it.analysis.features.featureVector }
        val self = VisualDescriptor.similarity(a[0], a[0])
        assertTrue("self similarity $self", self > 0.99f)
        assertEquals(VisualDescriptor.similarity(a[0], a[1]), VisualDescriptor.similarity(a[1], a[0]), 1e-5f)
        assertEquals(0f, VisualDescriptor.similarity(a[0], FloatArray(12)), 0f)
        assertEquals(0f, VisualDescriptor.similarity(null, a[0]), 0f)
    }

    @Test
    fun sameRoomPhotosStayTogetherAndNewRoomsSplit() {
        val rooms = listOf(SampleHouse.living, SampleHouse.corridor, SampleHouse.kitchen, SampleHouse.bedroom, SampleHouse.garage)
        val photosByRoom = rooms.mapIndexed { i, r -> roomPhotos(r, if (r === SampleHouse.corridor) 4 else 6, 50L + i) }
        for ((ri, photos) in photosByRoom.withIndex()) {
            for (k in 1 until photos.size) {
                val best = (0 until k).maxOf {
                    VisualDescriptor.similarity(photos[it].analysis.features.featureVector, photos[k].analysis.features.featureVector)
                }
                assertTrue("${rooms[ri].name} photo $k only reaches $best", best >= SceneAssembler.STAY_THRESHOLD)
            }
            if (ri > 0) {
                val first = photos.first().analysis.features.featureVector
                val prev = photosByRoom[ri - 1]
                val best = prev.maxOf { VisualDescriptor.similarity(it.analysis.features.featureVector, first) }
                assertTrue("${rooms[ri].name} looks like ${rooms[ri - 1].name} ($best)", best < SceneAssembler.STAY_THRESHOLD)
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Scene assembly
    // ---------------------------------------------------------------------------------------------

    @Test
    fun assemblerRebuildsAHouseWalkthrough() {
        val walk = roomPhotos(SampleHouse.living, 6, 61) +
            roomPhotos(SampleHouse.corridor, 4, 62) +
            roomPhotos(SampleHouse.kitchen, 6, 63) +
            roomPhotos(SampleHouse.bedroom, 5, 64)
        val analyzed = toAnalyzed(walk)
        val result = SceneAssembler("project", newId = counterIds()).assemble(emptyList(), emptyList(), analyzed)

        assertEquals("zones: ${result.zones.map { it.name }}", 4, result.zones.size)
        assertEquals(4, result.createdZoneCount)
        assertEquals(walk.size, result.placements.size)
        assertEquals(result.zones.map { it.id }.toSet(), result.changedZoneIds)

        // Every zone holds the photos of exactly one real room
        val roomsByZone = result.placements.groupBy({ it.zoneId }, { pl -> walk[pl.photoId.drop(1).toInt()].room })
        for ((zoneId, rooms) in roomsByZone) {
            assertEquals("zone $zoneId mixes $rooms", 1, rooms.toSet().size)
        }

        val corridorZoneId = zoneOf(result, "p6")
        val corridorZone = result.zones.first { it.id == corridorZoneId }
        assertEquals("PASILLO", corridorZone.zoneType)
        assertTrue("corridor is elongated", corridorZone.length > corridorZone.width)

        // Rooms are chained parent → child and joined by doorways
        val byId = result.zones.associateBy { it.id }
        val livingZone = byId.getValue(zoneOf(result, "p0"))
        assertEquals(null, livingZone.parentZoneId)
        assertEquals(livingZone.id, corridorZone.parentZoneId)
        val kitchenZone = byId.getValue(zoneOf(result, "p10"))
        assertEquals(corridorZone.id, kitchenZone.parentZoneId)
        for (child in result.zones.filter { it.parentZoneId != null }) {
            val parent = byId.getValue(child.parentZoneId!!)
            val parentLinks = GeometricReconstructionAnalyzer.parseElements(parent.elementsJson).filter { it.id == "link_${child.id}" }
            val childLinks = GeometricReconstructionAnalyzer.parseElements(child.elementsJson).filter { it.id == "link_${parent.id}_${child.id}" }
            assertEquals("door in ${parent.name} towards ${child.name}", 1, parentLinks.size)
            assertEquals("door in ${child.name} back to ${parent.name}", 1, childLinks.size)
        }

        assertNoOverlaps(result.zones)

        // Photos of one room are spread over its walls, with increasing bays per wall
        val livingPlacements = result.placements.filter { it.zoneId == livingZone.id }
        assertTrue(livingPlacements.map { it.assignedSide }.toSet().size >= 3)
        for ((_, list) in livingPlacements.groupBy { it.assignedSide }) {
            assertEquals(list.indices.toList(), list.map { it.bayIndex })
        }
        // Sequence indexes are unique and ordered
        assertEquals(walk.indices.toList(), result.placements.map { it.sequenceIndex }.sorted())

        // Room sizes stay architectural
        for (z in result.zones) {
            assertTrue("${z.name} width ${z.width}", z.width in 1.5f..24f)
            assertTrue("${z.name} length ${z.length}", z.length in 1.5f..24f)
            assertTrue("${z.name} height ${z.height}", z.height in 2.4f..3.5f)
        }
    }

    @Test
    fun returningToAnEarlierRoomReusesIt() {
        val living = roomPhotos(SampleHouse.living, 6, 71)
        val kitchen = roomPhotos(SampleHouse.kitchen, 4, 72)
        val walk = living.take(4) + kitchen + living.drop(4)
        val result = SceneAssembler("project", newId = counterIds()).assemble(emptyList(), emptyList(), toAnalyzed(walk))
        assertEquals(2, result.zones.size)
        val livingZone = zoneOf(result, "p0")
        assertEquals(livingZone, zoneOf(result, "p8"))
        assertEquals(livingZone, zoneOf(result, "p9"))
        assertTrue(zoneOf(result, "p4") != livingZone)
    }

    @Test
    fun secondBatchExtendsTheExistingScene() {
        val assembler = SceneAssembler("project", newId = counterIds())
        val batch1 = toAnalyzed(roomPhotos(SampleHouse.living, 5, 81))
        val first = assembler.assemble(emptyList(), emptyList(), batch1)
        assertEquals(1, first.zones.size)
        val stored = storedPhotos(first, batch1)

        // More photos of the same room: no new zone
        val more = toAnalyzed(roomPhotos(SampleHouse.living, 3, 82), offset = 100)
        val second = assembler.assemble(first.zones, stored, more)
        assertEquals(1, second.zones.size)
        assertEquals(0, second.createdZoneCount)
        assertTrue(second.placements.all { it.zoneId == first.zones[0].id })

        // A new room: one more zone connected to the existing one, nothing overlapping
        val kitchen = toAnalyzed(roomPhotos(SampleHouse.kitchen, 5, 83), offset = 200)
        val third = assembler.assemble(first.zones, stored, kitchen)
        assertEquals(2, third.zones.size)
        assertEquals(1, third.createdZoneCount)
        val newZone = third.zones.first { it.id != first.zones[0].id }
        assertEquals(first.zones[0].id, newZone.parentZoneId)
        assertTrue(newZone.id in third.changedZoneIds)
        assertNoOverlaps(third.zones)
        // Existing bays continue after the stored ones
        val storedCount = stored.groupingBy { it.assignedSide }.eachCount()
        for (pl in second.placements) {
            assertTrue(pl.bayIndex >= (storedCount[pl.assignedSide] ?: 0))
        }
    }

    @Test
    fun aCloseUpInsideARoomDoesNotBecomeARoom() {
        val living = roomPhotos(SampleHouse.living, 6, 91)
        // Zoomed-in shot of one wall (narrow field of view), taken in the middle of the walk
        val closeUp = Photo(
            "salon",
            GeometricReconstructionAnalyzer.analyzePhoto(
                SyntheticCamera.render(SampleHouse.living, Shot(x = 2.6f, z = 4.6f, yawDeg = 180f, fovDeg = 30f), seed = 999)
            )
        )
        val walk = living.take(3) + closeUp + living.drop(3)
        val result = SceneAssembler("project", newId = counterIds()).assemble(emptyList(), emptyList(), toAnalyzed(walk))
        assertEquals(1, result.zones.size)
    }

    @Test
    fun singlePhotoAndEmptyBatches() {
        val one = toAnalyzed(roomPhotos(SampleHouse.bedroom, 1, 101))
        val result = SceneAssembler("project", newId = counterIds()).assemble(emptyList(), emptyList(), one)
        assertEquals(1, result.zones.size)
        assertEquals(1, result.placements.size)
        val empty = SceneAssembler("project", newId = counterIds()).assemble(result.zones, emptyList(), emptyList())
        assertEquals(1, empty.zones.size)
        assertTrue(empty.placements.isEmpty())
        assertTrue(empty.changedZoneIds.isEmpty())
    }

    @Test
    fun captureTimesReorderPhotosOnlyWhenAllHaveThem() {
        val living = roomPhotos(SampleHouse.living, 3, 111)
        val kitchen = roomPhotos(SampleHouse.kitchen, 3, 112)
        // Picker returned them interleaved, but capture times tell the real walk
        val mixed = listOf(kitchen[0], living[0], kitchen[1], living[1], kitchen[2], living[2])
        val times = listOf(4000L, 1000L, 5000L, 2000L, 6000L, 3000L)
        val analyzed = mixed.mapIndexed { i, p -> AnalyzedPhoto("p$i", p.analysis, times[i], i) }
        val result = SceneAssembler("project", newId = counterIds()).assemble(emptyList(), emptyList(), analyzed)
        assertEquals(2, result.zones.size)
        assertEquals(zoneOf(result, "p1"), zoneOf(result, "p3"))
        assertEquals(zoneOf(result, "p0"), zoneOf(result, "p4"))
    }

    @Test
    fun outdoorPhotosAreRecognised() {
        val w = 240
        val h = 180
        val rnd = Random(5)
        val pixels = IntArray(w * h) { i ->
            val y = i / w
            val x = i % w
            val skyline = (h * 0.45f + 10f * kotlin.math.sin(x / 17f)).toInt()
            when {
                y < skyline -> PixelMath.argb(120 + y / 3, 175 + y / 4, 235)
                y < h * 0.7f -> if ((x / 12 + y / 9) % 3 == 0) PixelMath.argb(70, 70, 75) else PixelMath.argb(150, 140, 120)
                else -> PixelMath.argb(60 + rnd.nextInt(30), 120 + rnd.nextInt(40), 50)
            }
        }
        val a = GeometricReconstructionAnalyzer.analyzePhoto(RgbImage(w, h, pixels))
        assertEquals("EXTERIOR", a.features.inferredZoneType)
    }

    @Test
    fun paleBlueRoomsAreNotOutdoors() {
        val photos = roomPhotos(SampleHouse.kitchen, 6, 121)
        val outdoorVotes = photos.count { it.analysis.features.inferredZoneType == "EXTERIOR" }
        assertTrue("$outdoorVotes of 6 kitchen photos read as outdoors", outdoorVotes * 2 < photos.size)
        val result = SceneAssembler("project", newId = counterIds()).assemble(emptyList(), emptyList(), toAnalyzed(photos))
        assertEquals("HABITACION", result.zones.single().zoneType)
    }

    @Test
    fun roomsMarkedDuringCaptureAreRespectedEvenWithIdenticalWalls() {
        val white = intArrayOf(232, 230, 224)
        val rooms = listOf(
            SampleHouse.living.copy(name = "a", wallRgb = white),
            SampleHouse.kitchen.copy(name = "b", wallRgb = white, wallPattern = WallPattern.PLAIN),
            SampleHouse.bedroom.copy(name = "c", wallRgb = white),
        )
        val analyzed = mutableListOf<AnalyzedPhoto>()
        val labels = mutableListOf<String>()
        rooms.forEachIndexed { r, room ->
            roomPhotos(room, 4, 140L + r).forEach { p ->
                analyzed += AnalyzedPhoto("p${analyzed.size}", p.analysis, null, analyzed.size, roomHint = r)
                labels += room.name
            }
        }
        // Without hints these rooms are indistinguishable; with hints they must split exactly.
        val result = SceneAssembler("project", newId = counterIds()).assemble(emptyList(), emptyList(), analyzed)
        assertEquals(3, result.zones.size)
        val byZone = result.placements.groupBy({ it.zoneId }, { labels[it.photoId.drop(1).toInt()] })
        assertTrue(byZone.values.all { it.toSet().size == 1 })
        assertNoOverlaps(result.zones)

        // A single marked photo is a room too (never folded into a neighbour)
        val tiny = analyzed.take(4) + AnalyzedPhoto("solo", analyzed[5].analysis, null, 4, roomHint = 9)
        val r2 = SceneAssembler("project", newId = counterIds()).assemble(emptyList(), emptyList(), tiny)
        assertEquals(2, r2.zones.size)
    }

    // ---------------------------------------------------------------------------------------------
    // Geometry helpers
    // ---------------------------------------------------------------------------------------------

    @Test
    fun wallSidesAreDistributedSensibly() {
        for (n in 0..14) {
            val room = SceneAssembler.distributeWallSides("HABITACION", emptyMap(), n)
            assertEquals(n, room.size)
            assertTrue(room.all { it in SceneAssembler.WALL_ROTATION })
            if (n >= 4) assertEquals(4, room.toSet().size)
            val corridor = SceneAssembler.distributeWallSides("PASILLO", emptyMap(), n)
            assertEquals(n, corridor.size)
            assertTrue(corridor.all { it == "IZQUIERDA" || it == "DERECHA" })
        }
        val continued = SceneAssembler.distributeWallSides("HABITACION", mapOf("FRONTAL" to 3), 3)
        assertFalse("existing full wall should not get everything", continued.all { it == "FRONTAL" })
    }

    @Test
    fun dimensionsStayWithinArchitecturalRanges() {
        for (n in 0..40) {
            val counts = mapOf("FRONTAL" to n, "DERECHA" to n / 2, "TRASERA" to n / 3, "IZQUIERDA" to n)
            val (rw, rl) = SceneAssembler.dimensionsFor("HABITACION", counts)
            assertTrue(rw in 3.4f..11f && rl in 3.4f..13f)
            val (cw, cl) = SceneAssembler.dimensionsFor("PASILLO", counts)
            assertTrue(cw < cl || n == 0)
            assertTrue(cl in 4.5f..24f)
        }
    }

    @Test
    fun overlapResolutionSeparatesCrowdedZones() {
        val rnd = Random(9)
        repeat(60) { trial ->
            val count = 2 + rnd.nextInt(14)
            val zones = (0 until count).map { i ->
                SpatialZoneEntity(
                    id = "z$i",
                    projectId = "p",
                    name = "Z$i",
                    zoneType = "HABITACION",
                    originX = rnd.nextFloat() * 3f,
                    originZ = rnd.nextFloat() * 3f,
                    width = 2f + rnd.nextFloat() * 8f,
                    length = 2f + rnd.nextFloat() * 8f,
                    headingDeg = listOf(0f, 90f, 180f, 270f, 33f)[rnd.nextInt(5)],
                    floorLevel = if (trial % 4 == 0) rnd.nextInt(2) else 0
                )
            }
            val resolved = GeometricReconstructionAnalyzer.resolveZoneOverlaps(zones)
            assertEquals(count, resolved.size)
            for (i in resolved.indices) for (j in i + 1 until resolved.size) {
                assertFalse(
                    "trial $trial: ${resolved[i].id} overlaps ${resolved[j].id}",
                    GeometricReconstructionAnalyzer.zonesOverlap(resolved[i], resolved[j], clearance = 0.40f)
                )
            }
        }
    }

    @Test
    fun elementMergingIsSafeOnTinyZones() {
        val photo = roomPhotos(SampleHouse.living, 1, 131).single().analysis
        val forced = photo.copy(hasDoorway = true, hasWindow = true, doorwayU = 0.99f, windowU = 0.01f)
        var zone = SpatialZoneEntity(id = "tiny", projectId = "p", name = "t", zoneType = "HABITACION", width = 0.4f, length = 0.3f, height = 2.4f)
        for (side in listOf("FRONTAL", "TRASERA", "IZQUIERDA", "DERECHA", "SUELO", "TECHO")) {
            for (bay in 0 until 3) {
                zone = GeometricReconstructionAnalyzer.mergeDetectedElementsIntoZone(zone, side, forced, bay * 10 + side.length, bay, 3)
            }
        }
        val elements = GeometricReconstructionAnalyzer.parseElements(zone.elementsJson)
        assertTrue(elements.count { it.kind == "DOOR" } <= 4)
        assertTrue(elements.count { it.kind == "WINDOW" } <= 6)
        // Re-anchoring to a bigger room keeps everything parseable
        val grown = GeometricReconstructionAnalyzer.reanchorElements(zone.elementsJson, 0.4f, 0.3f, 6f, 7f)
        assertEquals(elements.size, GeometricReconstructionAnalyzer.parseElements(grown).size)
        assertNotNull(GeometricReconstructionAnalyzer.addConnectingDoor(zone, "FRONTAL", 0.5f, "link_x", "Paso"))
    }
}
