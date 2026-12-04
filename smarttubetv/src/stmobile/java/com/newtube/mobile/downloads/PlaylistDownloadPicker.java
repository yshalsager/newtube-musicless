package com.newtube.mobile.downloads;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.Nullable;

import com.liskovsoft.mediaserviceinterfaces.ContentService;
import com.liskovsoft.mediaserviceinterfaces.data.MediaGroup;
import com.liskovsoft.mediaserviceinterfaces.data.MediaItem;
import com.liskovsoft.mediaserviceinterfaces.data.MediaItemFormatInfo;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.ui.UiOptionItem;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.AppDialogPresenter;
import com.liskovsoft.smartyoutubetv2.common.misc.VideoDownloads;
import com.liskovsoft.smartyoutubetv2.tv.R;
import com.liskovsoft.youtubeapi.service.YouTubeMediaItemService;
import com.liskovsoft.youtubeapi.service.YouTubeServiceManager;
import com.newtube.mobile.player.MusiclessPrefs;
import com.newtube.mobile.ui.common.MetaSeparator;
import com.newtube.mobile.ui.common.MobileSnackbar;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * "Download playlist" on a playlist card: list its videos, offer a quality (the tallest rung at or
 * below it, per video) or audio only, then queue one download per video into a folder named after
 * the playlist. Each video picks its streams when its turn comes ({@link DownloadItem#forPlaylist}).
 */
final class PlaylistDownloadPicker {
    private static final String TAG = PlaylistDownloadPicker.class.getSimpleName();
    private static final long SLOW_FETCH_NOTICE_MS = 700;
    /** shortcut: a playlist longer than this is cut here; page further if people ask for it. */
    private static final int MAX_VIDEOS = 500;
    private static final int[] HEIGHTS = {1080, 720, 480, 360};
    private static final int AUDIO = 0;

    /** The sheet's state while it is reopened: the switch and the sizes once calculated. */
    private static final class Choice {
        boolean skipSilence;
        /** Bytes per row (a height, or {@link #AUDIO}); null until "Calculate size". */
        @Nullable long[] bytes;

        Choice(boolean skipSilence) {
            this.skipSilence = skipSilence;
        }
    }

    private PlaylistDownloadPicker() {
    }

    static void show(Context context, Video playlist) {
        Handler main = new Handler(Looper.getMainLooper());
        Runnable slowNotice = () -> MobileSnackbar.show(context, R.string.mobile_download_preparing);
        main.postDelayed(slowNotice, SLOW_FETCH_NOTICE_MS);
        new Thread(() -> {
            List<Video> videos;
            try {
                videos = loadVideos(playlist);
            } catch (RuntimeException e) {
                Log.w(TAG, "playlist not loaded: " + VideoDownloads.playlistIdOf(playlist), e);
                videos = null;
            }
            List<Video> loaded = videos;
            main.post(() -> {
                main.removeCallbacks(slowNotice);
                if (loaded == null) {
                    MobileSnackbar.show(context, R.string.mobile_download_unavailable);
                } else if (loaded.isEmpty()) {
                    MobileSnackbar.show(context, R.string.mobile_download_playlist_empty);
                } else {
                    present(context, playlist, loaded, new Choice(MusiclessPrefs.isSkipSilence(context)));
                }
            });
        }, "newtube-playlist").start();
    }

    /**
     * Every finished video of the playlist, page by page: the playlist's browse page ("VL" + id),
     * the one a playlist card opens, whatever the card itself carries.
     */
    private static List<Video> loadVideos(Video playlist) {
        ContentService content = YouTubeServiceManager.instance().getContentService();
        List<MediaGroup> rows = content.getChannelObserve("VL" + VideoDownloads.playlistIdOf(playlist))
                .firstElement().blockingGet();
        MediaGroup group = null;
        for (MediaGroup row : rows != null ? rows : new ArrayList<MediaGroup>()) {
            if (row != null && row.getMediaItems() != null && !row.getMediaItems().isEmpty()) {
                group = row;
                break;
            }
        }
        List<Video> videos = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        while (group != null && videos.size() < MAX_VIDEOS) {
            List<MediaItem> items = group.getMediaItems();
            if (items == null || items.isEmpty()) {
                break;
            }
            for (MediaItem media : items) {
                Video video = Video.from(media);
                if (video.videoId != null && !video.isLive && !video.isUpcoming && seen.add(video.videoId)
                        && videos.size() < MAX_VIDEOS) {
                    videos.add(video);
                }
            }
            if (group.getNextPageKey() == null) {
                break;
            }
            group = content.continueGroupObserve(group).firstElement().blockingGet();
        }
        return videos;
    }

    private static void present(Context context, Video playlist, List<Video> videos, Choice choice) {
        AppDialogPresenter dialog = AppDialogPresenter.instance(context);
        for (int i = 0; i <= HEIGHTS.length; i++) {
            int height = i < HEIGHTS.length ? HEIGHTS[i] : AUDIO;
            String label = height == AUDIO ? context.getString(R.string.mobile_download_audio_only)
                    : context.getString(R.string.mobile_download_playlist_up_to, height + "p");
            String description = height == AUDIO ? "M4A" : "MP4";
            String size = choice.bytes != null ? DownloadOptions.formatBytes(choice.bytes[i]) : "";
            if (!size.isEmpty()) {
                description += MetaSeparator.DOT + size;
            }
            dialog.appendSingleButton(UiOptionItem.from(label, description, optionItem -> {
                dialog.closeDialog();
                enqueue(context, playlist, videos, height, choice.skipSilence);
            }));
        }
        dialog.appendSingleSwitch(UiOptionItem.from(context.getString(R.string.mobile_player_skip_silence),
                context.getString(R.string.mobile_download_skip_silence_summary),
                optionItem -> choice.skipSilence = optionItem.isSelected(), choice.skipSilence));
        if (choice.bytes == null) {
            dialog.appendSingleButton(UiOptionItem.from(context.getString(R.string.mobile_download_playlist_size),
                    context.getString(R.string.mobile_download_playlist_size_summary), optionItem -> {
                        dialog.closeDialog();
                        measure(context, playlist, videos, choice);
                    }));
        }
        dialog.showDialog(playlist.getTitle() + MetaSeparator.DOT
                + context.getString(R.string.mobile_download_playlist_count, videos.size()));
    }

    /**
     * One format lookup per video (what each download does anyway when it starts), summed per row.
     * A video that can't be looked up counts as nothing; the sheet always comes back.
     */
    private static void measure(Context context, Video playlist, List<Video> videos, Choice choice) {
        MobileSnackbar.show(context, context.getString(R.string.mobile_download_playlist_measuring, videos.size()),
                null, null);
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            long[] bytes = new long[HEIGHTS.length + 1];
            for (Video video : videos) {
                MediaItemFormatInfo info;
                try {
                    info = YouTubeMediaItemService.instance().getFormatInfoObserve(video.videoId).firstElement().blockingGet();
                } catch (RuntimeException e) {
                    Log.w(TAG, "no size for " + video.videoId + ": " + e);
                    continue;
                }
                if (info == null || info.isUnplayable()) {
                    continue;
                }
                List<DownloadOption> options = DownloadOptions.build(info.getAdaptiveFormats(), info.getUrlFormats());
                for (int i = 0; i <= HEIGHTS.length; i++) {
                    DownloadOption option = i < HEIGHTS.length
                            ? DownloadOptions.pick(options, false, HEIGHTS[i]) : DownloadOptions.pick(options, true, 0);
                    if (option != null && option.totalBytes > 0) {
                        bytes[i] += option.totalBytes;
                    }
                }
            }
            main.post(() -> {
                choice.bytes = bytes;
                present(context, playlist, videos, choice);
            });
        }, "newtube-playlist-size").start();
    }

    /** One download per video not already here (or on its way), in the playlist's order. */
    private static void enqueue(Context context, Video playlist, List<Video> videos, int height, boolean skipSilence) {
        boolean audioOnly = height == AUDIO;
        int kind = audioOnly ? DownloadOption.KIND_AUDIO : DownloadOption.KIND_VIDEO;
        DownloadRegistry registry = DownloadRegistry.instance(context);
        String folder = DownloadOptions.safeName(playlist.getTitle(), "Playlist");
        String batch = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        List<DownloadItem> items = new ArrayList<>();
        for (Video video : videos) {
            if (registry.findDone(video.videoId, kind, audioOnly && skipSilence) != null
                    || registry.findActive(video.videoId) != null) {
                continue;
            }
            String card = video.getCardImageUrl();
            String thumb = card != null && card.startsWith("http") ? card
                    : "https://i.ytimg.com/vi/" + video.videoId + "/hqdefault.jpg";
            String title = video.getTitle() != null ? video.getTitle() : video.videoId;
            items.add(DownloadItem.forPlaylist(video.videoId, title, video.getAuthor(),
                    thumb, audioOnly, height, skipSilence, folder, batch, now + items.size()));
        }
        if (items.isEmpty()) {
            MobileSnackbar.show(context, context.getString(R.string.mobile_download_playlist_all_here),
                    context.getString(R.string.mobile_download_view), () -> DownloadPicker.openDownloads(context));
            return;
        }
        MobileDownloadService.enqueueAll(context, items);
        MobileSnackbar.show(context, context.getString(R.string.mobile_download_playlist_started, items.size()),
                context.getString(R.string.mobile_download_view), () -> DownloadPicker.openDownloads(context));
    }
}
