package com.newtube.mobile.player;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Musicless prototype switch: separate the voices from the audio and play them instead of the
 * original track. Off by default, on in the Musicless fork build. The audio sink is built with the player, so the playback screen
 * restarts its engine when it resumes with a different value (MobilePlaybackActivity.onResume).
 */
public final class MusiclessPrefs {

    private static final String PREFS_NAME = "newtube_musicless";
    private static final String KEY_REMOVE_MUSIC = "remove_music";
    private static final String KEY_SKIP_SILENCE = "skip_silence";

    private MusiclessPrefs() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static boolean isOn(Context context) {
        return prefs(context).getBoolean(KEY_REMOVE_MUSIC, com.liskovsoft.smartyoutubetv2.tv.BuildConfig.MUSICLESS_FORK);
    }

    public static void setOn(Context context, boolean on) {
        prefs(context).edit().putBoolean(KEY_REMOVE_MUSIC, on).apply();
        if (on) MusiclessModels.get(context).start();
    }

    /**
     * Fast-forward through silence (NewPipe's option, Media3's skip silence). It runs after the
     * music is removed (MusiclessAudioSink feeds DefaultAudioSink), so music-only parts are skipped too.
     */
    public static boolean isSkipSilence(Context context) {
        return prefs(context).getBoolean(KEY_SKIP_SILENCE, false);
    }

    public static void setSkipSilence(Context context, boolean on) {
        prefs(context).edit().putBoolean(KEY_SKIP_SILENCE, on).apply();
    }
}
