package com.newtube.mobile.modesty;

import android.graphics.Rect;
import android.media.Image;

import java.nio.ByteBuffer;

/**
 * A decoded YUV 4:2:0 frame read as the upright picture the player shows: {@code rotation} is the
 * video's clockwise rotation, {@link #width} x {@link #height} are upright. BT.601, no copy.
 */
final class Yuv implements Frame {
    final int width, height;
    private final int rotation, storedW, storedH, left, top, yRow, yPix, uvRow, uvPix;
    private final ByteBuffer y, u, v;

    Yuv(Image image, int rotation) {
        Rect crop = image.getCropRect();
        Image.Plane[] p = image.getPlanes();
        this.rotation = (rotation % 360 + 360) % 360;
        storedW = crop.width();
        storedH = crop.height();
        boolean turned = this.rotation % 180 != 0;
        width = turned ? storedH : storedW;
        height = turned ? storedW : storedH;
        left = crop.left;
        top = crop.top;
        y = p[0].getBuffer();
        u = p[1].getBuffer();
        v = p[2].getBuffer();
        yRow = p[0].getRowStride();
        yPix = p[0].getPixelStride();
        uvRow = p[1].getRowStride();
        uvPix = p[1].getPixelStride();
    }

    @Override
    public int width() { return width; }

    @Override
    public int height() { return height; }

    /** 0xRRGGBB at upright pixel ({@code x}, {@code y}), clamped to the frame. */
    @Override
    public int rgb(int x, int y) {
        int at = stored(x, y);
        int sx = left + (at >>> 16), sy = top + (at & 0xFFFF);
        float yy = this.y.get(sy * yRow + sx * yPix) & 0xFF;
        int c = (sy / 2) * uvRow + (sx / 2) * uvPix;
        float uu = (u.get(c) & 0xFF) - 128f, vv = (v.get(c) & 0xFF) - 128f;
        return clamp(yy + 1.402f * vv) << 16 | clamp(yy - 0.344f * uu - 0.714f * vv) << 8 | clamp(yy + 1.772f * uu);
    }

    /** Brightness 0..255 at upright pixel ({@code x}, {@code y}). */
    int luma(int x, int y) {
        int at = stored(x, y);
        return this.y.get((top + (at & 0xFFFF)) * yRow + (left + (at >>> 16)) * yPix) & 0xFF;
    }

    /** The stored pixel for an upright one, as x << 16 | y. */
    private int stored(int x, int y) {
        x = Math.max(0, Math.min(width - 1, x));
        y = Math.max(0, Math.min(height - 1, y));
        return stored(rotation, x, y, storedW, storedH);
    }

    static int stored(int rotation, int x, int y, int storedW, int storedH) {
        switch (rotation) {
            case 90: return y << 16 | (storedH - 1 - x);
            case 180: return (storedW - 1 - x) << 16 | (storedH - 1 - y);
            case 270: return (storedW - 1 - y) << 16 | x;
            default: return x << 16 | y;
        }
    }

    private static int clamp(float c) { return c < 0 ? 0 : c > 255 ? 255 : (int) c; }
}
