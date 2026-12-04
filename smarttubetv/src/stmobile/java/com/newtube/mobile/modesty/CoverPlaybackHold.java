package com.newtube.mobile.modesty;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.Tracks;

import java.util.function.Consumer;
import java.util.function.Function;

/** A short, source-bound blocker for the same playback gate used by Musicless. */
public final class CoverPlaybackHold implements Player.Listener {
    private static final long CAP_MS = 3_000, POLL_MS = 40;
    private final Context context;
    private final Player player;
    private final Handler handler;
    private final Consumer<Boolean> blockPlayback;
    private final Function<Object, FaceTimeline> analysis;
    private final Runnable poll = this::check;
    private final SharedPreferences.OnSharedPreferenceChangeListener settings = (prefs, key) -> cancel();
    private boolean foreground, startup, seeking;
    private long deadline, startedAt, targetUs;
    private FaceTimeline held;

    public CoverPlaybackHold(Context context, Player player, boolean foreground, Consumer<Boolean> blockPlayback) {
        this(context, player, foreground, blockPlayback, ModestyFilter::analysisForHold);
    }

    CoverPlaybackHold(Context context, Player player, boolean foreground, Consumer<Boolean> blockPlayback,
            Function<Object, FaceTimeline> analysis) {
        this.context = context;
        this.player = player;
        this.foreground = foreground;
        this.blockPlayback = blockPlayback;
        this.analysis = analysis;
        handler = new Handler(player.getApplicationLooper());
        player.addListener(this);
        ModestyFilter.addSettingsListener(context, settings);
    }

    public void setForeground(boolean foreground) {
        this.foreground = foreground;
        if (!foreground) cancel();
    }

    public void release() {
        player.removeListener(this);
        ModestyFilter.removeSettingsListener(context, settings);
        cancel();
    }

    @Override public void onMediaItemTransition(@Nullable MediaItem item, int reason) {
        cancel();
        startup = item != null;
    }

    @Override public void onTracksChanged(Tracks tracks) {
        if (startup && !tracks.getGroups().isEmpty()) maybeHoldOnStartup();
        else if (held != null && activeAnalysis() == null) cancel();
    }

    @Override public void onPlaybackStateChanged(int state) {
        if (state == Player.STATE_IDLE || state == Player.STATE_ENDED) cancel();
        else if (state == Player.STATE_READY && startup) {
            // Local identity can be verified after initial track selection.
            maybeHoldOnStartup();
            startup = false;
        }
    }

    private void maybeHoldOnStartup() {
        FaceTimeline timeline = activeAnalysis();
        if (timeline == null) return;
        startup = false;
        if (!seeking) {
            deadline = SystemClock.uptimeMillis() + CAP_MS;
            targetUs = player.getCurrentPosition() * 1_000;
        }
        begin(timeline);
    }

    @Override public void onPlayerError(PlaybackException error) { cancel(); }

    @Override public void onPositionDiscontinuity(Player.PositionInfo oldPosition, Player.PositionInfo landing, int reason) {
        boolean adjusted = reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT;
        if (!adjusted && reason != Player.DISCONTINUITY_REASON_SEEK) return;
        if (adjusted && deadline == 0) return;
        if (!adjusted && held == null) deadline = SystemClock.uptimeMillis() + CAP_MS;
        // Media3PlayerController has already retargeted the analysis, including pre-selection seeks.
        seeking = true;
        targetUs = landing.positionMs * 1_000;
        FaceTimeline timeline = activeAnalysis();
        if (timeline == null) {
            stopHolding("ineligible");
            return;
        }
        startup = false;
        begin(timeline);
    }

    @Nullable private FaceTimeline activeAnalysis() {
        if (!foreground || !ModestyFilter.isOn(context) || player.isCurrentMediaItemLive()
                || player.getPlayerError() != null || player.getTrackSelectionParameters().disabledTrackTypes
                .contains(C.TRACK_TYPE_VIDEO)) return null;
        MediaItem item = player.getCurrentMediaItem();
        Object source = item == null || item.localConfiguration == null ? null : item.localConfiguration.tag;
        if (!(source instanceof LocalVideoVersion) && !(source instanceof ModestyFilter.Stream)) return null;
        int videos = 0;
        boolean selected = false;
        for (Tracks.Group group : player.getCurrentTracks().getGroups()) {
            if (group.getType() != C.TRACK_TYPE_VIDEO) continue;
            videos += group.length;
            for (int i = 0; i < group.length; i++) {
                if (!group.isTrackSelected(i)) continue;
                Format format = group.getTrackFormat(i);
                if (ModestyFilter.sourceOf(format) != source) return null;
                selected = true;
            }
        }
        // Local analysis cannot prove which track was selected when the file has several.
        if (!selected || (source instanceof LocalVideoVersion && videos != 1)) return null;
        return analysis.apply(source);
    }

    private void begin(FaceTimeline timeline) {
        if (SystemClock.uptimeMillis() >= deadline || timeline.readyForPlayback(targetUs, seeking)) {
            stopHolding("not-needed");
            return;
        }
        if (held == null) {
            startedAt = SystemClock.uptimeMillis();
            held = timeline;
            Log.d("Modesty", "hold begin targetMs=" + targetUs / 1_000 + " seek=" + seeking);
            blockPlayback.accept(true);
        }
        check();
    }

    private void check() {
        handler.removeCallbacks(poll);
        if (held == null) return;
        long remaining = deadline - SystemClock.uptimeMillis();
        if (remaining <= 0) stopHolding("cap");
        else if (activeAnalysis() != held) stopHolding("ineligible");
        else if (held.readyForPlayback(targetUs, seeking)) stopHolding("ready");
        else handler.postDelayed(poll, Math.min(remaining, POLL_MS));
    }

    private void cancel() {
        startup = seeking = false;
        deadline = 0;
        stopHolding("cancel");
    }

    private void stopHolding(String reason) {
        handler.removeCallbacks(poll);
        if (held == null) return;
        held = null;
        Log.d("Modesty", "hold end reason=" + reason + " durationMs=" + (SystemClock.uptimeMillis() - startedAt));
        blockPlayback.accept(false);
    }
}
