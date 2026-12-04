package com.newtube.mobile.modesty;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;

/**
 * What {@link FaceAnalyzer} found, by media time, for {@link CensorRenderer} to cover.
 *
 * <p>Boxes are normalized to the upright frame, top-left origin: {@code x1, y1, x2, y2} per face.
 * One contiguous analyzed range [{@code fromUs}, {@code untilUs}] is kept; a frame outside it is
 * not known to be safe, so {@link #boxesAt} returns {@link #ALL} and the whole frame is covered.
 *
 * <p>Each face belongs to a track (the same face over nearby samples, matched by overlap). With
 * {@link #WOMEN} or {@link #MEN} a track is left uncovered only once its gender votes are settled and
 * only the other gender was read. Each sample still needs its own agreeing reading.
 *
 * <p>People found around the faces ({@link PersonDetector}) follow the one face in their head area,
 * or are covered when there is none or more than one. With {@link #nsfw}, a flagged frame covers
 * the whole picture from {@link #NSFW_BEFORE_US} before it to {@link #NSFW_AFTER_US} after.
 */
public final class FaceTimeline {
    /** "Cover the whole frame": the time isn't analyzed yet. */
    public static final float[] ALL = new float[0];
    static final float[] NONE = new float[0];
    /** Who gets covered (0: nobody, only indecent scenes). */
    public static final int EVERYONE = 1, WOMEN = 2, MEN = 3;
    /** How: the face, a box around the person, the person's outline, or the whole frame. */
    public static final int FACE = 0, BODY = 1, OUTLINE = 2, FRAME = 3;
    /** A flagged frame covers this long before and after it (Naqi's hysteresis). */
    static final long NSFW_BEFORE_US = 500_000, NSFW_AFTER_US = 1_500_000;
    /** Samples further behind the drawn frame are dropped (outlines are big); a seek back re-analyzes. */
    static final long KEEP_US = 30_000_000;
    /** A face covers frames this far before and after each sample that found it. */
    static final long SPAN_US = 300_000;
    /** Box growth on each side, as a fraction of its size: faces, and people (already loose boxes). */
    static final float PAD = 0.25f, BODY_PAD = 0.05f;
    /** Seeking further than this past the analyzed range restarts the analyzer there. */
    static final long RESTART_AHEAD_US = 10_000_000;
    /**
     * ...or this far before it. Closer than that is the gap the analyzer leaves when it jumps
     * ahead to catch up, which playback reaches on its own.
     */
    static final long RESTART_BEHIND_US = 3_000_000;
    /** Agreeing readings required to spare a live track. */
    static final int VOTE_CAP = 5;
    /** A face joins the track whose last box it overlaps at least this much (IoU). */
    static final float MATCH_IOU = 0.3f;
    /** A track unseen this long is over. */
    static final long TRACK_GAP_US = 2_000_000;

    private final int who, style;
    private final Object source;
    private final boolean nsfw;
    private final TreeMap<Long, Sample> samples = new TreeMap<>();
    private final java.util.Map<Integer, Track> tracks = new java.util.HashMap<>();
    private int nextTrackId;
    private final List<Track> live = new ArrayList<>();
    private long fromUs = Long.MAX_VALUE, untilUs = Long.MIN_VALUE;
    private volatile long lastDrawnUs;
    private long wantedUs = -1;
    private long seekUs = -1, seekFrameUs = -1;

    synchronized void seek(long targetUs) {
        seekUs = targetUs;
        seekFrameUs = -1;
        wantedUs = -1;
    }

    synchronized void decodedFrame(long timeUs) {
        if (seekUs < 0 || Math.abs(timeUs - seekUs) > SPAN_US) return;
        seekUs = -1;
        seekFrameUs = timeUs;
        if (!analyzed(timeUs) || !hasSamplesThrough(timeUs, timeUs)) wantedUs = timeUs;
    }

    public FaceTimeline() { this(EVERYONE); }

    public FaceTimeline(int who) { this(who, FACE, false); }

    public FaceTimeline(int who, int style, boolean nsfw) { this(who, style, nsfw, null); }

    FaceTimeline(int who, int style, boolean nsfw, Object source) {
        this.source = source;
        this.who = who;
        this.style = style;
        this.nsfw = nsfw;
    }

    boolean matches(Object decodedSource) { return source != null && source == decodedSource; }

    boolean permitsSamples() {
        return !(source instanceof LocalVideoVersion) || ((LocalVideoVersion) source).permitsSamples();
    }

    boolean wantsFaces() { return who != 0; }

    boolean wantsPeople() { return who != 0 && style != FACE; }

    boolean wantsNsfw() { return nsfw; }

    /** The renderer asks {@link #maskAt} as well. */
    boolean usesMask() { return who != 0 && style == OUTLINE; }

    /** Whether the analyzer should spend gender votes at all. */
    boolean wantsVotes() { return who == WOMEN || who == MEN; }

    /** A restart invalidates old samples, including their gender verdicts. */
    public synchronized void restart(long startUs) {
        restartAnalysis(startUs);
        wantedUs = -1;
    }

    synchronized void restartAnalysis(long startUs) {
        samples.clear();
        tracks.clear();
        live.clear();
        fromUs = startUs;
        untilUs = startUs - 1;
    }

    /** A shot change: the faces after it are new tracks, whatever their place. */
    public synchronized void cut() {
        live.clear();
    }

    /**
     * A sampled frame and its faces (possibly none); everything up to it is analyzed.
     * Returns the track id of each face.
     */
    public synchronized int[] add(long timeUs, float[] boxes) {
        return add(timeUs, boxes, Collections.<PersonDetector.Person>emptyList(), false);
    }

    /** ...with the people in the frame and whether it is indecent. */
    public synchronized int[] add(long timeUs, float[] boxes, List<PersonDetector.Person> people, boolean flagged) {
        if (!permitsSamples()) return new int[0];
        boolean pruned = false;
        while (!samples.isEmpty() && samples.firstKey() < Math.min(timeUs, lastDrawnUs) - KEEP_US) {
            samples.pollFirstEntry();
            pruned = true;
        }
        if (pruned && !samples.isEmpty()) {
            // The first retained samples are context for covers that may have started before them.
            fromUs = samples.firstKey() + (nsfw ? NSFW_AFTER_US : SPAN_US);
        }
        for (int i = live.size() - 1; i >= 0; i--) {
            if (timeUs - live.get(i).lastUs > TRACK_GAP_US) live.remove(i);
        }
        if (pruned) {
            java.util.Set<Integer> retained = new java.util.HashSet<>();
            for (Sample sample : samples.values()) for (int id : sample.tracks) retained.add(id);
            for (Track track : live) retained.add(track.id);
            tracks.keySet().retainAll(retained);
        }
        int n = boxes.length / 4;
        int[] ids = new int[n];
        List<Track> taken = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Track best = null;
            float bestIou = MATCH_IOU;
            for (Track t : live) {
                float iou = iou(boxes, 4 * i, t.box);
                if (iou >= bestIou && !taken.contains(t)) {
                    best = t;
                    bestIou = iou;
                }
            }
            if (best == null) {
                best = new Track(nextTrackId++);
                tracks.put(best.id, best);
                live.add(best);
            }
            taken.add(best);
            best.box = new float[] {boxes[4 * i], boxes[4 * i + 1], boxes[4 * i + 2], boxes[4 * i + 3]};
            best.lastUs = timeUs;
            best.faceIndex = i;
            ids[i] = best.id;
        }
        if (samples.isEmpty()) fromUs = timeUs;
        samples.put(timeUs, new Sample(boxes, ids, people, owners(people, boxes), flagged));
        if (timeUs > untilUs) untilUs = timeUs;
        return ids;
    }

    /**
     * Each person's face index: the one face in their head area (top 45%, middle 60%) that is in no
     * one else's; -1 when there is none or it's ambiguous (someone else's head in front of them).
     */
    static int[] owners(List<PersonDetector.Person> people, float[] faces) {
        int n = faces.length / 4;
        boolean[][] in = new boolean[people.size()][n];
        int[] bodiesOf = new int[n];
        for (int p = 0; p < people.size(); p++) {
            float[] b = people.get(p).box;
            float mid = (b[0] + b[2]) / 2, half = 0.3f * (b[2] - b[0]);
            for (int i = 0; i < n; i++) {
                float cx = (faces[4 * i] + faces[4 * i + 2]) / 2, cy = (faces[4 * i + 1] + faces[4 * i + 3]) / 2;
                in[p][i] = Math.abs(cx - mid) <= half && cy >= b[1] && cy <= b[1] + 0.45f * (b[3] - b[1]);
                if (in[p][i]) bodiesOf[i]++;
            }
        }
        int[] owners = new int[people.size()];
        for (int p = 0; p < owners.length; p++) {
            owners[p] = -1;
            for (int i = 0; i < n; i++) {
                if (!in[p][i]) continue;
                if (owners[p] != -1 || bodiesOf[i] > 1) {
                    owners[p] = -2; // ambiguous
                    break;
                }
                owners[p] = i;
            }
            if (owners[p] == -2) owners[p] = -1;
        }
        return owners;
    }

    private boolean covered(Sample sample, int face, boolean still) {
        if (who == 0) return false;
        if (face < 0 || !sample.agreed[face]) return true;
        Track t = tracks.get(sample.tracks[face]);
        return t.contested || t.agreed < (still ? 1 : VOTE_CAP);
    }

    synchronized boolean wantsVote(int track) {
        Track t = tracks.get(track);
        return t != null && wantsVotes() && !t.contested;
    }

    /** An unreadable crop stays covered without vetoing the track. */
    synchronized void vote(int track, int vote) {
        if (vote == 0 || !wantsVote(track)) return;
        Track t = tracks.get(track);
        if (vote != (who == WOMEN ? 1 : -1)) {
            t.contested = true;
            return;
        }
        Sample sample = samples.get(t.lastUs);
        if (sample != null && !sample.agreed[t.faceIndex]) {
            sample.agreed[t.faceIndex] = true;
            if (t.agreed < VOTE_CAP) t.agreed++;
        }
    }

    /**
     * Boxes to cover at {@code timeUs}: every covered face sampled within {@link #SPAN_US}, padded;
     * or {@link #ALL} when the time isn't analyzed. Also records what is being drawn, for the analyzer.
     */
    public synchronized float[] boxesAt(long timeUs) {
        return boxesAt(timeUs, false);
    }

    /** A still has no future neighbors; this never certifies additional video time. */
    synchronized float[] stillBoxes() {
        return boxesAt(0, true);
    }

    private float[] boxesAt(long timeUs, boolean still) {
        lastDrawnUs = timeUs;
        if (!permitsSamples()) return ALL;
        long ahead = nsfw && !still ? NSFW_BEFORE_US : 0;
        if (!windowCovers(timeUs, ahead)) {
            if (timeUs < fromUs - RESTART_BEHIND_US || timeUs > untilUs + RESTART_AHEAD_US) wantedUs = timeUs;
            return ALL;
        }
        if (!still && !hasSamplesThrough(timeUs, timeUs + ahead)) return ALL;
        if (nsfw) {
            for (Sample s : samples.subMap(timeUs - NSFW_AFTER_US, true, timeUs + NSFW_BEFORE_US, true).values()) {
                if (s.flagged) return ALL;
            }
        }
        List<float[]> out = new ArrayList<>();
        for (Sample s : samples.subMap(timeUs - SPAN_US, true, timeUs + SPAN_US, true).values()) {
            float[] b = s.boxes;
            for (int i = 0; i + 3 < b.length; i += 4) {
                if (!covered(s, i / 4, still)) continue;
                if (style == FRAME) return ALL;
                merge(out, pad(b, i, PAD));
            }
            if (style != BODY && style != FRAME && style != OUTLINE) continue;
            for (int p = 0; p < s.people.size(); p++) {
                if (!covered(s, s.owners[p], still)) continue;
                if (style == FRAME) return ALL;
                PersonDetector.Person person = s.people.get(p);
                if (style != OUTLINE || !hasOutline(person)) merge(out, pad(person.box, 0, BODY_PAD));
            }
        }
        if (out.isEmpty()) return NONE;
        float[] result = new float[4 * out.size()];
        for (int i = 0; i < out.size(); i++) System.arraycopy(out.get(i), 0, result, 4 * i, 4);
        return result;
    }

    private boolean hasSamplesThrough(long startUs, long endUs) {
        Long previous = samples.floorKey(startUs);
        if (previous == null) return false;
        while (previous < endUs) {
            Long next = samples.higherKey(previous);
            if (next == null || next - previous > 2 * SPAN_US) return false;
            previous = next;
        }
        return true;
    }

    /**
     * {@link #OUTLINE}: marks the covered people near {@code timeUs} on {@code grid}, a row-major
     * {@code w x h} map of the upright frame, grown by a cell for motion. Returns whether any is.
     * Like the boxes, the mask is only safe to display after the renderer's final version check.
     */
    synchronized boolean maskAt(long timeUs, byte[] grid, int w, int h) {
        return maskAt(timeUs, grid, w, h, false);
    }

    synchronized boolean maskAt(long timeUs, byte[] grid, int w, int h, boolean still) {
        java.util.Arrays.fill(grid, (byte) 0);
        boolean any = false;
        for (Sample s : samples.subMap(timeUs - SPAN_US, true, timeUs + SPAN_US, true).values()) {
            for (int p = 0; p < s.people.size(); p++) {
                if (!covered(s, s.owners[p], still)) continue;
                PersonDetector.Person person = s.people.get(p);
                if (!hasOutline(person)) continue;
                float[] b = person.box;
                int gx1 = Math.max(0, (int) (b[0] * w)), gx2 = Math.min(w - 1, (int) (b[2] * w));
                int gy1 = Math.max(0, (int) (b[1] * h)), gy2 = Math.min(h - 1, (int) (b[3] * h));
                boolean drawn = false;
                for (int gy = gy1; gy <= gy2; gy++) {
                    int my = Math.min(person.maskH - 1, Math.max(0, (int) (((gy + 0.5f) / h - b[1]) / (b[3] - b[1]) * person.maskH)));
                    for (int gx = gx1; gx <= gx2; gx++) {
                        int mx = Math.min(person.maskW - 1, Math.max(0, (int) (((gx + 0.5f) / w - b[0]) / (b[2] - b[0]) * person.maskW)));
                        if (!person.mask[my * person.maskW + mx]) continue;
                        drawn = true;
                        for (int dy = Math.max(0, gy - 1); dy <= Math.min(h - 1, gy + 1); dy++) {
                            for (int dx = Math.max(0, gx - 1); dx <= Math.min(w - 1, gx + 1); dx++) grid[dy * w + dx] = 1;
                        }
                    }
                }
                if (!drawn) {
                    // A nonempty mask may miss every cell center at the output resolution.
                    for (int gy = gy1; gy <= gy2 && gx1 <= gx2; gy++) {
                        java.util.Arrays.fill(grid, gy * w + gx1, gy * w + gx2 + 1, (byte) 1);
                        drawn = true;
                    }
                }
                any |= drawn;
            }
        }
        return any;
    }

    private static boolean hasOutline(PersonDetector.Person person) {
        if (person.mask == null || person.maskW <= 0 || person.maskH <= 0) return false;
        for (boolean cell : person.mask) if (cell) return true;
        return false;
    }

    private static float[] pad(float[] b, int i, float pad) {
        float w = b[i + 2] - b[i], h = b[i + 3] - b[i + 1];
        return new float[] {Math.max(0f, b[i] - w * pad), Math.max(0f, b[i + 1] - h * pad),
                Math.min(1f, b[i + 2] + w * pad), Math.min(1f, b[i + 3] + h * pad)};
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

    private static float iou(float[] a, int at, float[] b) {
        float ix = Math.max(0, Math.min(a[at + 2], b[2]) - Math.max(a[at], b[0]));
        float iy = Math.max(0, Math.min(a[at + 3], b[3]) - Math.max(a[at + 1], b[1]));
        float inter = ix * iy;
        float union = (a[at + 2] - a[at]) * (a[at + 3] - a[at + 1]) + (b[2] - b[0]) * (b[3] - b[1]) - inter;
        return union > 0 ? inter / union : 0;
    }

    /** The newest frame time the renderer drew, for keeping the analyzer a bounded distance ahead. */
    long lastDrawnUs() { return lastDrawnUs; }

    /** A time the renderer needed that the analyzer isn't heading to (a seek), or -1. */
    synchronized long takeWanted() {
        long t = wantedUs;
        wantedUs = -1;
        return t;
    }

    synchronized long untilUs() { return untilUs; }

    synchronized int retainedTracks() { return tracks.size(); }

    /** Whether {@code timeUs} is in the analyzed range. */
    synchronized boolean analyzed(long timeUs) { return permitsSamples() && timeUs >= fromUs && timeUs <= untilUs; }

    synchronized boolean readyForPlayback(long positionUs, boolean seek) {
        long timeUs = seek && seekFrameUs >= 0 ? seekFrameUs : positionUs;
        long ahead = nsfw ? NSFW_BEFORE_US : 0;
        return permitsSamples() && windowCovers(timeUs, ahead) && hasSamplesThrough(timeUs, timeUs + ahead);
    }

    private boolean windowCovers(long timeUs, long ahead) {
        return !samples.isEmpty() && timeUs >= fromUs && timeUs <= untilUs - ahead;
    }

    private static final class Sample {
        final float[] boxes;
        final int[] tracks;
        final List<PersonDetector.Person> people;
        /** Each person's face index in this sample, or -1. */
        final int[] owners;
        final boolean[] agreed;
        final boolean flagged;

        Sample(float[] boxes, int[] tracks, List<PersonDetector.Person> people, int[] owners, boolean flagged) {
            this.boxes = boxes;
            this.tracks = tracks;
            this.people = people;
            this.owners = owners;
            this.agreed = new boolean[tracks.length];
            this.flagged = flagged;
        }
    }

    private static final class Track {
        final int id;
        float[] box;
        long lastUs;
        int agreed, faceIndex;
        boolean contested;

        Track(int id) { this.id = id; }
    }
}
