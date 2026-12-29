package com.meteorcam.session.stack;

/**
 * Nearest same-colour resample used by a short-shutter stack. Each frame is placed once, straight
 * into the first frame's orientation, so the mean itself is never resampled.
 *
 * Along one row the offset to the nearest same-colour sample stays constant for a long run of
 * pixels. Each run is folded in with the same tight loop as the plain shift.
 */
final class NearestAccumulate {
    private NearestAccumulate() {}

    static void add(
        short[] samples,
        short[] dark,
        long[] skipBits,
        float[] mean,
        short[] count,
        int width,
        int height,
        int fromY,
        int toY,
        float shiftX,
        float shiftY,
        float angle
    ) {
        double cx = (width - 1) * 0.5;
        double cy = (height - 1) * 0.5;
        double cosA = Math.cos(angle);
        double sinA = Math.sin(angle);
        // Change of the source offset per destination pixel along a row.
        double stepX = cosA - 1.0;
        double stepY = sinA;
        for (int y = fromY; y < toY; y++) {
            double dy = y - cy;
            double baseX = cosA * -cx - sinA * dy + cx + shiftX;
            double baseY = sinA * -cx + cosA * dy + cy + shiftY - y;
            int row = y * width;
            int x = 0;
            while (x < width) {
                double ox = baseX + stepX * x;
                double oy = baseY + stepY * x;
                int dx = even(ox);
                int dyy = even(oy);
                int end = Math.min(width, Math.min(runEnd(x, ox - dx, stepX), runEnd(x, oy - dyy, stepY)));
                int sy = y + dyy;
                if (sy >= 0 && sy < height) {
                    int from = Math.max(x, -dx);
                    int to = Math.min(end, width - dx);
                    if (from < to) {
                        FrameLoops.accumulateRun(samples, dark, skipBits, mean, count,
                            row + from, row + to, sy * width + dx + from);
                    }
                }
                x = end;
            }
        }
    }

    private static int even(double offset) {
        return ((int) Math.floor(offset * 0.5 + 0.5)) << 1;
    }

    /** First column where the rounding error leaves [-1, 1). */
    private static int runEnd(int x, double error, double step) {
        double room;
        if (step > 0) room = (1.0 - error) / step;
        else if (step < 0) room = (-1.0 - error) / step;
        else return Integer.MAX_VALUE;
        if (room > 1e8) return Integer.MAX_VALUE;
        int n = (int) Math.ceil(room);
        return x + Math.max(1, n);
    }
}
