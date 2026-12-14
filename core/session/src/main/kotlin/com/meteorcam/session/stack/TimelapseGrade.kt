package com.meteorcam.session.stack

import kotlin.math.asinh

/**
 * Per-frame grade for a timelapse.
 * The sky is held dark, color is balanced from the frame itself, and a bright
 * meteor is kept near white. Star-catching stretch is intentionally gentle.
 */
data class SkyGrade(
    val black: Float,
    val white: Float,
    val gainR: Float,
    val gainG: Float,
    val gainB: Float,
)

fun blackLevelOf(pattern: String?): Float {
    if (pattern.isNullOrBlank()) return 0f
    val numbers = Regex("\\d+(?:\\.\\d+)?").findAll(pattern).map { it.value.toFloat() }.toList()
    if (numbers.isEmpty()) return 0f
    return numbers.sum() / numbers.size
}

fun skyGrade(red: FloatArray, green: FloatArray, blue: FloatArray, count: Int): SkyGrade {
    if (count < 8) return SkyGrade(0f, 1f, 1f, 1f, 1f)
    val reds = red.copyOf(count).also { it.sort() }
    val greens = green.copyOf(count).also { it.sort() }
    val blues = blue.copyOf(count).also { it.sort() }
    fun at(values: FloatArray, fraction: Float): Float {
        val index = (count * fraction).toInt().coerceIn(0, count - 1)
        return values[index]
    }
    val medR = at(reds, 0.5f).coerceAtLeast(1f)
    val medG = at(greens, 0.5f).coerceAtLeast(1f)
    val medB = at(blues, 0.5f).coerceAtLeast(1f)
    val gainR = (medG / medR).coerceIn(0.55f, 2.2f)
    val gainB = (medG / medB).coerceIn(0.55f, 2.2f)
    val luma = FloatArray(count)
    for (index in 0 until count) {
        luma[index] = 0.25f * red[index] * gainR + 0.5f * green[index] + 0.25f * blue[index] * gainB
    }
    luma.sort()
    val sky = at(luma, 0.5f)
    val highlight = at(luma, 0.995f)
    val headroom = (highlight - sky).coerceAtLeast(1f)
    val white = maxOf(sky + headroom, sky + 64f)
    val black = if (headroom < sky * 0.35f) sky * 0.08f else sky - headroom * 0.18f
    return SkyGrade(black, white.coerceAtLeast(black + 8f), gainR, 1f, gainB)
}

/**
 * Stretch for a stacked preview. The sky median stays near black, and only real
 * highlights are pushed toward white. Stretching the noise from the 1st to the
 * 99th percentile paints the whole frame bright.
 */
fun astroPreviewGrade(red: FloatArray, green: FloatArray, blue: FloatArray, count: Int): SkyGrade {
    if (count < 8) return SkyGrade(0f, 1f, 1f, 1f, 1f)
    val reds = red.copyOf(count).also { it.sort() }
    val greens = green.copyOf(count).also { it.sort() }
    val blues = blue.copyOf(count).also { it.sort() }
    fun at(values: FloatArray, fraction: Float): Float {
        val index = (count * fraction).toInt().coerceIn(0, count - 1)
        return values[index]
    }
    val medR = at(reds, 0.5f).coerceAtLeast(1f)
    val medG = at(greens, 0.5f).coerceAtLeast(1f)
    val medB = at(blues, 0.5f).coerceAtLeast(1f)
    val gainR = (medG / medR).coerceIn(0.55f, 2.2f)
    val gainB = (medG / medB).coerceIn(0.55f, 2.2f)
    val luma = FloatArray(count)
    for (index in 0 until count) {
        luma[index] = 0.25f * red[index] * gainR + 0.5f * green[index] + 0.25f * blue[index] * gainB
    }
    luma.sort()
    val sky = at(luma, 0.5f)
    val shoulder = at(luma, 0.9f)
    val highlight = at(luma, 0.998f)
    val sigma = (shoulder - sky).coerceAtLeast(1f)
    val black = sky - sigma * 0.15f
    // A few DN of read noise must stay near black. Stars and meteors still set the white point when they are actually bright.
    val white = maxOf(highlight, sky + sigma * 8f, sky + 64f)
    return SkyGrade(black, white.coerceAtLeast(black + 8f), gainR, 1f, gainB)
}

fun timelapseTone(luma: Float, grade: SkyGrade): Float {
    val span = grade.white - grade.black
    if (span < 1f) return 0f
    val x = (luma - grade.black) / span
    if (x <= 0f) return 0f
    val curve = 2.2f
    return (asinh(x * curve) / asinh(curve)).coerceIn(0f, 1f)
}

/** Keeps color ratios. A pixel at or below the black point stays black instead of being stretched into noise. */
fun gradedChannel(linear: Float, luma: Float, tone: Float): Int {
    if (luma <= 1f || tone <= 0f) return 0
    return (linear * tone / luma * 255f).toInt().coerceIn(0, 255)
}
