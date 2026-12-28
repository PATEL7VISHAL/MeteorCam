package com.meteorcam.camera.benchmark

import android.content.Context
import com.meteorcam.camera.stack.TimelapseEncoder
import com.meteorcam.camera.stack.TimelapseWorkspace
import com.meteorcam.camera.stack.binnedFramePixels
import com.meteorcam.session.model.CameraCapability
import com.meteorcam.session.model.PhoneThroughput
import com.meteorcam.session.stack.AstroSmoothing
import com.meteorcam.session.stack.RunningStack
import com.meteorcam.session.stack.TemporalMean
import com.meteorcam.session.stack.benchmarkField
import com.meteorcam.session.stack.blackLevelOf
import com.meteorcam.session.stack.packDark
import java.io.File

sealed class ProbeOutcome {
    data class Measured(val throughput: PhoneThroughput) : ProbeOutcome()
    data class Failed(val message: String) : ProbeOutcome()
}

/**
 * Times a short synthetic session the size of the selected RAW: dark subtract, star find,
 * alignment, stack, and timelapse grade. Capture itself is not opened. The whole pass is
 * meant to finish in well under 20 seconds.
 */
object PhoneProbe {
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
        return try {
            onStatus("Building a sample frame…")
            val field = benchmarkField(raw.width, raw.height)
            val dark = packDark(FloatArray(raw.width * raw.height) { 64f })
            onStatus("Timing the full capture path…")
            val full = timePath(
                context,
                field,
                dark,
                raw.width,
                raw.height,
                camera,
                refineStars = true,
                applyRotation = true,
                nearestTurn = true,
                crisp = true,
            )
            System.gc()
            onStatus("Timing the light capture path…")
            val safe = timePath(
                context,
                field,
                dark,
                raw.width,
                raw.height,
                camera,
                refineStars = false,
                applyRotation = true,
                nearestTurn = true,
                crisp = true,
            )
            val notes = mutableListOf(
                "Processing was timed on a synthetic ${raw.width}×${raw.height} session with a packed dark, " +
                    "star alignment, and the timelapse grade. The capture ceiling is the sensor's advertised minimum frame time.",
            )
            if (full.alignNs == 0L) {
                notes += "Star alignment did not lock on the sample, so the stack rate is the rate without alignment."
            }
            if (!full.encodeIncluded) {
                notes += "Video encode did not run. The timelapse rate is the grade only."
            }
            notes += if (full.gpuGrade) {
                "The full path used the same GPU crisp grade as a live session."
            } else {
                "The GPU crisp grade was not available, so the full path used the CPU grade."
            }
            notes += "The full path needs a shutter of at least ${full.minShutterNs / 1_000_000} ms. " +
                "The light path needs at least ${safe.minShutterNs / 1_000_000} ms."
            if (full.rotateNs > 0L) {
                notes += "One sky-turn rotate of the mean took ${full.rotateNs / 1_000_000} ms."
            }
            if (raw.stallDurationNs > 0L) {
                notes += "This sensor advertises a stall of ${raw.stallDurationNs / 1_000_000} ms after a frame."
            }
            ProbeOutcome.Measured(
                PhoneThroughput(
                    schemaVersion = 6,
                    measuredAtEpochMs = System.currentTimeMillis(),
                    cameraId = camera.cameraId,
                    rawWidth = raw.width,
                    rawHeight = raw.height,
                    stackFrameNs = full.stackNs,
                    alignFrameNs = full.alignNs,
                    timelapseFrameNs = full.videoNs,
                    encodeIncluded = full.encodeIncluded,
                    minFrameDurationNs = raw.minFrameDurationNs,
                    stallDurationNs = raw.stallDurationNs,
                    lastCaptureIntervalNs = lastCaptureIntervalNs?.takeIf { it > 0L },
                    notes = notes,
                    fullFrameNs = full.frameNs,
                    safeFrameNs = safe.frameNs,
                    minFullShutterNs = full.minShutterNs,
                    minSafeShutterNs = safe.minShutterNs,
                ),
            )
        } catch (_: OutOfMemoryError) {
            ProbeOutcome.Failed("This frame did not fit in memory, so the benchmark stopped.")
        } catch (error: Exception) {
            ProbeOutcome.Failed(error.message ?: "The benchmark failed.")
        }
    }

    private data class PathTiming(
        val stackNs: Long,
        val alignNs: Long,
        val videoNs: Long,
        val frameNs: Long,
        val minShutterNs: Long,
        val rotateNs: Long,
        val encodeIncluded: Boolean,
        val gpuGrade: Boolean,
    )

    private fun timePath(
        context: Context,
        field: ShortArray,
        dark: ShortArray,
        width: Int,
        height: Int,
        camera: CameraCapability,
        refineStars: Boolean,
        applyRotation: Boolean,
        nearestTurn: Boolean,
        crisp: Boolean,
    ): PathTiming {
        val stack = RunningStack(
            width,
            height,
            applyRotation = applyRotation,
            nearestTurn = nearestTurn,
            refineStars = refineStars,
        )
        stack.prepare(dark)
        val firstStars = stack.detectFrame(field, dark)
        stack.add(field, dark, align = true, detectedStars = firstStars)
        val alignSamples = LongArray(3)
        var locked = true
        repeat(3) { index ->
            val start = System.nanoTime()
            val stars = stack.detectFrame(field, dark)
            val added = stack.add(field, dark, align = true, detectedStars = stars)
            alignSamples[index] = System.nanoTime() - start
            if (!added.integrated) locked = false
        }
        val alignNs = if (locked) median(alignSamples) else 0L
        val rotateNs = if (nearestTurn) stack.measureMeanRotateNs() else 0L
        stack.releaseWorkingBuffers()

        val plain = RunningStack(width, height)
        plain.add(field, dark = null, align = false)
        val stackStart = System.nanoTime()
        plain.add(field, dark = null, align = false)
        val stackNs = System.nanoTime() - stackStart
        plain.releaseWorkingBuffers()

        val video = timeTimelapse(context, field, dark, width, height, camera, crisp)
        // Live capture waits for detect and stack, then grades. The benchmark uses that same order.
        val frameNs = alignNs + video.nanos
        // A shutter shorter than one mean rotate uses the light path. The light path floor stays on the frame time.
        val rotateFloor = if (refineStars && rotateNs > 0L) rotateNs else 0L
        val minShutterNs = maxOf((frameNs * 115L) / 100L, rotateFloor).coerceAtLeast(1L)
        return PathTiming(stackNs, alignNs, video.nanos, frameNs, minShutterNs, rotateNs, video.encodeIncluded, video.gpuGrade)
    }

    private data class VideoTiming(val nanos: Long, val encodeIncluded: Boolean, val gpuGrade: Boolean)

    private fun timeTimelapse(
        context: Context,
        field: ShortArray,
        dark: ShortArray,
        width: Int,
        height: Int,
        camera: CameraCapability,
        crisp: Boolean,
    ): VideoTiming {
        val black = blackLevelOf(camera.blackLevelPattern)
        val orientation = camera.sensorOrientationDegrees ?: 90
        val workspace = TimelapseWorkspace(width / 2, height / 2)
        val smoothing = AstroSmoothing()
        val temporal = TemporalMean(6)
        fun frame() = binnedFramePixels(
            field,
            width,
            height,
            camera.colorFilterArrangement,
            orientation,
            black,
            dark = dark,
            crisp = crisp,
            workspace = workspace,
            smoothing = smoothing,
            temporal = temporal,
        )
        return try {
            frame()
            val gpuGrade = workspace.gpu?.available == true
            val grade = LongArray(3)
            repeat(3) { index ->
                val start = System.nanoTime()
                frame()
                grade[index] = System.nanoTime() - start
            }
            val gradeNs = median(grade)
            if (!crisp) return VideoTiming(gradeNs, false, gpuGrade)
            val file = File(context.cacheDir, "meteorcam-pace.mp4")
            if (file.exists()) file.delete()
            val encoder = TimelapseEncoder(file)
            try {
                val warm = frame() ?: return VideoTiming(gradeNs, false, gpuGrade)
                encoder.add(warm)
                val encoded = LongArray(2)
                var encodedFrames = 0
                repeat(2) { index ->
                    val graded = frame() ?: return@repeat
                    val start = System.nanoTime()
                    encoder.add(graded)
                    encoded[index] = System.nanoTime() - start
                    encodedFrames += 1
                }
                val finished = encoder.finish()
                if (!finished || encodedFrames < 2) VideoTiming(gradeNs, false, gpuGrade)
                else VideoTiming(gradeNs + median(encoded), true, gpuGrade)
            } catch (_: Exception) {
                runCatching { encoder.finish() }
                VideoTiming(gradeNs, false, gpuGrade)
            } finally {
                if (file.exists()) file.delete()
            }
        } finally {
            workspace.release()
        }
    }

    private fun median(values: LongArray): Long {
        val sorted = values.copyOf()
        sorted.sort()
        return sorted[sorted.size / 2]
    }
}
