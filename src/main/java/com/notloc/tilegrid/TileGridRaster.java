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
    // per screen pixel: its position in the list + 1 this frame (0 = not drawn yet), so a pixel
    // covered by several lines is blended once, with the strength of the last line drawn over it
    // (the same as the old image, where later lines overwrote earlier ones)
    private int[] slot = new int[0];
    private int thickness = 1;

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

    void begin(int w, int h, int thickness) {
        if (slot.length != w * h) {
            slot = new int[w * h];
        } else {
            for (int k = 0; k < count; k++) {
                slot[idx[k]] = 0;
            }
        }
        width = w;
        height = h;
        count = 0;
        this.thickness = Math.max(1, thickness);
    }

    /**
     * Covers the same pixels as Graphics2D.drawLine with a BasicStroke of the line thickness: a
     * 1-pixel line with both ends included, or for thicker lines a square-capped rectangle.
     */
    void line(int x0, int y0, int x1, int y1, int a, Rectangle clip) {
        if (thickness > 1) {
            thick(x0, y0, x1, y1, a, clip);
            return;
        }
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
        int steps = Math.max(adx, ady);
        if (steps > 20000) {
            return;
        }
        int sx = x0 < x1 ? 1 : -1;
        int sy = y0 < y1 ? 1 : -1;
        int ax = x0;
        int ay = y0;
        int err = adx - ady;
        for (int s = 0; s <= steps; s++) {
            if (ax >= cx0 && ay >= cy0 && ax < cx1 && ay < cy1) {
                put(ay * width + ax, a);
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

    /**
     * A thick line as Java2D fills it: a rectangle around the line, extended by half the width at
     * both ends (square caps), covering the pixels whose centres fall inside. The 0.25 shift is
     * Java2D's stroke normalisation; with it the result matches drawLine pixel for pixel.
     */
    private void thick(int x0, int y0, int x1, int y1, int a, Rectangle clip) {
        if (Math.abs(x1 - x0) > 20000 || Math.abs(y1 - y0) > 20000) {
            return;
        }
        double w = thickness / 2.0;
        double fx0 = x0 + 0.25, fy0 = y0 + 0.25, fx1 = x1 + 0.25, fy1 = y1 + 0.25;
        double dx = fx1 - fx0, dy = fy1 - fy0;
        double len = Math.sqrt(dx * dx + dy * dy);
        double ux, uy;
        if (len == 0) { ux = 1; uy = 0; } else { ux = dx / len; uy = dy / len; }
        double px = -uy * w, py = ux * w; // half width, sideways
        double ex = ux * w, ey = uy * w;  // square cap
        double[] cx = {fx0 - ex + px, fx1 + ex + px, fx1 + ex - px, fx0 - ex - px};
        double[] cy = {fy0 - ey + py, fy1 + ey + py, fy1 + ey - py, fy0 - ey - py};
        int cx0 = Math.max(clip.x, 0), cy0 = Math.max(clip.y, 0);
        int cx1 = Math.min(clip.x + clip.width, width), cy1 = Math.min(clip.y + clip.height, height);
        double minY = Math.min(Math.min(cy[0], cy[1]), Math.min(cy[2], cy[3]));
        double maxY = Math.max(Math.max(cy[0], cy[1]), Math.max(cy[2], cy[3]));
        int ys = Math.max(cy0, (int) Math.ceil(minY - 0.5));
        int ye = Math.min(cy1 - 1, (int) Math.ceil(maxY - 0.5) - 1);
        for (int y = ys; y <= ye; y++) {
            double sy = y + 0.5;
            double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
            for (int e = 0; e < 4; e++) {
                double ax = cx[e], ay = cy[e], bx = cx[(e + 1) & 3], by = cy[(e + 1) & 3];
                if ((ay <= sy && by > sy) || (by <= sy && ay > sy)) {
                    double xx = ax + (sy - ay) * (bx - ax) / (by - ay);
                    lo = Math.min(lo, xx);
                    hi = Math.max(hi, xx);
                }
            }
            if (lo > hi) continue;
            int xs = Math.max(cx0, (int) Math.ceil(lo - 0.5));
            int xe = Math.min(cx1 - 1, (int) Math.ceil(hi - 0.5) - 1);
            for (int x = xs; x <= xe; x++) {
                put(y * width + x, a);
            }
        }
    }

    private void put(int i, int a) {
        int s = slot[i];
        if (s != 0) {
            alpha[s - 1] = a; // the last line drawn wins, like drawing over it in the old image
            return;
        }
        if (count == idx.length) {
            idx = java.util.Arrays.copyOf(idx, count * 2);
            alpha = java.util.Arrays.copyOf(alpha, count * 2);
        }
        idx[count] = i;
        alpha[count] = a;
        count++;
        slot[i] = count;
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
                int rb = srcRb[a] + (d & 0x00FF00FF) * inv;
                int g = srcG[a] + (d & 0x0000FF00) * inv;
                pixels[i] = (d & 0xFF000000) | (div255(rb >>> 16) << 16)
                        | (div255(g >>> 8) << 8) | div255(rb & 0xFFFF);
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
