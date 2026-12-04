package com.newtube.mobile.modesty;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Looper;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Metadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;

import com.newtube.mobile.player.MusiclessDownloadGate;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class CoverPlaybackHoldTest {
    private final ModestyFilter.Stream source = new ModestyFilter.Stream("https://example.test/clip", 100);
    private final FaceTimeline timeline = new FaceTimeline();
    private final List<Boolean> changes = new ArrayList<>();
    private FaceTimeline active = timeline;
    private final MusiclessDownloadGate gate = new MusiclessDownloadGate();
    private boolean musiclessWaiting, playing = true;
    private MediaItem item;
    private Tracks tracks;
    private boolean live, disabled;
    private SharedPreferences prefs;
    private CoverPlaybackHold hold;

    @Before public void setup() {
        Context context = RuntimeEnvironment.getApplication();
        prefs = context.getSharedPreferences("newtube_modesty", Context.MODE_PRIVATE);
        prefs.edit().putInt("cover_who", FaceTimeline.EVERYONE).commit();
        item = new MediaItem.Builder().setUri("https://example.test/clip").setTag(source).build();
        tracks = tracks("video/avc", true, new Metadata(source));
        Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[] {Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getApplicationLooper" -> Looper.getMainLooper();
                    case "getCurrentMediaItem" -> item;
                    case "getCurrentTracks" -> tracks;
                    case "getTrackSelectionParameters" -> TrackSelectionParameters.DEFAULT.buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, disabled).build();
                    case "isCurrentMediaItemLive" -> live;
                    case "getCurrentPosition" -> 0L;
                    case "getPlayerError", "addListener", "removeListener" -> null;
                    default -> throw new AssertionError(method);
                });
        hold = new CoverPlaybackHold(context, player, true, covering -> {
            changes.add(covering);
            playing = gate.update(covering || musiclessWaiting, playing);
        }, tag -> active);
    }

    @After public void tearDown() { hold.release(); }

    @Test public void startupAndRapidSeeksShareOneCap() {
        open();
        assertEquals(List.of(true), changes);
        advance(2_900);
        seek(13_000, false);
        seek(12_800, true);
        advance(100);
        assertEquals(List.of(true, false), changes);
        seek(12_600, true);
        assertEquals(List.of(true, false), changes);
    }

    @Test public void seekBeforeTracksKeepsItsDeadline() {
        Tracks video = tracks;
        tracks = Tracks.EMPTY;
        open();
        seek(12_100, false);
        advance(2_900);
        seek(11_600, true);
        assertEquals(List.of(), changes);
        tracks = video;
        hold.onTracksChanged(tracks);
        assertEquals(List.of(true), changes);
        advance(100);
        assertEquals(List.of(true, false), changes);
    }

    @Test public void seekBeforeTracksChecksDecodedLandingInsteadOfStartupPosition() {
        Tracks video = tracks;
        tracks = Tracks.EMPTY;
        open();
        seek(12_100, false);
        seek(11_600, true);
        timeline.decodedFrame(11_800_000);
        timeline.restart(11_800_000);
        timeline.add(11_800_000, FaceTimeline.ALL);
        tracks = video;
        hold.onTracksChanged(tracks);
        assertEquals(List.of(), changes);
    }

    @Test public void adjustedSeekWaitsForDecodedFrameAtLanding() {
        seek(12_100, false);
        seek(11_600, true);
        timeline.decodedFrame(11_800_000);
        timeline.restart(11_800_000);
        timeline.add(11_800_000, FaceTimeline.ALL);
        advance(40);
        assertEquals(List.of(true, false), changes);
    }

    @Test public void anAdjustmentCanHoldAfterAlreadyAnalyzedRequest() {
        timeline.restart(12_100_000);
        timeline.add(12_100_000, FaceTimeline.ALL);
        seek(12_100, false);
        assertEquals(List.of(), changes);
        seek(11_600, true);
        assertEquals(List.of(true), changes);
    }

    @Test public void audioOnlyAndDisabledVideoNeverHold() {
        Tracks video = tracks;
        tracks = tracks("audio/aac", true, null);
        open();
        seek(5_000, false);
        tracks = video;
        disabled = true;
        open();
        seek(5_000, false);
        assertEquals(List.of(), changes);
    }

    @Test public void unsupportedUnverifiedLiveAndOffNeverHold() {
        tracks = tracks("video/avc", true, null);
        open();
        seek(5_000, false);
        tracks = tracks("video/avc", true, new Metadata(source));
        active = null;
        open();
        seek(5_000, false);
        active = timeline;
        live = true;
        open();
        seek(5_000, false);
        live = false;
        prefs.edit().putInt("cover_who", 0).commit();
        open();
        seek(5_000, false);
        assertEquals(List.of(), changes);
    }

    @Test public void stopErrorSettingsSourceChangeAndReleaseAllUnblock() {
        assertCancels(() -> hold.onPlaybackStateChanged(Player.STATE_IDLE));
        assertCancels(() -> hold.onPlayerError(new PlaybackException("test", null, 1000)));
        assertCancels(() -> prefs.edit().putInt("cover_style", FaceTimeline.BODY).commit());
        assertCancels(() -> hold.onMediaItemTransition(null, Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED));
        assertCancels(() -> hold.setForeground(false));
        hold.setForeground(true);
        assertCancels(hold::release);
    }

    @Test public void releasingCoverKeepsMusiclessBlockedAndPreservesPauseIntent() {
        seek(5_000, false);
        assertEquals(false, playing);
        musiclessWaiting = true;
        advance(3_000);
        assertEquals(List.of(true, false), changes);
        assertEquals(false, playing);
        assertEquals(true, gate.isBlocked());
        playing = gate.request(false);
        assertEquals(false, gate.update(false, playing));
    }

    @Test public void nsfwWaitsForLookaheadAndTimeoutStillCoversUnknownFrames() {
        active = new FaceTimeline(ModestyFilter.OFF, FaceTimeline.FACE, true);
        active.add(0, FaceTimeline.NONE);
        seek(0, false);
        advance(40);
        assertEquals(List.of(true), changes);
        active.add(FaceTimeline.NSFW_BEFORE_US, FaceTimeline.NONE);
        advance(40);
        assertEquals(List.of(true, false), changes);
        assertEquals(true, playing);

        active.restart(5_000_000);
        active.add(5_000_000, FaceTimeline.NONE);
        seek(5_000, false);
        advance(3_000);
        assertEquals(List.of(true, false, true, false), changes);
        assertSame(FaceTimeline.ALL, active.boxesAt(5_000_000));
    }

    @Test public void analyzerLossUnblocks() {
        seek(5_000, false);
        active = null;
        advance(40);
        assertEquals(List.of(true, false), changes);
    }

    private void assertCancels(Runnable action) {
        changes.clear();
        seek(5_000, false);
        assertEquals(List.of(true), changes);
        action.run();
        assertEquals(List.of(true, false), changes);
        advance(3_000);
        assertEquals(List.of(true, false), changes);
    }

    private void open() {
        hold.onMediaItemTransition(item, Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED);
        hold.onTracksChanged(tracks);
    }

    private void seek(long ms, boolean adjusted) {
        if (active != null) active.seek(ms * 1_000);
        Player.PositionInfo landing = new Player.PositionInfo(null, 0, item, null, 0, ms, ms, C.INDEX_UNSET, C.INDEX_UNSET);
        hold.onPositionDiscontinuity(landing, landing, adjusted ? Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
                : Player.DISCONTINUITY_REASON_SEEK);
    }

    private static Tracks tracks(String mime, boolean selected, Metadata metadata) {
        TrackGroup group = new TrackGroup(new Format.Builder().setSampleMimeType(mime).setMetadata(metadata).build());
        return new Tracks(List.of(new Tracks.Group(group, false, new int[] {C.FORMAT_HANDLED}, new boolean[] {selected})));
    }

    private static void advance(long ms) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms)); }
}
