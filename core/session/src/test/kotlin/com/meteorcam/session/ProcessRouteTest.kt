package com.meteorcam.session

import com.meteorcam.session.analysis.resolveProcessRoute
import com.meteorcam.session.model.PhoneThroughput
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
