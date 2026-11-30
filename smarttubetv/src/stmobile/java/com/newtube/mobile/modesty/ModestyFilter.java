package com.newtube.mobile.modesty;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.view.Surface;

import androidx.annotation.Nullable;
import androidx.media3.exoplayer.ExoPlayer;

/**
 * Prototype "Cover faces": the switch, the timeline the effect reads, and the analyzer feeding it.
 * Only phone files are analyzed so far; any other source stays fully covered while it's on.
 */
public final class ModestyFilter {
    private static final String PREFS = "newtube_modesty", KEY_ON = "cover_faces";
    private static volatile FaceTimeline timeline = new FaceTimeline();
    @Nullable private static FaceAnalyzer analyzer;
    @Nullable private static CensorRenderer renderer; // main thread only

    private ModestyFilter() { }

    public static boolean isOn(Context context) {
        return prefs(context).getBoolean(KEY_ON, false);
    }

    public static void setOn(Context context, boolean on) {
        prefs(context).edit().putBoolean(KEY_ON, on).apply();
    }

    static FaceTimeline timeline() { return timeline; }

    /** A new source: analyze it if it's a phone file; a fresh timeline covers everything until then. */
    public static synchronized void onSourceOpened(Context context, @Nullable Uri localUri) {
        stop();
        timeline = new FaceTimeline();
        if (localUri != null && isOn(context)) {
            analyzer = new FaceAnalyzer(context.getApplicationContext(), localUri, timeline);
            analyzer.start();
        }
    }

    /**
     * The surface {@code player} should render into to show on {@code output}: the renderer's input
     * while the switch is on (it outlives players, like the session surface), else {@code output}.
     */
    public static Surface surfaceFor(Context context, ExoPlayer player, Surface output) {
        if (!isOn(context)) {
            releaseRenderer();
            return output;
        }
        if (renderer == null || renderer.output() != output) {
            releaseRenderer();
            renderer = new CensorRenderer(output);
        }
        player.setVideoFrameMetadataListener(renderer);
        return renderer.inputSurface();
    }

    /** Before the output surface goes away, or once the switch is off. */
    public static void releaseRenderer() {
        if (renderer != null) {
            renderer.release();
            renderer = null;
        }
    }

    public static synchronized void stop() {
        if (analyzer != null) {
            analyzer.stop();
            analyzer = null;
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
