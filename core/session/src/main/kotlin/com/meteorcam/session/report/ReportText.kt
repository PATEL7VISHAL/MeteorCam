package com.meteorcam.session.report

import com.meteorcam.session.analysis.formatDuration
import com.meteorcam.session.model.BenchmarkReport
import com.meteorcam.session.model.CameraCapability
import com.meteorcam.session.model.DROPPED_FRAME_DEFINITION
import com.meteorcam.session.model.DeviceCapabilityReport
import com.meteorcam.session.model.LongStats
import com.meteorcam.session.model.StreamSize
import java.time.Instant
import java.util.Locale

object CapabilityReportText {
    fun render(report: DeviceCapabilityReport): String = buildString {
        line("MeteorCam capability report")
        line("Generated: ${Instant.ofEpochMilli(report.generatedAtEpochMs)}")
        line("Device: ${report.manufacturer} ${report.model} (${report.device})")
        line("Hardware: ${report.hardware}")
        val soc = listOfNotNull(report.socManufacturer, report.socModel).joinToString(" ").ifBlank { "not advertised" }
        line("SoC: $soc")
        line("Android: ${report.release} (SDK ${report.sdkInt}), patch ${report.securityPatch ?: "unknown"}")
        line("")
        if (report.error != null) {
            line("Inspection error: ${report.error}")
            line("No camera characteristics were invented in place of this error.")
            return@buildString
        }
        if (report.cameras.isEmpty()) {
            line("This device reported no camera IDs.")
            return@buildString
        }
        line("Cameras: ${report.cameras.size}")
        line("Default camera for capture: ${report.defaultCameraId ?: "none"}")
        report.cameras.forEach { camera ->
            line("")
            append(renderCamera(camera))
        }
        if (report.inspectionNotes.isNotEmpty()) {
            line("")
            line("Notes:")
            report.inspectionNotes.forEach { line("- $it") }
        }
    }.trimEnd() + "\n"

    private fun renderCamera(camera: CameraCapability): String = buildString {
        line("--- Camera ${camera.cameraId} ---")
        if (camera.error != null) {
            line("Error: ${camera.error}")
            line("Remaining fields were not filled in.")
            return@buildString
        }
        line("Facing: ${camera.lensFacing}")
        line("Sensor orientation: ${camera.sensorOrientationDegrees?.let { "$it deg" } ?: "not advertised"}")
        line("Hardware level: ${camera.hardwareLevel}")
        line("Capabilities: ${camera.capabilities.joinToString().ifEmpty { "none advertised" }}")
        line("RAW_SENSOR: ${yesNo(camera.rawSensorSupported)}")
        line("Manual sensor: ${yesNo(camera.manualSensorSupported)}")
        line("Manual post-processing: ${yesNo(camera.manualPostProcessingSupported)}")
        line("Read sensor settings: ${yesNo(camera.readSensorSettingsSupported)}")
        line("Burst capture: ${yesNo(camera.burstCaptureSupported)}")
        line("Ultra-high resolution: ${yesNo(camera.ultraHighResolutionSupported)}")
        line("Logical multi-camera: ${yesNo(camera.logicalMultiCamera)}")
        if (camera.physicalCameraIds.isNotEmpty()) {
            line("Physical camera IDs: ${camera.physicalCameraIds.joinToString()}")
        }
        line(
            "Pixel array: " + sizeText(camera.pixelArrayWidth, camera.pixelArrayHeight),
        )
        line("Active array: " + sizeText(camera.activeArrayWidth, camera.activeArrayHeight))
        line(
            "Pre-correction active array: " +
                sizeText(camera.preCorrectionActiveWidth, camera.preCorrectionActiveHeight),
        )
        line(
            "Physical size: " + when {
                camera.physicalSizeWidthMm != null && camera.physicalSizeHeightMm != null ->
                    String.format(Locale.US, "%.2f x %.2f mm", camera.physicalSizeWidthMm, camera.physicalSizeHeightMm)
                else -> "not advertised"
            },
        )
        line("Color filter: ${camera.colorFilterArrangement ?: "not advertised"}")
        line("White level: ${camera.whiteLevel?.toString() ?: "not advertised"}")
        line("Black level: ${camera.blackLevelPattern ?: "not advertised"}")
        line("Timestamp source: ${camera.timestampSource ?: "not advertised"}")
        line("Max frame duration: ${camera.maxFrameDurationNs?.let(::formatNs) ?: "not advertised"}")
        line(
            "Exposure: " + when {
                camera.exposureTimeMinNs != null && camera.exposureTimeMaxNs != null ->
                    "${formatNs(camera.exposureTimeMinNs)} .. ${formatNs(camera.exposureTimeMaxNs)}"
                else -> "not advertised"
            },
        )
        line("Exposure step: ${camera.exposureTimeStepNs?.let(::formatNs) ?: camera.exposureTimeStepNote}")
        line(
            "ISO: " + when {
                camera.isoMin != null && camera.isoMax != null -> "${camera.isoMin} .. ${camera.isoMax}"
                else -> "not advertised"
            },
        )
        line("Max analog ISO: ${camera.maxAnalogIso?.toString() ?: "not advertised"}")
        line(
            "Post-RAW sensitivity boost: " + when {
                camera.postRawSensitivityBoostMin != null && camera.postRawSensitivityBoostMax != null ->
                    "${camera.postRawSensitivityBoostMin} .. ${camera.postRawSensitivityBoostMax}"
                else -> "not advertised"
            },
        )
        line("Apertures: ${camera.apertures.joinToString { "f/$it" }.ifEmpty { "not advertised" }}")
        line("Focal lengths: ${camera.focalLengthsMm.joinToString { "${it} mm" }.ifEmpty { "not advertised" }}")
        line("Minimum focus distance: ${camera.minimumFocusDistanceDiopters?.let { "$it diopters" } ?: "not advertised"}")
        line("Hyperfocal distance: ${camera.hyperfocalDistanceDiopters?.let { "$it diopters" } ?: "not advertised"}")
        line("Focus calibration: ${camera.focusDistanceCalibration ?: "not advertised"}")
        line("AE modes: ${camera.aeModes.joinToString().ifEmpty { "not advertised" }}")
        line("AE priority modes: ${camera.aePriorityModes.joinToString().ifEmpty { "not advertised" }}")
        line("Hybrid exposure (exposure-time priority): ${yesNo(camera.hybridExposureSupported)}")
        line("AF modes: ${camera.afModes.joinToString().ifEmpty { "not advertised" }}")
        line("AWB modes: ${camera.awbModes.joinToString().ifEmpty { "not advertised" }}")
        line("AWB off offered: ${yesNo(camera.awbOffOffered)}")
        line("Max RAW streams: ${camera.maxRawStreams?.toString() ?: "not advertised"}")
        line("Max processed streams: ${camera.maxProcessedStreams?.toString() ?: "not advertised"}")
        line("Max stalling processed streams: ${camera.maxProcessedStallingStreams?.toString() ?: "not advertised"}")
        line("Sync latency: ${camera.syncMaxLatency ?: "not advertised"}")
        line("Exposure request key: ${yesNo(camera.exposureRequestKeyPresent)}")
        line("Sensitivity request key: ${yesNo(camera.sensitivityRequestKeyPresent)}")
        line("Focus distance request key: ${yesNo(camera.focusRequestKeyPresent)}")
        line("Selected RAW: ${streamText(camera.selectedRaw)}")
        line("RAW sizes:")
        if (camera.rawSizes.isEmpty()) line("  none") else camera.rawSizes.forEach { line("  ${streamText(it)}") }
        line("High-resolution RAW sizes (not selected for capture): ${summarizeSizes(camera.rawHighResolutionSizes)}")
        line("Maximum-resolution map RAW sizes (not selected for capture): ${summarizeSizes(camera.rawMaximumResolutionSizes)}")
        line("Selected preview: ${streamText(camera.selectedPreview)} (${camera.previewSizeSource})")
        line("YUV sizes: ${summarizeSizes(camera.yuvSizes)}")
        line("JPEG sizes: ${summarizeSizes(camera.jpegSizes)}")
        line("Preview sizes: ${summarizeSizes(camera.previewSizes)}")
        line("RAW + YUV: ${camera.rawYuvCombination.status}. ${camera.rawYuvCombination.detail}")
        line("RAW + JPEG: ${camera.rawJpegCombination.status}. ${camera.rawJpegCombination.detail}")
        line("RAW + preview: ${camera.rawPreviewCombination.status}. ${camera.rawPreviewCombination.detail}")
        if (camera.mandatoryRawCombinations.isEmpty()) {
            line("Mandatory combinations that include RAW: none listed")
        } else {
            line("Mandatory combinations that include RAW:")
            camera.mandatoryRawCombinations.forEach { line("  $it") }
        }
        line("Capture result keys: ${camera.availableResultKeyCount}")
        line("Sensor temperature key: ${camera.sensorTemperatureKey ?: "not advertised in available capture result keys"}")
    }

    private fun summarizeSizes(sizes: List<StreamSize>): String {
        if (sizes.isEmpty()) return "none"
        val largest = sizes.maxBy { it.width.toLong() * it.height.toLong() }
        return if (sizes.size <= 6) {
            sizes.joinToString { "${it.width}x${it.height}" }
        } else {
            "${sizes.size} sizes, largest ${largest.width}x${largest.height}"
        }
    }
}

object BenchmarkReportText {
    fun render(report: BenchmarkReport): String = buildString {
        line("MeteorCam capture report")
        line("Generated: ${Instant.ofEpochMilli(report.generatedAtEpochMs)}")
        line("Session: ${report.sessionId}")
        line("Camera: ${report.cameraId}")
        line("Stop reason: ${report.stopReason}")
        line("Wall time: ${formatDuration(report.wallDurationMs)} (${report.wallDurationMs} ms)")
        line("Successful frames: ${report.capturedFrames}")
        line("Failed frames: ${report.failedFrames}")
        line("Dropped frames: ${report.droppedFrames}")
        line(DROPPED_FRAME_DEFINITION)
        line(
            "Successful frames per minute: " +
                (report.successfulFramesPerMinute?.let { String.format(Locale.US, "%.2f", it) } ?: "not measured"),
        )
        line("Requested exposure: ${report.exposure.requestedNs?.let(::formatNs) ?: "automatic"}")
        line("Actual exposure: ${statsNs(report.exposure.actualNs)}")
        line("Actual minus requested exposure: ${statsNs(report.exposure.actualMinusRequestedNs)}")
        line("Requested ISO: ${report.iso.requested?.toString() ?: "not requested"}")
        line("Actual ISO: ${statsCount(report.iso.actual)}")
        line("Sensor interval: ${statsNs(report.timing.sensorIntervalNs)}")
        line("Wall-clock interval: ${statsMs(report.timing.wallIntervalMs)}")
        line(report.timing.intervalNote)
        line("Capture wait: ${statsNs(report.timing.captureWaitNs)}")
        line("DNG write: ${statsNs(report.timing.writeNs)}")
        line("Sensor timestamps monotonic: ${if (report.timing.sensorTimestampsMonotonic) "yes" else "no"}")
        line("DNG bytes written: ${report.storage.bytesWritten}")
        line("DNG file size: ${statsCount(report.storage.fileSizeBytes)} bytes")
        line(
            "Write throughput: " +
                (report.storage.writeThroughputBytesPerSecond?.let { String.format(Locale.US, "%.1f bytes/s", it) }
                    ?: "not measured"),
        )
        line("Storage budget: ${report.storage.budgetBytes} bytes")
        line("Usable disk at end: ${report.storage.usableDiskBytesAtEnd?.toString() ?: "not read"} bytes")
        line("Device thermal at start: ${report.thermalStart ?: "not read"}")
        line("Device thermal at end: ${report.thermalEnd ?: "not read"}")
        line("Battery at start: ${report.batteryStartPercent?.let { "$it%" } ?: "not read"}")
        line("Battery at end: ${report.batteryEndPercent?.let { "$it%" } ?: "not read"}")
        line("Sensor temperature: ${report.sensorTemperature}")
        line("Device thermal status is not sensor temperature.")
        line("Mode: ${report.plan.exposureMode}")
        line("Run limits: frames ${report.plan.frameCount ?: "none"}, duration ${report.plan.durationMs ?: "none"} ms")
        line("JPEG requested: ${if (report.plan.saveJpeg) "yes" else "no"}")
        report.notes.forEach { line("- $it") }
    }.trimEnd() + "\n"
}

fun formatNs(ns: Long): String {
    val abs = kotlin.math.abs(ns)
    val sign = if (ns < 0) "-" else ""
    val ms = abs / 1_000_000.0
    return if (ms >= 1000.0) {
        String.format(Locale.US, "%s%.3f s", sign, ms / 1000.0)
    } else {
        String.format(Locale.US, "%s%.3f ms", sign, ms)
    }
}

fun formatBytes(bytes: Long): String {
    val sign = if (bytes < 0) "-" else ""
    val abs = kotlin.math.abs(bytes)
    if (abs < 1000) return "$sign$abs B"
    val kb = abs / 1000.0
    if (kb < 1000) return String.format(Locale.US, "%s%.1f KB", sign, kb)
    val mb = kb / 1000.0
    if (mb < 1000) return String.format(Locale.US, "%s%.1f MB", sign, mb)
    return String.format(Locale.US, "%s%.2f GB", sign, mb / 1000.0)
}

private fun statsNs(stats: LongStats): String = statsCount(stats, ::formatNs)

private fun statsMs(stats: LongStats): String = statsCount(stats) { "$it ms" }

private fun statsCount(stats: LongStats, format: (Long) -> String = { it.toString() }): String {
    if (stats.count == 0 || stats.min == null || stats.median == null || stats.max == null) return "not measured"
    return "n=${stats.count} min=${format(stats.min)} median=${format(stats.median)} max=${format(stats.max)}"
}

private fun sizeText(width: Int?, height: Int?): String =
    if (width != null && height != null) "${width}x$height" else "not advertised"

private fun streamText(size: StreamSize?): String {
    if (size == null) return "none"
    return "${size.width}x${size.height} minFrame=${formatNs(size.minFrameDurationNs)} stall=${formatNs(size.stallDurationNs)}"
}

private fun yesNo(value: Boolean): String = if (value) "supported" else "not supported"

private fun StringBuilder.line(text: String) {
    append(text)
    append('\n')
}
