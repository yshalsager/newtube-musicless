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
        assertSame(FaceTimeline.ALL, t.boxesAt(1_400_000)); // past the analyzed range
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
    public void storedBoxesTurnUprightWithTheVideosRotation() {
        float[] b = {0.1f, 0.2f, 0.3f, 0.4f};
        assertSame(b, FaceAnalyzer.upright(b, 0));
        assertArrayEquals(new float[] {0.6f, 0.1f, 0.8f, 0.3f}, FaceAnalyzer.upright(b, 90), 1e-6f);
        assertArrayEquals(new float[] {0.7f, 0.6f, 0.9f, 0.8f}, FaceAnalyzer.upright(b, 180), 1e-6f);
        assertArrayEquals(new float[] {0.2f, 0.7f, 0.4f, 0.9f}, FaceAnalyzer.upright(b, 270), 1e-6f);
    }
}
