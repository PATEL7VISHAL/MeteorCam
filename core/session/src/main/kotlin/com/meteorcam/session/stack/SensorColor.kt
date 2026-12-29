package com.meteorcam.session.stack

import kotlin.math.max

/**
 * Turns demosaiced camera RGB into linear sRGB with the phone colour matrices.
 * Daylight white balance is applied first, then the forward matrix, then XYZ to sRGB.
 * Empty matrices leave the planes as they are. The stacked Bayer mean is not changed.
 */
fun applySensorColor(
    red: FloatArray,
    green: FloatArray,
    blue: FloatArray,
    colorMatrix: List<Int>,
    forwardMatrix: List<Int>,
    daylight: Boolean = true,
) {
    val size = minOf(red.size, green.size, blue.size)
    if (size == 0) return
    val camera = rationalsToMatrix(colorMatrix) ?: return
    val forward = rationalsToMatrix(forwardMatrix) ?: return
    val white = if (daylight) XYZ_D65 else XYZ_A
    val camR = camera[0] * white[0] + camera[1] * white[1] + camera[2] * white[2]
    val camG = camera[3] * white[0] + camera[4] * white[1] + camera[5] * white[2]
    val camB = camera[6] * white[0] + camera[7] * white[1] + camera[8] * white[2]
    if (camR <= 1e-4f || camG <= 1e-4f || camB <= 1e-4f) return
    val gainR = camG / camR
    val gainB = camG / camB
    for (i in 0 until size) {
        val r = red[i] * gainR
        val g = green[i]
        val b = blue[i] * gainB
        val x = forward[0] * r + forward[1] * g + forward[2] * b
        val y = forward[3] * r + forward[4] * g + forward[5] * b
        val z = forward[6] * r + forward[7] * g + forward[8] * b
        val x65 = BRADFORD_D50_D65[0] * x + BRADFORD_D50_D65[1] * y + BRADFORD_D50_D65[2] * z
        val y65 = BRADFORD_D50_D65[3] * x + BRADFORD_D50_D65[4] * y + BRADFORD_D50_D65[5] * z
        val z65 = BRADFORD_D50_D65[6] * x + BRADFORD_D50_D65[7] * y + BRADFORD_D50_D65[8] * z
        red[i] = max(0f, XYZ_TO_SRGB[0] * x65 + XYZ_TO_SRGB[1] * y65 + XYZ_TO_SRGB[2] * z65)
        green[i] = max(0f, XYZ_TO_SRGB[3] * x65 + XYZ_TO_SRGB[4] * y65 + XYZ_TO_SRGB[5] * z65)
        blue[i] = max(0f, XYZ_TO_SRGB[6] * x65 + XYZ_TO_SRGB[7] * y65 + XYZ_TO_SRGB[8] * z65)
    }
}

internal fun rationalsToMatrix(values: List<Int>): FloatArray? {
    if (values.size < 18) return null
    val matrix = FloatArray(9)
    for (i in 0 until 9) {
        val den = values[i * 2 + 1]
        if (den == 0) return null
        matrix[i] = values[i * 2].toFloat() / den.toFloat()
    }
    return matrix
}

private val XYZ_D65 = floatArrayOf(0.95047f, 1f, 1.08883f)
private val XYZ_A = floatArrayOf(1.09850f, 1f, 0.35585f)
private val BRADFORD_D50_D65 = floatArrayOf(
    0.9555766f, -0.0230393f, 0.0631636f,
    -0.0282895f, 1.0099416f, 0.0210077f,
    0.0122982f, -0.0204830f, 1.3299098f,
)
private val XYZ_TO_SRGB = floatArrayOf(
    3.2404542f, -1.5371385f, -0.4985314f,
    -0.9692660f, 1.8760108f, 0.0415560f,
    0.0556434f, -0.2040259f, 1.0572252f,
)
