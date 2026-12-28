package com.meteorcam.session.stack;

/**
 * Moves one strip of the stacked mean onto a new sky angle. Destination p reads the nearest
 * same-colour source at R_angle(p). Out-of-frame destinations are cleared so a later integer
 * add starts empty. The strip is copied back by the caller, so the extra memory stays one strip.
 */
final class MeanReorient {
    private MeanReorient() {}

    static void copyNearestStrip(
        float[] srcMean,
        short[] srcCount,
        float[] dstMean,
        short[] dstCount,
        int width,
        int height,
        int fromY,
        int toY,
        float angle
    ) {
        float cx = (width - 1) * 0.5f;
        float cy = (height - 1) * 0.5f;
        float cosA = (float) Math.cos(angle);
        float sinA = (float) Math.sin(angle);
        int maxX = width - 1;
        int maxY = height - 1;
        for (int y = fromY; y < toY; y++) {
            float dy = y - cy;
            int destinationRow = (y - fromY) * width;
            int yParity = y & 1;
            float sourceX = cosA * (0f - cx) - sinA * dy + cx;
            float sourceY = sinA * (0f - cx) + cosA * dy + cy;
            for (int x = 0; x < width; x++) {
                float sampleX = sourceX;
                float sampleY = sourceY;
                sourceX += cosA;
                sourceY += sinA;
                int nearestX = (int) Math.rint(sampleX);
                int nearestY = (int) Math.rint(sampleY);
                if ((nearestX & 1) != (x & 1)) nearestX += sampleX >= nearestX ? 1 : -1;
                if ((nearestY & 1) != yParity) nearestY += sampleY >= nearestY ? 1 : -1;
                int destination = destinationRow + x;
                if (nearestX < 0 || nearestY < 0 || nearestX > maxX || nearestY > maxY) {
                    dstMean[destination] = 0f;
                    dstCount[destination] = 0;
                    continue;
                }
                int source = nearestY * width + nearestX;
                dstMean[destination] = srcMean[source];
                dstCount[destination] = srcCount[source];
            }
        }
    }
}
