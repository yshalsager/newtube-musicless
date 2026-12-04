package com.newtube.mobile.player;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import android.app.Application;
import android.net.Uri;

import androidx.media3.exoplayer.dash.manifest.DashManifest;

import com.liskovsoft.youtubeapi.service.data.YouTubeMediaFormat;
import com.newtube.mobile.modesty.ModestyFilter;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 28, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class CoverManifestTest {
    private static final String URL = "https://example.test/360.mp4";

    @Test
    public void verifiesIndexedCopyAndRejectsAnOffsetRendition() throws Exception {
        YouTubeMediaFormat format = new YouTubeMediaFormat();
        format.setUrl(URL);
        format.setMimeType("video/mp4; codecs=\"avc1.42001e\"");
        format.setIndex("100-199");
        ModestyFilter.Stream cover = ModestyFilter.stream(List.of(format));
        org.junit.Assert.assertNotNull(cover);

        Media3SourceFactory.StaticDashManifestParser parser = new Media3SourceFactory.StaticDashManifestParser(cover);
        DashManifest manifest = parse(parser, "100-199");
        assertSame(cover, parser.verifiedCover());
        var representations = manifest.getPeriod(0).adaptationSets.get(0).representations;
        assertSame(cover, representations.get(0).format.metadata.getFirstEntryOfType(ModestyFilter.Stream.class));
        assertNull(representations.get(1).format.metadata);

        parser = new Media3SourceFactory.StaticDashManifestParser(cover);
        parse(parser, "100-198");
        assertNull(parser.verifiedCover());
    }

    private static DashManifest parse(Media3SourceFactory.StaticDashManifestParser parser, String index) throws Exception {
        String xml = "<MPD mediaPresentationDuration='PT10S'><Period start='PT0S'>"
                + "<AdaptationSet mimeType='video/mp4' codecs='avc1.42001e'>"
                + "<Representation id='a' bandwidth='1000'><BaseURL>" + URL + "</BaseURL>"
                + "<SegmentBase indexRange='" + index + "'/></Representation>"
                + "<Representation id='b' bandwidth='2000'><BaseURL>https://example.test/720.mp4</BaseURL>"
                + "<SegmentBase indexRange='100-199' presentationTimeOffset='1'/></Representation>"
                + "</AdaptationSet></Period></MPD>";
        return parser.parse(Uri.parse("https://example.test/video.mpd"),
                new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }
}
