package com.newtube.mobile.downloads;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

import android.text.InputType;
import android.util.Log;
import android.view.View;
import android.widget.LinearLayout;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;
import com.liskovsoft.mediaserviceinterfaces.data.MediaFormat;
import com.liskovsoft.mediaserviceinterfaces.data.MediaItemFormatInfo;
import com.liskovsoft.sharedutils.rx.RxHelper;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.ui.UiOptionItem;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.AppDialogPresenter;
import com.liskovsoft.youtubeapi.service.YouTubeMediaItemService;
import com.liskovsoft.smartyoutubetv2.tv.R;
import com.newtube.mobile.player.Media3SourceFactory;
import com.newtube.mobile.player.MusiclessPrefs;
import com.newtube.mobile.ui.browse.MobileBrowseActivity;
import com.newtube.mobile.ui.common.MetaSeparator;
import com.newtube.mobile.ui.common.MobileSnackbar;
import com.newtube.mobile.ui.playback.MobilePlaybackActivity;

import java.io.IOException;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers;
import io.reactivex.rxjava3.disposables.Disposable;

/**
 * "Download" tapped: resolve the formats (the same single-flight /player fetch the player uses,
 * so from the watch page it is instant), then offer the rungs as one app dialog - the same
 * bottom sheet every other picker in the app is - and hand the choice to the service.
 */
public final class DownloadPicker {
    private static final String TAG = DownloadPicker.class.getSimpleName();
    private static final long SLOW_FETCH_NOTICE_MS = 700;
    /** A little over the action Snackbar's 4 s on screen. */
    private static final long REWORD_WINDOW_MS = 6_000;

    @Nullable private static Disposable sFetch;

    private DownloadPicker() {
    }

    public static void show(Context context, Video video) {
        if (context == null || video == null || video.videoId == null) {
            return;
        }
        if (video.isLive || video.isUpcoming) {
            MobileSnackbar.show(context, R.string.mobile_download_unavailable_live);
            return;
        }

        RxHelper.disposeActions(sFetch);

        Handler main = new Handler(Looper.getMainLooper());
        Runnable slowNotice = () -> MobileSnackbar.show(context, R.string.mobile_download_preparing);
        main.postDelayed(slowNotice, SLOW_FETCH_NOTICE_MS);

        sFetch = YouTubeMediaItemService.instance()
                .getFormatInfoObserve(video.videoId)
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe(info -> {
                    main.removeCallbacks(slowNotice);
                    present(context, video, info, new Choice(MusiclessPrefs.isSkipSilence(context)));
                }, error -> {
                    main.removeCallbacks(slowNotice);
                    MobileSnackbar.show(context, R.string.mobile_download_unavailable);
                });
    }

    /** What the sheet's switch and "Part of the video" row hold while it is reopened. */
    private static final class Choice {
        boolean skipSilence;

        Choice(boolean skipSilence) {
            this.skipSilence = skipSilence;
        }

        /** The clip, ms; -1: the whole video. */
        long fromMs = -1;
        long toMs = -1;
        /** A clip's real download size per stream (header + its chunks), from the chunk indexes. */
        final Map<MediaFormat, Long> clipBytes = new IdentityHashMap<>();

        boolean isClip() {
            return toMs > 0;
        }

        /** What this rung downloads: the whole streams, or for a clip only its chunks when both have an index. */
        long bytesOf(DownloadOption option) {
            if (!isClip()) {
                return option.totalBytes;
            }
            Long video = option.video != null ? clipBytes.get(option.video) : Long.valueOf(0);
            Long audio = option.audio != null ? clipBytes.get(option.audio) : Long.valueOf(0);
            return video != null && audio != null ? video + audio : option.totalBytes;
        }
    }

    private static void present(Context context, Video video, @Nullable MediaItemFormatInfo info, Choice choice) {
        if (info == null || info.isUnplayable()) {
            String reason = info != null ? info.getPlayabilityReason() : null;
            MobileSnackbar.show(context, reason != null ? reason : context.getString(R.string.mobile_download_unavailable), null, null);
            return;
        }

        List<DownloadOption> options = DownloadOptions.build(info.getAdaptiveFormats(), info.getUrlFormats());
        if (options.isEmpty()) {
            MobileSnackbar.show(context, R.string.mobile_download_unavailable);
            return;
        }

        // The format info carries the canonical title/author; the card may only have a partial one.
        String title = video.getTitle() != null ? video.getTitle() : info.getTitle();
        String author = video.getAuthor() != null ? video.getAuthor() : info.getAuthor();
        // A card built from a download carries its local file:// thumbnail, which a new job cannot
        // fetch (the file goes with the deleted copy): only http(s) card images are used as is.
        String cardImage = video.getCardImageUrl();
        String thumb = cardImage != null && cardImage.startsWith("http") ? cardImage
                : "https://i.ytimg.com/vi/" + video.videoId + "/hqdefault.jpg";

        AppDialogPresenter dialog = AppDialogPresenter.instance(context);
        DownloadRegistry registry = DownloadRegistry.instance(context);
        boolean hasAudioOnly = false;

        for (DownloadOption option : options) {
            hasAudioOnly |= option.isAudioOnly();
            String label = option.isAudioOnly()
                    ? context.getString(R.string.mobile_download_audio_only)
                    : option.qualityLabel;
            String format = option.isAudioOnly() ? "M4A" : "MP4";
            String kbps = option.isAudioOnly() ? DownloadOptions.kbpsOf(option.audio) : "";
            if (!kbps.isEmpty()) {
                format += MetaSeparator.DOT + kbps;
            }
            String size = DownloadOptions.formatBytes(choice.bytesOf(option));
            String description = size.isEmpty() ? format : format + MetaSeparator.DOT + size;

            // shortcut: the audio row's "already downloaded" follows the switch's starting state;
            // the tap re-checks with the switch as it is, so no duplicate copy is ever queued.
            if (alreadyHere(registry, video.videoId, option, choice)) {
                description += MetaSeparator.DOT + context.getString(R.string.mobile_download_already);
            }

            dialog.appendSingleButton(UiOptionItem.from(label, description, optionItem -> {
                dialog.closeDialog();
                if (alreadyHere(registry, video.videoId, option, choice)) {
                    // NEWTUBE(snackbar): the same file is already on the device - say so rather
                    // than queue a second copy under a "Download started".
                    MobileSnackbar.show(context, context.getString(R.string.mobile_download_already_here),
                            context.getString(R.string.mobile_download_view), () -> openDownloads(context));
                    return;
                }
                DownloadItem item = DownloadItem.create(video.videoId, title != null ? title : video.videoId,
                        author, thumb, option, choice.skipSilence);
                if (choice.isClip()) {
                    item.clipStartMs = choice.fromMs;
                    item.clipEndMs = choice.toMs;
                    item.bytesTotal = choice.bytesOf(option);
                }
                MobileDownloadService.enqueue(context, item);
                // NEWTUBE(snackbar): confirm with the size, and a way to the Downloads tab.
                String started = size.isEmpty()
                        ? context.getString(R.string.mobile_download_started)
                        : context.getString(R.string.mobile_download_started_size, size);
                MobileSnackbar.show(context, started,
                        context.getString(R.string.mobile_download_view), () -> openDownloads(context));
                rewordWhenDone(context, item, started, size);
            }));
        }

        if (hasAudioOnly) {
            dialog.appendSingleSwitch(UiOptionItem.from(context.getString(R.string.mobile_player_skip_silence),
                    context.getString(R.string.mobile_download_skip_silence_summary),
                    optionItem -> choice.skipSilence = optionItem.isSelected(), choice.skipSilence));
        }

        long lengthMs = lengthMsOf(video, info);
        if (lengthMs > 0) {
            dialog.appendSingleButton(UiOptionItem.from(context.getString(R.string.mobile_download_clip),
                    choice.isClip() ? ClipTime.range(choice.fromMs, choice.toMs) : context.getString(R.string.mobile_download_clip_whole),
                    optionItem -> {
                        dialog.closeDialog();
                        askClip(context, video, info, choice, options, lengthMs);
                    }));
        }

        dialog.showDialog(context.getString(R.string.dialog_download));
    }

    private static boolean alreadyHere(DownloadRegistry registry, String videoId, DownloadOption option, Choice choice) {
        if (choice.isClip()) {
            return false; // each clip is its own file; the registry only answers for whole copies
        }
        DownloadItem existing = registry.findDone(videoId, option.kind, option.isAudioOnly() && choice.skipSilence);
        return existing != null && (option.isAudioOnly()
                ? option.audio != null && option.audio.getITag().equals(existing.audioItag)
                : existing.qualityLabel != null && existing.qualityLabel.equals(option.qualityLabel));
    }

    private static long lengthMsOf(Video video, MediaItemFormatInfo info) {
        try {
            long seconds = Long.parseLong(info.getLengthSeconds());
            if (seconds > 0) {
                return seconds * 1000;
            }
        } catch (NumberFormatException | NullPointerException ignored) {
        }
        return video.getDurationMs();
    }

    /**
     * "Part of the video": From starts at the watch page's position when the sheet is for the
     * video on screen. OK measures the clip's real size from the chunk indexes, then the sheet
     * comes back with it; "Whole video" clears the clip.
     */
    private static void askClip(Context context, Video video, MediaItemFormatInfo info, Choice choice,
                                List<DownloadOption> options, long lengthMs) {
        long fromMs = choice.fromMs;
        if (fromMs < 0) {
            fromMs = 0;
            if (context instanceof MobilePlaybackActivity) {
                MobilePlaybackActivity watch = (MobilePlaybackActivity) context;
                Video onScreen = watch.getVideo();
                if (onScreen != null && video.videoId.equals(onScreen.videoId)) {
                    fromMs = Math.max(0, Math.min(watch.getPositionMs(), lengthMs - 1000)) / 1000 * 1000;
                }
            }
        }
        long toMs = choice.toMs > 0 ? choice.toMs : Math.min(lengthMs, fromMs + 60_000);

        float density = context.getResources().getDisplayMetrics().density;
        int pad = Math.round(20 * density);
        LinearLayout fields = new LinearLayout(context);
        fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(pad, Math.round(8 * density), pad, 0);
        TextInputLayout fromLayout = timeField(context, fields, R.string.mobile_download_clip_from, fromMs);
        TextInputLayout toLayout = timeField(context, fields, R.string.mobile_download_clip_to, toMs);

        AlertDialog ask = new MaterialAlertDialogBuilder(context, R.style.MobileAlertDialog)
                .setTitle(R.string.mobile_download_clip)
                .setMessage(context.getString(R.string.mobile_download_clip_hint, ClipTime.format(lengthMs)))
                .setView(fields)
                .setPositiveButton(android.R.string.ok, null)
                .setNegativeButton(android.R.string.cancel, (d, w) -> present(context, video, info, choice))
                .setNeutralButton(R.string.mobile_download_clip_whole, (d, w) -> {
                    choice.fromMs = -1;
                    choice.toMs = -1;
                    present(context, video, info, choice);
                })
                .create();
        ask.setOnShowListener(d -> ask.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            long from = ClipTime.parse(String.valueOf(fromLayout.getEditText().getText()));
            long to = ClipTime.parse(String.valueOf(toLayout.getEditText().getText()));
            boolean fromOk = from >= 0 && from < lengthMs;
            boolean toOk = to > from && to <= lengthMs + 999; // the shown length is rounded down to whole seconds
            fromLayout.setError(fromOk ? null : context.getString(R.string.mobile_download_clip_invalid));
            toLayout.setError(!fromOk || toOk ? null : context.getString(R.string.mobile_download_clip_invalid));
            if (fromOk && toOk) {
                ask.dismiss();
                choice.fromMs = from;
                choice.toMs = Math.min(to, lengthMs);
                measureClip(context, video, info, choice, options);
            }
        }));
        ask.show();
    }

    private static TextInputLayout timeField(Context context, LinearLayout parent, int hint, long ms) {
        TextInputLayout layout = new TextInputLayout(context);
        layout.setHint(context.getString(hint));
        TextInputEditText input = new TextInputEditText(layout.getContext());
        input.setInputType(InputType.TYPE_CLASS_DATETIME | InputType.TYPE_DATETIME_VARIATION_TIME);
        input.setTextDirection(View.TEXT_DIRECTION_LTR);
        input.setText(ClipTime.format(ms));
        layout.addView(input);
        parent.addView(layout);
        return layout;
    }

    /**
     * Reads each stream's chunk index (one small request each) for the clip's exact size. A
     * stream without one counts whole, as the job then fetches it whole; any failure leaves the
     * whole sizes, so the sheet always comes back.
     */
    private static void measureClip(Context context, Video video, MediaItemFormatInfo info, Choice choice,
                                    List<DownloadOption> options) {
        Handler main = new Handler(Looper.getMainLooper());
        Runnable slowNotice = () -> MobileSnackbar.show(context, R.string.mobile_download_preparing);
        main.postDelayed(slowNotice, SLOW_FETCH_NOTICE_MS);
        long fromUs = choice.fromMs * 1000, toUs = choice.toMs * 1000;
        new Thread(() -> {
            Map<MediaFormat, Long> sizes = new IdentityHashMap<>();
            StreamFetcher fetcher = new StreamFetcher(Media3SourceFactory.MEDIA_USER_AGENT);
            for (DownloadOption option : options) {
                for (MediaFormat format : new MediaFormat[] {option.video, option.audio}) {
                    long indexEnd = format != null ? DashIndex.indexEnd(format.getIndex()) : -1;
                    if (indexEnd <= 0 || sizes.containsKey(format)) {
                        continue;
                    }
                    try {
                        DashIndex index = DashIndex.parse(fetcher.fetchBytes(format.getUrl(), 0, indexEnd));
                        sizes.put(format, index.headerBytes + index.run(fromUs, toUs).length);
                    } catch (IOException | RuntimeException e) {
                        Log.w(TAG, "no clip size for itag " + format.getITag() + ": " + e);
                    }
                }
            }
            main.post(() -> {
                main.removeCallbacks(slowNotice);
                choice.clipBytes.clear();
                choice.clipBytes.putAll(sizes);
                present(context, video, info, choice);
            });
        }, "newtube-clip-size").start();
    }

    /**
     * A small file can finish while its "Download started" message is still up (next to a pill that
     * already says "Downloaded"); reword the message when that happens. The listener lets go after
     * the item ends or after a few seconds, whichever comes first.
     */
    private static void rewordWhenDone(Context context, DownloadItem item, String started, String size) {
        DownloadRegistry registry = DownloadRegistry.instance(context);
        Handler main = new Handler(Looper.getMainLooper());
        DownloadRegistry.Listener[] holder = new DownloadRegistry.Listener[1];
        Runnable release = () -> registry.removeListener(holder[0]);
        holder[0] = () -> {
            if (item.isDone()) {
                MobileSnackbar.replaceText(started, size.isEmpty()
                        ? context.getString(R.string.mobile_download_done)
                        : context.getString(R.string.mobile_download_done_size, size));
                release.run();
            } else if (item.isFailed()) {
                release.run();
            }
        };
        registry.addListener(holder[0]);
        main.postDelayed(release, REWORD_WINDOW_MS);
    }

    /** The Downloads tab, as the download notification opens it. */
    static void openDownloads(Context context) {
        context.startActivity(new Intent(context, MobileBrowseActivity.class)
                .setAction(MobileBrowseActivity.ACTION_OPEN_DOWNLOADS)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                        | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
    }
}
