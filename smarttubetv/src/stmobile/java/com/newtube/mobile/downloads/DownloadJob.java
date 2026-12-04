package com.newtube.mobile.downloads;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.media.MediaMuxer;
import android.util.Log;

import androidx.annotation.Nullable;

import com.liskovsoft.mediaserviceinterfaces.data.MediaFormat;
import com.liskovsoft.mediaserviceinterfaces.data.MediaItemFormatInfo;
import com.liskovsoft.smartyoutubetv2.common.misc.NetPath;
import com.liskovsoft.youtubeapi.service.YouTubeMediaItemService;
import com.liskovsoft.youtubeapi.service.YouTubeServiceManager;
import com.liskovsoft.youtubeapi.videoinfo.V2.VideoInfoService;
import com.liskovsoft.smartyoutubetv2.tv.R;
import com.newtube.mobile.player.Media3SourceFactory;
import com.newtube.mobile.player.MusiclessFile;
import com.newtube.mobile.player.MusiclessPrefs;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.List;

/**
 * Runs one {@link DownloadItem} to completion on the service's worker thread: fetch the parts,
 * fetch the thumbnail, mux, publish. Progress lands on the item and goes out through the
 * registry; the service turns it into the notification.
 */
final class DownloadJob {
    private static final String TAG = DownloadJob.class.getSimpleName();

    interface Listener {
        void onProgress(DownloadItem item);
    }

    private final Context mContext;
    private final DownloadItem mItem;
    private final DownloadRegistry mRegistry;
    private final DownloadStorage mStorage;
    private final StreamFetcher mFetcher;
    private final Listener mListener;
    private long mLastNotifyMs;
    /** Where each part file's time 0 is in the video: a clip's first fetched chunk, else 0. */
    private long mVideoOriginUs;
    private long mAudioOriginUs;

    DownloadJob(Context context, DownloadItem item, DownloadRegistry registry, Listener listener) {
        mContext = context.getApplicationContext();
        mItem = item;
        mRegistry = registry;
        mStorage = new DownloadStorage(mContext);
        mFetcher = new StreamFetcher(Media3SourceFactory.MEDIA_USER_AGENT);
        mListener = listener;
    }

    void run() {
        boolean phone = mItem.isFromPhone();
        mItem.state = phone ? DownloadItem.STATE_PROCESSING : DownloadItem.STATE_DOWNLOADING;
        mItem.error = null;
        mRegistry.notifyChanged();

        // A playlist video picks its streams first: which parts exist depends on them.
        if (!phone && mItem.choosesWhenStarted()) {
            try {
                resolveUrls(null, null);
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "no streams for a playlist video: " + e);
                fail(mContext.getString(R.string.mobile_download_error_generic));
                mRegistry.notifyChanged();
                return;
            }
        }

        File videoPart = phone || mItem.isAudioOnly() ? null : new File(DownloadRegistry.partsDir(mContext), mItem.id + ".video");
        File audioPart = !phone && mItem.audioItag != null ? new File(DownloadRegistry.partsDir(mContext), mItem.id + ".audio") : null;
        // A progressive (single-file) rung has no audio part: its audio track is in the video part.
        File audioSource = audioPart != null ? audioPart : videoPart;
        File voicesPart = phone || audioSource != null ? new File(DownloadRegistry.partsDir(mContext), mItem.id + ".voices") : null;

        try {
            if (phone) {
                savePhoneFile(voicesPart);
            } else {
                fetchThumbnail();
                fetchParts(videoPart, audioPart);
                if (mItem.cancelRequested) {
                    throw new StreamFetcher.CancelledException();
                }
                MusiclessFile.Source video = source(videoPart);
                MusiclessFile.Source audio = source(audioSource);
                if (mItem.isClip()) {
                    MusiclessFile.Source[] cut = cut(video, audio);
                    video = cut[0];
                    audio = cut[1];
                }
                publish(video, processAudio(audio, voicesPart));
            }
            mItem.state = DownloadItem.STATE_DONE;
            mItem.error = null;
            retirePreviousCopies();
            deleteParts(videoPart, audioPart);
        } catch (StreamFetcher.CancelledException e) {
            deleteParts(videoPart, audioPart);
            mRegistry.remove(mItem);
            return;
        } catch (MusiclessFile.Failure e) {
            Log.w(TAG, "audio processing failed: " + e);
            fail(mContext.getString(mItem.voicesOnly ? R.string.mobile_download_error_music : R.string.mobile_download_error_audio));
        } catch (SourceUnreadable e) {
            Log.w(TAG, "phone file unreadable: " + e);
            fail(mContext.getString(R.string.mobile_save_source_unreadable));
        } catch (StreamFetcher.UrlRefusedException e) {
            Log.w(TAG, "download refused: " + e);
            fail(mContext.getString(R.string.mobile_download_error_link));
        } catch (IOException e) {
            Log.w(TAG, "download failed: " + e);
            fail(mContext.getString(R.string.mobile_download_error_generic));
        } catch (RuntimeException e) {
            Log.e(TAG, "download crashed", e);
            fail(mContext.getString(R.string.mobile_download_error_generic));
        } finally {
            if (voicesPart != null) {
                //noinspection ResultOfMethodCallIgnored
                voicesPart.delete();
            }
        }

        mRegistry.notifyChanged();
    }

    private void fail(String message) {
        mItem.state = DownloadItem.STATE_FAILED;
        mItem.error = message;
    }

    // ---------------------------------------------------------------------------------
    // Fetch
    // ---------------------------------------------------------------------------------

    private void fetchThumbnail() {
        if (mItem.thumbPath != null && new File(mItem.thumbPath).exists()) {
            return;
        }
        if (mItem.thumbUrl == null) {
            return;
        }
        File thumb = new File(DownloadRegistry.dir(mContext), mItem.id + ".jpg");
        if (mFetcher.fetchSmall(mItem.thumbUrl, thumb) != null) {
            mItem.thumbPath = thumb.getAbsolutePath();
        }
    }

    /** Client routes to walk when googlevideo refuses the links, like the player's remint loop. */
    private static final int MAX_ROUTE_ATTEMPTS = 4;

    private void fetchParts(@Nullable File videoPart, @Nullable File audioPart) throws IOException {
        // The URLs from the enqueue moment serve a fresh job; a Retry (or a link the server
        // meanwhile refused) resolves the same itags again from a fresh format info.
        if (mItem.videoUrl == null && mItem.audioUrl == null) {
            resolveUrls(videoPart, audioPart);
        } else if (mItem.audioUrl != null) {
            NetPath.log("download audio enqueue video=" + mItem.videoId + " itag=" + mItem.audioItag
                    + " track=" + mItem.audioTrack);
        }

        for (int attempt = 1; ; attempt++) {
            try {
                fetchPartsOnce(videoPart, audioPart);
                return;
            } catch (StreamFetcher.UrlRefusedException refused) {
                if (attempt >= MAX_ROUTE_ATTEMPTS) {
                    throw refused;
                }
                // A media 403 is the ordinary fate of one /player client's links (the TV routes
                // without a PO token, measured on the Pixel: the player itself gets it and
                // recovers). Do exactly what ErrorFixerController does: quarantine the route,
                // rotate the client, mint fresh links for the same itags.
                Log.w(TAG, "links refused (route " + attempt + "/" + MAX_ROUTE_ATTEMPTS + "), rotating client: " + refused);
                NetPath.log("download route-refused attempt=" + attempt + " video=" + mItem.videoId);
                // Blame the client that served THIS item's links, not whatever the player or a
                // preload resolved last (netbench audit C-12).
                VideoInfoService.instance().anchorRouteToVideo(mItem.videoId);
                VideoInfoService.instance().markCurrentPlaybackRouteForbidden();
                YouTubeServiceManager.instance().applyNoPlaybackFix();
                resolveUrls(videoPart, audioPart);
            }
        }
    }

    private void fetchPartsOnce(@Nullable File videoPart, @Nullable File audioPart) throws IOException {
        long videoLen = mItem.videoLength;
        long audioLen = mItem.audioLength;
        // A clip fetches only its chunks when every part has a chunk index; else the whole parts
        // (an old progressive format, a stream without an index) and cut() trims them.
        ClipPart videoClip = null, audioClip = null;
        mVideoOriginUs = 0;
        mAudioOriginUs = 0;
        if (mItem.isClip()) {
            long fromUs = mItem.clipStartMs * 1000, toUs = mItem.clipEndMs * 1000;
            videoClip = videoPart != null ? planClip(mItem.videoUrl, mItem.videoIndex, fromUs, toUs) : null;
            if (videoPart == null || videoClip != null) {
                // From the video's first chunk: the clip starts on its keyframe, at or before fromUs.
                audioClip = audioPart != null
                        ? planClip(mItem.audioUrl, mItem.audioIndex, videoClip != null ? videoClip.run.originUs : fromUs, toUs)
                        : null;
            }
            if (audioPart != null && audioClip == null) {
                videoClip = null;
            }
            // A part kept from the other way of fetching can't be resumed this way.
            if (videoClip == null && videoPart != null && isClipPart(videoPart)) deletePart(videoPart);
            if (audioClip == null && audioPart != null && isClipPart(audioPart)) deletePart(audioPart);
            if (videoClip != null) {
                videoLen = startClipPart(videoPart, videoClip);
                mVideoOriginUs = videoClip.run.originUs;
            }
            if (audioClip != null) {
                audioLen = startClipPart(audioPart, audioClip);
                mAudioOriginUs = audioClip.run.originUs;
            }
            NetPath.log("download clip video=" + mItem.videoId + " chunks=" + (videoClip != null || audioClip != null)
                    + " videoBytes=" + videoLen + " audioBytes=" + audioLen);
        }
        long total = videoLen > 0 && (audioPart == null || audioLen > 0) ? videoLen + Math.max(0, audioLen) : -1;
        if (total > 0) {
            mItem.bytesTotal = total;
        }

        final long[] done = {0, 0};
        if (videoPart != null) {
            if (mItem.videoUrl == null) {
                throw new IOException("no video link");
            }
            mFetcher.fetch(mItem.videoUrl, videoPart, videoLen, offsetOf(videoClip), (fileBytes, streamTotal) -> {
                done[0] = fileBytes;
                return report(done[0] + done[1]);
            });
            done[0] = videoPart.length();
        }
        if (audioPart != null) {
            if (mItem.audioUrl == null) {
                throw new IOException("no audio link");
            }
            // Synced before any byte: what the part holds must survive a process death.
            DownloadOptions.writeAudioPartTrack(audioPart, mItem.audioTrack);
            mFetcher.fetch(mItem.audioUrl, audioPart, audioLen, offsetOf(audioClip), (fileBytes, streamTotal) -> {
                done[1] = fileBytes;
                return report(done[0] + done[1]);
            });
            done[1] = audioPart.length();
        }
        report(done[0] + done[1]);
    }

    /** A clip's part: the stream's header, then one run of chunks. */
    private static final class ClipPart {
        final byte[] header;
        final DashIndex.Run run;

        ClipPart(byte[] header, DashIndex.Run run) {
            this.header = header;
            this.run = run;
        }
    }

    /** The chunks of [fromUs, toUs) in this stream, or null when it has no usable index. */
    @Nullable
    private ClipPart planClip(@Nullable String url, @Nullable String indexRange, long fromUs, long toUs) throws IOException {
        long indexEnd = DashIndex.indexEnd(indexRange);
        if (url == null || indexEnd <= 0 || indexEnd > 4 * 1024 * 1024) {
            return null;
        }
        byte[] head = mFetcher.fetchBytes(url, 0, indexEnd);
        try {
            DashIndex index = DashIndex.parse(head);
            return new ClipPart(java.util.Arrays.copyOf(head, index.headerBytes), index.run(fromUs, toUs));
        } catch (IOException e) {
            Log.w(TAG, "no chunk index, fetching the whole part: " + e);
            return null;
        }
    }

    /** Starts the part file with the header (unless it already does) and returns its full length. */
    private static long startClipPart(File part, ClipPart clip) throws IOException {
        if (!startsWith(part, clip.header) || "sidx".equals(thirdBox(part))) {
            try (FileOutputStream out = new FileOutputStream(part)) {
                out.write(clip.header);
            }
        }
        return clip.header.length + clip.run.length;
    }

    private static boolean startsWith(File part, byte[] header) throws IOException {
        if (part.length() < header.length) {
            return false;
        }
        byte[] start = new byte[header.length];
        try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.FileInputStream(part))) {
            in.readFully(start);
        }
        return java.util.Arrays.equals(start, header);
    }

    /** A clip's part file: header (ftyp, moov) then chunks (moof), not a whole stream (sidx next) or a plain MP4. */
    private static boolean isClipPart(File part) throws IOException {
        String third = thirdBox(part);
        return "moof".equals(third) || "".equals(third);
    }

    /** The type of the part's third top-level box; "" when it ends right after two, null when shorter. */
    @Nullable
    private static String thirdBox(File part) throws IOException {
        if (!part.exists()) {
            return null;
        }
        try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(part, "r")) {
            long at = 0;
            for (int box = 0; box < 2; box++) {
                if (at + 8 > file.length()) {
                    return null;
                }
                file.seek(at);
                long size = file.readInt() & 0xffffffffL;
                if (size < 8) {
                    return null;
                }
                at += size;
            }
            if (at == file.length()) {
                return "";
            }
            if (at + 8 > file.length()) {
                return null;
            }
            file.seek(at + 4);
            byte[] type = new byte[4];
            file.readFully(type);
            return new String(type, java.nio.charset.StandardCharsets.US_ASCII);
        }
    }

    /** Stream byte of file byte 0 for the offset fetch: file byte header.length is the run's first. */
    private static long offsetOf(@Nullable ClipPart clip) {
        return clip != null ? clip.run.offset - clip.header.length : 0;
    }

    private boolean report(long bytesDone) {
        mItem.bytesDone = bytesDone;
        long now = System.currentTimeMillis();
        if (now - mLastNotifyMs >= 500) {
            mLastNotifyMs = now;
            mRegistry.notifyChanged();
            mListener.onProgress(mItem);
        }
        return !mItem.cancelRequested;
    }

    /**
     * Fresh links for the itags this item was created with. A part file kept from an earlier
     * attempt is only resumed when it provably holds a prefix of the stream just resolved:
     * {@link StreamFetcher#fetch} appends from the file's length, so bytes of another language
     * variant (an item saved before the track was recorded, or a variant that vanished and fell
     * back to the original) would be spliced with the new stream, or skip the fetch outright
     * when the stale part is already longer.
     */
    private void resolveUrls(@Nullable File videoPart, @Nullable File audioPart) throws IOException {
        MediaItemFormatInfo info;
        try {
            info = YouTubeMediaItemService.instance()
                    .getFormatInfoObserve(mItem.videoId).blockingFirst();
        } catch (RuntimeException e) {
            throw new IOException("format info unavailable: " + e.getMessage(), e);
        }
        if (info == null || info.isUnplayable()) {
            throw new IOException("video unavailable");
        }
        if (mItem.choosesWhenStarted()) {
            choose(info);
        }

        MediaFormat video = mItem.videoItag != null ? findByItag(info.getAdaptiveFormats(), mItem.videoItag) : null;
        if (video == null && mItem.videoItag != null) {
            video = findByItag(info.getUrlFormats(), mItem.videoItag);
        }
        // Not findByItag: every language variant of a dubbed video shares the audio itag, and
        // the first one listed is often an auto-dub (issue #29). Same language as the picker chose.
        MediaFormat audio = mItem.audioItag != null
                ? DownloadOptions.pickAudio(info.getAdaptiveFormats(), mItem.audioItag, mItem.audioTrack) : null;

        if (mItem.videoItag != null && video == null) {
            throw new StreamFetcher.UrlRefusedException(0);
        }
        if (mItem.audioItag != null && audio == null) {
            throw new StreamFetcher.UrlRefusedException(0);
        }

        mItem.videoUrl = video != null ? video.getUrl() : null;
        mItem.audioUrl = audio != null ? audio.getUrl() : null;
        mItem.videoIndex = video != null ? video.getIndex() : null;
        mItem.audioIndex = audio != null ? audio.getIndex() : null;
        long videoLength = DownloadOptions.lengthOf(video);
        long audioLength = DownloadOptions.lengthOf(audio);
        String resolvedTrack = DownloadOptions.audioTrackKey(audio);

        if (videoPart != null && DownloadOptions.mustRestartPart(lengthOfPart(videoPart), videoLength)) {
            NetPath.log("download part-reset video=" + mItem.videoId + " part=video bytes=" + videoPart.length());
            deletePart(videoPart);
        }
        // The part's identity is its sidecar (written by fetchPartsOnce), not mItem.audioTrack:
        // the registry write is async and may not land before a process death.
        if (audioPart != null && audio != null
                && DownloadOptions.mustRestartAudioPart(audioPart, resolvedTrack, audioLength)) {
            NetPath.log("download part-reset video=" + mItem.videoId + " part=audio bytes=" + audioPart.length()
                    + " stored=" + DownloadOptions.readAudioPartTrack(audioPart) + " resolved=" + resolvedTrack);
            deletePart(audioPart);
        }
        if (resolvedTrack != null && !resolvedTrack.equals(mItem.audioTrack)) {
            mItem.audioTrack = resolvedTrack;
            mRegistry.notifyChanged();
        }
        if (audio != null) {
            MediaFormat firstByItag = findByItag(info.getAdaptiveFormats(), mItem.audioItag);
            NetPath.log("download audio resolve video=" + mItem.videoId + " itag=" + audio.getITag()
                    + " lang=" + audio.getLanguage() + " track=" + audio.getAudioTrackId()
                    + " wanted=" + mItem.audioTrack
                    + " firstByItag=" + (firstByItag != null ? firstByItag.getLanguage() : null));
        }
        mItem.videoLength = videoLength;
        mItem.audioLength = audioLength;
    }

    /** A playlist video's rung, from the formats of the moment it starts. */
    private void choose(MediaItemFormatInfo info) throws IOException {
        DownloadOption option = DownloadOptions.pick(
                DownloadOptions.build(info.getAdaptiveFormats(), info.getUrlFormats()), mItem.isAudioOnly(), mItem.maxHeight);
        if (option == null) {
            throw new IOException("no downloadable format");
        }
        mItem.qualityLabel = option.qualityLabel;
        mItem.videoItag = option.video != null ? option.video.getITag() : null;
        mItem.audioItag = option.audio != null ? option.audio.getITag() : null;
        mItem.audioTrack = DownloadOptions.audioTrackKey(option.audio);
        mItem.bytesTotal = option.totalBytes;
        mRegistry.notifyChanged();
    }

    private static long lengthOfPart(File part) {
        return part.exists() ? part.length() : 0;
    }

    private static void deletePart(File part) {
        //noinspection ResultOfMethodCallIgnored
        part.delete();
        //noinspection ResultOfMethodCallIgnored
        DownloadOptions.audioIdFile(part).delete();
    }

    @Nullable
    private static MediaFormat findByItag(@Nullable List<MediaFormat> formats, String itag) {
        if (formats == null) {
            return null;
        }
        for (MediaFormat format : formats) {
            if (itag.equals(format.getITag()) && format.getUrl() != null) {
                return format;
            }
        }
        return null;
    }

    /**
     * With "Remove music" on, the saved file keeps only the voices, and with "Skip silence" (audio
     * only) it loses its silent parts, so it plays that way in the gallery and other apps too.
     * The fetched part stays untouched for a retry.
     */
    @Nullable
    private MusiclessFile.Source processAudio(@Nullable MusiclessFile.Source audio, @Nullable File voicesPart)
            throws IOException {
        mItem.voicesOnly = audio != null && MusiclessPrefs.isOn(mContext);
        if (audio == null || !mItem.voicesOnly && !mItem.skipSilence) {
            return audio;
        }
        process(audio, voicesPart);
        return MusiclessFile.Source.of(voicesPart);
    }

    /**
     * A clip's windows into the parts. The video can only start on a keyframe, so the clip starts
     * there (a few seconds early at most) and the audio from the same moment; both end at the
     * clip's end. Times are the video's own, moved into each part file's time by its origin.
     */
    private MusiclessFile.Source[] cut(@Nullable MusiclessFile.Source video, @Nullable MusiclessFile.Source audio)
            throws IOException {
        long fromUs = mItem.clipStartMs * 1000;
        long toUs = mItem.clipEndMs * 1000;
        long zeroUs = video != null
                ? mVideoOriginUs + MediaMuxHelper.keyframeAtOrBefore(video, fromUs - mVideoOriginUs) : fromUs;
        return new MusiclessFile.Source[] {
                video != null ? video.window(zeroUs - mVideoOriginUs, toUs - mVideoOriginUs) : null,
                audio != null ? audio.window(Math.max(0, zeroUs - mAudioOriginUs), toUs - mAudioOriginUs) : null};
    }

    /**
     * "Save without music" for a file from the phone: nothing to fetch. Music is removed even with
     * the playback switch off - a copy without it is the whole point. The source file is only read.
     */
    private void savePhoneFile(File voicesPart) throws IOException {
        Uri uri = Uri.parse(mItem.sourceUri);
        // The app's read grant ends with a reboot, and the file may be gone: a Retry can't fix either.
        try (ParcelFileDescriptor ignored = mContext.getContentResolver().openFileDescriptor(uri, "r")) {
        } catch (SecurityException | FileNotFoundException e) {
            throw new SourceUnreadable(e);
        }
        MusiclessFile.Source source = MusiclessFile.Source.of(mContext, uri);
        saveFrame(uri);
        mItem.voicesOnly = true;
        process(source, voicesPart);
        publish(mItem.isAudioOnly() ? null : source, MusiclessFile.Source.of(voicesPart));
    }

    private static final class SourceUnreadable extends IOException {
        SourceUnreadable(Exception cause) {
            super(cause);
        }
    }

    /** The Downloads card's picture for a phone video: a frame one second in. */
    private void saveFrame(Uri uri) {
        if (mItem.isAudioOnly() || mItem.thumbPath != null && new File(mItem.thumbPath).exists()) {
            return;
        }
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(mContext, uri);
            Bitmap frame = retriever.getFrameAtTime(1_000_000);
            if (frame == null) {
                return;
            }
            int width = Math.min(480, frame.getWidth());
            Bitmap small = Bitmap.createScaledBitmap(frame, width, Math.max(1, frame.getHeight() * width / frame.getWidth()), true);
            File thumb = new File(DownloadRegistry.dir(mContext), mItem.id + ".jpg");
            try (FileOutputStream out = new FileOutputStream(thumb)) {
                small.compress(Bitmap.CompressFormat.JPEG, 85, out);
            }
            mItem.thumbPath = thumb.getAbsolutePath();
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "no frame for " + uri + ": " + e);
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
    }

    @Nullable
    private static MusiclessFile.Source source(@Nullable File file) {
        return file != null ? MusiclessFile.Source.of(file) : null;
    }

    private void process(MusiclessFile.Source source, File voicesPart) throws IOException {
        mItem.state = DownloadItem.STATE_PROCESSING;
        mRegistry.notifyChanged();
        mListener.onProgress(mItem);
        try {
            MusiclessFile.process(mContext, source, voicesPart, mItem.voicesOnly, mItem.skipSilence, percent -> {
                if (percent != mItem.musicPercent) {
                    // At most ~100 changes, so no throttle: a skipped 0% would leave "Finishing…" up.
                    mItem.musicPercent = percent;
                    mRegistry.notifyChanged();
                    mListener.onProgress(mItem);
                }
                return !mItem.cancelRequested;
            });
        } finally {
            mItem.musicPercent = -1;
        }
        if (mItem.cancelRequested) {
            throw new StreamFetcher.CancelledException();
        }
    }

    // ---------------------------------------------------------------------------------
    // Publish
    // ---------------------------------------------------------------------------------

    private void publish(@Nullable MusiclessFile.Source videoPart, @Nullable MusiclessFile.Source audioPart) throws IOException {
        mItem.state = DownloadItem.STATE_PROCESSING;
        mRegistry.notifyChanged();
        mListener.onProgress(mItem);

        String title = mItem.isFromPhone() ? mItem.title + " (musicless)" : mItem.title;
        if (mItem.isClip()) title += " (" + ClipTime.range(mItem.clipStartMs, mItem.clipEndMs).replace(':', '.') + ")";
        if (mItem.skipSilence) title += " (no silence)";
        String fileName = DownloadOptions.fileNameFor(title, mItem.videoId, mItem.isAudioOnly() ? "m4a" : "mp4");
        DownloadStorage.Target target = mStorage.create(fileName, mItem.isAudioOnly(), mItem.folder);
        MediaMuxer muxer = null;
        try {
            muxer = mStorage.openMuxer(target);
            long durationMs = MediaMuxHelper.mux(videoPart, audioPart, muxer,
                    (timeUs, durationUs) -> !mItem.cancelRequested);
            muxer.release();
            muxer = null;
            mStorage.commit(target);
            mItem.durationMs = durationMs;
            mItem.outputUri = target.uri.toString();
            mItem.fileName = fileName;
            long size = mStorage.sizeOf(mItem.outputUri);
            if (size > 0) {
                mItem.bytesTotal = size;
                mItem.bytesDone = size;
            }
        } catch (IOException | RuntimeException e) {
            if (muxer != null) {
                try {
                    muxer.release();
                } catch (RuntimeException ignored) {
                }
            }
            mStorage.abandon(target);
            if (mItem.cancelRequested) {
                throw new StreamFetcher.CancelledException();
            }
            throw e instanceof IOException ? (IOException) e : new IOException("mux failed", e);
        }
    }

    /** One copy per video, kind and silence: a re-download replaces the earlier file. */
    private void retirePreviousCopies() {
        for (DownloadItem other : mRegistry.items()) {
            if (other != mItem && other.isDone() && other.videoId.equals(mItem.videoId) && other.kind == mItem.kind
                    && other.skipSilence == mItem.skipSilence
                    && other.clipStartMs == mItem.clipStartMs && other.clipEndMs == mItem.clipEndMs) {
                mStorage.delete(other.outputUri);
                if (other.thumbPath != null) {
                    //noinspection ResultOfMethodCallIgnored
                    new File(other.thumbPath).delete();
                }
                mRegistry.remove(other);
            }
        }
    }

    private static void deleteParts(@Nullable File videoPart, @Nullable File audioPart) {
        if (videoPart != null) {
            //noinspection ResultOfMethodCallIgnored
            videoPart.delete();
        }
        if (audioPart != null) {
            //noinspection ResultOfMethodCallIgnored
            audioPart.delete();
            //noinspection ResultOfMethodCallIgnored
            DownloadOptions.audioIdFile(audioPart).delete();
        }
    }
}
