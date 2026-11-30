package com.newtube.mobile.modesty;

import android.content.Context;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Collections;

/**
 * Indecent scenes: GantMan's nsfw_model (MIT), MobileNetV2 140, int8 ONNX as Naqi ships it. Input
 * [1,3,224,224] RGB 0..1, the whole upright frame stretched; output probabilities for drawings,
 * hentai, neutral, porn, sexy. The firing rule and its thresholds are Naqi's (strictness 50).
 */
final class NsfwDetector implements AutoCloseable {
    static final int SIDE = 224, STRICTNESS = 50;
    // per class, in output order: threshold at strictness 0 and at 100, linear between
    private static final float[] T0 = {0.50f, 1.00f, 0.30f, 0.75f, 0.90f};
    private static final float[] T100 = {0.50f, 0.50f, 1.00f, 0.10f, 0.10f};
    private static final int[] INDECENT = {1, 3, 4}, SAFE = {0, 2};

    private final OrtEnvironment env = OrtEnvironment.getEnvironment();
    private final OrtSession session;
    private final FloatBuffer input = ByteBuffer.allocateDirect(3 * SIDE * SIDE * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();

    NsfwDetector(Context context) throws IOException, OrtException {
        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        options.setIntraOpNumThreads(1);
        options.setInterOpNumThreads(1);
        session = env.createSession(ModestyFilter.model(context, "nsfw_mnv2_140_int8.onnx"), options);
    }

    boolean fires(Frame frame) throws OrtException {
        int plane = SIDE * SIDE;
        for (int oy = 0; oy < SIDE; oy++) {
            int sy = oy * frame.height() / SIDE;
            for (int ox = 0; ox < SIDE; ox++) {
                int rgb = frame.rgb(ox * frame.width() / SIDE, sy);
                int i = oy * SIDE + ox;
                input.put(i, ((rgb >> 16) & 0xFF) / 255f);
                input.put(plane + i, ((rgb >> 8) & 0xFF) / 255f);
                input.put(2 * plane + i, (rgb & 0xFF) / 255f);
            }
        }
        input.rewind();
        try (OnnxTensor tensor = OnnxTensor.createTensor(env, input, new long[] {1, 3, SIDE, SIDE});
             OrtSession.Result r = session.run(Collections.singletonMap(session.getInputNames().iterator().next(), tensor))) {
            return fires(((float[][]) r.get(0).getValue())[0], STRICTNESS);
        }
    }

    /** An indecent class clears its threshold by more than any safe class clears its own. */
    static boolean fires(float[] p, int strictness) {
        float indecent = Float.NEGATIVE_INFINITY, safe = Float.NEGATIVE_INFINITY;
        for (int c : INDECENT) indecent = Math.max(indecent, p[c] - threshold(c, strictness));
        for (int c : SAFE) safe = Math.max(safe, p[c] - threshold(c, strictness));
        return indecent >= 0 && indecent > safe;
    }

    static float threshold(int c, int strictness) {
        return T0[c] + (T100[c] - T0[c]) * Math.max(0, Math.min(100, strictness)) / 100f;
    }

    @Override
    public void close() throws OrtException {
        session.close();
    }
}
