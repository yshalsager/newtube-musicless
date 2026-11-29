package com.newtube.mobile.downloads;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

/** "Save without music" entries: the JSON round trip and the lookup behind the Save button. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class DownloadItemPhoneTest {
    @Test
    public void phoneEntryKeepsItsSourceThroughJson() throws Exception {
        DownloadItem item = DownloadItem.fromPhone("content://media/external/audio/media/7", "Lecture", true, false);

        DownloadItem back = DownloadItem.fromJson(item.toJson());

        assertTrue(back.isFromPhone());
        assertEquals("content://media/external/audio/media/7", back.sourceUri);
        assertTrue(back.isAudioOnly());
        assertTrue(back.videoId.startsWith("local:"));
    }

    /** "Skip silence" is kept for audio-only copies, and a copy with it is a separate download. */
    @Test
    public void skipSilenceIsItsOwnAudioCopy() throws Exception {
        DownloadItem audio = DownloadItem.fromPhone("content://media/external/audio/media/8", "Talk", true, true);
        assertTrue(DownloadItem.fromJson(audio.toJson()).skipSilence);
        assertFalse(DownloadItem.fromPhone("content://media/external/video/media/9", "Talk", false, true).skipSilence);

        DownloadRegistry registry = DownloadRegistry.instance(RuntimeEnvironment.getApplication());
        audio.state = DownloadItem.STATE_DONE;
        registry.add(audio);
        assertEquals(audio, registry.findDone(audio.videoId, DownloadOption.KIND_AUDIO, true));
        assertNull(registry.findDone(audio.videoId, DownloadOption.KIND_AUDIO));
    }

    /** A playlist video has no streams until it starts, and keeps its choice and folder. */
    @Test
    public void playlistVideoKeepsItsChoiceThroughJson() throws Exception {
        DownloadItem item = DownloadItem.forPlaylist("abc", "Lesson 3", "Teacher", null, false, 720, true,
                "Course", "batch-1", 5);

        DownloadItem back = DownloadItem.fromJson(item.toJson());

        assertTrue(back.choosesWhenStarted());
        assertEquals(720, back.maxHeight);
        assertEquals("Course", back.folder);
        assertEquals("batch-1", back.batch);
        assertFalse(back.skipSilence); // video: silence stays
        back.videoItag = "136";
        assertFalse(back.choosesWhenStarted());
    }

    /** A Mix has no playlist page: its card keeps the video's Download. */
    @Test
    public void mixIsNotADownloadablePlaylist() {
        com.liskovsoft.smartyoutubetv2.common.app.models.data.Video mix =
                new com.liskovsoft.smartyoutubetv2.common.app.models.data.Video();
        mix.playlistId = "RDabc";
        assertNull(com.liskovsoft.smartyoutubetv2.common.misc.VideoDownloads.playlistIdOf(mix));
        mix.playlistId = "PLabc";
        assertEquals("PLabc", com.liskovsoft.smartyoutubetv2.common.misc.VideoDownloads.playlistIdOf(mix));
        mix.playlistId = null;
        mix.channelId = "VLPLxyz";
        assertEquals("PLxyz", com.liskovsoft.smartyoutubetv2.common.misc.VideoDownloads.playlistIdOf(mix));
    }

    /** The button on a phone file shows a running save over an older finished copy. */
    @Test
    public void runningSaveWinsOverAFinishedCopy() {
        DownloadRegistry registry = DownloadRegistry.instance(RuntimeEnvironment.getApplication());
        String source = "content://media/external/video/media/41";
        DownloadItem old = DownloadItem.fromPhone(source, "Talk", false, false);
        old.state = DownloadItem.STATE_DONE;
        old.outputUri = "content://media/external/video/media/42";
        registry.add(old);

        assertEquals(old, registry.findForPhoneFile(source));
        assertEquals(old, registry.findForPhoneFile(old.outputUri));

        DownloadItem again = DownloadItem.fromPhone(source, "Talk", false, false);
        again.state = DownloadItem.STATE_PROCESSING;
        registry.add(again);

        assertEquals(again, registry.findForPhoneFile(source));
        assertNull(registry.findForPhoneFile("content://media/external/video/media/43"));
    }

    @Test
    public void youTubeEntryIsNotAPhoneFile() throws Exception {
        DownloadItem item = new DownloadItem("id", "dQw4w9WgXcQ", "t", null, null,
                DownloadOption.KIND_VIDEO, null, "137", "140", 0);

        DownloadItem back = DownloadItem.fromJson(item.toJson());

        assertFalse(back.isFromPhone());
        assertNull(back.sourceUri);
    }
}
