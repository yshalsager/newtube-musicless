package com.newtube.mobile.modesty;

import static org.junit.Assert.*;

import android.net.Uri;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class LocalVideoVersionTest {
    private static final LocalVideoVersion.FileStamp FILE = new LocalVideoVersion.FileStamp(1, 2, 300, 4, 5);
    private static final LocalVideoVersion.Identity ORIGINAL = identity(FILE, 6, 200, 200L, 8L);
    private static final float[] FACE = {0.4f, 0.4f, 0.6f, 0.6f};

    private final LocalVideoVersion version = new LocalVideoVersion(Uri.parse("file:///local.mp4"));
    private final FaceTimeline timeline = new FaceTimeline(FaceTimeline.EVERYONE, FaceTimeline.FACE, false, version);

    @Test public void identityIncludesEveryDescriptorAndProviderField() {
        assertEquals(ORIGINAL, identity(new LocalVideoVersion.FileStamp(1, 2, 300, 4, 5), 6, 200, 200L, 8L));
        for (LocalVideoVersion.FileStamp different : new LocalVideoVersion.FileStamp[] {
                new LocalVideoVersion.FileStamp(9, 2, 300, 4, 5),
                new LocalVideoVersion.FileStamp(1, 9, 300, 4, 5),
                new LocalVideoVersion.FileStamp(1, 2, 301, 4, 5),
                new LocalVideoVersion.FileStamp(1, 2, 300, 9, 5),
                new LocalVideoVersion.FileStamp(1, 2, 300, 4, 9)}) {
            assertNotEquals(ORIGINAL, identity(different, 6, 200, 200L, 8L));
        }
        assertNotEquals(ORIGINAL, identity(FILE, 9, 200, 200L, 8L));
        assertNotEquals(ORIGINAL, identity(FILE, 6, -1, 200L, 8L));
        assertNotEquals(ORIGINAL, identity(FILE, 6, 200, null, 8L));
        assertNotEquals(ORIGINAL, identity(FILE, 6, 200, 200L, null));
    }

    @Test public void agreementOnlyCoversPeopleAtAnalyzedTimes() {
        assertFalse(version.playerReady());
        version.playerOpened(ORIGINAL);
        assertTrue(version.playerReady());
        timeline.add(0, FACE);
        assertSame(FaceTimeline.ALL, timeline.boxesAt(0));
        assertTrue(version.verify(ORIGINAL, System.nanoTime()));
        assertSame(FaceTimeline.ALL, timeline.boxesAt(0)); // Pre-verification sample was ignored.
        timeline.add(0, FACE);
        version.playerOpened(identity(FILE, 6, 200, 200L, 8L));
        assertEquals(4, timeline.boxesAt(0).length);
        assertSame(FaceTimeline.ALL, timeline.boxesAt(1));
    }

    @Test public void playerAnalyzerMismatchCannotLaterAuthorizeSamples() {
        version.playerOpened(ORIGINAL);
        assertFalse(version.verify(identity(FILE, 7, 200, 200L, 8L), System.nanoTime()));
        assertStaysCovered();
    }

    @Test public void descriptorChangeRevokesExistingSamplesAndQueuedOutput() {
        becomeSelective();
        assertTrue(CensorRenderer.posted(100, new long[] {100}, new FaceTimeline[] {timeline}, timeline));
        version.invalidate();
        assertFalse(CensorRenderer.posted(100, new long[] {100}, new FaceTimeline[] {timeline}, timeline));
        assertTrue(CensorRenderer.posted(100, new long[] {100}, new FaceTimeline[] {null}, timeline));
        assertStaysCovered();
    }

    @Test public void slowProviderCheckCannotReauthorizeAQueuedFrame() {
        becomeSelective();
        long staleStart = System.nanoTime() - 2_000_000_000L;
        assertTrue(version.verify(ORIGINAL, staleStart));
        assertFalse(CensorRenderer.posted(100, new long[] {100}, new FaceTimeline[] {timeline}, timeline));
        assertSame(FaceTimeline.ALL, timeline.boxesAt(0));

        assertTrue(version.verify(ORIGINAL, System.nanoTime()));
        assertEquals(4, timeline.boxesAt(0).length);
    }

    @Test public void staleIdentityCanWaitButCannotAuthorizePlaybackReadiness() {
        assertFalse(version.verifiedForHold());
        becomeSelective();
        assertTrue(version.verify(ORIGINAL, System.nanoTime() - 2_000_000_000L));
        assertTrue(version.verifiedForHold());
        assertFalse(timeline.readyForPlayback(0, false));
        assertSame(FaceTimeline.ALL, timeline.boxesAt(0));
        version.invalidate();
        assertFalse(version.verifiedForHold());
    }

    @Test public void outlineSurvivesExpiryBetweenBoxAndMaskPasses() {
        FaceTimeline outline = new FaceTimeline(FaceTimeline.EVERYONE, FaceTimeline.OUTLINE, false, version);
        version.playerOpened(ORIGINAL);
        assertTrue(version.verify(ORIGINAL, System.nanoTime()));
        PersonDetector.Person person = new PersonDetector.Person(new float[] {0.25f, 0.25f, 0.75f, 0.75f},
                new boolean[] {true, true, true, true}, 2, 2);
        outline.add(0, FaceTimeline.NONE, java.util.List.of(person), false);
        assertSame(FaceTimeline.NONE, outline.boxesAt(0)); // This person needs the mask.

        assertTrue(version.verify(ORIGINAL, System.nanoTime() - 2_000_000_000L));
        assertFalse(outline.permitsSamples());
        byte[] mask = new byte[100];
        assertTrue(outline.maskAt(0, mask, 10, 10));
        assertTrue(version.verify(ORIGINAL, System.nanoTime()));
        assertTrue(outline.permitsSamples());
        assertEquals(1, mask[55]);
    }

    @Test public void replacementOnReopenRevokesExistingSamples() {
        becomeSelective();
        version.playerOpened(identity(new LocalVideoVersion.FileStamp(1, 9, 300, 4, 5), 6, 200, 200L, 8L));
        assertStaysCovered();
    }

    @Test public void unreadablePlayerIdentityFailsClosed() {
        version.playerOpened(null);
        assertTrue(version.playerReady());
        assertStaysCovered();
    }

    @Test public void unreadableAnalyzerIdentityRevokesExistingSamples() {
        becomeSelective();
        assertFalse(version.verify(null, System.nanoTime()));
        assertStaysCovered();
    }

    private void becomeSelective() {
        version.playerOpened(ORIGINAL);
        assertTrue(version.verify(ORIGINAL, System.nanoTime()));
        timeline.add(0, FACE);
        assertEquals(4, timeline.boxesAt(0).length);
    }

    private void assertStaysCovered() {
        version.playerOpened(ORIGINAL);
        assertFalse(version.verify(ORIGINAL, System.nanoTime()));
        timeline.add(0, FACE);
        assertSame(FaceTimeline.ALL, timeline.boxesAt(0));
    }

    private static LocalVideoVersion.Identity identity(LocalVideoVersion.FileStamp file,
            long offset, long length, Long size, Long modified) {
        return new LocalVideoVersion.Identity(file, offset, length, size, modified);
    }
}
