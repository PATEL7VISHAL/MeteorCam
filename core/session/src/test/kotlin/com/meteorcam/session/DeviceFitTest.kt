package com.meteorcam.session

import com.meteorcam.session.analysis.FitLevel
import com.meteorcam.session.analysis.evaluateDeviceFit
import com.meteorcam.session.model.CameraCapability
import com.meteorcam.session.model.StreamSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceFitTest {
    @Test
    fun aRawManualPhoneWithEnoughMemoryIsReady() {
        val fit = evaluateDeviceFit(
            sdkInt = 30,
            heapBytes = 512L * 1024L * 1024L,
            glesVersion = 0x30002,
            cameras = listOf(rawCamera()),
        )
        assertEquals(FitLevel.GOOD, fit.overall)
        assertTrue(fit.astroReady)
        assertEquals(1, fit.lenses.size)
        assertEquals(100, fit.lenses.single().isoMin)
        assertEquals(800, fit.lenses.single().isoMax)
    }

    @Test
    fun aPhoneWithoutRawCannotRunAstro() {
        val fit = evaluateDeviceFit(
            sdkInt = 29,
            heapBytes = 512L * 1024L * 1024L,
            glesVersion = 0x30002,
            cameras = listOf(rawCamera().copy(rawSensorSupported = false, selectedRaw = null)),
        )
        assertEquals(FitLevel.BLOCKED, fit.overall)
        assertFalse(fit.astroReady)
    }

    @Test
    fun lowRamAndLowStorageAreLimitedAndStillReady() {
        val fit = evaluateDeviceFit(
            sdkInt = 30,
            heapBytes = 512L * 1024L * 1024L,
            glesVersion = 0x30002,
            cameras = listOf(rawCamera()),
            totalRamBytes = 3L * 1024L * 1024L * 1024L,
            freeStorageBytes = 2L * 1024L * 1024L * 1024L,
        )
        assertEquals(FitLevel.LIMITED, fit.overall)
        assertTrue(fit.astroReady)
        assertTrue(fit.items.any { it.title == "Phone memory" && it.level == FitLevel.LIMITED })
        assertTrue(fit.items.any { it.title == "Free storage" && it.level == FitLevel.LIMITED })
    }

    @Test
    fun aMissingGpuGradeIsLimitedAndStillReady() {
        val fit = evaluateDeviceFit(
            sdkInt = 31,
            heapBytes = 512L * 1024L * 1024L,
            glesVersion = 0x30000,
            cameras = listOf(rawCamera()),
        )
        assertEquals(FitLevel.LIMITED, fit.overall)
        assertTrue(fit.astroReady)
    }

    private fun rawCamera() = CameraCapability(
        cameraId = "0",
        lensFacing = "BACK",
        rawSensorSupported = true,
        manualSensorSupported = true,
        isoMin = 100,
        isoMax = 800,
        exposureTimeMinNs = 100_000L,
        exposureTimeMaxNs = 8_000_000_000L,
        selectedRaw = StreamSize(4000, 3000, 33_000_000L, 0L),
        lensLabel = "1",
    )
}
