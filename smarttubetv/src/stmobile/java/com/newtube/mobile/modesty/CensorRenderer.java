package com.newtube.mobile.modesty;

import android.graphics.SurfaceTexture;
import android.media.MediaFormat;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import androidx.annotation.Nullable;
import androidx.media3.common.Format;
import androidx.media3.exoplayer.video.VideoFrameMetadataListener;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;

/**
 * Sits between the decoder and the screen: the player renders into {@link #inputSurface()}, and
 * every frame is drawn onto the real output with what {@link ModestyFilter#timelineFor(Object)} covers
 * pixelated: boxes, outlines, or all of it (also while the frame's time isn't analyzed).
 *
 * <p>Media3's own video effects were tried first and dropped: a pause or a seek out of the end
 * could leave decoded frames stuck in the effect pipeline until the decoder timed out. Here every
 * frame is drawn the moment it arrives, so the decoder never waits on us.
 *
 * <p>A frame's media time: the player reports (media time, release time) just before releasing
 * each frame, and the released frame carries that release time as its timestamp.
 */
final class CensorRenderer implements SurfaceTexture.OnFrameAvailableListener, VideoFrameMetadataListener {
    private static final String TAG = "Modesty";
    static final int MAX_BOXES = 8;
    /** The outline map's cells (upright frame, row-major from the top). */
    static final int MASK_W = 64, MASK_H = 64;
    private static final int TIMES = 64;
    private static final long REDRAW_MS = 250;

    private static final String VERTEX =
            "attribute vec2 aPos;\n"
            + "varying vec2 vPos;\n"
            + "void main() {\n"
            + "  vPos = aPos * 0.5 + 0.5;\n"
            + "  gl_Position = vec4(aPos, 0.0, 1.0);\n"
            + "}\n";

    // vPos is the upright output position (origin bottom-left); the texture matrix maps it into the
    // decoder's buffer, rotation included. A covered pixel takes the colour at its block's centre.
    private static final String FRAGMENT =
            "#extension GL_OES_EGL_image_external : require\n"
            + "precision mediump float;\n"
            + "uniform samplerExternalOES uTex;\n"
            + "uniform mat4 uTexMatrix;\n"
            + "uniform vec4 uBoxes[" + MAX_BOXES + "];\n"
            + "uniform int uCount;\n"
            + "uniform float uAll;\n"
            + "uniform vec2 uBlock;\n"
            + "uniform sampler2D uMask;\n"
            + "uniform float uUseMask;\n"
            + "varying vec2 vPos;\n"
            + "void main() {\n"
            + "  bool covered = uAll > 0.5;\n"
            + "  for (int i = 0; i < " + MAX_BOXES + "; i++) {\n"
            + "    if (i >= uCount) break;\n"
            + "    vec4 b = uBoxes[i];\n"
            + "    if (vPos.x >= b.x && vPos.x <= b.z && vPos.y >= b.y && vPos.y <= b.w) covered = true;\n"
            + "  }\n"
            + "  if (uUseMask > 0.5 && texture2D(uMask, vec2(vPos.x, 1.0 - vPos.y)).r > 0.5) covered = true;\n"
            + "  vec2 p = covered ? (floor(vPos / uBlock) + 0.5) * uBlock : vPos;\n"
            + "  gl_FragColor = texture2D(uTex, (uTexMatrix * vec4(p, 0.0, 1.0)).xy);\n"
            + "}\n";

    private final HandlerThread thread = new HandlerThread("ModestyGl");
    private final Handler gl;
    private final Surface output;
    private final long[] releaseNs = new long[TIMES], mediaUs = new long[TIMES];
    private final Object[] sources = new Object[TIMES];
    private Object lastSource;
    private int nextTime;
    private final float[] texMatrix = new float[16];
    private final float[] boxes = new float[4 * MAX_BOXES];
    private final Runnable redraw = this::drawSafely;
    private final java.util.function.Consumer<CensorRenderer> outputFailed;
    private volatile boolean closing;
    private volatile boolean failed;
    private final long[] outputTimestamps = new long[TIMES];
    private final FaceTimeline[] outputTimelines = new FaceTimeline[TIMES];
    private int nextOutput;
    private final byte[] mask = new byte[MASK_W * MASK_H];
    private final ByteBuffer maskPixels = ByteBuffer.allocateDirect(MASK_W * MASK_H);

    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface window = EGL14.EGL_NO_SURFACE;
    private SurfaceTexture input;
    private Surface inputSurface;
    private int program, texture, maskTexture;
    private int aPos, uTexMatrix, uBoxes, uCount, uAll, uBlock, uUseMask;
    private FloatBuffer quad;
    private long lastMediaUs = Long.MIN_VALUE;
    private boolean haveFrame;
    private long frames, covered;

    /** Connects to {@code output} as its producer; throws if that fails (e.g. a codec still holds it). */
    CensorRenderer(Surface output, java.util.function.Consumer<CensorRenderer> outputFailed) {
        this.output = output;
        this.outputFailed = outputFailed;
        thread.start();
        gl = new Handler(thread.getLooper());
        RuntimeException[] failure = new RuntimeException[1];
        CountDownLatch ready = new CountDownLatch(1);
        gl.post(() -> {
            try {
                setUp();
            } catch (RuntimeException | LinkageError e) {
                failure[0] = new IllegalStateException("Cannot initialize cover output", e);
            } finally {
                ready.countDown();
            }
        });
        if (!await(ready) || failure[0] != null) {
            release();
            throw new IllegalStateException("Cover output unavailable", failure[0]);
        }
    }

    boolean canRenderTo(Surface surface) { return !closing && !failed && output == surface; }

    boolean posted(long timestamp) {
        synchronized (outputTimestamps) {
            return !closing && !failed && posted(timestamp, outputTimestamps, outputTimelines,
                    ModestyFilter.currentTimeline());
        }
    }

    static boolean posted(long timestamp, long[] timestamps, FaceTimeline[] timelines, FaceTimeline current) {
        int index = frameIndex(timestamp, timestamps);
        return index >= 0 && (timelines[index] == null
                || (timelines[index] == current && current.permitsSamples()));
    }

    /** Where the player should render. */
    Surface inputSurface() { return inputSurface; }

    /** Playback thread, just before the frame is released to {@link #inputSurface()}. */
    @Override
    public void onVideoFrameAboutToBeRendered(long presentationTimeUs, long releaseTimeNs, Format format,
            @Nullable MediaFormat mediaFormat) {
        synchronized (releaseNs) {
            releaseNs[nextTime] = releaseTimeNs;
            mediaUs[nextTime] = presentationTimeUs;
            Object source = format.metadata == null ? null : format.metadata.getFirstEntryOfType(LocalVideoVersion.class);
            sources[nextTime] = source != null || format.metadata == null ? source
                    : format.metadata.getFirstEntryOfType(ModestyFilter.Stream.class);
            nextTime = (nextTime + 1) % TIMES;
        }
    }

    @Override
    public void onFrameAvailable(SurfaceTexture surfaceTexture) {
        if (closing || failed) return;
        try {
            input.updateTexImage();
            input.getTransformMatrix(texMatrix);
            lastMediaUs = mediaTimeFor(input.getTimestamp());
            FaceTimeline timeline = ModestyFilter.timelineFor(lastSource);
            if (timeline != null && lastMediaUs >= 0) timeline.decodedFrame(lastMediaUs);
            haveFrame = true;
            draw();
        } catch (RuntimeException | LinkageError e) {
            fail(e);
        }
    }

    void release() {
        if (closing) return;
        closing = true;
        CountDownLatch done = new CountDownLatch(1);
        if (!gl.post(() -> {
            try {
                dispose();
            } finally {
                thread.quitSafely();
                done.countDown();
            }
        })) return;
        await(done); // a replacement may connect to the same output
    }

    private static boolean await(CountDownLatch latch) {
        try {
            return latch.await(1, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void dispose() {
        gl.removeCallbacks(redraw);
        if (inputSurface != null) inputSurface.release();
        if (input != null) input.release();
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window);
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
            EGL14.eglTerminate(display);
        }
    }

    private void fail(Throwable error) {
        failed = true;
        gl.removeCallbacks(redraw);
        Log.e(TAG, "Cover output failed", error);
        outputFailed.accept(this);
    }

    private void drawSafely() {
        if (closing || failed) return;
        try {
            draw();
        } catch (RuntimeException | LinkageError e) {
            fail(e);
        }
    }

    /** The media time released with {@code timestampNs}, or MIN_VALUE if unknown (covered whole). */
    private long mediaTimeFor(long timestampNs) {
        synchronized (releaseNs) {
            int index = frameIndex(timestampNs, releaseNs);
            lastSource = index < 0 ? null : sources[index];
            if (index < 0) return Long.MIN_VALUE;
            sources[index] = null;
            releaseNs[index] = 0;
            return mediaUs[index];
        }
    }

    static int frameIndex(long timestampNs, long[] releases) {
        if (timestampNs <= 0) return -1;
        int found = -1;
        for (int i = 0; i < releases.length; i++) {
            if (releases[i] != timestampNs) continue;
            if (found >= 0) return -1;
            found = i;
        }
        return found;
    }

    private void draw() {
        gl.removeCallbacks(redraw);
        if (!haveFrame) return;
        FaceTimeline timeline = ModestyFilter.timelineFor(lastSource);
        float[] found = FaceTimeline.ALL;
        boolean all = true, useMask = false;
        if (timeline != null) synchronized (timeline) {
            found = lastMediaUs == Long.MIN_VALUE ? FaceTimeline.ALL : timeline.boxesAt(lastMediaUs);
            all = found == FaceTimeline.ALL || found.length / 4 > MAX_BOXES;
            useMask = !all && timeline.usesMask() && timeline.maskAt(lastMediaUs, mask, MASK_W, MASK_H);
            if (!timeline.permitsSamples()) all = true;
        }
        int count = all ? 0 : found.length / 4;
        for (int i = 0; i < count; i++) { // top-left origin to bottom-left: flip y
            boxes[4 * i] = found[4 * i];
            boxes[4 * i + 1] = 1 - found[4 * i + 3];
            boxes[4 * i + 2] = found[4 * i + 2];
            boxes[4 * i + 3] = 1 - found[4 * i + 1];
        }
        int[] size = new int[2];
        check(EGL14.eglQuerySurface(display, window, EGL14.EGL_WIDTH, size, 0)
                && EGL14.eglQuerySurface(display, window, EGL14.EGL_HEIGHT, size, 1)
                && size[0] > 0 && size[1] > 0, "query output size");
        float block = all ? 1f / 12 : 1f / 24; // block width as a fraction of the frame width
        GLES20.glViewport(0, 0, size[0], size[1]);
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture);
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0);
        GLES20.glUniform4fv(uBoxes, MAX_BOXES, boxes, 0);
        GLES20.glUniform1i(uCount, count);
        GLES20.glUniform1f(uAll, all ? 1f : 0f);
        GLES20.glUniform1f(uUseMask, !all && useMask ? 1f : 0f);
        if (!all && useMask) {
            maskPixels.clear();
            for (byte b : mask) maskPixels.put(b != 0 ? (byte) 255 : 0);
            maskPixels.position(0);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexture);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, MASK_W, MASK_H, 0,
                    GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, maskPixels);
        }
        GLES20.glUniform2f(uBlock, block, block * size[0] / Math.max(1, size[1]));
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        checkGl();
        long timestamp = System.nanoTime();
        check(android.opengl.EGLExt.eglPresentationTimeANDROID(display, window, timestamp), "output timestamp");
        synchronized (outputTimestamps) {
            outputTimestamps[nextOutput] = timestamp;
            outputTimelines[nextOutput] = all ? null : timeline;
            nextOutput = (nextOutput + 1) % TIMES;
        }
        check(EGL14.eglSwapBuffers(display, window), "eglSwapBuffers");
        frames++;
        if (all || count > 0 || useMask) covered++;
        if (frames % 150 == 0) {
            Log.i(TAG, "draw frames=" + frames + " covered=" + covered + " mediaUs=" + lastMediaUs
                    + " boxes=" + count + " mask=" + useMask + " all=" + all + " size=" + size[0] + "x" + size[1]);
        }
        // Even a clear paused frame can acquire a late face or a contradictory vote.
        gl.postDelayed(redraw, REDRAW_MS);
    }

    private void setUp() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        check(EGL14.eglInitialize(display, version, 0, version, 1), "eglInitialize");
        int[] attributes = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] found = new int[1];
        check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, found, 0) && found[0] > 0, "eglChooseConfig");
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        check(context != EGL14.EGL_NO_CONTEXT, "eglCreateContext");
        window = EGL14.eglCreateWindowSurface(display, configs[0], output, new int[] {EGL14.EGL_NONE}, 0);
        check(window != EGL14.EGL_NO_SURFACE, "eglCreateWindowSurface");
        check(EGL14.eglMakeCurrent(display, window, window, context), "eglMakeCurrent");

        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, VERTEX));
        GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT));
        GLES20.glLinkProgram(program);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        check(linked[0] != 0, "link: " + GLES20.glGetProgramInfoLog(program));
        aPos = GLES20.glGetAttribLocation(program, "aPos");
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix");
        uBoxes = GLES20.glGetUniformLocation(program, "uBoxes");
        uCount = GLES20.glGetUniformLocation(program, "uCount");
        uAll = GLES20.glGetUniformLocation(program, "uAll");
        uBlock = GLES20.glGetUniformLocation(program, "uBlock");
        uUseMask = GLES20.glGetUniformLocation(program, "uUseMask");
        GLES20.glUseProgram(program);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uTex"), 0);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uMask"), 1);
        float[] corners = {-1, -1, 1, -1, -1, 1, 1, 1};
        quad = ByteBuffer.allocateDirect(corners.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(corners).position(0);

        int[] textures = new int[2];
        GLES20.glGenTextures(2, textures, 0);
        texture = textures[0];
        maskTexture = textures[1];
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexture);
        for (int param : new int[] {GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER}) {
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, param, GLES20.GL_NEAREST);
        }
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, MASK_W, MASK_H, 0,
                GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, maskPixels);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        input = new SurfaceTexture(texture);
        input.setOnFrameAvailableListener(this, gl);
        inputSurface = new Surface(input);
        checkGl();
    }

    private static void checkGl() {
        int error = GLES20.glGetError();
        if (error != GLES20.GL_NO_ERROR) throw new IllegalStateException("Cover GL error: 0x" + Integer.toHexString(error));
    }

    private static int shader(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0);
        check(ok[0] != 0, "shader: " + GLES20.glGetShaderInfoLog(shader));
        return shader;
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new IllegalStateException(what + " failed: 0x" + Integer.toHexString(EGL14.eglGetError()));
    }
}
