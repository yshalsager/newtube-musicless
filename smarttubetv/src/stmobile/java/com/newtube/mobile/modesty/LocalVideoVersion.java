package com.newtube.mobile.modesty;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.media3.common.Metadata;
import androidx.media3.datasource.FileDescriptorDataSource;

import java.io.IOException;

/** A local playback's source tag and sticky version check, shared by loader, analyzer and renderer. */
public final class LocalVideoVersion implements Metadata.Entry {
    record FileStamp(long device, long inode, long size, long modifiedNs, long changedNs) { }
    record Identity(FileStamp file, long offset, long length, Long providerSize, Long providerModified) { }

    private static final long CHECK_TTL_NS = 1_000_000_000L;
    final Uri uri;
    private Identity playing;
    private long checkedNs;
    private boolean verified;
    private boolean invalid;

    public LocalVideoVersion(Uri uri) { this.uri = uri; }

    synchronized void playerOpened(@Nullable Identity identity) {
        if (identity == null || (playing != null && !playing.equals(identity))) invalidate();
        playing = identity;
    }

    synchronized void invalidate() {
        if (!invalid) Log.i("Modesty", "Local video version unavailable or changed; covering whole frame");
        invalid = true;
    }

    synchronized boolean playerReady() { return playing != null || invalid; }

    synchronized boolean invalid() { return invalid; }

    synchronized boolean verify(@Nullable Identity identity, long checkStartedNs) {
        if (identity == null || !identity.equals(playing)) invalidate();
        if (invalid) return false;
        verified = true;
        // Provider I/O can finish well after the URI was resolved.
        checkedNs = checkStartedNs;
        return true;
    }

    synchronized boolean verifiedForHold() { return !invalid && verified; }

    synchronized boolean permitsSamples() {
        return verifiedForHold() && System.nanoTime() - checkedNs < CHECK_TTL_NS;
    }

    @Nullable AssetFileDescriptor open(Context context) {
        try {
            if ("content".equals(uri.getScheme())) {
                // Match Media3 ContentDataSource even when the provider offers transcoding.
                Bundle options = new Bundle();
                options.putBoolean(MediaStore.EXTRA_ACCEPT_ORIGINAL_MEDIA_FORMAT, true);
                return context.getContentResolver().openTypedAssetFileDescriptor(uri, "*/*", options);
            }
            return context.getContentResolver().openAssetFileDescriptor(uri, "r");
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    @Nullable Identity identity(Context context, @Nullable AssetFileDescriptor fd) {
        if (fd == null) return null;
        FileStamp file = stamp(fd);
        if (file == null) return null;
        long offset = fd.getStartOffset(), length = fd.getDeclaredLength();
        if (offset < 0 || offset >= file.size || length < -1 || length == 0 || length > file.size - offset) return null;
        Long size = null, modified = null;
        if ("content".equals(uri.getScheme())) {
            String column = DocumentsContract.Document.COLUMN_LAST_MODIFIED;
            try {
                String[] projection = DocumentsContract.isDocumentUri(context, uri)
                        ? new String[] {OpenableColumns.SIZE, column} : new String[] {OpenableColumns.SIZE};
                try (Cursor cursor = context.getContentResolver().query(uri, projection, null, null, null)) {
                    if (cursor != null && cursor.moveToFirst()) {
                        size = optionalLong(cursor, OpenableColumns.SIZE);
                        modified = optionalLong(cursor, column);
                    }
                }
            } catch (RuntimeException ignored) {
                // Provider metadata is supplemental; the actual regular-file descriptor is required.
            }
        }
        return new Identity(file, offset, length, size, modified);
    }

    private static Long optionalLong(Cursor cursor, String name) {
        int column = cursor.getColumnIndex(name);
        return column >= 0 && !cursor.isNull(column) ? cursor.getLong(column) : null;
    }

    @Nullable private static FileStamp stamp(StructStat stat) {
        // Whole-second timestamps cannot distinguish same-size edits within a second.
        if (Build.VERSION.SDK_INT < 27 || !OsConstants.S_ISREG(stat.st_mode) || stat.st_ino == 0
                || stat.st_size <= 0 || stat.st_mtime <= 0 || stat.st_ctime <= 0) return null;
        return new FileStamp(stat.st_dev, stat.st_ino, stat.st_size,
                stat.st_mtim.tv_sec * 1_000_000_000L + stat.st_mtim.tv_nsec,
                stat.st_ctim.tv_sec * 1_000_000_000L + stat.st_ctim.tv_nsec);
    }

    @Nullable private static FileStamp stamp(AssetFileDescriptor fd) {
        try {
            return stamp(Os.fstat(fd.getFileDescriptor()));
        } catch (ErrnoException | RuntimeException e) {
            return null;
        }
    }

    static boolean sameDescriptor(AssetFileDescriptor fd, Identity identity) {
        return identity.file.equals(stamp(fd));
    }

    boolean stillAtUri(Context context, AssetFileDescriptor fd, Identity expected) {
        try {
            if ("file".equals(uri.getScheme())) {
                if (!expected.file.equals(stamp(Os.stat(uri.getPath())))) return false;
            } else {
                try (AssetFileDescriptor current = open(context)) {
                    if (!expected.equals(identity(context, current))) return false;
                }
            }
            return sameDescriptor(fd, expected);
        } catch (ErrnoException | IOException | RuntimeException e) {
            return false;
        }
    }

    static FileDescriptorDataSource data(AssetFileDescriptor fd, Identity identity) {
        return new FileDescriptorDataSource(fd.getFileDescriptor(), identity.offset,
                identity.length >= 0 ? identity.length : identity.file.size - identity.offset);
    }
}
