package com.newtube.mobile.modesty;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.view.Surface;

import androidx.annotation.Nullable;
import androidx.media3.exoplayer.ExoPlayer;

import com.liskovsoft.mediaserviceinterfaces.data.MediaFormat;
import com.liskovsoft.smartyoutubetv2.tv.BuildConfig;
import com.newtube.mobile.downloads.DashIndex;
import com.newtube.mobile.downloads.DownloadOptions;
import com.newtube.mobile.downloads.StreamFetcher;
import com.newtube.mobile.player.Media3SourceFactory;
import com.newtube.mobile.player.MusiclessModels;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Prototype "Cover faces": the switch, the timeline the effect reads, and the analyzer feeding it.
 * Phone files and YouTube DASH streams (a 360p H.264 copy) are analyzed; anything else stays
 * fully covered while it's on.
 */
public final class ModestyFilter {
    private static final String PREFS = "newtube_modesty", KEY_WHO = "cover_who", KEY_STYLE = "cover_style",
            KEY_NSFW = "cover_nsfw";
    /** {@link #who} when the switch is off; otherwise one of FaceTimeline's EVERYONE / WOMEN / MEN. */
    public static final int OFF = 0;
    private static volatile FaceTimeline timeline = new FaceTimeline();
    @Nullable private static FaceAnalyzer analyzer;
    @Nullable private static CensorRenderer renderer; // main thread only
    /** Downloaded together (about 16 MB gzipped) from the models release the first time Cover is on. */
    static final String[] MODELS = {"yunet.onnx", "genderage.onnx", "yolo11n-seg.onnx", "nsfw_mnv2_140_int8.onnx"};
    private static final String[] HASHES = {
            "8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4",
            "4fde69b1c810857b88c64a335084f1c3fe8f01246c9a191b48c7bb756d6652fb",
            "8689867958005c6e8a0362524f1bcfb8029f0e5e5b16ef83d37e66eea4513b68",
            "6070dd6da875025b4c8df960a3a46dff583fb2bf8a499e214f98a8984674bba9"};
    @Nullable private static MusiclessModels models;

    private ModestyFilter() { }

    public static int who(Context context) {
        return prefs(context).getInt(KEY_WHO, OFF);
    }

    /** One of FaceTimeline's FACE / BODY / OUTLINE / FRAME. */
    public static int style(Context context) {
        return prefs(context).getInt(KEY_STYLE, FaceTimeline.FACE);
    }

    public static void setStyle(Context context, int style) {
        prefs(context).edit().putInt(KEY_STYLE, style).apply();
        settingsChanged(context);
    }

    /** Cover indecent scenes whole. */
    public static boolean nsfw(Context context) {
        return prefs(context).getBoolean(KEY_NSFW, false);
    }

    public static void setNsfw(Context context, boolean on) {
        prefs(context).edit().putBoolean(KEY_NSFW, on).apply();
        settingsChanged(context);
    }

    public static boolean isOn(Context context) {
        return who(context) != OFF || nsfw(context);
    }

    public static void setWho(Context context, int who) {
        prefs(context).edit().putInt(KEY_WHO, who).apply();
        settingsChanged(context);
    }

    static FaceTimeline timeline() { return timeline; }

    /** The models' download; until it's ready everything Cover looks at stays covered. */
    public static synchronized MusiclessModels models(Context context) {
        if (models == null) {
            models = new MusiclessModels(new File(context.getApplicationContext().getNoBackupFilesDir(), "modesty"),
                    BuildConfig.MUSICLESS_MODEL_BASE_URL, MODELS, HASHES, "Cover models");
        }
        return models;
    }

    /** A downloaded model's file; throws while the download isn't done. */
    static String model(Context context, String name) throws IOException {
        MusiclessModels m = models(context);
        if (m.status != MusiclessModels.Status.READY) throw new IOException("Cover models aren't downloaded");
        return m.path(Arrays.asList(MODELS).indexOf(name));
    }

    /**
     * A new source: a phone file, or a stream with these adaptive formats (null when neither is
     * known). A fresh timeline covers everything until it's analyzed; a stream without a
     * readable low-resolution H.264 copy stays covered.
     */
    public static synchronized void onSourceOpened(Context context, @Nullable Uri localUri,
                                                   @Nullable List<MediaFormat> streamFormats) {
        stop();
        timeline = new FaceTimeline(who(context), style(context), nsfw(context));
        if (!isOn(context)) return;
        Context app = context.getApplicationContext();
        FaceAnalyzer.Source source = null;
        if (localUri != null) {
            source = new FaceAnalyzer.LocalSource(app, localUri);
        } else {
            MediaFormat format = analysisFormat(streamFormats);
            if (format != null) {
                StreamFetcher fetcher = new StreamFetcher(Media3SourceFactory.MEDIA_USER_AGENT);
                String url = format.getUrl();
                source = new DashSource((start, end) -> fetcher.fetchBytes(url, start, end),
                        DashIndex.indexEnd(format.getIndex()), app.getCacheDir());
            }
        }
        if (source != null) {
            analyzer = new FaceAnalyzer(app, source, timeline);
            analyzer.start();
        }
    }

    /** The stream copy to analyze: H.264 with a chunk index, nearest 360p. */
    @Nullable
    static MediaFormat analysisFormat(@Nullable List<MediaFormat> formats) {
        MediaFormat best = null;
        for (MediaFormat f : formats != null ? formats : Collections.<MediaFormat>emptyList()) {
            if (!DownloadOptions.isAvcVideo(f) || f.isOtf() || DashIndex.indexEnd(f.getIndex()) <= 0) continue;
            if (best == null || Math.abs(shortSide(f) - 360) < Math.abs(shortSide(best) - 360)) best = f;
        }
        return best;
    }

    private static int shortSide(MediaFormat f) {
        return f.getWidth() > 0 ? Math.min(f.getWidth(), f.getHeight()) : f.getHeight();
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

    private static void settingsChanged(Context context) {
        if (isOn(context)) models(context).start();
        Thumbnails.settingsChanged(context);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
