package com.meteorcam.session

import com.meteorcam.session.analysis.ViewMeter
import com.meteorcam.session.analysis.buildPlan
import com.meteorcam.session.analysis.formatFocus
import com.meteorcam.session.analysis.formatShutter
import com.meteorcam.session.analysis.isoFollowsScene
import com.meteorcam.session.analysis.isoFromUnit
import com.meteorcam.session.analysis.lensSupportsAutoFocus
import com.meteorcam.session.analysis.lockShutter
import com.meteorcam.session.analysis.lockedCaptureSettings
import com.meteorcam.session.analysis.shutterFollowsScene
import com.meteorcam.session.analysis.shutterNs
import com.meteorcam.session.analysis.shutterUnit
import com.meteorcam.session.analysis.snapSettings
import com.meteorcam.session.analysis.toggleIsoAuto
import com.meteorcam.session.analysis.toggleShutterAuto
import com.meteorcam.session.model.CameraCapability
import com.meteorcam.session.model.ExposurePresets
import com.meteorcam.session.model.RunChoice
import com.meteorcam.session.model.ExposureMode
import com.meteorcam.session.model.GalleryLocation
import com.meteorcam.session.model.StreamSize
import com.meteorcam.session.model.UserSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraScaleTest {
    @Test
    fun shutterLabelsUseFractionsBelowHalfASecond() {
        assertEquals("1/100", formatShutter(10_000_000L))
        assertEquals("1.00 s", formatShutter(1_000_000_000L))
        assertEquals("∞", formatFocus(0f))
        assertEquals("2.00 m", formatFocus(0.5f))
    }

    @Test
    fun shutterSliderRoundTripsTheCameraLimits() {
        val min = 100_000L
        val max = 10_000_000_000L
        assertEquals(min, shutterNs(0f, min, max))
        assertEquals(max, shutterNs(1f, min, max))
        val middle = shutterNs(0.5f, min, max)
        assertTrue(middle in (min + 1) until max)
        val unit = shutterUnit(middle, min, max)
        assertEquals(0.5f, unit, 0.02f)
        val again = shutterNs(unit, min, max)
        assertTrue(kotlin.math.abs(again - middle) < middle / 20)
    }

    @Test
    fun isoSliderStaysInsideTheAdvertisedRange() {
        assertEquals(56, isoFromUnit(0f, 56, 7111))
        assertEquals(7111, isoFromUnit(1f, 56, 7111))
    }

    @Test
    fun galleryPathDefaultsToDcimAndDropsParentSegments() {
        assertEquals("DCIM/MeteorCam", GalleryLocation.sanitize(null))
        assertEquals("DCIM/MeteorCam", GalleryLocation.sanitize("  "))
        assertEquals("DCIM/MeteorCam", GalleryLocation.sanitize("DCIM/MeteorCam"))
        assertEquals("Pictures/Night", GalleryLocation.sanitize("Pictures/Night"))
        assertEquals("DCIM/MeteorCam", GalleryLocation.sanitize("../DCIM/MeteorCam"))
        assertEquals("DCIM/Comets", GalleryLocation.sanitize("Comets"))
    }

    @Test
    fun focusAutoStaysOffWhenTheLensOnlyAdvertisesManual() {
        assertFalse(lensSupportsAutoFocus(listOf("OFF")))
        assertTrue(lensSupportsAutoFocus(listOf("OFF", "CONTINUOUS_PICTURE")))
        val manual = lens("OFF")
        val snapped = snapSettings(UserSettings(cameraId = "0", focusAuto = true), listOf(manual), "0")
        assertFalse(snapped.settings.focusAuto)
        assertTrue(snapped.note!!.contains("Autofocus"))
        val auto = lens("OFF", "CONTINUOUS_PICTURE")
        val kept = snapSettings(UserSettings(cameraId = "0", focusAuto = true), listOf(auto), "0")
        assertTrue(kept.settings.focusAuto)
        assertTrue(buildPlan(kept.settings, auto).plan!!.focusAuto)
    }

    @Test
    fun autoToggleChangesOnlyTheSelectedExposureControl() {
        val meter = ViewMeter(exposureTimeNs = 20_000_000L, iso = 444)
        val both = UserSettings(exposureMode = ExposureMode.AUTOMATIC, iso = 800, focusDiopters = 1.5f, focusAuto = true)
        val shutterOff = toggleShutterAuto(both, meter)
        assertFalse(shutterFollowsScene(shutterOff))
        assertTrue(isoFollowsScene(shutterOff))
        assertEquals(800, shutterOff.iso)
        assertEquals(1.5f, shutterOff.focusDiopters)
        assertTrue(shutterOff.focusAuto)
        assertEquals(20_000_000L, shutterOff.lockedExposureNs)
        val isoOff = toggleIsoAuto(shutterOff, meter)
        assertFalse(shutterFollowsScene(isoOff))
        assertFalse(isoFollowsScene(isoOff))
        assertEquals(444, isoOff.iso)
        assertEquals(20_000_000L, isoOff.lockedExposureNs)
        val dragged = lockShutter(isoOff.copy(iso = 200), 50_000_000L)
        assertEquals(200, dragged.iso)
        assertFalse(isoFollowsScene(dragged))
        assertEquals(50_000_000L, dragged.lockedExposureNs)
    }

    @Test
    fun shutterAutoLeavesAManualIsoUntouched() {
        val meter = ViewMeter(exposureTimeNs = 20_000_000L, iso = 444)
        val manual = UserSettings(
            exposureMode = ExposureMode.MANUAL,
            iso = 200,
            shutterAuto = false,
            isoAuto = false,
            lockedExposureNs = 1_000_000_000L,
            focusDiopters = 0.4f,
        )
        val shutterOn = toggleShutterAuto(manual, meter)
        assertTrue(shutterFollowsScene(shutterOn))
        assertFalse(isoFollowsScene(shutterOn))
        assertEquals(200, shutterOn.iso)
        assertEquals(0.4f, shutterOn.focusDiopters)
        val shutterOff = toggleShutterAuto(shutterOn, meter)
        assertFalse(shutterFollowsScene(shutterOff))
        assertFalse(isoFollowsScene(shutterOff))
        assertEquals(200, shutterOff.iso)
        assertEquals(ExposureMode.MANUAL, shutterOff.exposureMode)
    }

    @Test
    fun firstLaunchUsesTheNightDefaults() {
        val settings = UserSettings()
        assertEquals(ExposurePresets.MS_500, settings.exposurePreset)
        assertEquals(400, settings.iso)
        assertEquals(0f, settings.focusDiopters)
        assertFalse(settings.focusAuto)
        assertTrue(settings.timelapseEnabled)
        assertEquals(0, settings.timelapseFps)
        assertEquals(24, settings.timelapsePlaybackFps)
        assertTrue(settings.captureSoundEnabled)
        assertTrue(settings.stackingEnabled)
        assertTrue(settings.astroEnabled)
        assertTrue(settings.keepStackedRaw)
    }

    @Test
    fun astroOffKeepsASingleFrameEvenIfStackAndTimelapseAreSelected() {
        val camera = lens("OFF")
        val plan = buildPlan(
            UserSettings(cameraId = "0", astroEnabled = false, stackingEnabled = true, timelapseEnabled = true),
            camera,
        ).plan!!
        assertEquals(1, plan.frameCount)
        assertFalse(plan.stackingEnabled)
        assertFalse(plan.timelapseEnabled)
        val rawPeek = buildPlan(
            UserSettings(cameraId = "0", astroEnabled = false, keepAllRaw = true),
            camera,
        ).plan!!
        assertTrue(rawPeek.keepAllRaw)
        assertEquals(1, rawPeek.frameCount)
    }

    @Test
    fun keepStackedRawFollowsTheOption() {
        val camera = lens("OFF")
        val kept = buildPlan(UserSettings(cameraId = "0"), camera).plan!!
        assertTrue(kept.keepStackedRaw)
        val dropped = buildPlan(
            UserSettings(cameraId = "0", keepStackedRaw = false),
            camera,
        ).plan!!
        assertFalse(dropped.keepStackedRaw)
    }

    @Test
    fun fiveAndTwentyMinuteRunsHaveADuration() {
        assertEquals(5 * 60_000L, RunChoice.durationMs(RunChoice.MIN_5))
        assertEquals(20 * 60_000L, RunChoice.durationMs(RunChoice.MIN_20))
        assertTrue(RunChoice.MIN_5 in RunChoice.all)
        assertTrue(RunChoice.MIN_20 in RunChoice.all)
    }

    @Test
    fun singleShotAndTimelapseReplaceTheStackLength() {
        val camera = lens("OFF")
        val single = buildPlan(
            UserSettings(cameraId = "0", stackingEnabled = false, timelapseEnabled = false),
            camera,
        ).plan!!
        assertEquals(1, single.frameCount)
        assertNull(single.durationMs)
        assertFalse(single.stackingEnabled)
        assertFalse(single.keepAllRaw)
        assertTrue(single.saveJpeg)
        val video = buildPlan(
            UserSettings(
                cameraId = "0",
                timelapseEnabled = true,
                timelapseFps = 1,
                timelapsePlaybackFps = 10,
                timelapseFrameCount = 30,
                timelapseIntervalSeconds = 2,
                runChoice = RunChoice.MIN_10,
            ),
            camera,
        ).plan!!
        assertNull(video.frameCount)
        assertEquals(10 * 60_000L, video.durationMs)
        assertEquals(1, video.timelapseFps)
        assertEquals(10, video.timelapsePlaybackFps)
        assertEquals(0L, com.meteorcam.session.analysis.timelapseGapMs(1, 1_000_000_000L))
        assertEquals(900L, com.meteorcam.session.analysis.timelapseGapMs(1, 100_000_000L))
        assertEquals(10, com.meteorcam.session.analysis.timelapsePlaybackFpsFor(24, 11))
        assertEquals(24, com.meteorcam.session.analysis.timelapsePlaybackFpsFor(24, 120))
        assertEquals(10, com.meteorcam.session.analysis.timelapsePlaybackFpsFor(10, 11))
        assertTrue(video.timelapseEnabled)
    }

    @Test
    fun lockedCaptureKeepsTheScreenControlsAndFixesTheRun() {
        val meter = ViewMeter(exposureTimeNs = 30_000_000L, iso = 500)
        val screen = UserSettings(exposureMode = ExposureMode.AUTOMATIC, iso = 800, shutterAuto = true, isoAuto = true)
        val locked = lockedCaptureSettings(screen, meter)
        assertTrue(shutterFollowsScene(screen))
        assertTrue(isoFollowsScene(screen))
        assertEquals(800, screen.iso)
        assertEquals(ExposureMode.MANUAL, locked.exposureMode)
        assertEquals(500, locked.iso)
        assertEquals(30_000_000L, locked.lockedExposureNs)
    }

    private fun lens(vararg modes: String) = CameraCapability(
        cameraId = "0",
        afModes = modes.toList(),
        manualSensorSupported = true,
        rawSensorSupported = true,
        exposureTimeMinNs = 100_000L,
        exposureTimeMaxNs = 1_000_000_000L,
        isoMin = 50,
        isoMax = 3200,
        exposureRequestKeyPresent = true,
        sensitivityRequestKeyPresent = true,
        selectedRaw = StreamSize(100, 100, 1, 0),
        awbModes = listOf("AUTO"),
    )
}
