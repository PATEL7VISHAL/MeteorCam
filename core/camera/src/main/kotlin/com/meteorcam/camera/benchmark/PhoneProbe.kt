package com.meteorcam.camera.benchmark

import android.content.Context
import com.meteorcam.camera.stack.TimelapseEncoder
import com.meteorcam.camera.stack.binnedFrameBitmap
import com.meteorcam.session.model.CameraCapability
import com.meteorcam.session.model.PhoneThroughput
import com.meteorcam.session.stack.RunningStack
import com.meteorcam.session.stack.benchmarkField
import com.meteorcam.session.stack.blackLevelOf
import java.io.File

sealed class ProbeOutcome {
    data class Measured(val throughput: PhoneThroughput) : ProbeOutcome()
    data class Failed(val message: String) : ProbeOutcome()
}

/**
 * Times stack, star alignment, and timelapse grading on one synthetic frame the size of the
 * selected RAW. It does not open the camera. The capture ceiling comes from the advertised
 * minimum frame time.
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
            onStatus("Timing the stack…")
            val stackNs = timeStack(field, raw.width, raw.height)
            System.gc()
            onStatus("Timing star alignment…")
            val alignNs = timeAlign(field, raw.width, raw.height)
            System.gc()
            onStatus("Timing the timelapse…")
            val video = timeTimelapse(context, field, raw.width, raw.height, camera)
            val notes = mutableListOf(
                "Processing was timed on a synthetic ${raw.width}×${raw.height} frame. " +
                    "The capture ceiling is the sensor's advertised minimum frame time, not a live burst.",
            )
            if (alignNs == 0L) {
                notes += "Star alignment did not lock on the sample, so the stack rate is the rate without alignment."
            }
            if (!video.encodeIncluded) {
                notes += "Video encode did not run. The timelapse rate is the grade only."
            }
            if (raw.stallDurationNs > 0L) {
                notes += "This sensor advertises a stall of ${raw.stallDurationNs / 1_000_000} ms after a frame."
            }
            ProbeOutcome.Measured(
                PhoneThroughput(
                    measuredAtEpochMs = System.currentTimeMillis(),
                    cameraId = camera.cameraId,
                    rawWidth = raw.width,
                    rawHeight = raw.height,
                    stackFrameNs = stackNs,
                    alignFrameNs = alignNs,
                    timelapseFrameNs = video.nanos,
                    encodeIncluded = video.encodeIncluded,
                    minFrameDurationNs = raw.minFrameDurationNs,
                    stallDurationNs = raw.stallDurationNs,
                    lastCaptureIntervalNs = lastCaptureIntervalNs?.takeIf { it > 0L },
                    notes = notes,
                ),
            )
        } catch (_: OutOfMemoryError) {
            ProbeOutcome.Failed("This frame did not fit in memory, so the benchmark stopped.")
        } catch (error: Exception) {
            ProbeOutcome.Failed(error.message ?: "The benchmark failed.")
        }
    }

    private fun timeStack(field: ShortArray, width: Int, height: Int): Long {
        val stack = RunningStack(width, height)
        stack.add(field, dark = null, align = false)
        val samples = LongArray(3)
        repeat(3) { index ->
            val start = System.nanoTime()
            stack.add(field, dark = null, align = false)
            samples[index] = System.nanoTime() - start
        }
        return median(samples)
    }

    private fun timeAlign(field: ShortArray, width: Int, height: Int): Long {
        val stack = RunningStack(width, height)
        if (!stack.add(field, dark = null, align = true).integrated) return 0L
        val samples = LongArray(3)
        repeat(3) { index ->
            val start = System.nanoTime()
            val added = stack.add(field, dark = null, align = true)
            samples[index] = System.nanoTime() - start
            if (!added.integrated) return 0L
        }
        return median(samples)
    }

    private data class VideoTiming(val nanos: Long, val encodeIncluded: Boolean)

    private fun timeTimelapse(
        context: Context,
        field: ShortArray,
        width: Int,
        height: Int,
        camera: CameraCapability,
    ): VideoTiming {
        val black = blackLevelOf(camera.blackLevelPattern)
        val orientation = camera.sensorOrientationDegrees ?: 90
        fun frame() = binnedFrameBitmap(field, width, height, camera.colorFilterArrangement, orientation, black)
        val grade = LongArray(3)
        repeat(3) { index ->
            val start = System.nanoTime()
            val bitmap = frame()
            grade[index] = System.nanoTime() - start
            bitmap?.recycle()
        }
        val gradeNs = median(grade)
        val file = File(context.cacheDir, "meteorcam-pace.mp4")
        if (file.exists()) file.delete()
        val encoder = TimelapseEncoder(file)
        return try {
            val warm = frame() ?: return VideoTiming(gradeNs, false)
            encoder.add(warm)
            warm.recycle()
            val encoded = LongArray(2)
            var encodedFrames = 0
            repeat(2) { index ->
                val bitmap = frame() ?: return@repeat
                val start = System.nanoTime()
                encoder.add(bitmap)
                encoded[index] = System.nanoTime() - start
                encodedFrames += 1
                bitmap.recycle()
            }
            val finished = encoder.finish()
            if (!finished || encodedFrames < 2) VideoTiming(gradeNs, false)
            else VideoTiming(gradeNs + median(encoded), true)
        } catch (_: Exception) {
            runCatching { encoder.finish() }
            VideoTiming(gradeNs, false)
        } finally {
            if (file.exists()) file.delete()
        }
    }

    private fun median(values: LongArray): Long {
        val sorted = values.copyOf()
        sorted.sort()
        return sorted[sorted.size / 2]
    }
}
