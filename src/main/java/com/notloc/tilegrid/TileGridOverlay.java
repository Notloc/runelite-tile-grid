package com.notloc.tilegrid;

import java.awt.*;
import javax.inject.Inject;

import net.runelite.api.*;
import net.runelite.api.Point;
import net.runelite.api.coords.WorldPoint;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayLayer;
import net.runelite.client.ui.overlay.OverlayPosition;

import net.runelite.api.Client;
import net.runelite.api.coords.LocalPoint;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;

/**
 * Draws the grid by blending its line pixels straight into the client's frame buffer (see
 * TileGridRaster), so per frame only the pixels the lines cover are touched. If the frame buffer
 * can't be written directly (unknown pixel format or a non-translation transform), it falls back to
 * the off-screen image path, which only clears, recolours and blends the area the grid covers.
 */
class TileGridOverlay extends Overlay {
    private final Client client;
    private final TileGridConfig config;

    private BufferedImage _bufferedImage;
    // area of the fallback image the last grid covered (x1/y1 exclusive); empty when bx1 <= bx0
    private int bx0, by0, bx1, by1;
    // direct mode: the grid as a pixel list blended straight into the game's frame buffer
    private final TileGridRaster raster = new TileGridRaster();

    private static final int UNWALKABLE_MASK =
                CollisionDataFlag.BLOCK_MOVEMENT_FULL |
                CollisionDataFlag.BLOCK_MOVEMENT_FLOOR |
                CollisionDataFlag.BLOCK_MOVEMENT_OBJECT |
                CollisionDataFlag.BLOCK_MOVEMENT_FLOOR_DECORATION;

    @Inject
    private TileGridOverlay(Client client, TileGridConfig config) {
        this.client = client;
        this.config = config;
        setPosition(OverlayPosition.DYNAMIC);
        setLayer(OverlayLayer.ABOVE_SCENE);
        setPriority(PRIORITY_LOW);
    }

    private BufferedImage getBufferedImage() {
        if (_bufferedImage == null || _bufferedImage.getWidth() != client.getCanvas().getWidth() || _bufferedImage.getHeight() != client.getCanvas().getHeight()) {
            _bufferedImage = new BufferedImage(client.getCanvas().getWidth(), client.getCanvas().getHeight(), BufferedImage.TYPE_INT_ARGB);
            bx1 = bx0; // nothing drawn in the new image
        }
        return _bufferedImage;
    }

    @Override
    public Dimension render(Graphics2D graphics) {
        Player player = client.getLocalPlayer();
        WorldView wv = client.getTopLevelWorldView();
        if (wv == null) {
            return null;
        }

        WorldPoint wPos = player.getWorldLocation();
        LocalPoint truePos = LocalPoint.fromWorld(wv, wPos);
        LocalPoint smoothPos = player.getLocalLocation();
        if (truePos == null) {
            return null;
        }

        final int playerTrueX = truePos.getX();
        final int playerTrueY = truePos.getY();
        final int playerSmoothX = smoothPos.getX();
        final int playerSmoothY = smoothPos.getY();
        final int plane = player.getWorldLocation().getPlane();

        // can we write straight into the frame buffer? (plain translation only, known pixel format)
        BufferProvider bp = client.getBufferProvider();
        int directMode = -1;
        if (bp instanceof MainBufferProvider && bp.getPixels() != null) {
            directMode = TileGridRaster.modeFor(((MainBufferProvider) bp).getImage());
        }
        java.awt.geom.AffineTransform tf = graphics.getTransform();
        if ((tf.getType() & ~java.awt.geom.AffineTransform.TYPE_TRANSLATION) != 0) {
            directMode = -1;
        }
        int tx = (int) Math.round(tf.getTranslateX());
        int ty = (int) Math.round(tf.getTranslateY());
        Rectangle clip = graphics.getClipBounds();
        if (clip == null) {
            clip = new Rectangle(0, 0, client.getCanvas().getWidth(), client.getCanvas().getHeight());
        }

        int[][] collisionData = null;
        boolean doWalkableCheck = config.doWalkableCheck();
        boolean reachableOnly = config.reachableOnly();
        if (doWalkableCheck || reachableOnly) {
            CollisionData[] collisionDataList = wv.getCollisionMaps();
            if (collisionDataList != null && plane >= 0 && plane < collisionDataList.length) {
                collisionData = collisionDataList[plane].getFlags();
            } else {
                doWalkableCheck = false;
                reachableOnly = false;
            }
        }

        int renderRadius = config.gridDistance();
        if (reachableOnly) {
            updateReachable(collisionData, playerTrueX >> 7, playerTrueY >> 7, plane);
        }
        int lineCount = (renderRadius * 2 + 1) * renderRadius * 2;

        // Xs
        int[] hLineXs = new int[lineCount * 2];
        int[] hLineYs = new int[lineCount * 2];
        float[] hDists = new float[lineCount];

        int xi = 0;
        int yi = 0;
        int di = 0;
        boolean previousTileBlocked;
        for (int x = -renderRadius; x <= renderRadius; x++) {
            int xP = (playerTrueX + x*128);
            int tileX = xP / 128;

            previousTileBlocked = true;
            for (int y = -renderRadius+1; y <= renderRadius; y++) {
                int yP = (playerTrueY + y*128);
                int tileY = yP / 128;

                boolean isBlocked = false;
                if (doWalkableCheck && tileX >= 5 && tileX < 99 && tileY >= 5 && tileY < 99) {
                    int collisionMask = collisionData[tileX][tileY];
                    isBlocked = (collisionMask & UNWALKABLE_MASK) != 0;
                }
                if (reachableOnly && !isShown(tileX, tileY)) {
                    isBlocked = true;
                }
                int correction = isBlocked ? 1 : 0;

                if (isBlocked && previousTileBlocked) {
                    hLineXs[xi] = Integer.MIN_VALUE;
                    hLineXs[xi+1] = Integer.MIN_VALUE;
                    hLineYs[yi] = Integer.MIN_VALUE;
                    hLineYs[yi+1] = Integer.MIN_VALUE;
                } else {
                    hLineXs[xi]   = xP - 64;
                    hLineXs[xi+1] = xP + 63;

                    hLineYs[yi]   = yP - 64 - correction;
                    hLineYs[yi+1] = yP - 64 - correction;

                    float xDist = (xP - playerSmoothX) / 128f;
                    float yDist = (yP - 64 - playerSmoothY) / 128f;
                    hDists[di] = xDist * xDist + yDist * yDist;
                }

                previousTileBlocked = isBlocked;
                xi += 2;
                yi += 2;
                di += 1;
            }
        }

        // Vertical Lines
        int[] vLineXs = new int[lineCount * 2];
        int[] vLineYs = new int[lineCount * 2];
        float[] vDists = new float[lineCount];

        xi = 0;
        yi = 0;
        di = 0;
        for (int y = -renderRadius; y <= renderRadius; y++) {
            int yP = (playerTrueY + y*128);
            int tileY = yP / 128;

            previousTileBlocked = true;
            for (int x = -renderRadius+1; x <= renderRadius; x++) {
                int xP = (playerTrueX + x*128);
                int tileX = xP / 128;

                boolean isBlocked = false;
                if (doWalkableCheck && tileX >= 5 && tileX < 99 && tileY >= 5 && tileY < 99) {
                    int collisionMask = collisionData[tileX][tileY];
                    isBlocked = (collisionMask & UNWALKABLE_MASK) != 0;
                }
                if (reachableOnly && !isShown(tileX, tileY)) {
                    isBlocked = true;
                }

                // Used to move the calculation onto the edge of the previous tile
                // This way, a walkable tile next to an unwalkable tile with a large height difference
                // (i.e. a bridges), will have all its sides rendered at bridge level, instead of some at water level.
                int correction = isBlocked ? 1 : 0;

                if (isBlocked && previousTileBlocked) {
                    vLineXs[xi] = Integer.MIN_VALUE;
                    vLineXs[xi+1] = Integer.MIN_VALUE;

                    vLineYs[yi] = Integer.MIN_VALUE;
                    vLineYs[yi+1] = Integer.MIN_VALUE;
                } else {
                    vLineXs[xi]   = xP - 64 - correction;
                    vLineXs[xi+1] = xP - 64 - correction;

                    vLineYs[yi]   = yP - 64;
                    vLineYs[yi+1] = yP + 63;

                    float xDist = (xP - 64 - playerSmoothX) / 128f;
                    float yDist = (yP - playerSmoothY) / 128f;
                    vDists[di] = xDist * xDist + yDist * yDist;
                }

                previousTileBlocked = isBlocked;
                xi += 2;
                yi += 2;
                di += 1;
            }
        }

        Point[] hPoints = BulkPerspective.getCanvasTilePoints(client, wv, hLineXs, hLineYs, plane);
        Point[] vPoints = BulkPerspective.getCanvasTilePoints(client, wv, vLineXs, vLineYs, plane);

        if (directMode >= 0) {
            boolean isOverworld = WorldPoint.getMirrorPoint(wPos, true).getY() < Constants.OVERWORLD_MAX_Y;
            Color realColor = isOverworld ? config.overworldGridColor() : config.otherGridColor();
            // the clip and points are in graphics space; the buffer is in device space
            Rectangle devClip = new Rectangle(clip.x + tx, clip.y + ty, clip.width, clip.height);
            raster.begin(bp.getWidth(), bp.getHeight(), config.lineThickness());
            rasterLines(realColor.getAlpha(), hDists, hPoints, tx, ty, devClip);
            rasterLines(realColor.getAlpha(), vDists, vPoints, tx, ty, devClip);
            raster.blend(bp.getPixels(), realColor.getRGB() & 0x00FFFFFF, directMode);
            return null;
        }

        {
            BufferedImage bufferedImage = getBufferedImage();
            Graphics2D bufferedGraphics = bufferedImage.createGraphics();

            boolean isOverworld = WorldPoint.getMirrorPoint(wPos, true).getY() < Constants.OVERWORLD_MAX_Y;
            Color realColor = isOverworld ? config.overworldGridColor() : config.otherGridColor();
            int alpha = realColor.getAlpha();

            // Intentionally write the ALPHA into BLUE
            Color alphaColor = new Color(0, 0, realColor.getAlpha(), 255);
            // Isolate the color, with no alpha
            int rgbInt = realColor.getRGB() & 0x00FFFFFF;

            bufferedGraphics.setColor(alphaColor);
            bufferedGraphics.setStroke(new BasicStroke(config.lineThickness()));

            int width = bufferedImage.getWidth();
            int height = bufferedImage.getHeight();

            // the rectangle the new grid covers
            int pad = config.lineThickness() + 2;
            int nx0 = Integer.MAX_VALUE, ny0 = Integer.MAX_VALUE, nx1 = Integer.MIN_VALUE, ny1 = Integer.MIN_VALUE;
            for (Point[] pts : new Point[][] {hPoints, vPoints}) {
                for (int i = 0; i + 1 < pts.length; i += 2) {
                    Point p1 = pts[i];
                    Point p2 = pts[i + 1];
                    if (p1 == null || p2 == null) {
                        continue;
                    }
                    nx0 = Math.min(nx0, Math.min(p1.getX(), p2.getX()));
                    ny0 = Math.min(ny0, Math.min(p1.getY(), p2.getY()));
                    nx1 = Math.max(nx1, Math.max(p1.getX(), p2.getX()));
                    ny1 = Math.max(ny1, Math.max(p1.getY(), p2.getY()));
                }
            }
            nx0 = Math.max(0, nx0 - pad);
            ny0 = Math.max(0, ny0 - pad);
            nx1 = Math.min(width, nx1 + pad + 1);
            ny1 = Math.min(height, ny1 + pad + 1);

            // wipe what the last grid left behind, then draw the new one
            clearRect(bufferedImage, bx0, by0, bx1, by1);
            if (nx1 > nx0 && ny1 > ny0) {
                bufferedGraphics.setClip(nx0, ny0, nx1 - nx0, ny1 - ny0);
                drawLines(bufferedGraphics, alpha, hDists, hPoints, width, height);
                drawLines(bufferedGraphics, alpha, vDists, vPoints, width, height);
                applyColorAndAlpha(bufferedImage, rgbInt, nx0, ny0, nx1, ny1);
                bx0 = nx0;
                by0 = ny0;
                bx1 = nx1;
                by1 = ny1;
            } else {
                bx1 = bx0;
            }
            bufferedGraphics.dispose();
            blit(graphics);
        }

        return null;
    }

    // reachable-area check: tiles you can walk to from your tile (searched over the whole loaded scene),
    // plus blocked tiles right next to them that aren't behind a wall (bank booths, rocks, counters...).
    // Only recomputed when the game tick, your tile or your plane changes, not every frame.
    private int size;
    private boolean[] reach = new boolean[0];
    private boolean[] shown = new boolean[0];
    private int[] queue = new int[0];
    private int lastTick = -1;
    private int lastX = -1;
    private int lastY = -1;
    private int lastPlane = -1;

    private boolean isShown(int x, int y) {
        return x >= 0 && y >= 0 && x < size && y < size && shown[x * size + y];
    }

    private static boolean solid(int[][] f, int x, int y) {
        return (f[x][y] & UNWALKABLE_MASK) != 0;
    }

    // no wall on either side of the edge between (x, y) and (x + dx, y + dy); dx, dy is one cardinal step
    private static boolean edgeOpen(int[][] f, int x, int y, int dx, int dy) {
        int from;
        int to;
        if (dy == 1) {
            from = CollisionDataFlag.BLOCK_MOVEMENT_NORTH;
            to = CollisionDataFlag.BLOCK_MOVEMENT_SOUTH;
        } else if (dy == -1) {
            from = CollisionDataFlag.BLOCK_MOVEMENT_SOUTH;
            to = CollisionDataFlag.BLOCK_MOVEMENT_NORTH;
        } else if (dx == 1) {
            from = CollisionDataFlag.BLOCK_MOVEMENT_EAST;
            to = CollisionDataFlag.BLOCK_MOVEMENT_WEST;
        } else {
            from = CollisionDataFlag.BLOCK_MOVEMENT_WEST;
            to = CollisionDataFlag.BLOCK_MOVEMENT_EAST;
        }
        return (f[x][y] & from) == 0 && (f[x + dx][y + dy] & to) == 0;
    }

    private static final int BORDER = 5;
    private static final int[] DX = {0, 1, 0, -1};
    private static final int[] DY = {1, 0, -1, 0};

    private void updateReachable(int[][] f, int px, int py, int plane) {
        int tick = client.getTickCount();
        if (tick == lastTick && px == lastX && py == lastY && plane == lastPlane) {
            return;
        }
        lastTick = tick;
        lastX = px;
        lastY = py;
        lastPlane = plane;
        computeShown(f, px, py);
    }

    private void computeShown(int[][] f, int px, int py) {
        int n = f == null || f.length == 0 ? 0 : Math.min(f.length, f[0].length);
        if (n != size || reach.length != n * n) {
            size = n;
            reach = new boolean[n * n];
            shown = new boolean[n * n];
            queue = new int[n * n];
        }
        java.util.Arrays.fill(reach, false);
        java.util.Arrays.fill(shown, false);
        if (n <= 2 * BORDER || px < BORDER || py < BORDER || px >= n - BORDER || py >= n - BORDER) {
            java.util.Arrays.fill(shown, true); // can't tell: show everything
            return;
        }
        int head = 0;
        int tail = 0;
        reach[px * n + py] = true;
        queue[tail++] = px * n + py;
        while (head < tail) {
            int t = queue[head++];
            int x = t / n;
            int y = t % n;
            for (int d = 0; d < 4; d++) {
                int nx = x + DX[d];
                int ny = y + DY[d];
                // the outer 5 tiles of the scene have no reliable collision data (all zeros), so a search
                // through them can walk around coastlines and walls; stay inside, like Walkable Area Only does
                if (nx < BORDER || ny < BORDER || nx >= n - BORDER || ny >= n - BORDER) {
                    continue;
                }
                int nt = nx * n + ny;
                if (!reach[nt] && !solid(f, nx, ny) && edgeOpen(f, x, y, DX[d], DY[d])) {
                    reach[nt] = true;
                    queue[tail++] = nt;
                }
            }
        }
        // reachable tiles, plus blocked tiles directly next to them with no wall in between
        for (int i = 0; i < tail; i++) {
            int t = queue[i];
            shown[t] = true;
            int x = t / n;
            int y = t % n;
            for (int d = 0; d < 4; d++) {
                int nx = x + DX[d];
                int ny = y + DY[d];
                if (nx >= 0 && ny >= 0 && nx < n && ny < n && solid(f, nx, ny)
                        && edgeOpen(f, x, y, DX[d], DY[d])) {
                    shown[nx * n + ny] = true;
                }
            }
        }
    }

    private void drawLines(Graphics2D bufferedGraphics, int alpha, float[] distances, Point[] points, int w, int h) {
        boolean doFadeOut = config.doFadeOut();
        int fadeOutDistanceSqr = config.fadeOutDistance() * config.fadeOutDistance();
        double fadeOutTaper = config.fadeOutTaper() * config.fadeOutTaper();

        for (int i = 0; i < points.length; i+=2) {
            Point p1 = points[i];
            Point p2 = points[i + 1];
            if (p1 != null && p2 != null && inBounds(p1, p2, w, h)) {
                if (doFadeOut) {
                    double dist = (distances[i / 2] - fadeOutDistanceSqr) / fadeOutTaper;
                    if (dist <= 1) {
                        dist = 1;
                    }
                    int a = (int) (alpha / dist);
                    if (a <= 0) {
                        continue; // faded out completely, don't draw it
                    }
                    bufferedGraphics.setColor(new Color(0, 0, a, 255));
                }
                bufferedGraphics.drawLine(p1.getX(), p1.getY(), p2.getX(), p2.getY());
            }
        }
    }

    // same strength per line as drawLines(), but into the pixel list
    private void rasterLines(int alpha, float[] distances, Point[] points, int tx, int ty, Rectangle clip) {
        boolean doFadeOut = config.doFadeOut();
        int fadeOutDistanceSqr = config.fadeOutDistance() * config.fadeOutDistance();
        double fadeOutTaper = config.fadeOutTaper() * config.fadeOutTaper();
        for (int i = 0; i + 1 < points.length; i += 2) {
            Point p1 = points[i];
            Point p2 = points[i + 1];
            if (p1 == null || p2 == null) {
                continue;
            }
            int a = alpha;
            if (doFadeOut) {
                double dist = (distances[i / 2] - fadeOutDistanceSqr) / fadeOutTaper;
                if (dist <= 1) {
                    dist = 1;
                }
                a = (int) (alpha / dist);
            }
            if (a < 3) {
                continue; // under ~1% strength: can't be seen, don't spend time on it
            }
            raster.line(p1.getX() + tx, p1.getY() + ty, p2.getX() + tx, p2.getY() + ty, a, clip);
        }
    }

    private static boolean inBounds(Point p1, Point p2, int w, int h) {
        boolean xVisible = p1.getX() >= 0 || p1.getX() <= w || p2.getX() >= 0 || p2.getX() <= w;
        boolean yVisible = p1.getY() >= 0 || p1.getY() <= h || p2.getY() >= 0 || p2.getY() <= h;
        return xVisible && yVisible;
    }

    private void blit(Graphics2D graphics) {
        if (bx1 <= bx0 || by1 <= by0) {
            return;
        }
        graphics.drawImage(_bufferedImage, bx0, by0, bx1, by1, bx0, by0, bx1, by1, null);
    }

    // Shifts the image data into the desired format, inside the rectangle only.
    // B becomes A and RGB is injected
    private static void applyColorAndAlpha(BufferedImage image, int rgb, int x0, int y0, int x1, int y1) {
        int[] pixels = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
        int w = image.getWidth();
        for (int y = y0; y < y1; y++) {
            int row = y * w;
            for (int i = row + x0; i < row + x1; i++) {
                int pixel = pixels[i];
                if (pixel == 0) {
                    continue;
                }
                // alpha 0 (faded out completely) stays empty so it isn't blended at all
                pixels[i] = (pixel & 0xFF) == 0 ? 0 : (pixel << 24) | rgb;
            }
        }
    }

    private static void clearRect(BufferedImage image, int x0, int y0, int x1, int y1) {
        if (x1 <= x0 || y1 <= y0) {
            return;
        }
        int[] pixels = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
        int w = image.getWidth();
        for (int y = y0; y < y1; y++) {
            java.util.Arrays.fill(pixels, y * w + x0, y * w + x1, 0);
        }
    }
}
