package com.meteorcam.session.stack

/** Grid and pixel loops for [StreakFinder]. */
internal object StreakLoops {
    const val CELL = 8

    /**
     * Mean rise of 16 staggered samples in each cell. Each sample is clipped, so one bright
     * pixel or a drifting star edge cannot light a whole cell.
     */
    fun cellRise(green: FloatArray, mean: FloatArray, cells: FloatArray, width: Int, cols: Int, fromRow: Int, toRow: Int, clip: Float) {
        for (cy in fromRow until toRow) {
            for (cx in 0 until cols) {
                val base = cy * CELL * width + cx * CELL
                var sum = 0f
                for (r in 0 until CELL) {
                    val i = base + r * width + ((r * 3) and 3)
                    val d0 = green[i] - mean[i]
                    sum += if (d0 > clip) clip else if (d0 < -clip) -clip else d0
                    val d1 = green[i + 4] - mean[i + 4]
                    sum += if (d1 > clip) clip else if (d1 < -clip) -clip else d1
                }
                cells[cy * cols + cx] = sum * 0.0625f
            }
        }
    }

    /** Collects cells above [limit]. Returns the count, or -1 when more than fit in [out] qualify. */
    fun active(cells: FloatArray, limit: Float, out: IntArray): Int {
        var n = 0
        for (i in cells.indices) {
            if (cells[i] > limit) {
                if (n == out.size) return -1
                out[n++] = i
            }
        }
        return n
    }

    fun copyCell(src: FloatArray, srcAt: Int, srcStride: Int, dst: FloatArray, dstAt: Int, dstStride: Int) {
        for (r in 0 until CELL) {
            System.arraycopy(src, srcAt + r * srcStride, dst, dstAt + r * dstStride, CELL)
        }
    }

    /**
     * Shows the saved pixels near the line as they were captured and takes them back out of the
     * mean. Each slot of [saved] holds the original frame in its first half and the mean before blending after it.
     */
    fun restore(
        planes: Array<FloatArray>, means: Array<FloatArray>, saved: FloatArray, slot: Int, bits: LongArray,
        width: Int, x0: Int, y0: Int, lx: Float, ly: Float, ux: Float, uy: Float, half: Float, reach: Float, minRise: Float,
    ) {
        val area = CELL * CELL
        for (r in 0 until CELL) {
            for (c in 0 until CELL) {
                val px = x0 + c - lx
                val py = y0 + r - ly
                val along = px * ux + py * uy
                val across = py * ux - px * uy
                if (Math.abs(across) > reach || Math.abs(along) > half) continue
                val k = slot * 6 * area + r * CELL + c
                val rise = 0.25f * (saved[k] - saved[k + 3 * area]) + 0.5f * (saved[k + area] - saved[k + 4 * area]) +
                    0.25f * (saved[k + 2 * area] - saved[k + 5 * area])
                if (rise <= minRise) continue
                val i = (y0 + r) * width + x0 + c
                for (ch in 0 until 3) {
                    planes[ch][i] = saved[k + ch * area]
                    means[ch][i] = saved[k + (ch + 3) * area]
                }
                bits[i ushr 6] = bits[i ushr 6] or (1L shl (i and 63))
            }
        }
    }
}
