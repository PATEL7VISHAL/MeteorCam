package com.meteorcam.session.stack

/** Per-pixel loops of the star-wing compression. */
internal object WingLoops {
    private val DX = intArrayOf(-12, 12, 0, 0, -12, 12, -12, 12)
    private val DY = intArrayOf(0, 0, -12, 12, -12, -12, 12, 12)

    fun maxAcross(src: FloatArray, dst: FloatArray, width: Int, radius: Int, fromY: Int, toY: Int) {
        for (y in fromY until toY) {
            val row = y * width
            for (x in 0 until width) {
                var peak = src[row + x]
                val end = row + Math.min(width - 1, x + radius)
                for (i in row + Math.max(0, x - radius)..end) {
                    if (src[i] > peak) peak = src[i]
                }
                dst[row + x] = peak
            }
        }
    }

    fun maxDown(src: FloatArray, dst: FloatArray, width: Int, height: Int, radius: Int, fromY: Int, toY: Int) {
        for (y in fromY until toY) {
            val row = y * width
            System.arraycopy(src, row, dst, row, width)
            val end = Math.min(height - 1, y + radius)
            for (yy in Math.max(0, y - radius)..end) {
                val other = yy * width
                for (x in 0 until width) {
                    if (src[other + x] > dst[row + x]) dst[row + x] = src[other + x]
                }
            }
        }
    }

    /** Indices of luma values at or above [floor] in rows [fromY, toY), or null when there are more than [limit]. */
    fun bright(luma: FloatArray, width: Int, fromY: Int, toY: Int, floor: Float, limit: Int): IntArray? {
        var out = IntArray(64)
        var n = 0
        for (i in fromY * width until toY * width) {
            if (luma[i] >= floor) {
                if (n == limit) return null
                if (n == out.size) out = out.copyOf(n * 2)
                out[n++] = i
            }
        }
        return out.copyOf(n)
    }

    /**
     * Live compression around a few bright pixels. [bright] is sorted. Only the spans near them
     * are touched, and the result equals the full scan.
     */
    fun compressSparse(
        red: FloatArray, green: FloatArray, blue: FloatArray, luma: FloatArray, localMax: FloatArray, bright: IntArray,
        width: Int, height: Int, radius: Int, sky: Float, starFloor: Float, wingFloor: Float, keep: Float,
    ) {
        val n = bright.size
        if (n == 0) return
        val samples = FloatArray(8)
        val starCut = sky + Math.max(4f, sky * 0.20f)
        var y = Math.max(1, bright[0] / width - radius)
        val last = Math.min(height - 2, bright[n - 1] / width + radius)
        var lo = 0
        while (y <= last) {
            while (lo < n && bright[lo] / width < y - radius) lo++
            var hi = lo
            while (hi < n && bright[hi] / width <= y + radius) hi++
            if (hi == lo) {
                if (lo < n) y = Math.max(y, bright[lo] / width - radius - 1)
                y++
                continue
            }
            val row = y * width
            for (b in lo until hi) {
                val bx = bright[b] % width
                java.util.Arrays.fill(
                    localMax, row + Math.max(0, bx - radius), row + Math.min(width - 1, bx + radius) + 1,
                    Float.NEGATIVE_INFINITY,
                )
            }
            for (b in lo until hi) {
                val bx = bright[b] % width
                val v = luma[bright[b]]
                val x1 = Math.min(width - 1, bx + radius)
                for (x in Math.max(0, bx - radius)..x1) {
                    if (v > localMax[row + x]) localMax[row + x] = v
                }
            }
            for (b in lo until hi) {
                val bx = bright[b] % width
                val x1 = Math.min(width - 2, bx + radius)
                for (x in Math.max(1, bx - radius)..x1) {
                    val peak = localMax[row + x]
                    if (peak < starFloor) continue
                    localMax[row + x] = Float.NEGATIVE_INFINITY
                    compressOne(red, green, blue, luma, samples, width, height, x, y, peak, sky, starCut, wingFloor, keep)
                }
            }
            y++
        }
    }

    /** The live compression: only the faint skirt of each star is pulled toward the local sky. */
    fun compressLive(
        red: FloatArray, green: FloatArray, blue: FloatArray, luma: FloatArray, localMax: FloatArray,
        width: Int, height: Int, fromY: Int, toY: Int, sky: Float, starFloor: Float, wingFloor: Float, keep: Float,
    ) {
        val samples = FloatArray(8)
        val starCut = sky + Math.max(4f, sky * 0.20f)
        val end = Math.min(height - 1, toY)
        for (y in Math.max(1, fromY) until end) {
            val row = y * width
            for (x in 1 until width - 1) {
                val peak = localMax[row + x]
                if (peak < starFloor) continue
                compressOne(red, green, blue, luma, samples, width, height, x, y, peak, sky, starCut, wingFloor, keep)
            }
        }
    }

    private fun compressOne(
        red: FloatArray, green: FloatArray, blue: FloatArray, luma: FloatArray, samples: FloatArray,
        width: Int, height: Int, x: Int, y: Int, peak: Float, sky: Float, starCut: Float, wingFloor: Float, keep: Float,
    ) {
        val i = y * width + x
        val value = luma[i]
        if (value <= wingFloor || !(value < 0.40f * peak)) return
        if (value >= luma[i - 1] && value >= luma[i + 1] && value >= luma[i - width] && value >= luma[i + width]) return
        var found = 0
        for (k in 0 until 8) {
            val sx = x + DX[k]
            val sy = y + DY[k]
            if (sx < 0 || sx >= width || sy < 0 || sy >= height) continue
            val v = luma[sy * width + sx]
            if (v > starCut) continue
            var at = found
            while (at > 0 && samples[at - 1] > v) {
                samples[at] = samples[at - 1]
                at--
            }
            samples[at] = v
            found++
        }
        val localSky = if (found == 0) sky else Math.max(sky, samples[found / 2])
        var kept = localSky + (value - localSky) * keep
        if (kept < localSky) kept = localSky
        val scale = if (value > 1e-3f) kept / value else 1f
        red[i] *= scale
        green[i] *= scale
        blue[i] *= scale
    }
}
