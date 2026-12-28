package com.meteorcam.camera.stack

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Two-stage timelapse path: a grading thread turns RAW frames into pixels and an encoding thread feeds the video.
 * The stages overlap, so the rate is set by the slower stage instead of the sum of both.
 *
 * Each stage has one thread and one FIFO queue, so frames reach the video in capture order.
 * Queues are bounded and the producer only ever waits with a timeout, so nothing can block forever:
 * a full queue drops that frame from the timelapse and the stack and capture carry on.
 * [offer] and [finish] must be called from the same thread, one after the other.
 */
internal class TimelapsePipeline(
    private var makeFrame: ((ShortArray) -> GradedFrame?)?,
    private var encodeFrame: ((GradedFrame) -> Unit)?,
    private var onConsumed: (ShortArray) -> Unit = {},
    rawQueue: Int = 2,
    pixelQueue: Int = 2,
) {
    private val raw = ArrayBlockingQueue<ShortArray>(rawQueue)
    private val ready = ArrayBlockingQueue<GradedFrame>(pixelQueue)
    private val closing = AtomicBoolean(false)
    private val gradeDone = AtomicBoolean(false)
    private val dropped = AtomicInteger(0)
    private val failures = AtomicInteger(0)
    private val gradeThread = Thread(::gradeLoop, "meteorcam-grade")
    private val encodeThread = Thread(::encodeLoop, "meteorcam-encode")
    private var primed = false
    private var skyLock = -1f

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
        return accepted
    }

    fun noteDropped() {
        dropped.incrementAndGet()
    }

    /** Lets both stages drain what they already hold, then stops them. */
    fun finish(timeoutMs: Long = 60_000): Boolean {
        closing.set(true)
        val deadline = System.currentTimeMillis() + timeoutMs
        gradeThread.join(timeoutMs)
        encodeThread.join((deadline - System.currentTimeMillis()).coerceAtLeast(1_000L))
        if (gradeThread.isAlive || encodeThread.isAlive) {
            android.util.Log.e("MeteorCam", "The timelapse threads did not stop in time")
            return false
        }
        while (true) ready.poll() ?: break
        // Drop the grade closure so its full-size buffers can be collected before the stack preview is built.
        makeFrame = null
        encodeFrame = null
        onConsumed = {}
        return true
    }

    private fun gradeLoop() {
        try {
            while (true) {
                val frame = raw.poll(50, TimeUnit.MILLISECONDS)
                if (frame == null) {
                    if (closing.get() && raw.isEmpty()) break
                    continue
                }
                val graded = try {
                    makeFrame?.invoke(frame)
                } catch (error: Throwable) {
                    failures.incrementAndGet()
                    android.util.Log.e("MeteorCam", "Timelapse frame was skipped", error)
                    null
                } finally {
                    onConsumed(frame)
                } ?: continue
                // The first graded frame fills the rolling average and the colour estimate. Encoding it
                // made the clip start brighter than the frames that follow.
                if (!primed) {
                    primed = true
                    continue
                }
                // The encoder always keeps draining, so this wait ends. A long wait means it is stuck, and the frame is dropped.
                if (!ready.offer(graded, 30, TimeUnit.SECONDS)) {
                    dropped.incrementAndGet()
                }
            }
        } finally {
            gradeDone.set(true)
        }
    }

    private fun encodeLoop() {
        while (true) {
            val graded = ready.poll(50, TimeUnit.MILLISECONDS)
            if (graded == null) {
                if (gradeDone.get() && ready.isEmpty()) break
                continue
            }
            try {
                skyLock = com.meteorcam.session.stack.lockSkyLevel(graded.pixels, skyLock)
                encodeFrame?.invoke(graded)
            } catch (error: Throwable) {
                failures.incrementAndGet()
                android.util.Log.e("MeteorCam", "Timelapse frame could not be encoded", error)
            }
        }
    }
}
