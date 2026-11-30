package com.newtube.mobile.modesty;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Faces found by {@link FaceAnalyzer}, by media time, for {@link CensorEffect} to cover.
 *
 * <p>Boxes are normalized to the upright frame, top-left origin: {@code x1, y1, x2, y2} per face.
 * One contiguous analyzed range [{@code fromUs}, {@code untilUs}] is kept; a frame outside it is
 * not known to be safe, so {@link #boxesAt} returns {@link #ALL} and the whole frame is covered.
 */
public final class FaceTimeline {
    /** "Cover the whole frame": the time isn't analyzed yet. */
    public static final float[] ALL = new float[0];
    static final float[] NONE = new float[0];
    /** A face covers frames this far before and after each sample that found it. */
    static final long SPAN_US = 300_000;
    /** Box growth on each side, as a fraction of its size. */
    static final float PAD = 0.25f;
    /** Seeking further than this past the analyzed range restarts the analyzer there. */
    static final long RESTART_AHEAD_US = 10_000_000;
    /**
     * ...or this far before it. Closer than that is the gap the analyzer leaves when it jumps
     * ahead to catch up, which playback reaches on its own.
     */
    static final long RESTART_BEHIND_US = 3_000_000;

    private final TreeMap<Long, float[]> samples = new TreeMap<>();
    private long fromUs = Long.MAX_VALUE, untilUs = Long.MIN_VALUE;
    private volatile long lastDrawnUs;
    private volatile long wantedUs = -1;

    /** The analyzer starts (again) at {@code startUs}; earlier samples stay but no longer count. */
    public synchronized void restart(long startUs) {
        fromUs = startUs;
        untilUs = startUs - 1;
        wantedUs = -1;
    }

    /** A sampled frame and its faces (possibly none); everything up to it is analyzed. */
    public synchronized void add(long timeUs, float[] boxes) {
        samples.put(timeUs, boxes);
        if (timeUs < fromUs) fromUs = timeUs;
        if (timeUs > untilUs) untilUs = timeUs;
    }

    /**
     * Boxes to cover at {@code timeUs}: every face sampled within {@link #SPAN_US}, padded; or
     * {@link #ALL} when the time isn't analyzed. Also records what is being drawn, for the analyzer.
     */
    public synchronized float[] boxesAt(long timeUs) {
        lastDrawnUs = timeUs;
        if (timeUs < fromUs || timeUs > untilUs + SPAN_US) {
            if (timeUs < fromUs - RESTART_BEHIND_US || timeUs > untilUs + RESTART_AHEAD_US) wantedUs = timeUs;
            return ALL;
        }
        List<float[]> out = new ArrayList<>();
        for (Map.Entry<Long, float[]> e : samples.subMap(timeUs - SPAN_US, true, timeUs + SPAN_US, true).entrySet()) {
            float[] b = e.getValue();
            for (int i = 0; i + 3 < b.length; i += 4) {
                float w = b[i + 2] - b[i], h = b[i + 3] - b[i + 1];
                merge(out, new float[] {Math.max(0f, b[i] - w * PAD), Math.max(0f, b[i + 1] - h * PAD),
                        Math.min(1f, b[i + 2] + w * PAD), Math.min(1f, b[i + 3] + h * PAD)});
            }
        }
        if (out.isEmpty()) return NONE;
        float[] result = new float[4 * out.size()];
        for (int i = 0; i < out.size(); i++) System.arraycopy(out.get(i), 0, result, 4 * i, 4);
        return result;
    }

    /** Adds {@code box}, joining it with every box it overlaps (one face over nearby samples is one box). */
    private static void merge(List<float[]> boxes, float[] box) {
        for (int i = 0; i < boxes.size(); i++) {
            float[] o = boxes.get(i);
            if (box[0] <= o[2] && o[0] <= box[2] && box[1] <= o[3] && o[1] <= box[3]) {
                boxes.remove(i);
                merge(boxes, new float[] {Math.min(box[0], o[0]), Math.min(box[1], o[1]),
                        Math.max(box[2], o[2]), Math.max(box[3], o[3])});
                return;
            }
        }
        boxes.add(box);
    }

    /** The newest frame time the effect drew, for keeping the analyzer a bounded distance ahead. */
    long lastDrawnUs() { return lastDrawnUs; }

    /** A time the effect needed that the analyzer isn't heading to (a seek), or -1. */
    long takeWanted() {
        long t = wantedUs;
        wantedUs = -1;
        return t;
    }

    synchronized long untilUs() { return untilUs; }
}
