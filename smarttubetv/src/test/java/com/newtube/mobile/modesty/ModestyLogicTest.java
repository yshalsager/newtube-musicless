package com.newtube.mobile.modesty;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import org.junit.Test;

import java.util.List;

public class ModestyLogicTest {
    private static final float[] FACE = {0.4f, 0.4f, 0.6f, 0.6f};

    /** Nothing analyzed is never shown; a face covers frames near its sample, padded; seeks restart. */
    @Test
    public void timelineCoversUnanalyzedTimesAndFacesNearTheirSamples() {
        FaceTimeline t = new FaceTimeline();
        assertSame(FaceTimeline.ALL, t.boxesAt(0));

        t.restart(0);
        assertEquals(-1, t.takeWanted()); // restart clears what the effect asked for before
        for (long us = 0; us <= 1_000_000; us += 100_000) {
            t.add(us, us == 500_000 ? FACE : FaceTimeline.NONE);
        }
        assertArrayEquals(new float[] {0.35f, 0.35f, 0.65f, 0.65f}, t.boxesAt(700_000), 1e-6f);
        assertEquals(0, t.boxesAt(900_000).length); // 400 ms from the face: clear
        assertSame(FaceTimeline.NONE, t.boxesAt(1_000_000)); // at the analyzed frontier
        assertSame(FaceTimeline.ALL, t.boxesAt(1_000_001)); // no extrapolation
        assertEquals(-1, t.takeWanted()); // ...but close enough that the analyzer will get there

        // a face moving a little over nearby samples is one box; a face elsewhere stays separate
        FaceTimeline m = new FaceTimeline();
        m.restart(0);
        m.add(0, new float[] {0.4f, 0.4f, 0.6f, 0.6f, 0f, 0f, 0.08f, 0.08f});
        m.add(100_000, new float[] {0.44f, 0.4f, 0.64f, 0.6f});
        assertArrayEquals(new float[] {0f, 0f, 0.1f, 0.1f, 0.35f, 0.35f, 0.69f, 0.65f}, m.boxesAt(50_000), 1e-6f);

        // the analyzer jumped ahead to catch up: the gap before it isn't a seek back...
        FaceTimeline j = new FaceTimeline();
        j.restart(5_000_000);
        assertSame(FaceTimeline.ALL, j.boxesAt(4_000_000));
        assertEquals(-1, j.takeWanted());
        assertSame(FaceTimeline.ALL, j.boxesAt(1_000_000)); // ...but this far back is
        assertEquals(1_000_000, j.takeWanted());

        assertSame(FaceTimeline.ALL, t.boxesAt(30_000_000)); // a seek far ahead
        assertEquals(30_000_000, t.takeWanted());
        assertEquals(-1, t.takeWanted());
    }

    @Test
    public void seekPrioritizesDecodedTimeAndKeepsNewerRequests() {
        FaceTimeline t = new FaceTimeline();
        t.seek(5_000_000);
        t.decodedFrame(0); // queued frame from before the seek
        assertEquals(-1, t.takeWanted());
        t.decodedFrame(5_050_000);
        t.restartAnalysis(0);
        assertEquals(5_050_000, t.takeWanted());
    }

    @Test
    public void seekQueuesAnAnalysisGapButDoesNotRestartForNsfwLookahead() {
        FaceTimeline t = new FaceTimeline(ModestyFilter.OFF, FaceTimeline.FACE, true);
        t.add(0, FaceTimeline.NONE);
        t.add(1_000_000, FaceTimeline.NONE);
        t.seek(500_000);
        t.decodedFrame(500_000);
        assertEquals(500_000, t.takeWanted());
        t.seek(1_000_000);
        t.decodedFrame(1_000_000);
        assertEquals(-1, t.takeWanted());
    }

    @Test
    public void onlyFramesFromTheBoundSourceUseTheTimeline() {
        Object source = new Object();
        FaceTimeline t = new FaceTimeline(FaceTimeline.EVERYONE, FaceTimeline.FACE, false, source);
        assertEquals(true, t.matches(source));
        assertEquals(false, t.matches(new Object()));
        assertEquals(false, t.matches(null));
        assertEquals(false, new FaceTimeline().matches(null));
    }

    @Test
    public void frameTimestampNeedsOneExactInitializedMatch() {
        long[] releases = {0, 100, 200, 200};
        assertEquals(-1, CensorRenderer.frameIndex(0, releases));
        assertEquals(1, CensorRenderer.frameIndex(100, releases));
        assertEquals(-1, CensorRenderer.frameIndex(101, releases));
        assertEquals(-1, CensorRenderer.frameIndex(200, releases));
    }

    @Test
    public void oldPolicyCannotAuthorizeAQueuedSelectiveBuffer() {
        FaceTimeline old = new FaceTimeline();
        FaceTimeline current = new FaceTimeline();
        long[] timestamps = {100, 200};
        FaceTimeline[] timelines = {old, null}; // selective, then fully covered
        assertEquals(true, CensorRenderer.posted(100, timestamps, timelines, old));
        assertEquals(false, CensorRenderer.posted(100, timestamps, timelines, current));
        assertEquals(true, CensorRenderer.posted(200, timestamps, timelines, current));
        assertEquals(false, CensorRenderer.posted(300, timestamps, timelines, current));
    }

    @Test
    public void gapsAndEndOfInputDoNotCertifyUnseenTime() {
        FaceTimeline t = new FaceTimeline();
        t.restart(500_000);
        t.add(700_000, FaceTimeline.NONE);
        t.cut();
        assertSame(FaceTimeline.ALL, t.boxesAt(600_000));
        assertSame(FaceTimeline.NONE, t.boxesAt(700_000));
        assertSame(FaceTimeline.ALL, t.boxesAt(710_000));
    }

    @Test
    public void coverageDoesNotBridgeSparseSamples() {
        FaceTimeline t = new FaceTimeline();
        t.add(0, FaceTimeline.NONE);
        t.add(1_000_000, FaceTimeline.NONE);
        assertSame(FaceTimeline.ALL, t.boxesAt(500_000));
        assertSame(FaceTimeline.NONE, t.boxesAt(1_000_000));

        FaceTimeline scenes = new FaceTimeline(ModestyFilter.OFF, FaceTimeline.FACE, true);
        scenes.add(0, FaceTimeline.NONE);
        scenes.add(1_000_000, FaceTimeline.NONE);
        assertSame(FaceTimeline.ALL, scenes.boxesAt(0)); // look-ahead crosses an unchecked gap
    }

    @Test
    public void pruningKeepsUnknownNsfwHistoryCovered() {
        FaceTimeline t = new FaceTimeline(ModestyFilter.OFF, FaceTimeline.FACE, true);
        for (long us = 0; us <= 4_000_000; us += 250_000) t.add(us, FaceTimeline.NONE, List.of(), us == 0);
        assertSame(FaceTimeline.ALL, t.boxesAt(750_000));
        t.boxesAt(FaceTimeline.KEEP_US + 1);
        t.add(FaceTimeline.KEEP_US + 1, FaceTimeline.NONE);
        assertSame(FaceTimeline.ALL, t.boxesAt(750_000));
        assertSame(FaceTimeline.NONE, t.boxesAt(1_750_000));
    }

    @Test
    public void restartAndPruningRetireOldTracks() {
        FaceTimeline t = new FaceTimeline(FaceTimeline.WOMEN);
        t.restart(0);
        int old = t.add(0, FACE)[0];
        t.boxesAt(FaceTimeline.KEEP_US + 1);
        t.add(FaceTimeline.KEEP_US + 1, FaceTimeline.NONE);
        assertEquals(0, t.retainedTracks());
        assertEquals(false, t.wantsVote(old));
        t.add(FaceTimeline.KEEP_US + 2, FACE);
        t.restart(0);
        assertEquals(0, t.retainedTracks());
        assertSame(FaceTimeline.ALL, t.boxesAt(0));
    }

    @Test
    public void yunetDecodeScoresAnchorsAndSuppressesOverlaps() {
        float[][] cls = {new float[6400], new float[1600], new float[400]};
        float[][] obj = {new float[6400], new float[1600], new float[400]};
        float[][] box = {new float[6400 * 4], new float[1600 * 4], new float[400 * 4]};
        int cell = 2 * 80 + 3; // stride 8, row 2, column 3
        cls[0][cell] = 0.81f; obj[0][cell] = 1f; // score 0.9
        box[0][4 * cell] = 0.5f; box[0][4 * cell + 1] = 0.5f;
        box[0][4 * cell + 2] = (float) Math.log(4); box[0][4 * cell + 3] = (float) Math.log(4);
        cls[0][cell + 1] = 0.64f; obj[0][cell + 1] = 1f; // score 0.8, same face one cell over
        box[0][4 * (cell + 1)] = 0f; box[0][4 * (cell + 1) + 1] = 0.5f;
        box[0][4 * (cell + 1) + 2] = (float) Math.log(4); box[0][4 * (cell + 1) + 3] = (float) Math.log(4);
        cls[1][0] = 0.3f; obj[1][0] = 0.3f; // score 0.3: below the threshold

        List<float[]> found = YuNet.decode(cls, obj, box);
        assertEquals(1, found.size());
        // centre ((3 + 0.5) * 8, (2 + 0.5) * 8) = (28, 20), size 4 * 8 = 32
        assertArrayEquals(new float[] {0.9f, 12f, 4f, 44f, 36f}, found.get(0), 1e-4f);
        assertArrayEquals(new float[] {0.1f, 4f / 90, 44f / 120, 0.4f}, YuNet.normalize(found, 120, 90), 1e-4f);
    }

    @Test
    public void uprightPixelsMapToTheStoredFrame() {
        // a 4x2 stored frame; upright (0, 0) is its top-left after turning it clockwise
        assertEquals(0 << 16 | 1, Yuv.stored(90, 0, 0, 4, 2)); // bottom-left of the stored frame
        assertEquals(3 << 16 | 1, Yuv.stored(180, 0, 0, 4, 2));
        assertEquals(3 << 16 | 0, Yuv.stored(270, 0, 0, 4, 2));
        assertEquals(2 << 16 | 1, Yuv.stored(0, 2, 1, 4, 2));
    }

    /** Women mode: a face stays covered until its votes are settled and say male, and any later doubt covers it again. */
    @Test
    public void genderModeSparesOnlySettledTracksOfTheOtherGender() {
        FaceTimeline t = new FaceTimeline(FaceTimeline.WOMEN);
        t.restart(0);
        long us = 0;
        for (int i = 0; i < 4; i++, us += 100_000) vote(t, us, FACE, 1);
        assertEquals(4, t.boxesAt(200_000).length); // 4 male votes: not settled yet
        vote(t, us, FACE, 0); // unreadable: doesn't count
        us += 100_000;
        assertEquals(4, t.boxesAt(200_000).length);
        vote(t, us, FACE, 1); // fifth vote: settled, male
        assertSame(FaceTimeline.NONE, t.boxesAt(0));
        assertEquals(4, t.boxesAt(us).length); // nearby unreadable observation remains covered
        for (; us < 1_000_000; ) {
            us += 100_000;
            vote(t, us, FACE, 1);
        }
        assertSame(FaceTimeline.NONE, t.boxesAt(us));
        int pending = t.add(us += 100_000, FACE)[0];
        assertEquals(4, t.boxesAt(us).length);
        t.vote(pending, 0);
        assertEquals(4, t.boxesAt(us).length);
        assertSame(FaceTimeline.NONE, t.boxesAt(0));

        // the next face in the same place reads female: the whole track is covered again
        us += 100_000;
        int next = t.add(us, FACE)[0];
        assertEquals(true, t.wantsVote(next)); // spared tracks are checked on every face
        t.vote(next, -1);
        assertEquals(4, t.boxesAt(200_000).length);

        // after a cut the same place is a new face, with its own votes
        FaceTimeline c = new FaceTimeline(FaceTimeline.WOMEN);
        c.restart(0);
        for (int i = 0; i < 5; i++) vote(c, i * 100_000L, FACE, 1);
        c.cut();
        int id = c.add(600_000, FACE)[0];
        assertEquals(true, c.wantsVote(id));
        assertEquals(4, c.boxesAt(600_000).length);
        assertEquals(0, c.boxesAt(100_000).length);

        // A cut or track expiry does not lower the video vote threshold.
        FaceTimeline e = new FaceTimeline(FaceTimeline.WOMEN);
        e.restart(0);
        vote(e, 0, FACE, 1);
        vote(e, 100_000, FACE, -1);
        e.add(3_000_000, FaceTimeline.NONE); // the track is over
        assertEquals(4, e.boxesAt(50_000).length);
        FaceTimeline m = new FaceTimeline(FaceTimeline.MEN);
        m.restart(0);
        vote(m, 0, FACE, -1);
        vote(m, 100_000, FACE, -1);
        m.cut();
        assertEquals(4, m.boxesAt(50_000).length);
        assertSame(FaceTimeline.NONE, m.stillBoxes()); // stills use a higher-confidence reading

        // everyone: no votes asked for
        FaceTimeline a = new FaceTimeline();
        a.restart(0);
        assertEquals(false, a.wantsVote(a.add(0, FACE)[0]));
    }

    private static void vote(FaceTimeline t, long us, float[] box, int vote) {
        int id = t.add(us, box)[0];
        if (t.wantsVote(id)) t.vote(id, vote);
    }

    @Test
    public void gendersVotesNeedConfidence() {
        assertEquals(1, GenderVoter.decide(0f, 2f, GenderVoter.VIDEO_FLOOR)); // 88%
        assertEquals(-1, GenderVoter.decide(2f, 0f, GenderVoter.VIDEO_FLOOR));
        assertEquals(0, GenderVoter.decide(0f, 0.75f, GenderVoter.VIDEO_FLOOR)); // 68%: unsure
        assertEquals(0, GenderVoter.decide(0f, 2f, GenderVoter.PICTURE_FLOOR)); // one picture needs 90%
        assertEquals(1, GenderVoter.decide(0f, 3f, GenderVoter.PICTURE_FLOOR)); // 95%
    }

    private static final boolean[] FULL = {true, true, true, true};

    private static PersonDetector.Person person(float x1, float y1, float x2, float y2) {
        return new PersonDetector.Person(new float[] {x1, y1, x2, y2}, FULL, 2, 2);
    }

    /** A body follows the one face in its head area; none, two, or a face shared with someone else: covered. */
    @Test
    public void bodiesFollowTheirOwnFaceOnly() {
        float[] faces = {0.45f, 0.1f, 0.55f, 0.2f, 0.85f, 0.1f, 0.95f, 0.2f};
        List<PersonDetector.Person> people = java.util.Arrays.asList(
                person(0.4f, 0.05f, 0.6f, 0.9f),   // face 7 in its head area
                person(0.0f, 0.05f, 0.2f, 0.9f),   // no face
                person(0.8f, 0.5f, 1.0f, 0.9f));   // face 8 is above it, not in its head area
        assertArrayEquals(new int[] {0, -1, -1}, FaceTimeline.owners(people, faces));
        // someone standing behind with face 7 in their head area too: ambiguous for both
        List<PersonDetector.Person> overlap = java.util.Arrays.asList(person(0.4f, 0.05f, 0.6f, 0.9f), person(0.35f, 0.0f, 0.65f, 0.95f));
        assertArrayEquals(new int[] {-1, -1}, FaceTimeline.owners(overlap, faces));
    }

    @Test
    public void stylesAndIndecentScenes() {
        List<PersonDetector.Person> one = java.util.Collections.singletonList(person(0.3f, 0.3f, 0.7f, 1f));
        FaceTimeline body = new FaceTimeline(FaceTimeline.EVERYONE, FaceTimeline.BODY, false);
        body.restart(0);
        body.add(0, FaceTimeline.NONE, one, false);
        assertArrayEquals(new float[] {0.28f, 0.265f, 0.72f, 1f}, body.boxesAt(0), 1e-6f); // padded 5%

        FaceTimeline frame = new FaceTimeline(FaceTimeline.EVERYONE, FaceTimeline.FRAME, false);
        frame.restart(0);
        frame.add(0, FaceTimeline.NONE, one, false);
        frame.add(1_000_000, FaceTimeline.NONE);
        assertSame(FaceTimeline.ALL, frame.boxesAt(0));
        assertEquals(0, frame.boxesAt(1_000_000).length);

        FaceTimeline outline = new FaceTimeline(FaceTimeline.EVERYONE, FaceTimeline.OUTLINE, false);
        outline.restart(0);
        outline.add(0, FaceTimeline.NONE, one, false);
        assertEquals(0, outline.boxesAt(0).length); // the body is in the mask, not a box
        byte[] grid = new byte[10 * 10];
        assertEquals(true, outline.maskAt(0, grid, 10, 10));
        assertEquals(1, grid[5 * 10 + 5]);
        assertEquals(0, grid[0]);

        // nobody covered, only scenes: a flagged sample covers 0.5 s before and 1.5 s after it
        FaceTimeline scenes = new FaceTimeline(ModestyFilter.OFF, FaceTimeline.FACE, true);
        scenes.restart(0);
        for (long us = 0; us <= 5_000_000; us += 250_000) scenes.add(us, FACE, one, us == 2_000_000);
        assertEquals(0, scenes.boxesAt(1_000_000).length); // faces and bodies aren't covered
        assertSame(FaceTimeline.ALL, scenes.boxesAt(1_600_000));
        assertSame(FaceTimeline.ALL, scenes.boxesAt(3_400_000));
        assertEquals(0, scenes.boxesAt(3_600_000).length);
        assertSame(FaceTimeline.ALL, scenes.boxesAt(4_800_000)); // not analyzed 0.5 s ahead yet
    }

    @Test
    public void emptyOutlineFallsBackToBodyBox() {
        FaceTimeline t = new FaceTimeline(FaceTimeline.EVERYONE, FaceTimeline.OUTLINE, false);
        PersonDetector.Person empty = new PersonDetector.Person(new float[] {0.25f, 0.25f, 0.75f, 0.75f},
                new boolean[4], 2, 2);
        t.add(0, FaceTimeline.NONE, java.util.Collections.singletonList(empty), false);
        assertArrayEquals(new float[] {0.225f, 0.225f, 0.775f, 0.775f}, t.boxesAt(0), 1e-6f);
        assertEquals(false, t.maskAt(0, new byte[100], 10, 10));
    }

    @Test
    public void outlineThatMissesGridCentersStillCoversTheBody() {
        FaceTimeline t = new FaceTimeline(FaceTimeline.EVERYONE, FaceTimeline.OUTLINE, false);
        PersonDetector.Person thin = new PersonDetector.Person(new float[] {0.50f, 0.30f, 0.51f, 0.70f},
                new boolean[] {true, false}, 2, 1);
        t.add(0, FaceTimeline.NONE, List.of(thin), false);
        byte[] grid = new byte[100];
        assertEquals(true, t.maskAt(0, grid, 10, 10));
        assertEquals(1, grid[55]);
    }

    @Test
    public void indecentFiringRuleIsNaqis() {
        // drawings, hentai, neutral, porn, sexy
        assertEquals(true, NsfwDetector.fires(new float[] {0.1f, 0.1f, 0.1f, 0.6f, 0.1f}, 50));
        assertEquals(true, NsfwDetector.fires(new float[] {0f, 0f, 0.1f, 0f, 0.85f}, 50));
        assertEquals(false, NsfwDetector.fires(new float[] {0.05f, 0f, 0.9f, 0.05f, 0f}, 50));
        assertEquals(false, NsfwDetector.fires(new float[] {0f, 0f, 0.55f, 0.8f, 0f}, 0)); // neutral veto
        assertEquals(0.425f, NsfwDetector.threshold(3, 50), 1e-6f);
    }

    @Test
    public void personDecodeKeepsPeopleAndTheirOutline() {
        float[] out = new float[116 * PersonDetector.ANCHORS];
        float[] proto = new float[32 * 80 * 80];
        int a = 5;
        out[a] = 160; out[PersonDetector.ANCHORS + a] = 160; // centre
        out[2 * PersonDetector.ANCHORS + a] = 100; out[3 * PersonDetector.ANCHORS + a] = 200; // size
        out[4 * PersonDetector.ANCHORS + a] = 0.9f; // person
        out[6 * PersonDetector.ANCHORS + 9] = 0.9f; // another anchor: a car, not a person
        out[84 * PersonDetector.ANCHORS + a] = 1f; // first mask coefficient
        for (int y = 0; y < 80; y++) for (int x = 0; x < 40; x++) proto[y * 80 + x] = 1f; // left half inside
        for (int y = 0; y < 80; y++) for (int x = 40; x < 80; x++) proto[y * 80 + x] = -1f;
        List<PersonDetector.Person> people = PersonDetector.decode(out, proto, 320, 160);
        assertEquals(1, people.size());
        PersonDetector.Person p = people.get(0);
        assertArrayEquals(new float[] {110f / 320, 60f / 160, 210f / 320, 260f / 160}, p.box, 1e-6f);
        assertEquals(16, p.maskW);
        assertEquals(32, p.maskH);
        assertEquals(true, p.mask[0]); // x 110..: proto column 27, inside
        assertEquals(false, p.mask[15]); // x ~207: proto column 51, outside
        PersonDetector.Person boxOnly = PersonDetector.decode(out, null, 320, 160).get(0);
        assertArrayEquals(p.box, boxOnly.box, 0f);
        assertSame(null, boxOnly.mask);
    }

    @Test
    public void picturesPixelateOnlyWhatIsCovered() {
        int w = 48, h = 4; // blocks of 48 / 24 = 2 px
        int[] pixels = new int[w * h];
        for (int i = 0; i < pixels.length; i++) pixels[i] = i;
        Thumbnails.pixelate(pixels, w, h, new float[] {0f, 0f, 0.5f, 1f}, null, 0, 0);
        assertEquals(1 * w + 1, pixels[0]); // covered: its 2x2 block's centre
        assertEquals(1 * w + 1, pixels[w]);
        assertEquals(30, pixels[30]); // right half: untouched
        Thumbnails.pixelate(pixels, w, h, FaceTimeline.ALL, null, 0, 0); // blocks of 4 px
        assertEquals(pixels[2 * w + 2], pixels[3 * w + 3]);
    }

    @Test
    public void letterboxFillsTopLeftInEitherOrderAndClearsOnResize() {
        Frame wide = frame(2, 1, 0x102030), tall = frame(1, 2, 0x102030);
        java.nio.FloatBuffer input = java.nio.FloatBuffer.allocate(3 * 4 * 4);
        assertEquals(4 << 16 | 2, YuNet.letterbox(wide, input, 4, true, 0));
        assertEquals(0x30, input.get(0), 0f); // B first
        assertEquals(0x10, input.get(2 * 16), 0f);
        YuNet.letterbox(tall, input, 4, false, 4 << 16 | 2);
        assertEquals(0x10 / 255f, input.get(0), 1e-6f); // R first, 0..1
        assertEquals(0f, input.get(2), 0f); // the wide frame's old pixel was cleared
    }

    private static Frame frame(int w, int h, int rgb) {
        return new Frame() {
            @Override public int width() { return w; }
            @Override public int height() { return h; }
            @Override public int rgb(int x, int y) { return rgb; }
        };
    }
}
