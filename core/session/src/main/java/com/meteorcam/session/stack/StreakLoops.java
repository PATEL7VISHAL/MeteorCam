package com.meteorcam.session.stack;

/** Grid and pixel loops for [StreakFinder]. */
final class StreakLoops {
    static final int CELL = 8;

    private StreakLoops() {}

    /**
     * Mean rise of 16 staggered samples in each cell. Each sample is clipped, so one bright
     * pixel or a drifting star edge cannot light a whole cell.
     */
    static void cellRise(float[] green, float[] mean, float[] cells, int width, int cols, int fromRow, int toRow, float clip) {
        for (int cy = fromRow; cy < toRow; cy++) {
            for (int cx = 0; cx < cols; cx++) {
                int base = cy * CELL * width + cx * CELL;
                float sum = 0f;
                for (int r = 0; r < CELL; r++) {
                    int i = base + r * width + ((r * 3) & 3);
                    for (int k = 0; k < 2; k++, i += 4) {
                        float d = green[i] - mean[i];
                        sum += d > clip ? clip : (d < -clip ? -clip : d);
                    }
                }
                cells[cy * cols + cx] = sum * 0.0625f;
            }
        }
    }

    /** Collects cells above [limit]. Returns the count, or -1 when more than [out.length] qualify. */
    static int active(float[] cells, float limit, int[] out) {
        int n = 0;
        for (int i = 0; i < cells.length; i++) {
            if (cells[i] > limit) {
                if (n == out.length) return -1;
                out[n++] = i;
            }
        }
        return n;
    }

    static void copyCell(float[] src, int srcAt, int srcStride, float[] dst, int dstAt, int dstStride) {
        for (int r = 0; r < CELL; r++) {
            System.arraycopy(src, srcAt + r * srcStride, dst, dstAt + r * dstStride, CELL);
        }
    }

    /**
     * Shows the saved pixels near the line as they were captured and takes them back out of the
     * mean. [saved] holds the original frame in its first half and the mean before blending after it.
     */
    static void restore(
        float[][] planes, float[][] means, float[] saved, int slot, long[] bits,
        int width, int x0, int y0, float lx, float ly, float ux, float uy, float half, float reach, float minRise
    ) {
        int area = CELL * CELL;
        for (int r = 0; r < CELL; r++) {
            for (int c = 0; c < CELL; c++) {
                float px = x0 + c - lx, py = y0 + r - ly;
                float along = px * ux + py * uy;
                float across = py * ux - px * uy;
                if (Math.abs(across) > reach || Math.abs(along) > half) continue;
                int k = slot * 6 * area + r * CELL + c;
                float rise = 0.25f * (saved[k] - saved[k + 3 * area]) + 0.5f * (saved[k + area] - saved[k + 4 * area])
                    + 0.25f * (saved[k + 2 * area] - saved[k + 5 * area]);
                if (rise <= minRise) continue;
                int i = (y0 + r) * width + x0 + c;
                for (int ch = 0; ch < 3; ch++) {
                    planes[ch][i] = saved[k + ch * area];
                    means[ch][i] = saved[k + (ch + 3) * area];
                }
                bits[i >>> 6] |= 1L << (i & 63);
            }
        }
    }
}
