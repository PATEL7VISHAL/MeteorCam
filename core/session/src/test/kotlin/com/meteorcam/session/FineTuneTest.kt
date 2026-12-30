package com.meteorcam.session

import com.meteorcam.session.stack.FineTuneStrength
import com.meteorcam.session.stack.binBayer
import com.meteorcam.session.stack.fineTuneBayer
import com.meteorcam.session.stack.fineTuneRgb
import com.meteorcam.session.stack.fineTuneVideoRgb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class FineTuneTest {
    @Test
    fun strongRgbLowersSkyNoiseAndKeepsAStar() {
        val width = 48
        val height = 48
        val pixels = IntArray(width * height)
        val random = Random(7)
        for (i in pixels.indices) {
            val sky = 36 + random.nextInt(-6, 7)
            pixels[i] = rgb(sky, sky, sky + 4)
        }
        val star = 24 * width + 24
        pixels[star] = rgb(210, 220, 230)
        val before = skyStd(pixels, width, height, star)
        fineTuneRgb(pixels, width, height, FineTuneStrength.STRONG)
        val after = skyStd(pixels, width, height, star)
        val starLuma = luma(pixels[star])
        assertTrue("sky noise should fall, before=$before after=$after", after < before * 0.45f)
        assertTrue("star should stay bright, luma=$starLuma", starLuma > 140f)
    }

    @Test
    fun softRgbClearsSkyBlotchesAndKeepsAStar() {
        val width = 64
        val height = 64
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val blotch = if (((x / 8) + (y / 8)) % 2 == 0) 8 else -8
                val sky = 38 + blotch
                pixels[y * width + x] = rgb(sky, sky + 1, sky + 4)
            }
        }
        val star = 32 * width + 32
        pixels[star] = rgb(200, 210, 220)
        pixels[star - 1] = rgb(90, 96, 104)
        pixels[star + 1] = rgb(90, 96, 104)
        pixels[star - width] = rgb(90, 96, 104)
        pixels[star + width] = rgb(90, 96, 104)
        val before = blotchStd(pixels, width, height)
        fineTuneRgb(pixels, width, height, FineTuneStrength.SOFT)
        val after = blotchStd(pixels, width, height)
        assertTrue("blotches should fall, before=$before after=$after", after < before * 0.55f)
        assertTrue("star should stay bright, luma=${luma(pixels[star])}", luma(pixels[star]) > 140f)
    }

    @Test
    fun strongRgbDropsAnIsolatedNoiseDot() {
        val width = 48
        val height = 48
        val pixels = IntArray(width * height) { rgb(36, 37, 41) }
        val star = 16 * width + 16
        pixels[star] = rgb(210, 220, 230)
        pixels[star - 1] = rgb(80, 86, 94)
        pixels[star + 1] = rgb(80, 86, 94)
        pixels[star - width] = rgb(80, 86, 94)
        pixels[star + width] = rgb(80, 86, 94)
        val dot = 32 * width + 32
        pixels[dot] = rgb(78, 80, 86)
        fineTuneRgb(pixels, width, height, FineTuneStrength.STRONG)
        assertTrue("star should stay bright, luma=${luma(pixels[star])}", luma(pixels[star]) > 140f)
        assertTrue("isolated dot should fade, luma=${luma(pixels[dot])}", luma(pixels[dot]) < 50f)
    }

    @Test
    fun strongRgbKeepsAFaintSupportedStar() {
        val width = 48
        val height = 48
        val pixels = IntArray(width * height) { rgb(36, 37, 41) }
        val star = 20 * width + 20
        pixels[star] = rgb(118, 122, 130)
        pixels[star - 1] = rgb(78, 82, 88)
        pixels[star + 1] = rgb(78, 82, 88)
        val sky = luma(pixels[4 * width + 4])
        val before = luma(pixels[star])
        val dot = 34 * width + 34
        pixels[dot] = rgb(78, 80, 86)
        fineTuneRgb(pixels, width, height, FineTuneStrength.STRONG)
        val after = luma(pixels[star])
        assertTrue("faint star should stay, before=$before after=$after sky=$sky", after > sky + 40f)
        assertTrue("isolated dot should fade, luma=${luma(pixels[dot])}", luma(pixels[dot]) < 55f)
    }

    @Test
    fun softRgbKeepsAFaintSupportedStar() {
        val width = 48
        val height = 48
        val pixels = IntArray(width * height) { rgb(36, 37, 41) }
        val star = 20 * width + 20
        pixels[star] = rgb(92, 96, 104)
        pixels[star - 1] = rgb(64, 68, 74)
        pixels[star + 1] = rgb(64, 68, 74)
        pixels[star - width] = rgb(64, 68, 74)
        pixels[star + width] = rgb(64, 68, 74)
        val sky = luma(pixels[4 * width + 4])
        fineTuneRgb(pixels, width, height, FineTuneStrength.SOFT)
        val after = luma(pixels[star])
        assertTrue("faint star should stay, after=$after sky=$sky", after > sky + 28f)
    }

    @Test
    fun softRgbKeepsTheFadeAroundAStar() {
        val width = 400
        val height = 400
        val pixels = IntArray(width * height) { i ->
            val dx = (i % width - 200).toFloat()
            val dy = (i / width - 200).toFloat()
            val v = (40 + 200 * kotlin.math.exp(-(dx * dx + dy * dy) / 10f)).toInt()
            rgb(v, v, v)
        }
        fineTuneRgb(pixels, width, height, FineTuneStrength.SOFT)
        val c = 200 * width + 200
        val sky = luma(pixels[c + 60])
        val profile = (0..10).map { luma(pixels[c + it]) }
        assertTrue("fade $profile", profile[3] > sky + 60f && profile[4] > sky + 20f)
        for (k in 1..10) assertTrue("fade $profile", profile[k] <= profile[k - 1] + 1f)
        assertTrue("fade $profile", abs(profile[10] - sky) < 3f)
    }

    @Test
    fun videoStrongLowersSkyNoiseAndKeepsAStar() {
        val width = 48
        val height = 48
        val pixels = IntArray(width * height)
        val random = Random(7)
        for (i in pixels.indices) {
            val sky = 36 + random.nextInt(-6, 7)
            pixels[i] = rgb(sky, sky, sky + 4)
        }
        val star = 24 * width + 24
        pixels[star] = rgb(210, 220, 230)
        pixels[star - 1] = rgb(120, 128, 136)
        pixels[star + 1] = rgb(120, 128, 136)
        pixels[star - width] = rgb(120, 128, 136)
        pixels[star + width] = rgb(120, 128, 136)
        val before = skyStd(pixels, width, height, star)
        fineTuneVideoRgb(pixels, width, height, FineTuneStrength.STRONG)
        val after = skyStd(pixels, width, height, star)
        assertTrue("sky noise should fall, before=$before after=$after", after < before)
        assertTrue("star should stay bright, luma=${luma(pixels[star])}", luma(pixels[star]) > 140f)
    }

    @Test
    fun softRgbChangesTheSkyLessThanStrong() {
        val width = 40
        val height = 40
        val base = IntArray(width * height) { rgb(40, 41, 46) }
        val random = Random(3)
        for (i in base.indices) {
            val n = random.nextInt(-5, 6)
            base[i] = rgb(40 + n, 41 + n, 46 + n)
        }
        val soft = base.copyOf()
        val strong = base.copyOf()
        fineTuneRgb(soft, width, height, FineTuneStrength.SOFT)
        fineTuneRgb(strong, width, height, FineTuneStrength.STRONG)
        val softDelta = meanAbsDelta(base, soft)
        val strongDelta = meanAbsDelta(base, strong)
        assertTrue("soft=$softDelta strong=$strongDelta", strongDelta > softDelta)
    }

    @Test
    fun bayerTuneKeepsAStarAndLowersSkyScatter() {
        val width = 32
        val height = 32
        val samples = FloatArray(width * height) { 64f }
        val random = Random(11)
        for (i in samples.indices) samples[i] = 64f + random.nextInt(-4, 5)
        val star = 16 * width + 16
        samples[star] = 180f
        val before = bayerSkyStd(samples, star)
        fineTuneBayer(samples, width, height, FineTuneStrength.BALANCED)
        val after = bayerSkyStd(samples, star)
        assertTrue(after < before)
        assertTrue(samples[star] > 150f)
    }

    @Test
    fun binBayerKeepsEvenSizeAndAveragesSameColour() {
        val width = 8
        val height = 8
        val samples = FloatArray(width * height) { index ->
            val x = index % width
            val y = index / width
            when {
                y % 2 == 0 && x % 2 == 0 -> 10f
                y % 2 == 0 -> 20f
                x % 2 == 0 -> 30f
                else -> 40f
            }
        }
        val (binned, outW, outH) = binBayer(samples, width, height, 4)
        assertEquals(2, outW)
        assertEquals(2, outH)
        assertEquals(10f, binned[0], 0.01f)
        assertEquals(20f, binned[1], 0.01f)
        assertEquals(30f, binned[2], 0.01f)
        assertEquals(40f, binned[3], 0.01f)
    }

    private fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    private fun luma(pixel: Int): Float {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return 0.2126f * r + 0.7152f * g + 0.0722f * b
    }

    private fun skyStd(pixels: IntArray, width: Int, height: Int, star: Int): Float {
        var sum = 0.0
        var sumSq = 0.0
        var n = 0
        for (i in pixels.indices) {
            if (abs(i - star) < 3) continue
            val y = luma(pixels[i]).toDouble()
            sum += y
            sumSq += y * y
            n += 1
        }
        val mean = sum / n
        return kotlin.math.sqrt((sumSq / n - mean * mean).coerceAtLeast(0.0)).toFloat()
    }

    private fun bayerSkyStd(samples: FloatArray, star: Int): Float {
        var sum = 0.0
        var sumSq = 0.0
        var n = 0
        for (i in samples.indices) {
            if (i == star) continue
            val v = samples[i].toDouble()
            sum += v
            sumSq += v * v
            n += 1
        }
        val mean = sum / n
        return kotlin.math.sqrt((sumSq / n - mean * mean).coerceAtLeast(0.0)).toFloat()
    }

    private fun meanAbsDelta(a: IntArray, b: IntArray): Float {
        var sum = 0.0
        for (i in a.indices) sum += abs(luma(a[i]) - luma(b[i]))
        return (sum / a.size).toFloat()
    }

    private fun blotchStd(pixels: IntArray, width: Int, height: Int): Float {
        val cell = 8
        val cols = width / cell
        val rows = height / cell
        val means = FloatArray(cols * rows)
        for (cy in 0 until rows) {
            for (cx in 0 until cols) {
                var sum = 0f
                for (y in 0 until cell) {
                    val row = (cy * cell + y) * width + cx * cell
                    for (x in 0 until cell) sum += luma(pixels[row + x])
                }
                means[cy * cols + cx] = sum / (cell * cell)
            }
        }
        val mean = means.average()
        var sumSq = 0.0
        for (value in means) {
            val d = value - mean
            sumSq += d * d
        }
        return kotlin.math.sqrt(sumSq / means.size).toFloat()
    }
}
