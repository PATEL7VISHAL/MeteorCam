package com.meteorcam.session.stack

import com.meteorcam.session.model.DarkRecord
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/** Largest star drift accepted when registering one frame onto the stack. */
const val MAX_ALIGNMENT_SHIFT_PX = 600

/**
 * A meteor at a short shutter often crosses several frames. This long a gap is still stacked at the
 * last good shift. A longer gap is left out so clouds do not smear the stars.
 */
const val METEOR_HOLD_SECONDS = 15.0

fun unalignedKeepFrames(exposureNs: Long?): Int {
    val seconds = (exposureNs ?: 0L) / 1_000_000_000.0
    if (seconds < 0.05) return 30
    return ceil(METEOR_HOLD_SECONDS / seconds).toInt().coerceIn(4, 60)
}

fun clampBufferFrames(value: Int): Int = value.coerceIn(1, 8)

fun rawSample(sample: Short): Int = sample.toInt() and 0xFFFF

data class Star(val x: Float, val y: Float, val score: Int)

data class AddResult(
    val integrated: Boolean,
    val shiftX: Int,
    val shiftY: Int,
    val reason: String? = null,
)

/**
 * One-pass mean of calibrated RAW samples.
 *
 * Dark subtraction happens in sensor coordinates, before the frame is shifted.
 * The mean uses Welford's update so a long session does not need a second buffer
 * for the sum and does not round each frame back to an integer. Pixels that the
 * shift leaves outside the frame keep their previous count.
 */
class RunningStack(
    val width: Int,
    val height: Int,
    private val maxUnalignedFrames: Int = unalignedKeepFrames(500_000_000L),
) {
    val mean = FloatArray(width * height)
    val count = IntArray(width * height)
    var integrated: Int = 0
        private set
    private var referenceStars: List<Star>? = null
    private var lastShiftX = 0f
    private var lastShiftY = 0f
    private var lastStepX = 0f
    private var lastStepY = 0f
    private var haveStep = false
    private var anchored = false
    /** Unmatched frames kept since the last good lock. The reference stays on that lock. */
    private var keptUnaligned = 0
    private var hotFor: FloatArray? = null
    private var hot: BooleanArray? = null

    /**
     * Pixels whose dark level stands out from their same-colour neighbours. Their dark estimate is never exact,
     * and once frames are shifted for star alignment the leftover turns into a streak, so they are left out of the mean.
     */
    private fun hotPixels(dark: FloatArray): BooleanArray {
        val known = hot
        if (known != null && hotFor === dark) return known
        val excess = FloatArray(dark.size)
        parallelRows(height) { from, to ->
            for (y in max(from, 2) until minOf(to, height - 2)) {
                val row = y * width
                for (x in 2 until width - 2) {
                    val i = row + x
                    excess[i] = dark[i] - 0.25f * (dark[i - 2] + dark[i + 2] + dark[i - 2 * width] + dark[i + 2 * width])
                }
            }
        }
        val step = 7
        val sample = FloatArray(dark.size / step + 1)
        var n = 0
        var i = 0
        while (i < excess.size) {
            sample[n++] = abs(excess[i])
            i += step
        }
        java.util.Arrays.sort(sample, 0, n)
        val limit = 4f * 1.4826f * sample[n / 2] + 1f
        val mask = BooleanArray(dark.size) { abs(excess[it]) > limit }
        hotFor = dark
        hot = mask
        return mask
    }

    fun add(samples: ShortArray, dark: FloatArray?, align: Boolean): AddResult {
        val pixels = width * height
        if (samples.size != pixels) {
            return AddResult(false, 0, 0, "Frame size does not match the stack.")
        }
        if (dark != null && dark.size != pixels) {
            return AddResult(false, 0, 0, "Master dark size does not match the frame.")
        }
        if (!align) {
            accumulate(samples, dark, 0, 0)
            integrated += 1
            return AddResult(true, 0, 0, null)
        }
        val stars = detectStars(samples, width, height, dark = dark)
        if (!anchored) {
            if (stars.size < 4) {
                accumulate(samples, dark, 0, 0)
                integrated += 1
                return AddResult(true, 0, 0, null)
            }
            referenceStars = stars
            anchored = true
            keptUnaligned = 0
            accumulate(samples, dark, 0, 0)
            integrated += 1
            return AddResult(true, 0, 0, null)
        }
        val reference = referenceStars ?: return AddResult(false, 0, 0, "The stack has no reference stars.")
        // The reference is the last frame that matched, so the new shift is only the motion since then.
        val step = translation(reference, stars, MAX_ALIGNMENT_SHIFT_PX, 0, 0, 160)
            ?: translation(reference, stars, MAX_ALIGNMENT_SHIFT_PX, 0, 0, 400)
        if (step == null) {
            if (keptUnaligned >= maxUnalignedFrames) {
                return AddResult(
                    integrated = false,
                    shiftX = 0,
                    shiftY = 0,
                    reason = "Star alignment found no consistent shift. The frame was left out of the stack.",
                )
            }
            keptUnaligned += 1
            // A meteor or a brief miss should follow the sky, not freeze on the last lock.
            val predictedX = lastShiftX + if (haveStep) lastStepX * keptUnaligned else 0f
            val predictedY = lastShiftY + if (haveStep) lastStepY * keptUnaligned else 0f
            val appliedX = kotlin.math.round(predictedX).toInt()
            val appliedY = kotlin.math.round(predictedY).toInt()
            accumulate(samples, dark, appliedX, appliedY)
            integrated += 1
            return AddResult(true, appliedX, appliedY, null)
        }
        // Keep the total in pixels. Rounding each small step would drop a drift under half a pixel.
        val totalX = lastShiftX + step.first
        val totalY = lastShiftY + step.second
        val appliedX = kotlin.math.round(totalX).toInt()
        val appliedY = kotlin.math.round(totalY).toInt()
        accumulate(samples, dark, appliedX, appliedY)
        lastStepX = step.first
        lastStepY = step.second
        haveStep = true
        lastShiftX = totalX
        lastShiftY = totalY
        referenceStars = stars
        keptUnaligned = 0
        integrated += 1
        return AddResult(true, appliedX, appliedY, null)
    }

    /** Rows are independent, so they are split across threads. Each pixel is written by exactly one row. */
    private fun accumulate(samples: ShortArray, dark: FloatArray?, dx: Int, dy: Int) {
        val xStart = max(0, -dx)
        val xEnd = minOf(width, width - dx)
        if (xStart >= xEnd) return
        val skip = if (dark != null) hotPixels(dark) else null
        parallelRows(height) { from, to ->
            for (y in from until to) {
                val sourceY = y + dy
                if (sourceY !in 0 until height) continue
                val destinationRow = y * width
                val sourceRow = sourceY * width + dx
                if (dark == null) {
                    for (x in xStart until xEnd) {
                        blend(destinationRow + x, rawSample(samples[sourceRow + x]).toFloat())
                    }
                } else {
                    for (x in xStart until xEnd) {
                        if (skip!![sourceRow + x]) continue
                        blend(destinationRow + x, rawSample(samples[sourceRow + x]).toFloat() - dark[sourceRow + x])
                    }
                }
            }
        }
    }

    private fun blend(destination: Int, value: Float) {
        val next = count[destination] + 1
        count[destination] = next
        val delta = value - mean[destination]
        mean[destination] = mean[destination] + delta / next.toFloat()
    }
}

fun detectStars(samples: ShortArray, width: Int, height: Int, bin: Int = 4, dark: FloatArray? = null): List<Star> {
    val binsWide = width / bin
    val binsHigh = height / bin
    if (binsWide < 3 || binsHigh < 3) return emptyList()
    val bins = IntArray(binsWide * binsHigh)
    val usedWidth = binsWide * bin
    val darkSamples = if (dark != null && dark.size >= samples.size) dark else null
    parallelRows(binsHigh) { fromBin, toBin ->
        for (binY in fromBin until toBin) {
            for (y in binY * bin until binY * bin + bin) {
                val row = y * width
                val binRow = binY * binsWide
                for (x in 0 until usedWidth) {
                    val index = row + x
                    val light = if (darkSamples == null) {
                        rawSample(samples[index])
                    } else {
                        rawSample(samples[index]) - darkSamples[index].toInt()
                    }
                    bins[binRow + x / bin] += light.coerceAtLeast(0)
                }
            }
        }
    }
    var brightestBin = 0
    for (value in bins) if (value > brightestBin) brightestBin = value
    val medianBin = selectKth(bins.copyOf(), bins.size / 2)
    val upper = selectKth(bins.copyOf(), bins.size * 9 / 10)
    val noise = (upper - medianBin).coerceAtLeast(1)
    // Noise peaks sit a little above the median. A star has to clear that floor by a wide margin.
    if (brightestBin < medianBin + noise * 8) return emptyList()
    val threshold = medianBin + noise * 6.0
    val peaks = ArrayList<Star>()
    for (binY in 1 until binsHigh - 1) {
        val row = binY * binsWide
        for (binX in 1 until binsWide - 1) {
            val value = bins[row + binX]
            if (value < threshold) continue
            var brightest = true
            for (offsetY in -1..1) {
                val neighborRow = row + offsetY * binsWide
                for (offsetX in -1..1) {
                    if (offsetX == 0 && offsetY == 0) continue
                    if (bins[neighborRow + binX + offsetX] > value) {
                        brightest = false
                        break
                    }
                }
                if (!brightest) break
            }
            if (brightest) {
                val coarseX = binX * bin + bin / 2
                val coarseY = binY * bin + bin / 2
                val refined = refineStar(samples, width, height, coarseX, coarseY, value, darkSamples)
                if (refined != null) peaks += refined
            }
        }
    }
    return peaks.sortedByDescending { it.score }.take(30)
}

/**
 * The 4-pixel peak is only a coarse lock. A short sidereal step is often 1 or 2 pixels,
 * which that grid rounds away, and the stack then draws a short trail. The centroid
 * uses the full-resolution samples around the peak. An extended blob is left at the
 * coarse position so a cloud knot does not pull the match.
 */
private fun refineStar(
    samples: ShortArray,
    width: Int,
    height: Int,
    coarseX: Int,
    coarseY: Int,
    score: Int,
    dark: FloatArray?,
): Star? {
    val radius = 6
    if (coarseX < radius || coarseY < radius || coarseX >= width - radius || coarseY >= height - radius) {
        return Star(coarseX.toFloat(), coarseY.toFloat(), score)
    }
    var peak = Float.NEGATIVE_INFINITY
    var peakX = coarseX
    var peakY = coarseY
    var border = 0f
    var borderCount = 0
    for (y in coarseY - radius..coarseY + radius) {
        val row = y * width
        for (x in coarseX - radius..coarseX + radius) {
            val value = lightAt(samples, dark, row + x)
            if (value > peak) {
                peak = value
                peakX = x
                peakY = y
            }
            if (x == coarseX - radius || x == coarseX + radius || y == coarseY - radius || y == coarseY + radius) {
                border += value
                borderCount += 1
            }
        }
    }
    if (peak <= 0f || borderCount == 0) return Star(coarseX.toFloat(), coarseY.toFloat(), score)
    val background = border / borderCount
    val floor = background + (peak - background) * 0.35f
    var weight = 0.0
    var sumX = 0.0
    var sumY = 0.0
    var sumR2 = 0.0
    for (y in peakY - radius..peakY + radius) {
        if (y !in 0 until height) continue
        val row = y * width
        for (x in peakX - radius..peakX + radius) {
            if (x !in 0 until width) continue
            val value = lightAt(samples, dark, row + x) - floor
            if (value <= 0f) continue
            weight += value
            sumX += value * x
            sumY += value * y
        }
    }
    if (weight <= 0.0) return Star(peakX.toFloat(), peakY.toFloat(), score)
    val cx = (sumX / weight).toFloat()
    val cy = (sumY / weight).toFloat()
    for (y in peakY - radius..peakY + radius) {
        if (y !in 0 until height) continue
        val row = y * width
        for (x in peakX - radius..peakX + radius) {
            if (x !in 0 until width) continue
            val value = lightAt(samples, dark, row + x) - floor
            if (value <= 0f) continue
            val dx = x - cx
            val dy = y - cy
            sumR2 += value * (dx * dx + dy * dy)
        }
    }
    val radiusPx = kotlin.math.sqrt(sumR2 / weight)
    if (radiusPx > 5.5) return null
    return Star(cx, cy, score)
}

private fun lightAt(samples: ShortArray, dark: FloatArray?, index: Int): Float {
    val light = rawSample(samples[index]).toFloat()
    return if (dark != null && index < dark.size) light - dark[index] else light
}

/** Value at index [k] after an ascending sort. The array is reordered. */
internal fun selectKth(values: IntArray, k: Int): Int {
    if (values.isEmpty()) return 0
    var lo = 0
    var hi = values.lastIndex
    val target = k.coerceIn(0, hi)
    while (lo < hi) {
        val pivot = medianOfThree(values[lo], values[(lo + hi) ushr 1], values[hi])
        val equal = partitionEqual(values, lo, hi, pivot)
        when {
            target in equal.start..equal.endInclusive -> return values[target]
            target < equal.start -> hi = equal.start - 1
            else -> lo = equal.endInclusive + 1
        }
    }
    return values[lo]
}

private fun medianOfThree(a: Int, b: Int, c: Int): Int = when {
    a <= b && b <= c -> b
    c <= b && b <= a -> b
    b <= a && a <= c -> a
    c <= a && a <= b -> a
    else -> c
}

private class EqualSpan(val start: Int, val endInclusive: Int)

/** Groups values below, equal to, and above [pivot]. The pivot is taken from this range, so the equal span is not empty. */
private fun partitionEqual(values: IntArray, lo: Int, hi: Int, pivot: Int): EqualSpan {
    var less = lo
    var index = lo
    var greater = hi
    while (index <= greater) {
        val value = values[index]
        when {
            value < pivot -> {
                val swap = values[less]
                values[less] = value
                values[index] = swap
                less += 1
                index += 1
            }
            value > pivot -> {
                val swap = values[greater]
                values[greater] = value
                values[index] = swap
                greater -= 1
            }
            else -> index += 1
        }
    }
    return EqualSpan(less, greater)
}

fun translation(
    reference: List<Star>,
    current: List<Star>,
    maxShiftPx: Int,
    hintX: Int = 0,
    hintY: Int = 0,
    windowPx: Int = maxShiftPx,
): Pair<Float, Float>? {
    if (reference.size < 4 || current.size < 4) return null
    val shiftsX = ArrayList<Float>()
    val shiftsY = ArrayList<Float>()
    val maxDistance = maxShiftPx.toFloat() * maxShiftPx
    for (star in current) {
        var best = Float.MAX_VALUE
        var bestX = 0f
        var bestY = 0f
        var found = false
        for (origin in reference) {
            val dx = star.x - origin.x
            val dy = star.y - origin.y
            if (abs(dx - hintX) > windowPx || abs(dy - hintY) > windowPx) continue
            val distance = dx * dx + dy * dy
            if (distance <= maxDistance && distance < best) {
                best = distance
                bestX = dx
                bestY = dy
                found = true
            }
        }
        if (found) {
            shiftsX += bestX
            shiftsY += bestY
        }
    }
    if (shiftsX.size < 4) return null
    shiftsX.sort()
    shiftsY.sort()
    val middle = shiftsX.size / 2
    val medianX = shiftsX[middle]
    val medianY = shiftsY[middle]
    val agreeing = shiftsX.indices.count { index ->
        abs(shiftsX[index] - medianX) <= 2.5f && abs(shiftsY[index] - medianY) <= 2.5f
    }
    if (agreeing < 4) return null
    return medianX to medianY
}

/**
 * A master dark is used only when the camera, size, ISO, and exposure agree.
 * ISO may differ by one, because this sensor has returned 799 for a request of 800.
 * Exposure may differ by 1 percent, or by 0.1 ms when that is larger.
 * The dark is not scaled: a scaled dark still contains bias, and bias does not scale with exposure.
 */
fun selectDark(
    masters: List<DarkRecord>,
    cameraId: String,
    exposureNs: Long,
    iso: Int,
    width: Int,
    height: Int,
): DarkRecord? {
    val tolerance = max(100_000L, abs(exposureNs) / 100)
    return masters.filter { dark ->
        dark.cameraId == cameraId &&
            dark.width == width &&
            dark.height == height &&
            abs(dark.iso - iso) <= 1 &&
            abs(dark.exposureNs - exposureNs) <= tolerance
    }.minWithOrNull(
        compareBy<DarkRecord> { abs(it.exposureNs - exposureNs) }
            .thenByDescending { it.createdAtEpochMs }
            .thenByDescending { it.frameCount },
    )
}

data class CropRect(val x: Int, val y: Int, val width: Int, val height: Int)

/** Centered crop for a digital zoom. Sizes and offsets stay even so the Bayer pattern keeps its phase. */
fun cropRectFor(width: Int, height: Int, factor: Int): CropRect? {
    if (factor <= 1) return null
    val cw = (width / factor) and 1.inv()
    val ch = (height / factor) and 1.inv()
    if (cw < 2 || ch < 2) return null
    return CropRect(((width - cw) / 2) and 1.inv(), ((height - ch) / 2) and 1.inv(), cw, ch)
}

fun cropFloats(source: FloatArray, width: Int, rect: CropRect): FloatArray {
    val out = FloatArray(rect.width * rect.height)
    for (row in 0 until rect.height) {
        System.arraycopy(source, (rect.y + row) * width + rect.x, out, row * rect.width, rect.width)
    }
    return out
}

data class DarkChoice(val record: DarkRecord, val crop: CropRect?)

/**
 * Finds the master dark for a lens. The exact lens, output size, ISO, and exposure win.
 * A digital-zoom lens falls back to a full-frame dark of its base lens, cropped to the same center.
 */
fun resolveDark(
    masters: List<DarkRecord>,
    cameraKey: String,
    cropFactor: Int,
    cropBaseKey: String?,
    rawWidth: Int,
    rawHeight: Int,
    exposureNs: Long,
    iso: Int,
): DarkChoice? {
    val crop = cropRectFor(rawWidth, rawHeight, cropFactor)
    val outWidth = crop?.width ?: rawWidth
    val outHeight = crop?.height ?: rawHeight
    selectDark(masters, cameraKey, exposureNs, iso, outWidth, outHeight)?.let { return DarkChoice(it, null) }
    if (crop == null || cropBaseKey == null) return null
    return selectDark(masters, cropBaseKey, exposureNs, iso, rawWidth, rawHeight)?.let { DarkChoice(it, crop) }
}

/** 0 red, 1 green, 2 blue. Unknown patterns use the rear RGGB quad. */
fun bayerChannel(x: Int, y: Int, pattern: String): Int {
    val index = (y and 1) * 2 + (x and 1)
    return when (pattern) {
        "GRBG" -> when (index) {
            1 -> 0
            2 -> 2
            else -> 1
        }
        "GBRG" -> when (index) {
            1 -> 2
            2 -> 0
            else -> 1
        }
        "BGGR" -> when (index) {
            0 -> 2
            3 -> 0
            else -> 1
        }
        else -> when (index) {
            0 -> 0
            3 -> 2
            else -> 1
        }
    }
}

fun writeFloatSamples(output: OutputStream, samples: FloatArray) {
    val bytes = ByteBuffer.allocate(16 * 1024).order(ByteOrder.LITTLE_ENDIAN)
    val floats = bytes.asFloatBuffer()
    var index = 0
    while (index < samples.size) {
        bytes.clear()
        floats.clear()
        val count = minOf(floats.capacity(), samples.size - index)
        floats.put(samples, index, count)
        output.write(bytes.array(), 0, count * 4)
        index += count
    }
}

fun readFloatSamples(bytes: ByteArray, expected: Int): FloatArray? {
    if (bytes.size < expected * 4) return null
    val buffer = ByteBuffer.wrap(bytes, 0, expected * 4).order(ByteOrder.LITTLE_ENDIAN)
    val samples = FloatArray(expected)
    buffer.asFloatBuffer().get(samples)
    return samples
}

fun stackFileBytes(width: Int, height: Int): Long {
    if (width <= 0 || height <= 0) return 0L
    return width.toLong() * height.toLong() * 4L
}

/**
 * A dim sky with a few hot pixels on bin centers. Used to time stacking on a frame
 * the size of the selected RAW. The pattern is bright enough for star alignment.
 */
fun benchmarkField(width: Int, height: Int): ShortArray {
    val samples = ShortArray(width * height) { 40 }
    if (width < 16 || height < 16) return samples
    val places = listOf(
        width / 5 to height / 5,
        width / 2 to height / 5,
        width / 5 to height / 2,
        width * 3 / 5 to height * 3 / 5,
        width * 4 / 5 to height / 2,
    )
    for ((cx, cy) in places) {
        val x = (cx / 4) * 4 + 2
        val y = (cy / 4) * 4 + 2
        if (x !in 2 until width - 2 || y !in 2 until height - 2) continue
        samples[y * width + x] = 12000
    }
    return samples
}

/**
 * Non-blocking queue. [offer] returns false when every slot is full so the
 * camera thread can keep capturing.
 */
class RawFrameBuffer(capacity: Int) {
    val capacity: Int = clampBufferFrames(capacity)
    private val queue = java.util.concurrent.ArrayBlockingQueue<ShortArray>(this.capacity)

    fun offer(samples: ShortArray): Boolean = queue.offer(samples)

    fun poll(waitMs: Long): ShortArray? = queue.poll(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS)

    fun depth(): Int = queue.size
}
