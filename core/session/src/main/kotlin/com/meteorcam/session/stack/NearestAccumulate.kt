package com.meteorcam.session.stack

/**
 * Nearest same-colour resample used by a short-shutter stack. Each frame is placed once, straight
 * into the first frame's orientation, so the mean itself is never resampled.
 *
 * Along one row the offset to the nearest same-colour sample stays constant for a long run of
 * pixels. Each run is folded in with the same tight loop as the plain shift.
 */
internal object NearestAccumulate {
    fun add(
        samples: ShortArray, dark: ShortArray?, skipBits: LongArray?, mean: FloatArray, count: ShortArray,
        width: Int, height: Int, fromY: Int, toY: Int, shiftX: Float, shiftY: Float, angle: Float,
    ) {
        val cx = (width - 1) * 0.5
        val cy = (height - 1) * 0.5
        val cosA = Math.cos(angle.toDouble())
        val sinA = Math.sin(angle.toDouble())
        // Change of the source offset per destination pixel along a row.
        val stepX = cosA - 1.0
        val stepY = sinA
        for (y in fromY until toY) {
            val dy = y - cy
            val baseX = cosA * -cx - sinA * dy + cx + shiftX
            val baseY = sinA * -cx + cosA * dy + cy + shiftY - y
            val row = y * width
            var x = 0
            while (x < width) {
                val ox = baseX + stepX * x
                val oy = baseY + stepY * x
                val dx = even(ox)
                val dyy = even(oy)
                val end = Math.min(width, Math.min(runEnd(x, ox - dx, stepX), runEnd(x, oy - dyy, stepY)))
                val sy = y + dyy
                if (sy >= 0 && sy < height) {
                    val from = Math.max(x, -dx)
                    val to = Math.min(end, width - dx)
                    if (from < to) {
                        FrameLoops.accumulateRun(
                            samples, dark, skipBits, mean, count,
                            row + from, row + to, sy * width + dx + from,
                        )
                    }
                }
                x = end
            }
        }
    }

    private fun even(offset: Double): Int = Math.floor(offset * 0.5 + 0.5).toInt() shl 1

    /** First column where the rounding error leaves [-1, 1). */
    private fun runEnd(x: Int, error: Double, step: Double): Int {
        val room = if (step > 0) (1.0 - error) / step
        else if (step < 0) (-1.0 - error) / step
        else return Int.MAX_VALUE
        if (room > 1e8) return Int.MAX_VALUE
        return x + Math.max(1, Math.ceil(room).toInt())
    }
}
