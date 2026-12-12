package com.example.engine

import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * Many random walkthroughs of the sample house (random room order, photos per room, start angle and
 * jitter). Measures how often the assembler recovers exactly the visited rooms.
 */
class SegmentationStressTest {

    @Test
    fun randomWalkthroughsAreSegmentedCorrectly() {
        val rooms = listOf(SampleHouse.living, SampleHouse.kitchen, SampleHouse.bedroom, SampleHouse.garage, SampleHouse.corridor)
        val rnd = Random(2024)
        val trials = 40
        var exact = 0
        var pureZones = 0
        var totalZones = 0
        val failures = mutableListOf<String>()
        repeat(trials) { t ->
            val visit = rooms.shuffled(rnd).take(2 + rnd.nextInt(3))
            val labels = mutableListOf<String>()
            val analyzed = mutableListOf<AnalyzedPhoto>()
            for ((ri, room) in visit.withIndex()) {
                val n = 3 + rnd.nextInt(6)
                val seed = t * 100L + ri
                val shots = if (room === SampleHouse.corridor) SyntheticCamera.corridorShots(room, n, seed)
                else SyntheticCamera.walkAround(room, n, seed, startYaw = rnd.nextFloat() * 360f)
                shots.forEachIndexed { i, shot ->
                    val img = SyntheticCamera.render(room, shot, width = 288, height = 216, seed = seed * 31 + i)
                    analyzed += AnalyzedPhoto("p${analyzed.size}", GeometricReconstructionAnalyzer.analyzePhoto(img), null, analyzed.size)
                    labels += room.name
                }
            }
            var n = 0
            val result = SceneAssembler("p", newId = { "z${n++}" }).assemble(emptyList(), emptyList(), analyzed)
            val byZone = result.placements.groupBy({ it.zoneId }, { labels[it.photoId.drop(1).toInt()] })
            totalZones += byZone.size
            pureZones += byZone.values.count { it.toSet().size == 1 }
            val ok = byZone.size == visit.size && byZone.values.all { it.toSet().size == 1 }
            if (ok) exact++ else failures += "trial $t visit=${visit.map { it.name }} got=${byZone.values.map { it.groupingBy { l -> l }.eachCount() }}"
            for (i in result.zones.indices) for (j in i + 1 until result.zones.size) {
                assertTrue(!GeometricReconstructionAnalyzer.zonesOverlap(result.zones[i], result.zones[j], clearance = 0.40f))
            }
        }
        println("exact segmentations: $exact / $trials, pure zones: $pureZones / $totalZones")
        failures.forEach { println(it) }
        assertTrue("only $exact of $trials walkthroughs segmented exactly", exact >= trials * 0.85)
        assertTrue("impure zones", pureZones >= totalZones * 0.92)
    }
}
