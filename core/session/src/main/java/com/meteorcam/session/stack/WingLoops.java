package com.meteorcam.session.stack;

/** Per-pixel loops of the star-wing compression. The math matches the Kotlin version. */
final class WingLoops {
    private static final int[] DX = {-12, 12, 0, 0, -12, 12, -12, 12};
    private static final int[] DY = {0, 0, -12, 12, -12, -12, 12, 12};

    private WingLoops() {}

    static void maxAcross(float[] src, float[] dst, int width, int radius, int fromY, int toY) {
        for (int y = fromY; y < toY; y++) {
            int row = y * width;
            for (int x = 0; x < width; x++) {
                float peak = src[row + x];
                int end = row + Math.min(width - 1, x + radius);
                for (int i = row + Math.max(0, x - radius); i <= end; i++) {
                    if (src[i] > peak) peak = src[i];
                }
                dst[row + x] = peak;
            }
        }
    }

    static void maxDown(float[] src, float[] dst, int width, int height, int radius, int fromY, int toY) {
        for (int y = fromY; y < toY; y++) {
            int row = y * width;
            System.arraycopy(src, row, dst, row, width);
            int end = Math.min(height - 1, y + radius);
            for (int yy = Math.max(0, y - radius); yy <= end; yy++) {
                int other = yy * width;
                for (int x = 0; x < width; x++) {
                    if (src[other + x] > dst[row + x]) dst[row + x] = src[other + x];
                }
            }
        }
    }

    /**
     * Indices of luma values at or above [floor] in rows [fromY, toY), or null when there are
     * more than [limit].
     */
    static int[] bright(float[] luma, int width, int fromY, int toY, float floor, int limit) {
        int[] out = new int[64];
        int n = 0;
        for (int i = fromY * width, end = toY * width; i < end; i++) {
            if (luma[i] >= floor) {
                if (n == limit) return null;
                if (n == out.length) out = java.util.Arrays.copyOf(out, n * 2);
                out[n++] = i;
            }
        }
        return java.util.Arrays.copyOf(out, n);
    }

    /**
     * Live compression around a few bright pixels. [bright] is sorted. Only the spans near them
     * are touched, and the result equals the full scan.
     */
    static void compressSparse(
        float[] red, float[] green, float[] blue, float[] luma, float[] localMax, int[] bright,
        int width, int height, int radius, float sky, float starFloor, float wingFloor, float keep
    ) {
        int n = bright.length;
        if (n == 0) return;
        float[] samples = new float[8];
        float starCut = sky + Math.max(4f, sky * 0.20f);
        int first = Math.max(1, bright[0] / width - radius);
        int last = Math.min(height - 2, bright[n - 1] / width + radius);
        int lo = 0;
        for (int y = first; y <= last; y++) {
            while (lo < n && bright[lo] / width < y - radius) lo++;
            int hi = lo;
            while (hi < n && bright[hi] / width <= y + radius) hi++;
            if (hi == lo) {
                if (lo < n) y = Math.max(y, bright[lo] / width - radius - 1);
                continue;
            }
            int row = y * width;
            for (int b = lo; b < hi; b++) {
                int bx = bright[b] % width;
                java.util.Arrays.fill(localMax, row + Math.max(0, bx - radius), row + Math.min(width - 1, bx + radius) + 1, Float.NEGATIVE_INFINITY);
            }
            for (int b = lo; b < hi; b++) {
                int bx = bright[b] % width;
                float v = luma[bright[b]];
                int x1 = Math.min(width - 1, bx + radius);
                for (int x = Math.max(0, bx - radius); x <= x1; x++) {
                    if (v > localMax[row + x]) localMax[row + x] = v;
                }
            }
            for (int b = lo; b < hi; b++) {
                int bx = bright[b] % width;
                int x1 = Math.min(width - 2, bx + radius);
                for (int x = Math.max(1, bx - radius); x <= x1; x++) {
                    float peak = localMax[row + x];
                    if (peak < starFloor) continue;
                    localMax[row + x] = Float.NEGATIVE_INFINITY;
                    compressOne(red, green, blue, luma, samples, width, height, x, y, peak, sky, starCut, wingFloor, keep);
                }
            }
        }
    }

    /** The live compression: only the faint skirt of each star is pulled toward the local sky. */
    static void compressLive(
        float[] red, float[] green, float[] blue, float[] luma, float[] localMax,
        int width, int height, int fromY, int toY, float sky, float starFloor, float wingFloor, float keep
    ) {
        float[] samples = new float[8];
        float starCut = sky + Math.max(4f, sky * 0.20f);
        int end = Math.min(height - 1, toY);
        for (int y = Math.max(1, fromY); y < end; y++) {
            int row = y * width;
            for (int x = 1; x < width - 1; x++) {
                float peak = localMax[row + x];
                if (peak < starFloor) continue;
                compressOne(red, green, blue, luma, samples, width, height, x, y, peak, sky, starCut, wingFloor, keep);
            }
        }
    }

    private static void compressOne(
        float[] red, float[] green, float[] blue, float[] luma, float[] samples,
        int width, int height, int x, int y, float peak, float sky, float starCut, float wingFloor, float keep
    ) {
        int i = y * width + x;
        float value = luma[i];
        if (value <= wingFloor || !(value < 0.40f * peak)) return;
        if (value >= luma[i - 1] && value >= luma[i + 1] && value >= luma[i - width] && value >= luma[i + width]) return;
        int found = 0;
        for (int k = 0; k < 8; k++) {
            int sx = x + DX[k], sy = y + DY[k];
            if (sx < 0 || sx >= width || sy < 0 || sy >= height) continue;
            float v = luma[sy * width + sx];
            if (v > starCut) continue;
            int at = found;
            while (at > 0 && samples[at - 1] > v) {
                samples[at] = samples[at - 1];
                at--;
            }
            samples[at] = v;
            found++;
        }
        float localSky = found == 0 ? sky : Math.max(sky, samples[found / 2]);
        float kept = localSky + (value - localSky) * keep;
        if (kept < localSky) kept = localSky;
        float scale = value > 1e-3f ? kept / value : 1f;
        red[i] *= scale;
        green[i] *= scale;
        blue[i] *= scale;
    }
}
