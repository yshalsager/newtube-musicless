package com.newtube.mobile.modesty;

import static org.junit.Assert.assertSame;

import android.app.Application;

import androidx.media3.common.Format;
import androidx.media3.common.Metadata;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class CoverSourceFormatTest {
    @Test
    public void dashSourceIdentitySurvivesExtractorFormatMerge() {
        ModestyFilter.Stream source = new ModestyFilter.Stream("https://example.com/video", 100);
        Format raw = new Format.Builder().setSampleMimeType("video/avc").build();
        Format manifest = raw.buildUpon().setMetadata(new Metadata(source)).build();
        assertSame(source, raw.withManifestFormatInfo(manifest).metadata
                .getFirstEntryOfType(ModestyFilter.Stream.class));
    }
}
