package com.meteorcam.session

import com.meteorcam.session.analysis.paceAdvice
import com.meteorcam.session.model.PhoneThroughput
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhonePaceTest {
    @Test
    fun aMissingBenchmarkDoesNotBlockOrWarn() {
        val advice = paceAdvice(
            measured = null,
            exposureNs = 1_000_000_000L,
            shutterAuto = false,
            iso = 400,
            isoAuto = false,
            analogIsoMax = 444,
            stacking = true,
            timelapse = false,
            intervalSeconds = 0,
            bufferFrames = 3,
            sensorMinFrameNs = 33_000_000L,
        )
        assertFalse(advice.caution)
        assertNull(advice.headline)
        assertTrue(advice.detail.any { it.contains("does not wait") })
    }

    @Test
    fun aShutterShorterThanTheSensorMinimumWarns() {
        val advice = paceAdvice(
            measured = null,
            exposureNs = 1_000_000L,
            shutterAuto = false,
            iso = 100,
            isoAuto = false,
            analogIsoMax = 444,
            stacking = false,
            timelapse = false,
            intervalSeconds = 0,
            bufferFrames = 3,
            sensorMinFrameNs = 33_000_000L,
        )
        assertTrue(advice.caution)
        assertTrue(advice.headline!!.contains("minimum frame time"))
    }

    @Test
    fun isoAboveAnalogGainWarnsWithoutStopping() {
        val advice = paceAdvice(
            measured = null,
            exposureNs = 1_000_000_000L,
            shutterAuto = false,
            iso = 800,
            isoAuto = false,
            analogIsoMax = 444,
            stacking = false,
            timelapse = false,
            intervalSeconds = 0,
            bufferFrames = 3,
            sensorMinFrameNs = 33_000_000L,
        )
        assertTrue(advice.caution)
        assertTrue(advice.headline!!.contains("analog limit"))
    }

    @Test
    fun aFastShutterThatOutrunsTheStackWarns() {
        val advice = paceAdvice(
            measured = sample(stackFrameNs = 80_000_000L, alignFrameNs = 500_000_000L),
            exposureNs = 50_000_000L,
            shutterAuto = false,
            iso = 400,
            isoAuto = false,
            analogIsoMax = 444,
            stacking = true,
            timelapse = false,
            intervalSeconds = 0,
            bufferFrames = 3,
            sensorMinFrameNs = 33_000_000L,
            safeCompute = false,
        )
        assertTrue(advice.caution)
        assertTrue(advice.headline!!.contains("left out"))
        assertTrue(advice.detail.any { it.contains("frames/s") })
    }

    @Test
    fun aSlowShutterThatTheStackCanKeepUpWithStaysQuiet() {
        val advice = paceAdvice(
            measured = sample(stackFrameNs = 80_000_000L, alignFrameNs = 200_000_000L),
            exposureNs = 1_000_000_000L,
            shutterAuto = false,
            iso = 400,
            isoAuto = false,
            analogIsoMax = 444,
            stacking = true,
            timelapse = false,
            intervalSeconds = 0,
            bufferFrames = 3,
            sensorMinFrameNs = 33_000_000L,
        )
        assertFalse(advice.caution)
        assertNull(advice.headline)
    }

    @Test
    fun aTimelapseGapThatCoversGradingDoesNotWarn() {
        val advice = paceAdvice(
            measured = sample(stackFrameNs = 80_000_000L, alignFrameNs = 200_000_000L, timelapseFrameNs = 400_000_000L),
            exposureNs = 100_000_000L,
            shutterAuto = false,
            iso = 400,
            isoAuto = false,
            analogIsoMax = 444,
            stacking = false,
            timelapse = true,
            intervalSeconds = 2,
            bufferFrames = 3,
            sensorMinFrameNs = 33_000_000L,
        )
        assertFalse(advice.caution)
    }

    @Test
    fun stackPlusTimelapseUsesBothCosts() {
        val advice = paceAdvice(
            measured = sample(stackFrameNs = 50_000_000L, alignFrameNs = 400_000_000L, timelapseFrameNs = 400_000_000L),
            exposureNs = 100_000_000L,
            shutterAuto = false,
            iso = 200,
            isoAuto = false,
            analogIsoMax = 444,
            stacking = true,
            timelapse = true,
            intervalSeconds = 0,
            bufferFrames = 3,
            sensorMinFrameNs = 33_000_000L,
            safeCompute = false,
        )
        assertTrue(advice.caution)
        assertTrue(advice.headline!!.contains("together"))
    }

    private fun sample(
        stackFrameNs: Long,
        alignFrameNs: Long,
        timelapseFrameNs: Long = 100_000_000L,
    ) = PhoneThroughput(
        measuredAtEpochMs = 0L,
        cameraId = "0",
        rawWidth = 96,
        rawHeight = 96,
        stackFrameNs = stackFrameNs,
        alignFrameNs = alignFrameNs,
        timelapseFrameNs = timelapseFrameNs,
        encodeIncluded = true,
        minFrameDurationNs = 33_000_000L,
    )
}
