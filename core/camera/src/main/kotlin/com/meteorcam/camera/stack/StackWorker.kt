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
import com.meteorcam.session.stack.calmIsolatedBayerSpikes
import com.meteorcam.session.stack.darkSample
import com.meteorcam.session.stack.detectStarsOnMean
import com.meteorcam.session.stack.unalignedKeepFrames
import com.meteorcam.session.storage.MeteorStore
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

internal class StackWorker(
    val width: Int,
    val height: Int,
    capacity: Int,
    private var dark: ShortArray?,
    private val align: Boolean,
    maxUnalignedFrames: Int = unalignedKeepFrames(500_000_000L),
    applyRotation: Boolean = true,
    nearestTurn: Boolean = false,
    refineStars: Boolean = true,
    val integrating: Boolean = true,
    makeFrame: ((ShortArray) -> GradedFrame?)? = null,
    encodeFrame: ((GradedFrame) -> Unit)? = null,
    private var workspace: TimelapseWorkspace? = null,
) {
    private val buffer = RawFrameBuffer(capacity)
    private val stack = if (integrating) {
        RunningStack(width, height, maxUnalignedFrames, applyRotation, nearestTurn, refineStars)
    } else {
        null
    }
    private val closed = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val joined = AtomicBoolean(false)
    private val thread = Thread(::loop, "meteorcam-stack")
    private val detectPool = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "meteorcam-detect").apply { isDaemon = true }
    }
    private val detectJobs = java.util.IdentityHashMap<ShortArray, java.util.concurrent.Future<List<com.meteorcam.session.stack.Star>>>()
    private val freeSamples = ArrayDeque<ShortArray>()
    private val sampleRefs = java.util.IdentityHashMap<ShortArray, Int>()
    private val timelapse = if (makeFrame != null && encodeFrame != null) {
        TimelapsePipeline(
            makeFrame,
            encodeFrame,
            onConsumed = ::releaseSamples,
            // With no stack, the video queue is the only buffer, so it takes the chosen length.
            rawQueue = if (integrating) 2 else maxOf(2, buffer.capacity),
            onGradeStart = { this.workspace?.gpu?.warm() },
        )
    } else {
        null
    }
    val capacity: Int = buffer.capacity
    val gradesFrames: Boolean = timelapse != null
    val integrated: Int get() = stack?.integrated ?: 0
    var alignmentSkips: Int = 0
        private set
    var workerErrors: Int = 0
        private set
    val gradeFailures: Int get() = timelapse?.failedFrames ?: 0
    val timelapseDropped: Int get() = timelapse?.droppedFrames ?: 0
    val temporal: com.meteorcam.session.stack.TemporalMean? get() = workspace?.temporal

    fun start() {
        if (started.compareAndSet(false, true)) {
            stack?.prepare(dark)
            timelapse?.start()
            thread.start()
        }
    }

    fun depth(): Int = buffer.depth()

    /** Reuses a finished RAW copy. A new array is allocated only when the pool is empty. */
    @Synchronized
    fun obtainSamples(): ShortArray {
        val size = width * height
        while (freeSamples.isNotEmpty()) {
            val reused = freeSamples.removeFirst()
            if (reused.size == size) return reused
        }
        return ShortArray(size)
    }

    @Synchronized
    private fun retainSamples(samples: ShortArray, count: Int) {
        sampleRefs[samples] = (sampleRefs[samples] ?: 0) + count
    }

    @Synchronized
    private fun releaseSamples(samples: ShortArray) {
        val left = (sampleRefs[samples] ?: 1) - 1
        if (left <= 0) {
            sampleRefs.remove(samples)
            if (samples.size == width * height && freeSamples.size < 1) freeSamples.addLast(samples)
        } else {
            sampleRefs[samples] = left
        }
    }

    fun waitForRoom(waitMs: Long): Boolean = buffer.waitForRoom(waitMs)

    /** Keeps [samples] out of the pool while the caller hands them to the video and the stack. */
    fun holdSamples(samples: ShortArray) = retainSamples(samples, 1)

    /** Ends [holdSamples]. The copy returns to the pool once every path has read it. */
    fun doneWithSamples(samples: ShortArray) = releaseSamples(samples)

    fun offer(samples: ShortArray, waitMs: Long = 0L): Boolean {
        if (closed.get()) return false
        // The reference and the star find are in place before the stack thread can take the frame.
        retainSamples(samples, 1)
        val target = stack
        val job = if (align && target != null) {
            detectPool.submit<List<com.meteorcam.session.stack.Star>> {
                target.detectFrame(samples, dark)
            }.also { synchronized(detectJobs) { detectJobs[samples] = it } }
        } else {
            null
        }
        if (buffer.offer(samples, waitMs)) return true
        if (job != null) {
            synchronized(detectJobs) { detectJobs.remove(samples) }
            // Let a started scan finish before this copy can be reused.
            if (!job.cancel(false)) runCatching { job.get() }
        }
        releaseSamples(samples)
        return false
    }

    /** Hands the RAW copy to the video. A short wait covers one grade, and the stack queue stays separate. */
    fun offerTimelapse(samples: ShortArray): Boolean {
        val video = timelapse ?: return false
        retainSamples(samples, 1)
        if (video.offer(samples, if (integrating) 80L else 200L)) return true
        releaseSamples(samples)
        video.noteDropped()
        return false
    }

    fun finish(timeoutMs: Long = 60_000): RunningStack {
        closed.set(true)
        if (started.get() && joined.compareAndSet(false, true)) {
            thread.join(timeoutMs)
        }
        if (thread.isAlive) {
            workerErrors += 1
            android.util.Log.e("MeteorCam", "The stack thread did not stop in time")
            return stack ?: RunningStack(0, 0)
        }
        while (true) {
            val extra = buffer.poll(0) ?: break
            accept(extra)
        }
        if (timelapse != null && !timelapse.finish(timeoutMs)) {
            workerErrors += 1
            return stack ?: RunningStack(0, 0)
        }
        detectPool.shutdownNow()
        synchronized(detectJobs) { detectJobs.clear() }
        clearSamplePool()
        workspace?.release()
        // Drop the video planes first. The still preview needs that heap.
        workspace = null
        stack?.releaseWorkingBuffers()
        dark = null
        return stack ?: RunningStack(0, 0)
    }

    @Synchronized
    private fun clearSamplePool() {
        freeSamples.clear()
        sampleRefs.clear()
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
        val target = stack
        if (target != null) {
            val stars = synchronized(detectJobs) { detectJobs.remove(frame) }?.let { job ->
                try {
                    job.get()
                } catch (_: Throwable) {
                    null
                }
            }
            try {
                val result = target.add(frame, dark, align, stars)
                if (!result.integrated) alignmentSkips += 1
            } catch (error: Throwable) {
                workerErrors += 1
                android.util.Log.e("MeteorCam", "A frame was left out of the stack", error)
            }
        }
        releaseSamples(frame)
    }
}

internal fun copyRawSamples(
    image: Image,
    crop: com.meteorcam.session.stack.CropRect? = null,
    into: ShortArray? = null,
): ShortArray {
    if (crop != null) return copyCroppedRawSamples(image, crop, into)
    val width = image.width
    val height = image.height
    val plane = image.planes[0]
    val buffer = plane.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
    buffer.position(0)
    val samples = into?.takeIf { it.size == width * height } ?: ShortArray(width * height)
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

private fun copyCroppedRawSamples(
    image: Image,
    crop: com.meteorcam.session.stack.CropRect,
    into: ShortArray?,
): ShortArray {
    val plane = image.planes[0]
    val buffer = plane.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
    val samples = into?.takeIf { it.size == crop.width * crop.height } ?: ShortArray(crop.width * crop.height)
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

/** Graded sensor frame before the bitmap copy. The video path encodes these pixels directly. */
internal fun binnedFramePixels(
    samples: ShortArray,
    width: Int,
    height: Int,
    colorFilter: String?,
    orientationDegrees: Int,
    blackLevel: Float = 0f,
    dark: ShortArray? = null,
    levelScale: Float = 1f,
    smoothing: AstroSmoothing = AstroSmoothing(),
    temporal: com.meteorcam.session.stack.TemporalMean? = null,
    crisp: Boolean = false,
    workspace: TimelapseWorkspace? = null,
): GradedFrame? {
    if (width < 2 || height < 2 || samples.size < width * height) return null
    val pattern = colorFilter ?: "RGGB"
    val binWidth = width / 2
    val binHeight = height / 2
    if (binWidth < 2 || binHeight < 2) return null
    val phase = phaseOf(pattern)
    val master = if (dark != null && dark.size >= width * height) dark else null
    val reuse = workspace?.takeIf { it.binWidth == binWidth && it.binHeight == binHeight }
    val red = reuse?.red ?: FloatArray(binWidth * binHeight)
    val green = reuse?.green ?: FloatArray(binWidth * binHeight)
    val blue = reuse?.blue ?: FloatArray(binWidth * binHeight)
    val rggb = phase[0] == 0 && phase[1] == 1 && phase[2] == 1 && phase[3] == 2
    val scale = levelScale
    val redAt = phase.indexOf(0)
    val blueAt = phase.indexOf(2)
    val green0At = phase.indexOf(1)
    val green1At = phase.lastIndexOf(1)
    if (redAt >= 0 && blueAt >= 0 && green0At >= 0 && green1At != green0At) {
        fun offset(k: Int) = (k shr 1) * width + (k and 1)
        parallelRows(binHeight) { from, to ->
            com.meteorcam.session.stack.FrameLoops.binBayer(
                samples, master, blackLevel, scale, width,
                offset(redAt), offset(green0At), offset(green1At), offset(blueAt),
                red, green, blue, from, to,
            )
        }
    } else parallelRows(binHeight) { from, to ->
        for (oy in from until to) {
            val row = oy * 2 * width
            val nextRow = row + width
            var index = oy * binWidth
            for (ox in 0 until binWidth) {
                val x = ox * 2
                val i0 = row + x
                val i1 = i0 + 1
                val i2 = nextRow + x
                val i3 = i2 + 1
                val s0 = sample(samples, i0, blackLevel, master, scale)
                val s1 = sample(samples, i1, blackLevel, master, scale)
                val s2 = sample(samples, i2, blackLevel, master, scale)
                val s3 = sample(samples, i3, blackLevel, master, scale)
                val redV: Float
                val greenV: Float
                val blueV: Float
                if (rggb) {
                    redV = s0
                    blueV = s3
                    greenV = when {
                        s1 > s2 * 3f && s1 > s2 + 48f -> s2
                        s2 > s1 * 3f && s2 > s1 + 48f -> s1
                        else -> (s1 + s2) * 0.5f
                    }
                } else {
                    var r = 0f
                    var b = 0f
                    var g0 = -1f
                    var g1 = -1f
                    when (phase[0]) {
                        0 -> r = s0
                        2 -> b = s0
                        else -> g0 = s0
                    }
                    when (phase[1]) {
                        0 -> r = s1
                        2 -> b = s1
                        else -> if (g0 < 0f) g0 = s1 else g1 = s1
                    }
                    when (phase[2]) {
                        0 -> r = s2
                        2 -> b = s2
                        else -> if (g0 < 0f) g0 = s2 else g1 = s2
                    }
                    when (phase[3]) {
                        0 -> r = s3
                        2 -> b = s3
                        else -> if (g0 < 0f) g0 = s3 else g1 = s3
                    }
                    greenV = when {
                        g0 < 0f -> 0f
                        g1 < 0f -> g0
                        g0 > g1 * 3f && g0 > g1 + 48f -> g1
                        g1 > g0 * 3f && g1 > g0 + 48f -> g0
                        else -> (g0 + g1) * 0.5f
                    }
                    r = if (r > greenV * 3f && r > greenV + 48f) greenV else r
                    b = if (b > greenV * 3f && b > greenV + 48f) greenV else b
                    redV = r
                    blueV = b
                }
                red[index] = if (rggb && redV > greenV * 3f && redV > greenV + 48f) greenV else redV
                green[index] = greenV
                blue[index] = if (rggb && blueV > greenV * 3f && blueV > greenV + 48f) greenV else blueV
                index += 1
            }
        }
    }
    temporal?.blend(red, green, blue)
    val owned = reuse?.nextPixels() ?: IntArray(binWidth * binHeight)
    val gpuPixels = if (crisp) reuse?.gpu?.grade(red, green, blue, reuse.grade.luma, smoothing, owned, reuse.grade) else null
    if (gpuPixels == null) {
        val pixels = astroGrade(red, green, blue, binWidth, binHeight, smoothing, crisp, reuse?.grade)
        if (pixels !== owned) System.arraycopy(pixels, 0, owned, 0, binWidth * binHeight)
    }
    return GradedFrame(owned, binWidth, binHeight, orientationDegrees)
}

internal class GradedFrame(
    val pixels: IntArray,
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
) {
    fun uprightSize(): Pair<Int, Int> {
        val turn = ((rotationDegrees % 360) + 360) % 360
        val outWidth = if (turn == 90 || turn == 270) height else width
        val outHeight = if (turn == 90 || turn == 270) width else height
        return (outWidth - outWidth % 2) to (outHeight - outHeight % 2)
    }

    fun toBitmap(): Bitmap {
        val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        return upright(bitmap, rotationDegrees, evenSize = true)
    }
}

/** Buffers reused by every timelapse frame of one run. The still preview keeps [gpu] off. */
internal class TimelapseWorkspace(
    val binWidth: Int,
    val binHeight: Int,
    gpu: Boolean = true,
    // Must cover every frame [TimelapsePipeline] can hold: encoding, queued, and being graded.
    pixelSlots: Int = 3,
) {
    val red = FloatArray(binWidth * binHeight)
    val green = FloatArray(binWidth * binHeight)
    val blue = FloatArray(binWidth * binHeight)
    val grade = com.meteorcam.session.stack.AstroGradeWorkspace(binWidth, binHeight)
    val gpu = if (gpu) GpuCrispGrade(binWidth, binHeight) else null
    private val pixelRing = Array(pixelSlots.coerceAtLeast(0)) { IntArray(binWidth * binHeight) }
    private var pixelSlot = 0
    var temporal: com.meteorcam.session.stack.TemporalMean? = null

    fun nextPixels(): IntArray {
        if (pixelRing.isEmpty()) return IntArray(binWidth * binHeight)
        val out = pixelRing[pixelSlot]
        pixelSlot = (pixelSlot + 1) % pixelRing.size
        return out
    }

    fun release() {
        gpu?.release()
        temporal?.release()
    }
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

private fun sample(samples: ShortArray, index: Int, blackLevel: Float, dark: ShortArray?, levelScale: Float): Float {
    val raw = samples[index].toInt() and 0xFFFF
    val bias = if (dark != null) darkSample(dark, index) else blackLevel
    val value = raw - bias
    return if (value <= 0f) 0f else value * levelScale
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
 * Stack preview. The still is graded at the sensor size so stars stay sharp.
 * If that does not fit in the heap, the mean is binned 2x2 and scaled back.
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
    crisp: Boolean = false,
    blackLevel: Float = 0f,
    darkSubtracted: Boolean = true,
    fullResolution: Boolean = true,
    releaseMean: (() -> Unit)? = null,
    colorMatrix: List<Int> = emptyList(),
    forwardMatrix: List<Int> = emptyList(),
) {
    if (width < 4 || height < 4 || mean.size < width * height) return
    val bias = if (darkSubtracted) 0f else blackLevel
    if (fullResolution) {
        try {
            writeGradedPreview(
                store, file, mean, width, height, colorFilter, orientationDegrees, levelScale, crisp, bias,
                bin = false, releaseMean = releaseMean, colorMatrix = colorMatrix, forwardMatrix = forwardMatrix,
            )
            return
        } catch (_: OutOfMemoryError) {
            System.gc()
        }
    }
    val source = if (mean.size >= width * height) {
        mean
    } else {
        store.readFloatFile(file.resolveSibling("stack.f32"), width * height) ?: return
    }
    writeGradedPreview(
        store, file, source, width, height, colorFilter, orientationDegrees, levelScale, crisp, bias,
        bin = true, releaseMean = if (source === mean) releaseMean else null,
        colorMatrix = colorMatrix, forwardMatrix = forwardMatrix,
    )
}

private fun writeGradedPreview(
    store: MeteorStore,
    file: java.nio.file.Path,
    mean: FloatArray,
    width: Int,
    height: Int,
    colorFilter: String?,
    orientationDegrees: Int,
    levelScale: Float,
    crisp: Boolean,
    bias: Float,
    bin: Boolean,
    releaseMean: (() -> Unit)? = null,
    colorMatrix: List<Int> = emptyList(),
    forwardMatrix: List<Int> = emptyList(),
) {
    val pattern = colorFilter ?: "RGGB"
    val outWidth = if (bin) width / 2 else width
    val outHeight = if (bin) height / 2 else height
    // The float stack is already on disk. Isolated Bayer spikes become colour dots after demosaic,
    // so the preview replaces them and leaves star cores alone.
    calmIsolatedBayerSpikes(mean, width, height, stars = detectStarsOnMean(mean, width, height))
    // Grade first, then drop the colour planes and the mean before the bitmap copy.
    // Holding all of those at once is what overflowed the 512 MB heap on a 12 MP still.
    val pixels: IntArray
    run {
        val red = FloatArray(outWidth * outHeight)
        val green = FloatArray(outWidth * outHeight)
        val blue = FloatArray(outWidth * outHeight)
        if (bin) {
            val phase = phaseOf(pattern)
            parallelRows(outHeight) { from, to ->
                val quad = FloatArray(3)
                for (oy in from until to) {
                    val row = oy * 2 * width
                    for (ox in 0 until outWidth) {
                        val i = row + ox * 2
                        quadRgb(
                            calibrated(mean[i], bias, levelScale),
                            calibrated(mean[i + 1], bias, levelScale),
                            calibrated(mean[i + width], bias, levelScale),
                            calibrated(mean[i + width + 1], bias, levelScale),
                            phase,
                            quad,
                        )
                        val index = oy * outWidth + ox
                        red[index] = quad[0]
                        green[index] = quad[1]
                        blue[index] = quad[2]
                    }
                }
            }
        } else {
            demosaic(mean, width, height, pattern, bias, levelScale, red, green, blue)
            tightenStarCores(red, green, blue, outWidth, outHeight)
        }
        // Still preview only. The live 0.5 s grade skips this so the queue keeps up.
        com.meteorcam.session.stack.applySensorColor(red, green, blue, colorMatrix, forwardMatrix)
        releaseMean?.invoke()
        val grade = com.meteorcam.session.stack.AstroGradeWorkspace(outWidth, outHeight)
        pixels = astroGrade(red, green, blue, outWidth, outHeight, crisp = crisp, workspace = grade)
        if (!crisp) com.meteorcam.session.stack.sharpenStarPixels(pixels, outWidth, outHeight)
    }
    var bitmap = upright(Bitmap.createBitmap(pixels, outWidth, outHeight, Bitmap.Config.ARGB_8888), orientationDegrees, evenSize = false)
    try {
        if (bin) {
            val scaled = Bitmap.createScaledBitmap(bitmap, bitmap.width * 2, bitmap.height * 2, true)
            if (scaled !== bitmap) {
                bitmap.recycle()
                bitmap = scaled
            }
        }
        store.writeAtomically(file) { output ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, output)
        }
    } finally {
        bitmap.recycle()
    }
}

private fun calibrated(value: Float, bias: Float, levelScale: Float): Float = (value - bias) * levelScale

private fun demosaic(
    mean: FloatArray,
    width: Int,
    height: Int,
    pattern: String,
    bias: Float,
    levelScale: Float,
    red: FloatArray,
    green: FloatArray,
    blue: FloatArray,
) {
    parallelRows(height) { from, to ->
        for (y in from until to) {
            for (x in 0 until width) {
                val i = y * width + x
                val channel = bayerChannel(x, y, pattern)
                val value = calibrated(mean[i], bias, levelScale)
                when (channel) {
                    0 -> {
                        red[i] = value
                        green[i] = greenAtRedOrBlue(mean, width, height, x, y, bias, levelScale)
                        blue[i] = oppositeAtRedOrBlue(mean, width, height, x, y, pattern, 2, bias, levelScale)
                    }
                    2 -> {
                        blue[i] = value
                        green[i] = greenAtRedOrBlue(mean, width, height, x, y, bias, levelScale)
                        red[i] = oppositeAtRedOrBlue(mean, width, height, x, y, pattern, 0, bias, levelScale)
                    }
                    else -> {
                        green[i] = value
                        red[i] = colorAtGreen(mean, width, height, x, y, pattern, 0, bias, levelScale)
                        blue[i] = colorAtGreen(mean, width, height, x, y, pattern, 2, bias, levelScale)
                    }
                }
            }
        }
    }
}

/** Green at a red or blue site, following the smaller gradient so a star core stays tight. */
private fun greenAtRedOrBlue(
    mean: FloatArray,
    width: Int,
    height: Int,
    x: Int,
    y: Int,
    bias: Float,
    levelScale: Float,
): Float {
    val center = sampleAt(mean, width, height, x, y, bias, levelScale)
    val left = sampleAt(mean, width, height, x - 1, y, bias, levelScale)
    val right = sampleAt(mean, width, height, x + 1, y, bias, levelScale)
    val up = sampleAt(mean, width, height, x, y - 1, bias, levelScale)
    val down = sampleAt(mean, width, height, x, y + 1, bias, levelScale)
    val left2 = sampleAt(mean, width, height, x - 2, y, bias, levelScale)
    val right2 = sampleAt(mean, width, height, x + 2, y, bias, levelScale)
    val up2 = sampleAt(mean, width, height, x, y - 2, bias, levelScale)
    val down2 = sampleAt(mean, width, height, x, y + 2, bias, levelScale)
    val gradH = kotlin.math.abs(left - right) + kotlin.math.abs(2f * center - left2 - right2)
    val gradV = kotlin.math.abs(up - down) + kotlin.math.abs(2f * center - up2 - down2)
    val horizontal = (left + right) * 0.5f + (2f * center - left2 - right2) * 0.25f
    val vertical = (up + down) * 0.5f + (2f * center - up2 - down2) * 0.25f
    return when {
        gradH < gradV -> horizontal
        gradV < gradH -> vertical
        else -> (horizontal + vertical) * 0.5f
    }
}

/** Red or blue at a green site, using the row or column that holds that colour. */
private fun colorAtGreen(
    mean: FloatArray,
    width: Int,
    height: Int,
    x: Int,
    y: Int,
    pattern: String,
    channel: Int,
    bias: Float,
    levelScale: Float,
): Float {
    val horizontalChannel = bayerChannel(x - 1, y, pattern)
    return if (horizontalChannel == channel) {
        val left = sampleAt(mean, width, height, x - 1, y, bias, levelScale)
        val right = sampleAt(mean, width, height, x + 1, y, bias, levelScale)
        val green = sampleAt(mean, width, height, x, y, bias, levelScale)
        val greenLeft = sampleAt(mean, width, height, x - 2, y, bias, levelScale)
        val greenRight = sampleAt(mean, width, height, x + 2, y, bias, levelScale)
        (left + right) * 0.5f + (2f * green - greenLeft - greenRight) * 0.25f
    } else {
        val up = sampleAt(mean, width, height, x, y - 1, bias, levelScale)
        val down = sampleAt(mean, width, height, x, y + 1, bias, levelScale)
        val green = sampleAt(mean, width, height, x, y, bias, levelScale)
        val greenUp = sampleAt(mean, width, height, x, y - 2, bias, levelScale)
        val greenDown = sampleAt(mean, width, height, x, y + 2, bias, levelScale)
        (up + down) * 0.5f + (2f * green - greenUp - greenDown) * 0.25f
    }
}

/** The opposite colour at a red or blue site, from the four diagonal neighbours. */
private fun oppositeAtRedOrBlue(
    mean: FloatArray,
    width: Int,
    height: Int,
    x: Int,
    y: Int,
    pattern: String,
    channel: Int,
    bias: Float,
    levelScale: Float,
): Float {
    var sum = 0f
    var count = 0
    for (dy in intArrayOf(-1, 1)) {
        for (dx in intArrayOf(-1, 1)) {
            val xx = x + dx
            val yy = y + dy
            if (xx !in 0 until width || yy !in 0 until height) continue
            if (bayerChannel(xx, yy, pattern) != channel) continue
            sum += sampleAt(mean, width, height, xx, yy, bias, levelScale)
            count += 1
        }
    }
    return if (count == 0) sampleAt(mean, width, height, x, y, bias, levelScale) else sum / count
}

private fun sampleAt(
    mean: FloatArray,
    width: Int,
    height: Int,
    x: Int,
    y: Int,
    bias: Float,
    levelScale: Float,
): Float {
    val xx = x.coerceIn(0, width - 1)
    val yy = y.coerceIn(0, height - 1)
    return calibrated(mean[yy * width + xx], bias, levelScale)
}

/** Pulls a compact star core back toward its peak after demosaic, and leaves empty sky alone. */
private fun tightenStarCores(
    red: FloatArray,
    green: FloatArray,
    blue: FloatArray,
    width: Int,
    height: Int,
) {
    if (width < 3 || height < 3) return
    val luma = FloatArray(width * height)
    for (i in luma.indices) {
        luma[i] = 0.25f * red[i] + 0.5f * green[i] + 0.25f * blue[i]
    }
    parallelRows(height) { from, to ->
        for (y in from until to) {
            if (y == 0 || y == height - 1) continue
            val row = y * width
            for (x in 1 until width - 1) {
                val i = row + x
                val core = luma[i]
                if (core < luma[i - 1] || core < luma[i + 1] || core < luma[i - width] || core < luma[i + width]) continue
                var sum = 0f
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        sum += luma[(y + dy) * width + (x + dx)]
                    }
                }
                val blur = sum / 9f
                if (core < blur + 1.5f) continue
                val sharp = core + 0.28f * (core - blur)
                val scale = if (core > 1e-3f) sharp / core else 1f
                red[i] *= scale
                green[i] *= scale
                blue[i] *= scale
            }
        }
    }
}

/** Maps a sensor's white level onto the 10-bit range (1023) that the grading thresholds were tuned for. */
fun levelScaleFor(whiteLevel: Int?): Float =
    if (whiteLevel == null || whiteLevel <= 1023) 1f else 1023f / whiteLevel
