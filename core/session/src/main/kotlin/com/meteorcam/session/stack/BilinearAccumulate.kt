package com.meteorcam.session.stack

/**
 * Bilinear resample of the same Bayer colour, two pixels apart, folded into the running mean.
 * Used for shutters of 1 s and longer. A pixel is skipped when any of its four taps is hot.
 */
internal object BilinearAccumulate {
    fun add(
        samples: ShortArray, dark: ShortArray?, skipBits: LongArray?, mean: FloatArray, count: ShortArray,
        width: Int, height: Int, fromY: Int, toY: Int, shiftX: Float, shiftY: Float, angle: Float,
    ) {
        val cx = (width - 1) * 0.5f
        val cy = (height - 1) * 0.5f
        val cosA = Math.cos(angle.toDouble()).toFloat()
        val sinA = Math.sin(angle.toDouble()).toFloat()
        val maxX = width - 3
        val maxY = height - 3
        val twoRows = 2 * width
        for (y in fromY until toY) {
            val dy = y - cy
            val destinationRow = y * width
            val yParity = y and 1
            var sourceX = cosA * (0f - cx) - sinA * dy + cx + shiftX
            var sourceY = sinA * (0f - cx) + cosA * dy + cy + shiftY
            for (x in 0 until width) {
                val sx = sourceX
                val sy = sourceY
                sourceX += cosA
                sourceY += sinA
                if (sx < -2f || sy < -2f) continue
                var x0 = sx.toInt()
                if (sx < x0) x0--
                if ((x0 and 1) != (x and 1)) x0--
                if (sx >= x0 + 2) x0 += 2
                var y0 = sy.toInt()
                if (sy < y0) y0--
                if ((y0 and 1) != yParity) y0--
                if (sy >= y0 + 2) y0 += 2
                if (x0 < 0 || y0 < 0 || x0 > maxX || y0 > maxY) continue
                var tx = (sx - x0) * 0.5f
                var ty = (sy - y0) * 0.5f
                if (tx < 0f) tx = 0f else if (tx > 1f) tx = 1f
                if (ty < 0f) ty = 0f else if (ty > 1f) ty = 1f
                val i00 = y0 * width + x0
                val i01 = i00 + twoRows
                if (skipBits != null && (hot(skipBits, i00) || hot(skipBits, i00 + 2) ||
                        hot(skipBits, i01) || hot(skipBits, i01 + 2))
                ) continue
                var v00 = (samples[i00].toInt() and 0xFFFF).toFloat()
                var v10 = (samples[i00 + 2].toInt() and 0xFFFF).toFloat()
                var v01 = (samples[i01].toInt() and 0xFFFF).toFloat()
                var v11 = (samples[i01 + 2].toInt() and 0xFFFF).toFloat()
                if (dark != null) {
                    v00 -= (dark[i00].toInt() and 0xFFFF) * 0.0625f
                    v10 -= (dark[i00 + 2].toInt() and 0xFFFF) * 0.0625f
                    v01 -= (dark[i01].toInt() and 0xFFFF) * 0.0625f
                    v11 -= (dark[i01 + 2].toInt() and 0xFFFF) * 0.0625f
                }
                val invTx = 1f - tx
                val top = v00 * invTx + v10 * tx
                val bottom = v01 * invTx + v11 * tx
                val value = top * (1f - ty) + bottom * ty
                val d = destinationRow + x
                var next = (count[d].toInt() and 0xFFFF) + 1
                if (next > 65535) next = 65535
                count[d] = next.toShort()
                val previous = mean[d]
                mean[d] = previous + (value - previous) / next
            }
        }
    }

    private fun hot(bits: LongArray, i: Int): Boolean = ((bits[i ushr 6] ushr (i and 63)) and 1L) != 0L
}
