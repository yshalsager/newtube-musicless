package com.newtube.mobile.modesty;

import static org.junit.Assert.*;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ProviderInfo;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;

import androidx.media3.datasource.DataSpec;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.shadows.ShadowContentResolver;

import java.io.File;
import java.io.FileNotFoundException;
import java.nio.file.Files;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class LocalVideoDataSourceTest {
    @Rule public final TemporaryFolder files = new TemporaryFolder();

    @Test public void fallbackClosesUnverifiableDescriptorAndKeepsOriginalFormatRequest() throws Exception {
        File unverified = files.newFile(); // Empty descriptors aren't suitable for version binding.
        File playable = files.newFile();
        Files.write(playable.toPath(), new byte[] {1, 2, 3});
        Context context = RuntimeEnvironment.getApplication();
        Uri uri = Uri.parse("content://local-video/clip.mp4");
        class Provider extends ContentProvider {
            int opens;
            ParcelFileDescriptor first;

            @Override public AssetFileDescriptor openTypedAssetFile(Uri uri, String mime, Bundle options)
                    throws FileNotFoundException {
                assertEquals("*/*", mime);
                assertNotNull(options);
                assertTrue(options.getBoolean(MediaStore.EXTRA_ACCEPT_ORIGINAL_MEDIA_FORMAT));
                if (++opens == 1) {
                    first = ParcelFileDescriptor.open(unverified, ParcelFileDescriptor.MODE_READ_ONLY);
                    return new AssetFileDescriptor(first, 0, AssetFileDescriptor.UNKNOWN_LENGTH);
                }
                assertFalse(first.getFileDescriptor().valid());
                return new AssetFileDescriptor(ParcelFileDescriptor.open(playable, ParcelFileDescriptor.MODE_READ_ONLY),
                        0, playable.length());
            }

            @Override public boolean onCreate() { return true; }
            @Override public String getType(Uri uri) { return "video/mp4"; }
            @Override public Cursor query(Uri uri, String[] p, String s, String[] args, String order) { return null; }
            @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
            @Override public int update(Uri uri, ContentValues values, String s, String[] args) { throw new UnsupportedOperationException(); }
            @Override public int delete(Uri uri, String s, String[] args) { throw new UnsupportedOperationException(); }
        }
        Provider provider = new Provider();
        ProviderInfo info = new ProviderInfo();
        info.authority = uri.getAuthority();
        info.exported = true;
        provider.attachInfo(context, info);
        ShadowContentResolver.registerProviderInternal(info.authority, provider);
        LocalVideoVersion version = new LocalVideoVersion(uri);
        LocalVideoDataSource source = new LocalVideoDataSource(context, version);
        try {
            assertEquals(3L, source.open(new DataSpec(uri)));
            byte[] bytes = new byte[3];
            assertEquals(3, source.read(bytes, 0, bytes.length));
            assertArrayEquals(new byte[] {1, 2, 3}, bytes);
            assertEquals(2, provider.opens);
            assertTrue(version.invalid());
        } finally {
            source.close();
        }
    }
}
