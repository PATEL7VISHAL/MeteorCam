package com.meteorcam.session.stack

/**
 * Writes upright BT.709 limited-range YUV 4:2:0 for the video encoder. Chroma is the average of
 * each 2x2 block. When v is null, U and V share the interleaved u plane.
 *
 * Entry points used from other modules stay static, matching the earlier Java signature.
 */
object YuvWriter {
    @JvmStatic
    fun write(
        src: IntArray, srcWidth: Int, srcHeight: Int, turn: Int, width: Int, height: Int, fromRow: Int, toRow: Int,
        yOut: ByteArray, yStride: Int, yPixel: Int,
        u: ByteArray, uStride: Int, uPixel: Int,
        v: ByteArray?, vStride: Int, vPixel: Int,
    ) {
        val sideways = turn == 90 || turn == 270
        val upWidth = if (sideways) srcHeight else srcWidth
        val upHeight = if (sideways) srcWidth else srcHeight
        // Index of upright (x, y) is origin + x * stepX + y * stepY.
        val origin: Int
        val stepX: Int
        val stepY: Int
        when (turn) {
            90 -> { origin = (srcHeight - 1) * srcWidth; stepX = -srcWidth; stepY = 1 }
            180 -> { origin = srcWidth * srcHeight - 1; stepX = -1; stepY = -srcWidth }
            270 -> { origin = srcWidth - 1; stepX = srcWidth; stepY = -1 }
            else -> { origin = 0; stepX = 1; stepY = srcWidth }
        }
        val cols = if (width != upWidth) IntArray(width + 1) { x -> (x.toLong() * upWidth / width).toInt() * stepX } else null
        val scaledRows = height != upHeight
        for (y in fromRow until toRow) {
            val row = origin + (if (scaledRows) (y.toLong() * upHeight / height).toInt() else y) * stepY
            var yIndex = y * yStride
            if ((y and 1) != 0) {
                for (x in 0 until width) {
                    val p = at(src, row + (if (cols == null) x * stepX else cols[x]))
                    if (yIndex < yOut.size) yOut[yIndex] = luma(p)
                    yIndex += yPixel
                }
                continue
            }
            val next = origin + (if (scaledRows) ((y + 1).toLong() * upHeight / height).toInt() else y + 1) * stepY
            val chromaRow = (y / 2) * uStride
            val vRow = (y / 2) * vStride
            for (x in 0 until width) {
                val c = if (cols == null) x * stepX else cols[x]
                val p = at(src, row + c)
                if (yIndex < yOut.size) yOut[yIndex] = luma(p)
                yIndex += yPixel
                if ((x and 1) != 0) continue
                val c1 = if (cols == null) (x + 1) * stepX else cols[x + 1]
                val p01 = at(src, row + c1)
                val p10 = at(src, next + c)
                val p11 = at(src, next + c1)
                val uValue = ((cb(p) + cb(p01) + cb(p10) + cb(p11) + 2) / 4).toByte()
                val vValue = ((cr(p) + cr(p01) + cr(p10) + cr(p11) + 2) / 4).toByte()
                val ui = chromaRow + (x / 2) * uPixel
                if (ui < u.size) u[ui] = uValue
                if (v == null) {
                    if (ui + 1 < u.size) u[ui + 1] = vValue
                } else {
                    val vi = vRow + (x / 2) * vPixel
                    if (vi < v.size) v[vi] = vValue
                }
            }
        }
    }

    /** Scales every channel of [pixels] by [scale]. */
    @JvmStatic
    fun scale(pixels: IntArray, scale: Float) {
        val map = IntArray(256) { i -> Math.max(0, Math.min(255, (i * scale).toInt())) }
        for (i in pixels.indices) {
            val p = pixels[i]
            pixels[i] = (0xFF shl 24) or (map[(p shr 16) and 0xFF] shl 16) or (map[(p shr 8) and 0xFF] shl 8) or map[p and 0xFF]
        }
    }

    private fun at(src: IntArray, i: Int): Int = if (i >= 0 && i < src.size) src[i] else 0

    private fun luma(p: Int): Byte =
        (((47 * ((p shr 16) and 0xFF) + 157 * ((p shr 8) and 0xFF) + 16 * (p and 0xFF) + 128) shr 8) + 16).toByte()

    private fun cb(p: Int): Int =
        ((-26 * ((p shr 16) and 0xFF) - 86 * ((p shr 8) and 0xFF) + 112 * (p and 0xFF) + 128) shr 8) + 128

    private fun cr(p: Int): Int =
        ((112 * ((p shr 16) and 0xFF) - 102 * ((p shr 8) and 0xFF) - 10 * (p and 0xFF) + 128) shr 8) + 128
}
