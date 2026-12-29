package com.meteorcam.session.stack

import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs

class StillGradeTest {
    private fun vignette(x: Int, y: Int, w: Int, h: Int): Float {
        val dx = (x - w / 2f) / (w / 2f)
        val dy = (y - h / 2f) / (h / 2f)
        return 1f - 0.3f * (dx * dx + dy * dy)
    }

    @Test
    fun aBrightStarInAVignettedCornerGetsNoBrightSquare() {
        val w = 400
        val h = 300
        val rnd = Random(5)
        val plane = FloatArray(w * h) { i -> 10f * vignette(i % w, i / w, w, h) + rnd.nextGaussian().toFloat() * 0.6f }
        val cx = 40
        val cy = 40
        plane[cy * w + cx] = 500f
        val before = plane.copyOf()
        val g = plane.copyOf()
        compressStarWings(plane, g, before.copyOf(), w, h)
        var change = 0f
        var n = 0
        for (dy in -7..7) for (dx in -7..7) {
            if (abs(dx) < 3 && abs(dy) < 3) continue
            change += g[(cy + dy) * w + cx + dx] - before[(cy + dy) * w + cx + dx]
            n++
        }
        assertTrue("mean change ${change / n}", abs(change / n) < 0.3f)
    }

    @Test
    fun aBrightStarLeavesNoWideGlowInTheSky() {
        val w = 480
        val h = 360
        val rnd = Random(4)
        val plane = FloatArray(w * h) { i ->
            val dx = (i % w - 240).toFloat()
            val dy = (i / w - 180).toFloat()
            val r2 = dx * dx + dy * dy
            10f + rnd.nextGaussian().toFloat() * 0.6f + 400f / ((1f + r2 / 2f) * (1f + r2 / 2f)) + 1.2f * kotlin.math.exp(-r2 / 200f)
        }
        val pixels = astroGrade(plane, plane.copyOf(), plane.copyOf(), w, h)
        fun ring(r0: Int, r1: Int): Float {
            var sum = 0f
            var n = 0
            for (dy in -r1..r1) for (dx in -r1..r1) {
                val r2 = dx * dx + dy * dy
                if (r2 < r0 * r0 || r2 > r1 * r1) continue
                sum += (pixels[(180 + dy) * w + 240 + dx] shr 8) and 0xFF
                n++
            }
            return sum / n
        }
        val near = ring(9, 12)
        val far = ring(40, 50)
        assertTrue("near $near far $far", near - far < 5f)
        assertTrue(((pixels[180 * w + 240] shr 8) and 0xFF) > 200)
    }

    @Test
    fun gradedSkyStaysEvenFromCentreToRim() {
        val w = 640
        val h = 480
        val rnd = Random(9)
        fun plane(level: Float) = FloatArray(w * h) { i ->
            level * vignette(i % w, i / w, w, h) + rnd.nextGaussian().toFloat() * 0.8f
        }
        val pixels = astroGrade(plane(6f), plane(10f), plane(8f), w, h)
        fun mean(x0: Int, y0: Int, x1: Int, y1: Int): Float {
            var sum = 0f
            for (y in y0 until y1) for (x in x0 until x1) sum += (pixels[y * w + x] shr 8) and 0xFF
            return sum / ((x1 - x0) * (y1 - y0))
        }
        val centre = mean(260, 180, 380, 300)
        val side = mean(40, 180, 120, 300)
        val rim = mean(200, 0, 440, 12)
        assertTrue("centre $centre side $side", abs(centre - side) < 2.5f)
        assertTrue("centre $centre rim $rim", abs(centre - rim) < 3f)
    }
}
