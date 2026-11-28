package com.notloc.tilegrid;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.awt.image.ColorModel;

/**
 * The grid as a list of screen pixels with their strength, blended straight into the game's frame
 * buffer. Per frame this only touches the pixels the lines cover (a few percent of the screen),
 * instead of blending a whole off-screen image over the game.
 */
final class TileGridRaster {
    static final int MODE_PREMULTIPLIED = 0; // GPU plugin buffer (alpha premultiplied)
    static final int MODE_ALPHA = 1; // buffer with plain alpha
    static final int MODE_OPAQUE = 2; // no alpha channel

    private int width;
    private int height;
    int[] idx = new int[4096];
    int[] alpha = new int[4096];
    int count;
    boolean sorted; // pixels in row order (done lazily, only once the grid holds still)

    /** Which blend to use for the frame buffer image, or -1 if it can't be written directly. */
    static int modeFor(java.awt.Image image) {
        if (!(image instanceof BufferedImage)) {
            return -1;
        }
        BufferedImage b = (BufferedImage) image;
        int t = b.getType();
        if (t == BufferedImage.TYPE_INT_ARGB_PRE) {
            return MODE_PREMULTIPLIED;
        }
        if (t == BufferedImage.TYPE_INT_ARGB) {
            return MODE_ALPHA;
        }
        if (t == BufferedImage.TYPE_INT_RGB) {
            return MODE_OPAQUE;
        }
        ColorModel cm = b.getColorModel();
        if (!(b.getRaster().getDataBuffer() instanceof java.awt.image.DataBufferInt)
                || cm.getPixelSize() != 32 && cm.getPixelSize() != 24) {
            return -1;
        }
        if (!cm.hasAlpha()) {
            return MODE_OPAQUE;
        }
        return cm.isAlphaPremultiplied() ? MODE_PREMULTIPLIED : MODE_ALPHA;
    }

    void begin(int w, int h) {
        width = w;
        height = h;
        count = 0;
        sorted = false;
    }

    private void ensure(int extra) {
        if (count + extra > idx.length) {
            int n = Math.max(idx.length * 2, count + extra);
            idx = java.util.Arrays.copyOf(idx, n);
            alpha = java.util.Arrays.copyOf(alpha, n);
        }
    }

    /**
     * A 1-pixel Bresenham line from (x0,y0) up to but not including (x1,y1), repeated side by side
     * for thicker lines. Leaving out the end pixel means grid segments that meet at a corner don't
     * cover the same pixel twice (vertical segments also skip their first pixel), so no per-pixel
     * bookkeeping is needed.
     */
    void line(int x0, int y0, int x1, int y1, int a, int thickness, boolean skipFirst, Rectangle clip) {
        int cx0 = Math.max(clip.x, 0);
        int cy0 = Math.max(clip.y, 0);
        int cx1 = Math.min(clip.x + clip.width, width);
        int cy1 = Math.min(clip.y + clip.height, height);
        if (Math.max(x0, x1) < cx0 || Math.min(x0, x1) >= cx1
                || Math.max(y0, y1) < cy0 || Math.min(y0, y1) >= cy1) {
            return;
        }
        int adx = Math.abs(x1 - x0);
        int ady = Math.abs(y1 - y0);
        boolean steep = ady > adx;
        int steps = Math.max(adx, ady);
        if (steps > 20000) {
            return;
        }
        ensure((steps + 1) * thickness);
        int from = -(thickness - 1) / 2;
        int sx = x0 < x1 ? 1 : -1;
        int sy = y0 < y1 ? 1 : -1;
        for (int o = from; o < from + thickness; o++) {
            int ax = x0 + (steep ? o : 0);
            int ay = y0 + (steep ? 0 : o);
            int err = adx - ady;
            for (int s = 0; s < steps; s++) {
                if ((s > 0 || !skipFirst) && ax >= cx0 && ay >= cy0 && ax < cx1 && ay < cy1) {
                    idx[count] = ay * width + ax;
                    alpha[count] = a;
                    count++;
                }
                int e2 = 2 * err;
                if (e2 >= -ady) {
                    err -= ady;
                    ax += sx;
                }
                if (e2 <= adx) {
                    err += adx;
                    ay += sy;
                }
            }
        }
    }

    private int[] rowStart = new int[0];
    private int[] tmpIdx = new int[0];
    private int[] tmpAlpha = new int[0];

    /**
     * Put the pixels in row order (a counting sort on the row, linear time), so blending walks the
     * frame buffer front to back instead of jumping around.
     */
    void finish() {
        if (rowStart.length < height + 1) {
            rowStart = new int[height + 1];
        } else {
            java.util.Arrays.fill(rowStart, 0, height + 1, 0);
        }
        if (tmpIdx.length < idx.length) {
            tmpIdx = new int[idx.length];
            tmpAlpha = new int[idx.length];
        }
        for (int k = 0; k < count; k++) {
            rowStart[idx[k] / width + 1]++;
        }
        for (int y = 0; y < height; y++) {
            rowStart[y + 1] += rowStart[y];
        }
        for (int k = 0; k < count; k++) {
            int at = rowStart[idx[k] / width]++;
            tmpIdx[at] = idx[k];
            tmpAlpha[at] = alpha[k];
        }
        int[] t = idx;
        idx = tmpIdx;
        tmpIdx = t;
        t = alpha;
        alpha = tmpAlpha;
        tmpAlpha = t;
        sorted = true;
    }

    private final int[] srcPre = new int[256];
    private final int[] srcRb = new int[256];
    private final int[] srcG = new int[256];
    private int tableRgb = -1;

    /** Blend the grid colour (rgb, no alpha) into the frame buffer pixels. */
    void blend(int[] pixels, int rgb, int mode) {
        int sr = (rgb >> 16) & 0xFF;
        int sg = (rgb >> 8) & 0xFF;
        int sb = rgb & 0xFF;
        if (tableRgb != rgb) {
            // the source colour at every strength, worked out once
            for (int a = 0; a < 256; a++) {
                srcPre[a] = (a << 24) | (div255(sr * a) << 16) | (div255(sg * a) << 8) | div255(sb * a);
                srcRb[a] = (rgb & 0x00FF00FF) * a;
                srcG[a] = (rgb & 0x0000FF00) * a;
            }
            tableRgb = rgb;
        }
        int n = Math.min(count, idx.length);
        int len = pixels.length;
        if (mode == MODE_PREMULTIPLIED) {
            for (int k = 0; k < n; k++) {
                int i = idx[k];
                if (i >= len) {
                    continue;
                }
                int a = alpha[k];
                int inv = 256 - a;
                int d = pixels[i];
                // two channels at a time: (R,B) and (A,G)
                int rb = (((d & 0x00FF00FF) * inv) >>> 8) & 0x00FF00FF;
                int ag = (((d >>> 8) & 0x00FF00FF) * inv) & 0xFF00FF00;
                pixels[i] = srcPre[a] + (ag | rb);
            }
        } else if (mode == MODE_OPAQUE) {
            for (int k = 0; k < n; k++) {
                int i = idx[k];
                if (i >= len) {
                    continue;
                }
                int a = alpha[k];
                int inv = 255 - a;
                int d = pixels[i];
                int rb = ((srcRb[a] + (d & 0x00FF00FF) * inv) >>> 8) & 0x00FF00FF;
                int g = ((srcG[a] + (d & 0x0000FF00) * inv) >>> 8) & 0x0000FF00;
                pixels[i] = (d & 0xFF000000) | rb | g;
            }
        } else {
            for (int k = 0; k < n; k++) {
                int i = idx[k];
                if (i >= len) {
                    continue;
                }
                int a = alpha[k];
                int inv = 255 - a;
                int d = pixels[i];
                int da = d >>> 24;
                int dw = div255(da * inv); // destination's remaining weight
                int oa = a + dw;
                if (oa == 0) {
                    continue;
                }
                int or = (sr * a + ((d >> 16) & 0xFF) * dw) / oa;
                int og = (sg * a + ((d >> 8) & 0xFF) * dw) / oa;
                int ob = (sb * a + (d & 0xFF) * dw) / oa;
                pixels[i] = (oa << 24) | (or << 16) | (og << 8) | ob;
            }
        }
    }

    private static int div255(int x) {
        return (x + 1 + (x >> 8)) >> 8;
    }
}

