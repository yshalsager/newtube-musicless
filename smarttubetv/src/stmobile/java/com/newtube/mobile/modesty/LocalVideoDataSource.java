package com.newtube.mobile.modesty;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.Metadata;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.TransferListener;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.ForwardingExtractor;
import androidx.media3.extractor.ForwardingExtractorOutput;
import androidx.media3.extractor.ForwardingExtractorsFactory;
import androidx.media3.extractor.ForwardingTrackOutput;
import androidx.media3.extractor.TrackOutput;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Records the exact descriptor supplied to the progressive video loader. */
public final class LocalVideoDataSource implements DataSource {
    private final Context context;
    private final LocalVideoVersion version;
    private final List<TransferListener> listeners = new ArrayList<>();
    private DataSource delegate;
    private AssetFileDescriptor descriptor;
    private LocalVideoVersion.Identity identity;

    public LocalVideoDataSource(Context context, LocalVideoVersion version) {
        this.context = context;
        this.version = version;
    }

    /** Carry the same in-process source tag all the way to the decoded frame, not just the item. */
    public static ExtractorsFactory extractors(LocalVideoVersion version) {
        return new ForwardingExtractorsFactory(new DefaultExtractorsFactory()) {
            @Override public Extractor[] createExtractors() {
                return tag(super.createExtractors());
            }

            @Override public Extractor[] createExtractors(Uri uri, Map<String, List<String>> headers) {
                return tag(super.createExtractors(uri, headers));
            }

            private Extractor[] tag(Extractor[] extractors) {
                for (int i = 0; i < extractors.length; i++) {
                    extractors[i] = new ForwardingExtractor(extractors[i]) {
                        @Override public void init(ExtractorOutput output) {
                            super.init(new ForwardingExtractorOutput(output) {
                                @Override public TrackOutput track(int id, int type) {
                                    TrackOutput track = super.track(id, type);
                                    if (type != C.TRACK_TYPE_VIDEO) return track;
                                    return new ForwardingTrackOutput(track) {
                                        @Override public void format(Format format) {
                                            Metadata tagged = format.metadata == null ? new Metadata(version)
                                                    : format.metadata.copyWithAppendedEntries(version);
                                            super.format(format.buildUpon().setMetadata(tagged).build());
                                        }
                                    };
                                }
                            });
                        }
                    };
                }
                return extractors;
            }
        };
    }

    @Override public void addTransferListener(TransferListener listener) {
        if (!listeners.contains(listener)) listeners.add(listener);
        if (delegate != null) delegate.addTransferListener(listener);
    }

    @Override public long open(DataSpec spec) throws IOException {
        // Sidecar subtitle opens use the ordinary source and must not affect the video version.
        if (version.uri.equals(spec.uri) && !version.invalid()) {
            descriptor = version.open(context);
            identity = version.identity(context, descriptor);
            version.playerOpened(identity);
            if (identity == null) {
                // Don't keep an unread provider stream open while asking for another one.
                try { closeDescriptor(); } catch (IOException ignored) { }
            }
        }
        delegate = identity != null ? LocalVideoVersion.data(descriptor, identity)
                : new DefaultDataSource.Factory(context).createDataSource();
        listeners.forEach(delegate::addTransferListener);
        return delegate.open(spec);
    }

    @Override public int read(byte[] buffer, int offset, int length) throws IOException {
        try {
            return delegate.read(buffer, offset, length);
        } finally {
            if (identity != null && !version.invalid() && !LocalVideoVersion.sameDescriptor(descriptor, identity)) {
                version.invalidate();
            }
        }
    }

    @Nullable @Override public Uri getUri() { return delegate == null ? null : delegate.getUri(); }

    @Override public Map<String, List<String>> getResponseHeaders() {
        return delegate == null ? DataSource.super.getResponseHeaders() : delegate.getResponseHeaders();
    }

    @Override public void close() throws IOException {
        try {
            if (delegate != null) delegate.close();
        } finally {
            delegate = null;
            identity = null;
            closeDescriptor();
        }
    }

    private void closeDescriptor() throws IOException {
        AssetFileDescriptor fd = descriptor;
        descriptor = null;
        if (fd != null) fd.close();
    }
}
