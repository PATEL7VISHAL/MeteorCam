package com.meteorcam.app.ui.camera

import android.graphics.Matrix
import android.graphics.RectF
import android.view.Surface
import android.view.TextureView
import kotlin.math.min

/** Rotation that makes a camera buffer upright for the current display, matching saved JPEG orientation. */
internal fun previewRotationDegrees(sensorOrientation: Int, displayRotation: Int, facingBack: Boolean): Int {
    val deviceDegrees = when (displayRotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }
    return if (facingBack) {
        (sensorOrientation - deviceDegrees + 360) % 360
    } else {
        (360 - ((sensorOrientation + deviceDegrees) % 360)) % 360
    }
}

/**
 * Shows the whole sensor frame, upright, inside the view.
 * The scale fits the frame (contain). Leftover space stays empty instead of cropping or stretching.
 * The rotation is the one that already keeps the picture upright.
 */
internal fun TextureView.applyPreviewFrame(
    bufferWidth: Int,
    bufferHeight: Int,
    sensorOrientation: Int,
    facingBack: Boolean,
) {
    if (bufferWidth <= 0 || bufferHeight <= 0) return
    surfaceTexture?.setDefaultBufferSize(bufferWidth, bufferHeight)
    val viewW = width
    val viewH = height
    if (viewW == 0 || viewH == 0) return
    val rotation = previewRotationDegrees(
        sensorOrientation,
        display?.rotation ?: Surface.ROTATION_0,
        facingBack,
    )
    val matrix = Matrix()
    val viewRect = RectF(0f, 0f, viewW.toFloat(), viewH.toFloat())
    val centerX = viewRect.centerX()
    val centerY = viewRect.centerY()
    val swapped = rotation == 90 || rotation == 270
    val bufferRect = if (swapped) {
        RectF(0f, 0f, bufferHeight.toFloat(), bufferWidth.toFloat())
    } else {
        RectF(0f, 0f, bufferWidth.toFloat(), bufferHeight.toFloat())
    }
    bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
    matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
    val fit = min(viewW.toFloat() / bufferRect.width(), viewH.toFloat() / bufferRect.height())
    matrix.postScale(fit, fit, centerX, centerY)
    if (swapped) {
        matrix.postRotate((rotation + 270f) % 360f, centerX, centerY)
    } else if (rotation == 180) {
        matrix.postRotate(180f, centerX, centerY)
    }
    setTransform(matrix)
}
