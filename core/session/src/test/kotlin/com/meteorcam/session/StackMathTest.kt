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
    fun threeSpreadStarsCanMeasureASkyTurn() {
        val reference = listOf(
            Star(16f, 16f, 1),
            Star(110f, 20f, 1),
            Star(24f, 108f, 1),
        )
        val angle = Math.toRadians(1.2).toFloat()
        val current = reference.map { star ->
            val dx = star.x - 64f
            val dy = star.y - 64f
            Star(
                kotlin.math.cos(angle) * dx - kotlin.math.sin(angle) * dy + 64f,
                kotlin.math.sin(angle) * dx + kotlin.math.cos(angle) * dy + 64f,
                1,
            )
        }
        val measured = rotationStep(reference, current, 0f, 0f)
        assertEquals(angle, measured, 0.02f)
    }

    @Test
    fun aShortShutterStacksWithTranslationOnly() {
        assertTrue(applyFieldRotation(500_000_000L))
        assertTrue(applyFieldRotation(2_000_000_000L))
        assertTrue(com.meteorcam.session.stack.nearestSkyTurn(500_000_000L))
        assertTrue(!com.meteorcam.session.stack.nearestSkyTurn(4_000_000_000L))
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
    fun spreadStarLockKeepsAnEdgePeak() {
        val peaks = (0 until 40).map { index ->
            Star(40f + index, 40f, 100 - index)
        } + Star(1200f, 900f, 20)
        val kept = com.meteorcam.session.stack.keepSpreadStars(peaks, 1280, 960, 24)
        assertTrue(kept.any { it.x == 1200f && it.y == 900f })
        assertTrue(kept.size <= 24)
    }

    @Test
    fun aBayerSkyTurnStaysAPointOnTheEdge() {
        val width = 1280
        val height = 960
        val origin = listOf(
            80 to 72, 1180 to 88, 88 to 880, 1172 to 860,
            640 to 480, 300 to 240, 980 to 700, 200 to 500, 1000 to 300,
        )
        val stack = RunningStack(width, height, applyRotation = true)
        fun frame(angle: Float, shiftX: Float, shiftY: Float): ShortArray {
            val samples = ShortArray(width * height) { 64 }
            for ((x, y) in origin) {
                val dx = x - 640f
                val dy = y - 480f
                val cx = kotlin.math.cos(angle) * dx - kotlin.math.sin(angle) * dy + 640f + shiftX
                val cy = kotlin.math.sin(angle) * dx + kotlin.math.cos(angle) * dy + 480f + shiftY
                val x0 = cx.toInt() and 1.inv()
                val y0 = cy.toInt() and 1.inv()
                for (yy in (y0 - 2)..(y0 + 3)) {
                    for (xx in (x0 - 2)..(x0 + 3)) {
                        if (xx !in 0 until width || yy !in 0 until height) continue
                        val ddx = xx - cx
                        val ddy = yy - cy
                        val value = (64 + 180 * kotlin.math.exp((-0.35f * (ddx * ddx + ddy * ddy)).toDouble())).toInt()
                        val index = yy * width + xx
                        if (value > (samples[index].toInt() and 0xFFFF)) samples[index] = value.toShort()
                    }
                }
            }
            return samples
        }
        assertTrue(stack.add(frame(0f, 0f, 0f), dark = null, align = true).integrated)
        for (step in 1..160) {
            val angle = Math.toRadians(step * 0.28 / 160.0).toFloat()
            assertTrue(stack.add(frame(angle, step * 0.04f, step * 0.025f), dark = null, align = true).integrated)
        }
        val star = 72 * width + 80
        val trail = 80 * width + 90
        assertTrue("integrated ${stack.integrated}", stack.integrated >= 150)
        assertTrue("edge star ${stack.mean[star]}", stack.mean[star] > 90f)
        assertTrue("trail ${stack.mean[trail]} vs star ${stack.mean[star]}", stack.mean[star] > stack.mean[trail] + 20f)
        assertEquals(Math.toRadians(0.28).toFloat(), stack.skyTurnRadians, Math.toRadians(0.08).toFloat())
    }

    @Test
    fun aPhoneSizedSkyTurnStaysAPointOnTheEdge() {
        val width = 1280
        val height = 960
        val origin = listOf(
            80f to 70f, 1180f to 90f, 90f to 880f, 1170f to 860f,
            640f to 480f, 300f to 240f, 980f to 700f, 200f to 500f, 1000f to 300f,
        )
        val stack = RunningStack(width, height, applyRotation = true)
        fun frame(angle: Float, shiftX: Float, shiftY: Float): ShortArray {
            val samples = ShortArray(width * height) { 18 }
            for ((x, y) in origin) {
                val dx = x - 640f
                val dy = y - 480f
                val cx = kotlin.math.cos(angle) * dx - kotlin.math.sin(angle) * dy + 640f + shiftX
                val cy = kotlin.math.sin(angle) * dx + kotlin.math.cos(angle) * dy + 480f + shiftY
                val x0 = cx.toInt()
                val y0 = cy.toInt()
                for (yy in (y0 - 2)..(y0 + 2)) {
                    for (xx in (x0 - 2)..(x0 + 2)) {
                        if (xx !in 0 until width || yy !in 0 until height) continue
                        val ddx = xx - cx
                        val ddy = yy - cy
                        val value = (18 + 140 * kotlin.math.exp((-0.5f * (ddx * ddx + ddy * ddy)).toDouble())).toInt()
                        val index = yy * width + xx
                        if (value > samples[index]) samples[index] = value.toShort()
                    }
                }
            }
            return samples
        }
        assertTrue(stack.add(frame(0f, 0f, 0f), dark = null, align = true).integrated)
        for (step in 1..160) {
            val angle = Math.toRadians(step * 0.28 / 160.0).toFloat()
            assertTrue(stack.add(frame(angle, step * 0.04f, step * 0.025f), dark = null, align = true).integrated)
        }
        val star = 70 * width + 80
        val trail = 78 * width + 90
        assertTrue("integrated ${stack.integrated}", stack.integrated >= 150)
        assertTrue("edge star ${stack.mean[star]}", stack.mean[star] > 50f)
        assertTrue("trail ${stack.mean[trail]} vs star ${stack.mean[star]}", stack.mean[star] > stack.mean[trail] + 20f)
        assertTrue("resampled ${stack.rotatedFrames} of ${stack.integrated}", stack.rotatedFrames > stack.integrated / 2)
        assertEquals(Math.toRadians(0.28).toFloat(), stack.skyTurnRadians, Math.toRadians(0.08).toFloat())
    }

    @Test
    fun aShortShutterSkyTurnStaysAPointOnTheEdge() {
        val width = 1280
        val height = 960
        val origin = listOf(
            80f to 70f, 1180f to 90f, 90f to 880f, 1170f to 860f,
            640f to 480f, 300f to 240f, 980f to 700f, 200f to 500f, 1000f to 300f,
        )
        val stack = RunningStack(width, height, applyRotation = true, nearestTurn = true)
        fun frame(angle: Float, shiftX: Float, shiftY: Float): ShortArray {
            val samples = ShortArray(width * height) { 18 }
            for ((x, y) in origin) {
                val dx = x - 640f
                val dy = y - 480f
                val cx = kotlin.math.cos(angle) * dx - kotlin.math.sin(angle) * dy + 640f + shiftX
                val cy = kotlin.math.sin(angle) * dx + kotlin.math.cos(angle) * dy + 480f + shiftY
                val x0 = cx.toInt()
                val y0 = cy.toInt()
                for (yy in (y0 - 2)..(y0 + 2)) {
                    for (xx in (x0 - 2)..(x0 + 2)) {
                        if (xx !in 0 until width || yy !in 0 until height) continue
                        val ddx = xx - cx
                        val ddy = yy - cy
                        val value = (18 + 140 * kotlin.math.exp((-0.5f * (ddx * ddx + ddy * ddy)).toDouble())).toInt()
                        val index = yy * width + xx
                        if (value > samples[index]) samples[index] = value.toShort()
                    }
                }
            }
            return samples
        }
        assertTrue(stack.add(frame(0f, 0f, 0f), dark = null, align = true).integrated)
        for (step in 1..160) {
            val angle = Math.toRadians(step * 0.28 / 160.0).toFloat()
            assertTrue(stack.add(frame(angle, step * 0.04f, step * 0.025f), dark = null, align = true).integrated)
        }
        val star = 70 * width + 80
        val trail = 78 * width + 90
        assertTrue("integrated ${stack.integrated}", stack.integrated >= 150)
        assertTrue("edge star ${stack.mean[star]}", stack.mean[star] > 50f)
        assertTrue("trail ${stack.mean[trail]} vs star ${stack.mean[star]}", stack.mean[star] > stack.mean[trail] + 20f)
        assertTrue("resampled ${stack.rotatedFrames} of ${stack.integrated}", stack.rotatedFrames > stack.integrated / 2)
        assertEquals(Math.toRadians(0.28).toFloat(), stack.skyTurnRadians, Math.toRadians(0.08).toFloat())
    }

    @Test
    fun aFaintLongSkyTurnStaysAPointOnTheEdge() {
        val width = 320
        val height = 240
        val origin = listOf(28f to 26f, 290f to 30f, 34f to 210f, 286f to 206f, 160f to 118f, 80f to 70f, 230f to 170f)
        val stack = RunningStack(width, height, applyRotation = true)
        fun frame(angle: Float, shiftX: Float, shiftY: Float): ShortArray {
            val samples = ShortArray(width * height) { 18 }
            val moved = origin.map { (x, y) ->
                val dx = x - 160f
                val dy = y - 120f
                val rx = kotlin.math.cos(angle) * dx - kotlin.math.sin(angle) * dy + 160f + shiftX
                val ry = kotlin.math.sin(angle) * dx + kotlin.math.cos(angle) * dy + 120f + shiftY
                rx to ry
            }
            for ((cx, cy) in moved) {
                val x0 = cx.toInt()
                val y0 = cy.toInt()
                for (y in (y0 - 2)..(y0 + 2)) {
                    for (x in (x0 - 2)..(x0 + 2)) {
                        if (x !in 0 until width || y !in 0 until height) continue
                        val dx = x - cx
                        val dy = y - cy
                        val value = (18 + 90 * kotlin.math.exp((-0.5f * (dx * dx + dy * dy)).toDouble())).toInt()
                        val index = y * width + x
                        if (value > samples[index]) samples[index] = value.toShort()
                    }
                }
            }
            return samples
        }
        assertTrue(stack.add(frame(0f, 0f, 0f), dark = null, align = true).integrated)
        for (step in 1..180) {
            val angle = Math.toRadians(step * 0.28 / 180.0).toFloat()
            assertTrue(stack.add(frame(angle, step * 0.03f, step * 0.02f), dark = null, align = true).integrated)
        }
        val star = 26 * width + 28
        val trail = 32 * width + 34
        assertTrue("integrated ${stack.integrated}", stack.integrated >= 170)
        assertTrue("edge star ${stack.mean[star]}", stack.mean[star] > 40f)
        assertTrue("trail ${stack.mean[trail]} vs star ${stack.mean[star]}", stack.mean[star] > stack.mean[trail] + 12f)
        assertTrue("sky turn ${stack.skyTurnRadians}", kotlin.math.abs(stack.skyTurnRadians) > Math.toRadians(0.15).toFloat())
    }

    @Test
    fun aSlowSkyTurnStaysAPointAcrossManyShortFrames() {
        val origin = listOf(18f to 18f, 140f to 22f, 24f to 138f, 136f to 142f, 80f to 78f)
        val stack = RunningStack(160, 160, applyRotation = true)
        assertTrue(stack.add(blobField(160, 160, origin), dark = null, align = true).integrated)
        for (frame in 1..120) {
            val angle = Math.toRadians(frame * 0.012).toFloat()
            val moved = origin.map { (x, y) ->
                val dx = x - 80f
                val dy = y - 80f
                val rx = kotlin.math.cos(angle) * dx - kotlin.math.sin(angle) * dy + 80f + frame * 0.01f
                val ry = kotlin.math.sin(angle) * dx + kotlin.math.cos(angle) * dy + 80f + frame * 0.008f
                rx to ry
            }
            assertTrue(stack.add(blobField(160, 160, moved), dark = null, align = true).integrated)
        }
        val star = 18 * 160 + 18
        val trailed = 24 * 160 + 24
        assertTrue("star ${stack.mean[star]}", stack.mean[star] > 700f)
        assertTrue("trail ${stack.mean[trailed]} vs star ${stack.mean[star]}", stack.mean[star] > stack.mean[trailed] + 300f)
        assertTrue("sky turn ${stack.skyTurnRadians}", kotlin.math.abs(stack.skyTurnRadians) > Math.toRadians(1.0).toFloat())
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
    fun aHalfPixelDriftOnALongShutterStaysOnTheStar() {
        val origin = listOf(16f to 16f, 48f to 18f, 20f to 46f, 50f to 50f, 34f to 32f)
        val stack = RunningStack(64, 64, applyRotation = false, nearestTurn = false)
        assertTrue(stack.add(blobField(64, 64, origin), dark = null, align = true).integrated)
        for (frame in 1..6) {
            val moved = origin.map { (x, y) -> x + frame * 0.45f to y + frame * 0.20f }
            assertTrue(stack.add(blobField(64, 64, moved), dark = null, align = true).integrated)
        }
        val star = 16 * 64 + 16
        val trailed = 20 * 64 + 20
        assertTrue("star ${stack.mean[star]}", stack.mean[star] > 700f)
        assertTrue("trail ${stack.mean[trailed]} vs star ${stack.mean[star]}", stack.mean[star] > stack.mean[trailed] + 250f)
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
        assertTrue(com.meteorcam.session.stack.darkLooksCovered(covered, 64f, 64, 64))
        assertFalse(com.meteorcam.session.stack.darkLooksCovered(leaked, 64f, 64, 64))
        assertFalse(com.meteorcam.session.stack.darkLooksCovered(rim, 64f, 64, 64))
    }

    @Test
    fun shortShutterKeepsEnoughFramesForAMultiFrameMeteor() {
        assertEquals(20, com.meteorcam.session.stack.unalignedKeepFrames(500_000_000L))
        assertEquals(10, com.meteorcam.session.stack.unalignedKeepFrames(1_000_000_000L))
        assertEquals(40, com.meteorcam.session.stack.unalignedKeepFrames(250_000_000L))
        assertEquals(60, com.meteorcam.session.stack.unalignedKeepFrames(100_000_000L))
    }

    @Test
    fun starWingsArePulledBackAndTheCoreStaysBright() {
        val width = 64
        val height = 48
        val red = FloatArray(width * height) { 10f }
        val green = FloatArray(width * height) { 12f }
        val blue = FloatArray(width * height) { 9f }
        val cx = 30
        val cy = 22
        fun put(x: Int, y: Int, value: Float) {
            val i = y * width + x
            red[i] = value
            green[i] = value
            blue[i] = value
        }
        put(cx, cy, 220f)
        put(cx + 1, cy, 70f)
        put(cx - 1, cy, 68f)
        put(cx, cy + 1, 66f)
        put(cx, cy - 1, 64f)
        put(cx + 2, cy, 42f)
        put(cx + 3, cy, 28f)
        put(cx + 6, cy, 36f)
        val skyBefore = red[8 * width + 8]
        com.meteorcam.session.stack.compressStarWings(red, green, blue, width, height)
        val core = green[cy * width + cx]
        val wing = green[cy * width + cx + 3]
        val near = green[cy * width + cx + 1]
        val neighbour = green[cy * width + cx + 6]
        assertTrue("core $core", core > 200f)
        assertTrue("near wing $near", near in 16f..50f)
        assertTrue("far wing $wing", wing < 22f)
        assertTrue("neighbour star $neighbour", neighbour > 30f)
        assertTrue("core stayed a peak $core vs $near", core > near + 80f)
        assertEquals(skyBefore, red[8 * width + 8], 0.01f)
    }

    @Test
    fun gradedStarSkirtStaysAtLeastAsBrightAsTheSky() {
        val width = 64
        val height = 48
        val red = FloatArray(width * height) { 10f }
        val green = FloatArray(width * height) { 12f }
        val blue = FloatArray(width * height) { 9f }
        val cx = 30
        val cy = 22
        fun put(x: Int, y: Int, value: Float) {
            val i = y * width + x
            red[i] = value
            green[i] = value
            blue[i] = value
        }
        put(cx, cy, 220f)
        put(cx + 1, cy, 70f)
        put(cx - 1, cy, 68f)
        put(cx, cy + 1, 66f)
        put(cx, cy - 1, 64f)
        put(cx + 2, cy, 42f)
        put(cx + 3, cy, 28f)
        val pixels = com.meteorcam.session.stack.astroGrade(red, green, blue, width, height)
        fun luma(i: Int) = ((pixels[i] shr 16 and 0xFF) + (pixels[i] shr 8 and 0xFF) + (pixels[i] and 0xFF)) / 3
        val sky = luma(8 * width + 8)
        val skirt = luma(cy * width + cx + 3)
        assertTrue("skirt $skirt vs sky $sky", skirt >= sky - 2)
        assertTrue("core ${luma(cy * width + cx)}", luma(cy * width + cx) > 150)
    }

    @Test
    fun starWingsStayAtLeastAsBrightAsTheLocalSky() {
        val width = 64
        val height = 48
        val red = FloatArray(width * height) { 18f }
        val green = FloatArray(width * height) { 20f }
        val blue = FloatArray(width * height) { 16f }
        val cx = 30
        val cy = 22
        fun put(x: Int, y: Int, value: Float) {
            val i = y * width + x
            red[i] = value
            green[i] = value
            blue[i] = value
        }
        put(cx, cy, 220f)
        put(cx + 1, cy, 70f)
        put(cx + 3, cy, 28f)
        com.meteorcam.session.stack.compressStarWings(red, green, blue, width, height)
        val wing = green[cy * width + cx + 3]
        assertTrue("wing $wing vs local sky 20", wing >= 19.5f)
    }

    @Test
    fun aDarkNoisePixelDoesNotPullTheStarWingBelowTheLocalSky() {
        val width = 64
        val height = 48
        val red = FloatArray(width * height) { 18f }
        val green = FloatArray(width * height) { 20f }
        val blue = FloatArray(width * height) { 16f }
        val cx = 30
        val cy = 22
        fun put(x: Int, y: Int, value: Float) {
            val i = y * width + x
            red[i] = value
            green[i] = value
            blue[i] = value
        }
        put(cx, cy, 220f)
        put(cx + 1, cy, 70f)
        put(cx + 3, cy, 28f)
        put(cx + 6, cy, 12f)
        com.meteorcam.session.stack.compressStarWings(red, green, blue, width, height)
        val wing = green[cy * width + cx + 3]
        assertTrue("wing $wing vs local sky 20", wing >= 19.5f)
        val spot = cy * width + cx + 6
        val spotLuma = 0.25f * red[spot] + 0.5f * green[spot] + 0.25f * blue[spot]
        val skyLuma = 0.25f * 18f + 0.5f * 20f + 0.25f * 16f
        assertTrue("dark spot $spotLuma vs local sky $skyLuma", spotLuma >= skyLuma - 0.2f)
    }

    @Test
    fun aSkyRingAroundAStarIsNotLiftedIntoAHalo() {
        val width = 64
        val height = 48
        val red = FloatArray(width * height) { 18f }
        val green = FloatArray(width * height) { 20f }
        val blue = FloatArray(width * height) { 16f }
        val cx = 30
        val cy = 22
        fun put(x: Int, y: Int, value: Float) {
            val i = y * width + x
            red[i] = value
            green[i] = value
            blue[i] = value
        }
        put(cx, cy, 220f)
        put(cx + 1, cy, 70f)
        put(cx + 3, cy, 28f)
        // A sky pixel a little under the median, sitting beside the star.
        put(cx + 5, cy, 18f)
        com.meteorcam.session.stack.compressStarWings(red, green, blue, width, height)
        val ring = cy * width + cx + 5
        val ringLuma = 0.25f * red[ring] + 0.5f * green[ring] + 0.25f * blue[ring]
        assertTrue("ring $ringLuma stayed near sky", ringLuma in 17.5f..20.5f)
    }

    @Test
    fun aWideStarSkirtIsPulledBackAndTheCoreStaysBright() {
        val width = 64
        val height = 48
        val red = FloatArray(width * height) { 18f }
        val green = FloatArray(width * height) { 20f }
        val blue = FloatArray(width * height) { 16f }
        val cx = 30
        val cy = 22
        fun put(x: Int, y: Int, value: Float) {
            val i = y * width + x
            red[i] = value
            green[i] = value
            blue[i] = value
        }
        put(cx, cy, 220f)
        for (dy in -4..4) {
            for (dx in -4..4) {
                val dist = kotlin.math.hypot(dx.toFloat(), dy.toFloat())
                val value = when {
                    dist < 0.5f -> 220f
                    dist < 1.5f -> 190f
                    dist < 2.5f -> 150f
                    dist < 3.5f -> 110f
                    dist < 4.5f -> 70f
                    else -> null
                }
                if (value != null) put(cx + dx, cy + dy, value)
            }
        }
        put(cx + 6, cy, 36f)
        com.meteorcam.session.stack.compressStarWings(red, green, blue, width, height)
        val core = green[cy * width + cx]
        val near = green[cy * width + cx + 1]
        val mid = green[cy * width + cx + 3]
        val far = green[cy * width + cx + 4]
        val neighbour = green[cy * width + cx + 6]
        assertTrue("core $core", core > 200f)
        assertTrue("near wing $near stayed wide", near > 150f)
        assertTrue("mid skirt $mid", mid < 80f)
        assertTrue("far skirt $far vs sky 20", far < 45f)
        assertTrue("neighbour star $neighbour", neighbour > 30f)
        assertTrue("core stayed a peak $core vs $near", core > near)
    }

    @Test
    fun aCompactStarKeepsTheSameNearWingAsBefore() {
        val width = 64
        val height = 48
        val red = FloatArray(width * height) { 10f }
        val green = FloatArray(width * height) { 12f }
        val blue = FloatArray(width * height) { 9f }
        val cx = 30
        val cy = 22
        fun put(x: Int, y: Int, value: Float) {
            val i = y * width + x
            red[i] = value
            green[i] = value
            blue[i] = value
        }
        put(cx, cy, 220f)
        put(cx + 1, cy, 70f)
        put(cx - 1, cy, 68f)
        put(cx, cy + 1, 66f)
        put(cx, cy - 1, 64f)
        put(cx + 2, cy, 42f)
        put(cx + 3, cy, 28f)
        com.meteorcam.session.stack.compressStarWings(red, green, blue, width, height)
        val near = green[cy * width + cx + 1]
        val core = green[cy * width + cx]
        assertTrue("core $core", core > 200f)
        assertTrue("compact near wing $near", near in 16f..50f)
    }

    @Test
    fun sensorColorLeavesPlanesWhenTheMatricesAreMissing() {
        val red = floatArrayOf(0.4f, 0.8f)
        val green = floatArrayOf(0.5f, 0.7f)
        val blue = floatArrayOf(0.3f, 0.6f)
        com.meteorcam.session.stack.applySensorColor(red, green, blue, emptyList(), emptyList())
        assertEquals(0.4f, red[0], 0.0001f)
        assertEquals(0.7f, green[1], 0.0001f)
        assertEquals(0.6f, blue[1], 0.0001f)
    }

    @Test
    fun daylightSensorColorKeepsANeutralPixelNearWhite() {
        val color = listOf(
            32405, 10000, -15371, 10000, -4985, 10000,
            -9693, 10000, 18760, 10000, 416, 10000,
            556, 10000, -2040, 10000, 10572, 10000,
        )
        val forward = listOf(
            4361, 10000, 3851, 10000, 1431, 10000,
            2225, 10000, 7169, 10000, 606, 10000,
            139, 10000, 971, 10000, 7141, 10000,
        )
        val red = floatArrayOf(1f)
        val green = floatArrayOf(1f)
        val blue = floatArrayOf(1f)
        com.meteorcam.session.stack.applySensorColor(red, green, blue, color, forward)
        assertEquals(1f, red[0], 0.08f)
        assertEquals(1f, green[0], 0.08f)
        assertEquals(1f, blue[0], 0.08f)
        assertTrue("neutral stayed even ${red[0]} ${green[0]} ${blue[0]}", kotlin.math.abs(red[0] - blue[0]) < 0.08f)
    }

    @Test
    fun theLightStarLockStillLandsOnThePeak() {
        val width = 64
        val height = 64
        val samples = ShortArray(width * height) { 20 }
        val x = 29
        val y = 21
        samples[y * width + x] = 220
        samples[y * width + x - 1] = 90
        samples[y * width + x + 1] = 88
        samples[(y - 1) * width + x] = 86
        samples[(y + 1) * width + x] = 84
        val found = detectStars(samples, width, height, refine = false)
        val star = found.minBy { hypot((it.x - x).toDouble(), (it.y - y).toDouble()) }
        assertTrue("light lock ${star.x},${star.y}", hypot((star.x - x).toDouble(), (star.y - y).toDouble()) < 1.2)
        val edge = ShortArray(width * height) { 20 }
        val edgeX = 30
        val edgeY = height - 6
        edge[edgeY * width + edgeX] = 220
        edge[edgeY * width + edgeX - 1] = 90
        edge[edgeY * width + edgeX + 1] = 88
        edge[(edgeY - 1) * width + edgeX] = 86
        edge[(edgeY + 1) * width + edgeX] = 84
        val edgeFound = detectStars(edge, width, height, refine = false)
        assertTrue(edgeFound.any { hypot((it.x - edgeX).toDouble(), (it.y - edgeY).toDouble()) < 1.5 })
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
    fun starSharpenKeepsTheSkyAndLiftsAStarCore() {
        val width = 32
        val height = 24
        val pixels = IntArray(width * height) { 0xFF141820.toInt() }
        val cx = 16
        val cy = 12
        pixels[cy * width + cx] = 0xFFE8EEF8.toInt()
        pixels[cy * width + cx + 1] = 0xFF6A7384.toInt()
        val skyBefore = pixels[4 * width + 4]
        com.meteorcam.session.stack.sharpenStarPixels(pixels, width, height)
        val core = pixels[cy * width + cx] and 0xFF
        assertEquals(skyBefore, pixels[4 * width + 4])
        assertTrue("core $core", core >= 0xE8)
    }

    @Test
    fun skyLockHoldsLaterFramesOnTheFirstSky() {
        val first = IntArray(64) { 0xFF2A3038.toInt() }
        val later = IntArray(64) { 0xFF343A44.toInt() }
        val target = com.meteorcam.session.stack.lockSkyLevel(first, -1f)
        com.meteorcam.session.stack.lockSkyLevel(later, target)
        fun luma(pixel: Int): Float {
            val r = pixel shr 16 and 0xFF
            val g = pixel shr 8 and 0xFF
            val b = pixel and 0xFF
            return 0.2126f * r + 0.7152f * g + 0.0722f * b
        }
        val locked = luma(later[0])
        val firstSky = luma(first[0])
        assertTrue("locked $locked vs first $firstSky", kotlin.math.abs(locked - firstSky) < 8f)
        assertTrue(com.meteorcam.session.stack.skyBlurFactor(4f) > com.meteorcam.session.stack.skyBlurFactor(1f))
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
    fun benchmarkFieldLocksWithBothStarFinders() {
        val width = 1024
        val height = 768
        val field = benchmarkField(width, height)
        val dark = com.meteorcam.session.stack.packDark(FloatArray(width * height) { 64f })
        for (refine in listOf(true, false)) {
            val stack = RunningStack(width, height, nearestTurn = true, refineStars = refine)
            val stars = stack.detectFrame(field, dark)
            assertTrue("refine=$refine found ${stars.size}", stars.size >= 8)
            stack.add(field, dark, align = true, detectedStars = stars)
            assertTrue(stack.hasStarLock)
            stack.add(field, dark, align = true, detectedStars = stars.map { it.copy(x = it.x + 2f) })
            assertEquals(0, stack.motionEvents)
            assertTrue(stack.measureFrameResampleNs(field, dark) > 0L)
            stack.releaseWorkingBuffers()
        }
    }

    @Test
    fun theLightStarLockFollowsDriftUnderNoiseAndAGradient() {
        val width = 1280
        val height = 960
        val random = java.util.Random(5)
        val stars = List(40) { Triple(100 + random.nextInt(1080), 100 + random.nextInt(760), 60 + random.nextInt(200)) }
        fun frame(dx: Int, dy: Int): ShortArray {
            val f = ShortArray(width * height) { i -> (70 + 20.0 * (i / width) / height + random.nextGaussian() * 3).toInt().toShort() }
            for ((sx, sy, peak) in stars) for (oy in -2..2) for (ox in -2..2) {
                val i = (sy + dy + oy) * width + sx + dx + ox
                f[i] = (f[i] + peak * kotlin.math.exp(-(ox * ox + oy * oy) / 2.0)).toInt().toShort()
            }
            return f
        }
        val dark = com.meteorcam.session.stack.packDark(FloatArray(width * height) { 64f })
        val stack = RunningStack(width, height, nearestTurn = true, refineStars = false)
        val first = frame(0, 0)
        val found = stack.detectFrame(first, dark)
        val real = found.count { c -> stars.any { (x, y, _) -> kotlin.math.abs(c.x - x) < 2f && kotlin.math.abs(c.y - y) < 2f } }
        assertTrue("real stars $real of ${found.size}", real >= 30)
        stack.add(first, dark, align = true, detectedStars = found)
        val moved = stack.add(frame(6, 4), dark, align = true)
        assertEquals(6, moved.shiftX)
        assertEquals(4, moved.shiftY)
        stack.releaseWorkingBuffers()
    }

    @Test
    fun aCoveredDarkStaysNearTheBlackLevel() {
        val covered = FloatArray(64) { 66f + (it % 3) }
        val leaked = FloatArray(64) { 120f }
        assertTrue(com.meteorcam.session.stack.darkLooksCovered(covered, 64f))
        assertFalse(com.meteorcam.session.stack.darkLooksCovered(leaked, 64f))
        val partial = FloatArray(64 * 64) { 66f }
        for (i in 0 until 700) partial[i] = 150f
        assertFalse(com.meteorcam.session.stack.darkLooksCovered(partial, 64f, 64, 64))
    }

    @Test
    fun aLargeRawQueueIsShortenedToFitTheHeap() {
        val rawBytes = 4032L * 3024L * 2L
        val reserved = 380L * 1024L * 1024L
        val heap = 512L * 1024L * 1024L
        assertEquals(1, com.meteorcam.session.stack.safeBufferFrames(6, rawBytes, reserved, heap))
        assertEquals(3, com.meteorcam.session.stack.safeBufferFrames(3, 1024L, 0L, heap))
        assertTrue(com.meteorcam.session.stack.heapHeadroomBytes(heap) >= 64L * 1024L * 1024L)
        val liveReserved = 330L * 1024L * 1024L
        assertEquals(3, com.meteorcam.session.stack.safeBufferFrames(3, rawBytes, liveReserved, heap))
        val pixelReserved = com.meteorcam.session.stack.captureReservedBytes(4032, 3024, true, true, true)
        assertEquals(3, com.meteorcam.session.stack.safeBufferFrames(3, rawBytes, pixelReserved, heap))
        val wideRaw = 4096L * 3072L * 2L
        val wideReserved = com.meteorcam.session.stack.captureReservedBytes(4096, 3072, true, true, true)
        assertEquals(3, com.meteorcam.session.stack.safeBufferFrames(3, wideRaw, wideReserved, heap))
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
        assertTrue(dngHasTag(bytes, 50721))
        assertTrue(dngHasTag(bytes, 50728))
        val signed = ByteArrayOutputStream()
        com.meteorcam.session.stack.writeBayerDng(
            output = signed,
            samples = floatArrayOf(122f, 138f, 118f, 130f),
            width = 2,
            height = 2,
            cfa = "RGGB",
            blackLevel = 128f,
            whiteLevel = 1023,
            cameraModel = "0",
            description = "MeteorCam stacked RAW",
            orientation = 6,
            calibrationIlluminant = 21,
        )
        val signedBytes = signed.toByteArray()
        assertTrue(dngHasTag(signedBytes, 50714))
        assertEquals(6, dngShort(signedBytes, 274))
        assertEquals(128, dngShort(signedBytes, 50714))
        assertEquals(122, dngFirstPixel(signedBytes))
        val coloured = ByteArrayOutputStream()
        com.meteorcam.session.stack.writeBayerDng(
            output = coloured,
            samples = floatArrayOf(64f, 80f, 90f, 70f),
            width = 2,
            height = 2,
            cfa = "RGGB",
            blackLevel = 64f,
            whiteLevel = 1023,
            cameraModel = "0",
            description = "MeteorCam master dark Dark_2026_12_23_005",
            colorMatrix = listOf(2, 1, 0, 1, 0, 1, 0, 1, 1, 1, 2, 1, 0, 1, 0, 1, 0, 1),
        )
        assertTrue(dngHasTag(coloured.toByteArray(), 50721))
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

    private fun dngShort(bytes: ByteArray, tag: Int): Int {
        val ifd = (bytes[4].toInt() and 0xFF) or
            ((bytes[5].toInt() and 0xFF) shl 8) or
            ((bytes[6].toInt() and 0xFF) shl 16) or
            ((bytes[7].toInt() and 0xFF) shl 24)
        val count = (bytes[ifd].toInt() and 0xFF) or ((bytes[ifd + 1].toInt() and 0xFF) shl 8)
        for (index in 0 until count) {
            val offset = ifd + 2 + index * 12
            val id = (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
            if (id == tag) {
                return (bytes[offset + 8].toInt() and 0xFF) or ((bytes[offset + 9].toInt() and 0xFF) shl 8)
            }
        }
        return -1
    }

    private fun dngFirstPixel(bytes: ByteArray): Int {
        val strip = dngLong(bytes, 273)
        return (bytes[strip].toInt() and 0xFF) or ((bytes[strip + 1].toInt() and 0xFF) shl 8)
    }

    private fun dngLong(bytes: ByteArray, tag: Int): Int {
        val ifd = (bytes[4].toInt() and 0xFF) or
            ((bytes[5].toInt() and 0xFF) shl 8) or
            ((bytes[6].toInt() and 0xFF) shl 16) or
            ((bytes[7].toInt() and 0xFF) shl 24)
        val count = (bytes[ifd].toInt() and 0xFF) or ((bytes[ifd + 1].toInt() and 0xFF) shl 8)
        for (index in 0 until count) {
            val offset = ifd + 2 + index * 12
            val id = (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
            if (id == tag) {
                return (bytes[offset + 8].toInt() and 0xFF) or
                    ((bytes[offset + 9].toInt() and 0xFF) shl 8) or
                    ((bytes[offset + 10].toInt() and 0xFF) shl 16) or
                    ((bytes[offset + 11].toInt() and 0xFF) shl 24)
            }
        }
        return -1
    }

    @Test
    fun anIsolatedHotPixelIsNotAStarAndAFaintStarIsKept() {
        val width = 64
        val height = 64
        val samples = ShortArray(width * height) { 20 }
        samples[12 * width + 12] = 4000
        fun putStar(x: Int, y: Int, peak: Int, wing: Int) {
            samples[y * width + x] = peak.toShort()
            samples[y * width + x - 1] = wing.toShort()
            samples[y * width + x + 1] = wing.toShort()
            samples[(y - 1) * width + x] = wing.toShort()
            samples[(y + 1) * width + x] = wing.toShort()
        }
        putStar(28, 20, 90, 48)
        putStar(44, 24, 220, 90)
        putStar(20, 44, 220, 90)
        putStar(48, 46, 220, 90)
        val found = detectStars(samples, width, height)
        assertTrue(found.none { hypot((it.x - 12).toDouble(), (it.y - 12).toDouble()) < 3.0 })
        assertTrue(found.any { hypot((it.x - 28).toDouble(), (it.y - 20).toDouble()) < 3.0 })
        assertTrue("found ${found.size}", found.size >= 3)
    }

    @Test
    fun aHotPixelOnTheDarkDoesNotEnterTheStarList() {
        val width = 64
        val height = 64
        val samples = ShortArray(width * height) { 24 }
        val dark = ShortArray(width * height) { 16 }
        samples[16 * width + 16] = 5000
        dark[16 * width + 16] = 400
        fun putStar(x: Int, y: Int) {
            samples[y * width + x] = 300
            samples[y * width + x - 1] = 80
            samples[y * width + x + 1] = 80
            samples[(y - 1) * width + x] = 80
            samples[(y + 1) * width + x] = 80
        }
        putStar(30, 18)
        putStar(46, 22)
        putStar(22, 42)
        putStar(48, 44)
        val hot = com.meteorcam.session.stack.HotMask(width * height)
        hot.set(16 * width + 16)
        val found = detectStars(samples, width, height, dark = dark, hot = hot)
        assertTrue(found.none { hypot((it.x - 16).toDouble(), (it.y - 16).toDouble()) < 3.0 })
        assertTrue("found ${found.size}", found.size >= 3)
    }

    @Test
    fun framesBeforeTheFirstStarLockLeaveTheMean() {
        val stack = RunningStack(64, 64)
        val noise = ShortArray(64 * 64) { 18 }
        assertTrue(stack.add(noise, dark = null, align = true).integrated)
        assertTrue(stack.add(noise, dark = null, align = true).integrated)
        assertEquals(2, stack.integrated)
        val locked = stack.add(field(64, 64, listOf(8 to 8, 24 to 8, 8 to 24, 40 to 40)), null, true)
        assertTrue(locked.integrated)
        assertEquals(1, stack.integrated)
        assertTrue(stack.mean[8 * 64 + 8] > 100f)
        assertTrue(stack.mean[0] < 40f)
        val next = stack.add(field(64, 64, listOf(10 to 8, 26 to 8, 10 to 24, 42 to 40)), null, true)
        assertTrue(next.integrated)
        assertEquals(2, next.shiftX)
        assertEquals(2, stack.integrated)
    }

    @Test
    fun oneReferenceStarCannotMatchTwoCurrentStars() {
        val reference = listOf(
            Star(10f, 10f, 1),
            Star(30f, 10f, 1),
            Star(10f, 30f, 1),
            Star(40f, 40f, 1),
        )
        val current = listOf(
            Star(18f, 10f, 1),
            Star(19f, 11f, 1),
            Star(38f, 10f, 1),
            Star(18f, 30f, 1),
            Star(48f, 40f, 1),
        )
        val shift = translation(reference, current, 600)
        assertTrue(shift != null)
        assertEquals(8f, shift!!.first, 0.6f)
        assertEquals(0f, shift.second, 0.6f)
    }

    @Test
    fun aMovingPointDoesNotReplaceTheStarShift() {
        val reference = listOf(
            Star(12f, 12f, 1),
            Star(36f, 12f, 1),
            Star(12f, 36f, 1),
            Star(40f, 40f, 1),
        )
        val current = listOf(
            Star(16f, 13f, 1),
            Star(40f, 13f, 1),
            Star(16f, 37f, 1),
            Star(44f, 41f, 1),
            Star(50f, 20f, 1),
        )
        val shift = translation(reference, current, 600)!!
        assertEquals(4f, shift.first, 0.6f)
        assertEquals(1f, shift.second, 0.6f)
    }

    @Test
    fun aStretchedStarFieldIsNotAcceptedAsAShift() {
        val reference = listOf(
            Star(10f, 10f, 1),
            Star(40f, 10f, 1),
            Star(10f, 40f, 1),
            Star(40f, 40f, 1),
        )
        val current = listOf(
            Star(14f, 12f, 1),
            Star(50f, 12f, 1),
            Star(14f, 48f, 1),
            Star(50f, 48f, 1),
        )
        assertNull(translation(reference, current, 600))
    }

    @Test
    fun aStuckPixelLeavesTheStarListAfterTheSkyMoves() {
        val previous = listOf(Star(10f, 10f, 1), Star(30f, 12f, 1), Star(14f, 32f, 1), Star(40f, 36f, 1))
        val current = listOf(
            Star(10f, 10f, 1),
            Star(33f, 13f, 1),
            Star(17f, 33f, 1),
            Star(43f, 37f, 1),
        )
        val kept = com.meteorcam.session.stack.keepSkyStars(current, previous, 3f)
        assertEquals(3, kept.size)
        assertTrue(kept.none { it.x == 10f && it.y == 10f })
    }

    @Test
    fun aFaintStarOnTheDarkSideStaysAboveTheLocalFloor() {
        val width = 96
        val height = 64
        val samples = ShortArray(width * height) { index ->
            val x = index % width
            if (x < 48) 18 else 90
        }
        fun putStar(x: Int, y: Int, peak: Int, wing: Int) {
            samples[y * width + x] = peak.toShort()
            samples[y * width + x - 1] = wing.toShort()
            samples[y * width + x + 1] = wing.toShort()
            samples[(y - 1) * width + x] = wing.toShort()
            samples[(y + 1) * width + x] = wing.toShort()
        }
        putStar(20, 20, 70, 36)
        putStar(28, 40, 80, 38)
        putStar(70, 22, 180, 110)
        putStar(78, 42, 190, 112)
        val found = detectStars(samples, width, height)
        assertTrue(found.any { hypot((it.x - 20).toDouble(), (it.y - 20).toDouble()) < 4.0 })
        assertTrue(found.any { hypot((it.x - 70).toDouble(), (it.y - 22).toDouble()) < 4.0 })
    }

    @Test
    fun aShortDarkKeepsItsScoreAndShowsTheFrameCount() {
        val quality = com.meteorcam.session.stack.measureDarkQuality(FloatArray(64) { 66f }, 64f)
        assertTrue(quality.score >= 70)
        assertTrue(quality.noteWithFrames(4).contains("4 frames"))
        assertTrue(quality.noteWithFrames(20).contains("20 frames"))
    }

    private fun field(width: Int, height: Int, stars: List<Pair<Int, Int>>): ShortArray {
        val samples = ShortArray(width * height)
        for ((x, y) in stars) {
            samples[y * width + x] = 4000
            if (x > 0) samples[y * width + x - 1] = 1400
            if (x + 1 < width) samples[y * width + x + 1] = 1400
            if (y > 0) samples[(y - 1) * width + x] = 1400
            if (y + 1 < height) samples[(y + 1) * width + x] = 1400
        }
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

    @Test
    fun temporalMeanKeepsASuddenMeteorAndLeavesTheSkySmoothed() {
        val temporal = com.meteorcam.session.stack.TemporalMean(6)
        val sky = FloatArray(16) { 20f }
        temporal.blend(sky.copyOf(), sky.copyOf(), sky.copyOf())
        val red = FloatArray(16) { 20f }
        val green = FloatArray(16) { 20f }
        val blue = FloatArray(16) { 20f }
        red[7] = 180f
        green[7] = 180f
        blue[7] = 180f
        temporal.blend(red, green, blue)
        assertEquals(180f, green[7], 0.01f)
        assertTrue("sky ${green[0]}", green[0] in 19f..21f)
        val later = FloatArray(16) { 20f }
        temporal.blend(later.copyOf(), later, later.copyOf())
        assertEquals(20f, later[7], 0.5f)
    }

    @Test
    fun temporalMeanFollowsALastingBrightening() {
        val temporal = com.meteorcam.session.stack.TemporalMean(6)
        fun frame(v: Float) = FloatArray(16) { 20f }.also { it[7] = v }
        temporal.blend(frame(20f), frame(20f), frame(20f))
        repeat(20) { temporal.blend(frame(180f), frame(180f), frame(180f)) }
        val after = frame(180f)
        temporal.blend(after, frame(180f), frame(180f))
        val back = frame(20f)
        temporal.blend(back, frame(20f), frame(20f))
        assertTrue("average ${back[7]}", back[7] > 100f)
    }
}
