package com.newtube.mobile.downloads;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class ClipTimeTest {
    @Test
    public void parsesSecondsMinutesAndHours() {
        assertEquals(75_000, ClipTime.parse("75"));
        assertEquals(75_000, ClipTime.parse("1:15"));
        assertEquals(3_675_000, ClipTime.parse(" 1:01:15 "));
        assertEquals(0, ClipTime.parse("0:00"));
    }

    @Test
    public void rejectsWhatIsNotATime() {
        assertEquals(-1, ClipTime.parse(""));
        assertEquals(-1, ClipTime.parse("1:75"));
        assertEquals(-1, ClipTime.parse("1:2:3:4"));
        assertEquals(-1, ClipTime.parse("-5"));
        assertEquals(-1, ClipTime.parse("1:"));
        assertEquals(-1, ClipTime.parse("a:10"));
    }

    @Test
    public void formatsShortAndLong() {
        assertEquals("0:05", ClipTime.format(5_400));
        assertEquals("12:30", ClipTime.format(750_000));
        assertEquals("1:01:15", ClipTime.format(3_675_000));
        assertEquals("12:30–18:00", ClipTime.range(750_000, 1_080_000));
    }
}
