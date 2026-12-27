package com.meteorcam.session

import com.meteorcam.session.model.DarkRecord
import com.meteorcam.session.stack.benchmarkField
import com.meteorcam.session.stack.bayerChannel
import com.meteorcam.session.stack.calmIsolatedBayerSpikes
import com.meteorcam.session.stack.darkSample
import com.meteorcam.session.stack.packDark
import com.meteorcam.session.stack.selectKth
import com.meteorcam.session.stack.blackLevelOf
import com.meteorcam.session.stack.RawFrameBuffer
import com.meteorcam.session.stack.RunningStack
import com.meteorcam.session.stack.applyFieldRotation
import com.meteorcam.session.stack.Star
import com.meteorcam.session.stack.detectStars
import com.meteorcam.session.stack.readFloatSamples
import com.meteorcam.session.stack.selectDark
import com.meteorcam.session.stack.rotationStep
import com.meteorcam.session.stack.translation
import com.meteorcam.session.stack.writeFloatSamples
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.math.hypot

class StackMathTest {
    @Test
    fun bayerQuadsMatchTheRearAndFrontPatterns() {
        assertEquals(0, bayerChannel(0, 0, "RGGB"))
        assertEquals(1, bayerChannel(1, 0, "RGGB"))
        assertEquals(1, bayerChannel(0, 1, "RGGB"))
        assertEquals(2, bayerChannel(1, 1, "RGGB"))
        assertEquals(2, bayerChannel(0, 0, "BGGR"))
        assertEquals(0, bayerChannel(1, 1, "BGGR"))
        assertEquals(0, bayerChannel(2, 2, "RGGB"))
    }

    @Test
    fun isolatedBayerSpikeIsCalmedAndAStarCoreIsKept() {
        val width = 16
        val height = 16
        val mean = FloatArray(width * height) { 10f }
        mean[8 * width + 8] = 40f
        mean[4 * width + 4] = 80f
        mean[4 * width + 6] = 62f
        mean[4 * width + 2] = 48f
        mean[2 * width + 4] = 55f
        mean[6 * width + 4] = 70f
        calmIsolatedBayerSpikes(mean, width, height)
        assertEquals(10f, mean[8 * width + 8], 0.01f)
        assertEquals(80f, mean[4 * width + 4], 0.01f)
    }

    @Test
    fun brightSkyKeepsAModestJumpThatDarkSkyWouldCalm() {
        val width = 16
        val height = 16
        val darkSky = FloatArray(width * height) { 8f }
        darkSky[8 * width + 8] = 22f
        calmIsolatedBayerSpikes(darkSky, width, height)
        assertEquals(8f, darkSky[8 * width + 8], 0.01f)

        val brightSky = FloatArray(width * height) { 80f }
        brightSky[8 * width + 8] = 94f
        calmIsolatedBayerSpikes(brightSky, width, height)
        assertEquals(94f, brightSky[8 * width + 8], 0.01f)
    }

    @Test
    fun starPositionSkipLeavesASpikeOnADetectedStar() {
        val width = 16
        val height = 16
        val mean = FloatArray(width * height) { 10f }
        mean[8 * width + 8] = 40f
        calmIsolatedBayerSpikes(
            mean,
            width,
            height,
            stars = listOf(Star(8f, 8f, 40)),
        )
        assertEquals(40f, mean[8 * width + 8], 0.01f)
    }

    @Test
    fun packedDarkKeepsSixteenthCountPrecision() {
        val packed = packDark(floatArrayOf(64.0f, 64.04f, 64.06f, 1023f))
        assertEquals(64.0f, darkSample(packed, 0), 0.001f)
        assertEquals(64.0625f, darkSample(packed, 1), 0.001f)
        assertEquals(64.0625f, darkSample(packed, 2), 0.001f)
        assertEquals(1023f, darkSample(packed, 3), 0.001f)
    }

    @Test
    fun unsignedSampleAboveTheSignedShortRangeStaysPositive() {
        val stack = RunningStack(1, 1)
        assertTrue(stack.add(shortArrayOf(-1), dark = null, align = false).integrated)
        assertEquals(65535f, stack.mean[0], 0.001f)
    }

    @Test
    fun runningMeanSubtractsTheDarkAndKeepsTheSignedResult() {
        val stack = RunningStack(2, 2)
        val dark = packDark(floatArrayOf(40f, 40f, 40f, 40f))
        repeat(3) {
            val added = stack.add(shortArrayOf(100, 100, 10, 100), dark, align = false)
            assertTrue(added.integrated)
        }
        assertEquals(3, stack.integrated)
        assertEquals(60f, stack.mean[0], 0.001f)
        assertEquals(-30f, stack.mean[2], 0.001f)
        assertEquals(3, stack.samplesAt(0))
    }

    @Test
    fun aHotDarkPixelIsLeftOutOfTheMean() {
        val width = 8
        val height = 8
        val darkFloat = FloatArray(width * height) { 10f }
        darkFloat[3 * width + 3] = 80f
        val dark = packDark(darkFloat)
        val frame = ShortArray(width * height) { 20 }
        frame[3 * width + 3] = 200
        val stack = RunningStack(width, height)
        assertTrue(stack.add(frame, dark, align = false).integrated)
        assertEquals(0, stack.samplesAt(3 * width + 3))
        assertEquals(10f, stack.mean[3 * width + 4], 0.01f)
        stack.releaseWorkingBuffers()
        assertEquals(10f, stack.mean[3 * width + 4], 0.01f)
    }

    @Test
    fun shiftedFrameLandsOnTheReferenceStars() {
        val first = field(64, 64, listOf(8 to 8, 24 to 8, 8 to 24, 40 to 40))
        val second = field(64, 64, listOf(16 to 8, 32 to 8, 16 to 24, 48 to 40))
        val stack = RunningStack(64, 64)
        assertTrue(stack.add(first, dark = null, align = true).integrated)
        val added = stack.add(second, dark = null, align = true)
        assertTrue(added.integrated)
        assertEquals(8, added.shiftX)
        assertEquals(0, added.shiftY)
        assertTrue(stack.mean[8 * 64 + 8] > 100f)
    }

    @Test
    fun aSmallSkyTurnIsMeasuredAndStackedBackToAPoint() {
        val origin = listOf(16 to 16, 96 to 20, 24 to 100, 104 to 96, 64 to 60)
        val angle = Math.toRadians(1.4).toFloat()
        val turned = origin.map { (x, y) ->
            val dx = x - 64f
            val dy = y - 64f
            val rx = kotlin.math.cos(angle) * dx - kotlin.math.sin(angle) * dy + 64f
            val ry = kotlin.math.sin(angle) * dx + kotlin.math.cos(angle) * dy + 64f
            rx to ry
        }
        val reference = origin.map { Star(it.first.toFloat(), it.second.toFloat(), 1) }
        val current = turned.map { Star(it.first, it.second, 1) }
        val measured = rotationStep(reference, current, 0f, 0f)
        assertEquals(angle, measured, 0.01f)

        val stack = RunningStack(128, 128)
        assertTrue(stack.add(blobField(128, 128, origin.map { it.first.toFloat() to it.second.toFloat() }), null, true).integrated)
        val added = stack.add(blobField(128, 128, turned), null, true)
        assertTrue(added.integrated)
        assertTrue("corner star ${stack.mean[16 * 128 + 16]}", stack.mean[16 * 128 + 16] > 400f)
        assertTrue("turned copy should land back on the first star", stack.mean[16 * 128 + 16] > stack.mean[20 * 128 + 16])
    }

    @Test
    fun aShortShutterStacksWithTranslationOnly() {
        assertTrue(applyFieldRotation(500_000_000L))
        assertTrue(applyFieldRotation(2_000_000_000L))
        val first = field(64, 64, listOf(8 to 8, 24 to 8, 8 to 24, 40 to 40, 48 to 16))
        val second = field(64, 64, listOf(10 to 9, 26 to 9, 10 to 25, 42 to 41, 50 to 17))
        val stack = RunningStack(64, 64, applyRotation = false)
        assertTrue(stack.add(first, dark = null, align = true).integrated)
        val added = stack.add(second, dark = null, align = true)
        assertTrue(added.integrated)
        assertEquals(2, added.shiftX)
        assertEquals(1, added.shiftY)
        assertTrue(stack.mean[8 * 64 + 8] > 100f)
    }

    @Test
    fun aLongSkyTurnStaysAPointAcrossManyFrames() {
        val origin = listOf(16f to 16f, 48f to 18f, 20f to 46f, 50f to 50f, 34f to 32f)
        val stack = RunningStack(64, 64, applyRotation = true)
        assertTrue(stack.add(blobField(64, 64, origin), dark = null, align = true).integrated)
        for (frame in 1..36) {
            val angle = Math.toRadians(frame * 0.18).toFloat()
            val moved = origin.map { (x, y) ->
                val dx = x - 32f
                val dy = y - 32f
                val rx = kotlin.math.cos(angle) * dx - kotlin.math.sin(angle) * dy + 32f + frame * 0.08f
                val ry = kotlin.math.sin(angle) * dx + kotlin.math.cos(angle) * dy + 32f + frame * 0.05f
                rx to ry
            }
            assertTrue(stack.add(blobField(64, 64, moved), dark = null, align = true).integrated)
        }
        val star = 16 * 64 + 16
        val trailed = 22 * 64 + 22
        assertTrue("star ${stack.mean[star]}", stack.mean[star] > 700f)
        assertTrue("trail ${stack.mean[trailed]} vs star ${stack.mean[star]}", stack.mean[star] > stack.mean[trailed] + 300f)
    }

    @Test
    fun aSlowSiderealDriftStaysAPointAcrossManyShortFrames() {
        val origin = listOf(16f to 16f, 48f to 18f, 20f to 46f, 50f to 50f, 34f to 32f)
        val stack = RunningStack(64, 64, applyRotation = false)
        assertTrue(stack.add(blobField(64, 64, origin), dark = null, align = true).integrated)
        for (frame in 1..24) {
            val moved = origin.map { (x, y) -> x + frame * 0.25f to y + frame * 0.15f }
            assertTrue(stack.add(blobField(64, 64, moved), dark = null, align = true).integrated)
        }
        val star = 16 * 64 + 16
        val trailed = 22 * 64 + 22
        assertTrue("star ${stack.mean[star]}", stack.mean[star] > 800f)
        assertTrue("trail ${stack.mean[trailed]} vs star ${stack.mean[star]}", stack.mean[star] > stack.mean[trailed] + 400f)
    }

    @Test
    fun aTwoPixelStarDriftIsAligned() {
        val first = field(64, 64, listOf(8 to 8, 24 to 8, 8 to 24, 40 to 40, 48 to 16))
        val second = field(64, 64, listOf(10 to 9, 26 to 9, 10 to 25, 42 to 41, 50 to 17))
        val stack = RunningStack(64, 64)
        assertTrue(stack.add(first, dark = null, align = true).integrated)
        val added = stack.add(second, dark = null, align = true)
        assertTrue(added.integrated)
        assertEquals(2, added.shiftX)
        assertEquals(1, added.shiftY)
        assertTrue(stack.mean[8 * 64 + 8] > 100f)
    }

    @Test
    fun inconsistentShiftIsLeftOutOfTheStack() {
        val shift = translation(
            reference = listOf(Star(0f, 0f, 1), Star(10f, 0f, 1), Star(0f, 10f, 1), Star(30f, 30f, 1)),
            current = listOf(Star(1f, 0f, 1), Star(80f, 0f, 1), Star(0f, 90f, 1), Star(40f, 70f, 1)),
            maxShiftPx = 100,
        )
        assertNull(shift)
    }

    @Test
    fun threeAgreeingStarsStillGiveAShift() {
        val shift = translation(
            reference = listOf(Star(8f, 8f, 1), Star(24f, 10f, 1), Star(12f, 28f, 1)),
            current = listOf(Star(11f, 9f, 1), Star(27f, 11f, 1), Star(15f, 29f, 1)),
            maxShiftPx = 40,
        )
        assertEquals(3f, shift!!.first, 0.01f)
        assertEquals(1f, shift.second, 0.01f)
    }

    @Test
    fun aShortFaintFrameWithThreeStarsStaysAligned() {
        val first = field(64, 64, listOf(8 to 8, 24 to 8, 8 to 24))
        val second = field(64, 64, listOf(12 to 10, 28 to 10, 12 to 26))
        val stack = RunningStack(64, 64)
        assertTrue(stack.add(first, dark = null, align = true).integrated)
        val added = stack.add(second, dark = null, align = true)
        assertTrue(added.integrated)
        assertEquals(4, added.shiftX)
        assertEquals(2, added.shiftY)
        assertTrue(stack.mean[8 * 64 + 8] > 100f)
        assertEquals(0, stack.heldFrames)
    }

    @Test
    fun aBrightDiskDoesNotHideFainterStars() {
        val width = 128
        val height = 128
        val samples = ShortArray(width * height) { 36 }
        for (y in 8..40) {
            for (x in 8..40) {
                val dx = x - 24
                val dy = y - 24
                if (dx * dx + dy * dy <= 16 * 16) samples[y * width + x] = 900
            }
        }
        val stars = listOf(70 to 20, 96 to 28, 40 to 78, 88 to 84, 110 to 70, 64 to 108)
        for ((x, y) in stars) {
            for (dy in -1..1) {
                for (dx in -1..1) {
                    samples[(y + dy) * width + (x + dx)] = 160
                }
            }
            samples[y * width + x] = 220
        }
        val found = detectStars(samples, width, height)
        assertTrue("found ${found.size}", found.size >= 4)
        assertTrue(found.any { hypot((it.x - 70).toDouble(), (it.y - 20).toDouble()) < 4.0 })
        assertTrue(found.none { it.x < 44f && it.y < 44f })
    }

    @Test
    fun aNoisyFieldWithoutStarsStillStacks() {
        val noise = ShortArray(64 * 64) { index -> (18 + index % 7).toShort() }
        val stack = RunningStack(64, 64)
        assertTrue(stack.add(noise, dark = null, align = true).integrated)
        assertTrue(stack.add(noise, dark = null, align = true).integrated)
        assertEquals(2, stack.integrated)
    }

    @Test
    fun aMeteorAcrossSeveralFramesIsKeptThenTheStackLocksAgain() {
        val stack = RunningStack(64, 64, maxUnalignedFrames = 3)
        assertTrue(stack.add(field(64, 64, listOf(8 to 8, 24 to 8, 8 to 24, 40 to 40)), null, true).integrated)
        val moved = stack.add(field(64, 64, listOf(16 to 8, 32 to 8, 16 to 24, 48 to 40)), null, true)
        assertTrue(moved.integrated)
        assertEquals(8, moved.shiftX)
        val noise = ShortArray(64 * 64) { 20 }
        repeat(3) { index ->
            val kept = stack.add(noise, null, true)
            assertTrue("frame $index", kept.integrated)
            assertEquals(8 + 8 * (index + 1), kept.shiftX)
        }
        assertFalse(stack.add(noise, null, true).integrated)
        val again = stack.add(field(64, 64, listOf(20 to 12, 36 to 12, 20 to 28, 52 to 44)), null, true)
        assertTrue(again.integrated)
        assertEquals(12, again.shiftX)
        assertEquals(4, again.shiftY)
        assertEquals(6, stack.integrated)
        assertEquals(1, stack.motionEvents)
        assertEquals(4, stack.heldFrames)
        assertTrue(stack.mean[8 * 64 + 8] > 100f)
    }

    @Test
    fun aCoveredDarkScoresHigherThanALeakedOrRimLitDark() {
        val covered = FloatArray(64 * 64) { 66f }
        val leaked = FloatArray(64 * 64) { 140f }
        val rim = FloatArray(64 * 64) { index ->
            val x = index % 64
            val y = index / 64
            if (x < 6 || y < 6 || x >= 58 || y >= 58) 110f else 66f
        }
        val good = com.meteorcam.session.stack.measureDarkQuality(covered, 64f, 64, 64)
        val bad = com.meteorcam.session.stack.measureDarkQuality(leaked, 64f, 64, 64)
        val edge = com.meteorcam.session.stack.measureDarkQuality(rim, 64f, 64, 64)
        assertTrue(good.score >= 85)
        assertTrue(bad.score < 40)
        assertTrue(edge.score < good.score)
        assertTrue(com.meteorcam.session.stack.darkLooksCovered(covered, 64f))
        assertFalse(com.meteorcam.session.stack.darkLooksCovered(leaked, 64f))
    }

    @Test
    fun shortShutterKeepsEnoughFramesForAMultiFrameMeteor() {
        assertEquals(30, com.meteorcam.session.stack.unalignedKeepFrames(500_000_000L))
        assertEquals(15, com.meteorcam.session.stack.unalignedKeepFrames(1_000_000_000L))
        assertEquals(60, com.meteorcam.session.stack.unalignedKeepFrames(100_000_000L))
    }

    @Test
    fun astroGradeFlattensVignettingLiftsTheSkyAndKeepsAStarBright() {
        val width = 192
        val height = 144
        val red = FloatArray(width * height)
        val green = FloatArray(width * height)
        val blue = FloatArray(width * height)
        val random = java.util.Random(3)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val dx = (x - width / 2f) / (width / 2f)
                val dy = (y - height / 2f) / (height / 2f)
                val vignette = 1f - 0.5f * (dx * dx + dy * dy)
                val i = y * width + x
                red[i] = 10f * vignette + random.nextGaussian().toFloat() * 0.6f
                green[i] = 14f * vignette + random.nextGaussian().toFloat() * 0.6f
                blue[i] = 6f * vignette + random.nextGaussian().toFloat() * 0.6f
            }
        }
        val star = 40 * width + 50
        red[star] += 500f
        green[star] += 500f
        blue[star] += 500f
        val pixels = com.meteorcam.session.stack.astroGrade(red, green, blue, width, height)
        fun luma(i: Int) = ((pixels[i] shr 16 and 0xFF) + (pixels[i] shr 8 and 0xFF) + (pixels[i] and 0xFF)) / 3
        fun patch(cx: Int, cy: Int) = (-10..10).sumOf { dy -> (-10..10).sumOf { dx -> luma((cy + dy) * width + cx + dx) } } / 441
        val center = patch(96, 72)
        val corner = patch(20, 20)
        assertTrue("center $center", center in 12..70)
        assertTrue("corner $corner vs center $center", kotlin.math.abs(center - corner) < 14)
        assertTrue("star ${luma(star)}", luma(star) > 150)
        assertEquals(64f, blackLevelOf("BlackLevelPattern([64, 64, 64, 64])"), 0.1f)
    }

    @Test
    fun astroGradeCalmsCloudColourSpecklesAndKeepsAStarSharp() {
        val width = 192
        val height = 144
        val red = FloatArray(width * height)
        val green = FloatArray(width * height)
        val blue = FloatArray(width * height)
        val random = java.util.Random(11)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                val cloud = if (x > 110 && y < 70) 28f else 0f
                red[i] = 12f + cloud + random.nextGaussian().toFloat() * 2.4f
                green[i] = 14f + cloud + random.nextGaussian().toFloat() * 2.4f
                blue[i] = 11f + cloud + random.nextGaussian().toFloat() * 2.4f
            }
        }
        val star = 100 * width + 40
        red[star] += 420f
        green[star] += 420f
        blue[star] += 420f
        val pixels = com.meteorcam.session.stack.astroGrade(red, green, blue, width, height)
        fun luma(i: Int) = ((pixels[i] shr 16 and 0xFF) + (pixels[i] shr 8 and 0xFF) + (pixels[i] and 0xFF)) / 3
        fun chroma(i: Int): Int {
            val r = pixels[i] shr 16 and 0xFF
            val g = pixels[i] shr 8 and 0xFF
            val b = pixels[i] and 0xFF
            return maxOf(r, g, b) - minOf(r, g, b)
        }
        var cloudChroma = 0
        var cloudCount = 0
        for (y in 8 until 60) {
            for (x in 120 until 180) {
                cloudChroma += chroma(y * width + x)
                cloudCount += 1
            }
        }
        val meanCloudChroma = cloudChroma / cloudCount
        assertTrue("star ${luma(star)}", luma(star) > 150)
        assertTrue("cloud chroma $meanCloudChroma", meanCloudChroma < 18)
        assertTrue("star stayed a peak ${luma(star)} vs ${luma(star + 1)}", luma(star) > luma(star + 1) + 20)
    }

    @Test
    fun astroGradeCalmsOnePixelColourSpikesAndKeepsAStarCore() {
        val width = 192
        val height = 144
        val red = FloatArray(width * height)
        val green = FloatArray(width * height)
        val blue = FloatArray(width * height)
        val random = java.util.Random(19)
        for (i in red.indices) {
            red[i] = 12f + random.nextGaussian().toFloat() * 1.2f
            green[i] = 14f + random.nextGaussian().toFloat() * 1.2f
            blue[i] = 11f + random.nextGaussian().toFloat() * 1.2f
        }
        val spike = 40 * width + 40
        red[spike] += 28f
        val star = 100 * width + 80
        for (dy in -1..1) {
            for (dx in -1..1) {
                val i = (100 + dy) * width + (80 + dx)
                red[i] += 380f
                green[i] += 380f
                blue[i] += 380f
            }
        }
        val pixels = com.meteorcam.session.stack.astroGrade(red, green, blue, width, height)
        fun luma(i: Int) = ((pixels[i] shr 16 and 0xFF) + (pixels[i] shr 8 and 0xFF) + (pixels[i] and 0xFF)) / 3
        fun chroma(i: Int): Int {
            val r = pixels[i] shr 16 and 0xFF
            val g = pixels[i] shr 8 and 0xFF
            val b = pixels[i] and 0xFF
            return maxOf(r, g, b) - minOf(r, g, b)
        }
        var skyChroma = 0
        var skyCount = 0
        for (y in 8 until 30) {
            for (x in 8 until 30) {
                skyChroma += chroma(y * width + x)
                skyCount += 1
            }
        }
        val meanSkyChroma = skyChroma / skyCount
        assertTrue("spike chroma ${chroma(spike)} vs sky $meanSkyChroma", chroma(spike) < meanSkyChroma + 10)
        assertTrue("star ${luma(star)}", luma(star) > 150)
        assertTrue("star stayed a peak ${luma(star)} vs ${luma(star + 3)}", luma(star) > luma(star + 3) + 20)
    }

    @Test
    fun newerMatchingDarkWinsOverAnOlderOne() {
        val older = DarkRecord("old", "0", 1_000_000_000L, 800, 16, 16, 30, 1_000L)
        val newer = DarkRecord("new", "0", 1_000_000_000L, 800, 16, 16, 8, 5_000L)
        assertEquals(newer, selectDark(listOf(older, newer), "0", 1_000_000_000L, 800, 16, 16))
    }

    @Test
    fun cropRectIsCenteredAndEvenAligned() {
        val rect = com.meteorcam.session.stack.cropRectFor(4032, 3024, 2)!!
        assertEquals(com.meteorcam.session.stack.CropRect(1008, 756, 2016, 1512), rect)
        val odd = com.meteorcam.session.stack.cropRectFor(101, 75, 2)!!
        assertTrue(odd.x % 2 == 0 && odd.y % 2 == 0 && odd.width % 2 == 0 && odd.height % 2 == 0)
        assertNull(com.meteorcam.session.stack.cropRectFor(100, 100, 1))
    }

    @Test
    fun zoomLensFallsBackToCroppedFullFrameDark() {
        val full = DarkRecord("full", "0", 1_000_000_000L, 800, 32, 32, 10, 0)
        val exact = DarkRecord("zoom", "0#x2", 1_000_000_000L, 800, 16, 16, 10, 0)
        val fallback = com.meteorcam.session.stack.resolveDark(listOf(full), "0#x2", 2, "0", 32, 32, 1_000_000_000L, 800)!!
        assertEquals(full, fallback.record)
        assertEquals(com.meteorcam.session.stack.CropRect(8, 8, 16, 16), fallback.crop)
        val preferred = com.meteorcam.session.stack.resolveDark(listOf(full, exact), "0#x2", 2, "0", 32, 32, 1_000_000_000L, 800)!!
        assertEquals(exact, preferred.record)
        assertNull(com.meteorcam.session.stack.resolveDark(listOf(full), "0#3", 1, null, 32, 32, 1_000_000_000L, 800))
    }

    @Test
    fun darkFromAnotherExposureIsNotSelected() {
        val master = DarkRecord("d", "0", 1_000_000_000L, 800, 16, 16, 10, 0)
        assertEquals(master, selectDark(listOf(master), "0", 999_962_000L, 799, 16, 16))
        assertNull(selectDark(listOf(master), "0", 2_000_000_000L, 800, 16, 16))
        assertNull(selectDark(listOf(master), "1", 1_000_000_000L, 800, 16, 16))
    }

    @Test
    fun selectKthMatchesAFullSort() {
        val samples = listOf(
            intArrayOf(3, 1, 2, 2, 5),
            intArrayOf(5, 5, 5, 5),
            intArrayOf(1, 2, 3, 4),
            intArrayOf(9, 8, 7, 6, 5, 4, 3),
            intArrayOf(0),
            IntArray(64) { index -> (index * 17) % 11 },
        )
        for (values in samples) {
            val sorted = values.sorted()
            for (k in values.indices) {
                assertEquals(sorted[k], selectKth(values.copyOf(), k))
            }
        }
    }

    @Test
    fun benchmarkFieldAlignsOntoItself() {
        val field = benchmarkField(96, 96)
        val stack = RunningStack(96, 96)
        assertTrue(stack.add(field, dark = null, align = true).integrated)
        val next = stack.add(field, dark = null, align = true)
        assertTrue(next.integrated)
        assertEquals(0, next.shiftX)
        assertEquals(0, next.shiftY)
    }

    @Test
    fun aCoveredDarkStaysNearTheBlackLevel() {
        val covered = FloatArray(64) { 66f + (it % 3) }
        val leaked = FloatArray(64) { 120f }
        assertTrue(com.meteorcam.session.stack.darkLooksCovered(covered, 64f))
        assertFalse(com.meteorcam.session.stack.darkLooksCovered(leaked, 64f))
    }

    @Test
    fun aLargeRawQueueIsShortenedToFitTheHeap() {
        val rawBytes = 4032L * 3024L * 2L
        val reserved = 380L * 1024L * 1024L
        val heap = 512L * 1024L * 1024L
        assertEquals(2, com.meteorcam.session.stack.safeBufferFrames(6, rawBytes, reserved, heap))
        assertEquals(3, com.meteorcam.session.stack.safeBufferFrames(3, 1024L, 0L, heap))
    }

    @Test
    fun fullBufferRejectsTheNextFrame() {
        val buffer = RawFrameBuffer(2)
        assertTrue(buffer.offer(shortArrayOf(1)))
        assertTrue(buffer.offer(shortArrayOf(2)))
        assertFalse(buffer.offer(shortArrayOf(3)))
        assertEquals(2, buffer.depth())
        assertEquals(1, buffer.poll(10)!![0].toInt())
        assertTrue(buffer.offer(shortArrayOf(4)))
    }

    @Test
    fun floatFileRoundTrips() {
        val out = ByteArrayOutputStream()
        val dng = ByteArrayOutputStream()
        com.meteorcam.session.stack.writeBayerDng(
            output = dng,
            samples = floatArrayOf(64f, 80f, 90f, 70f),
            width = 2,
            height = 2,
            cfa = "RGGB",
            blackLevel = 64f,
            whiteLevel = 1023,
            cameraModel = "0",
            description = "MeteorCam master dark Dark_2026_12_23_005",
        )
        val bytes = dng.toByteArray()
        assertEquals('I'.code.toByte(), bytes[0])
        assertEquals('I'.code.toByte(), bytes[1])
        assertTrue(bytes.size > 8 + 2 * 2 * 2)
        assertTrue(dngHasTag(bytes, 274))
        assertTrue(dngHasTag(bytes, 50728))
        val wide = ByteArrayOutputStream()
        com.meteorcam.session.stack.writeBayerDng(
            output = wide,
            samples = FloatArray(64 * 48) { 80f },
            width = 64,
            height = 48,
            cfa = "RGGB",
            blackLevel = 64f,
            whiteLevel = 1023,
            cameraModel = "0",
            description = "MeteorCam master dark Dark_2026_12_23_005",
        )
        assertTrue(wide.size() > 64 * 48 * 2)
        writeFloatSamples(out, floatArrayOf(1.5f, -2f, 1023f))
        val read = readFloatSamples(out.toByteArray(), 3)
        assertEquals(1.5f, read!![0], 0.001f)
        assertEquals(-2f, read[1], 0.001f)
        assertEquals(1023f, read[2], 0.001f)
    }

    private fun dngHasTag(bytes: ByteArray, tag: Int): Boolean {
        val ifd = (bytes[4].toInt() and 0xFF) or
            ((bytes[5].toInt() and 0xFF) shl 8) or
            ((bytes[6].toInt() and 0xFF) shl 16) or
            ((bytes[7].toInt() and 0xFF) shl 24)
        val count = (bytes[ifd].toInt() and 0xFF) or ((bytes[ifd + 1].toInt() and 0xFF) shl 8)
        for (index in 0 until count) {
            val offset = ifd + 2 + index * 12
            val id = (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
            if (id == tag) return true
        }
        return false
    }

    private fun field(width: Int, height: Int, stars: List<Pair<Int, Int>>): ShortArray {
        val samples = ShortArray(width * height)
        for ((x, y) in stars) samples[y * width + x] = 4000
        return samples
    }

    private fun blobField(width: Int, height: Int, stars: List<Pair<Float, Float>>): ShortArray {
        val samples = ShortArray(width * height) { 20 }
        for ((cx, cy) in stars) {
            val x0 = cx.toInt()
            val y0 = cy.toInt()
            for (y in (y0 - 2)..(y0 + 2)) {
                for (x in (x0 - 2)..(x0 + 2)) {
                    if (x !in 0 until width || y !in 0 until height) continue
                    val dx = x - cx
                    val dy = y - cy
                    val value = (20 + 3500 * kotlin.math.exp((-0.5f * (dx * dx + dy * dy)).toDouble())).toInt()
                    val index = y * width + x
                    if (value > samples[index]) samples[index] = value.toShort()
                }
            }
        }
        return samples
    }
}
