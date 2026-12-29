package com.meteorcam.session.stack;

/**
 * Writes upright BT.709 limited-range YUV 4:2:0 for the video encoder. Chroma is the average of
 * each 2x2 block. When [v] is null, U and V share the interleaved [u] plane.
 */
public final class YuvWriter {
    private YuvWriter() {}

    public static void write(
        int[] src, int srcWidth, int srcHeight, int turn, int width, int height, int fromRow, int toRow,
        byte[] yOut, int yStride, int yPixel,
        byte[] u, int uStride, int uPixel,
        byte[] v, int vStride, int vPixel
    ) {
        boolean sideways = turn == 90 || turn == 270;
        int upWidth = sideways ? srcHeight : srcWidth;
        int upHeight = sideways ? srcWidth : srcHeight;
        // Index of upright (x, y) is origin + x * stepX + y * stepY.
        int origin, stepX, stepY;
        switch (turn) {
            case 90: origin = (srcHeight - 1) * srcWidth; stepX = -srcWidth; stepY = 1; break;
            case 180: origin = srcWidth * srcHeight - 1; stepX = -1; stepY = -srcWidth; break;
            case 270: origin = srcWidth - 1; stepX = srcWidth; stepY = -1; break;
            default: origin = 0; stepX = 1; stepY = srcWidth;
        }
        int[] cols = null;
        if (width != upWidth) {
            cols = new int[width + 1];
            for (int x = 0; x <= width; x++) cols[x] = (int) ((long) x * upWidth / width) * stepX;
        }
        boolean scaledRows = height != upHeight;
        for (int y = fromRow; y < toRow; y++) {
            int row = origin + (scaledRows ? (int) ((long) y * upHeight / height) : y) * stepY;
            int yIndex = y * yStride;
            if ((y & 1) != 0) {
                for (int x = 0; x < width; x++, yIndex += yPixel) {
                    int p = at(src, row + (cols == null ? x * stepX : cols[x]));
                    if (yIndex < yOut.length) yOut[yIndex] = luma(p);
                }
                continue;
            }
            int next = origin + (scaledRows ? (int) ((long) (y + 1) * upHeight / height) : y + 1) * stepY;
            int chromaRow = (y / 2) * uStride;
            int vRow = (y / 2) * vStride;
            for (int x = 0; x < width; x++, yIndex += yPixel) {
                int c = cols == null ? x * stepX : cols[x];
                int p = at(src, row + c);
                if (yIndex < yOut.length) yOut[yIndex] = luma(p);
                if ((x & 1) != 0) continue;
                int c1 = cols == null ? (x + 1) * stepX : cols[x + 1];
                int p01 = at(src, row + c1), p10 = at(src, next + c), p11 = at(src, next + c1);
                byte cb = (byte) ((cb(p) + cb(p01) + cb(p10) + cb(p11) + 2) / 4);
                byte cr = (byte) ((cr(p) + cr(p01) + cr(p10) + cr(p11) + 2) / 4);
                int ui = chromaRow + (x / 2) * uPixel;
                if (ui < u.length) u[ui] = cb;
                if (v == null) {
                    if (ui + 1 < u.length) u[ui + 1] = cr;
                } else {
                    int vi = vRow + (x / 2) * vPixel;
                    if (vi < v.length) v[vi] = cr;
                }
            }
        }
    }

    /** Scales every channel of [pixels] by [scale]. */
    public static void scale(int[] pixels, float scale) {
        byte[] map = new byte[256];
        for (int i = 0; i < 256; i++) map[i] = (byte) Math.max(0, Math.min(255, (int) (i * scale)));
        for (int i = 0; i < pixels.length; i++) {
            int p = pixels[i];
            pixels[i] = 0xFF000000 | ((map[(p >> 16) & 0xFF] & 0xFF) << 16)
                | ((map[(p >> 8) & 0xFF] & 0xFF) << 8) | (map[p & 0xFF] & 0xFF);
        }
    }

    private static int at(int[] src, int i) {
        return i >= 0 && i < src.length ? src[i] : 0;
    }

    private static byte luma(int p) {
        return (byte) (((47 * ((p >> 16) & 0xFF) + 157 * ((p >> 8) & 0xFF) + 16 * (p & 0xFF) + 128) >> 8) + 16);
    }

    private static int cb(int p) {
        return ((-26 * ((p >> 16) & 0xFF) - 86 * ((p >> 8) & 0xFF) + 112 * (p & 0xFF) + 128) >> 8) + 128;
    }

    private static int cr(int p) {
        return ((112 * ((p >> 16) & 0xFF) - 102 * ((p >> 8) & 0xFF) - 10 * (p & 0xFF) + 128) >> 8) + 128;
    }
}
