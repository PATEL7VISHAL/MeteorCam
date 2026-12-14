package com.meteorcam.session

import com.meteorcam.session.model.DarkRecord
import com.meteorcam.session.stack.benchmarkField
import com.meteorcam.session.stack.astroPreviewGrade
import com.meteorcam.session.stack.bayerChannel
import com.meteorcam.session.stack.selectKth
import com.meteorcam.session.stack.blackLevelOf
import com.meteorcam.session.stack.gradedChannel
import com.meteorcam.session.stack.skyGrade
import com.meteorcam.session.stack.timelapseTone
import com.meteorcam.session.stack.RawFrameBuffer
import com.meteorcam.session.stack.RunningStack
import com.meteorcam.session.stack.Star
import com.meteorcam.session.stack.readFloatSamples
import com.meteorcam.session.stack.selectDark
import com.meteorcam.session.stack.translation
import com.meteorcam.session.stack.writeFloatSamples
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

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
    fun unsignedSampleAboveTheSignedShortRangeStaysPositive() {
        val stack = RunningStack(1, 1)
        assertTrue(stack.add(shortArrayOf(-1), dark = null, align = false).integrated)
        assertEquals(65535f, stack.mean[0], 0.001f)
    }

    @Test
    fun runningMeanSubtractsTheDarkAndKeepsTheSignedResult() {
        val stack = RunningStack(2, 2)
        val dark = floatArrayOf(40f, 40f, 40f, 40f)
        repeat(3) {
            val added = stack.add(shortArrayOf(100, 100, 10, 100), dark, align = false)
            assertTrue(added.integrated)
        }
        assertEquals(3, stack.integrated)
        assertEquals(60f, stack.mean[0], 0.001f)
        assertEquals(-30f, stack.mean[2], 0.001f)
        assertEquals(3, stack.count[0])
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
    fun inconsistentShiftIsLeftOutOfTheStack() {
        val shift = translation(
            reference = listOf(Star(0, 0, 1), Star(10, 0, 1), Star(0, 10, 1), Star(30, 30, 1)),
            current = listOf(Star(1, 0, 1), Star(80, 0, 1), Star(0, 90, 1), Star(40, 70, 1)),
            maxShiftPx = 100,
        )
        assertNull(shift)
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
    fun aFrameWithoutAStarMatchIsLeftOut() {
        val first = field(64, 64, listOf(8 to 8, 24 to 8, 8 to 24, 40 to 40))
        val noise = ShortArray(64 * 64) { 20 }
        val stack = RunningStack(64, 64)
        assertTrue(stack.add(first, dark = null, align = true).integrated)
        val skipped = stack.add(noise, dark = null, align = true)
        assertFalse(skipped.integrated)
        assertEquals(1, stack.integrated)
        assertTrue(stack.mean[8 * 64 + 8] > 100f)
    }

    @Test
    fun timelapseGradeHoldsTheSkyDownAndKeepsAMeteorBright() {
        val count = 200
        val red = FloatArray(count) { 40f }
        val green = FloatArray(count) { 70f }
        val blue = FloatArray(count) { 36f }
        red[0] = 900f
        green[0] = 880f
        blue[0] = 860f
        val grade = skyGrade(red, green, blue, count)
        val skyLuma = 0.25f * 40f * grade.gainR + 0.5f * 70f + 0.25f * 36f * grade.gainB
        val sky = gradedChannel(40f * grade.gainR, skyLuma, timelapseTone(skyLuma, grade))
        val meteorLuma = 0.25f * 900f * grade.gainR + 0.5f * 880f + 0.25f * 860f * grade.gainB
        val meteor = gradedChannel(900f * grade.gainR, meteorLuma, timelapseTone(meteorLuma, grade))
        assertTrue(sky < 90)
        assertTrue(meteor > 220)
        assertEquals(64f, blackLevelOf("BlackLevelPattern([64, 64, 64, 64])"), 0.1f)
    }

    @Test
    fun astroPreviewKeepsANoisySkyDarkAndAStarBright() {
        val count = 2000
        val red = FloatArray(count) { 100f + (it % 7) - 3f }
        val green = FloatArray(count) { 110f + (it % 5) - 2f }
        val blue = FloatArray(count) { 90f + (it % 6) - 3f }
        red[0] = 800f
        green[0] = 900f
        blue[0] = 700f
        val grade = astroPreviewGrade(red, green, blue, count)
        val skyLuma = 0.25f * 100f * grade.gainR + 0.5f * 110f + 0.25f * 90f * grade.gainB
        val sky = gradedChannel(100f * grade.gainR, skyLuma, timelapseTone(skyLuma, grade))
        val starLuma = 0.25f * 800f * grade.gainR + 0.5f * 900f + 0.25f * 700f * grade.gainB
        val star = gradedChannel(900f, starLuma, timelapseTone(starLuma, grade))
        assertTrue("sky was $sky", sky < 60)
        assertTrue("star was $star", star > 160)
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
        writeFloatSamples(out, floatArrayOf(1.5f, -2f, 1023f))
        val read = readFloatSamples(out.toByteArray(), 3)
        assertEquals(1.5f, read!![0], 0.001f)
        assertEquals(-2f, read[1], 0.001f)
        assertEquals(1023f, read[2], 0.001f)
    }

    private fun field(width: Int, height: Int, stars: List<Pair<Int, Int>>): ShortArray {
        val samples = ShortArray(width * height)
        for ((x, y) in stars) samples[y * width + x] = 4000
        return samples
    }
}
