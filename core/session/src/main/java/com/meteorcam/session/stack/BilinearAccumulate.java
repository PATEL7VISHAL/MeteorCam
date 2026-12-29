package com.meteorcam.session.stack;

/**
 * Bilinear resample of the same Bayer colour, two pixels apart, folded into the running mean.
 * Used for shutters of 1 s and longer. A pixel is skipped when any of its four taps is hot.
 */
final class BilinearAccumulate {
    private BilinearAccumulate() {}

    static void add(
        short[] samples, short[] dark, long[] skipBits, float[] mean, short[] count,
        int width, int height, int fromY, int toY, float shiftX, float shiftY, float angle
    ) {
        float cx = (width - 1) * 0.5f;
        float cy = (height - 1) * 0.5f;
        float cosA = (float) Math.cos(angle);
        float sinA = (float) Math.sin(angle);
        int maxX = width - 3;
        int maxY = height - 3;
        int twoRows = 2 * width;
        for (int y = fromY; y < toY; y++) {
            float dy = y - cy;
            int destinationRow = y * width;
            int yParity = y & 1;
            float sourceX = cosA * (0f - cx) - sinA * dy + cx + shiftX;
            float sourceY = sinA * (0f - cx) + cosA * dy + cy + shiftY;
            for (int x = 0; x < width; x++) {
                float sx = sourceX;
                float sy = sourceY;
                sourceX += cosA;
                sourceY += sinA;
                if (sx < -2f || sy < -2f) continue;
                int x0 = (int) sx;
                if (sx < x0) x0--;
                if ((x0 & 1) != (x & 1)) x0--;
                if (sx >= x0 + 2) x0 += 2;
                int y0 = (int) sy;
                if (sy < y0) y0--;
                if ((y0 & 1) != yParity) y0--;
                if (sy >= y0 + 2) y0 += 2;
                if (x0 < 0 || y0 < 0 || x0 > maxX || y0 > maxY) continue;
                float tx = (sx - x0) * 0.5f;
                float ty = (sy - y0) * 0.5f;
                if (tx < 0f) tx = 0f; else if (tx > 1f) tx = 1f;
                if (ty < 0f) ty = 0f; else if (ty > 1f) ty = 1f;
                int i00 = y0 * width + x0;
                int i01 = i00 + twoRows;
                if (skipBits != null && (hot(skipBits, i00) || hot(skipBits, i00 + 2)
                    || hot(skipBits, i01) || hot(skipBits, i01 + 2))) continue;
                float v00 = samples[i00] & 0xFFFF;
                float v10 = samples[i00 + 2] & 0xFFFF;
                float v01 = samples[i01] & 0xFFFF;
                float v11 = samples[i01 + 2] & 0xFFFF;
                if (dark != null) {
                    v00 -= (dark[i00] & 0xFFFF) * 0.0625f;
                    v10 -= (dark[i00 + 2] & 0xFFFF) * 0.0625f;
                    v01 -= (dark[i01] & 0xFFFF) * 0.0625f;
                    v11 -= (dark[i01 + 2] & 0xFFFF) * 0.0625f;
                }
                float invTx = 1f - tx;
                float top = v00 * invTx + v10 * tx;
                float bottom = v01 * invTx + v11 * tx;
                float value = top * (1f - ty) + bottom * ty;
                int d = destinationRow + x;
                int next = (count[d] & 0xFFFF) + 1;
                if (next > 65535) next = 65535;
                count[d] = (short) next;
                float previous = mean[d];
                mean[d] = previous + (value - previous) / next;
            }
        }
    }

    private static boolean hot(long[] bits, int i) {
        return ((bits[i >>> 6] >>> (i & 63)) & 1L) != 0L;
    }
}
