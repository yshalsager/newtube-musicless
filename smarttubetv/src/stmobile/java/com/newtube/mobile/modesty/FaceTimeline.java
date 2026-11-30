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
 * the other gender won, and every face added to it since agreed. Anything unsure stays covered.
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
    /** Gender votes per track; after that the majority decides (InsightFace genderage, as Naqi). */
    static final int VOTE_CAP = 5;
    /** A face joins the track whose last box it overlaps at least this much (IoU). */
    static final float MATCH_IOU = 0.3f;
    /** A track unseen this long is over. */
    static final long TRACK_GAP_US = 2_000_000;

    private final int who, style;
    private final boolean nsfw;
    private final TreeMap<Long, Sample> samples = new TreeMap<>();
    private final List<Track> tracks = new ArrayList<>();
    private final List<Track> live = new ArrayList<>();
    private long fromUs = Long.MAX_VALUE, untilUs = Long.MIN_VALUE;
    private volatile long lastDrawnUs;
    private volatile long wantedUs = -1;

    public FaceTimeline() { this(EVERYONE); }

    public FaceTimeline(int who) { this(who, FACE, false); }

    public FaceTimeline(int who, int style, boolean nsfw) {
        this.who = who;
        this.style = style;
        this.nsfw = nsfw;
    }

    boolean wantsFaces() { return who != 0; }

    boolean wantsPeople() { return who != 0 && style != FACE; }

    boolean wantsNsfw() { return nsfw; }

    /** The renderer asks {@link #maskAt} as well. */
    boolean usesMask() { return who != 0 && style == OUTLINE; }

    /** Whether the analyzer should spend gender votes at all. */
    boolean wantsVotes() { return who == WOMEN || who == MEN; }

    /** The analyzer starts (again) at {@code startUs}; earlier samples stay but no longer count. */
    public synchronized void restart(long startUs) {
        fromUs = startUs;
        untilUs = startUs - 1;
        wantedUs = -1;
        cut();
    }

    /** A shot change: the faces after it are new tracks, whatever their place. */
    public synchronized void cut() {
        for (Track t : live) t.ended = true;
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
        boolean pruned = false;
        while (!samples.isEmpty() && samples.firstKey() < lastDrawnUs - KEEP_US) {
            samples.pollFirstEntry();
            pruned = true;
        }
        if (pruned && !samples.isEmpty() && samples.firstKey() > fromUs) fromUs = samples.firstKey();
        for (int i = live.size() - 1; i >= 0; i--) {
            if (timeUs - live.get(i).lastUs > TRACK_GAP_US) live.remove(i).ended = true;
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
                best = new Track(tracks.size());
                tracks.add(best);
                live.add(best);
            }
            taken.add(best);
            best.box = new float[] {boxes[4 * i], boxes[4 * i + 1], boxes[4 * i + 2], boxes[4 * i + 3]};
            best.lastUs = timeUs;
            ids[i] = best.id;
        }
        samples.put(timeUs, new Sample(boxes, ids, people, owners(people, boxes, ids), flagged));
        if (timeUs < fromUs) fromUs = timeUs;
        if (timeUs > untilUs) untilUs = timeUs;
        return ids;
    }

    /**
     * Each person's face track: the one face in their head area (top 45%, middle 60%) that is in no
     * one else's; -1 when there is none or it's ambiguous (someone else's head in front of them).
     */
    static int[] owners(List<PersonDetector.Person> people, float[] faces, int[] ids) {
        int n = ids.length;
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
                owners[p] = ids[i];
            }
            if (owners[p] == -2) owners[p] = -1;
        }
        return owners;
    }

    /** Whether a face or body of this track (-1: nobody known) is covered. */
    private boolean covered(int track) {
        return who != 0 && (track < 0 || !spared(tracks.get(track)));
    }

    /** Whether the face just added to {@code track} should be classified: votes still open, or a spared track's check. */
    synchronized boolean wantsVote(int track) {
        Track t = tracks.get(track);
        return wantsVotes() && !t.contested && (t.tried < VOTE_CAP || spared(t));
    }

    /**
     * A gender reading of a face just added to {@code track}: +1 male, -1 female, 0 unreadable
     * (unsure, or too small to classify). On a spared track anything but agreement covers it for good.
     */
    synchronized void vote(int track, int vote) {
        Track t = tracks.get(track);
        if (spared(t)) {
            if (vote != sparedVote()) t.contested = true;
            return;
        }
        if (t.tried >= VOTE_CAP || vote == 0) return; // unreadable faces don't use up the votes
        t.tried++;
        if (vote > 0) t.male++;
        if (vote < 0) t.female++;
    }

    /** The vote of the gender that is left uncovered. */
    private int sparedVote() { return who == WOMEN ? 1 : -1; }

    /** Left uncovered: votes settled (all cast, or the track over) and the other gender strictly won (no votes, a tie: covered). */
    private boolean spared(Track t) {
        if (!wantsVotes() || t.contested || (t.tried < VOTE_CAP && !t.ended)) return false;
        return who == WOMEN ? t.male > t.female : t.female > t.male;
    }

    /**
     * Boxes to cover at {@code timeUs}: every covered face sampled within {@link #SPAN_US}, padded;
     * or {@link #ALL} when the time isn't analyzed. Also records what is being drawn, for the analyzer.
     */
    public synchronized float[] boxesAt(long timeUs) {
        lastDrawnUs = timeUs;
        // a flagged frame just ahead covers this one too, so that much ahead must be analyzed
        long ahead = nsfw ? -NSFW_BEFORE_US : SPAN_US;
        if (timeUs < fromUs || timeUs > untilUs + ahead) {
            if (timeUs < fromUs - RESTART_BEHIND_US || timeUs > untilUs + RESTART_AHEAD_US) wantedUs = timeUs;
            return ALL;
        }
        if (nsfw) {
            for (Sample s : samples.subMap(timeUs - NSFW_AFTER_US, true, timeUs + NSFW_BEFORE_US, true).values()) {
                if (s.flagged) return ALL;
            }
        }
        List<float[]> out = new ArrayList<>();
        for (Sample s : samples.subMap(timeUs - SPAN_US, true, timeUs + SPAN_US, true).values()) {
            float[] b = s.boxes;
            for (int i = 0; i + 3 < b.length; i += 4) {
                if (!covered(s.tracks[i / 4])) continue;
                if (style == FRAME) return ALL;
                merge(out, pad(b, i, PAD));
            }
            if (style != BODY && style != FRAME) continue;
            for (int p = 0; p < s.people.size(); p++) {
                if (!covered(s.owners[p])) continue;
                if (style == FRAME) return ALL;
                merge(out, pad(s.people.get(p).box, 0, BODY_PAD));
            }
        }
        if (out.isEmpty()) return NONE;
        float[] result = new float[4 * out.size()];
        for (int i = 0; i < out.size(); i++) System.arraycopy(out.get(i), 0, result, 4 * i, 4);
        return result;
    }

    /**
     * {@link #OUTLINE}: marks the covered people near {@code timeUs} on {@code grid}, a row-major
     * {@code w x h} map of the upright frame, grown by a cell for motion. Returns whether any is.
     */
    public synchronized boolean maskAt(long timeUs, byte[] grid, int w, int h) {
        java.util.Arrays.fill(grid, (byte) 0);
        boolean any = false;
        for (Sample s : samples.subMap(timeUs - SPAN_US, true, timeUs + SPAN_US, true).values()) {
            for (int p = 0; p < s.people.size(); p++) {
                if (!covered(s.owners[p])) continue;
                PersonDetector.Person person = s.people.get(p);
                float[] b = person.box;
                int gx1 = Math.max(0, (int) (b[0] * w)), gx2 = Math.min(w - 1, (int) (b[2] * w));
                int gy1 = Math.max(0, (int) (b[1] * h)), gy2 = Math.min(h - 1, (int) (b[3] * h));
                for (int gy = gy1; gy <= gy2; gy++) {
                    int my = Math.min(person.maskH - 1, Math.max(0, (int) (((gy + 0.5f) / h - b[1]) / (b[3] - b[1]) * person.maskH)));
                    for (int gx = gx1; gx <= gx2; gx++) {
                        int mx = Math.min(person.maskW - 1, Math.max(0, (int) (((gx + 0.5f) / w - b[0]) / (b[2] - b[0]) * person.maskW)));
                        if (!person.mask[my * person.maskW + mx]) continue;
                        any = true;
                        for (int dy = Math.max(0, gy - 1); dy <= Math.min(h - 1, gy + 1); dy++) {
                            for (int dx = Math.max(0, gx - 1); dx <= Math.min(w - 1, gx + 1); dx++) grid[dy * w + dx] = 1;
                        }
                    }
                }
            }
        }
        return any;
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
    long takeWanted() {
        long t = wantedUs;
        wantedUs = -1;
        return t;
    }

    synchronized long untilUs() { return untilUs; }

    /** Whether {@code timeUs} is in the analyzed range. */
    synchronized boolean analyzed(long timeUs) { return timeUs >= fromUs && timeUs <= untilUs; }

    private static final class Sample {
        final float[] boxes;
        final int[] tracks;
        final List<PersonDetector.Person> people;
        /** Each person's face track, or -1. */
        final int[] owners;
        final boolean flagged;

        Sample(float[] boxes, int[] tracks, List<PersonDetector.Person> people, int[] owners, boolean flagged) {
            this.boxes = boxes;
            this.tracks = tracks;
            this.people = people;
            this.owners = owners;
            this.flagged = flagged;
        }
    }

    private static final class Track {
        final int id;
        float[] box;
        long lastUs;
        int tried, male, female;
        boolean ended, contested;

        Track(int id) { this.id = id; }
    }
}
