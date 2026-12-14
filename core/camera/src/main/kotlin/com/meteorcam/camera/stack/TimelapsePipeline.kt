package com.meteorcam.camera.stack

import android.graphics.Bitmap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Two-stage timelapse path: a grading thread turns RAW frames into bitmaps and an encoding thread feeds the video.
 * The stages overlap, so the rate is set by the slower stage instead of the sum of both.
 *
 * Each stage has one thread and one FIFO queue, so frames reach the video in capture order.
 * Queues are bounded and the producer only ever waits with a timeout, so nothing can block forever:
 * a full queue drops that frame from the timelapse and the stack and capture carry on.
 * [offer] and [finish] must be called from the same thread, one after the other.
 */
internal class TimelapsePipeline(
    private val makeFrame: (ShortArray) -> Bitmap?,
    private val encodeFrame: (Bitmap) -> Unit,
    rawQueue: Int = 2,
    bitmapQueue: Int = 2,
) {
    private val raw = ArrayBlockingQueue<ShortArray>(rawQueue)
    private val ready = ArrayBlockingQueue<Bitmap>(bitmapQueue)
    private val closing = AtomicBoolean(false)
    private val gradeDone = AtomicBoolean(false)
    private val dropped = AtomicInteger(0)
    private val failures = AtomicInteger(0)
    private val gradeThread = Thread(::gradeLoop, "meteorcam-grade")
    private val encodeThread = Thread(::encodeLoop, "meteorcam-encode")

    val droppedFrames: Int get() = dropped.get()
    val failedFrames: Int get() = failures.get()

    fun start() {
        gradeThread.start()
        encodeThread.start()
    }

    /** Waits up to [waitMs] for room. Returns false when the frame was left out of the timelapse. */
    fun offer(frame: ShortArray, waitMs: Long): Boolean {
        if (closing.get()) return false
        val accepted = try {
            raw.offer(frame, waitMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!accepted) dropped.incrementAndGet()
        return accepted
    }

    /** Lets both stages drain what they already hold, then stops them. */
    fun finish(timeoutMs: Long = 60_000) {
        closing.set(true)
        val deadline = System.currentTimeMillis() + timeoutMs
        gradeThread.join(timeoutMs)
        encodeThread.join((deadline - System.currentTimeMillis()).coerceAtLeast(1_000L))
        // Anything a stuck stage never took is released so no bitmap is leaked.
        while (true) ready.poll()?.recycle() ?: break
    }

    private fun gradeLoop() {
        try {
            while (true) {
                val frame = raw.poll(50, TimeUnit.MILLISECONDS)
                if (frame == null) {
                    if (closing.get() && raw.isEmpty()) break
                    continue
                }
                val bitmap = try {
                    makeFrame(frame)
                } catch (error: Throwable) {
                    failures.incrementAndGet()
                    android.util.Log.e("MeteorCam", "Timelapse frame was skipped", error)
                    null
                } ?: continue
                // The encoder always keeps draining, so this wait ends. A long wait means it is stuck, and the frame is dropped.
                if (!ready.offer(bitmap, 30, TimeUnit.SECONDS)) {
                    bitmap.recycle()
                    dropped.incrementAndGet()
                }
            }
        } finally {
            gradeDone.set(true)
        }
    }

    private fun encodeLoop() {
        while (true) {
            val bitmap = ready.poll(50, TimeUnit.MILLISECONDS)
            if (bitmap == null) {
                if (gradeDone.get() && ready.isEmpty()) break
                continue
            }
            try {
                encodeFrame(bitmap)
            } catch (error: Throwable) {
                failures.incrementAndGet()
                android.util.Log.e("MeteorCam", "Timelapse frame could not be encoded", error)
                bitmap.recycle()
            }
        }
    }
}
