package com.newtube.mobile.modesty;

/** An upright picture the detectors read: a decoded video frame or a thumbnail. */
interface Frame {
    int width();

    int height();

    /** 0xRRGGBB at ({@code x}, {@code y}), clamped to the picture. */
    int rgb(int x, int y);
}
