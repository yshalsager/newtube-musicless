package com.newtube.mobile.downloads;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

import org.junit.Test;

/** A head laid out like YouTube's: ftyp, moov, sidx (5 s chunks of 1000, 2000, 3000... bytes). */
public class DashIndexTest {
    private static final int TIMESCALE = 1000;

    private static byte[] box(String type, byte[] body) {
        return ByteBuffer.allocate(8 + body.length).putInt(8 + body.length).put(type.getBytes()).put(body).array();
    }

    private static byte[] head(int chunks, long firstOffset) {
        ByteBuffer sidx = ByteBuffer.allocate(24 + 12 * chunks);
        sidx.putInt(0).putInt(1).putInt(TIMESCALE).putInt(0).putInt((int) firstOffset).putShort((short) 0).putShort((short) chunks);
        for (int i = 0; i < chunks; i++) {
            sidx.putInt(1000 * (i + 1)).putInt(5 * TIMESCALE).putInt(0x90000000);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(box("ftyp", new byte[16]), 0, 24);
        out.write(box("moov", new byte[92]), 0, 100);
        byte[] s = box("sidx", sidx.array());
        out.write(s, 0, s.length);
        return out.toByteArray();
    }

    @Test
    public void runCoversTheClipFromItsChunkStarts() throws IOException {
        byte[] head = head(10, 0);
        DashIndex index = DashIndex.parse(head);
        assertEquals(124, index.headerBytes);
        assertEquals(50_000_000, index.durationUs());

        // 12 s .. 21 s: chunks 2 (10-15 s), 3 and 4 (20-25 s).
        DashIndex.Run run = index.run(12_000_000, 21_000_000);
        assertEquals(10_000_000, run.originUs);
        assertEquals(head.length + 1000 + 2000, run.offset);
        assertEquals(3000 + 4000 + 5000, run.length);
        assertEquals(25_000_000, run.endUs);
    }

    @Test
    public void clipOnAChunkBoundaryTakesNoExtraChunk() throws IOException {
        DashIndex.Run run = DashIndex.parse(head(10, 0)).run(10_000_000, 15_000_000);
        assertEquals(10_000_000, run.originUs);
        assertEquals(3000, run.length);
    }

    @Test
    public void clipPastTheEndStopsAtTheLastChunk() throws IOException {
        byte[] head = head(10, 16);
        DashIndex.Run run = DashIndex.parse(head).run(48_000_000, 99_000_000);
        assertEquals(45_000_000, run.originUs);
        assertEquals(head.length + 16 + 45_000, run.offset); // the sidx's first_offset is honoured
        assertEquals(10_000, run.length);
        assertEquals(50_000_000, run.endUs);
    }

    @Test
    public void headWithoutAnIndexIsRefused() {
        try {
            DashIndex.parse(box("ftyp", new byte[16]));
            fail();
        } catch (IOException expected) {
        }
    }

    @Test
    public void readsTheEndOfAnIndexRange() {
        assertEquals(2296, DashIndex.indexEnd("741-2296"));
        assertEquals(-1, DashIndex.indexEnd(null));
        assertEquals(-1, DashIndex.indexEnd("741"));
    }
}
