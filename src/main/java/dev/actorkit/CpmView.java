package dev.actorkit;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Puts the model of a recorded player together for the preview: every part of the model (the ordinary parts and the
 * cubes of a CPM model) sits inside its parent, and the pose of each part changes from frame to frame. This walks
 * the chain of parents for every face and returns the faces in the space of the whole model, the way the export
 * places them, so the preview shows exactly what was recorded, with the poses, gestures and animations of the take.
 * Knows nothing about Minecraft, so it can be tested on its own.
 */
final class CpmView {

    private final Map<String, List<float[]>> geometry;
    /** path -> pose per frame (already filled in: a frame without a pose keeps the last one) */
    private final Map<String, GlbExporter.PartPose[]> poses = new HashMap<>();
    private final int frames;
    private final int cubes;
    /** how many CPM parts change their pose during the take (0 = the take has no animation of the model) */
    private int moving;

    private CpmView(Map<String, List<float[]>> geometry, int frames, int cubes) {
        this.geometry = geometry;
        this.frames = frames;
        this.cubes = cubes;
    }

    /** Null if the actor has no CPM model in the take. */
    static CpmView of(GlbExporter.Actor a) {
        if (a == null || a.cpmTexturePng == null || a.frames.isEmpty()) {
            return null;
        }
        int cpmCubes = 0;
        for (String path : a.quads.keySet()) {
            if (path.startsWith("root/cpm")) {
                cpmCubes++;
            }
        }
        if (cpmCubes == 0) {
            return null;
        }
        CpmView v = new CpmView(a.quads, a.frames.size(), cpmCubes);

        // the pose of every part for every frame; a missing pose keeps the last one, the first one is taken from later frames
        Map<String, GlbExporter.PartPose> firstSeen = new HashMap<>();
        for (GlbExporter.Frame f : a.frames) {
            for (Map.Entry<String, GlbExporter.PartPose> e : f.parts.entrySet()) {
                firstSeen.putIfAbsent(e.getKey(), e.getValue());
            }
        }
        for (Map.Entry<String, GlbExporter.PartPose> e : firstSeen.entrySet()) {
            GlbExporter.PartPose[] arr = new GlbExporter.PartPose[a.frames.size()];
            GlbExporter.PartPose last = e.getValue();
            for (int i = 0; i < arr.length; i++) {
                GlbExporter.PartPose now = a.frames.get(i).parts.get(e.getKey());
                if (now != null) {
                    last = now;
                }
                arr[i] = last;
            }
            v.poses.put(e.getKey(), arr);
            if (e.getKey().startsWith("root/cpm") && !e.getKey().endsWith("/m") && changes(arr)) {
                v.moving++;
            }
        }
        return v;
    }

    private static boolean changes(GlbExporter.PartPose[] arr) {
        GlbExporter.PartPose a = arr[0];
        for (int i = 1; i < arr.length; i++) {
            GlbExporter.PartPose b = arr[i];
            if (b == a) {
                continue;
            }
            float d = Math.abs(a.px - b.px) + Math.abs(a.py - b.py) + Math.abs(a.pz - b.pz)
                    + Math.abs(a.sx - b.sx) + Math.abs(a.sy - b.sy) + Math.abs(a.sz - b.sz);
            if (a.quat != null && b.quat != null) {
                for (int k = 0; k < 4; k++) {
                    d += Math.abs(a.quat[k] - b.quat[k]);
                }
            } else {
                d += Math.abs(a.rx - b.rx) + Math.abs(a.ry - b.ry) + Math.abs(a.rz - b.rz);
            }
            if (d > 0.002F) {
                return true;
            }
        }
        return false;
    }

    /** How many parts of the CPM model change their pose during the take. */
    int moving() {
        return moving;
    }

    int frames() {
        return frames;
    }

    int cubes() {
        return cubes;
    }

    /** All faces of the model at the given frame, as 20 numbers each (x, y, z, u, v for four corners; pixels). */
    List<float[]> quadsAt(int frame) {
        int f = Math.max(0, Math.min(frames - 1, frame));
        Map<String, float[]> matrices = new HashMap<>();
        List<float[]> out = new ArrayList<>();
        for (Map.Entry<String, List<float[]>> e : geometry.entrySet()) {
            float[] m = matrix(e.getKey(), f, matrices);
            if (m == null) {
                continue;
            }
            for (float[] q : e.getValue()) {
                float[] r = new float[20];
                for (int k = 0; k < 4; k++) {
                    float x = q[k * 5], y = q[k * 5 + 1], z = q[k * 5 + 2];
                    r[k * 5] = m[0] * x + m[4] * y + m[8] * z + m[12];
                    r[k * 5 + 1] = m[1] * x + m[5] * y + m[9] * z + m[13];
                    r[k * 5 + 2] = m[2] * x + m[6] * y + m[10] * z + m[14];
                    r[k * 5 + 3] = q[k * 5 + 3];
                    r[k * 5 + 4] = q[k * 5 + 4];
                }
                out.add(r);
            }
        }
        return out;
    }

    /** The matrix (16 numbers, column after column) of a part in the space of the whole model; null if it is not drawn. */
    private float[] matrix(String path, int frame, Map<String, float[]> cache) {
        if (cache.containsKey(path)) {
            return cache.get(path);
        }
        int slash = path.lastIndexOf('/');
        float[] parent = null;
        boolean parentHidden = false;
        if (slash > 0) {
            parent = matrix(path.substring(0, slash), frame, cache);
            parentHidden = parent == null; // a part is only null when it (or one above it) is hidden
        }
        GlbExporter.PartPose[] arr = poses.get(path);
        float[] own = identity();
        boolean hidden = false;
        if (arr != null) {
            GlbExporter.PartPose p = arr[frame];
            float[] q = p.quat != null ? p.quat : euler(p.rx, p.ry, p.rz);
            own = compose(p.px, p.py, p.pz, q, p.sx, p.sy, p.sz);
            hidden = !p.visible || (p.sx == 0F && p.sy == 0F && p.sz == 0F);
        }
        float[] result;
        if (hidden || parentHidden) {
            result = null;
        } else {
            result = parent == null ? own : multiply(parent, own);
        }
        cache.put(path, result);
        return result;
    }

    // ------------------------------------------------------------------------------------------ maths

    private static float[] identity() {
        return new float[]{1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
    }

    /** Translation * rotation (quaternion x, y, z, w) * scale. */
    static float[] compose(float tx, float ty, float tz, float[] q, float sx, float sy, float sz) {
        float x = q[0], y = q[1], z = q[2], w = q[3];
        float n = (float) Math.sqrt(x * x + y * y + z * z + w * w);
        if (n > 0F) {
            x /= n;
            y /= n;
            z /= n;
            w /= n;
        }
        float xx = x * x, yy = y * y, zz = z * z, xy = x * y, xz = x * z, yz = y * z, wx = w * x, wy = w * y, wz = w * z;
        return new float[]{
                (1 - 2 * (yy + zz)) * sx, (2 * (xy + wz)) * sx, (2 * (xz - wy)) * sx, 0,
                (2 * (xy - wz)) * sy, (1 - 2 * (xx + zz)) * sy, (2 * (yz + wx)) * sy, 0,
                (2 * (xz + wy)) * sz, (2 * (yz - wx)) * sz, (1 - 2 * (xx + yy)) * sz, 0,
                tx, ty, tz, 1};
    }

    private static float[] multiply(float[] a, float[] b) {
        float[] r = new float[16];
        for (int c = 0; c < 4; c++) {
            for (int row = 0; row < 4; row++) {
                float s = 0F;
                for (int k = 0; k < 4; k++) {
                    s += a[k * 4 + row] * b[c * 4 + k];
                }
                r[c * 4 + row] = s;
            }
        }
        return r;
    }

    /** The turn of an ordinary model part: first around X, then Y, then Z (like the game's ModelPart). */
    private static float[] euler(float rx, float ry, float rz) {
        float[] qz = axis(0, 0, 1, rz), qy = axis(0, 1, 0, ry), qx = axis(1, 0, 0, rx);
        return mul(mul(qz, qy), qx);
    }

    private static float[] axis(float x, float y, float z, float angle) {
        float s = (float) Math.sin(angle / 2.0);
        return new float[]{x * s, y * s, z * s, (float) Math.cos(angle / 2.0)};
    }

    private static float[] mul(float[] a, float[] b) {
        return new float[]{
                a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1],
                a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0],
                a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3],
                a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2]};
    }
}
