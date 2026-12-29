package com.meteorcam.session

import com.meteorcam.session.analysis.PathStages
import com.meteorcam.session.analysis.framePeriodNs
import com.meteorcam.session.analysis.meanRotateIntervalNs
import com.meteorcam.session.analysis.resolveProcessRoute
import com.meteorcam.session.analysis.shutterFloorNs
import com.meteorcam.session.model.PhoneThroughput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessRouteTest {
    @Test
    fun safeComputeOffKeepsTheFullPathOnAShortShutter() {
        val route = resolveProcessRoute(
            safeCompute = false,
            exposureNs = 500_000_000L,
            measured = timed(minFull = 1_200_000_000L, minSafe = 600_000_000L),
            stacking = true,
            timelapse = true,
        )
        assertFalse(route.light)
        assertTrue(route.refineStars)
        assertTrue(route.applySkyTurn)
        assertTrue(route.crispTimelapse)
    }

    @Test
    fun aShutterShorterThanTheFullPathUsesTheLightRoute() {
        val route = resolveProcessRoute(
            safeCompute = true,
            exposureNs = 500_000_000L,
            measured = timed(minFull = 1_200_000_000L, minSafe = 400_000_000L),
            stacking = true,
            timelapse = true,
        )
        assertTrue(route.light)
        assertFalse(route.refineStars)
        assertTrue(route.applySkyTurn)
        assertTrue(route.crispTimelapse)
    }

    @Test
    fun aVeryShortShutterAlsoSkipsTheSkyTurn() {
        val route = resolveProcessRoute(
            safeCompute = true,
            exposureNs = 250_000_000L,
            measured = timed(minFull = 1_200_000_000L, minSafe = 400_000_000L),
            stacking = true,
            timelapse = true,
        )
        assertTrue(route.light)
        assertFalse(route.applySkyTurn)
    }

    @Test
    fun aTimingFromAnotherRawSizeIsNotUsed() {
        val route = resolveProcessRoute(
            safeCompute = true,
            exposureNs = 500_000_000L,
            measured = timed(minFull = 200_000_000L, minSafe = 100_000_000L),
            stacking = true,
            timelapse = true,
            cameraId = "0",
            rawWidth = 4032,
            rawHeight = 3024,
        )
        assertTrue(route.light)
        assertFalse(route.refineStars)
    }

    @Test
    fun aLongShutterKeepsTheFullPath() {
        val route = resolveProcessRoute(
            safeCompute = true,
            exposureNs = 4_000_000_000L,
            measured = timed(minFull = 1_200_000_000L, minSafe = 400_000_000L),
            stacking = true,
            timelapse = true,
        )
        assertFalse(route.light)
        assertTrue(route.refineStars)
    }

    @Test
    fun overlappingStagesTakeTheSlowestStage() {
        val ms = 1_000_000L
        val stages = PathStages(detectNs = 150 * ms, addNs = 200 * ms, gradeNs = 250 * ms, encodeNs = 100 * ms)
        assertEquals(250 * ms, framePeriodNs(stages))
    }

    @Test
    fun aRareMeanRotateIsSpreadAcrossFrames() {
        val ms = 1_000_000L
        val stages = PathStages(detectNs = 200 * ms, addNs = 120 * ms, gradeNs = 300 * ms, encodeNs = 100 * ms)
        val every = meanRotateIntervalNs(4032, 3024)
        assertTrue(every in 5_000 * ms..15_000 * ms)
        val floor = shutterFloorNs(stages, rotateNs = 900 * ms, rotateEveryNs = every)
        assertTrue("floor ${floor / ms}", floor in 340 * ms..400 * ms)
    }

    @Test
    fun aVeryLongMeanRotateMustFitInTheQueue() {
        val ms = 1_000_000L
        val stages = PathStages(detectNs = 100 * ms, addNs = 100 * ms, gradeNs = 100 * ms, encodeNs = 50 * ms)
        val floor = shutterFloorNs(stages, rotateNs = 3_100 * ms, rotateEveryNs = 60_000 * ms, queueFrames = 3)
        assertEquals(1_000 * ms, floor)
    }

    @Test
    fun perFrameResampleCostAppliesOnlyFromOneSecond() {
        val measured = timed(minFull = 460_000_000L, minSafe = 300_000_000L).copy(longFrameNs = 1_200_000_000L)
        fun warns(exposure: Long) = com.meteorcam.session.analysis.paceAdvice(
            measured, exposure, false, 400, false, 800, true, true, 0, 3, 33_000_000L,
        ).caution
        assertFalse(warns(500_000_000L))
        assertTrue(warns(1_000_000_000L))
        assertFalse(warns(2_000_000_000L))
    }

    private fun timed(minFull: Long, minSafe: Long) = PhoneThroughput(
        schemaVersion = 5,
        measuredAtEpochMs = 0L,
        cameraId = "0",
        rawWidth = 96,
        rawHeight = 96,
        stackFrameNs = 80_000_000L,
        alignFrameNs = 200_000_000L,
        timelapseFrameNs = 150_000_000L,
        fullFrameNs = 400_000_000L,
        safeFrameNs = 220_000_000L,
        minFullShutterNs = minFull,
        minSafeShutterNs = minSafe,
    )
}
