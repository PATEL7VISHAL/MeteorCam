package com.meteorcam.camera.dng

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.media.ExifInterface
import android.media.Image
import android.view.Surface
import java.io.OutputStream

internal object DngWriter {
    fun write(
        characteristics: CameraCharacteristics,
        result: CaptureResult,
        image: Image,
        output: OutputStream,
        orientationDegrees: Int,
        description: String,
    ) {
        android.hardware.camera2.DngCreator(characteristics, result).use { creator ->
            creator.setOrientation(exifOrientation(orientationDegrees))
            creator.setDescription(description)
            creator.writeImage(output, image)
        }
    }
}

internal fun jpegOrientationDegrees(sensorOrientation: Int, deviceRotation: Int, facingBack: Boolean): Int {
    val deviceDegrees = when (deviceRotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }
    return if (facingBack) {
        (sensorOrientation - deviceDegrees + 360) % 360
    } else {
        val mirrored = (sensorOrientation + deviceDegrees) % 360
        (360 - mirrored) % 360
    }
}

internal fun exifOrientation(degrees: Int): Int = when (degrees) {
    90 -> ExifInterface.ORIENTATION_ROTATE_90
    180 -> ExifInterface.ORIENTATION_ROTATE_180
    270 -> ExifInterface.ORIENTATION_ROTATE_270
    else -> ExifInterface.ORIENTATION_NORMAL
}
