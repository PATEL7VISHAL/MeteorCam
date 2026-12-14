package com.meteorcam.session

import com.meteorcam.session.analysis.captureProgress
import com.meteorcam.session.analysis.focusScale
import com.meteorcam.session.analysis.isoScale
import com.meteorcam.session.analysis.nearestStopIndex
import com.meteorcam.session.analysis.shutterScale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ControlStopsTest {
    @Test
    fun shutterScaleKeepsAstroMarksAndSmallSteps() {
        val scale = shutterScale(53_659L, 10_176_830_292L)
        assertTrue(scale.nanos.contains(100_000_000L))
        assertTrue(scale.nanos.contains(200_000_000L))
        assertTrue(scale.nanos.contains(500_000_000L))
        val near = nearestStopIndex(scale.nanos, 497_000_000L)
        assertEquals(500_000_000L, scale.nanos[near])
        assertTrue(scale.major[near])
        assertEquals("0.50 s", scale.labels[near])
        val next = scale.nanos[near + 1]
        assertTrue(next > 500_000_000L)
        assertTrue(next < 1_000_000_000L)
        assertTrue(scale.nanos.first() <= 1_000_000L)
        assertTrue(scale.nanos.last() >= 10_000_000_000L)
    }

    @Test
    fun isoScaleIncludesRoundMarksAndValuesBetweenThem() {
        val scale = isoScale(56, 7111)
        val iso400 = scale.values.indexOf(400)
        val iso500 = scale.values.indexOf(500)
        assertTrue(iso400 >= 0)
        assertTrue(iso500 > iso400 + 1)
        assertTrue(scale.major[iso400])
        assertFalse(scale.major[iso500])
        assertTrue(scale.major[scale.values.indexOf(1600)])
        assertEquals("400", scale.labels[iso400])
    }

    @Test
    fun focusScaleStartsAtInfinityAndMovesInFineSteps() {
        val scale = focusScale(10.2f)
        assertEquals(0f, scale.diopters.first())
        assertEquals(10.2f, scale.diopters.last())
        assertEquals("∞", scale.labels.first())
        assertTrue(scale.major.first())
        assertTrue(scale.diopters[1] < 0.2f)
        assertTrue(scale.diopters.any { abs(it - 1f) < 0.001f })
        val oneMeter = scale.diopters.indexOfFirst { abs(it - 1f) < 0.001f }
        assertEquals("1.00 m", scale.labels[oneMeter])
    }

    @Test
    fun progressRingIsOnlyForAKnownAstroRun() {
        assertNull(captureProgress(astro = false, frameCount = 8, durationMs = null, captured = 2, elapsedMs = 0))
        assertNull(captureProgress(astro = true, frameCount = 1, durationMs = null, captured = 1, elapsedMs = 0))
        assertNull(captureProgress(astro = true, frameCount = null, durationMs = null, captured = 4, elapsedMs = 1_000))
        assertEquals(0.25f, captureProgress(astro = true, frameCount = 8, durationMs = null, captured = 2, elapsedMs = 0)!!, 0.001f)
        assertEquals(0.5f, captureProgress(astro = true, frameCount = null, durationMs = 60_000L, captured = 0, elapsedMs = 30_000L)!!, 0.001f)
    }
}
