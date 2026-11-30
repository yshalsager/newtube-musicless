package com.newtube.mobile.modesty;

import android.media.MediaExtractor;
import android.media.MediaFormat;

import com.newtube.mobile.downloads.DashIndex;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * A YouTube DASH video part read a few chunks at a time: its header (ftyp + moov) and chunk index
 * (sidx) once, then each run of chunks joined to the header into a small file that MediaExtractor
 * reads. That file's times start at 0, so the run's start from the index is added back. Each
 * source has its own file: a stopped analyzer may still finish a fetch and write it.
 */
final class DashSource implements FaceAnalyzer.Source {
    /** Bytes [start, end] of the part. */
    interface Ranges {
        byte[] get(long start, long end) throws IOException;
    }

    /** How much video one fetch covers (whole chunks, ~5 s each on YouTube). */
    static final long PART_US = 10_000_000;

    private final Ranges ranges;
    private final long indexEnd;
    private final File dir;
    private File file;
    private DashIndex index;
    private byte[] header;
    private MediaExtractor extractor;
    private long originUs, endUs;

    DashSource(Ranges ranges, long indexEnd, File dir) {
        this.ranges = ranges;
        this.indexEnd = indexEnd;
        this.dir = dir;
    }

    @Override
    public MediaFormat open(long startUs) throws IOException {
        byte[] head = ranges.get(0, indexEnd);
        index = DashIndex.parse(head);
        header = Arrays.copyOf(head, index.headerBytes);
        file = File.createTempFile("modesty_part", ".mp4", dir);
        load(startUs);
        return extractor.getTrackFormat(0);
    }

    @Override
    public void seekTo(long us) throws IOException {
        load(us);
    }

    private void load(long us) throws IOException {
        DashIndex.Run run = index.run(us, us + PART_US);
        byte[] body = ranges.get(run.offset, run.offset + run.length - 1);
        closeExtractor();
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(header);
            out.write(body);
        }
        extractor = new MediaExtractor();
        extractor.setDataSource(file.getPath());
        extractor.selectTrack(0);
        originUs = run.originUs;
        endUs = run.endUs;
        android.util.Log.i("Modesty", "part " + originUs / 1000 + "-" + endUs / 1000 + " ms, " + body.length / 1024 + " KB");
    }

    @Override
    public int read(ByteBuffer buffer) throws IOException {
        int size = extractor.readSampleData(buffer, 0);
        if (size < 0 && endUs < index.durationUs()) {
            load(endUs);
            size = extractor.readSampleData(buffer, 0);
        }
        return size;
    }

    @Override
    public long timeUs() {
        return extractor.getSampleTime() + originUs;
    }

    @Override
    public void advance() {
        extractor.advance();
    }

    @Override
    public void release() {
        closeExtractor();
        if (file != null) file.delete();
    }

    private void closeExtractor() {
        if (extractor != null) {
            extractor.release();
            extractor = null;
        }
    }
}
