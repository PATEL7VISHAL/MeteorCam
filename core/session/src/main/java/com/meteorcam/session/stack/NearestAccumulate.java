package com.meteorcam.session.stack;

/**
 * Nearest same-colour resample used by a short-shutter stack.
 * The math matches the previous row scan: rotate, snap to the same Bayer site, skip hot pixels,
 * subtract the packed dark, and fold the sample into the running mean.
 * Destination tiles keep the rotated source samples in cache.
 */
final class NearestAccumulate {
    private static final int TILE = 64;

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
        float cx = (width - 1) * 0.5f;
        float cy = (height - 1) * 0.5f;
        float cosA = (float) Math.cos(angle);
        float sinA = (float) Math.sin(angle);
        int maxX = width - 1;
        int maxY = height - 1;
        boolean haveDark = dark != null;
        boolean haveSkip = skipBits != null;
        for (int tileY = fromY; tileY < toY; tileY += TILE) {
            int tileYEnd = Math.min(toY, tileY + TILE);
            for (int tileX = 0; tileX < width; tileX += TILE) {
                int tileXEnd = Math.min(width, tileX + TILE);
                for (int y = tileY; y < tileYEnd; y++) {
                    float dy = y - cy;
                    int destinationRow = y * width;
                    int yParity = y & 1;
                    float sourceX = cosA * (tileX - cx) - sinA * dy + cx + shiftX;
                    float sourceY = sinA * (tileX - cx) + cosA * dy + cy + shiftY;
                    for (int x = tileX; x < tileXEnd; x++) {
                        float sampleX = sourceX;
                        float sampleY = sourceY;
                        sourceX += cosA;
                        sourceY += sinA;
                        int nearestX = (int) Math.rint(sampleX);
                        int nearestY = (int) Math.rint(sampleY);
                        if ((nearestX & 1) != (x & 1)) nearestX += sampleX >= nearestX ? 1 : -1;
                        if ((nearestY & 1) != yParity) nearestY += sampleY >= nearestY ? 1 : -1;
                        if (nearestX < 0 || nearestY < 0 || nearestX > maxX || nearestY > maxY) continue;
                        int source = nearestY * width + nearestX;
                        if (haveSkip && ((skipBits[source >>> 6] >>> (source & 63)) & 1L) != 0L) continue;
                        int destination = destinationRow + x;
                        int raw = samples[source] & 0xFFFF;
                        float value = haveDark
                            ? raw - (dark[source] & 0xFFFF) * 0.0625f
                            : raw;
                        int next = (count[destination] & 0xFFFF) + 1;
                        if (next > 65535) next = 65535;
                        count[destination] = (short) next;
                        float previous = mean[destination];
                        mean[destination] = previous + (value - previous) / next;
                    }
                }
            }
        }
    }
}
