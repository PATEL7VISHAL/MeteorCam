package com.meteorcam.session.stack

/**
 * Per-pixel loops that run on every captured frame. These loops, and the others in this style,
 * take plain arrays and avoid per-pixel helper calls, which keeps them fast in debug builds too.
 */
object FrameLoops {
    /** Folds one integer-shifted frame into the running mean. */
    internal fun accumulate(
        samples: ShortArray, dark: ShortArray?, skipBits: LongArray?, mean: FloatArray, count: ShortArray,
        width: Int, height: Int, fromY: Int, toY: Int, dx: Int, dy: Int,
    ) {
        val xStart = Math.max(0, -dx)
        val xEnd = Math.min(width, width - dx)
        for (y in fromY until toY) {
            val sourceY = y + dy
            if (sourceY < 0 || sourceY >= height) continue
            accumulateRun(
                samples, dark, skipBits, mean, count,
                y * width + xStart, y * width + xEnd, sourceY * width + dx + xStart,
            )
        }
    }

    internal fun accumulateRun(
        samples: ShortArray, dark: ShortArray?, skipBits: LongArray?, mean: FloatArray, count: ShortArray,
        from: Int, end: Int, sourceFrom: Int,
    ) {
        var destination = from
        var source = sourceFrom
        if (dark == null) {
            while (destination < end) {
                var next = (count[destination].toInt() and 0xFFFF) + 1
                if (next > 65535) next = 65535
                count[destination] = next.toShort()
                val previous = mean[destination]
                mean[destination] = previous + ((samples[source].toInt() and 0xFFFF) - previous) / next
                destination++
                source++
            }
        } else {
            while (destination < end) {
                if (skipBits == null || ((skipBits[source ushr 6] ushr (source and 63)) and 1L) == 0L) {
                    val value = (samples[source].toInt() and 0xFFFF) - (dark[source].toInt() and 0xFFFF) * 0.0625f
                    var next = (count[destination].toInt() and 0xFFFF) + 1
                    if (next > 65535) next = 65535
                    count[destination] = next.toShort()
                    val previous = mean[destination]
                    mean[destination] = previous + (value - previous) / next
                }
                destination++
                source++
            }
        }
    }

    /** Sums positive light into square bins for the star finder. */
    internal fun starBins(
        samples: ShortArray, dark: ShortArray?, hotBits: LongArray?, bins: IntArray,
        width: Int, bin: Int, binsWide: Int, fromBin: Int, toBin: Int,
    ) {
        for (binY in fromBin until toBin) {
            val binRow = binY * binsWide
            for (binX in 0 until binsWide) {
                var sum = 0
                var top = binY * bin * width + binX * bin
                for (r in 0 until bin) {
                    for (i in top until top + bin) {
                        if (hotBits != null && ((hotBits[i ushr 6] ushr (i and 63)) and 1L) != 0L) continue
                        var light = samples[i].toInt() and 0xFFFF
                        if (dark != null) light -= (dark[i].toInt() and 0xFFFF) shr 4
                        if (light > 0) sum += light
                    }
                    top += width
                }
                bins[binRow + binX] = sum
            }
        }
    }

    /**
     * One colour pixel per 2x2 Bayer group. Offsets are the positions of each colour inside the group.
     * Static, matching the earlier Java signature, so an incremental build of a caller stays valid.
     */
    @JvmStatic
    fun binBayer(
        samples: ShortArray, dark: ShortArray?, black: Float, scale: Float, width: Int,
        redAt: Int, green0At: Int, green1At: Int, blueAt: Int,
        red: FloatArray, green: FloatArray, blue: FloatArray, fromRow: Int, toRow: Int,
    ) {
        val binWidth = width / 2
        for (oy in fromRow until toRow) {
            var base = oy * 2 * width
            val start = oy * binWidth
            for (out in start until start + binWidth) {
                var r: Float
                var g0: Float
                var g1: Float
                var b: Float
                if (dark != null) {
                    var i = base + redAt
                    r = (samples[i].toInt() and 0xFFFF) - (dark[i].toInt() and 0xFFFF) * 0.0625f
                    i = base + green0At
                    g0 = (samples[i].toInt() and 0xFFFF) - (dark[i].toInt() and 0xFFFF) * 0.0625f
                    i = base + green1At
                    g1 = (samples[i].toInt() and 0xFFFF) - (dark[i].toInt() and 0xFFFF) * 0.0625f
                    i = base + blueAt
                    b = (samples[i].toInt() and 0xFFFF) - (dark[i].toInt() and 0xFFFF) * 0.0625f
                } else {
                    r = (samples[base + redAt].toInt() and 0xFFFF) - black
                    g0 = (samples[base + green0At].toInt() and 0xFFFF) - black
                    g1 = (samples[base + green1At].toInt() and 0xFFFF) - black
                    b = (samples[base + blueAt].toInt() and 0xFFFF) - black
                }
                r = if (r <= 0f) 0f else r * scale
                g0 = if (g0 <= 0f) 0f else g0 * scale
                g1 = if (g1 <= 0f) 0f else g1 * scale
                b = if (b <= 0f) 0f else b * scale
                val g = if (g0 > g1 * 3f && g0 > g1 + 48f) g1
                else if (g1 > g0 * 3f && g1 > g0 + 48f) g0
                else (g0 + g1) * 0.5f
                val cap = g * 3f
                val lift = g + 48f
                red[out] = if (r > cap && r > lift) g else r
                green[out] = g
                blue[out] = if (b > cap && b > lift) g else b
                base += 2
            }
        }
    }

    /** Rolling average with the one-frame jump guard described on [TemporalMean]. */
    internal fun temporalBlend(
        red: FloatArray, green: FloatArray, blue: FloatArray, mr: FloatArray, mg: FloatArray, mb: FloatArray,
        bits: LongArray, from: Int, to: Int, weight: Float, floor: Float,
    ) {
        for (i in from until to) {
            val pr = mr[i]
            val pg = mg[i]
            val pb = mb[i]
            val dr = red[i] - pr
            val dg = green[i] - pg
            val db = blue[i] - pb
            val rise = 0.25f * dr + 0.5f * dg + 0.25f * db
            val word = i ushr 6
            val bit = 1L shl (i and 63)
            if (rise > floor && rise > 0.5f * (0.25f * pr + 0.5f * pg + 0.25f * pb)) {
                if ((bits[word] and bit) != 0L) {
                    mr[i] = pr + dr * weight
                    mg[i] = pg + dg * weight
                    mb[i] = pb + db * weight
                } else {
                    bits[word] = bits[word] or bit
                }
            } else {
                if ((bits[word] and bit) != 0L) bits[word] = bits[word] and bit.inv()
                val nr = pr + dr * weight
                val ng = pg + dg * weight
                val nb = pb + db * weight
                mr[i] = nr
                mg[i] = ng
                mb[i] = nb
                red[i] = nr
                green[i] = ng
                blue[i] = nb
            }
        }
    }

    internal fun luma(red: FloatArray, green: FloatArray, blue: FloatArray, luma: FloatArray, from: Int, to: Int) {
        for (i in from until to) luma[i] = 0.25f * red[i] + 0.5f * green[i] + 0.25f * blue[i]
    }

    internal fun countAtLeast(values: FloatArray, floor: Float, limit: Int): Int {
        var n = 0
        for (v in values) {
            if (v >= floor && ++n > limit) return n
        }
        return n
    }

    /**
     * Writes the largest luma within [radius] of each pixel, for pixels near a value of at least
     * [floor]. Every other entry is left below [floor]. Only the few bright pixels spread outward.
     */
    internal fun sparseMax(luma: FloatArray, out: FloatArray, width: Int, height: Int, radius: Int, floor: Float) {
        java.util.Arrays.fill(out, 0, width * height, Float.NEGATIVE_INFINITY)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val v = luma[row + x]
                if (v < floor) continue
                val x0 = Math.max(0, x - radius)
                val x1 = Math.min(width - 1, x + radius)
                val y1 = Math.min(height - 1, y + radius)
                for (yy in Math.max(0, y - radius)..y1) {
                    val base = yy * width
                    for (xx in x0..x1) {
                        if (v > out[base + xx]) out[base + xx] = v
                    }
                }
            }
        }
    }

    /**
     * Keeps the [perCell] strongest local maxima of each cell, ranked by rise above the bins
     * three steps away. Each key holds the rise above an inverted bin index.
     */
    internal fun lightCandidates(bins: IntArray, w: Int, h: Int, keys: LongArray, columns: Int, rows: Int, perCell: Int) {
        val reach = 3
        for (y in 1 until h - 1) {
            val row = y * w
            val up = Math.max(0, y - reach) * w
            val down = Math.min(h - 1, y + reach) * w
            val cellRow = (y * rows / h) * columns
            for (x in 1 until w - 1) {
                val i = row + x
                val v = bins[i]
                if (v < 4 || v < bins[i - 1] || v <= bins[i + 1] || v < bins[i - w] || v <= bins[i + w] ||
                    v < bins[i - w - 1] || v < bins[i - w + 1] || v <= bins[i + w - 1] || v <= bins[i + w + 1]
                ) continue
                val l = Math.max(0, x - reach)
                val r = Math.min(w - 1, x + reach)
                val around = (bins[up + l] + bins[up + r] + bins[down + l] + bins[down + r] +
                    bins[up + x] + bins[down + x] + bins[row + l] + bins[row + r]) shr 3
                val rise = v - around
                if (rise < 4) continue
                val start = (cellRow + x * columns / w) * perCell
                val key = (rise.toLong() shl 32) or (0xFFFFFFFFL - i)
                var at = start + perCell - 1
                if (key <= keys[at]) continue
                while (at > start && keys[at - 1] < key) {
                    keys[at] = keys[at - 1]
                    at--
                }
                keys[at] = key
            }
        }
    }
}
