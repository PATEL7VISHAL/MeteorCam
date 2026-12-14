package com.meteorcam.camera.capture

import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.os.Handler
import android.util.Log
import android.view.Surface
import com.meteorcam.session.capture.RawArrivalBoard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Keeps one manual RAW request repeating and hands each finished frame to the
 * capture coroutine. Camera callbacks only match and enqueue. They never copy
 * pixels, write files, or wait for the coroutine.
 */
internal class RepeatingRawPump(
    private val handler: Handler,
) {
    sealed class Arrival {
        class Frame(
            val image: Image,
            val result: TotalCaptureResult,
            val frameNumber: Long,
            val startedAtNs: Long,
            val imageAtNs: Long,
            val resultAtNs: Long,
            val startedWallMs: Long,
        ) : Arrival()

        class Failed(
            val reason: String,
            val frameNumber: Long,
            val timestampNs: Long,
            val startedWallMs: Long,
        ) : Arrival()
    }

    private val board = RawArrivalBoard()
    private val images = HashMap<Long, Image>()
    private val results = HashMap<Long, TotalCaptureResult>()
    private val queue = ArrayBlockingQueue<Arrival>(QUEUE_CAPACITY)
    private val overflow = AtomicInteger(0)
    private val expirePosted = AtomicBoolean(false)
    private var boundSession: CameraCaptureSession? = null
    private var rawSurface: Surface? = null

    @Volatile var live: Boolean = false
        private set

    val callback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureStarted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            timestamp: Long,
            frameNumber: Long,
        ) {
            if (!live || timestamp <= 0L) return
            dispatch(board.onStarted(timestamp, frameNumber, System.nanoTime(), System.currentTimeMillis()))
        }

        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            if (!live) return
            val sensorTs = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            val events = board.onResult(sensorTs, result.frameNumber, System.nanoTime())
            val keys = buildList {
                events.filter { it.frameNumber == result.frameNumber }.mapTo(this) { it.timestampNs }
                board.timestampFor(result.frameNumber)?.let { add(it) }
                add(sensorTs)
            }
            for (key in keys.distinct()) {
                if (key > 0 && (board.holds(key) || events.any { it.timestampNs == key })) {
                    results[key] = result
                }
            }
            dispatch(events)
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: CaptureFailure,
        ) {
            if (!live) return
            val reason = when (failure.reason) {
                CaptureFailure.REASON_FLUSHED -> "CAPTURE_FLUSHED"
                else -> "CAPTURE_FAILED"
            }
            dispatch(board.onFailed(failure.frameNumber, reason))
        }

        override fun onCaptureBufferLost(
            session: CameraCaptureSession,
            request: CaptureRequest,
            target: Surface,
            frameNumber: Long,
        ) {
            if (!live || target != rawSurface) return
            dispatch(board.onFailed(frameNumber, "RAW_BUFFER_LOST"))
        }
    }

    /** Called on the camera handler, from the RAW image listener. */
    fun onImage(image: Image) {
        if (!live) {
            image.close()
            return
        }
        val placed = board.onImage(image.timestamp, System.nanoTime())
        if (placed.reject) {
            image.close()
        } else {
            val previous = images.put(placed.timestampNs, image)
            if (previous != null && previous !== image) previous.close()
        }
        dispatch(placed.events)
    }

    suspend fun start(
        session: CameraCaptureSession,
        request: CaptureRequest,
        raw: Surface,
        attach: () -> Unit,
    ) {
        val done = CompletableDeferred<Unit>()
        handler.post {
            try {
                attach()
                boundSession = session
                rawSurface = raw
                live = true
                try {
                    session.stopRepeating()
                } catch (error: Exception) {
                    Log.w(TAG, "The viewfinder request was already stopped", error)
                }
                session.setRepeatingRequest(request, callback, handler)
                done.complete(Unit)
            } catch (error: Exception) {
                live = false
                if (done.isActive) done.completeExceptionally(error)
            }
        }
        try {
            withTimeout(3_000) { done.await() }
        } catch (error: TimeoutCancellationException) {
            live = false
            throw IllegalStateException("The camera thread did not start continuous RAW.")
        }
    }

    fun expire(maxHoldNs: Long) {
        if (!expirePosted.compareAndSet(false, true)) return
        handler.post {
            expirePosted.set(false)
            if (!live) return@post
            dispatch(board.expire(System.nanoTime(), maxHoldNs))
        }
    }

    fun poll(timeoutMs: Long): Arrival? = queue.poll(timeoutMs, TimeUnit.MILLISECONDS)

    fun drainOverflow(): Int = overflow.getAndSet(0)

    suspend fun finish(detach: () -> Unit) {
        val done = CompletableDeferred<Unit>()
        handler.post {
            live = false
            try {
                boundSession?.stopRepeating()
            } catch (error: Exception) {
                Log.w(TAG, "Stopping continuous RAW failed", error)
            }
            dispatch(board.abandon())
            images.values.forEach { runCatching { it.close() } }
            images.clear()
            results.clear()
            boundSession = null
            detach()
            done.complete(Unit)
        }
        try {
            withTimeout(2_000) { done.await() }
        } catch (_: TimeoutCancellationException) {
            detach()
            Log.w(TAG, "The camera thread did not finish the RAW stream")
        }
    }

    private fun dispatch(events: List<RawArrivalBoard.Event>) {
        for (event in events) {
            val image = images.remove(event.timestampNs)
            val result = results.remove(event.timestampNs)
            if (!event.report) {
                image?.close()
                continue
            }
            if (event.failure != null || image == null || result == null) {
                image?.close()
                offer(
                    Arrival.Failed(
                        reason = event.failure ?: "The RAW and its result were not both available.",
                        frameNumber = event.frameNumber,
                        timestampNs = event.timestampNs,
                        startedWallMs = event.startedWallMs,
                    ),
                )
                continue
            }
            val accepted = queue.offer(
                Arrival.Frame(
                    image = image,
                    result = result,
                    frameNumber = event.frameNumber,
                    startedAtNs = event.startedAtNs,
                    imageAtNs = event.imageAtNs,
                    resultAtNs = event.resultAtNs,
                    startedWallMs = event.startedWallMs,
                ),
            )
            if (!accepted) {
                image.close()
                overflow.incrementAndGet()
            }
        }
    }

    private fun offer(arrival: Arrival) {
        if (!queue.offer(arrival)) {
            if (arrival is Arrival.Frame) arrival.image.close()
            overflow.incrementAndGet()
        }
    }

    private companion object {
        const val TAG = "MeteorCam"
        const val QUEUE_CAPACITY = 3
    }
}
