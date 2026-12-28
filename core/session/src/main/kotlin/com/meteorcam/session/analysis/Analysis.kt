package com.meteorcam.session.analysis

import com.meteorcam.session.model.CameraCapability
import com.meteorcam.session.model.CapturePlan
import com.meteorcam.session.model.CombinationStatus
import com.meteorcam.session.model.ExposureMode
import com.meteorcam.session.model.ExposurePresets
import com.meteorcam.session.model.ExposureSummary
import com.meteorcam.session.model.FrameRecord
import com.meteorcam.session.model.IsoSummary
import com.meteorcam.session.model.LongStats
import com.meteorcam.session.model.RunChoice
import com.meteorcam.session.model.FrameMeasurement
import com.meteorcam.session.model.StorageBudget
import com.meteorcam.session.report.formatBytes
import com.meteorcam.session.model.StreamSize
import com.meteorcam.session.model.TimingSummary
import com.meteorcam.session.model.UserSettings
import java.time.LocalDate
import kotlin.math.max
import kotlin.math.roundToLong

fun sessionDirectoryName(date: LocalDate, existingNames: Set<String>, label: String = "Session"): String {
    val prefix = "${label}_%04d_%02d_%02d_".format(date.year, date.monthValue, date.dayOfMonth)
    val used = existingNames.mapNotNull { name ->
        if (!name.startsWith(prefix)) return@mapNotNull null
        name.removePrefix(prefix).toIntOrNull()
    }
    val next = (used.maxOrNull() ?: 0) + 1
    return prefix + "%03d".format(next)
}

fun rawFileName(sequence: Int): String = "original_%04d.dng".format(sequence)

fun jpegFileName(sequence: Int): String = "original_%04d.jpg".format(sequence)

fun selectDefaultCamera(cameras: List<CameraCapability>): String? {
    val usable = cameras.filter { it.error == null }
    val backs = usable.filter { it.lensFacing == "BACK" }
    val pool = if (backs.isNotEmpty()) backs else usable
    return pool.firstOrNull { it.rawSensorSupported && it.manualSensorSupported }?.cameraId
        ?: pool.firstOrNull { it.rawSensorSupported }?.cameraId
        ?: pool.maxByOrNull { pixelCount(it) }?.cameraId
}

private fun pixelCount(camera: CameraCapability): Long {
    val w = camera.pixelArrayWidth ?: return 0
    val h = camera.pixelArrayHeight ?: return 0
    return w.toLong() * h.toLong()
}

fun chooseLargest(sizes: List<StreamSize>): StreamSize? =
    sizes.maxWithOrNull(compareBy<StreamSize> { it.width.toLong() * it.height.toLong() }.thenBy { it.width })

fun choosePreviewSize(sizes: List<StreamSize>): StreamSize? {
    if (sizes.isEmpty()) return null
    val target = 4.0 / 3.0
    fun aspect(size: StreamSize) = size.width.toDouble() / size.height.toDouble().coerceAtLeast(1.0)
    fun longSide(size: StreamSize) = maxOf(size.width, size.height)
    val comfortable = sizes.filter { longSide(it) in 1280..1920 }
    val pool = if (comfortable.isNotEmpty()) comfortable else sizes.filter { longSide(it) <= 1920 }.ifEmpty { sizes }
    val bestError = pool.minOf { kotlin.math.abs(aspect(it) - target) }
    return pool.filter { kotlin.math.abs(aspect(it) - target) <= bestError + 0.03 }
        .maxByOrNull { it.width.toLong() * it.height.toLong() }
}

data class StorageDecision(
    val proceed: Boolean,
    val reason: String? = null,
    val notes: List<String> = emptyList(),
)

fun evaluateStorage(
    bytesWritten: Long,
    nextFrameBytes: Long?,
    budgetBytes: Long,
    usableDiskBytes: Long,
    reserveBytes: Long = StorageBudget.DISK_RESERVE_BYTES,
): StorageDecision {
    val notes = mutableListOf<String>()
    if (usableDiskBytes < 0) {
        notes += "Usable disk space could not be read. The disk-reserve check was skipped."
    } else if (nextFrameBytes == null) {
        if (usableDiskBytes <= reserveBytes) {
            return StorageDecision(false, "LOW_DISK", notes + "Usable disk is inside the reserve.")
        }
    } else if (usableDiskBytes < reserveBytes + nextFrameBytes) {
        return StorageDecision(false, "LOW_DISK", notes)
    }
    if (nextFrameBytes != null && bytesWritten > budgetBytes - nextFrameBytes) {
        return StorageDecision(false, "STORAGE_BUDGET", notes)
    }
    return StorageDecision(true, notes = notes)
}

data class CaptureEstimate(
    val lowerBoundIntervalNs: Long?,
    val intervalWithMeasuredWriteNs: Long?,
    val durationFrameUpperBound: Long?,
    val budgetFrameUpperBound: Long?,
    val plannedFrameCount: Int?,
    val notes: List<String>,
)

fun estimateCapture(
    camera: CameraCapability,
    plan: CapturePlan,
    measuredFrameBytes: Long? = null,
    measuredWriteNs: Long? = null,
): CaptureEstimate {
    val notes = mutableListOf<String>()
    val raw = camera.selectedRaw
    val exposure = plan.exposureTimeNs
    val lower = if (exposure == null) {
        notes += "Automatic exposure has no fixed interval. The achieved interval is measured from capture timestamps."
        null
    } else if (raw == null) {
        notes += "No RAW size is selected, so the pipeline interval cannot be estimated."
        null
    } else {
        max(exposure, raw.minFrameDurationNs) + raw.stallDurationNs
    }
    if (lower != null && measuredWriteNs == null) {
        notes += "The interval above is a lower bound from the requested exposure and the advertised stall. It ignores DNG write time."
    }
    val withWrite = if (lower != null && measuredWriteNs != null) lower + measuredWriteNs else null
    val durationBound = if (lower != null && plan.durationMs != null && lower > 0) {
        (plan.durationMs * 1_000_000L) / lower
    } else {
        null
    }
    if (plan.durationMs != null && measuredWriteNs == null && exposure != null) {
        notes += "The duration frame count is an upper bound. Write latency will reduce the number of frames."
    }
    val budgetBound = if (!plan.keepAllRaw) {
        notes += if (plan.keepStackedRaw) {
            "Keep every RAW is off. The storage budget does not limit this run. Disk use is the one stack file."
        } else {
            "Keep every RAW is off. The storage budget does not limit this run. The stacked mean is dropped after the preview JPEG is written."
        }
        null
    } else if (measuredFrameBytes != null && measuredFrameBytes > 0) {
        plan.storageBudgetBytes / measuredFrameBytes
    } else {
        notes += "Storage use cannot be estimated until a DNG file size has been measured."
        null
    }
    if (plan.frameCount != null) {
        notes += "This run stops after ${plan.frameCount} attempts. That count is a limit, not a measured rate."
    }
    return CaptureEstimate(
        lowerBoundIntervalNs = lower,
        intervalWithMeasuredWriteNs = withWrite,
        durationFrameUpperBound = durationBound,
        budgetFrameUpperBound = budgetBound,
        plannedFrameCount = plan.frameCount,
        notes = notes,
    )
}

fun longStats(values: List<Long>): LongStats {
    if (values.isEmpty()) return LongStats(count = 0)
    val sorted = values.sorted()
    val median = if (sorted.size % 2 == 1) {
        sorted[sorted.size / 2]
    } else {
        val a = sorted[sorted.size / 2 - 1]
        val b = sorted[sorted.size / 2]
        a + (b - a) / 2
    }
    return LongStats(
        count = sorted.size,
        min = sorted.first(),
        median = median,
        max = sorted.last(),
    )
}

fun analyzeFrames(frames: List<FrameRecord>): TimingSummary {
    val successful = frames.filter { it.success }
    val sensorDeltas = mutableListOf<Long>()
    val wallDeltas = mutableListOf<Long>()
    for (index in 0 until frames.lastIndex) {
        val current = frames[index]
        val next = frames[index + 1]
        if (!current.success || !next.success) continue
        val startTs = current.sensorTimestampNs
        val endTs = next.sensorTimestampNs
        if (startTs != null && endTs != null) sensorDeltas += endTs - startTs
        wallDeltas += next.wallStartEpochMs - current.wallStartEpochMs
    }
    val timestamps = successful.mapNotNull { it.sensorTimestampNs }
    val monotonic = timestamps.zipWithNext().all { (a, b) -> b > a }
    val note = when {
        successful.size < 2 -> "Not enough successful frames to measure an interval."
        timestamps.size < successful.size ->
            "Some successful frames had no sensor timestamp. Wall-clock spacing is reported separately."
        !monotonic -> "Sensor timestamps were not monotonic in capture order."
        else -> "Intervals are differences between consecutive successful frames, in capture order."
    }
    return TimingSummary(
        sensorIntervalNs = longStats(sensorDeltas),
        wallIntervalMs = longStats(wallDeltas),
        captureWaitNs = longStats(successful.map { it.captureWaitNs }),
        writeNs = longStats(successful.map { it.writeDurationNs }),
        sensorTimestampsMonotonic = monotonic,
        intervalNote = note,
    )
}

fun exposureSummary(frames: List<FrameRecord>, requestedNs: Long?): ExposureSummary {
    val actual = frames.filter { it.success }.mapNotNull { it.actualExposureNs }
    val delta = if (requestedNs == null) {
        emptyList()
    } else {
        actual.map { it - requestedNs }
    }
    return ExposureSummary(
        requestedNs = requestedNs,
        actualNs = longStats(actual),
        actualMinusRequestedNs = longStats(delta),
    )
}

fun isoSummary(frames: List<FrameRecord>, requested: Int?): IsoSummary {
    val actual = frames.filter { it.success }.mapNotNull { it.actualIso?.toLong() }
    return IsoSummary(requested = requested, actual = longStats(actual))
}

fun writeThroughputBytesPerSecond(frames: List<FrameRecord>): Double? {
    val written = frames.filter { it.success }
    val bytes = written.sumOf { it.fileSizeBytes }
    val nanos = written.sumOf { it.writeDurationNs }
    if (bytes <= 0 || nanos <= 0) return null
    return bytes / (nanos / 1_000_000_000.0)
}

fun successfulFramesPerMinute(capturedFrames: Int, wallDurationMs: Long): Double? {
    if (capturedFrames <= 0 || wallDurationMs <= 0) return null
    return capturedFrames / (wallDurationMs / 60_000.0)
}

fun sustainedCaptureNotes(wallDurationMs: Long): List<String> {
    val notes = mutableListOf<String>()
    if (wallDurationMs >= 30 * 60_000L) {
        notes += "Sustained 30-minute capture: this run stayed open for ${formatDuration(wallDurationMs)}."
    } else {
        notes += "Sustained 30-minute capture: not measured in this run."
    }
    if (wallDurationMs >= 60 * 60_000L) {
        notes += "Sustained 60-minute capture: this run stayed open for ${formatDuration(wallDurationMs)}."
    } else {
        notes += "Sustained 60-minute capture: not measured in this run."
    }
    return notes
}

fun formatDuration(ms: Long): String {
    val totalSeconds = ms / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds) else "%d:%02d".format(minutes, seconds)
}

data class PlanBuild(
    val plan: CapturePlan? = null,
    val reason: String? = null,
) {
    val accepted: Boolean get() = plan != null
}

/** Older saves used one exposure mode. Those still mean both shutter and ISO follow the scene. */
fun shutterFollowsScene(settings: UserSettings): Boolean {
    if (settings.exposureMode == ExposureMode.AUTOMATIC && !settings.shutterAuto && !settings.isoAuto) return true
    return settings.shutterAuto
}

fun isoFollowsScene(settings: UserSettings): Boolean {
    if (settings.exposureMode == ExposureMode.AUTOMATIC && !settings.shutterAuto && !settings.isoAuto) return true
    return settings.isoAuto
}

fun toggleShutterAuto(settings: UserSettings, meter: ViewMeter?): UserSettings {
    val isoAuto = isoFollowsScene(settings)
    return if (shutterFollowsScene(settings)) {
        val ns = meter?.exposureTimeNs
        settings.copy(
            shutterAuto = false,
            isoAuto = isoAuto,
            exposureMode = ExposureMode.MANUAL,
            exposurePreset = if (ns != null) ExposurePresets.CUSTOM else settings.exposurePreset,
            lockedExposureNs = ns ?: settings.lockedExposureNs,
            customExposureMs = ns?.let { (it / 1_000_000L).coerceAtLeast(1L) } ?: settings.customExposureMs,
        )
    } else {
        settings.copy(
            shutterAuto = true,
            isoAuto = isoAuto,
            exposureMode = if (isoAuto) ExposureMode.AUTOMATIC else ExposureMode.MANUAL,
        )
    }
}

fun toggleIsoAuto(settings: UserSettings, meter: ViewMeter?): UserSettings {
    val shutterAuto = shutterFollowsScene(settings)
    return if (isoFollowsScene(settings)) {
        settings.copy(
            shutterAuto = shutterAuto,
            isoAuto = false,
            exposureMode = ExposureMode.MANUAL,
            iso = meter?.iso ?: settings.iso,
        )
    } else {
        settings.copy(
            shutterAuto = shutterAuto,
            isoAuto = true,
            exposureMode = if (shutterAuto) ExposureMode.AUTOMATIC else ExposureMode.MANUAL,
        )
    }
}

fun lockShutter(settings: UserSettings, exposureNs: Long): UserSettings {
    return settings.copy(
        shutterAuto = false,
        isoAuto = isoFollowsScene(settings),
        exposureMode = ExposureMode.MANUAL,
        exposurePreset = ExposurePresets.CUSTOM,
        lockedExposureNs = exposureNs,
        customExposureMs = (exposureNs / 1_000_000L).coerceAtLeast(1L),
    )
}

fun lockIso(settings: UserSettings, iso: Int): UserSettings {
    return settings.copy(
        shutterAuto = shutterFollowsScene(settings),
        isoAuto = false,
        exposureMode = ExposureMode.MANUAL,
        iso = iso,
    )
}

/**
 * Values for one capture. A side that follows the scene is filled from the meter.
 * The saved controls are left unchanged.
 */
fun settingsForCapture(settings: UserSettings, meter: ViewMeter?): UserSettings {
    val shutterAuto = shutterFollowsScene(settings)
    val isoAuto = isoFollowsScene(settings)
    if (shutterAuto && isoAuto) {
        return settings.copy(shutterAuto = true, isoAuto = true, exposureMode = ExposureMode.AUTOMATIC)
    }
    if (settings.exposureMode == ExposureMode.HYBRID) return settings
    val ns = if (shutterAuto) meter?.exposureTimeNs else null
    val iso = if (isoAuto) meter?.iso else null
    return settings.copy(
        shutterAuto = false,
        isoAuto = false,
        exposureMode = ExposureMode.MANUAL,
        exposurePreset = if (ns != null) ExposurePresets.CUSTOM else settings.exposurePreset,
        lockedExposureNs = ns ?: settings.lockedExposureNs,
        customExposureMs = ns?.let { (it / 1_000_000L).coerceAtLeast(1L) } ?: settings.customExposureMs,
        iso = iso ?: settings.iso,
    )
}

/**
 * Exposure and ISO for one run. A side that follows the scene is filled from the meter.
 * When both follow, the run still locks both so every frame matches one master dark.
 * The controls on screen are left unchanged.
 */
fun lockedCaptureSettings(settings: UserSettings, meter: ViewMeter?): UserSettings {
    val base = settingsForCapture(settings, meter)
    if (base.exposureMode != ExposureMode.AUTOMATIC) return base
    val exposureNs = meter?.exposureTimeNs ?: return base
    val iso = meter.iso
    return base.copy(
        exposureMode = ExposureMode.MANUAL,
        shutterAuto = false,
        isoAuto = false,
        exposurePreset = ExposurePresets.CUSTOM,
        lockedExposureNs = exposureNs,
        customExposureMs = (exposureNs / 1_000_000L).coerceAtLeast(1L),
        iso = iso,
    )
}

fun resolveExposureNs(settings: UserSettings, camera: CameraCapability): Long? {
    if (shutterFollowsScene(settings) && isoFollowsScene(settings)) return null
    return when (settings.exposurePreset) {
        ExposurePresets.DEVICE_MAX -> camera.exposureTimeMaxNs
        ExposurePresets.CUSTOM -> settings.lockedExposureNs ?: settings.customExposureMs * 1_000_000L
        else -> ExposurePresets.labeledNs[settings.exposurePreset]
    }
}

fun presetFits(preset: String, camera: CameraCapability): Boolean {
    val min = camera.exposureTimeMinNs
    val max = camera.exposureTimeMaxNs
    if (min == null || max == null || max < min) return false
    return when (preset) {
        ExposurePresets.DEVICE_MAX -> true
        ExposurePresets.CUSTOM -> true
        else -> {
            val ns = ExposurePresets.labeledNs[preset] ?: return false
            ns in min..max
        }
    }
}

fun buildPlan(settings: UserSettings, camera: CameraCapability?): PlanBuild {
    if (camera == null) return PlanBuild(reason = "This device has not been inspected yet.")
    if (camera.error != null) return PlanBuild(reason = "Camera ${camera.cameraId} could not be inspected: ${camera.error}")
    if (!camera.rawSensorSupported) {
        return PlanBuild(reason = "Camera ${camera.cameraId} does not advertise RAW_SENSOR. Capture was not started.")
    }
    if (camera.selectedRaw == null) {
        return PlanBuild(reason = "Camera ${camera.cameraId} advertises RAW_SENSOR but has no standard RAW size to capture.")
    }
    val exposure = resolveExposureNs(settings, camera)
    if (settings.exposureMode != ExposureMode.AUTOMATIC) {
        val min = camera.exposureTimeMinNs
        val max = camera.exposureTimeMaxNs
        if (exposure == null || min == null || max == null || exposure !in min..max) {
            return PlanBuild(reason = "The selected exposure is outside the range this camera advertises.")
        }
        val maxFrame = camera.maxFrameDurationNs
        if (maxFrame != null && exposure > maxFrame) {
            return PlanBuild(reason = "The selected exposure is longer than SENSOR_INFO_MAX_FRAME_DURATION.")
        }
    }
    val iso = if (settings.exposureMode == ExposureMode.MANUAL) settings.iso else null
    if (settings.exposureMode == ExposureMode.MANUAL) {
        if (!camera.manualSensorSupported) {
            return PlanBuild(reason = "Camera ${camera.cameraId} does not advertise MANUAL_SENSOR.")
        }
        val minIso = camera.isoMin
        val maxIso = camera.isoMax
        if (iso == null || minIso == null || maxIso == null || iso !in minIso..maxIso) {
            return PlanBuild(reason = "ISO ${settings.iso} is outside the sensitivity range this camera advertises.")
        }
        if (!camera.exposureRequestKeyPresent || !camera.sensitivityRequestKeyPresent) {
            return PlanBuild(reason = "Manual exposure was not started because the capture request keys are not advertised.")
        }
    }
    if (settings.exposureMode == ExposureMode.HYBRID && !camera.hybridExposureSupported) {
        return PlanBuild(
            reason = "Hybrid exposure is not advertised on this camera. " +
                "CONTROL_AE_PRIORITY_MODE sensor-exposure-time priority is unavailable.",
        )
    }
    val minFocus = camera.minimumFocusDistanceDiopters
    if (minFocus != null && settings.focusDiopters !in 0f..minFocus) {
        return PlanBuild(reason = "Focus distance is outside 0 and the advertised minimum focus distance.")
    }
    if (settings.awbMode == "OFF" && !camera.awbOffOffered) {
        return PlanBuild(
            reason = "AWB off is advertised, but this build does not apply a calibrated color-correction matrix, so it was not used.",
        )
    }
    if (camera.awbModes.isNotEmpty() && settings.awbMode !in camera.awbModes) {
        return PlanBuild(reason = "White balance ${settings.awbMode} is not advertised for this camera.")
    }
    val jpegSupported = camera.rawJpegCombination.status != CombinationStatus.UNSUPPORTED
    if (settings.saveJpeg && !jpegSupported) {
        return PlanBuild(reason = "RAW plus JPEG was probed as unsupported on this camera.")
    }
    val stacking = settings.astroEnabled && settings.stackingEnabled
    val timelapse = settings.astroEnabled && settings.timelapseEnabled
    val singleShot = !stacking && !timelapse
    if (settings.storageBudgetBytes < 1_000_000L) {
        return PlanBuild(reason = "The storage budget is below 1 MB.")
    }
    if (settings.runChoice !in RunChoice.all) {
        return PlanBuild(reason = "Unknown run length.")
    }
    val frameCount = when {
        singleShot -> 1
        else -> RunChoice.frameCount(settings.runChoice)
    }
    val duration = if (singleShot) {
        null
    } else {
        RunChoice.durationMs(settings.runChoice)
    }
    return PlanBuild(
        plan = CapturePlan(
            cameraId = camera.cameraId,
            exposureMode = settings.exposureMode,
            exposureTimeNs = exposure,
            iso = iso,
            focusDistanceDiopters = settings.focusDiopters,
            focusAuto = settings.focusAuto && lensSupportsAutoFocus(camera.afModes),
            awbMode = settings.awbMode,
            durationMs = duration,
            frameCount = frameCount,
            storageBudgetBytes = settings.storageBudgetBytes,
            saveJpeg = settings.saveJpeg || (singleShot && jpegSupported),
            keepAllRaw = settings.keepAllRaw,
            keepStackedRaw = settings.keepStackedRaw,
            processBufferFrames = com.meteorcam.session.stack.clampBufferFrames(settings.processBufferFrames),
            galleryRelativePath = com.meteorcam.session.model.GalleryLocation.sanitize(settings.galleryRelativePath),
            stackingEnabled = stacking,
            timelapseEnabled = timelapse,
            timelapseFps = settings.timelapseFps.coerceIn(0, 8),
            timelapsePlaybackFps = settings.timelapsePlaybackFps.coerceIn(1, 60),
            safeCompute = settings.safeCompute,
        ),
    )
}

/**
 * Milliseconds to wait after a frame so the timelapse hits [fps] frames each second.
 * The shutter already occupies part of that second. 0 fps means no extra wait.
 */
/** Short clips play at 10 frames a second so a handful of exposures is still watchable. */
fun timelapsePlaybackFpsFor(requested: Int, frameCount: Int?): Int {
    val fps = requested.coerceIn(1, 60)
    val frames = frameCount ?: return fps
    if (frames <= 0) return fps
    return if (frames.toFloat() / fps < 2f) minOf(fps, 10) else fps
}

fun timelapseGapMs(fps: Int, exposureNs: Long?): Long {
    if (fps <= 0) return 0L
    val periodMs = 1_000L / fps.coerceAtLeast(1)
    val exposureMs = (exposureNs ?: 0L) / 1_000_000L
    return (periodMs - exposureMs).coerceAtLeast(0L)
}

/** 16-bit RAW samples plus a 64 KB allowance for the DNG header. */
fun assumedRawBytes(width: Int, height: Int): Long {
    if (width <= 0 || height <= 0) return 0L
    return width.toLong() * height.toLong() * 2L + 65_536L
}

data class SessionSpace(
    val allowed: Boolean,
    val frameBytes: Long,
    val measuredSize: Boolean,
    val framesRequested: Long?,
    val bytesRequested: Long?,
    val reason: String? = null,
    val notes: List<String> = emptyList(),
)

/**
 * Decides whether the requested run can be stored before capture starts.
 * A timed run must fit in both the storage budget and free disk. Until-stop
 * is limited by the budget, so it only has to fit that budget on disk.
 */
fun sessionSpace(
    frameCount: Int?,
    durationMs: Long?,
    pipelineLowerBoundNs: Long?,
    measuredIntervalNs: Long?,
    frameBytes: Long,
    measuredSize: Boolean,
    budgetBytes: Long,
    usableDiskBytes: Long?,
    keepAllRaw: Boolean,
    untilStop: Boolean,
    reserveBytes: Long = StorageBudget.DISK_RESERVE_BYTES,
    bufferFrames: Int = 3,
    rawWidth: Int = 0,
    rawHeight: Int = 0,
): SessionSpace {
    val notes = mutableListOf<String>()
    if (measuredSize) {
        notes += "Each DNG is ${formatBytes(frameBytes)}, measured from the last saved frame."
    } else if (frameBytes > 0) {
        notes += "Each DNG is estimated at ${formatBytes(frameBytes)} from the RAW dimensions (16-bit samples plus a 64 KB header). A saved frame replaces this estimate."
    }
    val spacing = measuredIntervalNs ?: pipelineLowerBoundNs
    if (measuredIntervalNs != null) {
        notes += "The frame count uses the last measured capture interval."
    } else if (pipelineLowerBoundNs != null && durationMs != null) {
        notes += "No capture interval has been measured, so the frame count is an upper bound from the exposure alone."
    }
    val buffer = com.meteorcam.session.stack.clampBufferFrames(bufferFrames)
    val pixels = if (rawWidth > 0 && rawHeight > 0) {
        rawWidth.toLong() * rawHeight.toLong()
    } else if (frameBytes > 65_536L) {
        (frameBytes - 65_536L) / 2L
    } else {
        0L
    }
    val stackBytes = pixels * 4L
    if (keepAllRaw) {
        notes += "Keep every RAW is on. The DNG files stay after capture, in addition to the stack."
    } else {
        notes += "Keep every RAW is off. Each frame is calibrated, added to the running stack, and released. " +
            "Up to $buffer frames wait in memory (${formatBytes(buffer * frameBytes.coerceAtLeast(0L))}). " +
            "A full buffer drops that frame from the stack and capture continues."
        notes += "Disk use for the stack is ${formatBytes(stackBytes)}, one float image, not one file per frame."
    }
    if (frameBytes <= 0L) {
        return SessionSpace(
            allowed = false,
            frameBytes = frameBytes,
            measuredSize = measuredSize,
            framesRequested = null,
            bytesRequested = null,
            reason = "The RAW file size is unknown, so capture was not started.",
            notes = notes,
        )
    }
    val requested = when {
        frameCount != null -> frameCount.toLong()
        durationMs != null && spacing != null && spacing > 0L -> (durationMs * 1_000_000L) / spacing
        else -> null
    }
    val bytesRequested = when {
        !keepAllRaw -> stackBytes
        requested != null -> requested * frameBytes + stackBytes
        untilStop -> budgetBytes + stackBytes
        else -> null
    }
    if (!keepAllRaw && stackBytes <= 0L) {
        return SessionSpace(
            allowed = false,
            frameBytes = frameBytes,
            measuredSize = measuredSize,
            framesRequested = requested,
            bytesRequested = null,
            reason = "The stack size could not be estimated from the RAW dimensions.",
            notes = notes,
        )
    }
    if (bytesRequested == null) {
        return SessionSpace(
            allowed = false,
            frameBytes = frameBytes,
            measuredSize = measuredSize,
            framesRequested = requested,
            bytesRequested = null,
            reason = "The storage required for this run could not be estimated.",
            notes = notes,
        )
    }
    if (keepAllRaw) {
        notes += "Temporary RAW space for this request: ${formatBytes(bytesRequested)}."
    }
    if (keepAllRaw && !untilStop && requested != null && requested * frameBytes > budgetBytes) {
        val fit = budgetBytes / frameBytes
        return SessionSpace(
            allowed = false,
            frameBytes = frameBytes,
            measuredSize = measuredSize,
            framesRequested = requested,
            bytesRequested = bytesRequested,
            reason = "This run needs ${formatBytes(bytesRequested)} of temporary RAW space. " +
                "The storage budget is ${formatBytes(budgetBytes)}, about $fit frames. Capture was not started.",
            notes = notes,
        )
    }
    if (usableDiskBytes != null && usableDiskBytes >= 0 && usableDiskBytes < reserveBytes + bytesRequested) {
        return SessionSpace(
            allowed = false,
            frameBytes = frameBytes,
            measuredSize = measuredSize,
            framesRequested = requested,
            bytesRequested = bytesRequested,
            reason = "This run needs ${formatBytes(bytesRequested)} plus ${formatBytes(reserveBytes)} kept free. " +
                "Usable disk is ${formatBytes(usableDiskBytes)}. Capture was not started.",
            notes = notes,
        )
    }
    if (usableDiskBytes == null || usableDiskBytes < 0) {
        notes += "Usable disk could not be read. The free-space check was skipped."
    }
    if (untilStop && keepAllRaw) {
        notes += "Until stop writes RAW files until you stop it or the storage budget is reached."
    } else if (untilStop) {
        notes += "Until stop keeps capturing until you stop it. Disk use stays at the one stack file."
    }
    return SessionSpace(
        allowed = true,
        frameBytes = frameBytes,
        measuredSize = measuredSize,
        framesRequested = requested,
        bytesRequested = bytesRequested,
        notes = notes,
    )
}

fun measurementFromFrames(frames: List<FrameRecord>, intervalNs: Long?, writeNs: Long?): FrameMeasurement? {
    val sizes = frames.filter { it.success && it.fileSizeBytes > 0 }.map { it.fileSizeBytes }
    if (sizes.isEmpty()) return null
    return FrameMeasurement(
        fileBytes = longStats(sizes).median ?: sizes.last(),
        sensorIntervalNs = intervalNs,
        writeNs = writeNs,
    )
}

data class ViewMeter(
    val exposureTimeNs: Long,
    val iso: Int,
)

/** Some phones report a meter value outside the RAW ISO or shutter range they advertise. */
fun clampViewMeter(meter: ViewMeter, camera: CameraCapability): ViewMeter {
    val minNs = camera.exposureTimeMinNs
    val maxNs = camera.exposureTimeMaxNs
    val exposure = if (minNs != null && maxNs != null && maxNs >= minNs) {
        meter.exposureTimeNs.coerceIn(minNs, maxNs)
    } else {
        meter.exposureTimeNs
    }
    val minIso = camera.isoMin
    val maxIso = camera.isoMax
    val iso = if (minIso != null && maxIso != null && maxIso >= minIso) {
        meter.iso.coerceIn(minIso, maxIso)
    } else {
        meter.iso
    }
    return ViewMeter(exposure, iso)
}

data class SettingsSnap(
    val settings: UserSettings,
    val note: String? = null,
    val applied: Boolean = false,
)

/**
 * Copies the viewfinder's metered exposure and ISO into the capture controls.
 * The exposure is kept in nanoseconds so a short meter is not rounded away.
 */
fun applyViewMeter(settings: UserSettings, camera: CameraCapability, meter: ViewMeter): SettingsSnap {
    val min = camera.exposureTimeMinNs
    val max = camera.exposureTimeMaxNs
    if (min == null || max == null || max < min) {
        return SettingsSnap(settings, "This camera does not advertise an exposure range, so the view meter was not applied.")
    }
    val exposureNs = meter.exposureTimeNs.coerceIn(min, max)
    val minIso = camera.isoMin
    val maxIso = camera.isoMax
    if (minIso == null || maxIso == null || maxIso < minIso) {
        return SettingsSnap(settings, "This camera does not advertise an ISO range, so the view meter was not applied.")
    }
    val iso = meter.iso.coerceIn(minIso, maxIso)
    val updated = settings.copy(
        exposureMode = ExposureMode.MANUAL,
        shutterAuto = false,
        isoAuto = false,
        exposurePreset = ExposurePresets.CUSTOM,
        customExposureMs = (exposureNs / 1_000_000L).coerceAtLeast(0L),
        lockedExposureNs = exposureNs,
        iso = iso,
    )
    val isoText = if (iso == meter.iso) "ISO $iso" else "ISO $iso (the view reported ${meter.iso})"
    val exposureText = if (exposureNs == meter.exposureTimeNs) {
        "the viewfinder meter"
    } else {
        "the viewfinder meter, clamped to this camera's range"
    }
    return SettingsSnap(
        settings = updated,
        note = "Capture set from $exposureText: $isoText.",
        applied = true,
    )
}

fun lensSupportsAutoFocus(modes: List<String>): Boolean =
    modes.any { it == "CONTINUOUS_PICTURE" || it == "AUTO" }

fun snapSettings(settings: UserSettings, cameras: List<CameraCapability>, defaultCameraId: String?): SettingsSnap {
    val gallery = com.meteorcam.session.model.GalleryLocation.sanitize(settings.galleryRelativePath)
    val withGallery = if (gallery == settings.galleryRelativePath) settings else settings.copy(galleryRelativePath = gallery)
    if (cameras.isEmpty()) return SettingsSnap(withGallery)
    val notes = mutableListOf<String>()
    var current = withGallery
    val selected = cameras.firstOrNull { it.cameraId == current.cameraId && it.error == null }
        ?: cameras.firstOrNull { it.cameraId == defaultCameraId && it.error == null }
        ?: cameras.firstOrNull { it.error == null }
    if (selected == null) return SettingsSnap(current)
    if (selected.cameraId != current.cameraId) {
        notes += "Selected camera ${selected.cameraId}."
        current = current.copy(cameraId = selected.cameraId)
    }
    if (current.exposureMode == ExposureMode.HYBRID && !selected.hybridExposureSupported) {
        notes += "Hybrid exposure is not advertised. Switched to manual."
        current = current.copy(exposureMode = ExposureMode.MANUAL)
    }
    val locked = current.lockedExposureNs
    if (locked != null) {
        val min = selected.exposureTimeMinNs
        val max = selected.exposureTimeMaxNs
        if (min == null || max == null || locked !in min..max) {
            notes += "The viewfinder exposure lock is outside this camera's range. It was cleared."
            current = current.copy(lockedExposureNs = null)
        }
    }
    if (current.exposureMode != ExposureMode.AUTOMATIC && !presetFits(current.exposurePreset, selected)) {
        val replacement = ExposurePresets.labeledNs.entries
            .filter { (_, ns) ->
                val min = selected.exposureTimeMinNs
                val max = selected.exposureTimeMaxNs
                min != null && max != null && ns in min..max
            }
            .maxByOrNull { it.value }
            ?.key
            ?: ExposurePresets.DEVICE_MAX
        notes += "Exposure ${current.exposurePreset} is outside this camera's range. Switched to $replacement."
        current = current.copy(exposurePreset = replacement)
    }
    if (current.exposureMode == ExposureMode.MANUAL && selected.isoMin != null && selected.isoMax != null) {
        val snapped = current.iso.coerceIn(selected.isoMin, selected.isoMax)
        if (snapped != current.iso) {
            notes += "ISO ${current.iso} is outside this camera's range. It was set to $snapped."
            current = current.copy(iso = snapped)
        }
    }
    val minFocus = selected.minimumFocusDistanceDiopters
    val snappedFocus = when {
        minFocus == null || minFocus == 0f -> 0f
        current.focusDiopters < 0f -> 0f
        current.focusDiopters > minFocus -> minFocus
        else -> current.focusDiopters
    }
    if (snappedFocus != current.focusDiopters) {
        notes += "Focus distance was adjusted to the range this lens advertises."
        current = current.copy(focusDiopters = snappedFocus)
    }
    if (current.focusAuto && !lensSupportsAutoFocus(selected.afModes)) {
        notes += "Autofocus is not advertised on this lens. Focus stays manual."
        current = current.copy(focusAuto = false)
    }
    val selectableAwb = selected.awbModes.filter { it != "OFF" || selected.awbOffOffered }
    if (selected.awbModes.isNotEmpty() && current.awbMode !in selectableAwb) {
        val replacement = selectableAwb.firstOrNull { it == "AUTO" } ?: selectableAwb.firstOrNull()
        if (replacement != null) {
            val why = if (current.awbMode == "OFF") {
                "Manual white balance is not offered because this build does not apply a calibrated color matrix."
            } else {
                "White balance ${current.awbMode} is not advertised."
            }
            notes += "$why Switched to $replacement."
            current = current.copy(awbMode = replacement)
        }
    }
    if (current.saveJpeg && selected.rawJpegCombination.status == CombinationStatus.UNSUPPORTED) {
        notes += "RAW plus JPEG probed unsupported. JPEG output was turned off."
        current = current.copy(saveJpeg = false)
    }
    if (current.storageBudgetBytes < 1_000_000L) {
        notes += "Storage budget was reset to the 1 GB default."
        current = current.copy(storageBudgetBytes = StorageBudget.DEFAULT_BUDGET_BYTES)
    }
    val buffer = com.meteorcam.session.stack.clampBufferFrames(current.processBufferFrames)
    if (buffer != current.processBufferFrames) {
        notes += "Processing buffer was set to $buffer frames."
        current = current.copy(processBufferFrames = buffer)
    }
    return SettingsSnap(current, notes.takeIf { it.isNotEmpty() }?.joinToString(" "))
}

fun bytesToMegabytesLabel(bytes: Long): Long = (bytes / 1_000_000.0).roundToLong()
