package com.newtube.mobile.downloads;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * The chunk index (sidx) at the head of a YouTube DASH part, so a clip fetches only the chunks
 * it covers. YouTube's parts are ftyp, moov, one sidx, then moof/mdat chunks that each start on
 * a keyframe and use moof-relative offsets, so the header plus one contiguous run of chunks is a
 * playable file on its own (checked on Android 7 and 13 with real streams).
 */
public final class DashIndex {
    /** Bytes before the sidx (ftyp + moov): the start of a clip's part file. */
    public final int headerBytes;
    /** Chunk i is bytes [offsets[i], offsets[i + 1]) and starts at startUs[i]; one extra entry ends the last. */
    private final long[] offsets;
    private final long[] startUs;

    /** One contiguous run of chunks. */
    public static final class Run {
        public final long offset;
        public final long length;
        /** Where the run starts in the video's own time: the part file's time 0. */
        public final long originUs;
        /** Where the next chunk after the run starts. */
        public final long endUs;

        Run(long offset, long length, long originUs, long endUs) {
            this.offset = offset;
            this.length = length;
            this.originUs = originUs;
            this.endUs = endUs;
        }
    }

    private DashIndex(int headerBytes, long[] offsets, long[] startUs) {
        this.headerBytes = headerBytes;
        this.offsets = offsets;
        this.startUs = startUs;
    }

    /** @param head the part's first bytes, through the end of its sidx */
    public static DashIndex parse(byte[] head) throws IOException {
        ByteBuffer b = ByteBuffer.wrap(head);
        int at = 0;
        while (at + 8 <= head.length) {
            long size = b.getInt(at) & 0xffffffffL;
            int type = b.getInt(at + 4);
            int header = 8;
            if (size == 1) {
                size = b.getLong(at + 8);
                header = 16;
            }
            if (size < header) {
                throw new IOException("bad box at " + at);
            }
            if (type == 0x73696478) { // "sidx"
                if (at + size > head.length) {
                    throw new IOException("sidx cut short");
                }
                return parseSidx(b, at, (int) size, header);
            }
            at += size;
        }
        throw new IOException("no sidx");
    }

    private static DashIndex parseSidx(ByteBuffer b, int at, int size, int header) throws IOException {
        int p = at + header;
        int version = b.get(p) & 0xff;
        long timescale = b.getInt(p + 8) & 0xffffffffL;
        long time, first;
        if (version == 0) {
            time = b.getInt(p + 12) & 0xffffffffL;
            first = b.getInt(p + 16) & 0xffffffffL;
            p += 20;
        } else {
            time = b.getLong(p + 12);
            first = b.getLong(p + 20);
            p += 28;
        }
        int count = b.getShort(p + 2) & 0xffff;
        p += 4;
        if (timescale == 0 || count == 0) {
            throw new IOException("empty sidx");
        }
        long[] offsets = new long[count + 1];
        long[] startUs = new long[count + 1];
        long offset = at + size + first;
        for (int i = 0; i < count; i++, p += 12) {
            int reference = b.getInt(p);
            if (reference < 0) {
                throw new IOException("nested sidx"); // points at another index, not at media
            }
            offsets[i] = offset;
            startUs[i] = time * 1_000_000L / timescale;
            offset += reference;
            time += b.getInt(p + 4) & 0xffffffffL;
        }
        offsets[count] = offset;
        startUs[count] = time * 1_000_000L / timescale;
        return new DashIndex(at, offsets, startUs);
    }

    /** The video's length per the index. */
    public long durationUs() {
        return startUs[startUs.length - 1];
    }

    /** The chunks covering [fromUs, toUs): from the one holding fromUs to the one holding toUs. */
    public Run run(long fromUs, long toUs) {
        int last = startUs.length - 2;
        int first = 0;
        while (first < last && startUs[first + 1] <= fromUs) first++;
        int end = first;
        while (end < last && startUs[end + 1] < toUs) end++;
        return new Run(offsets[first], offsets[end + 1] - offsets[first], startUs[first], startUs[end + 1]);
    }

    /** "741-2296" (the format's index range) -> 2296; -1 when absent or not a range. */
    public static long indexEnd(String range) {
        int dash = range != null ? range.indexOf('-') : -1;
        try {
            return dash > 0 ? Long.parseLong(range.substring(dash + 1).trim()) : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
