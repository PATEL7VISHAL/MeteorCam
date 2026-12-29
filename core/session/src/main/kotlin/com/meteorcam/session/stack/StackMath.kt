package com.meteorcam.session.stack

import com.meteorcam.session.model.DarkRecord
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/** Largest star drift accepted when registering one frame onto the stack. */
const val MAX_ALIGNMENT_SHIFT_PX = 600

/**
 * A meteor at a short shutter often crosses several frames. This long a gap is still stacked at the
 * last good shift. A longer gap is left out so clouds do not smear the stars.
 */
const val METEOR_HOLD_SECONDS = 10.0

fun unalignedKeepFrames(exposureNs: Long?): Int {
    val seconds = (exposureNs ?: 0L) / 1_000_000_000.0
    if (seconds < 0.05) return 30
    return ceil(METEOR_HOLD_SECONDS / seconds).toInt().coerceIn(4, 60)
}

fun clampBufferFrames(value: Int): Int = value.coerceIn(1, 8)

/** Leave this much of the heap unused so a capture does not sit on the 512 MB ceiling. */
fun heapHeadroomBytes(heapBytes: Long): Long {
    if (heapBytes <= 0L) return 0L
    return max(64L * 1024L * 1024L, heapBytes / 10L)
}

/**
 * Keeps the processing queue inside the heap. Each RAW copy is held until the stack and the video
 * have read it, and one more copy exists while the next frame is being copied. [reservedBytes] is
 * the stack, the dark, and the video buffers that stay alive for the whole run. A slice of the
 * heap stays free so later copies and the preview still have room.
 */
fun safeBufferFrames(requested: Int, rawBytes: Long, reservedBytes: Long, heapBytes: Long): Int {
    val wanted = clampBufferFrames(requested)
    if (rawBytes <= 0L || heapBytes <= 0L) return wanted
    val usable = heapBytes - heapHeadroomBytes(heapBytes)
    // Headroom already keeps a free slice. A second 32 MB cut shortened the live queue from 3 to 2.
    val budget = usable - reservedBytes - 16L * 1024L * 1024L
    val fit = (budget / rawBytes).toInt() - 1
    return wanted.coerceAtMost(fit.coerceAtLeast(1))
}

/** Scratch used while a short-shutter stack rotates the mean: strips plus the halo of original rows. */
fun meanRotateScratchBytes(width: Int): Long {
    if (width <= 0) return 0L
    val strip = width.toLong() * 64L * 6L * 6L
    val halo = width.toLong() * 32L * 6L
    return strip + halo
}

/**
 * Bytes that stay alive for a capture: the stack, the packed dark, the hot mask, the sky-turn
 * scratch, and the video buffers. The free heap slice is counted separately, so this total does
 * not reserve that slice a second time. Width and height are the RAW size used for the stack.
 */
fun captureReservedBytes(
    width: Int,
    height: Int,
    stacking: Boolean,
    dark: Boolean,
    timelapse: Boolean,
    rotate: Boolean = stacking,
): Long {
    if (width <= 0 || height <= 0) return 0L
    val pixels = width.toLong() * height.toLong()
    var reserved = 0L
    if (stacking) reserved += pixels * 6L
    if (dark) reserved += pixels * 2L
    if (stacking && dark) reserved += pixels / 8L
    if (stacking) {
        val bins = (width / 4).toLong() * (height / 4).toLong()
        // Stack bins and the detection worker's own copy.
        reserved += bins * 16L
        if (rotate) reserved += meanRotateScratchBytes(width)
    }
    if (timelapse) {
        val binPixels = pixels / 4L
        // RGB, grade scratch, pixel ring, and the rolling average. GPU storage is off the Java heap.
        reserved += binPixels * 4L * 14L
        // Video queue of 2. The active grade frame is the extra RAW already left out of the queue fit.
        reserved += pixels * 2L * 2L
    }
    return reserved
}

fun rawSample(sample: Short): Int = sample.toInt() and 0xFFFF

/** Master dark held as 16-bit fixed point with 4 fraction bits. Disk files stay float. */
const val DARK_FRAC_SCALE = 16f

fun packDark(values: FloatArray): ShortArray {
    val packed = ShortArray(values.size)
    for (i in values.indices) {
        val scaled = kotlin.math.round(values[i] * DARK_FRAC_SCALE).toInt().coerceIn(0, 65535)
        packed[i] = scaled.toShort()
    }
    return packed
}

fun darkSample(dark: ShortArray, index: Int): Float =
    (dark[index].toInt() and 0xFFFF) / DARK_FRAC_SCALE

/**
 * A covered dark sits near the sensor black level. A leak, an uncovered lens, or a lit room
 * lifts the median well above that floor, and subtracting it drives the sky negative.
 */
fun darkLooksCovered(
    dark: FloatArray,
    blackLevel: Float,
    width: Int = 0,
    height: Int = 0,
): Boolean {
    if (dark.size < 16) return false
    val quality = measureDarkQuality(dark, blackLevel, width, height)
    val black = blackLevel.coerceAtLeast(0f)
    // The median catches an uncovered lens. The high percentile and rim catch a leak
    // that still leaves most of the frame dark.
    if (quality.median > black + 16f) return false
    if (quality.high > black + 40f) return false
    if (width >= 16 && height >= 16 && quality.edgeLift > 24f) return false
    return true
}

/**
 * How close a master dark is to a covered sensor. 100 is a dark floor near the
 * black level with no brighter edge. Light that entered the lens, a lifted
 * floor, or a bright rim pulls the score down. The sample is every 7th pixel,
 * so this stays cheap after the dark is already averaged.
 */
data class DarkQuality(
    val score: Int,
    val median: Float,
    val high: Float,
    val edgeLift: Float,
) {
    val label: String
        get() = when {
            score >= 85 -> "Very good"
            score >= 70 -> "Good"
            score >= 50 -> "Fair"
            score >= 30 -> "Weak"
            else -> "Bad"
        }

    fun noteWithFrames(frameCount: Int): String {
        val frames = when {
            frameCount <= 4 -> "$frameCount frames, short dark"
            frameCount < 16 -> "$frameCount frames"
            else -> "$frameCount frames, steadier dark"
        }
        return "$label · $frames"
    }
}

fun measureDarkQuality(
    dark: FloatArray,
    blackLevel: Float,
    width: Int = 0,
    height: Int = 0,
): DarkQuality {
    if (dark.size < 16) return DarkQuality(0, 0f, 0f, 0f)
    val sample = FloatArray(dark.size / 7 + 1)
    var n = 0
    var i = 0
    while (i < dark.size) {
        sample[n++] = dark[i]
        i += 7
    }
    java.util.Arrays.sort(sample, 0, n)
    val median = sample[n / 2]
    val high = sample[((n - 1) * 9) / 10]
    val black = blackLevel.coerceAtLeast(0f)
    val edgeLift = darkEdgeLift(dark, width, height, median)
    val floor = ((median - black) / 48f).coerceIn(0f, 1f)
    val leak = ((high - black) / 80f).coerceIn(0f, 1f)
    val rim = (edgeLift / 36f).coerceIn(0f, 1f)
    val badness = floor * 0.55f + leak * 0.30f + rim * 0.15f
    val score = ((1f - badness) * 100f).toInt().coerceIn(0, 100)
    return DarkQuality(score, median, high, edgeLift)
}

private fun darkEdgeLift(dark: FloatArray, width: Int, height: Int, median: Float): Float {
    if (width < 16 || height < 16 || dark.size < width * height) return 0f
    val bandX = (width / 12).coerceAtLeast(2)
    val bandY = (height / 12).coerceAtLeast(2)
    var sum = 0.0
    var n = 0
    var y = 0
    while (y < height) {
        var x = 0
        while (x < width) {
            if (x < bandX || y < bandY || x >= width - bandX || y >= height - bandY) {
                sum += dark[y * width + x]
                n += 1
            }
            x += 5
        }
        y += 5
    }
    if (n == 0) return 0f
    return ((sum / n).toFloat() - median).coerceAtLeast(0f)
}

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
/**
 * Every aligned stack measures the sky turn. A short shutter rotates the mean when a corner
 * would move, then stays on the fast shift. A long shutter resamples each later frame.
 */
fun applyFieldRotation(exposureNs: Long? = null): Boolean {
    return true
}

/** A short shutter stacks hundreds of frames, so the nearest same-colour sample is enough and keeps up. */
fun nearestSkyTurn(exposureNs: Long?): Boolean {
    val seconds = (exposureNs ?: 0L) / 1_000_000_000.0
    return seconds > 0.0 && seconds < 1.0
}

class RunningStack(
    val width: Int,
    val height: Int,
    private val maxUnalignedFrames: Int = unalignedKeepFrames(500_000_000L),
    private val applyRotation: Boolean = true,
    private val nearestTurn: Boolean = false,
    private val refineStars: Boolean = true,
) {
    private companion object {
        const val MEAN_STRIP = 64
        const val MEAN_BATCH = 6
        const val MEAN_HALO = 32
    }

    var mean = FloatArray(width * height)
        private set
    // One unsigned 16-bit count per pixel. A 0.5 s run would need more than 9 hours to fill it.
    var count = ShortArray(width * height)
        private set

    fun samplesAt(index: Int): Int = count[index].toInt() and 0xFFFF
    var integrated: Int = 0
        private set
    private var referenceStars: List<Star>? = null
    /** First solid lock. Later turns are measured against this field so a long run does not pile up small angle errors. */
    private var anchorStars: List<Star>? = null
    private var lastShiftX = 0f
    private var lastShiftY = 0f
    private var lastStepX = 0f
    private var lastStepY = 0f
    private var lastAngle = 0f
    private var lastStepAngle = 0f
    /** Sky turn already applied by a full resample. Later frames stay on the fast shift until the turn grows again. */
    private var bakedAngle = 0f
    /** Orientation currently stored in [mean]. Short-shutter stacks rotate the mean onto the sky, then shift. */
    private var meanAngle = 0f
    private var meanStrips: Array<FloatArray> = emptyArray()
    private var countStrips: Array<ShortArray> = emptyArray()
    private var haloMean = FloatArray(0)
    private var haloCount = ShortArray(0)
    private var haveStep = false
    private var anchored = false
    /** Total shift of the frame that currently owns [referenceStars]. */
    private var referenceShiftX = 0f
    private var referenceShiftY = 0f
    private var referenceAngle = 0f
    /** Frames matched since that reference was stored. A 0.5 s step is often a fraction of a pixel. */
    private var framesOnReference = 0
    /** Unmatched frames kept since the last good lock. The reference stays on that lock. */
    private var keptUnaligned = 0
    /** Frames stacked before the first star lock. They are dropped if a later frame locks. */
    private var pendingUnaligned = 0
    /** Times the star lock broke. One meteor, plane, or bump is one event, even across several frames. */
    var motionEvents: Int = 0
        private set
    /** Frames kept or skipped after the star lock broke. */
    var heldFrames: Int = 0
        private set
    /** Sky turn applied to the stack, in radians. */
    val skyTurnRadians: Float
        get() = lastAngle
    /** Frames placed with a sky-turn resample, or times the short-shutter mean was rotated onto the sky. */
    var rotatedFrames: Int = 0
        private set
    private var hotFor: ShortArray? = null
    private var hot: HotMask? = null
    private var starBins: IntArray? = null
    private var starScratch: IntArray? = null
    private var detectBins: IntArray? = null
    private var detectScratch: IntArray? = null
    private var previousStars: List<Star>? = null
    private var previousStarShiftX = 0f
    private var previousStarShiftY = 0f

    /**
     * Pixels whose dark level stands out from their same-colour neighbours. Their dark estimate is never exact,
     * and once frames are shifted for star alignment the leftover turns into a streak, so they are left out of the mean.
     */
    private fun hotPixels(dark: ShortArray): HotMask {
        val known = hot
        if (known != null && hotFor === dark) return known
        // The threshold only needs a sample of the dark. A full-size scratch copy is another 48 MB on this sensor.
        val step = 7
        val sample = FloatArray(dark.size / step + 1)
        var n = 0
        var i = 0
        while (i < dark.size) {
            sample[n++] = abs(darkExcess(dark, i))
            i += step
        }
        java.util.Arrays.sort(sample, 0, n)
        val limit = 4f * 1.4826f * sample[n / 2] + 1f
        val mask = HotMask(dark.size)
        // Built once. A serial pass avoids two threads updating bits in the same word.
        for (index in dark.indices) {
            if (abs(darkExcess(dark, index)) > limit) mask.set(index)
        }
        hotFor = dark
        hot = mask
        return mask
    }

    /** Drops buffers the finished mean no longer needs, so the preview can be graded inside the heap. */
    fun releaseWorkingBuffers() {
        count = ShortArray(0)
        meanStrips = emptyArray()
        countStrips = emptyArray()
        haloMean = FloatArray(0)
        haloCount = ShortArray(0)
        hot = null
        hotFor = null
        starBins = null
        starScratch = null
        detectBins = null
        detectScratch = null
        previousStars = null
        previousStarShiftX = 0f
        previousStarShiftY = 0f
        referenceStars = null
        rowPool.shutdownNow()
    }

    /**
     * Puts [mean] back in the first frame's orientation. Call once after the last frame, before
     * the preview is graded. A short-shutter run rotates the mean onto the sky during capture so
     * later frames can stay on the fast shift.
     */
    fun bakeToFirstFrame() {
        if (meanAngle == 0f || mean.isEmpty()) return
        if (reorientMeanFull(-meanAngle)) {
            meanAngle = 0f
            return
        }
        val radius = hypot(width / 2f, height / 2f).coerceAtLeast(1f)
        val step = 1f / radius
        while (kotlin.math.abs(meanAngle) * radius >= 1f) {
            val delta = if (meanAngle > 0f) -step else step
            reorientMean(delta, countAsResample = false)
        }
        if (meanAngle != 0f) reorientMean(-meanAngle, countAsResample = false)
    }

    /** True once a star lock has been taken. */
    val hasStarLock: Boolean get() = anchored

    /** Times one mean rotate on the current stack. Used by the phone benchmark. */
    fun measureMeanRotateNs(): Long {
        if (!nearestTurn || mean.isEmpty() || integrated == 0) return 0L
        val start = System.nanoTime()
        reorientMean(0.001f, countAsResample = false)
        val elapsed = System.nanoTime() - start
        meanAngle = 0f
        return elapsed
    }

    /** Times the per-frame resample that shutters of 1 s and longer use. Used by the phone benchmark. */
    fun measureFrameResampleNs(samples: ShortArray, dark: ShortArray?): Long {
        if (mean.isEmpty() || samples.size != mean.size) return 0L
        val master = dark?.takeIf { it.size == mean.size }
        accumulateBilinear(samples, master, 1.5f, 0.5f, 0.002f, rowCount = minOf(height, 192))
        val start = System.nanoTime()
        accumulateBilinear(samples, master, 1.5f, 0.5f, 0.002f, rowCount = height)
        return System.nanoTime() - start
    }

    /** Own threads, so a long resample does not sit behind the timelapse on the common pool. */
    private val rowPool = java.util.concurrent.Executors.newFixedThreadPool(8) { runnable ->
        Thread(runnable, "meteorcam-rows").apply {
            isDaemon = true
        }
    }

    private fun parallelStackRows(rows: Int, body: (Int, Int) -> Unit) {
        if (rows < 64) {
            body(0, rows)
            return
        }
        val chunks = 8
        val per = (rows + chunks - 1) / chunks
        val tasks = ArrayList<java.util.concurrent.Future<*>>(chunks)
        for (chunk in 0 until chunks) {
            val start = chunk * per
            val end = minOf(rows, start + per)
            if (start < end) tasks += rowPool.submit { body(start, end) }
        }
        for (task in tasks) task.get()
    }

    /** The mean is already on disk. Dropping it frees a full-size plane before the still is graded. */
    fun releaseMean() {
        mean = FloatArray(0)
    }

    private fun bump(destination: Int): Int {
        val next = ((count[destination].toInt() and 0xFFFF) + 1).coerceAtMost(65535)
        count[destination] = next.toShort()
        return next
    }

    private fun darkExcess(dark: ShortArray, index: Int): Float {
        val x = index % width
        val y = index / width
        if (x < 2 || y < 2 || x >= width - 2 || y >= height - 2) return 0f
        return darkSample(dark, index) - 0.25f * (
            darkSample(dark, index - 2) + darkSample(dark, index + 2) +
                darkSample(dark, index - 2 * width) + darkSample(dark, index + 2 * width)
            )
    }

    /** Builds the hot-pixel mask before the first frame so that cost is not paid while the camera is already running. */
    fun prepare(dark: ShortArray?) {
        if (dark != null && dark.size == width * height) hotPixels(dark)
        // The first full-size resample is otherwise compiled while frames are already arriving,
        // and that stall drops most of a short 0.5 s run. Warm it here, then clear the scratch mean.
        if (width >= 64 && height >= 64 && applyRotation) {
            // A short strip is enough for the runtime to compile the resample. A full first pass
            // stayed interpreted for about a minute and dropped the rest of the run.
            if (nearestTurn) {
                prepareMeanScratch()
                val rows = minOf(MEAN_STRIP, height)
                MeanReorient.copyNearestStrip(
                    mean,
                    count,
                    meanStrips[0],
                    countStrips[0],
                    width,
                    height,
                    0,
                    rows,
                    0.002f,
                    0,
                    haloMean,
                    haloCount,
                    0,
                    0,
                )
            } else {
                val scratch = ShortArray(width * height)
                accumulateRotated(scratch, dark?.takeIf { it.size == width * height }, 0f, 0f, 0.002f, rowCount = 96)
                mean.fill(0f)
                count.fill(0)
            }
        }
    }

    fun hotMaskFor(dark: ShortArray?): HotMask? {
        return if (dark != null && dark.size == width * height) hotPixels(dark) else null
    }

    /** Star find that does not touch the stack's reused bin buffers, so the next frame can be scanned early. */
    fun detectFrame(samples: ShortArray, dark: ShortArray?, refine: Boolean = refineStars): List<Star> {
        // Leave cores for the sky-turn resample that runs at the same time.
        return detectStars(
            samples,
            width,
            height,
            dark = dark,
            binsOut = detectBins(),
            scratchOut = detectScratch(),
            hot = hotMaskFor(dark),
            workers = 4,
            refine = refine,
        )
    }

    fun add(
        samples: ShortArray,
        dark: ShortArray?,
        align: Boolean,
        detectedStars: List<Star>? = null,
    ): AddResult {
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
        val detected = detectedStars ?: detectStars(
            samples,
            width,
            height,
            dark = dark,
            binsOut = starBins(),
            scratchOut = starScratch(),
            hot = hotMaskFor(dark),
            workers = 4,
            refine = refineStars,
        )
        val skyMoved = if (previousStars != null) {
            hypot(lastShiftX - previousStarShiftX, lastShiftY - previousStarShiftY)
        } else {
            0f
        }
        val stars = keepSkyStars(detected, previousStars, skyMoved)
        if (previousStars == null || skyMoved >= 1.5f) {
            previousStars = detected
            previousStarShiftX = lastShiftX
            previousStarShiftY = lastShiftY
        }
        if (!anchored) {
            if (stars.size < 3) {
                // Keep a fallback mean in case the run never locks. A later lock drops these frames
                // so the stack does not mix unaligned and aligned pictures.
                accumulate(samples, dark, 0, 0)
                integrated += 1
                pendingUnaligned += 1
                return AddResult(true, 0, 0, null)
            }
            if (pendingUnaligned > 0) {
                mean.fill(0f)
                count.fill(0)
                integrated = 0
                pendingUnaligned = 0
                rotatedFrames = 0
                meanAngle = 0f
            }
            referenceStars = stars
            anchorStars = stars
            anchored = true
            keptUnaligned = 0
            referenceShiftX = 0f
            referenceShiftY = 0f
            referenceAngle = 0f
            framesOnReference = 0
            accumulate(samples, dark, 0, 0)
            integrated += 1
            return AddResult(true, 0, 0, null)
        }
        val reference = referenceStars ?: return AddResult(false, 0, 0, "The stack has no reference stars.")
        // Keep the same reference until the sky has moved far enough to measure. A 0.5 s step is
        // often a fraction of a pixel, and matching every frame against the previous one drops that drift.
        val step = translation(reference, stars, MAX_ALIGNMENT_SHIFT_PX, 0, 0, 160)
            ?: translation(reference, stars, MAX_ALIGNMENT_SHIFT_PX, 0, 0, 400)
        if (step == null) {
            if (keptUnaligned == 0) motionEvents += 1
            heldFrames += 1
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
            val predictedAngle = if (applyRotation) lastAngle + if (haveStep) lastStepAngle * keptUnaligned else 0f else 0f
            val appliedX = kotlin.math.round(predictedX).toInt()
            val appliedY = kotlin.math.round(predictedY).toInt()
            accumulateAligned(samples, dark, predictedX, predictedY, predictedAngle)
            integrated += 1
            return AddResult(true, appliedX, appliedY, null)
        }
        // Keep the total in pixels. Rounding each small step would drop a drift under half a pixel.
        var matched = step
        var stepAngle = if (applyRotation) rotationStep(reference, stars, matched.first, matched.second) else 0f
        // A faint frame can lock translation and still miss the turn. Keep the last measured rate
        // so a long alt-az run does not freeze the angle and trail the edge stars.
        if (applyRotation && stepAngle == 0f && haveStep) {
            stepAngle = lastStepAngle * (framesOnReference + 1)
        }
        val radius = hypot(width / 2f, height / 2f)
        // A long run turns the field. Rematch after that turn is removed so edge stars stay locked.
        if (applyRotation && abs(stepAngle) * radius >= 0.35f) {
            val cx = (width - 1) * 0.5f
            val cy = (height - 1) * 0.5f
            val derotated = derotateStars(stars, stepAngle, cx, cy)
            val refined = translation(reference, derotated, MAX_ALIGNMENT_SHIFT_PX, 0, 0, 160)
                ?: translation(reference, derotated, MAX_ALIGNMENT_SHIFT_PX, 0, 0, 400)
            if (refined != null) {
                // Translation was measured on the derotated stars. Put that shift back into the turned frame.
                val cosA = cos(stepAngle)
                val sinA = sin(stepAngle)
                matched = (cosA * refined.first - sinA * refined.second) to
                    (sinA * refined.first + cosA * refined.second)
                stepAngle = rotationStep(reference, stars, matched.first, matched.second)
            }
        }
        var totalX = referenceShiftX + matched.first
        var totalY = referenceShiftY + matched.second
        var totalAngle = if (applyRotation) referenceAngle + stepAngle else 0f
        // The first lock stays the angle reference. A 0.5 s step is a tiny turn, and adding those
        // noisy steps for hundreds of frames leaves a short trail on the edge stars.
        if (applyRotation) {
            val anchoredLock = lockToAnchor(stars, totalX, totalY, totalAngle)
            if (anchoredLock != null) {
                totalX = anchoredLock.first
                totalY = anchoredLock.second
                totalAngle = anchoredLock.third
                stepAngle = totalAngle - referenceAngle
            }
        }
        val appliedX = kotlin.math.round(totalX).toInt()
        val appliedY = kotlin.math.round(totalY).toInt()
        accumulateAligned(samples, dark, totalX, totalY, totalAngle)
        framesOnReference += 1
        val span = framesOnReference.coerceAtLeast(1).toFloat()
        lastStepX = matched.first / span
        lastStepY = matched.second / span
        lastStepAngle = stepAngle / span
        haveStep = true
        lastShiftX = totalX
        lastShiftY = totalY
        lastAngle = totalAngle
        val previousCount = reference.size
        val movedEnough = hypot(matched.first, matched.second) >= 1f || abs(stepAngle) * radius >= 0.5f || framesOnReference >= 8
        val richerLock = stars.size >= 4 && stars.size > previousCount
        // A faint frame with only three peaks can keep the lock, but it should not replace a richer reference.
        if ((movedEnough || richerLock) && stars.size >= 3 && (stars.size >= 4 || previousCount < 4)) {
            referenceStars = stars
            referenceShiftX = totalX
            referenceShiftY = totalY
            referenceAngle = totalAngle
            framesOnReference = 0
        }
        keptUnaligned = 0
        integrated += 1
        return AddResult(true, appliedX, appliedY, null)
    }

    /**
     * Shift and turn of [stars] against the first lock. Returns null when that lock cannot be matched,
     * and the caller then keeps the step measured from the latest reference.
     */
    private fun lockToAnchor(
        stars: List<Star>,
        guessX: Float,
        guessY: Float,
        guessAngle: Float,
    ): Triple<Float, Float, Float>? {
        val anchor = anchorStars ?: return null
        if (anchor.size < 3 || stars.size < 3) return null
        val cx = (width - 1) * 0.5f
        val cy = (height - 1) * 0.5f
        var angle = guessAngle
        var shiftX = guessX
        var shiftY = guessY
        var locked = false
        val radius = hypot(cx, cy)
        repeat(3) {
            val derotated = derotateStars(stars, angle, cx, cy)
            val cosA = cos(-angle)
            val sinA = sin(-angle)
            val hintX = cosA * shiftX - sinA * shiftY
            val hintY = sinA * shiftX + cosA * shiftY
            val shift = translation(
                anchor,
                derotated,
                MAX_ALIGNMENT_SHIFT_PX,
                kotlin.math.round(hintX).toInt(),
                kotlin.math.round(hintY).toInt(),
                160,
            ) ?: translation(anchor, derotated, MAX_ALIGNMENT_SHIFT_PX, 0, 0, 400) ?: return@repeat
            val residual = rotationStep(anchor, derotated, shift.first, shift.second, windowPx = 6f)
            angle += residual
            val backCos = cos(angle)
            val backSin = sin(angle)
            shiftX = backCos * shift.first - backSin * shift.second
            shiftY = backSin * shift.first + backCos * shift.second
            locked = true
            // A 0.5 s step is already close. Stop once a corner would move by less than a fifth of a pixel.
            if (abs(residual) * radius < 0.20f) return Triple(shiftX, shiftY, angle)
        }
        return if (locked) Triple(shiftX, shiftY, angle) else null
    }

    /**
     * A whole-pixel shift is enough while the turn would move a corner by less than a pixel.
     * After that a long shutter resamples every later frame into the first orientation, because
     * the interval can pay for it. A short shutter rotates the mean onto the current sky instead,
     * then keeps using the fast shift until the residual turn grows another pixel. Shifting
     * incoming frames without moving the mean draws a trail.
     */
    private fun accumulateAligned(samples: ShortArray, dark: ShortArray?, shiftX: Float, shiftY: Float, angle: Float) {
        val radius = hypot(width / 2f, height / 2f)
        val shiftXi = kotlin.math.round(shiftX).toInt()
        val shiftYi = kotlin.math.round(shiftY).toInt()
        if (nearestTurn) {
            val residual = angle - meanAngle
            if (abs(residual) * radius >= 1.0f) {
                reorientMean(residual, countAsResample = true)
            }
            accumulate(samples, dark, shiftXi, shiftYi)
            return
        }
        if (abs(angle) * radius < 1.0f) {
            accumulate(samples, dark, shiftXi, shiftYi)
            return
        }
        accumulateRotated(samples, dark, shiftX, shiftY, angle)
        bakedAngle = angle
        rotatedFrames += 1
    }

    private fun prepareMeanScratch() {
        val strip = width * MEAN_STRIP
        if (meanStrips.size != MEAN_BATCH || meanStrips[0].size != strip) {
            meanStrips = Array(MEAN_BATCH) { FloatArray(strip) }
            countStrips = Array(MEAN_BATCH) { ShortArray(strip) }
        }
        val halo = width * MEAN_HALO
        if (haloMean.size != halo) {
            haloMean = FloatArray(halo)
            haloCount = ShortArray(halo)
        }
        meanStrips[0][0] = 0f
    }

    private fun reorientMeanFull(delta: Float): Boolean {
        if (delta == 0f || mean.isEmpty()) return true
        return try {
            val dstMean = FloatArray(mean.size)
            val dstCount = ShortArray(count.size)
            parallelStackRows(height) { from, to ->
                MeanReorient.copyNearestFull(
                    mean,
                    count,
                    dstMean,
                    dstCount,
                    width,
                    height,
                    from,
                    to,
                    -delta,
                )
            }
            mean = dstMean
            count = dstCount
            true
        } catch (_: OutOfMemoryError) {
            System.gc()
            false
        }
    }

    private fun reorientMean(delta: Float, countAsResample: Boolean) {
        if (delta == 0f || mean.isEmpty()) return
        prepareMeanScratch()
        val angle = -delta
        var batchStart = 0
        var haloFrom = 0
        var haloRows = 0
        while (batchStart < height) {
            val batchEnd = minOf(height, batchStart + MEAN_STRIP * MEAN_BATCH)
            val strips = (batchEnd - batchStart + MEAN_STRIP - 1) / MEAN_STRIP
            val tasks = ArrayList<java.util.concurrent.Future<*>>(strips)
            for (strip in 0 until strips) {
                val from = batchStart + strip * MEAN_STRIP
                val to = minOf(batchEnd, from + MEAN_STRIP)
                val destMean = meanStrips[strip]
                val destCount = countStrips[strip]
                val savedHaloFrom = haloFrom
                val savedHaloRows = haloRows
                tasks += rowPool.submit {
                    MeanReorient.copyNearestStrip(
                        mean,
                        count,
                        destMean,
                        destCount,
                        width,
                        height,
                        from,
                        to,
                        angle,
                        batchStart,
                        haloMean,
                        haloCount,
                        savedHaloFrom,
                        savedHaloRows,
                    )
                }
            }
            for (task in tasks) task.get()
            val nextHaloFrom = max(0, batchEnd - MEAN_HALO)
            val nextHaloRows = batchEnd - nextHaloFrom
            if (nextHaloRows > 0) {
                System.arraycopy(mean, nextHaloFrom * width, haloMean, 0, nextHaloRows * width)
                System.arraycopy(count, nextHaloFrom * width, haloCount, 0, nextHaloRows * width)
            }
            for (strip in 0 until strips) {
                val from = batchStart + strip * MEAN_STRIP
                val rows = minOf(batchEnd, from + MEAN_STRIP) - from
                System.arraycopy(meanStrips[strip], 0, mean, from * width, rows * width)
                System.arraycopy(countStrips[strip], 0, count, from * width, rows * width)
            }
            haloFrom = nextHaloFrom
            haloRows = nextHaloRows
            batchStart = batchEnd
        }
        meanAngle += delta
        if (countAsResample) rotatedFrames += 1
    }

    /** Rows are independent, so they are split across threads. Each pixel is written by exactly one row. */
    private fun accumulate(samples: ShortArray, dark: ShortArray?, dx: Int, dy: Int) {
        val xStart = max(0, -dx)
        val xEnd = minOf(width, width - dx)
        if (xStart >= xEnd) return
        val skip = if (dark != null) hotPixels(dark) else null
        val skipBits = skip?.bits
        parallelStackRows(height) { from, to ->
            for (y in from until to) {
                val sourceY = y + dy
                if (sourceY !in 0 until height) continue
                val destinationRow = y * width
                val sourceRow = sourceY * width + dx
                if (dark == null) {
                    for (x in xStart until xEnd) {
                        val destination = destinationRow + x
                        val value = (samples[sourceRow + x].toInt() and 0xFFFF).toFloat()
                        val next = bump(destination)
                        val previous = mean[destination]
                        mean[destination] = previous + (value - previous) / next.toFloat()
                    }
                } else {
                    for (x in xStart until xEnd) {
                        val source = sourceRow + x
                        if (skipBits != null && ((skipBits[source ushr 6] ushr (source and 63)) and 1L) != 0L) continue
                        val destination = destinationRow + x
                        val value = (samples[source].toInt() and 0xFFFF).toFloat() -
                            ((dark[source].toInt() and 0xFFFF) / DARK_FRAC_SCALE)
                        val next = bump(destination)
                        val previous = mean[destination]
                        mean[destination] = previous + (value - previous) / next.toFloat()
                    }
                }
            }
        }
    }

    private fun starBins(): IntArray {
        val size = (width / 4) * (height / 4)
        val known = starBins
        if (known != null && known.size == size) return known
        return IntArray(size).also { starBins = it }
    }

    private fun starScratch(): IntArray {
        val size = (width / 4) * (height / 4)
        val known = starScratch
        if (known != null && known.size == size) return known
        return IntArray(size).also { starScratch = it }
    }

    private fun detectBins(): IntArray {
        val size = (width / 4) * (height / 4)
        val known = detectBins
        if (known != null && known.size == size) return known
        return IntArray(size).also { detectBins = it }
    }

    private fun detectScratch(): IntArray {
        val size = (width / 4) * (height / 4)
        val known = detectScratch
        if (known != null && known.size == size) return known
        return IntArray(size).also { detectScratch = it }
    }

    private fun blend(destination: Int, value: Float) {
        val next = bump(destination)
        val delta = value - mean[destination]
        mean[destination] = mean[destination] + delta / next.toFloat()
    }

    /** Sample of the current frame, mapped back by the accumulated sky rotation and shift. */
    private fun accumulateRotated(
        samples: ShortArray,
        dark: ShortArray?,
        shiftX: Float,
        shiftY: Float,
        angle: Float,
        rowCount: Int = height,
    ) {
        if (nearestTurn) {
            accumulateNearest(samples, dark, shiftX, shiftY, angle, rowCount)
        } else {
            accumulateBilinear(samples, dark, shiftX, shiftY, angle, rowCount)
        }
    }

    /**
     * Nearest same-colour sample. One load per pixel keeps a 0.5 s run inside the frame interval.
     * Averaging hundreds of frames absorbs the half-pixel jump.
     */
    private fun accumulateNearest(
        samples: ShortArray,
        dark: ShortArray?,
        shiftX: Float,
        shiftY: Float,
        angle: Float,
        rowCount: Int,
    ) {
        val skip = if (dark != null) hotPixels(dark) else null
        val skipBits = skip?.bits
        parallelStackRows(rowCount) { from, to ->
            NearestAccumulate.add(
                samples,
                dark,
                skipBits,
                mean,
                count,
                width,
                height,
                from,
                to,
                shiftX,
                shiftY,
                angle,
            )
        }
    }

    /** Bilinear sample of the same Bayer colour, two pixels apart. A short stack cannot average a nearest jump. */
    private fun accumulateBilinear(
        samples: ShortArray,
        dark: ShortArray?,
        shiftX: Float,
        shiftY: Float,
        angle: Float,
        rowCount: Int,
    ) {
        val skip = if (dark != null) hotPixels(dark) else null
        val cx = (width - 1) * 0.5f
        val cy = (height - 1) * 0.5f
        val cosA = cos(angle)
        val sinA = sin(angle)
        val maxX = width - 3
        val maxY = height - 3
        parallelStackRows(rowCount) { from, to ->
            for (y in from until to) {
                val dy = y - cy
                val destinationRow = y * width
                val yParity = y and 1
                var sourceX = cosA * (0f - cx) - sinA * dy + cx + shiftX
                var sourceY = sinA * (0f - cx) + cosA * dy + cy + shiftY
                for (x in 0 until width) {
                    val sampleX = sourceX
                    val sampleY = sourceY
                    sourceX += cosA
                    sourceY += sinA
                    var x0 = kotlin.math.floor(sampleX).toInt()
                    if ((x0 and 1) != (x and 1)) x0 -= 1
                    if (sampleX >= x0 + 2) x0 += 2
                    var y0 = kotlin.math.floor(sampleY).toInt()
                    if ((y0 and 1) != yParity) y0 -= 1
                    if (sampleY >= y0 + 2) y0 += 2
                    if (x0 < 0 || y0 < 0 || x0 > maxX || y0 > maxY) continue
                    var tx = (sampleX - x0) * 0.5f
                    var ty = (sampleY - y0) * 0.5f
                    if (tx < 0f) tx = 0f else if (tx > 1f) tx = 1f
                    if (ty < 0f) ty = 0f else if (ty > 1f) ty = 1f
                    val i00 = y0 * width + x0
                    val i10 = i00 + 2
                    val i01 = i00 + 2 * width
                    val i11 = i01 + 2
                    if (skip != null && (skip[i00] || skip[i10] || skip[i01] || skip[i11])) continue
                    val v00: Float
                    val v10: Float
                    val v01: Float
                    val v11: Float
                    if (dark == null) {
                        v00 = (samples[i00].toInt() and 0xFFFF).toFloat()
                        v10 = (samples[i10].toInt() and 0xFFFF).toFloat()
                        v01 = (samples[i01].toInt() and 0xFFFF).toFloat()
                        v11 = (samples[i11].toInt() and 0xFFFF).toFloat()
                    } else {
                        v00 = (samples[i00].toInt() and 0xFFFF) - (dark[i00].toInt() and 0xFFFF) * 0.0625f
                        v10 = (samples[i10].toInt() and 0xFFFF) - (dark[i10].toInt() and 0xFFFF) * 0.0625f
                        v01 = (samples[i01].toInt() and 0xFFFF) - (dark[i01].toInt() and 0xFFFF) * 0.0625f
                        v11 = (samples[i11].toInt() and 0xFFFF) - (dark[i11].toInt() and 0xFFFF) * 0.0625f
                    }
                    val invTx = 1f - tx
                    val top = v00 * invTx + v10 * tx
                    val bottom = v01 * invTx + v11 * tx
                    val destination = destinationRow + x
                    val value = top * (1f - ty) + bottom * ty
                    val next = bump(destination)
                    val previous = mean[destination]
                    mean[destination] = previous + (value - previous) / next.toFloat()
                }
            }
        }
    }

    private fun sampleFrame(
        samples: ShortArray,
        dark: ShortArray?,
        skip: HotMask?,
        sourceX: Float,
        sourceY: Float,
        destX: Int,
        destY: Int,
    ): Float? {
        // Neighbours of the other Bayer colour would tint the mean, so the sample stays on this pixel's colour.
        val x0 = sameColorOrigin(sourceX, destX and 1)
        val y0 = sameColorOrigin(sourceY, destY and 1)
        if (x0 < 0 || y0 < 0 || x0 + 2 >= width || y0 + 2 >= height) return null
        val tx = ((sourceX - x0) * 0.5f).coerceIn(0f, 1f)
        val ty = ((sourceY - y0) * 0.5f).coerceIn(0f, 1f)
        val i00 = y0 * width + x0
        val i10 = i00 + 2
        val i01 = i00 + 2 * width
        val i11 = i01 + 2
        if (skip != null && (skip[i00] || skip[i10] || skip[i01] || skip[i11])) return null
        fun value(index: Int): Float {
            val light = rawSample(samples[index]).toFloat()
            return if (dark == null) light else light - darkSample(dark, index)
        }
        val top = value(i00) * (1f - tx) + value(i10) * tx
        val bottom = value(i01) * (1f - tx) + value(i11) * tx
        return top * (1f - ty) + bottom * ty
    }

    /** Left sample of the same Bayer colour, two pixels apart, that brackets [source]. */
    private fun sameColorOrigin(source: Float, parity: Int): Int {
        var origin = kotlin.math.floor(source).toInt()
        if ((origin and 1) != parity) origin -= 1
        if (source >= origin + 2) origin += 2
        return origin
    }
}

/** Packed hot-pixel flags. One bit per sensor pixel instead of a BooleanArray byte. */
class HotMask(size: Int) {
    internal val bits = LongArray((size + 63) ushr 6)

    operator fun get(index: Int): Boolean =
        (bits[index ushr 6] ushr (index and 63)) and 1L != 0L

    fun set(index: Int) {
        bits[index ushr 6] = bits[index ushr 6] or (1L shl (index and 63))
    }
}

fun detectStars(
    samples: ShortArray,
    width: Int,
    height: Int,
    bin: Int = 4,
    dark: ShortArray? = null,
    binsOut: IntArray? = null,
    scratchOut: IntArray? = null,
    hot: HotMask? = null,
    workers: Int = 6,
    refine: Boolean = true,
): List<Star> {
    val binsWide = width / bin
    val binsHigh = height / bin
    if (binsWide < 3 || binsHigh < 3) return emptyList()
    val binCount = binsWide * binsHigh
    val bins = binsOut?.takeIf { it.size == binCount } ?: IntArray(binCount)
    bins.fill(0)
    val usedWidth = binsWide * bin
    val darkSamples = if (dark != null && dark.size >= samples.size) dark else null
    val hotBits = hot?.bits
    parallelRows(binsHigh, workers) { fromBin, toBin ->
        for (binY in fromBin until toBin) {
            for (y in binY * bin until binY * bin + bin) {
                val row = y * width
                val binRow = binY * binsWide
                var x = 0
                var binX = 0
                while (x < usedWidth) {
                    var sum = 0
                    val end = x + bin
                    while (x < end) {
                        val index = row + x
                        val blocked = hotBits != null &&
                            ((hotBits[index ushr 6] ushr (index and 63)) and 1L) != 0L
                        if (!blocked) {
                            var light = samples[index].toInt() and 0xFFFF
                            if (darkSamples != null) {
                                light -= ((darkSamples[index].toInt() and 0xFFFF) / DARK_FRAC_SCALE).toInt()
                            }
                            if (light > 0) sum += light
                        }
                        x += 1
                    }
                    bins[binRow + binX] += sum
                    binX += 1
                }
            }
        }
    }
    val scratch = scratchOut?.takeIf { it.size == bins.size } ?: IntArray(bins.size)
    val threshold = starBinThreshold(bins, scratch) ?: return emptyList()
    val localScratch = IntArray(49)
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
            if (brightest && (!refine || standsOutLocally(bins, binsWide, binsHigh, binX, binY, value, localScratch))) {
                val coarseX = binX * bin + bin / 2
                val coarseY = binY * bin + bin / 2
                if (!refine) {
                    val cheap = cheapRefineStar(samples, width, height, coarseX, coarseY, value, darkSamples, hot)
                    if (cheap != null) peaks += cheap
                } else {
                    val refined = refineStar(samples, width, height, coarseX, coarseY, value, darkSamples, hot)
                    if (refined != null) peaks += refined
                }
            }
        }
    }
    return keepSpreadStars(peaks, width, height)
}

/**
 * Keeps a spread of peaks, not only the brightest. Edge stars are fainter, and a lock
 * taken only near the centre cannot measure the sky turn.
 */
internal fun keepSpreadStars(peaks: List<Star>, width: Int, height: Int, limit: Int = 48): List<Star> {
    if (peaks.size <= limit) return peaks.sortedByDescending { it.score }
    val columns = 6
    val rows = 4
    val best = arrayOfNulls<Star>(columns * rows)
    for (star in peaks) {
        val column = ((star.x / width) * columns).toInt().coerceIn(0, columns - 1)
        val row = ((star.y / height) * rows).toInt().coerceIn(0, rows - 1)
        val index = row * columns + column
        val previous = best[index]
        if (previous == null || star.score > previous.score) best[index] = star
    }
    val spread = best.filterNotNull()
    val room = limit - spread.size
    if (room <= 0) return spread.take(limit)
    // A noisy frame has tens of thousands of peaks. Keep only the brightest few in order
    // instead of sorting them all. Equal scores stay in their original order.
    var minX = Float.MAX_VALUE
    var maxX = -Float.MAX_VALUE
    for (star in spread) {
        if (star.x < minX) minX = star.x
        if (star.x > maxX) maxX = star.x
    }
    val extra = arrayOfNulls<Star>(room)
    var kept = 0
    for (star in peaks) {
        val score = star.score
        if (kept == room && score <= extra[room - 1]!!.score) continue
        if (star.x >= minX && star.x <= maxX) {
            var taken = false
            for (k in spread.indices) {
                val other = spread[k]
                if (other.x == star.x && other.y == star.y) {
                    taken = true
                    break
                }
            }
            if (taken) continue
        }
        var at = if (kept < room) kept++ else room - 1
        while (at > 0 && extra[at - 1]!!.score < score) {
            extra[at] = extra[at - 1]
            at -= 1
        }
        extra[at] = star
    }
    val out = ArrayList<Star>(spread.size + kept)
    out.addAll(spread)
    for (k in 0 until kept) out += extra[k]!!
    return out
}

/**
 * Light-path lock. The 4-pixel bin centre can sit 2 pixels off the star, which broke the
 * lock on a 0.5 s run. A 7×7 centroid is enough to put the peak back on the star, without
 * the wider window and blob checks of the full refine.
 */
private fun cheapRefineStar(
    samples: ShortArray,
    width: Int,
    height: Int,
    coarseX: Int,
    coarseY: Int,
    score: Int,
    dark: ShortArray?,
    hot: HotMask?,
): Star? {
    val radius = 3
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
            val index = row + x
            if (hot != null && hot[index]) continue
            val value = lightAt(samples, dark, index)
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
    if (peak <= 0f || borderCount == 0) return null
    if (hot != null && hot[peakY * width + peakX]) return null
    val background = border / borderCount
    if (peak <= background + 1f) return null
    val floor = background + (peak - background) * 0.35f
    var weight = 0.0
    var sumX = 0.0
    var sumY = 0.0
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
    return Star((sumX / weight).toFloat(), (sumY / weight).toFloat(), score)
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
    dark: ShortArray?,
    hot: HotMask?,
): Star? {
    val radius = 6
    if (coarseX < radius || coarseY < radius || coarseX >= width - radius || coarseY >= height - radius) {
        return Star(coarseX.toFloat(), coarseY.toFloat(), score)
    }
    var peak = Float.NEGATIVE_INFINITY
    var peakX = coarseX
    var peakY = coarseY
    var peakCount = 0
    var border = 0f
    var borderCount = 0
    for (y in coarseY - radius..coarseY + radius) {
        val row = y * width
        for (x in coarseX - radius..coarseX + radius) {
            val index = row + x
            if (hot != null && hot[index]) continue
            val value = lightAt(samples, dark, index)
            if (value > peak) {
                peak = value
                peakX = x
                peakY = y
                peakCount = 1
            } else if (value == peak) {
                peakCount += 1
            }
            if (x == coarseX - radius || x == coarseX + radius || y == coarseY - radius || y == coarseY + radius) {
                border += value
                borderCount += 1
            }
        }
    }
    if (peak <= 0f || borderCount == 0) return null
    if (hot != null && hot[peakY * width + peakX]) return null
    // A very wide flat core is a disk or a lamp. A saturated star on this sensor can cover
    // more than a few pixels, and dropping those peaks leaves too few stars to measure the sky turn.
    if (peakCount > 16) return null
    val background = border / borderCount
    // A flat bright disk, or a bin inside one, has no compact peak to lock onto.
    if (peak <= background + 1f) return null
    // A hot pixel is one bright site. A real star, even a tight one, lifts a neighbour.
    if (isolatedImpulse(samples, dark, hot, width, height, peakX, peakY, peak, background)) return null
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
    if (weight <= 0.0) return null
    val cx = (sumX / weight).toFloat()
    val cy = (sumY / weight).toFloat()
    for (y in peakY - radius..peakY + radius) {
        if (y !in 0 until height) continue
        val row = y * width
        for (x in peakX - radius..peakX + radius) {
            if (x !in 0 until width) continue
            val value = lightAt(samples, dark, row + x) - floor
            if (value <= 0f) continue
            // A blob cut off by this window is larger than a star.
            if (x == peakX - radius || x == peakX + radius || y == peakY - radius || y == peakY + radius) {
                return null
            }
            val dx = x - cx
            val dy = y - cy
            sumR2 += value * (dx * dx + dy * dy)
        }
    }
    val radiusPx = kotlin.math.sqrt(sumR2 / weight)
    if (radiusPx > 7.0) return null
    return Star(cx, cy, score)
}

/**
 * True when the peak sits alone. Same-colour neighbours two pixels away, and the eight
 * touching pixels, stay near the local sky. A faint star with any wing is kept.
 */
private fun isolatedImpulse(
    samples: ShortArray,
    dark: ShortArray?,
    hot: HotMask?,
    width: Int,
    height: Int,
    peakX: Int,
    peakY: Int,
    peak: Float,
    background: Float,
): Boolean {
    val rise = peak - background
    if (rise < 8f) return false
    val support = background + 0.20f * rise
    fun lit(x: Int, y: Int): Boolean {
        if (x !in 0 until width || y !in 0 until height) return false
        val index = y * width + x
        if (hot != null && hot[index]) return false
        return lightAt(samples, dark, index) > support
    }
    if (lit(peakX - 1, peakY) || lit(peakX + 1, peakY) || lit(peakX, peakY - 1) || lit(peakX, peakY + 1)) {
        return false
    }
    if (lit(peakX - 1, peakY - 1) || lit(peakX + 1, peakY - 1) || lit(peakX - 1, peakY + 1) || lit(peakX + 1, peakY + 1)) {
        return false
    }
    if (lit(peakX - 2, peakY) || lit(peakX + 2, peakY) || lit(peakX, peakY - 2) || lit(peakX, peakY + 2)) {
        return false
    }
    return true
}

private fun lightAt(samples: ShortArray, dark: ShortArray?, index: Int): Float {
    val light = rawSample(samples[index]).toFloat()
    return if (dark != null && index < dark.size) light - darkSample(dark, index) else light
}

/** Value at index [k] after an ascending sort. The array is reordered. */
internal fun selectKth(values: IntArray, k: Int, length: Int = values.size): Int {
    if (values.isEmpty() || length <= 0) return 0
    var lo = 0
    var hi = minOf(length, values.size) - 1
    val target = k.coerceIn(0, hi)
    while (lo < hi) {
        val pivot = medianOfThree(values[lo], values[(lo + hi) ushr 1], values[hi])
        // Groups values below, equal to, and above the pivot. The pivot comes from this range,
        // so the equal span is not empty.
        var less = lo
        var index = lo
        var greater = hi
        while (index <= greater) {
            val value = values[index]
            if (value < pivot) {
                values[index] = values[less]
                values[less] = value
                less += 1
                index += 1
            } else if (value > pivot) {
                values[index] = values[greater]
                values[greater] = value
                greater -= 1
            } else {
                index += 1
            }
        }
        if (target < less) hi = less - 1 else if (target > greater) lo = greater + 1 else return values[target]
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

fun translation(
    reference: List<Star>,
    current: List<Star>,
    maxShiftPx: Int,
    hintX: Int = 0,
    hintY: Int = 0,
    windowPx: Int = maxShiftPx,
): Pair<Float, Float>? {
    if (reference.size < 3 || current.size < 3) return null
    val matches = uniqueStarMatches(reference, current, maxShiftPx, hintX.toFloat(), hintY.toFloat(), windowPx.toFloat())
    val shiftsX = ArrayList<Float>(matches.size)
    val shiftsY = ArrayList<Float>(matches.size)
    for (match in matches) {
        shiftsX += match.dx
        shiftsY += match.dy
    }
    if (shiftsX.size < 3) return null
    shiftsX.sort()
    shiftsY.sort()
    val middle = shiftsX.size / 2
    val medianX = shiftsX[middle]
    val medianY = shiftsY[middle]
    val agreeing = shiftsX.indices.count { index ->
        abs(shiftsX[index] - medianX) <= 2.5f && abs(shiftsY[index] - medianY) <= 2.5f
    }
    // Four peaks are preferred. Three agreeing peaks still fix a shift on a short, faint frame.
    val needed = if (shiftsX.size >= 4) 4 else 3
    if (agreeing < needed) return null
    if (!pairDistancesAgree(matches, medianX, medianY)) return null
    return medianX to medianY
}

/**
 * A real sky shift keeps the distances between stars. A false match can agree on a
 * median and still stretch those distances.
 */
private fun pairDistancesAgree(matches: List<StarMatch>, shiftX: Float, shiftY: Float): Boolean {
    if (matches.size < 3) return false
    var pairs = 0
    var agree = 0
    for (i in matches.indices) {
        val a = matches[i]
        if (abs(a.dx - shiftX) > 2.5f || abs(a.dy - shiftY) > 2.5f) continue
        for (j in i + 1 until matches.size) {
            val b = matches[j]
            if (abs(b.dx - shiftX) > 2.5f || abs(b.dy - shiftY) > 2.5f) continue
            pairs += 1
            val refD = hypot(a.ref.x - b.ref.x, a.ref.y - b.ref.y)
            val curD = hypot(a.cur.x - b.cur.x, a.cur.y - b.cur.y)
            if (abs(refD - curD) <= 4f) agree += 1
        }
    }
    if (pairs < 2) return matches.size >= 3
    return agree >= max(2, (pairs + 1) / 2)
}

private class StarMatch(val ref: Star, val cur: Star, val dx: Float, val dy: Float, val distance: Float)

/**
 * Each current star takes the nearest free reference star. A reference star is used once.
 * A match is dropped when a second reference star is almost as close.
 */
private fun uniqueStarMatches(
    reference: List<Star>,
    current: List<Star>,
    maxShiftPx: Int,
    hintX: Float,
    hintY: Float,
    windowPx: Float,
): List<StarMatch> {
    val maxDistance = maxShiftPx.toFloat() * maxShiftPx
    val candidates = ArrayList<StarMatch>()
    for (star in current) {
        var best = Float.MAX_VALUE
        var second = Float.MAX_VALUE
        var bestRef: Star? = null
        var bestX = 0f
        var bestY = 0f
        for (origin in reference) {
            val dx = star.x - origin.x
            val dy = star.y - origin.y
            if (abs(dx - hintX) > windowPx || abs(dy - hintY) > windowPx) continue
            val distance = dx * dx + dy * dy
            if (distance > maxDistance) continue
            if (distance < best) {
                second = best
                best = distance
                bestRef = origin
                bestX = dx
                bestY = dy
            } else if (distance < second) {
                second = distance
            }
        }
        val origin = bestRef ?: continue
        if (second < Float.MAX_VALUE && sqrt(second) <= sqrt(best) + 1.5f) continue
        candidates += StarMatch(origin, star, bestX, bestY, best)
    }
    candidates.sortBy { it.distance }
    val usedRef = BooleanArray(reference.size)
    val usedCur = BooleanArray(current.size)
    val refIndex = HashMap<Star, Int>(reference.size)
    val curIndex = HashMap<Star, Int>(current.size)
    for (i in reference.indices) refIndex[reference[i]] = i
    for (i in current.indices) curIndex[current[i]] = i
    val matched = ArrayList<StarMatch>()
    for (candidate in candidates) {
        val ri = refIndex[candidate.ref] ?: continue
        val ci = curIndex[candidate.cur] ?: continue
        if (usedRef[ri] || usedCur[ci]) continue
        usedRef[ri] = true
        usedCur[ci] = true
        matched += candidate
    }
    return matched
}

/**
 * Candidate floor from the darker bins. A bright side of the sky can sit on the
 * median, and that must not hide a faint star on the dark side. Each candidate
 * still has to stand out from the bins around it.
 */
internal fun starBinThreshold(bins: IntArray, scratch: IntArray): Double? {
    if (bins.isEmpty() || scratch.size < bins.size) return null
    var brightestBin = 0
    for (value in bins) if (value > brightestBin) brightestBin = value
    System.arraycopy(bins, 0, scratch, 0, bins.size)
    val darkSky = selectKth(scratch, bins.size * 2 / 5)
    if (brightestBin < darkSky + 8) return null
    return darkSky + 4.0
}

/**
 * A peak must stand out from the bins around it. A bright side of the sky then
 * cannot set the floor for a dark side, and a faint star on the dark side can stay.
 */
internal fun standsOutLocally(
    bins: IntArray,
    binsWide: Int,
    binsHigh: Int,
    binX: Int,
    binY: Int,
    value: Int,
    scratch: IntArray? = null,
): Boolean {
    val radius = 3
    val sample = scratch?.takeIf { it.size >= (radius * 2 + 1) * (radius * 2 + 1) }
        ?: IntArray((radius * 2 + 1) * (radius * 2 + 1))
    var n = 0
    var above = 0
    val ceiling = value - 3
    for (y in max(0, binY - radius)..minOf(binsHigh - 1, binY + radius)) {
        val row = y * binsWide
        for (x in max(0, binX - radius)..minOf(binsWide - 1, binX + radius)) {
            if (x == binX && y == binY) continue
            val near = bins[row + x]
            sample[n++] = near
            if (near > ceiling) above += 1
        }
    }
    if (n < 4) return true
    // The median must sit at least 3 below the peak. When too many neighbours are higher than
    // that, the answer is already no.
    if (n - above <= n / 2) return false
    val local = selectKth(sample, n / 2, n)
    var spread = 0
    for (i in 0 until n) spread += abs(sample[i] - local)
    val noise = (spread / n).coerceAtLeast(1)
    return value >= local + noise * 3
}

/**
 * After the sky has moved since the last star snapshot, a point that stayed on the
 * same sensor pixel is treated as a stuck pixel. Stars that moved with the sky stay.
 * A new point is kept, because a faint star can blink. The list is left alone if
 * dropping the stuck points would leave fewer than three stars.
 */
internal fun keepSkyStars(current: List<Star>, previous: List<Star>?, skyMovedPx: Float): List<Star> {
    if (previous.isNullOrEmpty() || current.size < 3 || skyMovedPx < 1.5f) return current
    val kept = current.filter { star ->
        previous.none { old -> hypot(star.x - old.x, star.y - old.y) <= 1.0f }
    }
    return if (kept.size >= 3) kept else current
}

/** Turns [stars] back by [angle] around the frame centre so a later translation match sees an untilted field. */
fun derotateStars(stars: List<Star>, angle: Float, cx: Float, cy: Float): List<Star> {
    val cosA = cos(-angle)
    val sinA = sin(-angle)
    return stars.map { star ->
        val dx = star.x - cx
        val dy = star.y - cy
        Star(cosA * dx - sinA * dy + cx, sinA * dx + cosA * dy + cy, star.score)
    }
}

/**
 * Rotation of [current] relative to [reference], in radians, after the matched translation is removed.
 * A narrow clump of stars cannot fix an angle, so that case returns 0 and the stack stays on translation.
 */
fun rotationStep(
    reference: List<Star>,
    current: List<Star>,
    shiftX: Float,
    shiftY: Float,
    windowPx: Float = 4f,
): Float {
    val matches = uniqueStarMatches(reference, current, MAX_ALIGNMENT_SHIFT_PX, shiftX, shiftY, windowPx)
    val refX = ArrayList<Float>(matches.size)
    val refY = ArrayList<Float>(matches.size)
    val curX = ArrayList<Float>(matches.size)
    val curY = ArrayList<Float>(matches.size)
    for (match in matches) {
        refX += match.ref.x
        refY += match.ref.y
        curX += match.cur.x
        curY += match.cur.y
    }
    if (refX.size < 3) return 0f
    var span = 0f
    for (i in refX.indices) {
        for (j in i + 1 until refX.size) {
            span = max(span, hypot(refX[i] - refX[j], refY[i] - refY[j]))
        }
    }
    // Three stars can fix a turn when they are spread out. A tight clump cannot.
    if (span < 24f) return 0f
    if (refX.size < 4 && span < 48f) return 0f
    val refCx = refX.average().toFloat()
    val refCy = refY.average().toFloat()
    val curCx = curX.average().toFloat()
    val curCy = curY.average().toFloat()
    var dot = 0.0
    var cross = 0.0
    for (i in refX.indices) {
        val rx = (refX[i] - refCx).toDouble()
        val ry = (refY[i] - refCy).toDouble()
        val cx = (curX[i] - curCx).toDouble()
        val cy = (curY[i] - curCy).toDouble()
        dot += rx * cx + ry * cy
        cross += rx * cy - ry * cx
    }
    if (dot == 0.0 && cross == 0.0) return 0f
    val angle = atan2(cross, dot).toFloat()
    // A wild fit is a bad match, not the sky. One frame turns far less than this.
    return if (abs(angle) > 0.05f) 0f else angle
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

/**
 * Compact peaks on the stacked mean. Used only to keep the preview spike calm off star cores.
 * The live stack already has its own star list; this runs once, after capture.
 */
fun detectStarsOnMean(mean: FloatArray, width: Int, height: Int, bin: Int = 4): List<Star> {
    val binsWide = width / bin
    val binsHigh = height / bin
    if (binsWide < 3 || binsHigh < 3 || mean.size < width * height) return emptyList()
    val bins = IntArray(binsWide * binsHigh)
    val usedWidth = binsWide * bin
    parallelRows(binsHigh) { fromBin, toBin ->
        for (binY in fromBin until toBin) {
            for (y in binY * bin until binY * bin + bin) {
                val row = y * width
                val binRow = binY * binsWide
                var x = 0
                var binX = 0
                while (x < usedWidth) {
                    var sum = 0
                    val end = x + bin
                    while (x < end) {
                        val light = mean[row + x]
                        if (light > 0f) sum += light.toInt()
                        x += 1
                    }
                    bins[binRow + binX] += sum
                    binX += 1
                }
            }
        }
    }
    val scratch = bins.copyOf()
    val threshold = starBinThreshold(bins, scratch) ?: return emptyList()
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
                peaks += Star((binX * bin + bin / 2).toFloat(), (binY * bin + bin / 2).toFloat(), value)
            }
        }
    }
    return peaks.sortedByDescending { it.score }.take(30)
}

/**
 * Replaces isolated Bayer spikes with the same-colour neighbour median.
 * The limit grows with local brightness, because noise grows with the signal.
 * A star core has bright same-colour neighbours, so it is left alone. Detected star
 * areas are skipped as extra protection. Used only for the preview; the saved float
 * stack stays unchanged.
 */
fun calmIsolatedBayerSpikes(
    mean: FloatArray,
    width: Int,
    height: Int,
    floor: Float = 6f,
    stars: List<Star> = emptyList(),
    starRadius: Float = 8f,
) {
    if (width < 6 || height < 6 || mean.size < width * height) return
    val radius2 = starRadius * starRadius
    val starMask = starSkipMask(width, height, stars, starRadius, radius2)
    var capacity = 4096
    var indexes = IntArray(capacity)
    var values = FloatArray(capacity)
    var count = 0
    for (y in 2 until height - 2) {
        val row = y * width
        for (x in 2 until width - 2) {
            val i = row + x
            if (starMask != null && starMask[i]) continue
            val n1 = mean[i - 2]
            val n2 = mean[i + 2]
            val n3 = mean[i - 2 * width]
            val n4 = mean[i + 2 * width]
            val median = medianOfFour(n1, n2, n3, n4)
            val limit = spikeLimit(median, floor)
            val spread = maxOf(n1, n2, n3, n4) - minOf(n1, n2, n3, n4)
            if (spread >= limit) continue
            val value = mean[i]
            if (value > median + limit || value < median - limit) {
                if (count == capacity) {
                    capacity *= 2
                    indexes = indexes.copyOf(capacity)
                    values = values.copyOf(capacity)
                }
                indexes[count] = i
                values[count] = median
                count += 1
            }
        }
    }
    for (n in 0 until count) mean[indexes[n]] = values[n]
}

internal fun spikeLimit(median: Float, floor: Float = 6f): Float {
    val local = max(median, 0f)
    return max(floor, 1.8f * sqrt(local + 4f) + 2f)
}

/** Same skip as checking every star at every pixel, without that nested scan. */
private fun starSkipMask(
    width: Int,
    height: Int,
    stars: List<Star>,
    starRadius: Float,
    radius2: Float,
): BooleanArray? {
    if (stars.isEmpty()) return null
    val mask = BooleanArray(width * height)
    for (star in stars) {
        val minX = kotlin.math.floor(star.x - starRadius).toInt().coerceAtLeast(0)
        val maxX = kotlin.math.ceil(star.x + starRadius).toInt().coerceAtMost(width - 1)
        val minY = kotlin.math.floor(star.y - starRadius).toInt().coerceAtLeast(0)
        val maxY = kotlin.math.ceil(star.y + starRadius).toInt().coerceAtMost(height - 1)
        for (y in minY..maxY) {
            val row = y * width
            val dy = y - star.y
            for (x in minX..maxX) {
                val dx = x - star.x
                if (dx * dx + dy * dy <= radius2) mask[row + x] = true
            }
        }
    }
    return mask
}

private fun medianOfFour(a: Float, b: Float, c: Float, d: Float): Float {
    val min1: Float
    val max1: Float
    if (a < b) {
        min1 = a
        max1 = b
    } else {
        min1 = b
        max1 = a
    }
    val min2: Float
    val max2: Float
    if (c < d) {
        min2 = c
        max2 = d
    } else {
        min2 = d
        max2 = c
    }
    val midLow = if (max1 < max2) max1 else max2
    val midHigh = if (min1 > min2) min1 else min2
    return 0.5f * (midLow + midHigh)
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

/** Black level of [benchmarkField]. The benchmark dark sits on this level. */
const val BENCHMARK_BLACK_LEVEL = 64

/**
 * A short night exposure the size of the selected RAW: a dim sky a few counts above
 * [BENCHMARK_BLACK_LEVEL], sensor noise, darker corners, and scattered stars of mixed brightness.
 * The noise matters. On a live frame tens of thousands of noise peaks are checked before the
 * stars are kept, and that is most of the cost of the full star lock. A black sky with a few
 * peaks skips that work. [gain] scales the counts for a sensor deeper than 10 bits.
 */
fun benchmarkField(width: Int, height: Int, gain: Int = 1): ShortArray {
    val scale = gain.coerceIn(1, 16)
    val samples = ShortArray(width * height)
    if (width < 16 || height < 16) {
        samples.fill((66 * scale).toShort())
        return samples
    }
    // Three uniform draws summed are close enough to Gaussian noise. A table keeps 12 MP cheap.
    val table = IntArray(4096)
    var seed = 0x2545F491
    fun next(): Int {
        seed = seed xor (seed shl 13)
        seed = seed xor (seed ushr 17)
        seed = seed xor (seed shl 5)
        return seed
    }
    for (i in table.indices) {
        val r = next()
        val sum = (r and 0xFF) + ((r ushr 8) and 0xFF) + ((r ushr 16) and 0xFF) - 382
        // Sum of three 8-bit draws has a sigma of about 128. Scale to about 2.5 counts.
        table[i] = Math.round(sum * 2.5f / 128f)
    }
    val cx = width / 2f
    val cy = height / 2f
    val invR2 = 1f / (cx * cx + cy * cy)
    for (y in 0 until height) {
        val row = y * width
        val dy = y - cy
        var offset = next() and 4095
        for (x in 0 until width) {
            val dx = x - cx
            // About 3 counts at the centre and 1 in the corners.
            val sky = (3.4f - 2.6f * (dx * dx + dy * dy) * invR2).toInt()
            val value = BENCHMARK_BLACK_LEVEL + sky + table[offset]
            samples[row + x] = (value * scale).toShort()
            offset = (offset + 1) and 4095
        }
    }
    // One star in each cell of a jittered grid, so every part of the frame has some and no two
    // pairs share a spacing that could confuse the match.
    val columns = (width / 160).coerceIn(3, 12)
    val rows = (height / 160).coerceIn(3, 9)
    val margin = minOf(16, minOf(width, height) / 8)
    val cellW = (width - 2 * margin).toFloat() / columns
    val cellH = (height - 2 * margin).toFloat() / rows
    val top = 1023
    for (r in 0 until rows) {
        for (c in 0 until columns) {
            val jx = ((next() ushr 8) and 0xFFFF) / 65535f
            val jy = ((next() ushr 8) and 0xFFFF) / 65535f
            val jb = ((next() ushr 8) and 0xFFFF) / 65535f
            val sx = margin + (c + 0.15f + 0.7f * jx) * cellW
            val sy = margin + (r + 0.15f + 0.7f * jy) * cellH
            val peak = 120f + 700f * jb * jb
            val ix = sx.toInt()
            val iy = sy.toInt()
            for (y in max(0, iy - 4)..minOf(height - 1, iy + 5)) {
                for (x in max(0, ix - 4)..minOf(width - 1, ix + 5)) {
                    val d2 = (x - sx) * (x - sx) + (y - sy) * (y - sy)
                    val add = (peak * kotlin.math.exp(-d2 / 2.4f)).toInt()
                    if (add == 0) continue
                    val i = y * width + x
                    samples[i] = (minOf(top, (samples[i].toInt() and 0xFFFF) / scale + add) * scale).toShort()
                }
            }
        }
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

    /** Waits briefly for a free slot so a short backlog does not drop a useful frame. */
    fun offer(samples: ShortArray, waitMs: Long): Boolean {
        if (waitMs <= 0L) return offer(samples)
        return try {
            queue.offer(samples, waitMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    fun waitForRoom(waitMs: Long): Boolean {
        if (queue.remainingCapacity() > 0) return true
        if (waitMs <= 0L) return false
        val deadline = System.nanoTime() + waitMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (queue.remainingCapacity() > 0) return true
            try {
                Thread.sleep(8)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return queue.remainingCapacity() > 0
            }
        }
        return queue.remainingCapacity() > 0
    }

    fun poll(waitMs: Long): ShortArray? = queue.poll(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS)

    fun peek(): ShortArray? = queue.peek()

    fun depth(): Int = queue.size
}
