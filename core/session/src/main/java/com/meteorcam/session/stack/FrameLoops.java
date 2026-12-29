package com.meteorcam.session.stack;

/**
 * Per-pixel loops that run on every captured frame. They live in plain Java because the same
 * loops written in Kotlin ran several times slower in debug builds. The math is unchanged.
 */
public final class FrameLoops {
    private FrameLoops() {}

    /** Folds one integer-shifted frame into the running mean. */
    static void accumulate(
        short[] samples, short[] dark, long[] skipBits, float[] mean, short[] count,
        int width, int height, int fromY, int toY, int dx, int dy
    ) {
        int xStart = Math.max(0, -dx);
        int xEnd = Math.min(width, width - dx);
        for (int y = fromY; y < toY; y++) {
            int sourceY = y + dy;
            if (sourceY < 0 || sourceY >= height) continue;
            accumulateRun(samples, dark, skipBits, mean, count,
                y * width + xStart, y * width + xEnd, sourceY * width + dx + xStart);
        }
    }

    static void accumulateRun(
        short[] samples, short[] dark, long[] skipBits, float[] mean, short[] count,
        int destination, int end, int source
    ) {
        if (dark == null) {
            for (; destination < end; destination++, source++) {
                int next = (count[destination] & 0xFFFF) + 1;
                if (next > 65535) next = 65535;
                count[destination] = (short) next;
                float previous = mean[destination];
                mean[destination] = previous + ((samples[source] & 0xFFFF) - previous) / next;
            }
        } else {
            for (; destination < end; destination++, source++) {
                if (skipBits != null && ((skipBits[source >>> 6] >>> (source & 63)) & 1L) != 0L) continue;
                float value = (samples[source] & 0xFFFF) - (dark[source] & 0xFFFF) * 0.0625f;
                int next = (count[destination] & 0xFFFF) + 1;
                if (next > 65535) next = 65535;
                count[destination] = (short) next;
                float previous = mean[destination];
                mean[destination] = previous + (value - previous) / next;
            }
        }
    }

    /** Sums positive light into square bins for the star finder. */
    static void starBins(
        short[] samples, short[] dark, long[] hotBits, int[] bins,
        int width, int bin, int binsWide, int fromBin, int toBin
    ) {
        for (int binY = fromBin; binY < toBin; binY++) {
            int binRow = binY * binsWide;
            for (int binX = 0; binX < binsWide; binX++) {
                int sum = 0;
                int top = binY * bin * width + binX * bin;
                for (int r = 0; r < bin; r++, top += width) {
                    int end = top + bin;
                    for (int i = top; i < end; i++) {
                        if (hotBits != null && ((hotBits[i >>> 6] >>> (i & 63)) & 1L) != 0L) continue;
                        int light = samples[i] & 0xFFFF;
                        if (dark != null) light -= (dark[i] & 0xFFFF) >> 4;
                        if (light > 0) sum += light;
                    }
                }
                bins[binRow + binX] = sum;
            }
        }
    }

    /**
     * One colour pixel per 2x2 Bayer group. Offsets are the positions of each colour inside the group.
     */
    public static void binBayer(
        short[] samples, short[] dark, float black, float scale, int width,
        int redAt, int green0At, int green1At, int blueAt,
        float[] red, float[] green, float[] blue, int fromRow, int toRow
    ) {
        int binWidth = width / 2;
        for (int oy = fromRow; oy < toRow; oy++) {
            int base = oy * 2 * width;
            int out = oy * binWidth;
            int end = out + binWidth;
            for (; out < end; out++, base += 2) {
                float r, g0, g1, b;
                if (dark != null) {
                    int i = base + redAt;
                    r = (samples[i] & 0xFFFF) - (dark[i] & 0xFFFF) * 0.0625f;
                    i = base + green0At;
                    g0 = (samples[i] & 0xFFFF) - (dark[i] & 0xFFFF) * 0.0625f;
                    i = base + green1At;
                    g1 = (samples[i] & 0xFFFF) - (dark[i] & 0xFFFF) * 0.0625f;
                    i = base + blueAt;
                    b = (samples[i] & 0xFFFF) - (dark[i] & 0xFFFF) * 0.0625f;
                } else {
                    r = (samples[base + redAt] & 0xFFFF) - black;
                    g0 = (samples[base + green0At] & 0xFFFF) - black;
                    g1 = (samples[base + green1At] & 0xFFFF) - black;
                    b = (samples[base + blueAt] & 0xFFFF) - black;
                }
                r = r <= 0f ? 0f : r * scale;
                g0 = g0 <= 0f ? 0f : g0 * scale;
                g1 = g1 <= 0f ? 0f : g1 * scale;
                b = b <= 0f ? 0f : b * scale;
                float g;
                if (g0 > g1 * 3f && g0 > g1 + 48f) g = g1;
                else if (g1 > g0 * 3f && g1 > g0 + 48f) g = g0;
                else g = (g0 + g1) * 0.5f;
                float cap = g * 3f;
                float lift = g + 48f;
                red[out] = (r > cap && r > lift) ? g : r;
                green[out] = g;
                blue[out] = (b > cap && b > lift) ? g : b;
            }
        }
    }

    /** Rolling average with the one-frame jump guard described on TemporalMean. */
    static void temporalBlend(
        float[] red, float[] green, float[] blue, float[] mr, float[] mg, float[] mb,
        long[] bits, int from, int to, float weight, float floor
    ) {
        for (int i = from; i < to; i++) {
            float pr = mr[i], pg = mg[i], pb = mb[i];
            float dr = red[i] - pr, dg = green[i] - pg, db = blue[i] - pb;
            float rise = 0.25f * dr + 0.5f * dg + 0.25f * db;
            int word = i >>> 6;
            long bit = 1L << (i & 63);
            if (rise > floor && rise > 0.5f * (0.25f * pr + 0.5f * pg + 0.25f * pb)) {
                if ((bits[word] & bit) != 0L) {
                    mr[i] = pr + dr * weight;
                    mg[i] = pg + dg * weight;
                    mb[i] = pb + db * weight;
                } else {
                    bits[word] |= bit;
                }
            } else {
                if ((bits[word] & bit) != 0L) bits[word] &= ~bit;
                float nr = pr + dr * weight, ng = pg + dg * weight, nb = pb + db * weight;
                mr[i] = nr;
                mg[i] = ng;
                mb[i] = nb;
                red[i] = nr;
                green[i] = ng;
                blue[i] = nb;
            }
        }
    }

    static void luma(float[] red, float[] green, float[] blue, float[] luma, int from, int to) {
        for (int i = from; i < to; i++) luma[i] = 0.25f * red[i] + 0.5f * green[i] + 0.25f * blue[i];
    }

    static int countAtLeast(float[] values, float floor, int limit) {
        int n = 0;
        for (float v : values) {
            if (v >= floor && ++n > limit) return n;
        }
        return n;
    }

    /**
     * Writes the largest luma within [radius] of each pixel, for pixels near a value of at least
     * [floor]. Every other entry is left below [floor]. Only the few bright pixels spread outward.
     */
    static void sparseMax(float[] luma, float[] out, int width, int height, int radius, float floor) {
        java.util.Arrays.fill(out, 0, width * height, Float.NEGATIVE_INFINITY);
        for (int y = 0; y < height; y++) {
            int row = y * width;
            for (int x = 0; x < width; x++) {
                float v = luma[row + x];
                if (v < floor) continue;
                int x0 = Math.max(0, x - radius), x1 = Math.min(width - 1, x + radius);
                int y1 = Math.min(height - 1, y + radius);
                for (int yy = Math.max(0, y - radius); yy <= y1; yy++) {
                    int base = yy * width;
                    for (int xx = x0; xx <= x1; xx++) {
                        if (v > out[base + xx]) out[base + xx] = v;
                    }
                }
            }
        }
    }

    /**
     * Keeps the [perCell] strongest local maxima of each cell, ranked by rise above the bins
     * three steps away. Each key holds the rise above an inverted bin index.
     */
    static void lightCandidates(int[] bins, int w, int h, long[] keys, int columns, int rows, int perCell) {
        final int reach = 3;
        for (int y = 1; y < h - 1; y++) {
            int row = y * w;
            int up = Math.max(0, y - reach) * w;
            int down = Math.min(h - 1, y + reach) * w;
            int cellRow = (y * rows / h) * columns;
            for (int x = 1; x < w - 1; x++) {
                int i = row + x;
                int v = bins[i];
                if (v < 4 || v < bins[i - 1] || v <= bins[i + 1] || v < bins[i - w] || v <= bins[i + w]
                    || v < bins[i - w - 1] || v < bins[i - w + 1] || v <= bins[i + w - 1] || v <= bins[i + w + 1]) continue;
                int l = Math.max(0, x - reach), r = Math.min(w - 1, x + reach);
                int around = (bins[up + l] + bins[up + r] + bins[down + l] + bins[down + r]
                    + bins[up + x] + bins[down + x] + bins[row + l] + bins[row + r]) >> 3;
                int rise = v - around;
                if (rise < 4) continue;
                int start = (cellRow + x * columns / w) * perCell;
                long key = ((long) rise << 32) | (0xFFFFFFFFL - i);
                int at = start + perCell - 1;
                if (key <= keys[at]) continue;
                while (at > start && keys[at - 1] < key) {
                    keys[at] = keys[at - 1];
                    at--;
                }
                keys[at] = key;
            }
        }
    }
}
