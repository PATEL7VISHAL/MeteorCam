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

    private fun field(w: Int, h: Int, seed: Long) = Random(seed).let { rnd -> FloatArray(w * h) { 10f + rnd.nextGaussian().toFloat() * 0.6f } }

    private fun addStar(plane: FloatArray, w: Int, cx: Int, cy: Int, peak: Float, spread: Float = 1.5f) {
        val r = (spread * 8).toInt().coerceIn(8, 100)
        for (dy in -r..r) for (dx in -r..r) {
            val q = 1f + (dx * dx + dy * dy) / spread
            plane[(cy + dy) * w + cx + dx] += peak / (q * q)
        }
    }

    private fun green(p: Int) = (p shr 8) and 0xFF

    @Test
    fun mediumStarsStayBelowTheBrightest() {
        val w = 600
        val h = 400
        val plane = field(w, h, 1)
        for (k in 0 until 8) addStar(plane, w, 50 + k * 70, 100, 300f)
        addStar(plane, w, 300, 280, 40f)
        addStar(plane, w, 200, 280, 40f)
        val pixels = astroGrade(plane, plane.copyOf(), plane.copyOf(), w, h)
        val bright = green(pixels[100 * w + 50])
        val medium = green(pixels[280 * w + 300])
        assertTrue("bright $bright medium $medium", bright > 245 && medium in 170..245)
    }

    @Test
    fun onlyBrightCompactStarsGetAGlow() {
        val w = 800
        val h = 600
        val raw = FloatArray(w * h)
        addStar(raw, w, 150, 150, 400f)
        addStar(raw, w, 400, 150, 12f)
        addStar(raw, w, 600, 400, 200f, spread = 150f)
        for (x in 100..300) for (dy in -1..1) raw[(400 + dy) * w + x] += 150f
        raw[400 * w + 200] += 100f
        val soft = FloatArray(w * h)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            var sum = 0f
            for (dy in -1..1) for (dx in -1..1) sum += raw[(y + dy) * w + x + dx]
            soft[y * w + x] = sum / 9f
        }
        val pixels = IntArray(w * h) { 0xFF303030.toInt() }
        addStarGlow(pixels, raw, soft, w, h, findStillStars(raw, soft, w, h, 0f, 1f))
        assertTrue(green(pixels[150 * w + 152]) > 0x30 + 5)
        assertTrue(green(pixels[150 * w + 170]) == 0x30)
        for (y in 0 until h) for (x in 0 until w) {
            if (abs(x - 150) > 15 || abs(y - 150) > 15) assertTrue("glow at $x,$y", pixels[y * w + x] == 0xFF303030.toInt())
        }
    }

    @Test
    fun starColourGrowsGentlyAndStaysLimited() {
        val out = FloatArray(3)
        starColour(1.1f, 1f, 0.9f, out)
        assertTrue("mild ${out[0]}", out[0] in 0.04f..0.07f && out[2] < 0f)
        starColour(3f, 1f, 0f, out)
        assertTrue("strong ${out.toList()}", out.max() - out.min() < 0.27f)
        starColour(1f, 1f, 1f, out)
        assertTrue(out.all { abs(it) < 1e-6f })
    }

    @Test
    fun gradedStarSkirtFallsBackTowardTheSky() {
        val w = 64
        val h = 64
        val pixels = IntArray(w * h) { 0xFF30343C.toInt() }
        val cx = 32
        val cy = 32
        for (dy in -6..6) for (dx in -6..6) {
            val r2 = dx * dx + dy * dy
            val v = (48 + 180 / (1 + r2 / 3.2)).toInt().coerceAtMost(230)
            pixels[(cy + dy) * w + cx + dx] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val beforeWing = (pixels[cy * w + cx + 3] shr 8) and 0xFF
        val beforeCore = (pixels[cy * w + cx] shr 8) and 0xFF
        steepenStarEdges(pixels, w, h)
        val wing = (pixels[cy * w + cx + 3] shr 8) and 0xFF
        val core = (pixels[cy * w + cx] shr 8) and 0xFF
        val sky = (pixels[8 * w + 8] shr 8) and 0xFF
        assertTrue("core $core before $beforeCore", core == beforeCore)
        assertTrue("wing $wing before $beforeWing sky $sky", wing < beforeWing - 4 && wing > sky)
    }

    @Test
    fun aStarClusterKeepsTheLightBetweenItsStars() {
        val w = 96
        val h = 96
        val sky = 48
        val pixels = IntArray(w * h) { 0xFF30343C.toInt() }
        fun putStar(cx: Int, cy: Int, peak: Int) {
            for (dy in -5..5) for (dx in -5..5) {
                val r2 = dx * dx + dy * dy
                val v = (sky + (peak - sky) / (1 + r2 / 2.4)).toInt().coerceAtMost(peak)
                val i = (cy + dy) * w + cx + dx
                val old = (pixels[i] shr 8) and 0xFF
                if (v > old) pixels[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        // Shared light across the cluster, then the stars on top of it.
        for (dy in -16..16) for (dx in -16..16) {
            if (dx * dx + dy * dy > 16 * 16) continue
            val v = 72
            pixels[(48 + dy) * w + 48 + dx] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        putStar(42, 46, 220)
        putStar(54, 46, 210)
        putStar(48, 54, 200)
        putStar(40, 56, 180)
        val between = 48 * w + 48
        val before = (pixels[between] shr 8) and 0xFF
        steepenStarEdges(pixels, w, h)
        val kept = (pixels[between] shr 8) and 0xFF
        val core = (pixels[46 * w + 42] shr 8) and 0xFF
        assertTrue("core $core", core >= 210)
        assertTrue("between $kept before $before sky $sky", kept > sky + 12 && kept >= before - 8)
    }

    @Test
    fun aGradedClusterKeepsTheSkyBetweenItsStars() {
        val w = 480
        val h = 360
        val rnd = Random(9)
        val plane = FloatArray(w * h) { 10f + rnd.nextGaussian().toFloat() * 0.4f }
        fun putStar(cx: Int, cy: Int, peak: Float) {
            for (dy in -4..4) for (dx in -4..4) {
                val r2 = (dx * dx + dy * dy).toFloat()
                val i = (cy + dy) * w + cx + dx
                plane[i] += peak / (1f + r2 / 1.6f)
            }
        }
        for (dy in -18..18) for (dx in -18..18) {
            if (dx * dx + dy * dy > 18 * 18) continue
            plane[(180 + dy) * w + 240 + dx] += 2.4f
        }
        putStar(232, 176, 180f)
        putStar(248, 176, 160f)
        putStar(240, 186, 150f)
        putStar(228, 188, 120f)
        val pixels = astroGrade(plane, plane.copyOf(), plane.copyOf(), w, h)
        fun luma(x: Int, y: Int) = ((pixels[y * w + x] shr 8) and 0xFF)
        val between = luma(240, 180)
        val far = luma(80, 80)
        val core = luma(232, 176)
        assertTrue("core $core", core > 180)
        assertTrue("between $between far $far", between > far - 6)
    }

    @Test
    fun videoSkyIsDarkerAndStarsKeepTheirContrast() {
        val tone = crispTonePositive()
        fun at(sigma: Float) = tone[(sigma * CRISP_TONE_STEPS).toInt()] * 255f
        assertTrue("sky ${at(1f)}", at(1f) in 28f..38f)
        assertTrue(at(1.5f) - at(0.5f) < 14f)
        assertTrue(at(10f) - at(1f) > 95f)
        for (i in 1 until tone.size) assertTrue(tone[i] >= tone[i - 1])
    }
}
