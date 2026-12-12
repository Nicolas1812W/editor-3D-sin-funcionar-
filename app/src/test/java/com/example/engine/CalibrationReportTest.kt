package com.example.engine

import com.example.engine.core.RgbImage
import com.example.engine.core.VisualDescriptor
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Not an assertion test: prints how the analyzer sees the sample house so thresholds can be tuned,
 * and writes the rendered photos under build/synthetic-photos for visual inspection.
 */
class CalibrationReportTest {

    private fun save(img: RgbImage, file: File) {
        val bi = BufferedImage(img.width, img.height, BufferedImage.TYPE_INT_RGB)
        bi.setRGB(0, 0, img.width, img.height, img.pixels, 0, img.width)
        file.parentFile.mkdirs()
        ImageIO.write(bi, "png", file)
    }

    @Test
    fun printCalibration() {
        val outDir = File("build/synthetic-photos")
        val rooms = listOf(SampleHouse.living, SampleHouse.kitchen, SampleHouse.bedroom, SampleHouse.garage, SampleHouse.corridor)
        val analyses = mutableListOf<Pair<String, GeometricPhotoAnalysis>>()
        rooms.forEachIndexed { r, room ->
            val shots = if (room === SampleHouse.corridor) SyntheticCamera.corridorShots(room, 4, 11L + r)
            else SyntheticCamera.walkAround(room, 6, 31L + r)
            shots.forEachIndexed { i, shot ->
                val img = SyntheticCamera.render(room, shot, seed = 100L * r + i)
                save(img, File(outDir, "${room.name}_$i.png"))
                val a = GeometricReconstructionAnalyzer.analyzePhoto(img)
                analyses += room.name to a
                val f = a.features
                println(
                    "%-10s #%d side=%-9s type=%-10s vp=(%.2f,%.2f,s=%.2f) ceil=%.2f%s floor=%.2f%s door=%s win=%s wall=%s floor=%s sharp=%.1f".format(
                        room.name, i, f.inferredSide, f.inferredZoneType, f.vanishingX, f.vanishingY, f.vanishingStrength,
                        a.ceilSplitY, if (a.ceilingSeamFound) "*" else " ", a.floorSplitY, if (a.floorSeamFound) "*" else " ",
                        a.hasDoorway, a.hasWindow, a.wallColorHex, a.floorColorHex, f.sharpnessScore
                    )
                )
            }
        }
        println()
        val names = rooms.map { it.name }
        for (a in names) {
            val row = StringBuilder("%-10s".format(a))
            for (b in names) {
                val sims = mutableListOf<Float>()
                for ((na, pa) in analyses) for ((nb, pb) in analyses) {
                    if (na == a && nb == b && pa !== pb) sims += VisualDescriptor.similarity(pa.features.featureVector, pb.features.featureVector)
                }
                val mean = sims.average()
                val minV = sims.minOrNull() ?: 0f
                val maxV = sims.maxOrNull() ?: 0f
                row.append("  %.2f[%.2f-%.2f]".format(mean, minV, maxV))
            }
            println(row)
        }
    }
}
