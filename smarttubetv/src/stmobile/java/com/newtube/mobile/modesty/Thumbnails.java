package com.newtube.mobile.modesty;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.Key;
import com.bumptech.glide.load.Options;
import com.bumptech.glide.load.ResourceDecoder;
import com.bumptech.glide.load.engine.Resource;
import com.bumptech.glide.load.engine.bitmap_recycle.BitmapPool;
import com.bumptech.glide.load.resource.bitmap.BitmapResource;
import com.bumptech.glide.load.resource.bitmap.Downsampler;
import com.bumptech.glide.signature.ObjectKey;
import com.newtube.mobile.player.MusiclessModels;

import java.io.IOException;
import java.util.Collections;
import java.util.List;

/**
 * Cover people in pictures too (thumbnails, avatars): a Glide decoder in front of the stock one
 * that runs the player's checks on the decoded picture and pixelates what they cover. One picture
 * is one frame: a face's gender comes from its single reading, unsure stays covered.
 */
public final class Thumbnails {
    private static final String TAG = "Modesty";
    private static final Object LOCK = new Object();
    // models are kept while the switch is on (closed by settingsChanged); Glide decodes on a couple of threads, one picture at a time here
    private static YuNet yunet;
    private static GenderVoter voter;
    private static PersonDetector persons;
    private static NsfwDetector nsfw;

    private Thumbnails() { }

    /** Wraps a stock decoder (stream or byte buffer); passes through while Cover is off. */
    public static <T> ResourceDecoder<T, Bitmap> decoder(Context context, ResourceDecoder<T, Bitmap> stock, BitmapPool pool) {
        Context app = context.getApplicationContext();
        return new ResourceDecoder<T, Bitmap>() {
            @Override
            public boolean handles(@NonNull T source, @NonNull Options options) throws IOException {
                return ModestyFilter.isOn(app) && stock.handles(source, options);
            }

            @Nullable
            @Override
            public Resource<Bitmap> decode(@NonNull T source, int width, int height, @NonNull Options options) throws IOException {
                // pixels must be readable and writable: no hardware bitmaps
                Options readable = new Options();
                readable.putAll(options);
                readable.set(Downsampler.ALLOW_HARDWARE_CONFIG, false);
                Resource<Bitmap> decoded = stock.decode(source, width, height, readable);
                if (decoded == null) return null;
                Bitmap bitmap = decoded.get();
                Bitmap covered = cover(app, bitmap);
                if (covered == bitmap) return decoded;
                decoded.recycle();
                return BitmapResource.obtain(covered, pool);
            }
        };
    }

    /** {@code bitmap} with what Cover hides pixelated: the same bitmap if mutable, else a copy. */
    static Bitmap cover(Context context, Bitmap bitmap) {
        int w = bitmap.getWidth(), h = bitmap.getHeight();
        int[] pixels = new int[w * h];
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h);
        float[] boxes;
        byte[] mask = null;
        int maskW = 64, maskH = 64;
        MusiclessModels models = ModestyFilter.models(context);
        if (models.status != MusiclessModels.Status.READY) {
            models.start();
            pixelate(pixels, w, h, FaceTimeline.ALL, null, 0, 0);
            return withPixels(bitmap, pixels);
        }
        try {
            FaceTimeline t = new FaceTimeline(ModestyFilter.who(context), ModestyFilter.style(context), ModestyFilter.nsfw(context));
            Frame frame = new Pixels(pixels, w, h);
            synchronized (LOCK) {
                open(context, t);
                float[] faces = t.wantsFaces() ? yunet.detect(frame) : FaceTimeline.NONE;
                List<PersonDetector.Person> people = t.wantsPeople() ? persons.detect(frame)
                        : Collections.<PersonDetector.Person>emptyList();
                boolean flagged = t.wantsNsfw() && nsfw.fires(frame);
                t.restart(0);
                int[] ids = t.add(0, faces, people, flagged);
                for (int i = 0; i < ids.length; i++) {
                    if (t.wantsVote(ids[i])) t.vote(ids[i], voter.vote(frame, faces, 4 * i, GenderVoter.PICTURE_FLOOR));
                }
            }
            t.add(Long.MAX_VALUE / 2, FaceTimeline.NONE); // the picture is all there is: its faces are done
            boxes = t.boxesAt(0);
            if (t.usesMask()) {
                mask = new byte[maskW * maskH];
                if (!t.maskAt(0, mask, maskW, maskH)) mask = null;
            }
        } catch (Exception e) {
            Log.e(TAG, "picture check failed; covering it", e);
            boxes = FaceTimeline.ALL;
        }
        if (boxes != FaceTimeline.ALL && boxes.length == 0 && mask == null) return bitmap;
        pixelate(pixels, w, h, boxes, mask, maskW, maskH);
        return withPixels(bitmap, pixels);
    }

    private static Bitmap withPixels(Bitmap bitmap, int[] pixels) {
        int w = bitmap.getWidth(), h = bitmap.getHeight();
        Bitmap out = bitmap.isMutable() ? bitmap : bitmap.copy(bitmap.getConfig() != null ? bitmap.getConfig() : Bitmap.Config.ARGB_8888, true);
        out.setPixels(pixels, 0, w, 0, 0, w, h);
        return out;
    }

    private static void open(Context context, FaceTimeline t) throws Exception {
        if (t.wantsFaces() && yunet == null) yunet = new YuNet(context);
        if (t.wantsVotes() && voter == null) voter = new GenderVoter(context);
        if (t.wantsPeople() && persons == null) persons = new PersonDetector(context);
        if (t.wantsNsfw() && nsfw == null) nsfw = new NsfwDetector(context);
    }

    /** As the renderer does it: a covered pixel takes the colour at its block's centre. */
    static void pixelate(int[] pixels, int w, int h, float[] boxes, @Nullable byte[] mask, int maskW, int maskH) {
        boolean all = boxes == FaceTimeline.ALL;
        int block = Math.max(2, w / (all ? 12 : 24));
        int[] source = pixels.clone();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                if (!all && !covered(x, y, w, h, boxes, mask, maskW, maskH)) continue;
                int cx = Math.min(w - 1, x / block * block + block / 2), cy = Math.min(h - 1, y / block * block + block / 2);
                pixels[y * w + x] = source[cy * w + cx];
            }
        }
    }

    private static boolean covered(int x, int y, int w, int h, float[] boxes, @Nullable byte[] mask, int maskW, int maskH) {
        float fx = (x + 0.5f) / w, fy = (y + 0.5f) / h;
        for (int i = 0; i + 3 < boxes.length; i += 4) {
            if (fx >= boxes[i] && fx <= boxes[i + 2] && fy >= boxes[i + 1] && fy <= boxes[i + 3]) return true;
        }
        return mask != null && mask[Math.min(maskH - 1, (int) (fy * maskH)) * maskW + Math.min(maskW - 1, (int) (fx * maskW))] != 0;
    }

    /**
     * The Cover settings (and whether its models are downloaded) as part of a picture's cache key, memory
     * and disk: a picture decoded under others is never reused, even one still on screen. Every load sets it.
     */
    public static Key signature(Context context) {
        boolean ready = ModestyFilter.models(context).status == MusiclessModels.Status.READY;
        return new ObjectKey("modesty " + ModestyFilter.who(context) + " " + ModestyFilter.style(context)
                + " " + ModestyFilter.nsfw(context) + " " + ready);
    }

    /** Settings changed: pictures under the old ones are dead weight; so are the models once it's off. Main thread. */
    static void settingsChanged(Context context) {
        Glide.get(context).clearMemory();
        if (ModestyFilter.isOn(context)) return;
        new Thread(() -> {
            synchronized (LOCK) { // after a picture being checked now
                for (AutoCloseable model : new AutoCloseable[] {yunet, voter, persons, nsfw}) {
                    try {
                        if (model != null) model.close();
                    } catch (Exception e) {
                        Log.w(TAG, "closing a picture model", e);
                    }
                }
                yunet = null;
                voter = null;
                persons = null;
                nsfw = null;
            }
        }, "modesty-release-models").start();
    }

    /** ARGB pixels as a {@link Frame}. */
    private static final class Pixels implements Frame {
        private final int[] pixels;
        private final int w, h;

        Pixels(int[] pixels, int w, int h) {
            this.pixels = pixels;
            this.w = w;
            this.h = h;
        }

        @Override
        public int width() { return w; }

        @Override
        public int height() { return h; }

        @Override
        public int rgb(int x, int y) {
            return pixels[Math.max(0, Math.min(h - 1, y)) * w + Math.max(0, Math.min(w - 1, x))] & 0xFFFFFF;
        }
    }
}
