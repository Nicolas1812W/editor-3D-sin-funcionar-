package com.example.engine

import com.example.engine.core.PixelMath
import com.example.engine.core.RgbImage
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Test-only "camera": ray-casts photos from inside a box-shaped room so the scan pipeline can be
 * exercised with real perspective (vanishing points, wall/floor/ceiling seams, doors, windows,
 * lighting falloff and sensor noise) without shipping photo fixtures.
 */
enum class WallPattern { PLAIN, STRIPES, BRICK }
enum class FloorPattern { WOOD, TILES, CARPET }

data class Opening(val wall: Int, val u0: Float, val u1: Float, val y0: Float, val y1: Float, val rgb: IntArray, val emissive: Boolean = false)

data class SyntheticRoom(
    val name: String,
    val width: Float,
    val length: Float,
    val height: Float = 2.7f,
    val wallRgb: IntArray,
    val wallPattern: WallPattern = WallPattern.PLAIN,
    val floorRgb: IntArray,
    val floorPattern: FloorPattern = FloorPattern.WOOD,
    val ceilingRgb: IntArray = intArrayOf(236, 236, 232),
    val openings: List<Opening> = emptyList(),
) {
    companion object {
        /** Wall index: 0 = z=0 (north), 1 = x=W (east), 2 = z=L (south), 3 = x=0 (west). */
        fun door(wall: Int, u: Float) = Opening(wall, u, u + 0.9f, 0f, 2.05f, intArrayOf(120, 78, 44))
        fun window(wall: Int, u: Float) = Opening(wall, u, u + 1.3f, 0.95f, 2.15f, intArrayOf(214, 230, 248), emissive = true)
    }
}

data class Shot(
    val x: Float,
    val z: Float,
    val yawDeg: Float,
    val pitchDeg: Float = 0f,
    val eyeHeight: Float = 1.5f,
    val exposure: Float = 1f,
    val fovDeg: Float = 66f,
)

object SyntheticCamera {

    fun render(room: SyntheticRoom, shot: Shot, width: Int = 320, height: Int = 240, seed: Long = 7L): RgbImage {
        val rnd = Random(seed)
        val pixels = IntArray(width * height)
        val yaw = Math.toRadians(shot.yawDeg.toDouble())
        val pitch = Math.toRadians(shot.pitchDeg.toDouble())
        val fwd = doubleArrayOf(sin(yaw) * cos(pitch), sin(pitch), -cos(yaw) * cos(pitch))
        val right = doubleArrayOf(cos(yaw), 0.0, sin(yaw))
        val up = doubleArrayOf(-sin(yaw) * sin(pitch), cos(pitch), cos(yaw) * sin(pitch))
        val tanHalf = tan(Math.toRadians(shot.fovDeg / 2.0))
        val aspect = width.toDouble() / height
        val ox = shot.x.toDouble()
        val oy = shot.eyeHeight.toDouble()
        val oz = shot.z.toDouble()
        val lightX = room.width / 2.0
        val lightZ = room.length / 2.0

        for (py in 0 until height) {
            for (px in 0 until width) {
                val sx = (2.0 * (px + 0.5) / width - 1.0) * tanHalf * aspect
                val sy = (1.0 - 2.0 * (py + 0.5) / height) * tanHalf
                val dx = right[0] * sx + up[0] * sy + fwd[0]
                val dy = right[1] * sx + up[1] * sy + fwd[1]
                val dz = right[2] * sx + up[2] * sy + fwd[2]

                var t = Double.MAX_VALUE
                var surface = -1 // 0..3 walls, 4 floor, 5 ceiling
                fun test(tc: Double, s: Int) {
                    if (tc > 1e-6 && tc < t) { t = tc; surface = s }
                }
                if (dz < 0) test((0.0 - oz) / dz, 0)
                if (dx > 0) test((room.width - ox) / dx, 1)
                if (dz > 0) test((room.length - oz) / dz, 2)
                if (dx < 0) test((0.0 - ox) / dx, 3)
                if (dy < 0) test((0.0 - oy) / dy, 4)
                if (dy > 0) test((room.height - oy) / dy, 5)

                val hx = ox + dx * t
                val hy = oy + dy * t
                val hz = oz + dz * t
                val base = when (surface) {
                    4 -> floorColor(room, hx, hz)
                    5 -> room.ceilingRgb.copyOf()
                    else -> wallColor(room, surface, hx, hy, hz)
                }
                // Lighting: ceiling lamp falloff + distance haze, then exposure and sensor noise.
                val ldx = hx - lightX
                val ldz = hz - lightZ
                val ldy = hy - room.height
                val lampDist = sqrt(ldx * ldx + ldy * ldy + ldz * ldz)
                val dist = t * sqrt(dx * dx + dy * dy + dz * dz)
                val emissive = base.size > 3 && base[3] == 1 // daylight through a window
                val light = if (emissive) 1.05 * shot.exposure
                else (0.62 + 0.38 * exp(-lampDist / 3.5)) * (0.86 + 0.14 * exp(-dist / 7.0)) * shot.exposure
                val r = (base[0] * light + rnd.nextGaussian() * 2.5).toInt().coerceIn(0, 255)
                val g = (base[1] * light + rnd.nextGaussian() * 2.5).toInt().coerceIn(0, 255)
                val b = (base[2] * light + rnd.nextGaussian() * 2.5).toInt().coerceIn(0, 255)
                pixels[py * width + px] = PixelMath.argb(r, g, b)
            }
        }
        return RgbImage(width, height, pixels)
    }

    private fun wallU(room: SyntheticRoom, wall: Int, x: Double, z: Double): Double = when (wall) {
        0 -> x
        1 -> z
        2 -> room.width - x
        else -> room.length - z
    }

    private fun wallColor(room: SyntheticRoom, wall: Int, x: Double, y: Double, z: Double): IntArray {
        val u = wallU(room, wall, x, z)
        for (o in room.openings) {
            if (o.wall == wall && u >= o.u0 && u <= o.u1 && y >= o.y0 && y <= o.y1) {
                val frame = u - o.u0 < 0.06 || o.u1 - u < 0.06 || y - o.y0 < 0.06 && o.y0 > 0.01 || o.y1 - y < 0.06
                return if (frame) intArrayOf(245, 245, 240) else intArrayOf(o.rgb[0], o.rgb[1], o.rgb[2], if (o.emissive) 1 else 0)
            }
        }
        if (y < 0.09) return intArrayOf(70, 64, 58) // skirting board
        val c = room.wallRgb.copyOf()
        val shade = when (room.wallPattern) {
            WallPattern.PLAIN -> 1.0
            WallPattern.STRIPES -> if (floor(u / 0.22).toInt() % 2 == 0) 1.0 else 0.9
            WallPattern.BRICK -> {
                val row = floor(y / 0.075).toInt()
                val offset = if (row % 2 == 0) 0.0 else 0.11
                val inMortarH = (y % 0.075) < 0.012
                val inMortarV = ((u + offset) % 0.22) < 0.014
                if (inMortarH || inMortarV) 0.72 else 1.0
            }
        }
        // Wall shading differs a little per orientation, like real daylight.
        val orient = doubleArrayOf(1.0, 0.94, 0.9, 0.96)[wall]
        return intArrayOf((c[0] * shade * orient).toInt(), (c[1] * shade * orient).toInt(), (c[2] * shade * orient).toInt())
    }

    private fun floorColor(room: SyntheticRoom, x: Double, z: Double): IntArray {
        val c = room.floorRgb.copyOf()
        val shade = when (room.floorPattern) {
            FloorPattern.WOOD -> {
                val plank = floor(x / 0.18).toInt()
                val seam = (x % 0.18) < 0.008 || ((z + plank * 0.37) % 1.2) < 0.008
                val grain = 0.94 + 0.06 * sin(z * 23.0 + plank * 1.7)
                (if (seam) 0.7 else 1.0) * grain * (if (plank % 3 == 0) 0.93 else 1.0)
            }
            FloorPattern.TILES -> {
                val grout = (x % 0.5) < 0.014 || (z % 0.5) < 0.014
                if (grout) 0.66 else if ((floor(x / 0.5) + floor(z / 0.5)).toInt() % 2 == 0) 1.0 else 0.95
            }
            FloorPattern.CARPET -> 0.96 + 0.04 * sin(x * 41.0) * cos(z * 37.0)
        }
        return intArrayOf((c[0] * shade).toInt(), (c[1] * shade).toInt(), (c[2] * shade).toInt())
    }

    /**
     * A walk-around set of shots inside [room], the way a person scans: standing near the middle and
     * turning around, taking one photo per wall direction with small random jitter.
     */
    fun walkAround(room: SyntheticRoom, count: Int, seed: Long, startYaw: Float = 0f): List<Shot> {
        val rnd = Random(seed)
        return (0 until count).map { i ->
            val yaw = startYaw + i * (360f / count) + (rnd.nextFloat() - 0.5f) * 14f
            Shot(
                x = room.width * (0.42f + rnd.nextFloat() * 0.16f),
                z = room.length * (0.42f + rnd.nextFloat() * 0.16f),
                yawDeg = yaw,
                pitchDeg = (rnd.nextFloat() - 0.5f) * 8f,
                eyeHeight = 1.45f + rnd.nextFloat() * 0.15f,
                exposure = 0.94f + rnd.nextFloat() * 0.12f
            )
        }
    }

    /** Shots looking down a corridor along its length (strong central vanishing point). */
    fun corridorShots(room: SyntheticRoom, count: Int, seed: Long): List<Shot> {
        val rnd = Random(seed)
        return (0 until count).map { i ->
            val forward = i % 2 == 0
            Shot(
                x = room.width / 2f + (rnd.nextFloat() - 0.5f) * 0.3f,
                z = if (forward) room.length * 0.92f else room.length * 0.08f,
                yawDeg = (if (forward) 0f else 180f) + (rnd.nextFloat() - 0.5f) * 6f,
                pitchDeg = (rnd.nextFloat() - 0.5f) * 4f,
                exposure = 0.95f + rnd.nextFloat() * 0.1f
            )
        }
    }

    @Suppress("unused")
    fun meanAbsDiff(a: RgbImage, b: RgbImage): Float {
        var s = 0L
        for (i in a.pixels.indices) s += abs(PixelMath.red(a.pixels[i]) - PixelMath.red(b.pixels[i]))
        return s.toFloat() / a.pixels.size
    }
}

/** A small house used across tests: four clearly different rooms plus a corridor. */
object SampleHouse {
    val living = SyntheticRoom(
        name = "salon",
        width = 5.2f, length = 6.0f,
        wallRgb = intArrayOf(226, 208, 176), wallPattern = WallPattern.PLAIN,
        floorRgb = intArrayOf(150, 100, 60), floorPattern = FloorPattern.WOOD,
        openings = listOf(SyntheticRoom.window(0, 1.6f), SyntheticRoom.door(2, 3.2f))
    )
    val kitchen = SyntheticRoom(
        name = "cocina",
        width = 3.6f, length = 4.2f,
        wallRgb = intArrayOf(150, 196, 214), wallPattern = WallPattern.STRIPES,
        floorRgb = intArrayOf(212, 212, 206), floorPattern = FloorPattern.TILES,
        openings = listOf(SyntheticRoom.window(1, 1.4f), SyntheticRoom.door(3, 0.6f))
    )
    val bedroom = SyntheticRoom(
        name = "dormitorio",
        width = 4.0f, length = 4.4f,
        wallRgb = intArrayOf(186, 214, 160), wallPattern = WallPattern.PLAIN,
        floorRgb = intArrayOf(120, 120, 128), floorPattern = FloorPattern.CARPET,
        openings = listOf(SyntheticRoom.window(0, 1.2f), SyntheticRoom.door(1, 2.8f))
    )
    val garage = SyntheticRoom(
        name = "garaje",
        width = 5.5f, length = 6.5f,
        wallRgb = intArrayOf(178, 92, 70), wallPattern = WallPattern.BRICK,
        floorRgb = intArrayOf(98, 98, 96), floorPattern = FloorPattern.CARPET,
        openings = listOf(SyntheticRoom.door(2, 2.0f))
    )
    val corridor = SyntheticRoom(
        name = "pasillo",
        width = 1.5f, length = 9.0f, height = 2.6f,
        wallRgb = intArrayOf(240, 238, 232), wallPattern = WallPattern.PLAIN,
        floorRgb = intArrayOf(190, 150, 110), floorPattern = FloorPattern.TILES,
        openings = listOf(SyntheticRoom.door(1, 2.0f), SyntheticRoom.door(3, 5.5f))
    )
}
