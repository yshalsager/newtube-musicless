package com.newtube.mobile.downloads;

import java.util.Locale;

/** Times typed and shown for a clip: "75", "1:15", "1:01:15". */
final class ClipTime {
    private ClipTime() {
    }

    /** @return milliseconds, or -1 when it isn't a time */
    static long parse(String text) {
        String[] parts = text.trim().split(":", -1);
        if (parts.length > 3) {
            return -1;
        }
        long seconds = 0;
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i].trim();
            if (part.isEmpty() || part.length() > 6 || !part.matches("\\d+")) {
                return -1;
            }
            long value = Long.parseLong(part);
            if (i > 0 && value >= 60) {
                return -1; // minutes and seconds after the first field stay under 60
            }
            seconds = seconds * 60 + value;
        }
        return seconds * 1000;
    }

    static String format(long ms) {
        long s = ms / 1000;
        return s >= 3600 ? String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                : String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    /** "12:30–18:00" for labels. */
    static String range(long fromMs, long toMs) {
        return format(fromMs) + "–" + format(toMs);
    }
}
