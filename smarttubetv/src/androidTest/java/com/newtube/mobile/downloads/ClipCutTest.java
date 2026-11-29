package com.newtube.mobile.downloads;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.newtube.mobile.player.MusiclessFile;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.Arrays;

/**
 * "Part of the video" on 20 s DASH fixtures laid out like YouTube's parts (ftyp, moov, sidx, then
 * 2 s chunks that start on keyframes): 0:09-0:13 from the chunks alone, the way the download
 * fetches it, and from the whole parts, the fallback. Both start on the keyframe at 0:08.
 * The video has no B-frames: Android 7's muxer refuses frames out of display order.
 */
@RunWith(AndroidJUnit4.class)
public class ClipCutTest {
    private static final long FROM_US = 9_000_000, TO_US = 13_000_000, KEYFRAME_US = 8_000_000;

    @Test(timeout = 60000)
    public void clipFromTheChunksAloneStartsAtZeroOnTheKeyframe() throws Exception {
        File video = fixture("musicless/dash_v.mp4"), audio = fixture("musicless/dash_a.m4a");
        DashIndex.Run videoRun = DashIndex.parse(head(video)).run(FROM_US, TO_US);
        File videoPart = chunksOnly(video, videoRun);
        DashIndex.Run audioRun = DashIndex.parse(head(audio)).run(videoRun.originUs, TO_US);
        File audioPart = chunksOnly(audio, audioRun);
        assertTrue("fetched " + videoPart.length() + " of " + video.length(), videoPart.length() < video.length() / 2);

        assertClip(MusiclessFile.Source.of(videoPart), videoRun.originUs, MusiclessFile.Source.of(audioPart), audioRun.originUs);
    }

    @Test(timeout = 60000)
    public void clipFromTheWholePartsIsTheSame() throws Exception {
        assertClip(MusiclessFile.Source.of(fixture("musicless/dash_v.mp4")), 0,
                MusiclessFile.Source.of(fixture("musicless/dash_a.m4a")), 0);
    }

    /** DownloadJob.cut, then the muxer: both tracks from 0, as long as 0:08-0:13. */
    private static void assertClip(MusiclessFile.Source video, long videoOriginUs, MusiclessFile.Source audio,
                                   long audioOriginUs) throws Exception {
        long zeroUs = videoOriginUs + MediaMuxHelper.keyframeAtOrBefore(video, FROM_US - videoOriginUs);
        assertEquals(KEYFRAME_US, zeroUs, 1000);

        File out = new File(targetCache(), "clip.mp4");
        MediaMuxer muxer = new MediaMuxer(out.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        long durationMs = MediaMuxHelper.mux(video.window(zeroUs - videoOriginUs, TO_US - videoOriginUs),
                audio.window(zeroUs - audioOriginUs, TO_US - audioOriginUs), muxer, (timeUs, totalUs) -> true);
        muxer.release();
        assertEquals(5000, durationMs, 100); // to the last frame, not past it

        MediaExtractor extractor = new MediaExtractor();
        extractor.setDataSource(out.getPath());
        assertEquals(2, extractor.getTrackCount());
        for (int i = 0; i < 2; i++) {
            MediaFormat format = extractor.getTrackFormat(i);
            extractor.selectTrack(i);
            extractor.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            assertTrue(format.getString(MediaFormat.KEY_MIME) + " starts at " + extractor.getSampleTime(),
                    extractor.getSampleTime() < 50_000);
            long trackUs = format.getLong(MediaFormat.KEY_DURATION);
            assertTrue(format.getString(MediaFormat.KEY_MIME) + " lasts " + trackUs, Math.abs(trackUs - 5_000_000) < 150_000);
            extractor.unselectTrack(i);
        }
        extractor.release();
    }

    /** The part's first 4 KB: enough for the fixtures' header and index. */
    private static byte[] head(File file) throws Exception {
        byte[] head = new byte[(int) Math.min(4096, file.length())];
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            in.readFully(head);
        }
        return head;
    }

    /** What the download writes for a clip: the header, then the run's bytes. */
    private static File chunksOnly(File whole, DashIndex.Run run) throws Exception {
        DashIndex index = DashIndex.parse(head(whole));
        File part = new File(targetCache(), whole.getName() + ".part");
        try (RandomAccessFile in = new RandomAccessFile(whole, "r"); OutputStream out = new FileOutputStream(part)) {
            out.write(Arrays.copyOf(head(whole), index.headerBytes));
            byte[] run_ = new byte[(int) run.length];
            in.seek(run.offset);
            in.readFully(run_);
            out.write(run_);
        }
        return part;
    }

    private static File targetCache() {
        return InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir();
    }

    private static File fixture(String name) throws Exception {
        Context test = InstrumentationRegistry.getInstrumentation().getContext();
        File file = new File(targetCache(), name.replace('/', '-'));
        try (InputStream in = test.getAssets().open(name); OutputStream out = new FileOutputStream(file)) {
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) > 0; ) out.write(buffer, 0, n);
        }
        return file;
    }
}
