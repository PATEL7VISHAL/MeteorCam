package com.meteorcam.camera.stack

import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.Image
import com.meteorcam.session.stack.RawFrameBuffer
import com.meteorcam.session.stack.AstroSmoothing
import com.meteorcam.session.stack.RunningStack
import com.meteorcam.session.stack.astroGrade
import com.meteorcam.session.stack.parallelRows
import com.meteorcam.session.stack.bayerChannel
import com.meteorcam.session.stack.rawSample
import com.meteorcam.session.storage.MeteorStore
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

internal class StackWorker(
    val width: Int,
    val height: Int,
    capacity: Int,
    private val dark: FloatArray?,
    private val align: Boolean,
    val integrating: Boolean = true,
    makeFrame: ((ShortArray) -> Bitmap?)? = null,
    encodeFrame: ((Bitmap) -> Unit)? = null,
) {
    private val buffer = RawFrameBuffer(capacity)
    private val stack = if (integrating) RunningStack(width, height) else null
    private val closed = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val joined = AtomicBoolean(false)
    private val thread = Thread(::loop, "meteorcam-stack")
    private val timelapse = if (makeFrame != null && encodeFrame != null) TimelapsePipeline(makeFrame, encodeFrame) else null
    val capacity: Int = buffer.capacity
    val gradesFrames: Boolean = timelapse != null
    val integrated: Int get() = stack?.integrated ?: 0
    var alignmentSkips: Int = 0
        private set
    var workerErrors: Int = 0
        private set
    val gradeFailures: Int get() = timelapse?.failedFrames ?: 0
    val timelapseDropped: Int get() = timelapse?.droppedFrames ?: 0

    fun start() {
        if (started.compareAndSet(false, true)) {
            timelapse?.start()
            thread.start()
        }
    }

    fun depth(): Int = buffer.depth()

    fun offer(samples: ShortArray): Boolean = !closed.get() && buffer.offer(samples)

    fun finish(timeoutMs: Long = 60_000): RunningStack {
        closed.set(true)
        if (started.get() && joined.compareAndSet(false, true)) {
            thread.join(timeoutMs)
        }
        while (true) {
            val extra = buffer.poll(0) ?: break
            accept(extra)
        }
        timelapse?.finish(timeoutMs)
        return stack ?: RunningStack(0, 0)
    }

    private fun loop() {
        while (true) {
            try {
                val frame = buffer.poll(50)
                if (frame != null) {
                    accept(frame)
                } else if (closed.get()) {
                    break
                }
            } catch (error: Throwable) {
                workerErrors += 1
                android.util.Log.e("MeteorCam", "A frame was dropped after a processing failure", error)
                if (closed.get()) break
            }
        }
    }

    private fun accept(frame: ShortArray) {
        // The frame is only read by both consumers. With a stack, a slow timelapse drops its frame instead of stalling the stack.
        timelapse?.offer(frame, if (stack != null) 100L else 5_000L)
        val target = stack ?: return
        try {
            val result = target.add(frame, dark, align)
            if (!result.integrated) alignmentSkips += 1
        } catch (error: Throwable) {
            workerErrors += 1
            android.util.Log.e("MeteorCam", "A frame was left out of the stack", error)
        }
    }
}

internal fun copyRawSamples(image: Image, crop: com.meteorcam.session.stack.CropRect? = null): ShortArray {
    if (crop != null) return copyCroppedRawSamples(image, crop)
    val width = image.width
    val height = image.height
    val plane = image.planes[0]
    val buffer = plane.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
    buffer.position(0)
    val samples = ShortArray(width * height)
    val pixelStride = plane.pixelStride
    val rowStride = plane.rowStride
    if (pixelStride == 2 && rowStride == width * 2) {
        val shorts = buffer.asShortBuffer()
        if (shorts.remaining() >= samples.size) {
            shorts.get(samples)
            return samples
        }
    }
    for (y in 0 until height) {
        for (x in 0 until width) {
            samples[y * width + x] = buffer.getShort(y * rowStride + x * pixelStride)
        }
    }
    return samples
}

private fun copyCroppedRawSamples(image: Image, crop: com.meteorcam.session.stack.CropRect): ShortArray {
    val plane = image.planes[0]
    val buffer = plane.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
    val samples = ShortArray(crop.width * crop.height)
    val pixelStride = plane.pixelStride
    val rowStride = plane.rowStride
    for (y in 0 until crop.height) {
        val rowBase = (crop.y + y) * rowStride + crop.x * pixelStride
        for (x in 0 until crop.width) {
            samples[y * crop.width + x] = buffer.getShort(rowBase + x * pixelStride)
        }
    }
    return samples
}

/** One RGB pixel per Bayer quad, graded with [astroGrade] and rotated upright. Used for timelapse frames. */
internal fun binnedFrameBitmap(
    samples: ShortArray,
    width: Int,
    height: Int,
    colorFilter: String?,
    orientationDegrees: Int,
    blackLevel: Float = 0f,
    dark: FloatArray? = null,
    levelScale: Float = 1f,
    smoothing: AstroSmoothing = AstroSmoothing(),
    temporal: com.meteorcam.session.stack.TemporalMean? = null,
    extraBin: Int = 1,
): Bitmap? {
    if (width < 2 || height < 2 || samples.size < width * height) return null
    val pattern = colorFilter ?: "RGGB"
    val scale = extraBin.coerceAtLeast(1)
    val binWidth = width / 2 / scale
    val binHeight = height / 2 / scale
    if (binWidth < 2 || binHeight < 2) return null
    val phase = phaseOf(pattern)
    val master = if (dark != null && dark.size >= width * height) dark else null
    val red = FloatArray(binWidth * binHeight)
    val green = FloatArray(binWidth * binHeight)
    val blue = FloatArray(binWidth * binHeight)
    parallelRows(binHeight) { from, to ->
        val quad = FloatArray(3)
        val inverse = 1f / (scale * scale)
        for (oy in from until to) {
            for (ox in 0 until binWidth) {
                var r = 0f
                var g = 0f
                var b = 0f
                for (dy in 0 until scale) {
                    val row = (oy * scale + dy) * 2 * width
                    val nextRow = row + width
                    for (dx in 0 until scale) {
                        binnedLinear(samples, row, nextRow, (ox * scale + dx) * 2, blackLevel, quad, phase, master, levelScale)
                        r += quad[0]
                        g += quad[1]
                        b += quad[2]
                    }
                }
                val index = oy * binWidth + ox
                red[index] = r * inverse
                green[index] = g * inverse
                blue[index] = b * inverse
            }
        }
    }
    temporal?.blend(red, green, blue)
    val pixels = astroGrade(red, green, blue, binWidth, binHeight, smoothing)
    return upright(Bitmap.createBitmap(pixels, binWidth, binHeight, Bitmap.Config.ARGB_8888), orientationDegrees, evenSize = true)
}

private fun upright(source: Bitmap, orientationDegrees: Int, evenSize: Boolean): Bitmap {
    var bitmap = source
    val turn = ((orientationDegrees % 360) + 360) % 360
    if (turn != 0) {
        val rotated = Bitmap.createBitmap(
            bitmap,
            0,
            0,
            bitmap.width,
            bitmap.height,
            Matrix().apply { postRotate(turn.toFloat()) },
            false,
        )
        bitmap.recycle()
        bitmap = rotated
    }
    if (evenSize) {
        val evenWidth = bitmap.width - bitmap.width % 2
        val evenHeight = bitmap.height - bitmap.height % 2
        if (evenWidth >= 2 && evenHeight >= 2 && (evenWidth != bitmap.width || evenHeight != bitmap.height)) {
            val even = Bitmap.createBitmap(bitmap, 0, 0, evenWidth, evenHeight)
            bitmap.recycle()
            bitmap = even
        }
    }
    return bitmap
}

private fun phaseOf(pattern: String) = intArrayOf(
    bayerChannel(0, 0, pattern),
    bayerChannel(1, 0, pattern),
    bayerChannel(0, 1, pattern),
    bayerChannel(1, 1, pattern),
)

/** Raw sample minus the master dark when one matches, otherwise minus the sensor black level. */
private fun darkSubtracted(samples: ShortArray, index: Int, blackLevel: Float, dark: FloatArray?, levelScale: Float): Float {
    val raw = samples[index].toInt() and 0xFFFF
    val bias = if (dark != null) dark[index] else blackLevel
    return (raw - bias).coerceAtLeast(0f) * levelScale
}

/** Red, green, blue after black subtraction. A hot sample in the quad is replaced by its neighbor. */
private fun binnedLinear(
    samples: ShortArray,
    row: Int,
    nextRow: Int,
    x: Int,
    blackLevel: Float,
    out: FloatArray,
    phase: IntArray,
    dark: FloatArray?,
    levelScale: Float,
) {
    quadRgb(
        darkSubtracted(samples, row + x, blackLevel, dark, levelScale),
        darkSubtracted(samples, row + x + 1, blackLevel, dark, levelScale),
        darkSubtracted(samples, nextRow + x, blackLevel, dark, levelScale),
        darkSubtracted(samples, nextRow + x + 1, blackLevel, dark, levelScale),
        phase,
        out,
    )
}

private fun quadRgb(s0: Float, s1: Float, s2: Float, s3: Float, phase: IntArray, out: FloatArray) {
    var red = 0f
    var blue = 0f
    var green0 = -1f
    var green1 = -1f
    when (phase[0]) {
        0 -> red = s0
        2 -> blue = s0
        else -> green0 = s0
    }
    when (phase[1]) {
        0 -> red = s1
        2 -> blue = s1
        else -> if (green0 < 0f) green0 = s1 else green1 = s1
    }
    when (phase[2]) {
        0 -> red = s2
        2 -> blue = s2
        else -> if (green0 < 0f) green0 = s2 else green1 = s2
    }
    when (phase[3]) {
        0 -> red = s3
        2 -> blue = s3
        else -> if (green0 < 0f) green0 = s3 else green1 = s3
    }
    val green = when {
        green0 < 0f -> 0f
        green1 < 0f -> green0
        green0 > green1 * 3f && green0 > green1 + 48f -> green1
        green1 > green0 * 3f && green1 > green0 + 48f -> green0
        else -> (green0 + green1) * 0.5f
    }
    if (red > green * 3f && red > green + 48f) red = green
    if (blue > green * 3f && blue > green + 48f) blue = green
    out[0] = red
    out[1] = green
    out[2] = blue
}

/**
 * Stack preview. The mean is binned 2x2, graded with [astroGrade] and scaled back to the sensor size,
 * which keeps the file the same size while averaging down read noise that the stack has not removed.
 */
internal fun writeStackPreview(
    store: MeteorStore,
    file: java.nio.file.Path,
    mean: FloatArray,
    width: Int,
    height: Int,
    colorFilter: String?,
    orientationDegrees: Int,
    levelScale: Float = 1f,
) {
    if (width < 4 || height < 4 || mean.size < width * height) return
    val pattern = colorFilter ?: "RGGB"
    val phase = phaseOf(pattern)
    val binWidth = width / 2
    val binHeight = height / 2
    val red = FloatArray(binWidth * binHeight)
    val green = FloatArray(binWidth * binHeight)
    val blue = FloatArray(binWidth * binHeight)
    parallelRows(binHeight) { from, to ->
        val quad = FloatArray(3)
        for (oy in from until to) {
            val row = oy * 2 * width
            for (ox in 0 until binWidth) {
                val i = row + ox * 2
                quadRgb(
                    mean[i] * levelScale,
                    mean[i + 1] * levelScale,
                    mean[i + width] * levelScale,
                    mean[i + width + 1] * levelScale,
                    phase,
                    quad,
                )
                val index = oy * binWidth + ox
                red[index] = quad[0]
                green[index] = quad[1]
                blue[index] = quad[2]
            }
        }
    }
    val pixels = astroGrade(red, green, blue, binWidth, binHeight)
    var bitmap = upright(Bitmap.createBitmap(pixels, binWidth, binHeight, Bitmap.Config.ARGB_8888), orientationDegrees, evenSize = false)
    try {
        val scaled = Bitmap.createScaledBitmap(bitmap, bitmap.width * 2, bitmap.height * 2, true)
        if (scaled !== bitmap) {
            bitmap.recycle()
            bitmap = scaled
        }
        store.writeAtomically(file) { output ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, output)
        }
    } finally {
        bitmap.recycle()
    }
}

/** Maps a sensor's white level onto the 10-bit range (Pixel 6a: 1023) that the grading thresholds were tuned for. */
fun levelScaleFor(whiteLevel: Int?): Float =
    if (whiteLevel == null || whiteLevel <= 1023) 1f else 1023f / whiteLevel
