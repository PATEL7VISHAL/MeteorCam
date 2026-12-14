package com.meteorcam.session.stack

import java.util.stream.IntStream
import kotlin.math.asinh
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

fun blackLevelOf(pattern: String?): Float {
    if (pattern.isNullOrBlank()) return 0f
    val numbers = Regex("\\d+(?:\\.\\d+)?").findAll(pattern).map { it.value.toFloat() }.toList()
    if (numbers.isEmpty()) return 0f
    return numbers.sum() / numbers.size
}

/**
 * Carries sky color and noise estimates from frame to frame so a timelapse does not flicker.
 * Pass the same instance for every frame of one run; use a fresh one for a still image.
 */
class AstroSmoothing(private val keep: Float = 0.8f) {
    internal var sigma = 0f
    internal var wbR = 1f
    internal var wbB = 1f
    private var primed = false

    internal fun blend(newSigma: Float, newWbR: Float, newWbB: Float) {
        if (!primed) {
            sigma = newSigma
            wbR = newWbR
            wbB = newWbB
            primed = true
        } else {
            // Noise falls as the temporal average fills up, so a drop is followed quickly and only a rise is smoothed.
            val hold = if (newSigma < sigma) keep * 0.5f else keep
            sigma = sigma * hold + newSigma * (1f - hold)
            wbR = wbR * keep + newWbR * (1f - keep)
            wbB = wbB * keep + newWbB * (1f - keep)
        }
    }
}

/**
 * Rolling average over the last few frames of a timelapse, applied before grading.
 * Noise falls by about the square root of [window] while stars barely move across a few short exposures.
 * Used by one thread only, one instance per run.
 */
class TemporalMean(private val window: Int) {
    private var mean: Array<FloatArray>? = null
    private var seen = 0

    /** Replaces the planes with the rolling average that includes them. */
    fun blend(red: FloatArray, green: FloatArray, blue: FloatArray) {
        if (window <= 1) return
        val planes = arrayOf(red, green, blue)
        val state = mean
        if (state == null || state[0].size != red.size) {
            mean = Array(3) { planes[it].copyOf() }
            seen = 1
            return
        }
        seen += 1
        val weight = 1f / min(seen, window)
        for (c in 0 until 3) {
            val m = state[c]
            val frame = planes[c]
            val chunks = max(1, Runtime.getRuntime().availableProcessors())
            val per = (m.size + chunks - 1) / chunks
            parallelRows(chunks) { from, to ->
                for (chunk in from until to) {
                    val start = chunk * per
                    val end = min(m.size, start + per)
                    for (i in start until end) {
                        val next = m[i] + (frame[i] - m[i]) * weight
                        m[i] = next
                        frame[i] = next
                    }
                }
            }
        }
    }
}

private const val CURVE = 0.4f
private const val PEDESTAL = 0.11f
private const val SATURATION = 0.8f
private val WIDE_PASSES = 1
private val WIDE_FACTOR = 4
private val CHROMA_FACTOR = 2
private val CHROMA_PASSES = 2
private val SKY_CHROMA_KEEP = 0.35f
private val SKY_EDGE = 3.5f
private const val WHITE_SIGMAS = 60f
private const val TONE_STEPS = 16f

// Tone curve sampled at 1/16 sigma steps so the pixel loop does no transcendental math.
private val TONE_POSITIVE = FloatArray((WHITE_SIGMAS * TONE_STEPS).toInt() + 1) { index ->
    PEDESTAL + (1f - PEDESTAL) * asinh(index / TONE_STEPS * CURVE) / asinh(WHITE_SIGMAS * CURVE)
}
private val TONE_NEGATIVE = FloatArray(16 * TONE_STEPS.toInt()) { index -> PEDESTAL * exp(-index / TONE_STEPS * 0.25f) }
private val SKY_TINT_R = 0.86f
private val SKY_TINT_G = 0.97f
private val SKY_TINT_B = 1.2f

/**
 * Turns linear red, green and blue planes (black level already removed) into display pixels.
 *
 * The sky gradient and lens vignetting are measured on a coarse grid and removed, so the whole
 * frame sits on one level. That level is then lifted to a dark blue pedestal instead of being
 * clipped to black, noise below it is compressed softly, colour is blurred more than brightness,
 * and a moderate saturation boost keeps stars colourful. The planes are overwritten.
 */
fun astroGrade(
    red: FloatArray,
    green: FloatArray,
    blue: FloatArray,
    width: Int,
    height: Int,
    smoothing: AstroSmoothing = AstroSmoothing(),
    crisp: Boolean = false,
): IntArray {
    val size = width * height
    val pixels = IntArray(size)
    if (width < 2 || height < 2 || red.size < size || green.size < size || blue.size < size) return pixels
    val planes = arrayOf(red, green, blue)
    val grid = BackgroundGrid.measure(planes, width, height)
    val wbR = (grid.median[1] / max(grid.median[0], 1f)).coerceIn(0.55f, 2.2f)
    val wbB = (grid.median[1] / max(grid.median[2], 1f)).coerceIn(0.55f, 2.2f)
    val wbG = 1f

    val luma = FloatArray(size)
    // Residual per channel: background removed, vignetting flattened, white balanced.
    parallelRows(height) { y0, y1 ->
        val interpolator = grid.interpolator()
        val bg = FloatArray(3)
        for (y in y0 until y1) {
            for (x in 0 until width) {
                val flat = interpolator.at(x, y, bg)
                val i = y * width + x
                val r = (red[i] - bg[0]) * flat
                val g = (green[i] - bg[1]) * flat
                val b = (blue[i] - bg[2]) * flat
                red[i] = r
                green[i] = g
                blue[i] = b
                luma[i] = 0.25f * r * wbR + 0.5f * g * wbG + 0.25f * b * wbB
            }
        }
    }
    val sigma = noiseSigma(luma, width, height)
    val starBalance = starBalance(red, green, blue, luma, sigma, wbR, wbB)
    smoothing.blend(sigma, starBalance.first, starBalance.second)
    val sigmaUsed = max(smoothing.sigma, 0.25f)
    val gainR = smoothing.wbR
    val gainB = smoothing.wbB

    val scratch = FloatArray(size)
    // Sky grain is smoothed harder than stars: the wide copy is mixed in only where the signal is near the noise.
    // Stars are clipped out of the sky copy so their light cannot spread into a square halo around them.
    val wideCeiling = 4f * sigmaUsed
    val wide = FloatArray(size) { min(luma[it], wideCeiling) }
    val raw = luma.copyOf()
    boxBlur(luma, scratch, width, height)
    blurScaled(wide, width, height, if (crisp) 2 else WIDE_FACTOR, WIDE_PASSES)
    for (plane in planes) {
        blurScaled(plane, width, height, if (crisp) 1 else CHROMA_FACTOR, CHROMA_PASSES)
    }

    val positiveTone = TONE_POSITIVE
    val negativeTone = TONE_NEGATIVE
    val inverseSigma = 1f / sigmaUsed
    val skyEdge = if (crisp) 2f else SKY_EDGE
    val starBoost = if (crisp) 0.3f else 0f
    parallelRows(height) { y0, y1 ->
        for (y in y0 until y1) {
            for (x in 0 until width) {
                val i = y * width + x
                val soft = luma[i] * inverseSigma
                val skyMix = (1f - (soft - skyEdge) / 4f).coerceIn(0f, 1f)
                // Stars use the unblurred luma so their cores stay crisp; only the sky takes the 3x3 blur.
                val sharp = raw[i] * inverseSigma + (soft - raw[i] * inverseSigma) * skyMix
                val wideSignal = wide[i] * inverseSigma
                val signal = sharp + (wideSignal - sharp) * skyMix + starBoost * (1f - skyMix) * max(sharp - wideSignal, 0f)
                val tone = if (signal < 0f) {
                    negativeTone[min((-signal * TONE_STEPS).toInt(), negativeTone.size - 1)]
                } else {
                    positiveTone[min((signal * TONE_STEPS).toInt(), positiveTone.size - 1)]
                }
                val r = red[i] * gainR
                val g = green[i] * wbG
                val b = blue[i] * gainB
                val smoothLuma = 0.25f * r + 0.5f * g + 0.25f * b
                // Colour offset relative to local brightness, damped where only noise is present.
                val damp = SKY_CHROMA_KEEP.let { 1f + (it - 1f) * skyMix } / max(kotlin.math.abs(smoothLuma) + 2f * sigmaUsed, 1e-3f)
                val skyWeight = (1f - signal / 6f).coerceIn(0f, 1f)
                val tintR = 1f + (SKY_TINT_R - 1f) * skyWeight
                val tintG = 1f + (SKY_TINT_G - 1f) * skyWeight
                val tintB = 1f + (SKY_TINT_B - 1f) * skyWeight
                val rv = tone * (1f + SATURATION * ((r - smoothLuma) * damp).coerceIn(-0.9f, 3f)) * tintR
                val gv = tone * (1f + SATURATION * ((g - smoothLuma) * damp).coerceIn(-0.9f, 3f)) * tintG
                val bv = tone * (1f + SATURATION * ((b - smoothLuma) * damp).coerceIn(-0.9f, 3f)) * tintB
                pixels[i] = (0xFF shl 24) or
                    (channelByte(rv) shl 16) or
                    (channelByte(gv) shl 8) or
                    channelByte(bv)
            }
        }
    }
    return pixels
}

/**
 * Red and blue gains that make the stars neutral. Sky glow is rarely neutral, so a balance taken from the sky alone
 * leaves stars tinted. Falls back toward the sky balance when too few star pixels are found.
 */
private fun starBalance(
    red: FloatArray,
    green: FloatArray,
    blue: FloatArray,
    luma: FloatArray,
    sigma: Float,
    skyR: Float,
    skyB: Float,
): Pair<Float, Float> {
    val limit = 5f * max(sigma, 0.25f)
    var sumR = 0.0
    var sumG = 0.0
    var sumB = 0.0
    var count = 0
    for (i in luma.indices) {
        if (luma[i] > limit) {
            sumR += red[i]
            sumG += green[i]
            sumB += blue[i]
            count += 1
        }
    }
    if (count < 25 || sumR <= 0.0 || sumB <= 0.0 || sumG <= 0.0) return Pair(skyR, skyB)
    val starR = (sumG / sumR).toFloat().coerceIn(0.55f, 3f)
    val starB = (sumG / sumB).toFloat().coerceIn(0.55f, 3f)
    val confidence = (count / 200f).coerceAtMost(1f)
    return Pair(skyR + (starR - skyR) * confidence, skyB + (starB - skyB) * confidence)
}

private fun channelByte(value: Float): Int = (value.coerceIn(0f, 1f) * 255f + 0.5f).toInt()

/** Spread of the sky noise, taken from the dimmer 90% of a sample so stars do not inflate it. */
private fun noiseSigma(luma: FloatArray, width: Int, height: Int): Float {
    val stepX = max(1, width / 96)
    val stepY = max(1, height / 64)
    val sample = FloatArray(((width + stepX - 1) / stepX) * ((height + stepY - 1) / stepY))
    var count = 0
    var y = 0
    while (y < height) {
        var x = 0
        while (x < width) {
            sample[count++] = luma[y * width + x]
            x += stepX
        }
        y += stepY
    }
    if (count < 16) return 1f
    java.util.Arrays.sort(sample, 0, count)
    val limit = (count * 0.9f).toInt().coerceIn(2, count)
    var sum = 0.0
    for (i in 0 until limit) sum += sample[i]
    val mean = sum / limit
    var squares = 0.0
    for (i in 0 until limit) {
        val d = sample[i] - mean
        squares += d * d
    }
    return kotlin.math.sqrt(squares / limit).toFloat().coerceAtLeast(0.25f)
}

/** Coarse low-percentile map of each channel. Stars barely move it, gradients and vignetting show up in it. */
private class BackgroundGrid(
    val cell: Int,
    val columns: Int,
    val rows: Int,
    val values: Array<FloatArray>,
    val flat: FloatArray,
    val median: FloatArray,
    val width: Int,
    val height: Int,
) {
    fun interpolator() = Interpolator()

    inner class Interpolator {
        private val columnLow = IntArray(width)
        private val columnHigh = IntArray(width)
        private val columnWeight = FloatArray(width)

        init {
            for (x in 0 until width) {
                val position = (x + 0.5f) / cell - 0.5f
                val low = position.toInt().coerceIn(0, columns - 1).let { if (position < 0f) 0 else it }
                val high = min(low + 1, columns - 1)
                columnLow[x] = low
                columnHigh[x] = high
                columnWeight[x] = if (high == low) 0f else (position - low).coerceIn(0f, 1f)
            }
        }

        private var cachedRow = -1
        private var rowLow = 0
        private var rowHigh = 0
        private var rowWeight = 0f

        /** Writes the background of the three channels into [out] and returns the vignetting gain. */
        fun at(x: Int, y: Int, out: FloatArray): Float {
            if (y != cachedRow) {
                val position = (y + 0.5f) / cell - 0.5f
                rowLow = position.toInt().coerceIn(0, rows - 1).let { if (position < 0f) 0 else it }
                rowHigh = min(rowLow + 1, rows - 1)
                rowWeight = if (rowHigh == rowLow) 0f else (position - rowLow).coerceIn(0f, 1f)
                cachedRow = y
            }
            val x0 = columnLow[x]
            val x1 = columnHigh[x]
            val wx = columnWeight[x]
            val a = rowLow * columns
            val b = rowHigh * columns
            for (c in 0 until 3) {
                val v = values[c]
                val top = v[a + x0] + (v[a + x1] - v[a + x0]) * wx
                val bottom = v[b + x0] + (v[b + x1] - v[b + x0]) * wx
                out[c] = top + (bottom - top) * rowWeight
            }
            val f = flat
            val top = f[a + x0] + (f[a + x1] - f[a + x0]) * wx
            val bottom = f[b + x0] + (f[b + x1] - f[b + x0]) * wx
            return top + (bottom - top) * rowWeight
        }
    }

    companion object {
        fun measure(planes: Array<FloatArray>, width: Int, height: Int): BackgroundGrid {
            val cell = max(8, min(width, height) / 24)
            val columns = (width + cell - 1) / cell
            val rows = (height + cell - 1) / cell
            val values = Array(3) { FloatArray(columns * rows) }
            val taps = 8
            val stepX = max(1, cell / taps)
            val stepY = max(1, cell / taps)
            val gather = FloatArray(taps * taps + taps)
            for (channel in 0 until 3) {
                val plane = planes[channel]
                for (row in 0 until rows) {
                    for (column in 0 until columns) {
                        var count = 0
                        var y = row * cell
                        val yEnd = min(height, y + cell)
                        while (y < yEnd && count < gather.size) {
                            var x = column * cell
                            val xEnd = min(width, x + cell)
                            while (x < xEnd && count < gather.size) {
                                gather[count++] = plane[y * width + x]
                                x += stepX
                            }
                            y += stepY
                        }
                        java.util.Arrays.sort(gather, 0, count)
                        values[channel][row * columns + column] = gather[(count * 0.4f).toInt().coerceIn(0, count - 1)]
                    }
                }
                smoothGrid(values[channel], columns, rows)
            }
            val median = FloatArray(3)
            for (channel in 0 until 3) {
                val sorted = values[channel].copyOf().also { it.sort() }
                median[channel] = sorted[sorted.size / 2]
            }
            val lumaMedian = 0.25f * median[0] + 0.5f * median[1] + 0.25f * median[2]
            val flat = FloatArray(columns * rows) { index ->
                val local = 0.25f * values[0][index] + 0.5f * values[1][index] + 0.25f * values[2][index]
                if (local > 1f && lumaMedian > 1f) (lumaMedian / local).coerceIn(0.6f, 4f) else 1f
            }
            return BackgroundGrid(cell, columns, rows, values, flat, median, width, height)
        }

        private fun smoothGrid(grid: FloatArray, columns: Int, rows: Int) {
            val source = grid.copyOf()
            for (row in 0 until rows) {
                for (column in 0 until columns) {
                    var sum = 0f
                    var weight = 0
                    for (dy in -1..1) {
                        for (dx in -1..1) {
                            val yy = row + dy
                            val xx = column + dx
                            if (yy in 0 until rows && xx in 0 until columns) {
                                sum += source[yy * columns + xx]
                                weight += 1
                            }
                        }
                    }
                    grid[row * columns + column] = sum / weight
                }
            }
        }
    }
}

/**
 * Wide blur at low cost: average [factor] x [factor] blocks, blur the small image, then interpolate back.
 * Overwrites [plane]. The result is as smooth as many full-size passes for a fraction of the work.
 */
private fun blurScaled(plane: FloatArray, width: Int, height: Int, factor: Int, passes: Int) {
    val sw = (width + factor - 1) / factor
    val sh = (height + factor - 1) / factor
    if (sw < 3 || sh < 3) {
        val scratch = FloatArray(plane.size)
        repeat(passes) { boxBlur(plane, scratch, width, height) }
        return
    }
    val small = FloatArray(sw * sh)
    parallelRows(sh) { y0, y1 ->
        for (sy in y0 until y1) {
            val yStart = sy * factor
            val yEnd = min(height, yStart + factor)
            for (sx in 0 until sw) {
                val xStart = sx * factor
                val xEnd = min(width, xStart + factor)
                var sum = 0f
                for (y in yStart until yEnd) {
                    val row = y * width
                    for (x in xStart until xEnd) sum += plane[row + x]
                }
                small[sy * sw + sx] = sum / ((yEnd - yStart) * (xEnd - xStart))
            }
        }
    }
    val scratch = FloatArray(small.size)
    repeat(passes) { boxBlur(small, scratch, sw, sh) }
    val inverse = 1f / factor
    parallelRows(height) { y0, y1 ->
        for (y in y0 until y1) {
            val fy = ((y + 0.5f) * inverse - 0.5f).coerceIn(0f, (sh - 1).toFloat())
            val y0i = fy.toInt()
            val y1i = min(sh - 1, y0i + 1)
            val ty = fy - y0i
            val row = y * width
            for (x in 0 until width) {
                val fx = ((x + 0.5f) * inverse - 0.5f).coerceIn(0f, (sw - 1).toFloat())
                val x0i = fx.toInt()
                val x1i = min(sw - 1, x0i + 1)
                val tx = fx - x0i
                val top = small[y0i * sw + x0i] * (1f - tx) + small[y0i * sw + x1i] * tx
                val bottom = small[y1i * sw + x0i] * (1f - tx) + small[y1i * sw + x1i] * tx
                plane[row + x] = top * (1f - ty) + bottom * ty
            }
        }
    }
}

/** Radius-1 box blur in place with clamped edges. */
private fun boxBlur(plane: FloatArray, scratch: FloatArray, width: Int, height: Int) {
    val third = 1f / 3f
    parallelRows(height) { y0, y1 ->
        for (y in y0 until y1) {
            val row = y * width
            for (x in 0 until width) {
                val left = plane[row + if (x > 0) x - 1 else x]
                val right = plane[row + if (x + 1 < width) x + 1 else x]
                scratch[row + x] = (left + plane[row + x] + right) * third
            }
        }
    }
    parallelRows(height) { y0, y1 ->
        for (y in y0 until y1) {
            val up = (if (y > 0) y - 1 else y) * width
            val down = (if (y + 1 < height) y + 1 else y) * width
            val row = y * width
            for (x in 0 until width) {
                plane[row + x] = (scratch[up + x] + scratch[row + x] + scratch[down + x]) * third
            }
        }
    }
}

/** Runs [body] over row ranges on the common pool. Small images run inline. */
fun parallelRows(height: Int, body: (Int, Int) -> Unit) {
    if (height < 64) {
        body(0, height)
        return
    }
    val chunks = max(2, min(8, Runtime.getRuntime().availableProcessors()))
    val per = (height + chunks - 1) / chunks
    IntStream.range(0, chunks).parallel().forEach { chunk ->
        val start = chunk * per
        val end = min(height, start + per)
        if (start < end) body(start, end)
    }
}
