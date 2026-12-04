package com.newtube.mobile.modesty;

import android.content.Context;
import android.content.SharedPreferences;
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
 * Verified local files and indexed YouTube DASH streams are analyzed; other sources stay covered.
 */
public final class ModestyFilter {
    private static final String PREFS = "newtube_modesty", KEY_WHO = "cover_who", KEY_STYLE = "cover_style",
            KEY_NSFW = "cover_nsfw";
    /** {@link #who} when the switch is off; otherwise one of FaceTimeline's EVERYONE / WOMEN / MEN. */
    public static final int OFF = 0;
    private static volatile FaceTimeline timeline = new FaceTimeline();
    @Nullable private static FaceAnalyzer analyzer;
    @Nullable private static CensorRenderer renderer; // main thread only
    private static java.lang.ref.WeakReference<android.view.TextureView> consumer = new java.lang.ref.WeakReference<>(null);

    private static boolean consumerVisible;

    public static void attachConsumer(android.view.TextureView view) {
        consumer = new java.lang.ref.WeakReference<>(view);
        consumerVisible = isOn(view.getContext()); // force the initial layer state
        setConsumerVisible(!isOn(view.getContext()));
    }

    private static void setConsumerVisible(boolean visible) {
        android.view.TextureView view = consumer.get();
        if (view == null || consumerVisible == visible) return;
        consumerVisible = visible;
        // Hide the layer, not the View; its SurfaceTexture must keep consuming buffers.
        android.graphics.Paint paint = new android.graphics.Paint();
        paint.setAlpha(visible ? 255 : 0);
        view.setLayerPaint(paint);
    }

    public static boolean consumerUpdated(android.view.TextureView view, long timestamp) {
        if (consumer.get() != view) return false;
        boolean visible = !isOn(view.getContext()) || (renderer != null && renderer.posted(timestamp));
        setConsumerVisible(visible);
        return visible;
    }
    /** Downloaded together (about 16 MB gzipped) from the models release the first time Cover is on. */
    static final String[] MODELS = {"yunet.onnx", "genderage.onnx", "yolo11n-seg.onnx", "nsfw_mnv2_140_int8.onnx"};
    private static final String[] HASHES = {
            "8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4",
            "4fde69b1c810857b88c64a335084f1c3fe8f01246c9a191b48c7bb756d6652fb",
            "8689867958005c6e8a0362524f1bcfb8029f0e5e5b16ef83d37e66eea4513b68",
            "6070dd6da875025b4c8df960a3a46dff583fb2bf8a499e214f98a8984674bba9"};
    @Nullable private static MusiclessModels models;

    private ModestyFilter() { }

    /** The video policy, independent of model download progress. */
    public static int settingsKey(Context context) {
        return who(context) * 8 + style(context) * 2 + (nsfw(context) ? 1 : 0);
    }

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

    public static void onSeek(long positionUs) { timeline.seek(positionUs); }

    static FaceTimeline currentTimeline() { return timeline; }

    @Nullable static synchronized FaceTimeline analysisForHold(Object source) {
        if (analyzer == null || !analyzer.available()) return null;
        // A hold can wait for a fresh check; readiness and rendering still require one.
        if (source instanceof LocalVideoVersion && !((LocalVideoVersion) source).verifiedForHold()) return null;
        return timelineFor(source);
    }

    @Nullable static Object sourceOf(androidx.media3.common.Format format) {
        if (format.metadata == null) return null;
        Object local = format.metadata.getFirstEntryOfType(LocalVideoVersion.class);
        return local != null ? local : format.metadata.getFirstEntryOfType(Stream.class);
    }

    @Nullable static FaceTimeline timelineFor(Object source) {
        FaceTimeline current = timeline;
        return current.matches(source) ? current : null;
    }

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

    /** An in-process identity shared by the generated source and its decoded video formats. */
    public static final class Stream implements androidx.media3.common.Metadata.Entry {
        private final String url;
        private final long indexEnd;

        Stream(String url, long indexEnd) {
            this.url = url;
            this.indexEnd = indexEnd;
        }

        public boolean matchesIndex(String baseUrl, androidx.media3.exoplayer.dash.manifest.RangedUri index) {
            return url.equals(baseUrl) && url.equals(index.resolveUriString(baseUrl))
                    && index.start >= 0 && index.start <= indexEnd && index.length == indexEnd - index.start + 1;
        }
    }

    @Nullable public static Stream stream(@Nullable List<MediaFormat> formats) {
        MediaFormat format = analysisFormat(formats);
        return format == null || format.getUrl() == null ? null
                : new Stream(format.getUrl(), DashIndex.indexEnd(format.getIndex()));
    }

    public static synchronized void onSourceOpened(Context context, @Nullable Object tag) {
        stop();
        if (!isOn(context)) return;
        Context app = context.getApplicationContext();
        FaceAnalyzer.Source source;
        if (tag instanceof LocalVideoVersion) {
            source = new FaceAnalyzer.LocalSource(app, (LocalVideoVersion) tag);
        } else if (tag instanceof Stream) {
            Stream stream = (Stream) tag;
            StreamFetcher fetcher = new StreamFetcher(Media3SourceFactory.MEDIA_USER_AGENT);
            source = new DashSource((start, end) -> fetcher.fetchBytes(stream.url, start, end), stream.indexEnd);
        } else {
            return;
        }
        timeline = new FaceTimeline(who(context), style(context), nsfw(context), tag);
        analyzer = new FaceAnalyzer(app, source, timeline);
        analyzer.start();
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
    @Nullable
    public static Surface surfaceFor(Context context, ExoPlayer player, Surface output) {
        setConsumerVisible(!isOn(context));
        if (!isOn(context)) {
            releaseRenderer();
            return output;
        }
        if (renderer == null || !renderer.canRenderTo(output)) {
            releaseRenderer();
            try {
                renderer = new CensorRenderer(output, failed -> new android.os.Handler(android.os.Looper.getMainLooper())
                        .post(() -> {
                            if (renderer == failed) setConsumerVisible(false);
                        }));
            } catch (RuntimeException | LinkageError e) {
                android.util.Log.e("Modesty", "Cover output unavailable", e);
                return null;
            }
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
        if (renderer != null) setConsumerVisible(false);
        timeline = new FaceTimeline();
        if (analyzer != null) {
            analyzer.stop();
            analyzer = null;
        }
    }

    private static void settingsChanged(Context context) {
        stop();
        if (isOn(context)) {
            setConsumerVisible(false);
            models(context).start();
        }
        Thumbnails.settingsChanged(context);
    }

    public static void addSettingsListener(Context context, SharedPreferences.OnSharedPreferenceChangeListener listener) {
        prefs(context).registerOnSharedPreferenceChangeListener(listener);
    }

    public static void removeSettingsListener(Context context, SharedPreferences.OnSharedPreferenceChangeListener listener) {
        prefs(context).unregisterOnSharedPreferenceChangeListener(listener);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
