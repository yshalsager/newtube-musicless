package com.newtube.mobile.modesty;

import android.content.Context;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Process;
import android.util.Log;

import java.nio.ByteBuffer;

/**
 * Decodes the playing file a second time, ahead of playback, and records the faces in sampled
 * frames on a {@link FaceTimeline}. Restarts where the effect needs a time it isn't heading to.
 */
final class FaceAnalyzer {
    private static final String TAG = "Modesty";
    /**
     * Sampling interval bounds; it is twice the detection time in between. At the upper bound a
     * frame is at most 125 ms from a sample, well inside {@link FaceTimeline#SPAN_US}.
     */
    static final long MIN_SAMPLE_US = 100_000, MAX_SAMPLE_US = 250_000;
    /** How far ahead of the drawn frame analysis may run before it waits. */
    static final long AHEAD_US = 60_000_000;
    /** Playback this far past the analysis: skip to this far ahead of playback instead. */
    static final long CATCH_UP_US = 1_000_000, JUMP_US = 2_000_000;

    private final Context context;
    private final Uri uri;
    private final FaceTimeline timeline;
    private volatile boolean stopped;
    private Thread thread;

    FaceAnalyzer(Context context, Uri uri, FaceTimeline timeline) {
        this.context = context;
        this.uri = uri;
        this.timeline = timeline;
    }

    void start() {
        thread = new Thread(this::run, "FaceAnalyzer");
        thread.start();
    }

    void stop() {
        stopped = true;
        if (thread != null) thread.interrupt();
    }

    private void run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try (YuNet yunet = new YuNet(context)) {
            extractor.setDataSource(context, uri, null);
            int track = videoTrack(extractor);
            if (track < 0) {
                Log.w(TAG, "no video track");
                return;
            }
            extractor.selectTrack(track);
            MediaFormat format = extractor.getTrackFormat(track);
            int rotation = format.containsKey(MediaFormat.KEY_ROTATION) ? format.getInteger(MediaFormat.KEY_ROTATION) : 0;
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
            codec.configure(format, null, null, 0);
            codec.start();
            Log.i(TAG, "analyzer start " + format.getInteger(MediaFormat.KEY_WIDTH) + "x"
                    + format.getInteger(MediaFormat.KEY_HEIGHT) + " rotation=" + rotation + " codec=" + codec.getName());

            timeline.restart(0);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long nextSampleUs = 0, sampleUs = MIN_SAMPLE_US, detectUs = 0;
            long statFrames = 0, statDetectNs = 0, statSince = System.nanoTime();
            boolean inputDone = false, outputDone = false;
            while (!stopped) {
                long wanted = timeline.takeWanted();
                long drawn = timeline.lastDrawnUs();
                if (wanted < 0 && !outputDone && drawn > timeline.untilUs() + CATCH_UP_US) {
                    wanted = drawn + JUMP_US; // behind: what's past was shown covered anyway
                }
                if (wanted >= 0) {
                    extractor.seekTo(wanted, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                    codec.flush();
                    timeline.restart(wanted);
                    nextSampleUs = wanted;
                    inputDone = outputDone = false;
                    Log.i(TAG, "analyzer restart at " + wanted / 1000 + " ms (drawn " + drawn / 1000 + " ms)");
                    continue;
                }
                if (outputDone || timeline.untilUs() > timeline.lastDrawnUs() + AHEAD_US) {
                    Thread.sleep(100);
                    continue;
                }
                if (!inputDone) {
                    int in = codec.dequeueInputBuffer(10_000);
                    if (in >= 0) {
                        ByteBuffer buffer = codec.getInputBuffer(in);
                        int size = extractor.readSampleData(buffer, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(in, 0, size, extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                    }
                }
                int out = codec.dequeueOutputBuffer(info, 10_000);
                if (out < 0) continue;
                long pts = info.presentationTimeUs;
                if (info.size > 0 && pts >= nextSampleUs) {
                    long t0 = System.nanoTime();
                    float[] boxes;
                    try (Image image = codec.getOutputImage(out)) {
                        boxes = image != null ? yunet.detect(image) : FaceTimeline.NONE;
                    }
                    timeline.add(pts, upright(boxes, rotation));
                    long tookUs = (System.nanoTime() - t0) / 1000;
                    detectUs = detectUs == 0 ? tookUs : (7 * detectUs + tookUs) / 8;
                    sampleUs = Math.max(MIN_SAMPLE_US, Math.min(MAX_SAMPLE_US, 2 * detectUs));
                    nextSampleUs = pts + sampleUs;
                    statDetectNs += System.nanoTime() - t0;
                    statFrames++;
                }
                codec.releaseOutputBuffer(out, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    timeline.add(Long.MAX_VALUE / 2, FaceTimeline.NONE); // the end is analyzed
                    outputDone = true;
                }
                if (System.nanoTime() - statSince > 5_000_000_000L && statFrames > 0) {
                    Log.i(TAG, "analyzer samples=" + statFrames + " detectMs=" + statDetectNs / statFrames / 1_000_000
                            + " sampleMs=" + sampleUs / 1000
                            + " untilMs=" + timeline.untilUs() / 1000 + " drawnMs=" + timeline.lastDrawnUs() / 1000);
                    statFrames = statDetectNs = 0;
                    statSince = System.nanoTime();
                }
            }
        } catch (InterruptedException e) {
            // stopped
        } catch (Exception e) {
            Log.e(TAG, "analyzer failed; frames stay covered", e);
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (RuntimeException ignored) { }
                codec.release();
            }
            extractor.release();
        }
    }

    private static int videoTrack(MediaExtractor extractor) {
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("video/")) return i;
        }
        return -1;
    }

    /** Stored-orientation boxes to the upright frame the player shows (rotation clockwise). */
    static float[] upright(float[] b, int rotation) {
        if (rotation % 360 == 0) return b;
        float[] o = new float[b.length];
        for (int i = 0; i + 3 < b.length; i += 4) {
            float x1 = b[i], y1 = b[i + 1], x2 = b[i + 2], y2 = b[i + 3];
            switch ((rotation % 360 + 360) % 360) {
                case 90: o[i] = 1 - y2; o[i + 1] = x1; o[i + 2] = 1 - y1; o[i + 3] = x2; break;
                case 180: o[i] = 1 - x2; o[i + 1] = 1 - y2; o[i + 2] = 1 - x1; o[i + 3] = 1 - y1; break;
                case 270: o[i] = y1; o[i + 1] = 1 - x2; o[i + 2] = y2; o[i + 3] = 1 - x1; break;
                default: return b;
            }
        }
        return o;
    }
}
