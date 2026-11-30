package com.newtube.mobile.modesty;

import android.content.Context;
import android.graphics.Rect;
import android.media.Image;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * YuNet (OpenCV Zoo, MIT) face detector on ONNX Runtime: a fixed [1,3,640,640] BGR 0..255 input
 * with the frame scaled to 640 on its long side, placed top-left on a black canvas.
 */
final class YuNet implements AutoCloseable {
    static final int SIDE = 640;
    static final float SCORE = 0.6f, NMS_IOU = 0.3f;
    private static final int[] STRIDES = {8, 16, 32};

    private final OrtEnvironment env = OrtEnvironment.getEnvironment();
    private final OrtSession session;
    private final FloatBuffer input = ByteBuffer.allocateDirect(3 * SIDE * SIDE * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();
    private int contentW, contentH;

    YuNet(Context context) throws IOException, OrtException {
        byte[] model;
        try (InputStream in = context.getAssets().open("modesty/yunet.onnx")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            model = out.toByteArray();
        }
        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        options.setIntraOpNumThreads(1); // ~12 ms a frame on one x86 core; leave cores to music removal
        options.setInterOpNumThreads(1);
        session = env.createSession(model, options);
    }

    /** Faces in a decoded YUV 4:2:0 frame, normalized to its crop rect, best first: x1,y1,x2,y2 each. */
    float[] detect(Image image) throws OrtException {
        fill(image);
        return run();
    }

    /** Faces in a canvas already filled by the caller (tests): {@code w x h} content at top-left. */
    float[] detect(float[] canvasNchw, int w, int h) throws OrtException {
        input.clear();
        input.put(canvasNchw);
        contentW = w;
        contentH = h;
        return run();
    }

    private float[] run() throws OrtException {
        input.rewind();
        try (OnnxTensor tensor = OnnxTensor.createTensor(env, input, new long[] {1, 3, SIDE, SIDE});
             OrtSession.Result r = session.run(Collections.singletonMap("input", tensor))) {
            float[][] cls = new float[3][], obj = new float[3][], box = new float[3][];
            for (int s = 0; s < 3; s++) {
                cls[s] = floats(r, "cls_" + STRIDES[s]);
                obj[s] = floats(r, "obj_" + STRIDES[s]);
                box[s] = floats(r, "bbox_" + STRIDES[s]);
            }
            return normalize(decode(cls, obj, box), contentW, contentH);
        }
    }

    private static float[] floats(OrtSession.Result r, String name) {
        FloatBuffer b = ((OnnxTensor) r.get(name).get()).getFloatBuffer();
        float[] out = new float[b.remaining()];
        b.get(out);
        return out;
    }

    /** Copies the frame, scaled to the canvas, as BGR 0..255 (BT.601), nearest neighbour. */
    private void fill(Image image) {
        Rect crop = image.getCropRect();
        int w = crop.width(), h = crop.height();
        float scale = (float) SIDE / Math.max(w, h);
        int newW = Math.round(w * scale), newH = Math.round(h * scale);
        if (newW != contentW || newH != contentH) {
            for (int i = 0; i < 3 * SIDE * SIDE; i++) input.put(i, 0f); // only the frame area changes per frame
        }
        contentW = newW;
        contentH = newH;
        Image.Plane[] p = image.getPlanes();
        ByteBuffer y = p[0].getBuffer(), u = p[1].getBuffer(), v = p[2].getBuffer();
        int yRow = p[0].getRowStride(), yPix = p[0].getPixelStride();
        int uvRow = p[1].getRowStride(), uvPix = p[1].getPixelStride();
        int plane = SIDE * SIDE;
        for (int cy = 0; cy < contentH; cy++) {
            int sy = crop.top + Math.min(h - 1, (int) (cy / scale));
            for (int cx = 0; cx < contentW; cx++) {
                int sx = crop.left + Math.min(w - 1, (int) (cx / scale));
                float yy = (y.get(sy * yRow + sx * yPix) & 0xFF);
                int c = (sy / 2) * uvRow + (sx / 2) * uvPix;
                float uu = (u.get(c) & 0xFF) - 128f, vv = (v.get(c) & 0xFF) - 128f;
                int at = cy * SIDE + cx;
                input.put(at, clamp(yy + 1.772f * uu));                       // B
                input.put(plane + at, clamp(yy - 0.344f * uu - 0.714f * vv)); // G
                input.put(2 * plane + at, clamp(yy + 1.402f * vv));           // R
            }
        }
    }

    private static float clamp(float x) { return x < 0 ? 0 : x > 255 ? 255 : x; }

    /** YuNet's anchor-free decode then greedy NMS; boxes in canvas pixels, best score first. */
    static List<float[]> decode(float[][] cls, float[][] obj, float[][] box) {
        List<float[]> found = new ArrayList<>(); // score, x1, y1, x2, y2
        for (int s = 0; s < STRIDES.length; s++) {
            int stride = STRIDES[s], cols = SIDE / stride;
            for (int i = 0; i < cls[s].length; i++) {
                float score = (float) Math.sqrt(clamp01(cls[s][i]) * clamp01(obj[s][i]));
                if (score < SCORE) continue;
                float cx = (i % cols + box[s][4 * i]) * stride, cy = (i / cols + box[s][4 * i + 1]) * stride;
                float w = (float) Math.exp(box[s][4 * i + 2]) * stride, h = (float) Math.exp(box[s][4 * i + 3]) * stride;
                found.add(new float[] {score, cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2});
            }
        }
        Collections.sort(found, (a, b) -> Float.compare(b[0], a[0]));
        List<float[]> kept = new ArrayList<>();
        for (float[] f : found) {
            boolean overlaps = false;
            for (float[] k : kept) overlaps |= iou(f, k) > NMS_IOU;
            if (!overlaps) kept.add(f);
        }
        return kept;
    }

    private static float clamp01(float x) { return x < 0 ? 0 : Math.min(x, 1); }

    static float iou(float[] a, float[] b) {
        float ix = Math.max(0, Math.min(a[3], b[3]) - Math.max(a[1], b[1]));
        float iy = Math.max(0, Math.min(a[4], b[4]) - Math.max(a[2], b[2]));
        float inter = ix * iy;
        float union = (a[3] - a[1]) * (a[4] - a[2]) + (b[3] - b[1]) * (b[4] - b[2]) - inter;
        return union > 0 ? inter / union : 0;
    }

    /** Canvas-pixel boxes to frame fractions (x1,y1,x2,y2 flat), clipped to the frame. */
    static float[] normalize(List<float[]> boxes, int contentW, int contentH) {
        float[] out = new float[boxes.size() * 4];
        for (int i = 0; i < boxes.size(); i++) {
            float[] b = boxes.get(i);
            out[4 * i] = Math.max(0, b[1] / contentW);
            out[4 * i + 1] = Math.max(0, b[2] / contentH);
            out[4 * i + 2] = Math.min(1, b[3] / contentW);
            out[4 * i + 3] = Math.min(1, b[4] / contentH);
        }
        return out;
    }

    @Override
    public void close() throws OrtException {
        session.close();
    }
}
