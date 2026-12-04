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
 * InsightFace genderage (buffalo_s, non-commercial research licence) on one face: +1 male,
 * -1 female, 0 unreadable. Input [1,3,96,96] RGB 0..255: a square of 1.5x the face's long side,
 * centred on it, upright (the training crop). Output [female, male, age] logits.
 */
final class GenderVoter implements AutoCloseable {
    static final int SIDE = 96;
    /** Faces smaller than this (upright px, long side) aren't read: Naqi measured ~77% right below it. */
    static final int MIN_FACE_PX = 80;
    /**
     * Below this confidence the face is unreadable. Naqi uses 0.6; a short-haired woman read 0.68
     * male, so video takes 0.75 (up to 5 readings agree), a single picture 0.9.
     */
    static final float VIDEO_FLOOR = 0.75f, PICTURE_FLOOR = 0.9f;

    private final OrtEnvironment env = OrtEnvironment.getEnvironment();
    private final OrtSession session;
    private final String inputName;
    private final FloatBuffer input = ByteBuffer.allocateDirect(3 * SIDE * SIDE * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();

    GenderVoter(Context context) throws IOException, OrtException {
        try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(1);
            options.setInterOpNumThreads(1);
            session = env.createSession(ModestyFilter.model(context, "genderage.onnx"), options);
        }
        inputName = session.getInputNames().iterator().next();
    }

    /** The face {@code box[at..at+3]} (normalized) in an upright frame. */
    int vote(Frame frame, float[] box, int at) {
        return vote(frame, box, at, VIDEO_FLOOR);
    }

    int vote(Frame frame, float[] box, int at, float floor) {
        int w = frame.width(), h = frame.height();
        float half = Math.max((box[at + 2] - box[at]) * w, (box[at + 3] - box[at + 1]) * h) * 0.75f;
        if (half * 2 / 1.5f < MIN_FACE_PX) return 0;
        float x0 = (box[at] + box[at + 2]) / 2 * w - half, y0 = (box[at + 1] + box[at + 3]) / 2 * h - half;
        float step = 2 * half / SIDE;
        int plane = SIDE * SIDE;
        for (int oy = 0; oy < SIDE; oy++) {
            for (int ox = 0; ox < SIDE; ox++) {
                int rgb = frame.rgb((int) (x0 + (ox + 0.5f) * step), (int) (y0 + (oy + 0.5f) * step));
                int i = oy * SIDE + ox;
                input.put(i, (rgb >> 16) & 0xFF);         // R
                input.put(plane + i, (rgb >> 8) & 0xFF);  // G
                input.put(2 * plane + i, rgb & 0xFF);     // B
            }
        }
        input.rewind();
        try (OnnxTensor tensor = OnnxTensor.createTensor(env, input, new long[] {1, 3, SIDE, SIDE});
             OrtSession.Result r = session.run(Collections.singletonMap(inputName, tensor))) {
            float[] out = ((float[][]) r.get(0).getValue())[0];
            return decide(out[0], out[1], floor);
        } catch (OrtException e) {
            return 0; // one bad crop: unreadable, which covers
        }
    }

    /** Softmax over the two gender logits, as a vote. */
    static int decide(float female, float male, float floor) {
        float pMale = (float) (1 / (1 + Math.exp(female - male)));
        if (Math.max(pMale, 1 - pMale) < floor) return 0;
        return pMale >= 0.5f ? 1 : -1;
    }

    @Override
    public void close() throws OrtException {
        session.close();
    }
}
