package com.meteorcam.session.model

import com.meteorcam.session.stack.cropRectFor
import kotlinx.serialization.Serializable

@Serializable
enum class ExposureMode {
    AUTOMATIC,
    MANUAL,
    HYBRID,
}

@Serializable
enum class SessionStatus {
    RUNNING,
    COMPLETED,
    STOPPED,
    INTERRUPTED,
    FAILED,
}

object StopReasons {
    const val USER = "USER"
    const val DURATION = "DURATION"
    const val FRAME_COUNT = "FRAME_COUNT"
    const val STORAGE_BUDGET = "STORAGE_BUDGET"
    const val LOW_DISK = "LOW_DISK"
    const val CAMERA_ERROR = "CAMERA_ERROR"
}

object ExposurePresets {
    const val MS_100 = "100 ms"
    const val MS_250 = "250 ms"
    const val MS_500 = "500 ms"
    const val S_1 = "1 s"
    const val S_2 = "2 s"
    const val S_5 = "5 s"
    const val S_8 = "8 s"
    const val DEVICE_MAX = "Device maximum"
    const val CUSTOM = "Custom"

    val labeledNs: Map<String, Long> = linkedMapOf(
        MS_100 to 100_000_000L,
        MS_250 to 250_000_000L,
        MS_500 to 500_000_000L,
        S_1 to 1_000_000_000L,
        S_2 to 2_000_000_000L,
        S_5 to 5_000_000_000L,
        S_8 to 8_000_000_000L,
    )

    val chipOrder: List<String> = labeledNs.keys.toList() + DEVICE_MAX + CUSTOM
}

object RunChoice {
    const val QUICK_8 = "8 frames"
    const val MIN_1 = "1 minute"
    const val MIN_3 = "3 minutes"
    const val MIN_5 = "5 minutes"
    const val MIN_10 = "10 minutes"
    const val MIN_20 = "20 minutes"
    const val MIN_30 = "30 minutes"
    const val MIN_60 = "60 minutes"
    const val UNTIL_STOP = "Until stop"

    val all: List<String> = listOf(QUICK_8, MIN_1, MIN_3, MIN_5, MIN_10, MIN_20, MIN_30, MIN_60, UNTIL_STOP)

    fun durationMs(choice: String): Long? = when (choice) {
        MIN_1 -> 60_000L
        MIN_3 -> 3 * 60_000L
        MIN_5 -> 5 * 60_000L
        MIN_10 -> 10 * 60_000L
        MIN_20 -> 20 * 60_000L
        MIN_30 -> 30 * 60_000L
        MIN_60 -> 60 * 60_000L
        else -> null
    }

    fun frameCount(choice: String): Int? = if (choice == QUICK_8) 8 else null
}

object StorageBudget {
    const val PREFERRED_BYTES = 500_000_000L
    const val DEFAULT_BUDGET_BYTES = 1_000_000_000L
    const val DISK_RESERVE_BYTES = 64_000_000L
}

object RawRetention {
    const val PRESERVE_ALL = "PRESERVE_ALL"
    const val TEMPORARY = "TEMPORARY"
}

object CombinationStatus {
    const val SUPPORTED = "SUPPORTED"
    const val UNSUPPORTED = "UNSUPPORTED"
    const val NOT_PROBED = "NOT_PROBED"
    const val ERROR = "ERROR"
}

object SessionLayout {
    const val SESSION_JSON = "session.json"
    const val RAW_DIR = "raw"
    const val METADATA_DIR = "metadata"
    const val FRAMES_JSON = "metadata/frames.json"
    const val BENCHMARK_JSON = "metadata/benchmark.json"
    const val BENCHMARK_TXT = "metadata/benchmark.txt"
    const val FRAME_MEASUREMENT = "frame-measurement.json"
    const val PHONE_THROUGHPUT = "phone-throughput.json"
    const val MASTER_DIR = "master_stack"
    const val TIMELAPSE_DIR = "timelapse"
    const val METEORS_DIR = "meteors"
    const val CANDIDATES_DIR = "meteors/candidates"
}

/**
 * A frame is dropped when the camera reports a failure, the buffer is lost,
 * the wait times out, or the DNG file is not written. Time spent in exposure,
 * readout, and storage is the measured interval, not a drop.
 */
const val DROPPED_FRAME_DEFINITION =
    "A frame is dropped when capture fails, times out, loses its buffer, or the DNG write fails. " +
        "Gaps caused by exposure, readout, and storage are the measured interval and are not counted as drops. " +
        "A full processing buffer leaves that frame out of the stack and is not a dropped frame."

@Serializable
data class UserSettings(
    val cameraId: String? = null,
    val exposureMode: ExposureMode = ExposureMode.MANUAL,
    val exposurePreset: String = ExposurePresets.MS_500,
    val customExposureMs: Long = 500L,
    /** Exact viewfinder meter. Used for custom exposure until the user edits the milliseconds. */
    val lockedExposureNs: Long? = null,
    val iso: Int = 400,
    /** Shutter follows the viewfinder. Independent of ISO. */
    val shutterAuto: Boolean = false,
    /** ISO follows the viewfinder. Independent of shutter. */
    val isoAuto: Boolean = false,
    val focusDiopters: Float = 0f,
    /** Continuous autofocus when the lens advertises it. Infinity stays manual until this is turned on. */
    val focusAuto: Boolean = false,
    val awbMode: String = "AUTO",
    val runChoice: String = RunChoice.QUICK_8,
    val saveJpeg: Boolean = false,
    val storageBudgetBytes: Long = StorageBudget.DEFAULT_BUDGET_BYTES,
    /** Off by default. Turning it on keeps every DNG in the gallery raw folder. */
    val keepAllRaw: Boolean = false,
    /** On by default. Off drops the stacked mean after the preview JPEG is written. */
    val keepStackedRaw: Boolean = true,
    /** Frames held for the stacker while capture continues. A full buffer drops the new frame. */
    val processBufferFrames: Int = 3,
    /** Shared-storage folder for the session preview. The gallery reads images from here. */
    val galleryRelativePath: String = GalleryLocation.DEFAULT,
    /** Seconds to wait after the shutter is pressed. 0 starts immediately. */
    val shutterDelaySeconds: Int = 0,
    /**
     * Master switch on the camera screen. Off means a single normal capture,
     * even if stacking or timelapse is still selected in the options.
     */
    val astroEnabled: Boolean = true,
    /** Astro stacking. On by default. Off skips the stack and the dark. Timelapse can still run. */
    val stackingEnabled: Boolean = true,
    val timelapseEnabled: Boolean = true,
    val timelapseFrameCount: Int = 30,
    /** Extra seconds between timelapse frames. Kept so older settings files still load. */
    val timelapseIntervalSeconds: Int = 1,
    /** 0 runs as fast as the shutter allows. 1, 2, or 4 is that many frames each second. */
    val timelapseFps: Int = 0,
    /** Captured frames packed into one second of the finished video. */
    val timelapsePlaybackFps: Int = 24,
    /** Shutter click after a capture that saved at least one frame. */
    val captureSoundEnabled: Boolean = true,
    /** A different tone and a notification when a frame fails or a session is interrupted. */
    val problemSoundEnabled: Boolean = true,
    /**
     * On by default. When the shutter is shorter than this phone can fully process, capture
     * skips the heavier star refine and crisp grade. Off keeps the full path even if frames drop.
     */
    val safeCompute: Boolean = true,
)

@Serializable
data class CapturePlan(
    val cameraId: String,
    val exposureMode: ExposureMode,
    val exposureTimeNs: Long? = null,
    val iso: Int? = null,
    val focusDistanceDiopters: Float = 0f,
    val focusAuto: Boolean = false,
    val awbMode: String = "AUTO",
    val durationMs: Long? = null,
    val frameCount: Int? = null,
    val storageBudgetBytes: Long = StorageBudget.DEFAULT_BUDGET_BYTES,
    val saveJpeg: Boolean = false,
    val keepAllRaw: Boolean = false,
    /** Keep master_stack/stack.f32 after the session finishes. */
    val keepStackedRaw: Boolean = true,
    val processBufferFrames: Int = 3,
    val integrateAsDark: Boolean = false,
    val galleryRelativePath: String = GalleryLocation.DEFAULT,
    /** Astro stack. Off skips the stack and the dark. A timelapse can still run. */
    val stackingEnabled: Boolean = true,
    val timelapseEnabled: Boolean = false,
    /** Extra wait after each timelapse frame. Older plans used this. New runs use [timelapseFps]. */
    val timelapseIntervalSeconds: Int = 0,
    /** 0 runs as fast as the shutter allows. Otherwise this many frames are requested each second. */
    val timelapseFps: Int = 1,
    /** Captured frames packed into one second of the finished video. */
    val timelapsePlaybackFps: Int = 10,
    /** Frames captured before a dark and left out of the master. */
    val warmupFrames: Int = 0,
    /** Copied from settings. The route itself is frozen in the flags below at capture start. */
    val safeCompute: Boolean = true,
    /** True when this run uses the lighter processing route. */
    val lightProcess: Boolean = false,
    val applySkyTurn: Boolean = true,
    val refineStars: Boolean = true,
    val crispTimelapse: Boolean = true,
)

@Serializable
data class StackRecord(
    val width: Int,
    val height: Int,
    val integratedFrames: Int,
    val darkSubtracted: Boolean,
    val alignmentSkips: Int,
    val bufferOverflows: Int,
    /** 5 means preview.jpg is a full-resolution color image with the sky held dark. */
    val previewRevision: Int = 0,
    /** Times the star lock broke. Null on sessions saved before this count existed. */
    val motionEvents: Int? = null,
    /** Frames after a lock break, including ones later left out of the mean. */
    val heldFrames: Int? = null,
)

@Serializable
data class DarkRecord(
    val id: String,
    val cameraId: String,
    val exposureNs: Long,
    val iso: Int,
    val width: Int,
    val height: Int,
    val frameCount: Int,
    val createdAtEpochMs: Long,
    /** Button text of the lens this dark was made with, for the library list. */
    val lensLabel: String = "",
    /** 0–100 dark quality. Null on masters saved before this rating existed. */
    val qualityScore: Int? = null,
    val qualityNote: String = "",
    /** DarkMaster session folder written with this master, if known. */
    val sessionId: String = "",
)

@Serializable
data class FrameMeasurement(
    val fileBytes: Long,
    val sensorIntervalNs: Long? = null,
    val writeNs: Long? = null,
    /** True only when fileBytes came from a written DNG, not from the 16-bit size estimate. */
    val sizeMeasured: Boolean = false,
)

@Serializable
data class StreamSize(
    val width: Int,
    val height: Int,
    val minFrameDurationNs: Long,
    val stallDurationNs: Long,
)

@Serializable
data class CombinationProbe(
    val status: String = CombinationStatus.NOT_PROBED,
    val detail: String = "Not probed.",
)

@Serializable
data class CameraCapability(
    val cameraId: String,
    val error: String? = null,
    val lensFacing: String = "UNKNOWN",
    val sensorOrientationDegrees: Int? = null,
    val hardwareLevel: String = "UNKNOWN",
    val capabilities: List<String> = emptyList(),
    val rawSensorSupported: Boolean = false,
    val manualSensorSupported: Boolean = false,
    val manualPostProcessingSupported: Boolean = false,
    val readSensorSettingsSupported: Boolean = false,
    val burstCaptureSupported: Boolean = false,
    val ultraHighResolutionSupported: Boolean = false,
    val logicalMultiCamera: Boolean = false,
    val physicalCameraIds: List<String> = emptyList(),
    val pixelArrayWidth: Int? = null,
    val pixelArrayHeight: Int? = null,
    val activeArrayWidth: Int? = null,
    val activeArrayHeight: Int? = null,
    val preCorrectionActiveWidth: Int? = null,
    val preCorrectionActiveHeight: Int? = null,
    val physicalSizeWidthMm: Float? = null,
    val physicalSizeHeightMm: Float? = null,
    val colorFilterArrangement: String? = null,
    val whiteLevel: Int? = null,
    val blackLevelPattern: String? = null,
    /** ColorMatrix1 as 9 rationals, numerator and denominator interleaved. Empty means identity. */
    val colorMatrix: List<Int> = emptyList(),
    /** Colour matrix whose reference illuminant is closest to daylight. */
    val daylightColorMatrix: List<Int> = emptyList(),
    /** Forward matrix that belongs with [daylightColorMatrix]. */
    val forwardMatrix: List<Int> = emptyList(),
    val referenceIlluminant1: Int? = null,
    val referenceIlluminant2: Int? = null,
    val timestampSource: String? = null,
    val maxFrameDurationNs: Long? = null,
    val exposureTimeMinNs: Long? = null,
    val exposureTimeMaxNs: Long? = null,
    val exposureTimeStepNs: Long? = null,
    val exposureTimeStepNote: String =
        "Camera2 does not advertise an exposure-time step. The API range is continuous at nanosecond resolution. " +
            "Compare requested and returned exposure to see the device's actual quantization.",
    val isoMin: Int? = null,
    val isoMax: Int? = null,
    val maxAnalogIso: Int? = null,
    val postRawSensitivityBoostMin: Int? = null,
    val postRawSensitivityBoostMax: Int? = null,
    val apertures: List<Float> = emptyList(),
    val focalLengthsMm: List<Float> = emptyList(),
    val minimumFocusDistanceDiopters: Float? = null,
    val hyperfocalDistanceDiopters: Float? = null,
    val focusDistanceCalibration: String? = null,
    val aeModes: List<String> = emptyList(),
    val aePriorityModes: List<String> = emptyList(),
    val hybridExposureSupported: Boolean = false,
    val afModes: List<String> = emptyList(),
    val awbModes: List<String> = emptyList(),
    val awbOffOffered: Boolean = false,
    val maxRawStreams: Int? = null,
    val maxProcessedStreams: Int? = null,
    val maxProcessedStallingStreams: Int? = null,
    val syncMaxLatency: String? = null,
    val rawSizes: List<StreamSize> = emptyList(),
    val rawHighResolutionSizes: List<StreamSize> = emptyList(),
    val rawMaximumResolutionSizes: List<StreamSize> = emptyList(),
    val yuvSizes: List<StreamSize> = emptyList(),
    val jpegSizes: List<StreamSize> = emptyList(),
    val previewSizes: List<StreamSize> = emptyList(),
    val selectedRaw: StreamSize? = null,
    val selectedPreview: StreamSize? = null,
    val previewSizeSource: String = "Not selected.",
    val rawYuvCombination: CombinationProbe = CombinationProbe(),
    val rawJpegCombination: CombinationProbe = CombinationProbe(),
    val rawPreviewCombination: CombinationProbe = CombinationProbe(),
    val sensorTemperatureKey: String? = null,
    val availableResultKeyCount: Int = 0,
    val exposureRequestKeyPresent: Boolean = false,
    val sensitivityRequestKeyPresent: Boolean = false,
    val focusRequestKeyPresent: Boolean = false,
    val mandatoryRawCombinations: List<String> = emptyList(),
    /** Physical camera behind a logical camera. Null means the default (main) lens of [openCameraId]. */
    val physicalId: String? = null,
    /** Button text for this lens, such as "0.6", "1", or "2". */
    val lensLabel: String = "",
    /** Field of view relative to the main lens. */
    val lensZoom: Float = 1f,
    /** 1 uses the full RAW. 2 stacks only the centered half-size crop of the main lens. */
    val cropFactor: Int = 1,
    /** Entry whose full-frame darks can be cropped for this lens. */
    val cropBaseKey: String? = null,
)

/** Lens entries are keyed "<camera id>", "<camera id>#<physical id>", or "<camera id>#x2". */
fun openCameraId(key: String): String = key.substringBefore('#')

fun CameraCapability.outputSize(): Pair<Int, Int>? {
    val raw = selectedRaw ?: return null
    val crop = cropRectFor(raw.width, raw.height, cropFactor) ?: return raw.width to raw.height
    return crop.width to crop.height
}

@Serializable
data class DeviceCapabilityReport(
    val schemaVersion: Int = 1,
    val generatedAtEpochMs: Long,
    val manufacturer: String,
    val model: String,
    val device: String,
    val hardware: String,
    val socManufacturer: String?,
    val socModel: String?,
    val sdkInt: Int,
    val release: String,
    val securityPatch: String?,
    val cameras: List<CameraCapability> = emptyList(),
    val defaultCameraId: String? = null,
    val error: String? = null,
    val inspectionNotes: List<String> = emptyList(),
)

@Serializable
data class FrameRecord(
    val sequenceNumber: Int,
    val cameraFrameNumber: Long? = null,
    val cameraId: String,
    val success: Boolean,
    val failureReason: String? = null,
    val wallStartEpochMs: Long,
    val wallEndEpochMs: Long,
    val requestedExposureNs: Long? = null,
    val actualExposureNs: Long? = null,
    val requestedIso: Int? = null,
    val actualIso: Int? = null,
    val postRawSensitivityBoost: Int? = null,
    val sensorTimestampNs: Long? = null,
    val imageTimestampNs: Long? = null,
    val frameDurationNs: Long? = null,
    val rollingShutterSkewNs: Long? = null,
    val focusDistanceDiopters: Float? = null,
    val aperture: Float? = null,
    val awbMode: String? = null,
    val fileSizeBytes: Long = 0,
    val dngRelativePath: String? = null,
    val jpegRelativePath: String? = null,
    val writeDurationNs: Long = 0,
    val captureWaitNs: Long = 0,
    val sensorTemperature: String? = null,
    val notes: List<String> = emptyList(),
    val queuedForStack: Boolean = false,
)

@Serializable
data class FrameLog(
    val schemaVersion: Int = 1,
    val frames: List<FrameRecord> = emptyList(),
)

@Serializable
data class SessionManifest(
    val schemaVersion: Int = 1,
    val id: String,
    val directoryName: String,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long? = null,
    val status: SessionStatus,
    val stopReason: String? = null,
    val plan: CapturePlan,
    val bytesWritten: Long = 0,
    val capturedFrames: Int = 0,
    val failedFrames: Int = 0,
    val rawRetention: String = "PRESERVE_ALL",
    val sessionOutputs: String? = null,
    val notes: List<String> = emptyList(),
)

@Serializable
data class LongStats(
    val count: Int,
    val min: Long? = null,
    val median: Long? = null,
    val max: Long? = null,
)

@Serializable
data class TimingSummary(
    val sensorIntervalNs: LongStats,
    val wallIntervalMs: LongStats,
    val captureWaitNs: LongStats,
    val writeNs: LongStats,
    val sensorTimestampsMonotonic: Boolean,
    val intervalNote: String,
)

@Serializable
data class ExposureSummary(
    val requestedNs: Long? = null,
    val actualNs: LongStats,
    val actualMinusRequestedNs: LongStats,
)

@Serializable
data class IsoSummary(
    val requested: Int? = null,
    val actual: LongStats,
)

@Serializable
data class StorageSummary(
    val bytesWritten: Long,
    val fileSizeBytes: LongStats,
    val writeThroughputBytesPerSecond: Double? = null,
    val usableDiskBytesAtEnd: Long? = null,
    val budgetBytes: Long,
)

@Serializable
data class BenchmarkReport(
    val schemaVersion: Int = 1,
    val sessionId: String,
    val cameraId: String,
    val generatedAtEpochMs: Long,
    val plan: CapturePlan,
    val stopReason: String,
    val wallDurationMs: Long,
    val capturedFrames: Int,
    val failedFrames: Int,
    val droppedFrames: Int,
    val successfulFramesPerMinute: Double? = null,
    val timing: TimingSummary,
    val exposure: ExposureSummary,
    val iso: IsoSummary,
    val storage: StorageSummary,
    val thermalStart: String? = null,
    val thermalEnd: String? = null,
    val batteryStartPercent: Int? = null,
    val batteryEndPercent: Int? = null,
    val sensorTemperature: String,
    val notes: List<String> = emptyList(),
)

/**
 * How fast this phone stacked and graded a frame the size of the selected RAW.
 * Capture still runs when this has never been measured.
 */
@Serializable
data class PhoneThroughput(
    val schemaVersion: Int = 7,
    val measuredAtEpochMs: Long,
    val cameraId: String,
    val rawWidth: Int,
    val rawHeight: Int,
    /** One frame matched and added on the stack thread. */
    val stackFrameNs: Long,
    /** Time between aligned stack frames. Zero when the sample had no star pattern. */
    val alignFrameNs: Long,
    /** Time between video frames: the slower of grade and, when [encodeIncluded] is true, encode. */
    val timelapseFrameNs: Long,
    val encodeIncluded: Boolean = false,
    val minFrameDurationNs: Long = 0,
    val stallDurationNs: Long = 0,
    val lastCaptureIntervalNs: Long? = null,
    val notes: List<String> = emptyList(),
    /** Time between frames the full path holds with star find, stack, grade, and encode overlapping. */
    val fullFrameNs: Long = 0,
    /** The same for the light star lock. */
    val safeFrameNs: Long = 0,
    /** Shortest shutter that can keep the full path. */
    val minFullShutterNs: Long = 0,
    /** Shortest shutter that can keep the light path. */
    val minSafeShutterNs: Long = 0,
    /** Full-path frame period from 1 s up, where every frame is resampled. */
    val longFrameNs: Long = 0,
    /** One rotate of the mean on a shutter under 1 s. */
    val meanRotateNs: Long = 0,
    val fullDetectNs: Long = 0,
    val safeDetectNs: Long = 0,
    val gradeNs: Long = 0,
    val encodeNs: Long = 0,
)

data class SessionSummary(
    val manifest: SessionManifest,
    val rawFileCount: Int,
    val hasBenchmark: Boolean,
    val directoryPath: String,
)
