package com.meteorcam.camera.inspect

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.os.Build
import androidx.annotation.RequiresApi

internal fun hardwareLevelName(level: Int?): String = when (level) {
    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
    null -> "not advertised"
    else -> "UNKNOWN_$level"
}

internal fun lensFacingName(facing: Int?): String = when (facing) {
    CameraCharacteristics.LENS_FACING_BACK -> "BACK"
    CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
    CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
    null -> "UNKNOWN"
    else -> "UNKNOWN_$facing"
}

internal fun capabilityName(value: Int): String = when (value) {
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE -> "BACKWARD_COMPATIBLE"
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR -> "MANUAL_SENSOR"
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING -> "MANUAL_POST_PROCESSING"
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW -> "RAW"
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING -> "PRIVATE_REPROCESSING"
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS -> "READ_SENSOR_SETTINGS"
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE -> "BURST_CAPTURE"
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING -> "YUV_REPROCESSING"
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT -> "DEPTH_OUTPUT"
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO -> "CONSTRAINED_HIGH_SPEED_VIDEO"
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MOTION_TRACKING -> "MOTION_TRACKING"
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA -> "LOGICAL_MULTI_CAMERA"
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME -> "MONOCHROME"
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_SECURE_IMAGE_DATA -> "SECURE_IMAGE_DATA"
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_SYSTEM_CAMERA -> "SYSTEM_CAMERA"
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_OFFLINE_PROCESSING -> "OFFLINE_PROCESSING"
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR -> "ULTRA_HIGH_RESOLUTION_SENSOR"
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_REMOSAIC_REPROCESSING -> "REMOSAIC_REPROCESSING"
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT -> "DYNAMIC_RANGE_TEN_BIT"
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_STREAM_USE_CASE -> "STREAM_USE_CASE"
    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_COLOR_SPACE_PROFILES -> "COLOR_SPACE_PROFILES"
    else -> "UNKNOWN_$value"
}

internal fun timestampSourceName(value: Int?): String? = when (value) {
    CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN -> "UNKNOWN"
    CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> "REALTIME"
    null -> null
    else -> "UNKNOWN_$value"
}

internal fun colorFilterName(value: Int?): String? = when (value) {
    CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> "RGGB"
    CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> "GRBG"
    CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> "GBRG"
    CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> "BGGR"
    CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGB -> "RGB"
    CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_MONO -> "MONO"
    CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_NIR -> "NIR"
    null -> null
    else -> "UNKNOWN_$value"
}

internal fun focusCalibrationName(value: Int?): String? = when (value) {
    CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED -> "UNCALIBRATED"
    CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE -> "APPROXIMATE"
    CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED -> "CALIBRATED"
    null -> null
    else -> "UNKNOWN_$value"
}

internal fun syncLatencyName(value: Int?): String? = when (value) {
    CameraMetadata.SYNC_MAX_LATENCY_PER_FRAME_CONTROL -> "PER_FRAME_CONTROL"
    CameraMetadata.SYNC_MAX_LATENCY_UNKNOWN -> "UNKNOWN"
    null -> null
    else -> "UNKNOWN_$value"
}

internal fun aeModeName(value: Int): String = when (value) {
    CameraMetadata.CONTROL_AE_MODE_OFF -> "OFF"
    CameraMetadata.CONTROL_AE_MODE_ON -> "ON"
    CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH -> "ON_AUTO_FLASH"
    CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH -> "ON_ALWAYS_FLASH"
    CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH_REDEYE -> "ON_AUTO_FLASH_REDEYE"
    CameraMetadata.CONTROL_AE_MODE_ON_EXTERNAL_FLASH -> "ON_EXTERNAL_FLASH"
    CameraMetadata.CONTROL_AE_MODE_ON_LOW_LIGHT_BOOST_BRIGHTNESS_PRIORITY -> "ON_LOW_LIGHT_BOOST_BRIGHTNESS_PRIORITY"
    else -> "UNKNOWN_$value"
}

internal fun afModeName(value: Int): String = when (value) {
    CameraMetadata.CONTROL_AF_MODE_OFF -> "OFF"
    CameraMetadata.CONTROL_AF_MODE_AUTO -> "AUTO"
    CameraMetadata.CONTROL_AF_MODE_MACRO -> "MACRO"
    CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO -> "CONTINUOUS_VIDEO"
    CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE -> "CONTINUOUS_PICTURE"
    CameraMetadata.CONTROL_AF_MODE_EDOF -> "EDOF"
    else -> "UNKNOWN_$value"
}

internal fun awbModeName(value: Int): String = when (value) {
    CameraMetadata.CONTROL_AWB_MODE_OFF -> "OFF"
    CameraMetadata.CONTROL_AWB_MODE_AUTO -> "AUTO"
    CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT -> "INCANDESCENT"
    CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT -> "FLUORESCENT"
    CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT -> "WARM_FLUORESCENT"
    CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT -> "DAYLIGHT"
    CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT -> "CLOUDY_DAYLIGHT"
    CameraMetadata.CONTROL_AWB_MODE_TWILIGHT -> "TWILIGHT"
    CameraMetadata.CONTROL_AWB_MODE_SHADE -> "SHADE"
    else -> "UNKNOWN_$value"
}

internal fun afModeFromName(name: String): Int? = when (name) {
    "OFF" -> CameraMetadata.CONTROL_AF_MODE_OFF
    "AUTO" -> CameraMetadata.CONTROL_AF_MODE_AUTO
    "MACRO" -> CameraMetadata.CONTROL_AF_MODE_MACRO
    "CONTINUOUS_VIDEO" -> CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
    "CONTINUOUS_PICTURE" -> CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
    "EDOF" -> CameraMetadata.CONTROL_AF_MODE_EDOF
    else -> null
}

internal fun awbModeFromName(name: String): Int? = when (name) {
    "OFF" -> CameraMetadata.CONTROL_AWB_MODE_OFF
    "AUTO" -> CameraMetadata.CONTROL_AWB_MODE_AUTO
    "INCANDESCENT" -> CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT
    "FLUORESCENT" -> CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT
    "WARM_FLUORESCENT" -> CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT
    "DAYLIGHT" -> CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT
    "CLOUDY_DAYLIGHT" -> CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
    "TWILIGHT" -> CameraMetadata.CONTROL_AWB_MODE_TWILIGHT
    "SHADE" -> CameraMetadata.CONTROL_AWB_MODE_SHADE
    else -> null
}

@RequiresApi(36)
internal fun aePriorityName(value: Int): String = when (value) {
    CameraMetadata.CONTROL_AE_PRIORITY_MODE_OFF -> "OFF"
    CameraMetadata.CONTROL_AE_PRIORITY_MODE_SENSOR_SENSITIVITY_PRIORITY -> "SENSOR_SENSITIVITY_PRIORITY"
    CameraMetadata.CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY -> "SENSOR_EXPOSURE_TIME_PRIORITY"
    else -> "UNKNOWN_$value"
}

internal fun imageFormatName(format: Int): String = when (format) {
    android.graphics.ImageFormat.RAW_SENSOR -> "RAW_SENSOR"
    android.graphics.ImageFormat.YUV_420_888 -> "YUV_420_888"
    android.graphics.ImageFormat.JPEG -> "JPEG"
    android.graphics.ImageFormat.PRIVATE -> "PRIVATE"
    android.graphics.ImageFormat.RAW10 -> "RAW10"
    android.graphics.ImageFormat.RAW12 -> "RAW12"
    else -> "FORMAT_$format"
}

internal fun socManufacturer(): String? =
    if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER else null

internal fun socModel(): String? =
    if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else null
