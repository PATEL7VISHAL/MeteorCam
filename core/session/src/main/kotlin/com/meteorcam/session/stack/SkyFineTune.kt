package com.meteorcam.session.stack

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.roundToInt

/** How far a finished photo, stacked RAW, or timelapse frame is cleaned after capture. */
enum class FineTuneStrength {
    SOFT,
    BALANCED,
    STRONG,
}

/**
 * Cleans a finished night-sky still.
 *
 * Soft clears mid-scale sky blotches, then applies a night-sky curve that darkens the
 * background and keeps compact star cores sharp. Each star keeps its own soft fade into the sky. Balanced and Strong flatten the sky
 * further and drop isolated noise dots. Faint stars can fade; that is part of the clean.
 */
fun fineTuneRgb(pixels: IntArray, width: Int, height: Int, strength: FineTuneStrength) {
    val size = width * height
    if (width < 8 || height < 8 || pixels.size < size) return
    val params = rgbParams(strength)
    val original = pixels.copyOf()
    val originalLuma = lumaOf(original, size)
    val sky0 = sampledMedian(originalLuma, 5)
    val noise0 = sampledMad(originalLuma, sky0, 5).coerceAtLeast(0.6f)
    val stars = markStarCores(
        original,
        originalLuma,
        width,
        height,
        sky0,
        noise0,
        params.starContrast,
        params.starMinLuma,
    )
    // Soft keeps the faint stars the grade already found. Their centres stay marked, and the
    // pixels beside them stay out of the sky flatten so a small star is not washed into the sky.
    val kept = if (strength == FineTuneStrength.SOFT) stars.copyOf() else stars
    if (strength == FineTuneStrength.SOFT) spreadStarMask(stars, width, height)
    if (params.rejectDots) {
        rejectNoiseDots(pixels, originalLuma, width, height, sky0, noise0, params.dotSigma, params.dotSupport, stars)
    }
    for (pass in params.structure) {
        reduceStructure(pixels, width, height, pass.radius, pass.keep)
    }
    if (params.skyRadius > 0) {
        flattenSky(pixels, width, height, stars, params.skyRadius, params.skyMix)
    }
    restoreStarCores(pixels, original, kept)
    val sky = sampledMedian(lumaOf(pixels, size), 5)
    curveImage(pixels, width, height, sky, params.darken)
    // The night curve darkens the sky and also pulls a faint star down with it. Soft puts those
    // star centres back, then the soft fade is drawn around them.
    if (strength == FineTuneStrength.SOFT) restoreStarCores(pixels, original, kept)
    softenStarEdges(pixels, original, originalLuma, kept, width, height, noise0, params.edgeKeep)
}

/**
 * Lighter clean for one timelapse frame.
 *
 * A long clip cannot run the still pipeline on every frame. Soft is a short structure
 * pass and the night-sky curve. Balanced and Strong flatten more sky, and bright stars
 * are left sharp. The still export keeps the fuller clean.
 */
fun fineTuneVideoRgb(
    pixels: IntArray,
    width: Int,
    height: Int,
    strength: FineTuneStrength,
    scratch: FineTuneScratch? = null,
) {
    val size = width * height
    if (width < 8 || height < 8 || pixels.size < size) return
    val params = videoParams(strength)
    val work = scratch?.takeIf { it.width == width && it.height == height } ?: FineTuneScratch(width, height)
    pixels.copyInto(work.original)
    val starFloor = sampledPixelMedian(work.original, size, 4) + params.starLift
    for (pass in params.structure) {
        reduceStructureFast(pixels, width, height, pass.radius, pass.keep, work)
    }
    if (params.skyRadius > 0) {
        flattenSkyBrightFast(pixels, width, height, params.skyRadius, params.skyMix, starFloor, work)
    }
    restoreBrightPixels(pixels, work.original, starFloor)
    curveImageFast(pixels, width, height, sampledPixelMedian(pixels, size, 4), params.darken, work.curve)
}

/** Reused buffers for timelapse fine-tune, so a long clip does not allocate every frame. */
class FineTuneScratch(val width: Int, val height: Int) {
    internal val original = IntArray(width * height)
    internal val blurTmp = IntArray(width * height)
    internal val blurOut = IntArray(width * height)
    internal val curve = IntArray(256)
}

/**
 * Smooths sky grain on a stacked Bayer plane.
 * The plane stays linear, so the result can be written back as RAW.
 */
fun fineTuneBayer(samples: FloatArray, width: Int, height: Int, strength: FineTuneStrength) {
    val size = width * height
    if (width < 8 || height < 8 || samples.size < size) return
    val params = bayerParams(strength)
    val sky = sampledMedian(samples, 7)
    val noise = sampledMad(samples, sky, 7).coerceAtLeast(0.4f)
    val starFloor = sky + params.starSigma * noise
    val copy = samples.copyOf(size)
    parallelRows(height) { y0, y1 ->
        for (y in y0 until y1) {
            val row = y * width
            for (x in 0 until width) {
                val i = row + x
                val value = copy[i]
                if (isBayerStar(copy, width, height, x, y, starFloor, sky, noise)) {
                    samples[i] = value
                    continue
                }
                val smooth = sameColourMean(copy, width, height, x, y, params.radius)
                var next = value + (smooth - value) * params.skyMix
                next = sky + (next - sky) * params.keep
                samples[i] = next
            }
        }
    }
}

/** Shrinks a Bayer plane by an even factor so a preview stays cheap. */
fun binBayer(samples: FloatArray, width: Int, height: Int, factor: Int): Triple<FloatArray, Int, Int> {
    val step = factor.coerceAtLeast(2).let { if (it % 2 == 0) it else it + 1 }
    val outW = (width / step).coerceAtLeast(2)
    val outH = (height / step).coerceAtLeast(2)
    val out = FloatArray(outW * outH)
    for (y in 0 until outH) {
        val srcY = y * step
        val phaseY = y and 1
        for (x in 0 until outW) {
            val srcX = x * step
            val phaseX = x and 1
            var sum = 0f
            var count = 0
            var dy = phaseY
            while (dy < step) {
                val yy = srcY + dy
                if (yy < height) {
                    var dx = phaseX
                    while (dx < step) {
                        val xx = srcX + dx
                        if (xx < width) {
                            sum += samples[yy * width + xx]
                            count += 1
                        }
                        dx += 2
                    }
                }
                dy += 2
            }
            out[y * outW + x] = if (count == 0) 0f else sum / count
        }
    }
    return Triple(out, outW, outH)
}

private data class StructurePass(val radius: Int, val keep: Float)

private data class RgbTune(
    val structure: List<StructurePass>,
    val skyRadius: Int,
    val skyMix: Float,
    val starContrast: Float,
    val starMinLuma: Float,
    val rejectDots: Boolean,
    val dotSigma: Float,
    val dotSupport: Int,
    val darken: Float,
    val edgeKeep: Float,
)

private data class BayerTune(
    val skyMix: Float,
    val starSigma: Float,
    val radius: Int,
    val keep: Float,
)

private data class VideoTune(
    val structure: List<StructurePass>,
    val skyRadius: Int,
    val skyMix: Float,
    val starLift: Float,
    val darken: Float,
)

private const val REF_SKY = 37.37f

/** Night-sky curve measured from the Snapseed reference pair, in 0..255 luma. */
private val SKY_CURVE = floatArrayOf(
    0.00f, 1.03f, 2.07f, 3.10f, 4.14f, 5.17f, 6.20f, 7.24f, 8.27f, 9.31f, 10.34f, 11.38f, 12.41f, 13.44f, 14.48f, 15.51f,
    19.47f, 19.97f, 20.00f, 20.00f, 20.07f, 20.54f, 20.93f, 20.93f, 21.04f, 21.54f, 21.93f, 22.04f, 22.54f, 22.93f, 23.04f, 23.54f,
    24.00f, 24.08f, 24.08f, 24.58f, 25.08f, 25.08f, 25.58f, 26.08f, 26.08f, 26.08f, 26.58f, 27.08f, 27.11f, 27.61f, 28.08f, 28.08f,
    28.08f, 28.32f, 28.82f, 29.08f, 29.11f, 29.40f, 29.86f, 30.11f, 30.36f, 30.82f, 31.08f, 31.32f, 31.75f, 32.00f, 32.32f, 32.82f,
    33.11f, 33.47f, 33.97f, 34.36f, 34.82f, 35.32f, 35.82f, 36.11f, 36.54f, 37.04f, 37.54f, 38.04f, 38.54f, 39.25f, 39.68f, 40.17f,
    40.74f, 41.03f, 41.57f, 42.21f, 42.78f, 43.39f, 44.11f, 44.75f, 45.25f, 45.86f, 46.54f, 47.22f, 47.99f, 48.65f, 49.17f, 49.84f,
    50.64f, 51.56f, 52.29f, 52.94f, 53.96f, 54.78f, 55.54f, 56.65f, 57.57f, 58.88f, 59.95f, 60.86f, 61.75f, 62.54f, 63.89f, 65.11f,
    66.75f, 68.93f, 69.85f, 71.83f, 74.48f, 76.01f, 78.29f, 80.98f, 83.52f, 86.55f, 90.25f, 93.88f, 97.27f, 101.03f, 104.34f, 107.21f,
    109.94f, 112.78f, 115.61f, 118.00f, 120.27f, 123.12f, 126.11f, 127.83f, 129.61f, 132.45f, 135.05f, 136.33f, 138.39f, 140.15f, 140.99f, 143.09f,
    146.21f, 148.51f, 148.72f, 148.72f, 149.29f, 151.21f, 153.58f, 155.23f, 156.51f, 157.48f, 158.10f, 159.82f, 161.58f, 161.97f, 163.12f, 164.47f,
    165.33f, 166.19f, 167.06f, 167.58f, 168.36f, 169.62f, 170.37f, 171.05f, 172.01f, 172.97f, 173.91f, 174.83f, 175.75f, 176.72f, 177.73f, 178.56f,
    179.25f, 179.95f, 180.67f, 181.40f, 182.08f, 182.72f, 183.40f, 184.11f, 184.86f, 185.65f, 186.47f, 187.32f, 188.19f, 189.10f, 190.03f, 190.98f,
    191.95f, 192.93f, 193.93f, 194.93f, 195.95f, 196.97f, 197.98f, 198.99f, 200.00f, 201.00f, 202.00f, 203.00f, 204.00f, 205.00f, 206.00f, 207.00f,
    208.00f, 209.00f, 210.00f, 211.00f, 212.00f, 213.00f, 214.00f, 215.00f, 216.00f, 217.00f, 218.00f, 219.00f, 220.00f, 221.00f, 222.00f, 223.00f,
    224.00f, 225.00f, 226.00f, 227.00f, 228.00f, 229.00f, 230.00f, 231.00f, 232.00f, 233.00f, 234.00f, 235.00f, 236.00f, 237.00f, 238.00f, 239.00f,
    240.00f, 241.00f, 242.00f, 243.00f, 244.00f, 245.00f, 246.00f, 247.00f, 248.00f, 249.00f, 250.00f, 251.00f, 252.00f, 253.00f, 254.00f, 255.00f,
)

private fun rgbParams(strength: FineTuneStrength): RgbTune = when (strength) {
    FineTuneStrength.SOFT -> RgbTune(
        structure = listOf(StructurePass(1, 0.76f), StructurePass(3, 0.52f)),
        skyRadius = 5,
        skyMix = 0.62f,
        starContrast = 8f,
        starMinLuma = 0f,
        rejectDots = false,
        dotSigma = 0f,
        dotSupport = 0,
        darken = 1.0f,
        edgeKeep = 0.92f,
    )
    FineTuneStrength.BALANCED -> RgbTune(
        structure = listOf(StructurePass(2, 0.55f), StructurePass(3, 0.42f)),
        skyRadius = 5,
        skyMix = 0.66f,
        starContrast = 13f,
        starMinLuma = 0f,
        rejectDots = true,
        dotSigma = 4.2f,
        dotSupport = 1,
        darken = 1.02f,
        edgeKeep = 0.82f,
    )
    FineTuneStrength.STRONG -> RgbTune(
        structure = listOf(StructurePass(2, 0.42f), StructurePass(4, 0.30f)),
        skyRadius = 6,
        skyMix = 0.74f,
        starContrast = 16f,
        starMinLuma = 100f,
        rejectDots = true,
        dotSigma = 3.8f,
        dotSupport = 2,
        darken = 0.98f,
        edgeKeep = 0.62f,
    )
}

private fun videoParams(strength: FineTuneStrength): VideoTune = when (strength) {
    FineTuneStrength.SOFT -> VideoTune(
        structure = listOf(StructurePass(2, 0.70f)),
        skyRadius = 0,
        skyMix = 0f,
        starLift = 22f,
        darken = 1.0f,
    )
    FineTuneStrength.BALANCED -> VideoTune(
        structure = listOf(StructurePass(2, 0.58f)),
        skyRadius = 3,
        skyMix = 0.50f,
        starLift = 18f,
        darken = 1.02f,
    )
    FineTuneStrength.STRONG -> VideoTune(
        structure = listOf(StructurePass(3, 0.46f)),
        skyRadius = 4,
        skyMix = 0.58f,
        starLift = 16f,
        darken = 0.98f,
    )
}

private fun bayerParams(strength: FineTuneStrength): BayerTune = when (strength) {
    FineTuneStrength.SOFT -> BayerTune(skyMix = 0.84f, starSigma = 6.5f, radius = 2, keep = 0.64f)
    FineTuneStrength.BALANCED -> BayerTune(skyMix = 0.92f, starSigma = 8.0f, radius = 3, keep = 0.50f)
    FineTuneStrength.STRONG -> BayerTune(skyMix = 0.96f, starSigma = 9.5f, radius = 3, keep = 0.38f)
}

private fun lumaOf(pixels: IntArray, size: Int): FloatArray {
    val luma = FloatArray(size)
    for (i in 0 until size) {
        luma[i] = lumaOf(pixels[i])
    }
    return luma
}

private fun lumaOf(pixel: Int): Float {
    val r = (pixel shr 16) and 0xFF
    val g = (pixel shr 8) and 0xFF
    val b = pixel and 0xFF
    return 0.2126f * r + 0.7152f * g + 0.0722f * b
}

private fun markStarCores(
    pixels: IntArray,
    luma: FloatArray,
    width: Int,
    height: Int,
    sky: Float,
    noise: Float,
    contrast: Float,
    minLuma: Float,
): BooleanArray {
    val background = boxBlur(pixels, width, height, 4)
    val stars = BooleanArray(luma.size)
    val floor = sky + 3.0f * noise
    val supportFloor = sky + 2.2f * noise
    parallelRows(height) { y0, y1 ->
        for (y in y0 until y1) {
            val row = y * width
            for (x in 0 until width) {
                val i = row + x
                val value = luma[i]
                if (value >= 180f) {
                    stars[i] = true
                    continue
                }
                if (value < floor || value < minLuma) continue
                if (value - lumaOf(background[i]) < contrast) continue
                if (!isLocalMax(luma, width, height, x, y, value)) continue
                if (brightNeighbours(luma, width, height, x, y, supportFloor) < 2) continue
                stars[i] = true
            }
        }
    }
    return stars
}

private fun isLocalMax(luma: FloatArray, width: Int, height: Int, x: Int, y: Int, value: Float): Boolean {
    for (dy in -1..1) {
        val yy = (y + dy).coerceIn(0, height - 1)
        val row = yy * width
        for (dx in -1..1) {
            if (dx == 0 && dy == 0) continue
            val xx = (x + dx).coerceIn(0, width - 1)
            if (luma[row + xx] > value + 0.05f) return false
        }
    }
    return true
}

private fun brightNeighbours(
    luma: FloatArray,
    width: Int,
    height: Int,
    x: Int,
    y: Int,
    floor: Float,
): Int {
    var count = 0
    for (dy in -1..1) {
        val yy = y + dy
        if (yy !in 0 until height) continue
        val row = yy * width
        for (dx in -1..1) {
            if (dx == 0 && dy == 0) continue
            val xx = x + dx
            if (xx !in 0 until width) continue
            if (luma[row + xx] > floor) count += 1
        }
    }
    return count
}

private fun rejectNoiseDots(
    pixels: IntArray,
    luma: FloatArray,
    width: Int,
    height: Int,
    sky: Float,
    noise: Float,
    peakSigma: Float,
    supportMax: Int,
    stars: BooleanArray,
) {
    val background = boxBlur(pixels, width, height, 3)
    val copy = pixels.copyOf()
    val floor = sky + peakSigma * noise
    val supportFloor = sky + 2.0f * noise
    parallelRows(height) { y0, y1 ->
        for (y in y0 until y1) {
            val row = y * width
            for (x in 0 until width) {
                val i = row + x
                if (stars[i]) continue
                val value = luma[i]
                if (value < floor || value >= 140f) continue
                if (value - lumaOf(background[i]) < 7f) continue
                if (!isLocalMax(luma, width, height, x, y, value)) continue
                if (brightNeighbours(luma, width, height, x, y, supportFloor) > supportMax) continue
                pixels[i] = localSkyMean(copy, width, height, x, y)
            }
        }
    }
}

private fun localSkyMean(
    pixels: IntArray,
    width: Int,
    height: Int,
    x: Int,
    y: Int,
): Int {
    var sr = 0f
    var sg = 0f
    var sb = 0f
    var n = 0
    for (dy in -2..2) {
        val yy = (y + dy).coerceIn(0, height - 1)
        val row = yy * width
        for (dx in -2..2) {
            if (dx == 0 && dy == 0) continue
            val xx = (x + dx).coerceIn(0, width - 1)
            val p = pixels[row + xx]
            sr += (p shr 16) and 0xFF
            sg += (p shr 8) and 0xFF
            sb += p and 0xFF
            n += 1
        }
    }
    return if (n == 0) pixels[y * width + x] else pack(sr / n, sg / n, sb / n)
}

private fun flattenSky(
    pixels: IntArray,
    width: Int,
    height: Int,
    stars: BooleanArray,
    radius: Int,
    mix: Float,
) {
    val blurred = boxBlur(pixels, width, height, radius)
    val amount = mix.coerceIn(0f, 1f)
    parallelRows(height) { y0, y1 ->
        for (y in y0 until y1) {
            val row = y * width
            for (x in 0 until width) {
                val i = row + x
                if (stars[i]) continue
                val src = pixels[i]
                val blur = blurred[i]
                pixels[i] = pack(
                    channel(src, 16) + (channel(blur, 16) - channel(src, 16)) * amount,
                    channel(src, 8) + (channel(blur, 8) - channel(src, 8)) * amount,
                    channel(src, 0) + (channel(blur, 0) - channel(src, 0)) * amount,
                )
            }
        }
    }
}

private fun flattenSkyBrightFast(
    pixels: IntArray,
    width: Int,
    height: Int,
    radius: Int,
    mix: Float,
    starFloor: Float,
    scratch: FineTuneScratch,
) {
    val blurred = boxBlur(pixels, width, height, radius, scratch)
    val amount = (mix.coerceIn(0f, 1f) * 256f + 0.5f).toInt().coerceIn(0, 256)
    val keep = 256 - amount
    val floor = starFloor.toInt()
    parallelRows(height) { y0, y1 ->
        for (y in y0 until y1) {
            val row = y * width
            for (x in 0 until width) {
                val i = row + x
                val src = pixels[i]
                if (luma8(src) >= floor) continue
                val blur = blurred[i]
                pixels[i] = pack8(
                    (((src shr 16) and 0xFF) * keep + ((blur shr 16) and 0xFF) * amount + 128) shr 8,
                    (((src shr 8) and 0xFF) * keep + ((blur shr 8) and 0xFF) * amount + 128) shr 8,
                    ((src and 0xFF) * keep + (blur and 0xFF) * amount + 128) shr 8,
                )
            }
        }
    }
}

private fun restoreStarCores(
    pixels: IntArray,
    original: IntArray,
    stars: BooleanArray,
) {
    for (i in stars.indices) {
        if (stars[i]) pixels[i] = original[i]
    }
}

/** Marks the pixels beside each kept star so the sky flatten leaves a faint star whole. */
private fun spreadStarMask(stars: BooleanArray, width: Int, height: Int) {
    val copy = stars.copyOf()
    for (y in 1 until height - 1) {
        val row = y * width
        for (x in 1 until width - 1) {
            if (!copy[row + x]) continue
            for (dy in -1..1) {
                val nrow = (y + dy) * width
                for (dx in -1..1) stars[nrow + x + dx] = true
            }
        }
    }
}

private val EDGE_DX = floatArrayOf(1f, -1f, 0f, 0f, 0.7071f, -0.7071f, 0.7071f, -0.7071f)
private val EDGE_DY = floatArrayOf(0f, 0f, 1f, -1f, 0.7071f, 0.7071f, -0.7071f, -0.7071f)

/**
 * Gives each kept star back the soft fade around its core. The reach is measured on the star
 * itself, so a small preview and the full photo get the same look. The fade follows the star's
 * own profile between the cleaned sky and the cleaned core, and only light that stands clear of
 * the grain is brought back. Broad bright areas keep their plain restore.
 */
private fun softenStarEdges(
    pixels: IntArray,
    original: IntArray,
    luma: FloatArray,
    stars: BooleanArray,
    width: Int,
    height: Int,
    noise: Float,
    keep: Float,
) {
    val limit = (max(width, height) / 160).coerceIn(8, 24)
    val ring = FloatArray(8)
    val reach = FloatArray(8)
    val grain = max(3f, 2.5f * min(noise, 4f))
    fun at(x: Int, y: Int, k: Int, d: Float): Int {
        val xx = (x + EDGE_DX[k] * d).roundToInt().coerceIn(0, width - 1)
        val yy = (y + EDGE_DY[k] * d).roundToInt().coerceIn(0, height - 1)
        return yy * width + xx
    }
    fun median(): Float {
        ring.sort()
        return 0.5f * (ring[3] + ring[4])
    }
    for (y in 1 until height - 1) {
        for (x in 1 until width - 1) {
            val i = y * width + x
            if (!stars[i]) continue
            val peak = luma[i]
            if (!isStarSeed(luma, width, i, peak)) continue
            for (k in 0 until 8) ring[k] = luma[at(x, y, k, limit.toFloat())]
            val sky = median()
            val rise = peak - sky
            if (rise < 12f) continue
            val cut = sky + max(grain, 0.12f * rise)
            for (k in 0 until 8) {
                var d = 1
                while (d < limit && luma[at(x, y, k, d.toFloat())] > cut) d++
                reach[k] = d.toFloat()
            }
            reach.sort()
            val extent = 0.5f * (reach[3] + reach[4])
            // Light that never falls off, or runs one way only, is not a star.
            if (extent >= limit || reach[6] > 3f * reach[1] + 2f) continue
            val outer = min(limit.toFloat(), extent * 1.35f + 1f)
            for (k in 0 until 8) ring[k] = lumaOf(pixels[at(x, y, k, outer + 1f)])
            val cleanedSky = median()
            val core = lumaOf(pixels[i])
            if (core <= cleanedSky + 8f) continue
            // Fainter stars stay a little tighter than bright ones.
            val gain = (core - cleanedSky) / rise * keep * (0.75f + 0.25f * smoothStep((rise - 60f) / 120f))
            val inner = extent * 0.6f
            val span = max(6f, 0.15f * rise)
            val r = outer.toInt()
            for (yy in max(0, y - r)..min(height - 1, y + r)) {
                for (xx in max(0, x - r)..min(width - 1, x + r)) {
                    val j = yy * width + xx
                    if (stars[j]) continue
                    val d = sqrt(((xx - x) * (xx - x) + (yy - y) * (yy - y)).toFloat())
                    if (d >= outer) continue
                    val excess = luma[j] - sky
                    if (excess <= grain) continue
                    val weight = smoothStep((outer - d) / (outer - inner)) * smoothStep((excess - grain) / span)
                    if (weight <= 0f) continue
                    val target = cleanedSky + min(excess, rise) * gain
                    val now = lumaOf(pixels[j])
                    if (target <= now) continue
                    val next = now + (target - now) * weight
                    val src = original[j]
                    val scale = next / luma[j]
                    pixels[j] = pack(channel(src, 16) * scale, channel(src, 8) * scale, channel(src, 0) * scale)
                }
            }
        }
    }
}

/** One seed per star, also on a flat clipped top. */
private fun isStarSeed(luma: FloatArray, width: Int, i: Int, value: Float): Boolean =
    value > luma[i - width - 1] && value > luma[i - width] && value > luma[i - width + 1] && value > luma[i - 1] &&
        value >= luma[i + 1] && value >= luma[i + width - 1] && value >= luma[i + width] && value >= luma[i + width + 1]

private fun smoothStep(t: Float): Float {
    val c = t.coerceIn(0f, 1f)
    return c * c * (3f - 2f * c)
}

/** Bright pixels come back whole, and the light just below them fades in so star edges stay soft. */
private fun restoreBrightPixels(pixels: IntArray, original: IntArray, starFloor: Float) {
    val floor = starFloor.toInt()
    val fade = 12
    for (i in pixels.indices) {
        val src = original[i]
        val value = luma8(src)
        if (value >= floor) {
            pixels[i] = src
        } else if (value > floor - fade) {
            val now = pixels[i]
            val w = (value - (floor - fade)) * 256 / fade
            val k = 256 - w
            pixels[i] = pack8(
                (((now shr 16) and 0xFF) * k + ((src shr 16) and 0xFF) * w + 128) shr 8,
                (((now shr 8) and 0xFF) * k + ((src shr 8) and 0xFF) * w + 128) shr 8,
                ((now and 0xFF) * k + (src and 0xFF) * w + 128) shr 8,
            )
        }
    }
}

private fun luma8(pixel: Int): Int {
    val r = (pixel shr 16) and 0xFF
    val g = (pixel shr 8) and 0xFF
    val b = pixel and 0xFF
    return (77 * r + 150 * g + 29 * b) shr 8
}

private fun reduceStructure(
    pixels: IntArray,
    width: Int,
    height: Int,
    radius: Int,
    keep: Float,
    scratch: FineTuneScratch? = null,
) {
    val blurred = boxBlur(pixels, width, height, radius, scratch)
    val mix = keep.coerceIn(0f, 1f)
    parallelRows(height) { y0, y1 ->
        for (y in y0 until y1) {
            val row = y * width
            for (x in 0 until width) {
                val i = row + x
                val src = pixels[i]
                val blur = blurred[i]
                pixels[i] = pack(
                    channel(blur, 16) + (channel(src, 16) - channel(blur, 16)) * mix,
                    channel(blur, 8) + (channel(src, 8) - channel(blur, 8)) * mix,
                    channel(blur, 0) + (channel(src, 0) - channel(blur, 0)) * mix,
                )
            }
        }
    }
}

private fun reduceStructureFast(
    pixels: IntArray,
    width: Int,
    height: Int,
    radius: Int,
    keep: Float,
    scratch: FineTuneScratch,
) {
    val blurred = boxBlur(pixels, width, height, radius, scratch)
    val keep256 = (keep.coerceIn(0f, 1f) * 256f + 0.5f).toInt().coerceIn(0, 256)
    val blur256 = 256 - keep256
    parallelRows(height) { y0, y1 ->
        for (y in y0 until y1) {
            val row = y * width
            for (x in 0 until width) {
                val i = row + x
                val src = pixels[i]
                val blur = blurred[i]
                pixels[i] = pack8(
                    (((blur shr 16) and 0xFF) * blur256 + ((src shr 16) and 0xFF) * keep256 + 128) shr 8,
                    (((blur shr 8) and 0xFF) * blur256 + ((src shr 8) and 0xFF) * keep256 + 128) shr 8,
                    ((blur and 0xFF) * blur256 + (src and 0xFF) * keep256 + 128) shr 8,
                )
            }
        }
    }
}

private fun boxBlur(
    pixels: IntArray,
    width: Int,
    height: Int,
    radius: Int,
    scratch: FineTuneScratch? = null,
): IntArray {
    val rad = radius.coerceIn(1, 6)
    val tmp = scratch?.blurTmp ?: IntArray(pixels.size)
    val out = scratch?.blurOut ?: IntArray(pixels.size)
    parallelRows(height) { y0, y1 ->
        val prefR = IntArray(width + 1)
        val prefG = IntArray(width + 1)
        val prefB = IntArray(width + 1)
        for (y in y0 until y1) {
            val row = y * width
            prefR[0] = 0
            prefG[0] = 0
            prefB[0] = 0
            for (x in 0 until width) {
                val p = pixels[row + x]
                prefR[x + 1] = prefR[x] + ((p shr 16) and 0xFF)
                prefG[x + 1] = prefG[x] + ((p shr 8) and 0xFF)
                prefB[x + 1] = prefB[x] + (p and 0xFF)
            }
            for (x in 0 until width) {
                val x0 = (x - rad).coerceAtLeast(0)
                val x1 = (x + rad).coerceAtMost(width - 1)
                val n = x1 - x0 + 1
                val half = n / 2
                tmp[row + x] = pack8(
                    (prefR[x1 + 1] - prefR[x0] + half) / n,
                    (prefG[x1 + 1] - prefG[x0] + half) / n,
                    (prefB[x1 + 1] - prefB[x0] + half) / n,
                )
            }
        }
    }
    // Sliding window down each row band. Cost stays flat as the radius grows, and
    // neighbouring pixels stay in cache.
    parallelRows(height) { y0, y1 ->
        val sumR = IntArray(width)
        val sumG = IntArray(width)
        val sumB = IntArray(width)
        var ya = (y0 - rad).coerceAtLeast(0)
        var yb = (y0 + rad).coerceAtMost(height - 1)
        for (yy in ya..yb) addRow(tmp, yy * width, width, sumR, sumG, sumB)
        for (y in y0 until y1) {
            val n = yb - ya + 1
            val half = n / 2
            val outRow = y * width
            for (x in 0 until width) {
                out[outRow + x] = pack8(
                    (sumR[x] + half) / n,
                    (sumG[x] + half) / n,
                    (sumB[x] + half) / n,
                )
            }
            if (y + 1 >= y1) break
            val nextYa = (y + 1 - rad).coerceAtLeast(0)
            val nextYb = (y + 1 + rad).coerceAtMost(height - 1)
            if (nextYa > ya) {
                subRow(tmp, ya * width, width, sumR, sumG, sumB)
                ya = nextYa
            }
            if (nextYb > yb) {
                addRow(tmp, nextYb * width, width, sumR, sumG, sumB)
                yb = nextYb
            }
        }
    }
    return out
}

private fun addRow(pixels: IntArray, row: Int, width: Int, sumR: IntArray, sumG: IntArray, sumB: IntArray) {
    for (x in 0 until width) {
        val p = pixels[row + x]
        sumR[x] += (p shr 16) and 0xFF
        sumG[x] += (p shr 8) and 0xFF
        sumB[x] += p and 0xFF
    }
}

private fun subRow(pixels: IntArray, row: Int, width: Int, sumR: IntArray, sumG: IntArray, sumB: IntArray) {
    for (x in 0 until width) {
        val p = pixels[row + x]
        sumR[x] -= (p shr 16) and 0xFF
        sumG[x] -= (p shr 8) and 0xFF
        sumB[x] -= p and 0xFF
    }
}

private fun curveImage(pixels: IntArray, width: Int, height: Int, sky: Float, darken: Float) {
    parallelRows(height) { y0, y1 ->
        for (y in y0 until y1) {
            val row = y * width
            for (x in 0 until width) {
                pixels[row + x] = curvePixel(pixels[row + x], sky, darken)
            }
        }
    }
}

/** Same night-sky curve as [curveImage], with the luma map built once per frame. */
private fun curveImageFast(
    pixels: IntArray,
    width: Int,
    height: Int,
    sky: Float,
    darken: Float,
    lut: IntArray,
) {
    val scaleSky = sky.coerceAtLeast(1f)
    for (y in 0..255) {
        val y0v = y.toFloat()
        val yn = (y0v * REF_SKY / scaleSky).coerceIn(0f, 255f)
        var y1v = sampleCurve(yn) * scaleSky / REF_SKY
        if (y0v >= 210f) {
            val w = ((y0v - 210f) / 30f).coerceIn(0f, 1f)
            y1v = y1v * (1f - w) + y0v * w
        }
        if (y0v < 1.7f * scaleSky) y1v *= darken
        lut[y] = y1v.roundToInt().coerceIn(0, 255)
    }
    parallelRows(height) { y0, y1 ->
        for (y in y0 until y1) {
            val row = y * width
            for (x in 0 until width) {
                val pixel = pixels[row + x]
                val r0 = (pixel shr 16) and 0xFF
                val g0 = (pixel shr 8) and 0xFF
                val b0 = pixel and 0xFF
                val y0v = (77 * r0 + 150 * g0 + 29 * b0) shr 8
                val y1v = lut[y0v]
                pixels[row + x] = if (y0v > 1) {
                    pack8(r0 * y1v / y0v, g0 * y1v / y0v, b0 * y1v / y0v)
                } else {
                    pack8(y1v, y1v, y1v)
                }
            }
        }
    }
}

private fun curvePixel(pixel: Int, sky: Float, darken: Float): Int {
    val r0 = ((pixel shr 16) and 0xFF).toFloat()
    val g0 = ((pixel shr 8) and 0xFF).toFloat()
    val b0 = (pixel and 0xFF).toFloat()
    val y0v = 0.2126f * r0 + 0.7152f * g0 + 0.0722f * b0
    val scaleSky = sky.coerceAtLeast(1f)
    val yn = (y0v * REF_SKY / scaleSky).coerceIn(0f, 255f)
    var y1v = sampleCurve(yn) * scaleSky / REF_SKY
    if (y0v >= 210f) {
        val w = ((y0v - 210f) / 30f).coerceIn(0f, 1f)
        y1v = y1v * (1f - w) + y0v * w
    }
    if (y0v < 1.7f * scaleSky) y1v *= darken
    y1v = y1v.coerceIn(0f, 255f)
    return if (y0v > 1f) {
        val scale = y1v / y0v
        pack(r0 * scale, g0 * scale, b0 * scale)
    } else {
        pack(y1v, y1v, y1v)
    }
}

private fun sampleCurve(value: Float): Float {
    val x = value.coerceIn(0f, 255f)
    val i = x.toInt().coerceAtMost(254)
    val t = x - i
    return SKY_CURVE[i] + (SKY_CURVE[i + 1] - SKY_CURVE[i]) * t
}

private fun channel(pixel: Int, shift: Int): Float = ((pixel shr shift) and 0xFF).toFloat()

private fun pack(r: Float, g: Float, b: Float): Int =
    pack8(r.roundToInt(), g.roundToInt(), b.roundToInt())

private fun pack8(r: Int, g: Int, b: Int): Int =
    (0xFF shl 24) or
        (r.coerceIn(0, 255) shl 16) or
        (g.coerceIn(0, 255) shl 8) or
        b.coerceIn(0, 255)

private fun isBayerStar(
    samples: FloatArray,
    width: Int,
    height: Int,
    x: Int,
    y: Int,
    starFloor: Float,
    sky: Float,
    noise: Float,
): Boolean {
    val value = samples[y * width + x]
    if (value >= starFloor + 18f) return true
    if (value < starFloor) return false
    var bright = 0
    for (dy in -2..2 step 2) {
        val yy = y + dy
        if (yy !in 0 until height) continue
        for (dx in -2..2 step 2) {
            if (dx == 0 && dy == 0) continue
            val xx = x + dx
            if (xx !in 0 until width) continue
            if (samples[yy * width + xx] >= sky + 3.4f * noise) bright += 1
        }
    }
    return bright >= 2
}

private fun sameColourMean(
    samples: FloatArray,
    width: Int,
    height: Int,
    x: Int,
    y: Int,
    radius: Int,
): Float {
    val step = 2
    val reach = radius.coerceIn(1, 3) * step
    var sum = 0f
    var count = 0
    for (dy in -reach..reach step step) {
        val yy = y + dy
        if (yy !in 0 until height) continue
        for (dx in -reach..reach step step) {
            val xx = x + dx
            if (xx !in 0 until width) continue
            sum += samples[yy * width + xx]
            count += 1
        }
    }
    return if (count == 0) samples[y * width + x] else sum / count
}

private fun pixelMedian(pixels: IntArray, size: Int): Float = sampledPixelMedian(pixels, size, 1)

private fun sampledPixelMedian(pixels: IntArray, size: Int, step: Int): Float {
    val hist = IntArray(256)
    var i = 0
    var n = 0
    val stride = step.coerceAtLeast(1)
    while (i < size) {
        hist[lumaOf(pixels[i]).toInt().coerceIn(0, 255)] += 1
        n += 1
        i += stride
    }
    val mid = n / 2
    var seen = 0
    for (bin in hist.indices) {
        seen += hist[bin]
        if (seen > mid) return bin.toFloat()
    }
    return 0f
}

private fun sampledMedian(values: FloatArray, step: Int): Float {
    val sample = FloatArray(values.size / step + 1)
    var n = 0
    var i = 0
    while (i < values.size) {
        sample[n++] = values[i]
        i += step
    }
    sample.sort(0, n)
    return sample[n / 2]
}

private fun sampledMad(values: FloatArray, median: Float, step: Int): Float {
    val sample = FloatArray(values.size / step + 1)
    var n = 0
    var i = 0
    while (i < values.size) {
        sample[n++] = abs(values[i] - median)
        i += step
    }
    sample.sort(0, n)
    return sample[n / 2] * 1.4826f
}
