package com.meteorcam.camera.inspect

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.MandatoryStreamCombination
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.StreamConfigurationMap
import android.os.Build
import android.util.Size
import androidx.annotation.RequiresApi
import com.meteorcam.session.analysis.chooseLargest
import com.meteorcam.session.analysis.choosePreviewSize
import com.meteorcam.session.analysis.selectDefaultCamera
import com.meteorcam.session.model.CameraCapability
import com.meteorcam.session.model.CombinationProbe
import com.meteorcam.session.model.CombinationStatus
import com.meteorcam.session.model.DeviceCapabilityReport
import com.meteorcam.session.model.StreamSize

class CapabilityInspector(
    private val cameraManager: CameraManager,
) {
    fun inspect(nowEpochMs: Long = System.currentTimeMillis()): DeviceCapabilityReport {
        val identity = identity(nowEpochMs)
        return try {
            val ids = cameraManager.cameraIdList
            val notes = mutableListOf<String>()
            if (Build.VERSION.SDK_INT < 35) {
                notes += "Stream combinations were not probed. CameraDeviceSetup requires API 35."
            }
            if (Build.VERSION.SDK_INT < 36) {
                notes += "Hybrid exposure was not queried. CONTROL_AE_PRIORITY_MODE requires API 36."
            }
            notes += "Exposure-time step is not a Camera2 characteristic. Actual quantization is measured during capture."
            notes += "High-resolution and maximum-resolution RAW sizes are listed and are not used for this build's capture session."
            val cameras = ids.map { id ->
                try {
                    inspectCamera(id, notes)
                } catch (error: Throwable) {
                    CameraCapability(
                        cameraId = id,
                        error = error.message ?: error.javaClass.simpleName,
                    )
                }
            }
            val withLenses = cameras + lensEntries(cameras, notes)
            identity.copy(
                cameras = withLenses,
                defaultCameraId = selectDefaultCamera(cameras),
                inspectionNotes = notes,
            )
        } catch (security: SecurityException) {
            identity.copy(error = "Camera permission is required. ${security.message ?: ""}".trim())
        } catch (access: android.hardware.camera2.CameraAccessException) {
            identity.copy(error = "Camera access failed: ${access.message ?: access.reason}")
        }
    }

    /** Extra selectable lenses: other physical cameras of a logical camera, and a 2x center crop. */
    private fun lensEntries(cameras: List<CameraCapability>, notes: MutableList<String>): List<CameraCapability> {
        val out = mutableListOf<CameraCapability>()
        for (base in cameras) {
            if (base.error != null || !base.rawSensorSupported || base.lensFacing != "BACK") continue
            val mainEq = equivalentFocalMm(base.focalLengthsMm.firstOrNull(), base.physicalSizeWidthMm, base.physicalSizeHeightMm)
            val lenses = mutableListOf<CameraCapability>()
            if (base.logicalMultiCamera && Build.VERSION.SDK_INT >= 28 && mainEq != null) {
                for (physId in base.physicalCameraIds) {
                    val lens = try {
                        physicalLens(base, physId, mainEq)
                    } catch (error: Exception) {
                        notes += "Physical camera $physId of ${base.cameraId} was not offered: ${error.message ?: error.javaClass.simpleName}"
                        null
                    } ?: continue
                    lenses += lens
                }
            }
            out += lenses.filter { it.lensZoom < 0.9f }.sortedBy { it.lensZoom }
            out += lenses.filter { it.lensZoom > 1.1f }.sortedBy { it.lensZoom }
            val raw = base.selectedRaw
            if (raw != null && raw.width >= 2000 && raw.height >= 1500) {
                out += base.copy(
                    cameraId = "${base.cameraId}#x2",
                    lensLabel = "2",
                    lensZoom = 2f,
                    cropFactor = 2,
                    cropBaseKey = base.cameraId,
                )
            }
        }
        return out
    }

    private fun physicalLens(base: CameraCapability, physId: String, mainEq: Double): CameraCapability? {
        val chars = cameraManager.getCameraCharacteristics(physId)
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
        if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW !in caps) return null
        val sensor = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val eq = equivalentFocalMm(focal, sensor?.width, sensor?.height) ?: return null
        val ratio = (eq / mainEq).toFloat()
        if (ratio in 0.9f..1.1f) return null
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val rawSizes = streamSizes(map, ImageFormat.RAW_SENSOR)
        val selectedRaw = chooseLargest(rawSizes) ?: return null
        val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val pixel = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val exposure = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val iso = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val label = if (ratio < 1f) "%.1f".format(java.util.Locale.US, ratio) else "%.0f".format(java.util.Locale.US, ratio)
        return base.copy(
            cameraId = "${base.cameraId}#$physId",
            physicalId = physId,
            lensLabel = label,
            lensZoom = ratio,
            cropFactor = 1,
            cropBaseKey = null,
            sensorOrientationDegrees = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: base.sensorOrientationDegrees,
            pixelArrayWidth = pixel?.width,
            pixelArrayHeight = pixel?.height,
            activeArrayWidth = active?.width() ?: base.activeArrayWidth,
            activeArrayHeight = active?.height() ?: base.activeArrayHeight,
            physicalSizeWidthMm = sensor?.width,
            physicalSizeHeightMm = sensor?.height,
            colorFilterArrangement = colorFilterName(chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)),
            whiteLevel = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL),
            blackLevelPattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.toString(),
            colorMatrix = colorMatrixOf(chars, CameraCharacteristics.SENSOR_COLOR_TRANSFORM1).ifEmpty { base.colorMatrix },
            daylightColorMatrix = daylightColorMatrixOf(chars).ifEmpty { base.daylightColorMatrix },
            forwardMatrix = forwardMatrixOf(chars).ifEmpty { base.forwardMatrix },
            referenceIlluminant1 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)?.toInt() ?: base.referenceIlluminant1,
            referenceIlluminant2 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: base.referenceIlluminant2,
            exposureTimeMinNs = exposure?.lower ?: base.exposureTimeMinNs,
            exposureTimeMaxNs = exposure?.upper ?: base.exposureTimeMaxNs,
            isoMin = iso?.lower ?: base.isoMin,
            isoMax = iso?.upper ?: base.isoMax,
            maxAnalogIso = chars.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY) ?: base.maxAnalogIso,
            focalLengthsMm = listOfNotNull(focal),
            apertures = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.toList().orEmpty(),
            minimumFocusDistanceDiopters = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE),
            hyperfocalDistanceDiopters = chars.get(CameraCharacteristics.LENS_INFO_HYPERFOCAL_DISTANCE),
            rawSizes = rawSizes,
            selectedRaw = selectedRaw,
            rawYuvCombination = CombinationProbe(CombinationStatus.NOT_PROBED, "Physical lens."),
            rawJpegCombination = CombinationProbe(CombinationStatus.NOT_PROBED, "Physical lens."),
            rawPreviewCombination = CombinationProbe(CombinationStatus.NOT_PROBED, "Physical lens."),
        )
    }

    private fun equivalentFocalMm(focal: Float?, width: Float?, height: Float?): Double? {
        if (focal == null || width == null || height == null || width <= 0f || height <= 0f) return null
        return focal * 43.27 / Math.hypot(width.toDouble(), height.toDouble())
    }

    private fun identity(nowEpochMs: Long) = DeviceCapabilityReport(
        generatedAtEpochMs = nowEpochMs,
        manufacturer = Build.MANUFACTURER,
        model = Build.MODEL,
        device = Build.DEVICE,
        hardware = Build.HARDWARE,
        socManufacturer = socManufacturer(),
        socModel = socModel(),
        sdkInt = Build.VERSION.SDK_INT,
        release = Build.VERSION.RELEASE,
        securityPatch = Build.VERSION.SECURITY_PATCH,
    )

    private fun inspectCamera(cameraId: String, notes: MutableList<String>): CameraCapability {
        val chars = try {
            cameraManager.getCameraCharacteristics(cameraId)
        } catch (security: SecurityException) {
            return CameraCapability(cameraId = cameraId, error = "Camera permission is required.")
        } catch (access: android.hardware.camera2.CameraAccessException) {
            return CameraCapability(cameraId = cameraId, error = "Camera access failed: ${access.message}")
        }
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        val capSet = caps.toSet()
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val rawSizes = streamSizes(map, ImageFormat.RAW_SENSOR)
        val yuvSizes = streamSizes(map, ImageFormat.YUV_420_888)
        val jpegSizes = streamSizes(map, ImageFormat.JPEG)
        val previewSizes = previewSizes(map)
        val selectedRaw = chooseLargest(rawSizes)
        val selectedPreview = choosePreviewSize(previewSizes)
        val previewSource = when {
            selectedPreview == null -> "No SurfaceTexture or YUV preview size was advertised."
            map?.getOutputSizes(android.graphics.SurfaceTexture::class.java)?.isNotEmpty() == true ->
                "SurfaceTexture output sizes."
            else -> "YUV sizes, because SurfaceTexture sizes were empty."
        }
        val exposure = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val iso = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val boost = chars.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE)
        val pixel = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val pre = chars.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
        val physical = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val requestNames = chars.availableCaptureRequestKeys.map { it.name }
        val resultKeys = chars.availableCaptureResultKeys
        val temperatureKey = resultKeys.firstOrNull { key ->
            val name = key.name.lowercase()
            "temperature" in name && "color" !in name
        }?.name
        val priorityModes = if (Build.VERSION.SDK_INT >= 36) readPriorityModes(chars) else emptyList()
        val awb = (chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()).map(::awbModeName)
        val ultra = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR in capSet
        return CameraCapability(
            cameraId = cameraId,
            lensFacing = lensFacingName(chars.get(CameraCharacteristics.LENS_FACING)),
            sensorOrientationDegrees = chars.get(CameraCharacteristics.SENSOR_ORIENTATION),
            hardwareLevel = hardwareLevelName(chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)),
            capabilities = caps.map(::capabilityName),
            rawSensorSupported = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in capSet,
            manualSensorSupported = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in capSet,
            manualPostProcessingSupported = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING in capSet,
            readSensorSettingsSupported = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS in capSet,
            burstCaptureSupported = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE in capSet,
            ultraHighResolutionSupported = ultra,
            logicalMultiCamera = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in capSet,
            physicalCameraIds = chars.physicalCameraIds.sorted(),
            pixelArrayWidth = pixel?.width,
            pixelArrayHeight = pixel?.height,
            activeArrayWidth = active?.width(),
            activeArrayHeight = active?.height(),
            preCorrectionActiveWidth = pre?.width(),
            preCorrectionActiveHeight = pre?.height(),
            physicalSizeWidthMm = physical?.width,
            physicalSizeHeightMm = physical?.height,
            colorFilterArrangement = colorFilterName(chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)),
            whiteLevel = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL),
            blackLevelPattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.toString(),
            colorMatrix = colorMatrixOf(chars, CameraCharacteristics.SENSOR_COLOR_TRANSFORM1),
            daylightColorMatrix = daylightColorMatrixOf(chars),
            forwardMatrix = forwardMatrixOf(chars),
            referenceIlluminant1 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)?.toInt(),
            referenceIlluminant2 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt(),
            timestampSource = timestampSourceName(chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)),
            maxFrameDurationNs = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION),
            exposureTimeMinNs = exposure?.lower,
            exposureTimeMaxNs = exposure?.upper,
            isoMin = iso?.lower,
            isoMax = iso?.upper,
            maxAnalogIso = chars.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY),
            postRawSensitivityBoostMin = boost?.lower,
            postRawSensitivityBoostMax = boost?.upper,
            apertures = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.toList().orEmpty(),
            focalLengthsMm = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList().orEmpty(),
            minimumFocusDistanceDiopters = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE),
            hyperfocalDistanceDiopters = chars.get(CameraCharacteristics.LENS_INFO_HYPERFOCAL_DISTANCE),
            focusDistanceCalibration = focusCalibrationName(chars.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)),
            aeModes = (chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES) ?: intArrayOf()).map(::aeModeName),
            aePriorityModes = priorityModes,
            hybridExposureSupported = "SENSOR_EXPOSURE_TIME_PRIORITY" in priorityModes,
            afModes = (chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()).map(::afModeName),
            awbModes = awb,
            awbOffOffered = false,
            maxRawStreams = chars.get(CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_RAW),
            maxProcessedStreams = chars.get(CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_PROC),
            maxProcessedStallingStreams = chars.get(CameraCharacteristics.REQUEST_MAX_NUM_OUTPUT_PROC_STALLING),
            syncMaxLatency = syncLatencyName(chars.get(CameraCharacteristics.SYNC_MAX_LATENCY)),
            rawSizes = rawSizes,
            rawHighResolutionSizes = highResolutionSizes(map, ImageFormat.RAW_SENSOR),
            rawMaximumResolutionSizes = maximumResolutionRawSizes(chars, ultra),
            yuvSizes = yuvSizes,
            jpegSizes = jpegSizes,
            previewSizes = previewSizes,
            selectedRaw = selectedRaw,
            selectedPreview = selectedPreview,
            previewSizeSource = previewSource,
            rawYuvCombination = probePair(cameraId, selectedRaw, yuvSizes, ImageFormat.YUV_420_888, "YUV"),
            rawJpegCombination = probePair(cameraId, selectedRaw, jpegSizes, ImageFormat.JPEG, "JPEG"),
            rawPreviewCombination = probePair(cameraId, selectedRaw, previewSizes, ImageFormat.PRIVATE, "preview"),
            sensorTemperatureKey = temperatureKey,
            availableResultKeyCount = resultKeys.size,
            exposureRequestKeyPresent = requestNames.any { "exposureTime" in it },
            sensitivityRequestKeyPresent = requestNames.any { it.endsWith("sensor.sensitivity") || it.endsWith("SENSOR_SENSITIVITY") },
            focusRequestKeyPresent = requestNames.any { "focusDistance" in it },
            mandatoryRawCombinations = mandatoryRaw(chars),
        ).also {
            if ("OFF" in awb) {
                notes += "Camera $cameraId advertises AWB off. It is not offered, because this build does not apply a calibrated color matrix."
            }
        }
    }

    private fun probePair(
        cameraId: String,
        raw: StreamSize?,
        others: List<StreamSize>,
        format: Int,
        label: String,
    ): CombinationProbe {
        if (raw == null) return CombinationProbe(CombinationStatus.NOT_PROBED, "No standard RAW size.")
        val other = if (format == ImageFormat.PRIVATE) choosePreviewSize(others) else chooseLargest(others)
        if (other == null) return CombinationProbe(CombinationStatus.NOT_PROBED, "No $label size.")
        if (Build.VERSION.SDK_INT < 35) {
            return CombinationProbe(CombinationStatus.NOT_PROBED, "CameraDeviceSetup requires API 35.")
        }
        return probeWithDeviceSetup(cameraId, raw, other, format, label)
    }

    @RequiresApi(35)
    private fun probeWithDeviceSetup(
        cameraId: String,
        raw: StreamSize,
        other: StreamSize,
        format: Int,
        label: String,
    ): CombinationProbe {
        return try {
            if (!cameraManager.isCameraDeviceSetupSupported(cameraId)) {
                return CombinationProbe(
                    CombinationStatus.NOT_PROBED,
                    "CameraDeviceSetup is not supported for camera $cameraId.",
                )
            }
            val setup = cameraManager.getCameraDeviceSetup(cameraId)
            val configuration = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(
                    OutputConfiguration(ImageFormat.RAW_SENSOR, Size(raw.width, raw.height)),
                    OutputConfiguration(format, Size(other.width, other.height)),
                ),
            )
            val supported = setup.isSessionConfigurationSupported(configuration)
            CombinationProbe(
                status = if (supported) CombinationStatus.SUPPORTED else CombinationStatus.UNSUPPORTED,
                detail = "Probed RAW ${raw.width}x${raw.height} + $label ${other.width}x${other.height} without opening the camera.",
            )
        } catch (error: Exception) {
            CombinationProbe(CombinationStatus.ERROR, error.message ?: error.javaClass.simpleName)
        }
    }

    @RequiresApi(36)
    private fun readPriorityModes(chars: CameraCharacteristics): List<String> {
        val modes = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_PRIORITY_MODES) ?: return emptyList()
        return modes.map(::aePriorityName)
    }

    private fun streamSizes(map: StreamConfigurationMap?, format: Int): List<StreamSize> {
        if (map == null) return emptyList()
        val sizes = try {
            if (!map.isOutputSupportedFor(format)) return emptyList()
            map.getOutputSizes(format)
        } catch (_: IllegalArgumentException) {
            null
        } ?: return emptyList()
        return sizes.map { size ->
            StreamSize(
                width = size.width,
                height = size.height,
                minFrameDurationNs = duration(map.getOutputMinFrameDuration(format, size)),
                stallDurationNs = duration(map.getOutputStallDuration(format, size)),
            )
        }
    }

    private fun previewSizes(map: StreamConfigurationMap?): List<StreamSize> {
        if (map == null) return emptyList()
        val textureSizes = map.getOutputSizes(android.graphics.SurfaceTexture::class.java)
        if (textureSizes != null && textureSizes.isNotEmpty()) {
            return textureSizes.map { size ->
                StreamSize(
                    width = size.width,
                    height = size.height,
                    minFrameDurationNs = duration(map.getOutputMinFrameDuration(android.graphics.SurfaceTexture::class.java, size)),
                    stallDurationNs = duration(map.getOutputStallDuration(android.graphics.SurfaceTexture::class.java, size)),
                )
            }
        }
        return streamSizes(map, ImageFormat.YUV_420_888)
    }

    private fun highResolutionSizes(map: StreamConfigurationMap?, format: Int): List<StreamSize> {
        if (map == null) return emptyList()
        val sizes = map.getHighResolutionOutputSizes(format) ?: return emptyList()
        return sizes.map { size ->
            StreamSize(
                width = size.width,
                height = size.height,
                minFrameDurationNs = duration(map.getOutputMinFrameDuration(format, size)),
                stallDurationNs = duration(map.getOutputStallDuration(format, size)),
            )
        }
    }

    private fun maximumResolutionRawSizes(chars: CameraCharacteristics, ultraHigh: Boolean): List<StreamSize> {
        if (!ultraHigh || Build.VERSION.SDK_INT < 31) return emptyList()
        val map = try {
            chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
        } catch (_: IllegalArgumentException) {
            null
        } ?: return emptyList()
        return streamSizes(map, ImageFormat.RAW_SENSOR)
    }

    private fun mandatoryRaw(chars: CameraCharacteristics): List<String> {
        val combos = chars.get(CameraCharacteristics.SCALER_MANDATORY_STREAM_COMBINATIONS) ?: return emptyList()
        return combos.mapNotNull { combo -> describeIfRaw(combo) }
    }

    private fun describeIfRaw(combo: MandatoryStreamCombination): String? {
        val parts = combo.streamsInformation.map { info ->
            val sizes = info.availableSizes
            val sizeText = when {
                maximumSizeStream(info) -> "maximum size"
                sizes.isEmpty() -> "no size"
                else -> sizes.joinToString(",") { "${it.width}x${it.height}" }
            }
            "${imageFormatName(info.format)} $sizeText"
        }
        val raw = combo.streamsInformation.any { it.format == ImageFormat.RAW_SENSOR }
        if (!raw) return null
        return "${combo.description}: ${parts.joinToString(" + ")}"
    }

    private fun maximumSizeStream(info: MandatoryStreamCombination.MandatoryStreamInformation): Boolean {
        if (Build.VERSION.SDK_INT < 31) return false
        return maximumSizeStreamApi31(info)
    }

    @RequiresApi(31)
    private fun maximumSizeStreamApi31(info: MandatoryStreamCombination.MandatoryStreamInformation): Boolean =
        info.isMaximumSize

    private fun duration(value: Long): Long = if (value < 0) 0 else value

    /** Camera2 colour matrices, stored as numerator and denominator pairs. */
    private fun colorMatrixOf(
        chars: CameraCharacteristics,
        key: CameraCharacteristics.Key<android.hardware.camera2.params.ColorSpaceTransform>,
    ): List<Int> {
        val transform = chars.get(key) ?: return emptyList()
        val out = ArrayList<Int>(18)
        for (row in 0 until 3) {
            for (column in 0 until 3) {
                val value = transform.getElement(column, row)
                val den = value.denominator
                if (den == 0) return emptyList()
                out += value.numerator
                out += den
            }
        }
        return out
    }

    private fun daylightColorMatrixOf(chars: CameraCharacteristics): List<Int> {
        val second = colorMatrixOf(chars, CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)
        val first = colorMatrixOf(chars, CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)
        return if (useSecondIlluminant(chars) && second.isNotEmpty()) second else first.ifEmpty { second }
    }

    private fun forwardMatrixOf(chars: CameraCharacteristics): List<Int> {
        val second = colorMatrixOf(chars, CameraCharacteristics.SENSOR_FORWARD_MATRIX2)
        val first = colorMatrixOf(chars, CameraCharacteristics.SENSOR_FORWARD_MATRIX1)
        return if (useSecondIlluminant(chars) && second.isNotEmpty()) second else first.ifEmpty { second }
    }

    /** ColorMatrix2 belongs to illuminant 2. Use it only when that illuminant is closer to daylight. */
    private fun useSecondIlluminant(chars: CameraCharacteristics): Boolean {
        val first = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)?.toInt()
        val second = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: return true
        if (daylightScore(second) <= daylightScore(first)) return true
        return false
    }

    private fun daylightScore(illuminant: Int?): Int = when (illuminant) {
        null -> 3
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D65,
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAYLIGHT,
        -> 0
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D75,
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D55,
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FINE_WEATHER,
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_CLOUDY_WEATHER,
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_SHADE,
        -> 1
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D50,
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_C,
        -> 2
        else -> 4
    }
}
