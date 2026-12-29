package com.meteorcam.camera.benchmark

import android.content.Context
import com.meteorcam.camera.stack.GradedFrame
import com.meteorcam.camera.stack.TimelapseEncoder
import com.meteorcam.camera.stack.TimelapseWorkspace
import com.meteorcam.camera.stack.TimelapsePipeline
import com.meteorcam.camera.stack.binnedFramePixels
import com.meteorcam.camera.stack.levelScaleFor
import com.meteorcam.session.analysis.PHONE_THROUGHPUT_SCHEMA
import com.meteorcam.session.analysis.PathStages
import com.meteorcam.session.analysis.framePeriodNs
import com.meteorcam.session.analysis.longShutterPeriodNs
import com.meteorcam.session.analysis.meanRotateIntervalNs
import com.meteorcam.session.analysis.shutterFloorNs
import com.meteorcam.session.analysis.stackPeriodNs
import com.meteorcam.session.analysis.videoPeriodNs
import com.meteorcam.session.model.CameraCapability
import com.meteorcam.session.model.PhoneThroughput
import com.meteorcam.session.stack.AstroSmoothing
import com.meteorcam.session.stack.BENCHMARK_BLACK_LEVEL
import com.meteorcam.session.stack.DARK_FRAC_SCALE
import com.meteorcam.session.stack.RunningStack
import com.meteorcam.session.stack.Star
import com.meteorcam.session.stack.TemporalMean
import com.meteorcam.session.stack.benchmarkField
import com.meteorcam.session.stack.captureReservedBytes
import com.meteorcam.session.stack.safeBufferFrames
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

sealed class ProbeOutcome {
    data class Measured(val throughput: PhoneThroughput) : ProbeOutcome()
    data class Failed(val message: String) : ProbeOutcome()
}

/**
 * Times a short synthetic session the size of the selected RAW. Star find, stack, grade, and
 * encode run on their own threads at the same time, as they do in a live capture. Capture
 * itself is not opened. The whole pass is meant to finish in about 20 seconds.
 */
object PhoneProbe {
    private const val MAX_PAIRS = 5
    private const val MIN_PAIRS = 3
    private const val RUN_BUDGET_NS = 8_000_000_000L

    fun measure(
        context: Context,
        camera: CameraCapability,
        lastCaptureIntervalNs: Long?,
        onStatus: (String) -> Unit,
    ): ProbeOutcome {
        val raw = camera.selectedRaw
            ?: return ProbeOutcome.Failed("No RAW size is selected, so this phone was not timed.")
        val pixels = raw.width.toLong() * raw.height
        if (raw.width < 16 || raw.height < 16 || pixels > 60_000_000L) {
            return ProbeOutcome.Failed("The RAW size ${raw.width}×${raw.height} was not timed.")
        }
        val began = System.nanoTime()
        return try {
            val width = raw.width
            val height = raw.height
            onStatus("Building a sample frame…")
            val levelScale = levelScaleFor(camera.whiteLevel)
            val gain = Math.round(1f / levelScale).coerceIn(1, 16)
            val field = benchmarkField(width, height, gain)
            val darkLevel = (BENCHMARK_BLACK_LEVEL * gain * DARK_FRAC_SCALE).toInt().toShort()
            val dark = ShortArray(width * height).also { it.fill(darkLevel) }

            val stack = RunningStack(width, height, applyRotation = true, nearestTurn = true, refineStars = true)
            val rig = Rig(context, camera, field, dark, stack, levelScale)
            val timed: Run
            try {
                stack.prepare(dark)
                rig.start()
                onStatus("Timing star find, stack, and video together…")
                timed = rig.run()
            } finally {
                rig.stop()
            }
            onStatus("Timing the sky turn…")
            val rotateNs: Long
            val resampleNs: Long
            try {
                rotateNs = stack.measureMeanRotateNs()
                resampleNs = stack.measureFrameResampleNs(field, dark)
            } finally {
                stack.releaseWorkingBuffers()
                stack.releaseMean()
            }

            val every = meanRotateIntervalNs(width, height)
            val queue = safeBufferFrames(
                3,
                pixels * 2L,
                captureReservedBytes(width, height, stacking = true, dark = true, timelapse = true),
                Runtime.getRuntime().maxMemory(),
            )
            val fullStages = PathStages(median(timed.full), median(timed.add), median(timed.grade), median(timed.encode))
            val safeStages = fullStages.copy(detectNs = median(timed.safe))
            val fullNs = framePeriodNs(fullStages, rotateNs, every).coerceAtLeast(1L)
            val safeNs = framePeriodNs(safeStages, rotateNs, every).coerceAtLeast(1L)
            val longNs = longShutterPeriodNs(fullStages, resampleNs)
            // The per-frame resample from 1 s up costs both paths the same, so it informs the
            // pace warning and stays out of the choice between them.
            val fullMin = shutterFloorNs(fullStages, rotateNs, every, queue)
            // The light path does a subset of the same work, so it is never held to a higher floor.
            val safeMin = minOf(shutterFloorNs(safeStages, rotateNs, every, queue), fullMin)

            val notes = mutableListOf(
                "Processing was timed on a synthetic ${width}×$height night sky. Star find, stack, grade, and " +
                    "encode ran at the same time, as in a live capture. The capture ceiling is the sensor's advertised minimum frame time.",
            )
            if (!timed.locked) {
                notes += "Star alignment did not lock on the sample, so the stack rate is the rate without alignment."
            }
            if (!rig.encodeIncluded) {
                notes += "Video encode did not run. The timelapse rate is the grade only."
            }
            notes += if (rig.gpuGrade) {
                "The timelapse used the same GPU crisp grade as a live session."
            } else {
                "The GPU crisp grade was not available, so the timelapse used the CPU grade."
            }
            notes += "The full path needs a shutter of at least ${ms(fullMin)} ms. " +
                "The light path needs at least ${ms(safeMin)} ms."
            notes += "Star find ${ms(fullStages.detectNs)} ms full, ${ms(safeStages.detectNs)} ms light. " +
                "Stack ${ms(fullStages.addNs)} ms. Grade ${ms(fullStages.gradeNs)} ms. Encode ${ms(fullStages.encodeNs)} ms."
            if (rotateNs > 0L) {
                notes += "Under 1 s the mean is rotated about every ${every / 1_000_000_000L} s, and one rotate took ${ms(rotateNs)} ms."
            }
            if (longNs > 0L) {
                notes += "From 1 s up every frame is resampled, and a frame takes about ${ms(longNs)} ms."
            }
            if (raw.stallDurationNs > 0L) {
                notes += "This sensor advertises a stall of ${ms(raw.stallDurationNs)} ms after a frame."
            }
            android.util.Log.i(
                "MeteorCam",
                "benchmark ready in ${ms(System.nanoTime() - began)} ms full=${ms(fullNs)} safe=${ms(safeNs)} " +
                    "minFull=${ms(fullMin)} minSafe=${ms(safeMin)} rotate=${ms(rotateNs)} resample=${ms(resampleNs)} " +
                    "full=${timed.full.map(::ms)} safe=${timed.safe.map(::ms)} add=${timed.add.map(::ms)} grade=${timed.grade.map(::ms)}",
            )
            ProbeOutcome.Measured(
                PhoneThroughput(
                    schemaVersion = PHONE_THROUGHPUT_SCHEMA,
                    measuredAtEpochMs = System.currentTimeMillis(),
                    cameraId = camera.cameraId,
                    rawWidth = width,
                    rawHeight = height,
                    stackFrameNs = fullStages.addNs,
                    alignFrameNs = if (timed.locked) stackPeriodNs(fullStages, rotateNs, every) else 0L,
                    timelapseFrameNs = videoPeriodNs(fullStages),
                    encodeIncluded = rig.encodeIncluded,
                    minFrameDurationNs = raw.minFrameDurationNs,
                    stallDurationNs = raw.stallDurationNs,
                    lastCaptureIntervalNs = lastCaptureIntervalNs?.takeIf { it > 0L },
                    notes = notes,
                    fullFrameNs = fullNs,
                    safeFrameNs = minOf(safeNs, fullNs),
                    minFullShutterNs = fullMin,
                    minSafeShutterNs = safeMin,
                    longFrameNs = longNs,
                    meanRotateNs = rotateNs,
                    fullDetectNs = fullStages.detectNs,
                    safeDetectNs = safeStages.detectNs,
                    gradeNs = fullStages.gradeNs,
                    encodeNs = fullStages.encodeNs,
                ),
            )
        } catch (_: OutOfMemoryError) {
            ProbeOutcome.Failed("This frame did not fit in memory, so the benchmark stopped.")
        } catch (error: Exception) {
            ProbeOutcome.Failed(error.message ?: "The benchmark failed.")
        }
    }

    private fun ms(nanos: Long) = nanos / 1_000_000L

    private class Run(
        val full: List<Long>,
        val safe: List<Long>,
        val add: List<Long>,
        val grade: List<Long>,
        val encode: List<Long>,
        val locked: Boolean,
    )

    private fun median(values: List<Long>): Long {
        if (values.isEmpty()) return 0L
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
    }

    private class Samples {
        private val values = ArrayList<Long>()
        @Synchronized fun add(v: Long) { values += v }
        @Synchronized fun take(): List<Long> = ArrayList(values).also { values.clear() }
    }

    /** The live thread layout: one star-find thread, one stack thread, and the real video pipeline. */
    private class Rig(
        context: Context,
        camera: CameraCapability,
        private val field: ShortArray,
        private val dark: ShortArray,
        private val stack: RunningStack,
        levelScale: Float,
    ) {
        private val width = stack.width
        private val height = stack.height
        private val file = File(context.cacheDir, "meteorcam-pace.mp4").also { it.delete() }
        private val encoder = TimelapseEncoder(file)
        private val workspace = TimelapseWorkspace(width / 2, height / 2)
        private val smoothing = AstroSmoothing()
        private val temporal = TemporalMean(6)
        private val fullDetect = Samples()
        private val safeDetect = Samples()
        private val add = Samples()
        private val grade = Samples()
        private val encode = Samples()
        private val stackRoom = Semaphore(2)
        private val videoRoom = Semaphore(2)
        private val detectPool = Executors.newSingleThreadExecutor { Thread(it, "meteorcam-detect").apply { isDaemon = true } }
        private val stackQueue = LinkedBlockingQueue<Future<List<Star>>>()
        private val stopMark: Future<List<Star>> = java.util.concurrent.CompletableFuture.completedFuture(emptyList())
        @Volatile private var failure: Throwable? = null
        @Volatile var gpuGrade = false
            private set
        var encodeIncluded = false
            private set

        private val video = TimelapsePipeline(
            makeFrame = { samples ->
                val t = System.nanoTime()
                val out: GradedFrame? = try {
                    binnedFramePixels(
                        samples, width, height, camera.colorFilterArrangement,
                        camera.sensorOrientationDegrees ?: 90,
                        blackLevel = BENCHMARK_BLACK_LEVEL.toFloat(),
                        dark = dark, levelScale = levelScale,
                        smoothing = smoothing, temporal = temporal, crisp = true, workspace = workspace,
                    )
                } catch (error: Throwable) {
                    failure = error
                    null
                }
                grade.add(System.nanoTime() - t)
                gpuGrade = workspace.gpu?.available == true
                if (out == null) videoRoom.release()
                out
            },
            encodeFrame = { frame ->
                val t = System.nanoTime()
                encoder.add(frame)
                encode.add(System.nanoTime() - t)
                videoRoom.release()
            },
            onGradeStart = { workspace.gpu?.warm() },
        )

        private val stackThread = Thread({
            while (true) {
                val job = stackQueue.take()
                if (job === stopMark) break
                try {
                    val stars = job.get()
                    val t = System.nanoTime()
                    stack.add(field, dark, align = true, detectedStars = stars)
                    add.add(System.nanoTime() - t)
                } catch (error: Throwable) {
                    failure = error.cause ?: error
                } finally {
                    stackRoom.release()
                }
            }
        }, "meteorcam-stack").apply { isDaemon = true }

        fun start() {
            video.start()
            stackThread.start()
        }

        /**
         * Feeds frames to the stack and the video together. The full and light star finders take
         * turns, so both see the same heat and the same load from the other stages.
         */
        fun run(): Run {
            // The first frames pay for compiling and for opening the encoder.
            var anchor: List<Star> = emptyList()
            for (i in 0 until 2) {
                feed(i) {
                    val stars = stack.detectFrame(field, dark, refine = i == 0)
                    if (i == 0) anchor = stars
                    anchor
                }
            }
            drain(stackRoom)
            drain(videoRoom)
            check()
            val fullFound = anchor.size >= 3
            if (!fullFound) {
                anchor = stack.detectFrame(field, dark, refine = false)
                stack.add(field, dark, align = true, detectedStars = anchor)
            }
            listOf(add, grade, encode).forEach { it.take() }
            val began = System.nanoTime()
            var index = 2
            var pairs = 0
            while (pairs < MAX_PAIRS && (pairs < MIN_PAIRS || System.nanoTime() - began < RUN_BUDGET_NS)) {
                val order = if (pairs % 2 == 0) listOf(true, false) else listOf(false, true)
                for (refine in order) {
                    feed(index++) {
                        val t = System.nanoTime()
                        val stars = stack.detectFrame(field, dark, refine)
                        (if (refine) fullDetect else safeDetect).add(System.nanoTime() - t)
                        // One finder feeds the match, so the lock is not disturbed by switching.
                        if (refine == fullFound) stars else anchor
                    }
                }
                pairs += 1
            }
            drain(stackRoom)
            drain(videoRoom)
            check()
            return Run(fullDetect.take(), safeDetect.take(), add.take(), grade.take(), encode.take(),
                fullFound && stack.hasStarLock && stack.motionEvents == 0)
        }

        private fun feed(index: Int, find: () -> List<Star>) {
            take(stackRoom)
            take(videoRoom)
            check()
            video.offer(field, 1_000L)
            stackQueue.put(detectPool.submit<List<Star>> { drift(find(), index) })
        }

        /** Moves the found stars a little each frame, so matching and the shifted stack do live work. */
        private fun drift(stars: List<Star>, index: Int): List<Star> {
            if (index == 0) return stars
            val cx = width / 2f
            val cy = height / 2f
            // Stays under one pixel at the corner. The rotate itself is timed on its own.
            val angle = (0.6f / hypot(cx, cy)) * minOf(index, 12) / 12f
            val c = cos(angle)
            val s = sin(angle)
            return stars.map {
                val dx = it.x - cx
                val dy = it.y - cy
                Star(c * dx - s * dy + cx + 0.4f * index, s * dx + c * dy + cy + 0.2f * index, it.score)
            }
        }

        private fun take(room: Semaphore) {
            if (!room.tryAcquire(30, TimeUnit.SECONDS)) error("The benchmark stalled.")
        }

        private fun drain(room: Semaphore) {
            take(room)
            take(room)
            room.release(2)
        }

        private fun check() {
            failure?.let { throw it }
        }

        fun stop() {
            stackQueue.put(stopMark)
            if (stackThread.isAlive) stackThread.join(30_000L)
            detectPool.shutdownNow()
            val stopped = video.finish(30_000L)
            encodeIncluded = runCatching { encoder.finish() }.getOrDefault(false)
            if (stopped) workspace.release()
            file.delete()
        }
    }
}
