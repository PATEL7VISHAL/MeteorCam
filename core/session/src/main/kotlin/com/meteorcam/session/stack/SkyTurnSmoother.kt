package com.meteorcam.session.stack

import kotlin.math.abs

/**
 * Steadies the sky turn measured on short exposures. The sky turns at a nearly constant rate,
 * while single measurements jitter or briefly fall back toward zero.
 *
 * A median slope over recent frames gives the rate, and the median of the latest few frames,
 * moved along that slope, gives the current turn. A real step, such as a bumped tripod, is
 * followed within a few frames, and a large jump is followed at once.
 * Values are in pixels of corner motion.
 */
internal class SkyTurnSmoother {
    private val times = IntArray(HISTORY)
    private val values = FloatArray(HISTORY)
    private val scratch = FloatArray(HISTORY * HISTORY / 2)
    private var size = 0
    private var slope = 0f
    private var level = 0f
    private var levelTime = 0
    private var pendingJump = false

    val ready: Boolean get() = size >= MIN_HISTORY

    fun reset() {
        size = 0
        slope = 0f
        pendingJump = false
    }

    /** Turn expected at frame [time] without a new measurement. */
    fun predict(time: Int): Float = level + slope * (time - levelTime)

    fun add(time: Int, measured: Float): Float {
        if (ready) {
            val off = abs(measured - predict(time))
            if (off > JUMP_PX) {
                // One wild value is ignored. A second one in a row is a real move.
                if (!pendingJump) {
                    pendingJump = true
                    return predict(time)
                }
                reset()
            } else {
                pendingJump = false
            }
        }
        if (size == HISTORY) {
            System.arraycopy(times, 1, times, 0, HISTORY - 1)
            System.arraycopy(values, 1, values, 0, HISTORY - 1)
            size -= 1
        }
        times[size] = time
        values[size] = measured
        size += 1
        if (!ready) {
            slope = 0f
            level = measured
            levelTime = time
            return measured
        }
        // Pair each frame with frames about half the history later.
        var n = 0
        val gap = size / 2
        for (i in 0 until size - gap) {
            for (j in i + gap until size step 3) {
                val dt = times[j] - times[i]
                if (dt > 0) scratch[n++] = (values[j] - values[i]) / dt
            }
        }
        slope = if (n > 0) median(n) else 0f
        n = 0
        for (i in size - RECENT until size) scratch[n++] = values[i] + slope * (time - times[i])
        level = median(n)
        levelTime = time
        return level
    }

    private fun median(n: Int): Float {
        java.util.Arrays.sort(scratch, 0, n)
        return if (n % 2 == 1) scratch[n / 2] else 0.5f * (scratch[n / 2 - 1] + scratch[n / 2])
    }

    private companion object {
        const val HISTORY = 40
        const val MIN_HISTORY = 9
        const val RECENT = 9
        const val JUMP_PX = 4f
    }
}
