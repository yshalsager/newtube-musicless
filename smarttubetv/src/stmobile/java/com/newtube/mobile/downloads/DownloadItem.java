package com.newtube.mobile.downloads;

import androidx.annotation.Nullable;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.UUID;

/**
 * One entry of the Downloads list, persisted by {@link DownloadRegistry}.
 *
 * <p>The stream URLs are deliberately NOT persisted: googlevideo links expire after a few hours
 * and are bound to the network they were minted on. A job that outlives the process (or a Retry)
 * resolves the itags again from a fresh format info.
 */
public final class DownloadItem {
    public static final int STATE_QUEUED = 0;
    public static final int STATE_DOWNLOADING = 1;
    public static final int STATE_PROCESSING = 2;
    public static final int STATE_DONE = 3;
    public static final int STATE_FAILED = 4;

    public final String id;
    public final String videoId;
    public final String title;
    @Nullable public final String author;
    @Nullable public final String thumbUrl;
    /** {@link DownloadOption#KIND_VIDEO} or {@link DownloadOption#KIND_AUDIO}. */
    public final int kind;
    /** Set when the item is created, or when a playlist video starts ({@link #choosesWhenStarted}). */
    @Nullable public volatile String qualityLabel;
    @Nullable public volatile String videoItag;
    @Nullable public volatile String audioItag;
    /**
     * Which language variant of {@link #audioItag} was picked ({@link DownloadOptions#audioTrackKey}):
     * every dub shares the itag, so a re-resolve must match this too, and a kept audio part is
     * only resumed when it belongs to the same track. Null = not recorded (items saved before
     * 1.15.1): those re-resolve to the original track and restart their audio part.
     */
    @Nullable public volatile String audioTrack;
    public final long createdAt;

    public volatile int state = STATE_QUEUED;
    public volatile long bytesDone;
    public volatile long bytesTotal = -1;
    @Nullable public volatile String outputUri;
    @Nullable public volatile String fileName;
    @Nullable public volatile String thumbPath;
    public volatile long durationMs;
    /** The file's audio is voices only (music removed while downloading). */
    public volatile boolean voicesOnly;
    /** An audio-only file saved without its silent parts (the "Skip silence" switch when saving). */
    public volatile boolean skipSilence;
    /** A part of the video, from–to in ms ("Part of the video" in the sheet); -1: the whole video. */
    public volatile long clipStartMs = -1;
    public volatile long clipEndMs = -1;
    /**
     * A file from the phone saved without its music (no YouTube video): its content:// uri.
     * {@link #videoId} is then a private placeholder that never reaches YouTube.
     */
    @Nullable public volatile String sourceUri;
    /** A playlist video: the tallest rung at or below this is picked when it starts (0 for audio). */
    public volatile int maxHeight;
    /** A playlist download: the playlist's title, the folder its files go in. */
    @Nullable public volatile String folder;
    /** The items queued together from one playlist, for "3 of 25". */
    @Nullable public volatile String batch;
    /** Short, user-facing failure reason (already localized) or null. */
    @Nullable public volatile String error;

    // Transient: the URLs of the enqueue moment, reused while they are fresh.
    @Nullable public transient volatile String videoUrl;
    @Nullable public transient volatile String audioUrl;
    public transient volatile long videoLength = -1;
    public transient volatile long audioLength = -1;
    /** The streams' chunk index ranges ("741-2296"), so a clip fetches only its chunks. */
    @Nullable public transient volatile String videoIndex;
    @Nullable public transient volatile String audioIndex;
    public transient volatile boolean cancelRequested;
    /** While re-encoding the audio (music removal, silence skipping): percent done, or -1. */
    public transient volatile int musicPercent = -1;

    public DownloadItem(String id, String videoId, String title, @Nullable String author,
                        @Nullable String thumbUrl, int kind, @Nullable String qualityLabel,
                        @Nullable String videoItag, @Nullable String audioItag, long createdAt) {
        this.id = id;
        this.videoId = videoId;
        this.title = title;
        this.author = author;
        this.thumbUrl = thumbUrl;
        this.kind = kind;
        this.qualityLabel = qualityLabel;
        this.videoItag = videoItag;
        this.audioItag = audioItag;
        this.createdAt = createdAt;
    }

    public static DownloadItem create(String videoId, String title, @Nullable String author,
                                      @Nullable String thumbUrl, DownloadOption option, boolean skipSilence) {
        DownloadItem item = new DownloadItem(UUID.randomUUID().toString(), videoId, title, author, thumbUrl,
                option.kind, option.qualityLabel,
                option.video != null ? option.video.getITag() : null,
                option.audio != null ? option.audio.getITag() : null,
                System.currentTimeMillis());
        item.videoUrl = option.video != null ? option.video.getUrl() : null;
        item.audioUrl = option.audio != null ? option.audio.getUrl() : null;
        item.audioTrack = DownloadOptions.audioTrackKey(option.audio);
        item.videoLength = DownloadOptions.lengthOf(option.video);
        item.audioLength = DownloadOptions.lengthOf(option.audio);
        item.bytesTotal = option.totalBytes;
        item.skipSilence = skipSilence && option.isAudioOnly();
        item.videoIndex = option.video != null ? option.video.getIndex() : null;
        item.audioIndex = option.audio != null ? option.audio.getIndex() : null;
        return item;
    }

    /**
     * A playlist video. Its rung is picked when it starts, from fresh formats: queued links would
     * expire long before the last video of a big playlist is reached.
     */
    public static DownloadItem forPlaylist(String videoId, String title, @Nullable String author,
                                           @Nullable String thumbUrl, boolean audioOnly, int maxHeight,
                                           boolean skipSilence, String folder, String batch, long createdAt) {
        DownloadItem item = new DownloadItem(UUID.randomUUID().toString(), videoId, title, author, thumbUrl,
                audioOnly ? DownloadOption.KIND_AUDIO : DownloadOption.KIND_VIDEO, null, null, null, createdAt);
        item.maxHeight = audioOnly ? 0 : maxHeight;
        item.skipSilence = skipSilence && audioOnly;
        item.folder = folder;
        item.batch = batch;
        return item;
    }

    /** No stream chosen yet: a playlist video, until its job starts. */
    public boolean choosesWhenStarted() {
        return videoItag == null && audioItag == null && !isFromPhone();
    }

    /** "Save without music" for a file from the phone. */
    public static DownloadItem fromPhone(String sourceUri, String title, boolean audioOnly, boolean skipSilence) {
        String id = UUID.randomUUID().toString();
        DownloadItem item = new DownloadItem(id, "local:" + id, title, null, null,
                audioOnly ? DownloadOption.KIND_AUDIO : DownloadOption.KIND_VIDEO, null, null, null,
                System.currentTimeMillis());
        item.sourceUri = sourceUri;
        item.skipSilence = skipSilence && audioOnly;
        return item;
    }

    public boolean isFromPhone() {
        return sourceUri != null;
    }

    public boolean isClip() {
        return clipEndMs > 0;
    }

    public boolean isAudioOnly() {
        return kind == DownloadOption.KIND_AUDIO;
    }

    public boolean isActive() {
        return state == STATE_QUEUED || state == STATE_DOWNLOADING || state == STATE_PROCESSING;
    }

    public boolean isDone() {
        return state == STATE_DONE;
    }

    public boolean isFailed() {
        return state == STATE_FAILED;
    }

    /** 0..100, or -1 while the total is unknown. */
    public int progressPercent() {
        long total = bytesTotal;
        if (total <= 0) {
            return -1;
        }
        return (int) Math.min(100, bytesDone * 100 / total);
    }

    public JSONObject toJson() throws JSONException {
        JSONObject json = new JSONObject();
        json.put("id", id);
        json.put("videoId", videoId);
        json.put("title", title);
        json.putOpt("author", author);
        json.putOpt("thumbUrl", thumbUrl);
        json.put("kind", kind);
        json.putOpt("qualityLabel", qualityLabel);
        json.putOpt("videoItag", videoItag);
        json.putOpt("audioItag", audioItag);
        json.putOpt("audioTrack", audioTrack);
        json.put("createdAt", createdAt);
        json.put("state", state);
        json.put("bytesDone", bytesDone);
        json.put("bytesTotal", bytesTotal);
        json.putOpt("outputUri", outputUri);
        json.putOpt("fileName", fileName);
        json.putOpt("thumbPath", thumbPath);
        json.put("durationMs", durationMs);
        json.put("voicesOnly", voicesOnly);
        json.put("skipSilence", skipSilence);
        json.put("clipStartMs", clipStartMs);
        json.put("clipEndMs", clipEndMs);
        json.put("maxHeight", maxHeight);
        json.putOpt("folder", folder);
        json.putOpt("batch", batch);
        json.putOpt("sourceUri", sourceUri);
        json.putOpt("error", error);
        return json;
    }

    public static DownloadItem fromJson(JSONObject json) throws JSONException {
        DownloadItem item = new DownloadItem(
                json.getString("id"), json.getString("videoId"), json.optString("title", ""),
                optString(json, "author"), optString(json, "thumbUrl"), json.optInt("kind", DownloadOption.KIND_VIDEO),
                optString(json, "qualityLabel"), optString(json, "videoItag"), optString(json, "audioItag"),
                json.optLong("createdAt", 0));
        item.audioTrack = optString(json, "audioTrack");
        item.state = json.optInt("state", STATE_FAILED);
        item.bytesDone = json.optLong("bytesDone", 0);
        item.bytesTotal = json.optLong("bytesTotal", -1);
        item.outputUri = optString(json, "outputUri");
        item.fileName = optString(json, "fileName");
        item.thumbPath = optString(json, "thumbPath");
        item.durationMs = json.optLong("durationMs", 0);
        item.voicesOnly = json.optBoolean("voicesOnly", false);
        item.skipSilence = json.optBoolean("skipSilence", false);
        item.clipStartMs = json.optLong("clipStartMs", -1);
        item.clipEndMs = json.optLong("clipEndMs", -1);
        item.maxHeight = json.optInt("maxHeight", 0);
        item.folder = optString(json, "folder");
        item.batch = optString(json, "batch");
        item.sourceUri = optString(json, "sourceUri");
        item.error = optString(json, "error");
        return item;
    }

    @Nullable
    private static String optString(JSONObject json, String key) {
        return json.isNull(key) ? null : json.optString(key, null);
    }
}
