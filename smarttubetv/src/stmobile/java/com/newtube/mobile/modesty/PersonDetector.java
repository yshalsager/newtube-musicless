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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * People and their outlines: Ultralytics YOLO11n-seg (AGPL-3.0), exported to ONNX at 320x320.
 * Input RGB 0..1 with the frame scaled to 320 on its long side, top-left on a black canvas.
 * Outputs [1,116,2100] (cx, cy, w, h, 80 class scores, 32 mask coefficients per anchor) and
 * [1,32,80,80] mask prototypes; an outline is the sign of coefficients . prototypes.
 */
final class PersonDetector implements AutoCloseable {
    static final int SIDE = 320, ANCHORS = 2100, PROTO = 80, COEFFS = 32;
    /** Mask cells along a person's long side. */
    static final int GRID = 32;
    static final float SCORE = 0.25f, NMS_IOU = 0.7f;

    /** One person: box x1,y1,x2,y2 normalized to the upright frame, and its outline over the box. */
    static final class Person {
        final float[] box;
        /** Row-major {@code maskW x maskH} cells covering the box; true inside the person. */
        final boolean[] mask;
        final int maskW, maskH;

        Person(float[] box, boolean[] mask, int maskW, int maskH) {
            this.box = box;
            this.mask = mask;
            this.maskW = maskW;
            this.maskH = maskH;
        }
    }

    private final OrtEnvironment env = OrtEnvironment.getEnvironment();
    private final OrtSession session;
    private final FloatBuffer input = ByteBuffer.allocateDirect(3 * SIDE * SIDE * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();
    private int contentW, contentH;

    PersonDetector(Context context) throws IOException, OrtException {
        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        options.setIntraOpNumThreads(2); // the heaviest model here: ~33 ms a frame on one desktop core
        options.setInterOpNumThreads(1);
        session = env.createSession(ModestyFilter.model(context, "yolo11n-seg.onnx"), options);
    }

    List<Person> detect(Frame frame, boolean outline) throws OrtException {
        int size = YuNet.letterbox(frame, input, SIDE, false, contentW << 16 | contentH);
        contentW = size >>> 16;
        contentH = size & 0xFFFF;
        input.rewind();
        try (OnnxTensor tensor = OnnxTensor.createTensor(env, input, new long[] {1, 3, SIDE, SIDE});
             OrtSession.Result r = session.run(Collections.singletonMap(session.getInputNames().iterator().next(), tensor))) {
            return decode(floats(r, 0), outline ? floats(r, 1) : null, contentW, contentH);
        }
    }

    private static float[] floats(OrtSession.Result r, int i) {
        FloatBuffer b = ((OnnxTensor) r.get(i)).getFloatBuffer();
        float[] out = new float[b.remaining()];
        b.get(out);
        return out;
    }

    /** Person anchors that beat every other class, greedy NMS, then each one's outline. */
    static List<Person> decode(float[] out, float[] proto, int contentW, int contentH) {
        List<float[]> found = new ArrayList<>(); // score, x1, y1, x2, y2, anchor
        for (int a = 0; a < ANCHORS; a++) {
            float person = out[4 * ANCHORS + a];
            if (person <= SCORE) continue;
            boolean best = true;
            for (int c = 1; c < 80 && best; c++) best = person >= out[(4 + c) * ANCHORS + a];
            if (!best) continue;
            float cx = out[a], cy = out[ANCHORS + a], w = out[2 * ANCHORS + a], h = out[3 * ANCHORS + a];
            found.add(new float[] {person, cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2, a});
        }
        Collections.sort(found, (x, y) -> Float.compare(y[0], x[0]));
        List<Person> people = new ArrayList<>();
        List<float[]> kept = new ArrayList<>();
        for (float[] f : found) {
            boolean overlaps = false;
            for (float[] k : kept) overlaps |= YuNet.iou(f, k) > NMS_IOU;
            if (overlaps) continue;
            kept.add(f);
            // Not clipped to the frame, so the mask cells stay aligned with the box.
            float[] box = {f[1] / contentW, f[2] / contentH, f[3] / contentW, f[4] / contentH};
            if (proto == null) {
                people.add(new Person(box, null, 0, 0));
                continue;
            }
            float bw = f[3] - f[1], bh = f[4] - f[2], longSide = Math.max(bw, bh);
            int mw = Math.max(1, Math.round(GRID * bw / longSide)), mh = Math.max(1, Math.round(GRID * bh / longSide));
            boolean[] mask = new boolean[mw * mh];
            int a = (int) f[5];
            for (int my = 0; my < mh; my++) {
                int py = clamp((int) ((f[2] + (my + 0.5f) * bh / mh) * PROTO / SIDE));
                for (int mx = 0; mx < mw; mx++) {
                    int px = clamp((int) ((f[1] + (mx + 0.5f) * bw / mw) * PROTO / SIDE));
                    float logit = 0;
                    for (int k = 0; k < COEFFS; k++) {
                        logit += out[(84 + k) * ANCHORS + a] * proto[(k * PROTO + py) * PROTO + px];
                    }
                    mask[my * mw + mx] = logit > 0;
                }
            }
            people.add(new Person(box, mask, mw, mh));
        }
        return people;
    }

    private static int clamp(int p) { return Math.max(0, Math.min(PROTO - 1, p)); }

    @Override
    public void close() throws OrtException {
        session.close();
    }
}
