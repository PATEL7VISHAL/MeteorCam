package com.meteorcam.camera.stack

import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.Image
import com.meteorcam.session.stack.RawFrameBuffer
import com.meteorcam.session.stack.RunningStack
import com.meteorcam.session.stack.SkyGrade
import com.meteorcam.session.stack.astroPreviewGrade
import com.meteorcam.session.stack.bayerChannel
import com.meteorcam.session.stack.gradedChannel
import com.meteorcam.session.stack.rawSample
import com.meteorcam.session.stack.skyGrade
import com.meteorcam.session.stack.timelapseTone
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
    private val onFrame: ((ShortArray) -> Unit)? = null,
) {
    private val buffer = RawFrameBuffer(capacity)
    private val stack = if (integrating) RunningStack(width, height) else null
    private val closed = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val joined = AtomicBoolean(false)
    private val thread = Thread(::loop, "meteorcam-stack")
    private val gradePool = java.util.concurrent.Executors.newSingleThreadExecutor()
    val capacity: Int = buffer.capacity
    val gradesFrames: Boolean = onFrame != null
    val integrated: Int get() = stack?.integrated ?: 0
    var alignmentSkips: Int = 0
        private set
    var workerErrors: Int = 0
        private set
    var gradeFailures: Int = 0
        private set

    fun start() {
        if (started.compareAndSet(false, true)) thread.start()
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
        gradePool.shutdown()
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
        val grade = onFrame
        val pending = if (grade != null && stack != null) {
            gradePool.submit {
                grade(frame)
            }
        } else {
            null
        }
        if (pending == null && grade != null) {
            try {
                grade(frame)
            } catch (error: Throwable) {
                gradeFailures += 1
                android.util.Log.e("MeteorCam", "Timelapse frame was skipped", error)
            }
        }
        val target = stack
        if (target != null) {
            try {
                val result = target.add(frame, dark, align)
                if (!result.integrated) alignmentSkips += 1
            } catch (error: Throwable) {
                workerErrors += 1
                android.util.Log.e("MeteorCam", "A frame was left out of the stack", error)
            }
        }
        if (pending != null) {
            try {
                pending.get()
            } catch (error: Throwable) {
                gradeFailures += 1
                android.util.Log.e("MeteorCam", "Timelapse frame was skipped", error)
            }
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

/** One RGB pixel per Bayer quad, rotated upright. Used for timelapse frames. */
internal fun binnedFrameBitmap(
    samples: ShortArray,
    width: Int,
    height: Int,
    colorFilter: String?,
    orientationDegrees: Int,
    blackLevel: Float = 0f,
    dark: FloatArray? = null,
    levelScale: Float = 1f,
): Bitmap? {
    if (width < 2 || height < 2 || samples.size < width * height) return null
    val pattern = colorFilter ?: "RGGB"
    val previewWidth = width / 2
    val previewHeight = height / 2
    if (previewWidth < 2 || previewHeight < 2) return null
    val sample = FloatArray(3)
    val phase = intArrayOf(
        bayerChannel(0, 0, pattern),
        bayerChannel(1, 0, pattern),
        bayerChannel(0, 1, pattern),
        bayerChannel(1, 1, pattern),
    )
    val master = if (dark != null && dark.size >= width * height) dark else null
    val grade = timelapseSampleGrade(samples, blackLevel, previewWidth, previewHeight, sample, phase, master, levelScale)
    val tone = toneTable(grade)
    val pixels = IntArray(previewWidth * previewHeight)
    var index = 0
    val blueFirst = pattern == "BGGR"
    val fastQuad = pattern == "RGGB" || pattern == "BGGR"
    for (oy in 0 until previewHeight) {
        val row = oy * 2 * width
        val nextRow = row + width
        var x = 0
        while (x < previewWidth * 2) {
            val red: Float
            val green: Float
            val blue: Float
            if (fastQuad) {
                val i0 = row + x
                val i1 = nextRow + x
                val b0 = if (master != null) master[i0] else blackLevel
                val b1 = if (master != null) master[i0 + 1] else blackLevel
                val b2 = if (master != null) master[i1] else blackLevel
                val b3 = if (master != null) master[i1 + 1] else blackLevel
                val s0 = ((samples[i0].toInt() and 0xFFFF) - b0).coerceAtLeast(0f) * levelScale
                val s1 = ((samples[i0 + 1].toInt() and 0xFFFF) - b1).coerceAtLeast(0f) * levelScale
                val s2 = ((samples[i1].toInt() and 0xFFFF) - b2).coerceAtLeast(0f) * levelScale
                val s3 = ((samples[i1 + 1].toInt() and 0xFFFF) - b3).coerceAtLeast(0f) * levelScale
                green = if (s1 > s2 * 3f && s1 > s2 + 48f) s2 else if (s2 > s1 * 3f && s2 > s1 + 48f) s1 else (s1 + s2) * 0.5f
                val rawRed = if (blueFirst) s3 else s0
                val rawBlue = if (blueFirst) s0 else s3
                red = if (rawRed > green * 3f && rawRed > green + 48f) green else rawRed
                blue = if (rawBlue > green * 3f && rawBlue > green + 48f) green else rawBlue
            } else {
                binnedLinear(samples, row, nextRow, x, blackLevel, sample, phase, master, levelScale)
                red = sample[0]
                green = sample[1]
                blue = sample[2]
            }
            val luma = 0.25f * red + 0.5f * green + 0.25f * blue
            val curve = tone[luma.toInt().coerceIn(0, tone.lastIndex)]
            val scale = if (luma <= 1f || curve <= 0f) 0f else curve / luma * 255f
            val rv = (red * scale).toInt().coerceIn(0, 255)
            val gv = (green * scale).toInt().coerceIn(0, 255)
            val bv = (blue * scale).toInt().coerceIn(0, 255)
            pixels[index] = (0xFF shl 24) or (rv shl 16) or (gv shl 8) or bv
            index += 1
            x += 2
        }
    }
    smoothTimelapseChroma(pixels, previewWidth, previewHeight)
    var bitmap = Bitmap.createBitmap(pixels, previewWidth, previewHeight, Bitmap.Config.ARGB_8888)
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
    val evenWidth = bitmap.width - bitmap.width % 2
    val evenHeight = bitmap.height - bitmap.height % 2
    if (evenWidth >= 2 && evenHeight >= 2 && (evenWidth != bitmap.width || evenHeight != bitmap.height)) {
        val even = Bitmap.createBitmap(bitmap, 0, 0, evenWidth, evenHeight)
        bitmap.recycle()
        bitmap = even
    }
    return bitmap
}

private fun timelapseSampleGrade(
    samples: ShortArray,
    blackLevel: Float,
    previewWidth: Int,
    previewHeight: Int,
    sample: FloatArray,
    phase: IntArray,
    dark: FloatArray?,
    levelScale: Float,
): SkyGrade {
    val cap = 2048
    val red = FloatArray(cap)
    val green = FloatArray(cap)
    val blue = FloatArray(cap)
    var count = 0
    var oy = 0
    val stride = previewWidth * 2
    while (oy < previewHeight && count < cap) {
        val y = oy * 2
        val row = y * stride
        val nextRow = (y + 1) * stride
        var ox = 0
        while (ox < previewWidth && count < cap) {
            binnedLinear(samples, row, nextRow, ox * 2, blackLevel, sample, phase, dark, levelScale)
            red[count] = sample[0]
            green[count] = sample[1]
            blue[count] = sample[2]
            count += 1
            ox += 8
        }
        oy += 8
    }
    return skyGrade(red, green, blue, count)
}

/** asinh tone for luma 0..1023. Built once per frame so the pixel loop does not call asinh. */
private fun toneTable(grade: SkyGrade): FloatArray {
    val table = FloatArray(1024)
    val span = grade.white - grade.black
    if (span < 1f) return table
    val curve = 2.2
    val normal = kotlin.math.asinh(curve)
    for (index in table.indices) {
        val x = (index - grade.black) / span
        table[index] = if (x <= 0f) 0f else (kotlin.math.asinh(x * curve) / normal).toFloat().coerceIn(0f, 1f)
    }
    return table
}

/** Raw sample minus the master dark when one matches, otherwise minus the sensor black level. */
private fun darkSubtracted(samples: ShortArray, index: Int, blackLevel: Float, dark: FloatArray?, levelScale: Float): Float {
    val raw = samples[index].toInt() and 0xFFFF
    val bias = if (dark != null) dark[index] else blackLevel
    return (raw - bias).coerceAtLeast(0f) * levelScale
}

/** Red, green, blue after black subtraction. A hot green sample in the quad is dropped. */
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
    var red = 0f
    var blue = 0f
    var green0 = -1f
    var green1 = -1f
    val s0 = darkSubtracted(samples, row + x, blackLevel, dark, levelScale)
    val s1 = darkSubtracted(samples, row + x + 1, blackLevel, dark, levelScale)
    val s2 = darkSubtracted(samples, nextRow + x, blackLevel, dark, levelScale)
    val s3 = darkSubtracted(samples, nextRow + x + 1, blackLevel, dark, levelScale)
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
    out[0] = red
    out[1] = green
    out[2] = blue
}

/** Averages red and blue with their horizontal neighbors and puts the original brightness back. */
private fun smoothTimelapseChroma(pixels: IntArray, width: Int, height: Int) {
    if (width < 3) return
    for (y in 0 until height) {
        val row = y * width
        var previous = pixels[row]
        for (x in 1 until width - 1) {
            val index = row + x
            val here = pixels[index]
            val right = pixels[index + 1]
            val left = previous
            previous = here
            val red = ((left shr 16 and 0xFF) + (here shr 16 and 0xFF) * 2 + (right shr 16 and 0xFF)) / 4
            val green = here shr 8 and 0xFF
            val blue = ((left and 0xFF) + (here and 0xFF) * 2 + (right and 0xFF)) / 4
            val luma = (here shr 16 and 0xFF) * 0.25f + green * 0.5f + (here and 0xFF) * 0.25f
            val mixed = red * 0.25f + green * 0.5f + blue * 0.25f
            val scale = if (mixed > 1f) luma / mixed else 1f
            val rv = (red * scale).toInt().coerceIn(0, 255)
            val gv = (green * scale).toInt().coerceIn(0, 255)
            val bv = (blue * scale).toInt().coerceIn(0, 255)
            pixels[index] = (0xFF shl 24) or (rv shl 16) or (gv shl 8) or bv
        }
    }
}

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
    if (width < 2 || height < 2 || mean.size < width * height) return
    val pattern = colorFilter ?: "RGGB"
    // Thresholds below are tuned for 10-bit data. Wider sensors are brought to that range first.
    val source = if (levelScale == 1f) mean else FloatArray(width * height) { mean[it] * levelScale }
    val grade = previewSky(source, width, height, pattern)
    val turn = ((orientationDegrees % 360) + 360) % 360
    val quarter = turn == 90 || turn == 270
    val outWidth = if (quarter) height else width
    val outHeight = if (quarter) width else height
    val bitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
    val rowPixels = IntArray(outWidth)
    try {
        for (outY in 0 until outHeight) {
            for (outX in 0 until outWidth) {
                val x: Int
                val y: Int
                when (turn) {
                    90 -> {
                        x = outY
                        y = height - 1 - outX
                    }
                    180 -> {
                        x = width - 1 - outX
                        y = height - 1 - outY
                    }
                    270 -> {
                        x = width - 1 - outY
                        y = outX
                    }
                    else -> {
                        x = outX
                        y = outY
                    }
                }
                rowPixels[outX] = previewColor(source, width, height, pattern, x, y, grade)
            }
            smoothPreviewChroma(rowPixels)
            bitmap.setPixels(rowPixels, 0, outWidth, 0, outY, outWidth, 1)
        }
        store.writeAtomically(file) { output ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, output)
        }
    } finally {
        bitmap.recycle()
    }
}

private fun previewColor(
    mean: FloatArray,
    width: Int,
    height: Int,
    pattern: String,
    x: Int,
    y: Int,
    grade: SkyGrade,
): Int {
    val row = y * width
    val left = mean[row + if (x > 0) x - 1 else x]
    val right = mean[row + if (x + 1 < width) x + 1 else x]
    val up = mean[(if (y > 0) y - 1 else y) * width + x]
    val down = mean[(if (y + 1 < height) y + 1 else y) * width + x]
    val upLeft = mean[(if (y > 0) y - 1 else y) * width + if (x > 0) x - 1 else x]
    val upRight = mean[(if (y > 0) y - 1 else y) * width + if (x + 1 < width) x + 1 else x]
    val downLeft = mean[(if (y + 1 < height) y + 1 else y) * width + if (x > 0) x - 1 else x]
    val downRight = mean[(if (y + 1 < height) y + 1 else y) * width + if (x + 1 < width) x + 1 else x]
    val cross = (left + right + up + down) / 4f
    val diagonal = (upLeft + upRight + downLeft + downRight) / 4f
    val raw = mean[row + x]
    val neighborhood = (cross + diagonal) * 0.5f
    val here = if (raw > neighborhood * 3f && raw > neighborhood + 48f) neighborhood else raw
    val red: Float
    val green: Float
    val blue: Float
    when (bayerChannel(x, y, pattern)) {
        0 -> {
            red = here
            green = cross
            blue = diagonal
        }
        2 -> {
            blue = here
            green = cross
            red = diagonal
        }
        else -> {
            green = here
            val neighborX = if (x + 1 < width) x + 1 else x - 1
            if (bayerChannel(neighborX, y, pattern) == 0) {
                red = (left + right) / 2f
                blue = (up + down) / 2f
            } else {
                blue = (left + right) / 2f
                red = (up + down) / 2f
            }
        }
    }
    val scaledRed = red * grade.gainR
    val scaledGreen = green * grade.gainG
    val scaledBlue = blue * grade.gainB
    val luma = 0.25f * scaledRed + 0.5f * scaledGreen + 0.25f * scaledBlue
    val tone = timelapseTone(luma, grade)
    val rv = gradedChannel(scaledRed, luma, tone)
    val gv = gradedChannel(scaledGreen, luma, tone)
    val bv = gradedChannel(scaledBlue, luma, tone)
    return (0xFF shl 24) or (rv shl 16) or (gv shl 8) or bv
}

/** One sky curve for the whole frame, so channel noise is not stretched into a white rainbow. */
private fun previewSky(mean: FloatArray, width: Int, height: Int, pattern: String): SkyGrade {
    val cap = 2048
    val red = FloatArray(cap)
    val green = FloatArray(cap)
    val blue = FloatArray(cap)
    var count = 0
    var y = 0
    while (y + 1 < height && count < cap) {
        val row = y * width
        val next = (y + 1) * width
        var x = 0
        while (x + 1 < width && count < cap) {
            var r = 0f
            var g = 0f
            var b = 0f
            fun take(sample: Float, channel: Int) {
                when (channel) {
                    0 -> r = sample
                    2 -> b = sample
                    else -> g = if (g == 0f) sample else (g + sample) * 0.5f
                }
            }
            take(mean[row + x], bayerChannel(x, y, pattern))
            take(mean[row + x + 1], bayerChannel(x + 1, y, pattern))
            take(mean[next + x], bayerChannel(x, y + 1, pattern))
            take(mean[next + x + 1], bayerChannel(x + 1, y + 1, pattern))
            red[count] = r
            green[count] = g
            blue[count] = b
            count += 1
            x += 32
        }
        y += 32
    }
    return astroPreviewGrade(red, green, blue, count)
}

private fun smoothPreviewChroma(pixels: IntArray) {
    if (pixels.size < 3) return
    var previous = pixels[0]
    for (x in 1 until pixels.size - 1) {
        val here = pixels[x]
        val right = pixels[x + 1]
        val left = previous
        previous = here
        val red = ((left shr 16 and 0xFF) + (here shr 16 and 0xFF) * 2 + (right shr 16 and 0xFF)) / 4
        val green = here shr 8 and 0xFF
        val blue = ((left and 0xFF) + (here and 0xFF) * 2 + (right and 0xFF)) / 4
        val luma = (here shr 16 and 0xFF) * 0.25f + green * 0.5f + (here and 0xFF) * 0.25f
        val mixed = red * 0.25f + green * 0.5f + blue * 0.25f
        val scale = if (mixed > 1f) luma / mixed else 1f
        val rv = (red * scale).toInt().coerceIn(0, 255)
        val gv = (green * scale).toInt().coerceIn(0, 255)
        val bv = (blue * scale).toInt().coerceIn(0, 255)
        pixels[x] = (0xFF shl 24) or (rv shl 16) or (gv shl 8) or bv
    }
}

/** Maps a sensor's white level onto the 10-bit range (Pixel 6a: 1023) that the grading thresholds were tuned for. */
fun levelScaleFor(whiteLevel: Int?): Float =
    if (whiteLevel == null || whiteLevel <= 1023) 1f else 1023f / whiteLevel
