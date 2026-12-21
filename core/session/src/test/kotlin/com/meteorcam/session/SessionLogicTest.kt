package com.meteorcam.session

import com.meteorcam.session.analysis.assumedRawBytes
import com.meteorcam.session.analysis.sessionSpace
import com.meteorcam.session.analysis.ViewMeter
import com.meteorcam.session.analysis.analyzeFrames
import com.meteorcam.session.analysis.applyViewMeter
import com.meteorcam.session.analysis.clampViewMeter
import com.meteorcam.session.analysis.buildPlan
import com.meteorcam.session.analysis.estimateCapture
import com.meteorcam.session.analysis.evaluateStorage
import com.meteorcam.session.analysis.jpegFileName
import com.meteorcam.session.analysis.presetFits
import com.meteorcam.session.analysis.rawFileName
import com.meteorcam.session.analysis.selectDefaultCamera
import com.meteorcam.session.analysis.sessionDirectoryName
import com.meteorcam.session.analysis.snapSettings
import com.meteorcam.session.analysis.successfulFramesPerMinute
import com.meteorcam.session.analysis.sustainedCaptureNotes
import com.meteorcam.session.model.CameraCapability
import com.meteorcam.session.model.CapturePlan
import com.meteorcam.session.model.CombinationProbe
import com.meteorcam.session.model.CombinationStatus
import com.meteorcam.session.model.DROPPED_FRAME_DEFINITION
import com.meteorcam.session.model.DeviceCapabilityReport
import com.meteorcam.session.model.ExposureMode
import com.meteorcam.session.model.ExposurePresets
import com.meteorcam.session.model.FrameRecord
import com.meteorcam.session.model.RunChoice
import com.meteorcam.session.model.SessionLayout
import com.meteorcam.session.model.SessionManifest
import com.meteorcam.session.model.SessionStatus
import com.meteorcam.session.model.StopReasons
import com.meteorcam.session.model.StorageBudget
import com.meteorcam.session.model.StreamSize
import com.meteorcam.session.model.UserSettings
import com.meteorcam.session.report.BenchmarkReportText
import com.meteorcam.session.report.CapabilityReportText
import com.meteorcam.session.report.formatBytes
import com.meteorcam.session.storage.MeteorStore
import com.meteorcam.session.storage.queryUsableBytes
import com.meteorcam.session.analysis.choosePreviewSize
import com.meteorcam.session.analysis.exposureSummary
import com.meteorcam.session.analysis.isoSummary
import com.meteorcam.session.analysis.writeThroughputBytesPerSecond
import com.meteorcam.session.model.BenchmarkReport
import com.meteorcam.session.model.ExposureSummary
import com.meteorcam.session.model.IsoSummary
import com.meteorcam.session.model.LongStats
import com.meteorcam.session.model.StorageSummary
import com.meteorcam.session.model.TimingSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class SessionLogicTest {
    @Test
    fun sessionNamesIncrementPerDayAndDoNotReuseExisting() {
        val date = LocalDate.of(2026, 12, 13)
        assertEquals(
            "Session_2026_12_13_001",
            sessionDirectoryName(date, emptySet()),
        )
        assertEquals(
            "Session_2026_12_13_003",
            sessionDirectoryName(date, setOf("Session_2026_12_13_001", "Session_2026_12_13_002")),
        )
        assertEquals("original_0001.dng", rawFileName(1))
        assertEquals("original_0012.jpg", jpegFileName(12))
    }

    @Test
    fun defaultCameraPrefersBackRawManualOverALargerFrontSensor() {
        val front = camera("1", facing = "FRONT", raw = true, manual = true, pixels = 4000 to 3000)
        val backLimited = camera("0", facing = "BACK", raw = false, manual = false, pixels = 8000 to 6000)
        val backRaw = camera("2", facing = "BACK", raw = true, manual = true, pixels = 2000 to 1500)
        assertEquals("2", selectDefaultCamera(listOf(front, backLimited, backRaw)))
    }

    @Test
    fun previewSizeMatchesTheFourByThreeCapture() {
        val sizes = listOf(
            StreamSize(4000, 3000, 0, 0),
            StreamSize(1920, 1440, 0, 0),
            StreamSize(1920, 1080, 0, 0),
            StreamSize(1280, 720, 0, 0),
            StreamSize(640, 480, 0, 0),
        )
        val chosen = choosePreviewSize(sizes)
        assertEquals(1920, chosen?.width)
        assertEquals(1440, chosen?.height)
    }

    @Test
    fun storageBudgetStopsBeforeTheFrameThatWouldExceedIt() {
        val inside = evaluateStorage(
            bytesWritten = 800_000_000,
            nextFrameBytes = 200_000_000,
            budgetBytes = 1_000_000_000,
            usableDiskBytes = 5_000_000_000,
        )
        assertTrue(inside.proceed)

        val over = evaluateStorage(
            bytesWritten = 800_000_001,
            nextFrameBytes = 200_000_000,
            budgetBytes = 1_000_000_000,
            usableDiskBytes = 5_000_000_000,
        )
        assertFalse(over.proceed)
        assertEquals(StopReasons.STORAGE_BUDGET, over.reason)
    }

    @Test
    fun lowDiskStopsEvenWhenTheBudgetHasRoom() {
        val decision = evaluateStorage(
            bytesWritten = 0,
            nextFrameBytes = 20_000_000,
            budgetBytes = StorageBudget.DEFAULT_BUDGET_BYTES,
            usableDiskBytes = StorageBudget.DISK_RESERVE_BYTES,
        )
        assertFalse(decision.proceed)
        assertEquals("LOW_DISK", decision.reason)
    }

    @Test
    fun firstFrameIsAllowedWhenItsSizeIsUnknownAndDiskHasReserve() {
        val decision = evaluateStorage(
            bytesWritten = 0,
            nextFrameBytes = null,
            budgetBytes = StorageBudget.DEFAULT_BUDGET_BYTES,
            usableDiskBytes = 2_000_000_000,
        )
        assertTrue(decision.proceed)
    }

    @Test
    fun estimateDoesNotInventARateForAutomaticExposureOrAnUnmeasuredFileSize() {
        val camera = camera("0", facing = "BACK", raw = true, manual = true, pixels = 100 to 100).copy(
            selectedRaw = StreamSize(100, 100, 50_000_000, 200_000_000),
            exposureTimeMinNs = 1_000_000,
            exposureTimeMaxNs = 10_000_000_000,
        )
        val manual = CapturePlan(
            cameraId = "0",
            exposureMode = ExposureMode.MANUAL,
            exposureTimeNs = 1_000_000_000,
            iso = 800,
            durationMs = 60_000,
            storageBudgetBytes = 100_000_000,
        )
        val estimated = estimateCapture(camera, manual)
        assertEquals(1_200_000_000L, estimated.lowerBoundIntervalNs)
        assertEquals(50L, estimated.durationFrameUpperBound)
        assertNull(estimated.budgetFrameUpperBound)
        assertTrue(estimated.notes.any { it.contains("ignores DNG write time") })

        val auto = estimateCapture(camera, manual.copy(exposureMode = ExposureMode.AUTOMATIC, exposureTimeNs = null))
        assertNull(auto.lowerBoundIntervalNs)
    }

    @Test
    fun measuredIntervalComesFromSensorTimestampsNotTheRequestedSpacing() {
        val frames = listOf(
            frame(sequence = 1, sensor = 0L, wall = 1_000),
            frame(sequence = 2, sensor = 5_000_000_000L, wall = 7_000),
            frame(sequence = 3, sensor = null, wall = 8_000, success = false, reason = "TIMEOUT"),
        )
        val timing = analyzeFrames(frames)
        assertEquals(1, timing.sensorIntervalNs.count)
        assertEquals(5_000_000_000L, timing.sensorIntervalNs.median)
        assertEquals(6_000L, timing.wallIntervalMs.median)
        assertEquals(1, frames.count { !it.success })
        val exposure = exposureSummary(frames, requestedNs = 1_000_000_000L)
        assertEquals(1_000_000_000L, exposure.actualNs.median)
        assertEquals(0L, exposure.actualMinusRequestedNs.median)
    }

    @Test
    fun nonMonotonicSensorTimestampsAreFlagged() {
        val frames = listOf(
            frame(sequence = 1, sensor = 5_000L, wall = 1),
            frame(sequence = 2, sensor = 1_000L, wall = 2),
        )
        val timing = analyzeFrames(frames)
        assertFalse(timing.sensorTimestampsMonotonic)
        assertTrue(timing.intervalNote.contains("not monotonic"))
    }

    @Test
    fun planRejectsUnsupportedRawManualAndHybridWithoutInventingAFallback() {
        val raw = readyCamera()
        val noRaw = raw.copy(rawSensorSupported = false, selectedRaw = null)
        assertTrue(buildPlan(UserSettings(cameraId = "0"), noRaw).reason!!.contains("RAW_SENSOR"))

        val noManual = raw.copy(manualSensorSupported = false)
        val manual = buildPlan(UserSettings(cameraId = "0", exposureMode = ExposureMode.MANUAL), noManual)
        assertTrue(manual.reason!!.contains("MANUAL_SENSOR"))

        val noHybrid = buildPlan(UserSettings(cameraId = "0", exposureMode = ExposureMode.HYBRID), raw)
        assertTrue(noHybrid.reason!!.contains("Hybrid"))

        val accepted = buildPlan(
            UserSettings(cameraId = "0", exposurePreset = ExposurePresets.S_2, iso = 800, runChoice = RunChoice.QUICK_8),
            raw,
        )
        assertNotNull(accepted.plan)
        assertEquals(2_000_000_000L, accepted.plan!!.exposureTimeNs)
        assertEquals(8, accepted.plan.frameCount)
        assertNull(accepted.plan.durationMs)
    }

    @Test
    fun presetOutsideTheAdvertisedRangeIsNotAccepted() {
        val camera = readyCamera().copy(exposureTimeMaxNs = 500_000_000L)
        assertFalse(presetFits(ExposurePresets.S_8, camera))
        assertTrue(presetFits(ExposurePresets.MS_100, camera))
        val rejected = buildPlan(
            UserSettings(cameraId = "0", exposurePreset = ExposurePresets.S_8),
            camera,
        )
        assertNull(rejected.plan)
    }

    @Test
    fun snapAdjustsIsoAndIsIdempotent() {
        val camera = readyCamera().copy(isoMin = 1000, isoMax = 3200)
        val first = snapSettings(UserSettings(cameraId = "0", iso = 800), listOf(camera), "0")
        assertEquals(1000, first.settings.iso)
        assertTrue(first.note!!.contains("800"))
        val second = snapSettings(first.settings, listOf(camera), "0")
        assertEquals(first.settings, second.settings)
        assertNull(second.note)
    }

    @Test
    fun capabilityTextDoesNotFillMissingRawOrExposureStep() {
        val report = DeviceCapabilityReport(
            generatedAtEpochMs = 1_765_000_000_000,
            manufacturer = "Test",
            model = "Device",
            device = "unit",
            hardware = "unit",
            socManufacturer = null,
            socModel = null,
            sdkInt = 37,
            release = "17",
            securityPatch = null,
            cameras = listOf(
                camera("0", facing = "BACK", raw = false, manual = false, pixels = 0 to 0).copy(
                    exposureTimeMinNs = null,
                    exposureTimeMaxNs = null,
                ),
            ),
            defaultCameraId = null,
        )
        val text = CapabilityReportText.render(report)
        assertTrue(text.contains("RAW_SENSOR: not supported"))
        assertTrue(text.contains("Exposure: not advertised"))
        assertTrue(text.contains("Exposure step:"))
        assertTrue(text.contains("does not advertise an exposure-time step"))
        assertFalse(text.contains("4032x3024"))
        assertTrue(text.contains("Test Device"))
    }

    @Test
    fun permissionErrorIsNotDescribedAsAnEmptyCameraList() {
        val text = CapabilityReportText.render(
            DeviceCapabilityReport(
                generatedAtEpochMs = 0,
                manufacturer = "Test",
                model = "Device",
                device = "unit",
                hardware = "unit",
                socManufacturer = null,
                socModel = null,
                sdkInt = 37,
                release = "17",
                securityPatch = null,
                error = "Camera permission is required.",
            ),
        )
        assertTrue(text.contains("Camera permission is required."))
        assertFalse(text.contains("reported no camera IDs"))
    }

    @Test
    fun shortRunDoesNotClaimASustainedHour() {
        val notes = sustainedCaptureNotes(wallDurationMs = 8_000)
        assertTrue(notes.any { it.contains("30-minute") && it.contains("not measured") })
        assertTrue(notes.any { it.contains("60-minute") && it.contains("not measured") })
        val report = sampleBenchmark(wallDurationMs = 8_000, captured = 2, failed = 1)
        val text = BenchmarkReportText.render(report)
        assertTrue(text.contains(DROPPED_FRAME_DEFINITION))
        assertTrue(text.contains("not measured in this run"))
        assertTrue(text.contains("Device thermal status is not sensor temperature."))
        assertEquals(15.0, successfulFramesPerMinute(2, 8_000)!!, 0.001)
    }

    @Test
    fun storeKeepsRawFilesWhenASessionFinishesOrIsInterrupted() {
        val root = Files.createTempDirectory("meteorcam-store")
        val store = MeteorStore(root)
        val dir = store.allocateSession(Instant.parse("2026-12-13T00:00:00Z"), ZoneOffset.UTC)
        val raw = dir.resolve(SessionLayout.RAW_DIR).resolve("original_0001.dng")
        val tmp = dir.resolve(SessionLayout.RAW_DIR).resolve("original_0002.dng.tmp")
        Files.write(raw, byteArrayOf(1, 2, 3, 4))
        Files.write(tmp, byteArrayOf(9))
        val plan = CapturePlan(cameraId = "0", exposureMode = ExposureMode.MANUAL, exposureTimeNs = 1_000_000_000, iso = 800)
        store.writeManifest(
            dir,
            SessionManifest(
                id = dir.fileName.toString(),
                directoryName = dir.fileName.toString(),
                startedAtEpochMs = 0,
                status = SessionStatus.RUNNING,
                plan = plan,
            ),
        )
        val recovery = store.recoverInterrupted(nowEpochMs = 50)
        assertEquals(listOf(dir.fileName.toString()), recovery.interruptedIds)
        assertTrue(Files.exists(raw))
        assertEquals(4, Files.size(raw))
        assertFalse(Files.exists(tmp))
        assertTrue(recovery.removedTemporaryFiles.any { it.endsWith(".tmp") })

        val finished = store.listSessions().single()
        assertEquals(SessionStatus.INTERRUPTED, finished.manifest.status)
        assertEquals(1, finished.rawFileCount)
        store.writeManifest(dir, finished.manifest.copy(status = SessionStatus.COMPLETED, stopReason = StopReasons.FRAME_COUNT))
        assertTrue(Files.exists(raw))
        assertEquals(4, Files.size(raw))
        assertTrue(Files.isDirectory(dir.resolve(SessionLayout.MASTER_DIR)))
        assertTrue(Files.isDirectory(dir.resolve(SessionLayout.CANDIDATES_DIR)))
    }

    @Test
    fun deletingADarkRemovesOnlyThatMasterFolder() {
        val root = Files.createTempDirectory("meteorcam-dark-delete")
        val store = MeteorStore(root)
        store.prepare()
        val dark = store.allocateDark(Instant.parse("2026-12-21T00:00:00Z"), java.time.ZoneOffset.UTC)
        Files.write(dark.resolve("master.f32"), byteArrayOf(1, 2, 3, 4))
        assertTrue(Files.isDirectory(dark))
        assertTrue(store.deleteDark(dark.fileName.toString()))
        assertFalse(Files.exists(dark))
        assertFalse(store.deleteDark("../Sessions"))
    }

    @Test
    fun byteLabelsUseDecimalUnits() {
        assertEquals("500.0 MB", formatBytes(StorageBudget.PREFERRED_BYTES))
        assertEquals("1.00 GB", formatBytes(StorageBudget.DEFAULT_BUDGET_BYTES))
    }

    @Test
    fun throughputUsesMeasuredWriteTime() {
        val frames = listOf(
            frame(sequence = 1, sensor = 0, wall = 0).copy(fileSizeBytes = 2_000_000, writeDurationNs = 500_000_000),
        )
        val throughput = writeThroughputBytesPerSecond(frames)
        assertEquals(4_000_000.0, throughput!!, 1.0)
        assertEquals(800L, isoSummary(frames, requested = 800).actual.median)
    }

    private fun frame(
        sequence: Int,
        sensor: Long?,
        wall: Long,
        success: Boolean = true,
        reason: String? = null,
    ) = FrameRecord(
        sequenceNumber = sequence,
        cameraId = "0",
        success = success,
        failureReason = reason,
        wallStartEpochMs = wall,
        wallEndEpochMs = wall + 10,
        requestedExposureNs = 1_000_000_000,
        actualExposureNs = if (success) 1_000_000_000 else null,
        requestedIso = 800,
        actualIso = if (success) 800 else null,
        sensorTimestampNs = sensor,
        fileSizeBytes = if (success) 10 else 0,
        writeDurationNs = if (success) 20 else 0,
        captureWaitNs = if (success) 30 else 0,
    )

    private fun camera(
        id: String,
        facing: String,
        raw: Boolean,
        manual: Boolean,
        pixels: Pair<Int, Int>,
    ) = CameraCapability(
        cameraId = id,
        lensFacing = facing,
        rawSensorSupported = raw,
        manualSensorSupported = manual,
        pixelArrayWidth = pixels.first,
        pixelArrayHeight = pixels.second,
        exposureTimeMinNs = 100_000L,
        exposureTimeMaxNs = 30_000_000_000L,
        isoMin = 50,
        isoMax = 3200,
        exposureRequestKeyPresent = manual,
        sensitivityRequestKeyPresent = manual,
        selectedRaw = if (raw) StreamSize(pixels.first, pixels.second, 30_000_000, 0) else null,
        awbModes = listOf("AUTO"),
    )

    private fun readyCamera() = camera("0", "BACK", raw = true, manual = true, pixels = 2000 to 1500).copy(
        hybridExposureSupported = false,
        rawJpegCombination = CombinationProbe(CombinationStatus.NOT_PROBED, "Not probed."),
    )

    @Test
    fun viewMeterBecomesTheCaptureExposureWithoutRoundingAwayAShortReading() {
        val camera = readyCamera()
        val snap = applyViewMeter(
            UserSettings(exposureMode = ExposureMode.AUTOMATIC, iso = 800),
            camera,
            ViewMeter(exposureTimeNs = 8_300_000L, iso = 214),
        )
        assertTrue(snap.applied)
        assertEquals(ExposureMode.MANUAL, snap.settings.exposureMode)
        assertEquals(ExposurePresets.CUSTOM, snap.settings.exposurePreset)
        assertEquals(8_300_000L, snap.settings.lockedExposureNs)
        assertEquals(214, snap.settings.iso)
        val plan = buildPlan(snap.settings, camera)
        assertEquals(8_300_000L, plan.plan?.exposureTimeNs)
        assertEquals(214, plan.plan?.iso)
    }

    @Test
    fun viewMeterClampsIsoAndExposureToTheAdvertisedRange() {
        val camera = readyCamera()
        val snap = applyViewMeter(
            UserSettings(),
            camera,
            ViewMeter(exposureTimeNs = 60_000_000_000L, iso = 9000),
        )
        assertTrue(snap.applied)
        assertEquals(camera.exposureTimeMaxNs, snap.settings.lockedExposureNs)
        assertEquals(3200, snap.settings.iso)
        assertTrue(snap.note!!.contains("clamped"))
        assertTrue(snap.note!!.contains("9000"))
        val meter = clampViewMeter(ViewMeter(exposureTimeNs = 60_000_000_000L, iso = 9000), camera)
        assertEquals(camera.exposureTimeMaxNs, meter.exposureTimeNs)
        assertEquals(3200, meter.iso)
    }

    @Test
    fun shortRunFitsWhenTheMeasuredDngAndDiskCanHoldIt() {
        val space = sessionSpace(
            frameCount = 8,
            durationMs = null,
            pipelineLowerBoundNs = 1_000_000_000L,
            measuredIntervalNs = 2_300_000_000L,
            frameBytes = 24_411_300L,
            measuredSize = true,
            budgetBytes = StorageBudget.DEFAULT_BUDGET_BYTES,
            usableDiskBytes = 2_500_000_000L,
            keepAllRaw = false,
            untilStop = false,
        )
        assertTrue(space.allowed)
        assertEquals(8L, space.framesRequested)
        assertTrue(space.bytesRequested!! < 100_000_000L)
        assertTrue(space.notes.any { it.contains("one float image") })
    }

    @Test
    fun thirtyMinuteRunIsBlockedWhenTheBudgetCannotHoldTheTemporaryRaws() {
        val space = sessionSpace(
            frameCount = null,
            durationMs = 30 * 60_000L,
            pipelineLowerBoundNs = 1_000_000_000L,
            measuredIntervalNs = 2_300_000_000L,
            frameBytes = 24_411_300L,
            measuredSize = true,
            budgetBytes = StorageBudget.DEFAULT_BUDGET_BYTES,
            usableDiskBytes = 3_000_000_000L,
            keepAllRaw = true,
            untilStop = false,
        )
        assertFalse(space.allowed)
        assertEquals(782L, space.framesRequested)
        assertTrue(space.reason!!.contains("storage budget"))
    }

    @Test
    fun thirtyMinuteProgressiveRunFitsInTheStackFile() {
        val space = sessionSpace(
            frameCount = null,
            durationMs = 30 * 60_000L,
            pipelineLowerBoundNs = 1_000_000_000L,
            measuredIntervalNs = 2_300_000_000L,
            frameBytes = 24_411_300L,
            measuredSize = true,
            budgetBytes = StorageBudget.DEFAULT_BUDGET_BYTES,
            usableDiskBytes = 3_000_000_000L,
            keepAllRaw = false,
            untilStop = false,
            rawWidth = 4032,
            rawHeight = 3024,
        )
        assertTrue(space.allowed)
        assertEquals(4032L * 3024L * 4L, space.bytesRequested)
        assertTrue(space.notes.any { it.contains("drops that frame") })
    }

    @Test
    fun runIsBlockedWhenFreeDiskCannotHoldTheRequest() {
        val space = sessionSpace(
            frameCount = null,
            durationMs = 3 * 60_000L,
            pipelineLowerBoundNs = 1_000_000_000L,
            measuredIntervalNs = 2_300_000_000L,
            frameBytes = 24_411_300L,
            measuredSize = true,
            budgetBytes = 4_000_000_000L,
            usableDiskBytes = 1_000_000_000L,
            keepAllRaw = true,
            untilStop = false,
        )
        assertFalse(space.allowed)
        assertTrue(space.reason!!.contains("Usable disk"))
    }

    @Test
    fun untilStopIsAllowedWhenTheBudgetFitsOnDisk() {
        val space = sessionSpace(
            frameCount = null,
            durationMs = null,
            pipelineLowerBoundNs = 1_000_000_000L,
            measuredIntervalNs = null,
            frameBytes = 24_411_300L,
            measuredSize = true,
            budgetBytes = StorageBudget.DEFAULT_BUDGET_BYTES,
            usableDiskBytes = 2_000_000_000L,
            keepAllRaw = true,
            untilStop = true,
        )
        assertTrue(space.allowed)
        assertTrue(space.bytesRequested!! > StorageBudget.DEFAULT_BUDGET_BYTES)
    }

    @Test
    fun unmeasuredRawSizeComesFromSixteenBitDimensions() {
        assertEquals(4_032L * 3_024L * 2L + 65_536L, assumedRawBytes(4032, 3024))
        assertEquals(0L, assumedRawBytes(0, 3024))
    }

    @Test
    fun usableBytesSurvivesWhenNioFileStoreIsBlocked() {
        val root = Files.createTempDirectory("meteorcam-space")
        val blocked = queryUsableBytes(root) { throw SecurityException("getFileStore") }
        assertTrue(blocked > 0)
        assertTrue(MeteorStore(root).usableBytes() >= 0)
    }

    private fun sampleBenchmark(wallDurationMs: Long, captured: Int, failed: Int) = BenchmarkReport(
        sessionId = "Session_2026_12_13_001",
        cameraId = "0",
        generatedAtEpochMs = 0,
        plan = CapturePlan("0", ExposureMode.MANUAL, 1_000_000_000, 800, frameCount = 8),
        stopReason = StopReasons.FRAME_COUNT,
        wallDurationMs = wallDurationMs,
        capturedFrames = captured,
        failedFrames = failed,
        droppedFrames = failed,
        successfulFramesPerMinute = successfulFramesPerMinute(captured, wallDurationMs),
        timing = TimingSummary(
            sensorIntervalNs = LongStats(0),
            wallIntervalMs = LongStats(0),
            captureWaitNs = LongStats(0),
            writeNs = LongStats(0),
            sensorTimestampsMonotonic = true,
            intervalNote = "Not enough successful frames to measure an interval.",
        ),
        exposure = ExposureSummary(1_000_000_000, LongStats(0), LongStats(0)),
        iso = IsoSummary(800, LongStats(0)),
        storage = StorageSummary(0, LongStats(0), null, 1_000, StorageBudget.DEFAULT_BUDGET_BYTES),
        sensorTemperature = "not advertised in available capture result keys",
        notes = sustainedCaptureNotes(wallDurationMs),
    )
}
