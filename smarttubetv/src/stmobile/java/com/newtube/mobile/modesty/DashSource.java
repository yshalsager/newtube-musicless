package com.newtube.mobile.modesty;

import android.media.MediaDataSource;
import android.media.MediaExtractor;
import android.media.MediaFormat;

import com.newtube.mobile.downloads.DashIndex;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * A YouTube DASH video part read a few chunks at a time: its header (ftyp + moov) and chunk index
 * (sidx) once, then a bounded fragment at a time from memory. The fragment must start at 0;
 * the run's origin from the index is added back.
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
    private DashIndex index;
    private byte[] header;
    private MediaExtractor extractor;
    private long originUs, endUs;

    DashSource(Ranges ranges, long indexEnd) {
        this.ranges = ranges;
        this.indexEnd = indexEnd;
    }

    @Override
    public MediaFormat open(long startUs) throws IOException {
        byte[] head = ranges.get(0, indexEnd);
        index = DashIndex.parse(head);
        header = Arrays.copyOf(head, index.headerBytes);
        load(startUs);
        return extractor.getTrackFormat(0);
    }

    @Override
    public void seekTo(long us) throws IOException {
        load(us);
    }

    private void load(long us) throws IOException {
        DashIndex.Run run = index.run(us, us + 1);
        if (run.endUs - run.originUs > PART_US || run.offset < 0 || run.length <= 0
                || run.offset > Long.MAX_VALUE - run.length) throw new IOException("Invalid DASH fragment");
        closeExtractor();
        byte[] body = ranges.get(run.offset, run.offset + run.length - 1);
        byte[] init = header;
        extractor = new MediaExtractor();
        extractor.setDataSource(new MediaDataSource() {
            @Override
            public int readAt(long position, byte[] buffer, int offset, int size) {
                if (size == 0) return 0;
                if (position < 0 || position >= getSize()) return -1;
                byte[] part = position < init.length ? init : body;
                int start = (int) (position < init.length ? position : position - init.length);
                int count = Math.min(size, part.length - start);
                System.arraycopy(part, start, buffer, offset, count);
                return count;
            }

            @Override public long getSize() { return (long) init.length + body.length; }
            @Override public void close() { }
        });
        if (extractor.getTrackCount() != 1) throw new IOException("Ambiguous DASH fragment tracks");
        String mime = extractor.getTrackFormat(0).getString(MediaFormat.KEY_MIME);
        if (!"video/avc".equals(mime)) throw new IOException("Unexpected DASH fragment codec");
        extractor.selectTrack(0);
        if (extractor.getSampleTime() != 0) throw new IOException("Unexpected DASH fragment origin");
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
        if (size >= 0 && (timeUs() < originUs || timeUs() >= endUs)) {
            throw new IOException("DASH sample outside its fragment");
        }
        return size;
    }

    @Override
    public boolean canReadThrough(long horizonUs) {
        return extractor.getSampleTime() >= 0 || endUs >= index.durationUs()
                || index.run(endUs, endUs + 1).endUs <= horizonUs;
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
        header = null;
        index = null;
    }

    private void closeExtractor() {
        if (extractor != null) {
            extractor.release();
            extractor = null;
        }
    }
}
