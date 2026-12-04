package com.newtube.mobile.player;

import android.content.Context;
import android.net.Uri;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessingPipeline;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor;

import com.google.common.collect.ImmutableList;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Re-encodes the audio of a download or a phone file: decode -> {@link MusiclessAudioProcessor}
 * (music removal) and/or {@link SilenceSkippingAudioProcessor} (silence skipping, with the player's
 * own defaults) -> AAC -> an M4A that the download muxer then joins with the video, so the saved
 * file sounds the same wherever it is played.
 */
public final class MusiclessFile {
    private static final long TIMEOUT_US = 10000;

    public interface Progress {
        /** @param percent of the audio done, or -1 when the length is unknown; return false to cancel. */
        boolean onProgress(int percent);
    }

    /** The audio could not be processed; the download shows its own error instead of a generic one. */
    public static final class Failure extends IOException {
        Failure(String message, Throwable cause) { super(message, cause); }
    }

    private MusiclessFile() {
    }

    /**
     * Returns early when cancelled, leaving {@code out} incomplete. Throws {@link Failure} rather
     * than writing a file that is silent or still has its music.
     */
    public static void process(Context context, Source source, File out, boolean removeMusic, boolean skipSilence,
                               Progress progress) throws IOException {
        process(source, out, progress, removeMusic ? new MusiclessAudioProcessor(context) : null, skipSilence);
    }

    /**
     * Where a {@link MediaExtractor} reads from: a downloaded part, or a file from the phone. A
     * clip is a {@link #window} of it: samples from {@link #startUs()} up to {@link #endUs()} of
     * the file's own time, written out from time 0.
     */
    public interface Source {
        void open(MediaExtractor extractor) throws IOException;

        default long startUs() {
            return 0;
        }

        default long endUs() {
            return Long.MAX_VALUE;
        }

        default Source window(long startUs, long endUs) {
            Source whole = this;
            return new Source() {
                @Override public void open(MediaExtractor extractor) throws IOException { whole.open(extractor); }
                @Override public long startUs() { return startUs; }
                @Override public long endUs() { return endUs; }
            };
        }

        /** Puts a just-selected track on its first sample at or after {@link #startUs()}. */
        default void seekToStart(MediaExtractor extractor) {
            long start = startUs();
            if (start <= 0) {
                return;
            }
            extractor.seekTo(start, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            // A clip's part file has no index to seek with: then this walks from its first chunk.
            while (extractor.getSampleTime() >= 0 && extractor.getSampleTime() < start) {
                extractor.advance();
            }
        }

        /** The window's length, or the file's own when it has no window (0 when unknown). */
        default long durationUs(MediaFormat format) {
            if (endUs() != Long.MAX_VALUE) {
                return endUs() - startUs();
            }
            return format.containsKey(MediaFormat.KEY_DURATION) ? format.getLong(MediaFormat.KEY_DURATION) : 0;
        }

        static Source of(File file) {
            return extractor -> extractor.setDataSource(file.getPath());
        }

        static Source of(Context context, Uri uri) {
            return extractor -> extractor.setDataSource(context, uri, null);
        }
    }

    static void process(Source input, File out, Progress progress, @Nullable MusiclessAudioProcessor separator,
                        boolean skipSilence) throws IOException {
        ImmutableList.Builder<AudioProcessor> builder = ImmutableList.builder();
        if (separator != null) builder.add(separator);
        if (skipSilence) {
            SilenceSkippingAudioProcessor silence = new SilenceSkippingAudioProcessor();
            silence.setEnabled(true);
            builder.add(silence);
        }
        ImmutableList<AudioProcessor> stages = builder.build();
        if (stages.isEmpty()) throw new IllegalArgumentException("nothing to do");
        AudioProcessingPipeline pipeline = new AudioProcessingPipeline(stages);

        MediaExtractor extractor = new MediaExtractor();
        MediaCodec decoder = null, encoder = null;
        MediaMuxer muxer = null;
        boolean muxing = false;
        try {
            input.open(extractor);
            MediaFormat source = selectAudio(extractor);
            input.seekToStart(extractor);
            long durationUs = input.durationUs(source);
            decoder = MediaCodec.createDecoderByType(source.getString(MediaFormat.KEY_MIME));
            decoder.configure(source, null, null, 0);
            decoder.start();
            AudioProcessor.AudioFormat output = configure(pipeline, source);
            encoder = createEncoder(output);
            muxer = new MediaMuxer(out.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            ByteBuffer pcm = null, processed = AudioProcessor.EMPTY_BUFFER;
            int pcmIndex = -1, track = -1;
            boolean extracted = false, decoded = false, pipelineEos = false, encoderEos = false, done = false;
            long encodedFrames = 0, inputUs = 0;
            while (!done) {
                // Input time, not output: skipped silence makes the output shorter than the source.
                if (!progress.onProgress(durationUs > 0 ? (int) Math.min(99, inputUs * 100 / durationUs) : -1)) return;
                if (separator != null && separator.hasFailed()) throw new Failure("separation failed", null);
                // One model thread serves everything. While a video is open, new audio goes in only
                // when that thread is idle, so a playback window waits for at most one of ours.
                MusiclessModelHolder holder = MusiclessModelHolder.get();
                boolean yieldToPlayer = separator != null && holder.userCount() > 1 && holder.executor.getActiveCount() > 0;
                boolean moved = false;

                if (!extracted) {
                    int in = decoder.dequeueInputBuffer(0);
                    if (in >= 0) {
                        int size = extractor.readSampleData(decoder.getInputBuffer(in), 0);
                        if (size < 0 || extractor.getSampleTime() >= input.endUs()) {
                            decoder.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            extracted = true;
                        } else {
                            decoder.queueInputBuffer(in, 0, size, extractor.getSampleTime() - input.startUs(), 0);
                            extractor.advance();
                        }
                        moved = true;
                    }
                }

                if (pcm == null && !decoded) {
                    int index = decoder.dequeueOutputBuffer(info, 0);
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        // Nothing was queued yet, so reconfiguring (and a new encoder) loses no audio.
                        AudioProcessor.AudioFormat changed = configure(pipeline, decoder.getOutputFormat());
                        if (!changed.equals(output)) {
                            release(encoder);
                            encoder = null;
                            encoder = createEncoder(changed);
                            output = changed;
                        }
                        moved = true;
                    } else if (index >= 0) {
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) decoded = true;
                        if (info.size > 0) inputUs = info.presentationTimeUs;
                        pcm = decoder.getOutputBuffer(index);
                        pcm.position(info.offset).limit(info.offset + info.size);
                        pcmIndex = index;
                        moved = true;
                    }
                }
                if (pcm != null && !yieldToPlayer) {
                    int before = pcm.remaining();
                    if (before > 0) pipeline.queueInput(pcm);
                    if (!pcm.hasRemaining()) {
                        decoder.releaseOutputBuffer(pcmIndex, false);
                        pcm = null;
                    }
                    moved |= pcm == null || pcm.remaining() != before;
                }
                if (decoded && pcm == null && !pipelineEos) {
                    pipeline.queueEndOfStream();
                    pipelineEos = true;
                }

                if (!processed.hasRemaining()) processed = pipeline.getOutput();
                if (!encoderEos && (processed.hasRemaining() || pipelineEos && pipeline.isEnded())) {
                    int in = encoder.dequeueInputBuffer(0);
                    if (in >= 0) {
                        long timeUs = encodedFrames * 1000000L / output.sampleRate;
                        if (processed.hasRemaining()) {
                            ByteBuffer target = encoder.getInputBuffer(in);
                            int size = Math.min(target.remaining(), processed.remaining()) / output.bytesPerFrame
                                    * output.bytesPerFrame;
                            ByteBuffer slice = processed.duplicate();
                            slice.limit(slice.position() + size);
                            target.put(slice);
                            processed.position(processed.position() + size);
                            encodedFrames += size / output.bytesPerFrame;
                            encoder.queueInputBuffer(in, 0, size, timeUs, 0);
                        } else {
                            encoder.queueInputBuffer(in, 0, 0, timeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            encoderEos = true;
                        }
                        moved = true;
                    }
                }

                int index = encoder.dequeueOutputBuffer(info, moved ? 0 : TIMEOUT_US);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(encoder.getOutputFormat());
                    muxer.start();
                    muxing = true;
                } else if (index >= 0) {
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                        muxer.writeSampleData(track, encoder.getOutputBuffer(index), info);
                    }
                    done = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    encoder.releaseOutputBuffer(index, false);
                }
            }
            muxer.stop();
            muxing = false;
        } catch (IOException | RuntimeException | AudioProcessor.UnhandledAudioFormatException e) {
            throw e instanceof Failure ? (Failure) e : new Failure("audio processing failed", e);
        } finally {
            // Not pipeline.reset(): it flushes first, which would start an unconfigured separator.
            for (AudioProcessor stage : stages) stage.reset();
            release(decoder);
            release(encoder);
            if (muxer != null) {
                try {
                    if (muxing) muxer.stop();
                } catch (RuntimeException ignored) {
                }
                try {
                    muxer.release();
                } catch (RuntimeException ignored) { // Android 7 re-runs the failed stop() in release()
                }
            }
            extractor.release();
        }
    }

    private static AudioProcessor.AudioFormat configure(AudioProcessingPipeline pipeline, MediaFormat format)
            throws AudioProcessor.UnhandledAudioFormatException {
        int encoding = format.containsKey(MediaFormat.KEY_PCM_ENCODING)
                ? format.getInteger(MediaFormat.KEY_PCM_ENCODING) : C.ENCODING_PCM_16BIT;
        AudioProcessor.AudioFormat output = pipeline.configure(new AudioProcessor.AudioFormat(
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE), format.getInteger(MediaFormat.KEY_CHANNEL_COUNT), encoding));
        pipeline.flush();
        return output;
    }

    /** AAC-LC at the pipeline's output: 44.1 kHz stereo after music removal, else the source's own format. */
    private static MediaCodec createEncoder(AudioProcessor.AudioFormat format) throws IOException {
        MediaFormat aac = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, format.sampleRate, format.channelCount);
        aac.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        aac.setInteger(MediaFormat.KEY_BIT_RATE, 64000 * format.channelCount);
        MediaCodec encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        try {
            encoder.configure(aac, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();
        } catch (RuntimeException e) {
            encoder.release();
            throw e;
        }
        return encoder;
    }

    private static MediaFormat selectAudio(MediaExtractor extractor) throws IOException {
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            MediaFormat format = extractor.getTrackFormat(i);
            String mime = format.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) {
                extractor.selectTrack(i);
                return format;
            }
        }
        throw new IOException("no audio track");
    }

    private static void release(MediaCodec codec) {
        if (codec == null) return;
        try {
            codec.stop();
        } catch (RuntimeException ignored) {
        }
        codec.release();
    }
}
