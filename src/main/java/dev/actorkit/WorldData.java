package dev.actorkit;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * The blocks of a take: how the chosen area looked when the recording started, and every change
 * (a block broken or placed) after that. Knows nothing about Minecraft, so it can be tested on its own.
 */
final class WorldData {

    /** One face of a block. Corners are x, y, z in world blocks followed by u, v (0..1 on the sprite). */
    static final class Quad {
        int bx, by, bz;
        /** Index into {@link #sprites}, or -1 for a plain colour. */
        int sprite = -1;
        /** Tint (for example the green of grass), 0xFFFFFF if none. */
        int rgb = 0xFFFFFF;
        final float[] v = new float[20];
    }

    /** At this game tick the block at (bx, by, bz) became something else; quads is empty for air. */
    static final class Event {
        int tick;
        int bx, by, bz;
        final List<Quad> quads = new ArrayList<>();
        /** Index into {@link #states} of the block that is there now (air too), or -1 in takes recorded by older versions. */
        int state = -1;
    }

    /** Sprite names such as "minecraft:block/stone". */
    final List<String> sprites = new ArrayList<>();
    private final Map<String, Integer> spriteIndex = new HashMap<>();
    /** The area at the start of the recording. */
    final List<Quad> base = new ArrayList<>();
    final List<Event> events = new ArrayList<>();

    /** Block states as text, such as "minecraft:oak_stairs[facing=north,half=bottom]"; used to put blocks back into a world. */
    final List<String> states = new ArrayList<>();
    private final Map<String, Integer> stateIndex = new HashMap<>();
    /** Every block of the area at the start of the recording (air is left out): {x, y, z, index into states}. */
    final List<int[]> baseBlocks = new ArrayList<>();

    int stateId(String state) {
        Integer i = stateIndex.get(state);
        if (i == null) {
            i = states.size();
            states.add(state);
            stateIndex.put(state, i);
        }
        return i;
    }

    /** True if the blocks themselves (not only their faces) were saved, so they can be placed in a world. */
    boolean hasBlockStates() {
        if (!baseBlocks.isEmpty()) {
            return true;
        }
        for (Event e : events) {
            if (e.state >= 0) {
                return true;
            }
        }
        return false;
    }

    int spriteId(String name) {
        Integer i = spriteIndex.get(name);
        if (i == null) {
            i = sprites.size();
            sprites.add(name);
            spriteIndex.put(name, i);
        }
        return i;
    }

    boolean isEmpty() {
        return base.isEmpty() && events.isEmpty();
    }

    // ---------------------------------------------------------------- file

    private static final int MAGIC = 0x414B5731; // "AKW1"
    /** After the faces and changes comes an extra part with the blocks themselves. Older files simply end before it. */
    private static final int MAGIC_BLOCKS = 0x414B5732; // "AKW2"

    void write(Path file) throws IOException {
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(
                new GZIPOutputStream(Files.newOutputStream(file)), 1 << 16))) {
            out.writeInt(MAGIC);
            out.writeInt(sprites.size());
            for (String s : sprites) {
                out.writeUTF(s);
            }
            out.writeInt(base.size());
            for (Quad q : base) {
                writeQuad(out, q);
            }
            out.writeInt(events.size());
            for (Event e : events) {
                out.writeInt(e.tick);
                out.writeInt(e.bx);
                out.writeInt(e.by);
                out.writeInt(e.bz);
                out.writeInt(e.quads.size());
                for (Quad q : e.quads) {
                    writeQuad(out, q);
                }
            }
            out.writeInt(MAGIC_BLOCKS);
            out.writeInt(states.size());
            for (String s : states) {
                out.writeUTF(s);
            }
            out.writeInt(baseBlocks.size());
            for (int[] b : baseBlocks) {
                out.writeInt(b[0]);
                out.writeInt(b[1]);
                out.writeInt(b[2]);
                out.writeInt(b[3]);
            }
            for (Event e : events) {
                out.writeInt(e.state);
            }
        }
    }

    static WorldData read(Path file) throws IOException {
        WorldData w = new WorldData();
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(
                new GZIPInputStream(Files.newInputStream(file)), 1 << 16))) {
            if (in.readInt() != MAGIC) {
                throw new IOException("not an ActorKit world file");
            }
            int ns = in.readInt();
            for (int i = 0; i < ns; i++) {
                w.spriteId(in.readUTF());
            }
            int nb = in.readInt();
            for (int i = 0; i < nb; i++) {
                w.base.add(readQuad(in));
            }
            int ne = in.readInt();
            for (int i = 0; i < ne; i++) {
                Event e = new Event();
                e.tick = in.readInt();
                e.bx = in.readInt();
                e.by = in.readInt();
                e.bz = in.readInt();
                int nq = in.readInt();
                for (int k = 0; k < nq; k++) {
                    e.quads.add(readQuad(in));
                }
                w.events.add(e);
            }
            try {
                if (in.readInt() == MAGIC_BLOCKS) {
                    int nst = in.readInt();
                    for (int i = 0; i < nst; i++) {
                        w.stateId(in.readUTF());
                    }
                    int nbb = in.readInt();
                    for (int i = 0; i < nbb; i++) {
                        w.baseBlocks.add(new int[]{in.readInt(), in.readInt(), in.readInt(), in.readInt()});
                    }
                    for (Event e : w.events) {
                        e.state = in.readInt();
                    }
                }
            } catch (EOFException oldFile) {
                // a file from an older version: faces only, no blocks
            }
        }
        return w;
    }

    // ---------------------------------------------------------------- doubled faces

    /**
     * Plants such as grass are made of two faces on the same spot, one for each side, and the second one is a mirror
     * picture. All materials are double-sided, so both would be drawn in the same place and flicker through each other.
     * This keeps only the first of such faces. Faces of different blocks, sprites or tints are never merged.
     */
    static List<Quad> withoutBackFaces(List<Quad> quads) {
        // The faces are looked at from the last to the first, so of two faces on the same place the LAST one stays.
        // That turns the face of a vine (and any thin plane) around by 180 degrees compared with keeping the first.
        Map<Long, List<Quad>> seen = new HashMap<>();
        List<Quad> result = new ArrayList<>(quads.size());
        for (int index = quads.size() - 1; index >= 0; index--) {
            Quad q = quads.get(index);
            long cell = ((long) q.bx * 73856093L) ^ ((long) q.by * 19349663L) ^ ((long) q.bz * 83492791L);
            List<Quad> sameCell = seen.computeIfAbsent(cell, k -> new ArrayList<>(2));
            boolean duplicate = false;
            for (Quad o : sameCell) {
                if (sameFace(o, q)) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) {
                sameCell.add(q);
                result.add(q);
            }
        }
        java.util.Collections.reverse(result);
        return result;
    }

    // ---------------------------------------------------------------- plants stand upright

    /**
     * Grass, flowers and similar plants are two vertical planes crossing at 45 degrees. Their picture must stand
     * upright (the v of the texture runs along the vertical edge, going up means v gets smaller). If a plane has its
     * picture turned, it is turned back here. Only these diagonal planes are touched, because other blocks have
     * pictures that are turned on purpose (a log lying on its side).
     */
    static List<Quad> uprightPlants(List<Quad> quads) {
        List<Quad> result = new ArrayList<>(quads.size());
        for (Quad q : quads) {
            result.add(uprightPlant(q));
        }
        return result;
    }

    private static Quad uprightPlant(Quad q) {
        float[] v = q.v;
        float ax = v[5] - v[0], ay = v[6] - v[1], az = v[7] - v[2];
        float bx = v[10] - v[0], by = v[11] - v[1], bz = v[12] - v[2];
        float nx = ay * bz - az * by;
        float ny = az * bx - ax * bz;
        float nz = ax * by - ay * bx;
        float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (len < 1e-9F) {
            return q;
        }
        nx = Math.abs(nx / len);
        ny = Math.abs(ny / len);
        nz = Math.abs(nz / len);
        if (ny > 0.2F || nx < 0.5F || nz < 0.5F) {
            return q; // not a vertical plane at 45 degrees
        }
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            float dx = Math.abs(v[j * 5] - v[i * 5]);
            float dy = v[j * 5 + 1] - v[i * 5 + 1];
            float dz = Math.abs(v[j * 5 + 2] - v[i * 5 + 2]);
            if (dx > 0.001F || dz > 0.001F || Math.abs(dy) < 0.001F) {
                continue;
            }
            float du = v[j * 5 + 3] - v[i * 5 + 3];
            float dv = v[j * 5 + 4] - v[i * 5 + 4];
            boolean swap = Math.abs(du) > Math.abs(dv);
            if (swap) {
                float t = du;
                du = dv;
                dv = t;
            }
            boolean flip = dy * dv > 0; // going up must make v smaller
            if (!swap && !flip) {
                return q;
            }
            Quad fixed = new Quad();
            fixed.bx = q.bx;
            fixed.by = q.by;
            fixed.bz = q.bz;
            fixed.sprite = q.sprite;
            fixed.rgb = q.rgb;
            System.arraycopy(v, 0, fixed.v, 0, v.length);
            for (int k = 0; k < 4; k++) {
                float u0 = v[k * 5 + 3];
                float v0 = v[k * 5 + 4];
                float nu = swap ? v0 : u0;
                float nv = swap ? u0 : v0;
                fixed.v[k * 5 + 3] = nu;
                fixed.v[k * 5 + 4] = flip ? 1F - nv : nv;
            }
            return fixed;
        }
        return q;
    }

    // ---------------------------------------------------------------- holes are real holes

    /**
     * Prisma 3D draws the transparent pixels of a picture as black instead of cutting them away (the same for the
     * material's alpha mode MASK and for pictures that really have an alpha channel). So a face of a see-through block
     * (vine, grate, leaves) is cut into rectangles that cover only the opaque pixels, and nothing is left to draw
     * in the holes. The rectangles of a row or column are merged, so a 16x16 vine face becomes a few dozen faces.
     * Faces that are not rectangles on the picture's pixel grid are kept as they are.
     *
     * argb/w/h: the picture; the first picture of a tall (animated) strip is the square at the top.
     * budget[0]: how many more faces may be made; when it is used up the faces stay uncut.
     */
    static List<Quad> cutOut(List<Quad> quads, int[] argb, int w, int h, int[] budget) {
        return cutOut(quads, argb, w, h, h > w ? w : h, budget); // a tall picture is a strip: the first picture is the square on top
    }

    /** frameH: the height of the part of the picture that the faces' v from 0 to 1 covers. */
    static List<Quad> cutOut(List<Quad> quads, int[] argb, int w, int h, int frameH, int[] budget) {
        List<Quad> result = new ArrayList<>(quads.size() * 8);
        int hf = frameH;
        for (Quad q : quads) {
            if (budget[0] <= 0) {
                result.add(q);
                continue;
            }
            List<Quad> pieces = cutOneFace(q, argb, w, h, hf);
            if (pieces == null) {
                result.add(q);
            } else {
                budget[0] -= pieces.size();
                result.addAll(pieces);
            }
        }
        return result;
    }

    /** Null if the face cannot be cut (the caller keeps it whole); an empty list if nothing of it is opaque. */
    private static List<Quad> cutOneFace(Quad q, int[] argb, int w, int h, int hf) {
        float[] v = q.v;
        float u0 = v[3] * w, v0 = v[4] * hf;
        float au = v[8] * w - u0, av = v[9] * hf - v0;     // from corner 0 to corner 1
        float bu = v[18] * w - u0, bv = v[19] * hf - v0;   // from corner 0 to corner 3
        final float eps = 1e-3F;
        boolean straight = Math.abs(av) < eps && Math.abs(bu) < eps && Math.abs(au) > eps && Math.abs(bv) > eps;
        boolean swapped = Math.abs(au) < eps && Math.abs(bv) < eps && Math.abs(av) > eps && Math.abs(bu) > eps;
        if (!straight && !swapped) {
            return null;
        }
        // the face has to be a parallelogram (corner 2 = corner 1 + corner 3 - corner 0)
        for (int k = 0; k < 3; k++) {
            float expect = v[5 + k] + v[15 + k] - v[k];
            if (Math.abs(v[10 + k] - expect) > 1e-3F) {
                return null;
            }
        }
        // the range of pixels the face covers, along the picture's columns (cu) and rows (cv)
        float uLo = Math.min(u0, u0 + au + bu), uHi = Math.max(u0, u0 + au + bu);
        float vLo = Math.min(v0, v0 + av + bv), vHi = Math.max(v0, v0 + av + bv);
        int iu0 = (int) Math.floor(uLo + 1e-4F), iu1 = (int) Math.ceil(uHi - 1e-4F);
        int iv0 = (int) Math.floor(vLo + 1e-4F), iv1 = (int) Math.ceil(vHi - 1e-4F);
        int nu = iu1 - iu0, nv = iv1 - iv0;
        if (nu <= 0 || nv <= 0 || nu * nv > 4096) {
            return null;
        }
        boolean[][] solid = new boolean[nv][nu];
        boolean[][] used = new boolean[nv][nu];
        boolean anySolid = false;
        boolean anyHole = false;
        for (int y = 0; y < nv; y++) {
            for (int x = 0; x < nu; x++) {
                int px = Math.min(w - 1, Math.max(0, iu0 + x));
                int py = Math.min(hf - 1, Math.max(0, iv0 + y));
                boolean s = (argb[py * w + px] >>> 24) >= 128;
                solid[y][x] = s;
                anySolid |= s;
                anyHole |= !s;
            }
        }
        if (!anyHole) {
            return null; // nothing to cut, keep the face whole
        }
        List<Quad> out = new ArrayList<>();
        if (!anySolid) {
            return out;
        }
        for (int y = 0; y < nv; y++) {
            for (int x = 0; x < nu; x++) {
                if (!solid[y][x] || used[y][x]) {
                    continue;
                }
                int rw = 1;
                while (x + rw < nu && solid[y][x + rw] && !used[y][x + rw]) {
                    rw++;
                }
                int rh = 1;
                boolean grow = true;
                while (grow && y + rh < nv) {
                    for (int k = 0; k < rw; k++) {
                        if (!solid[y + rh][x + k] || used[y + rh][x + k]) {
                            grow = false;
                            break;
                        }
                    }
                    if (grow) {
                        rh++;
                    }
                }
                for (int yy = y; yy < y + rh; yy++) {
                    for (int xx = x; xx < x + rw; xx++) {
                        used[yy][xx] = true;
                    }
                }
                // the pixel grid may reach past the face (UV of CPM cubes are often not whole numbers):
                // never let a piece stick out of the face it was cut from
                float ua = Math.max(iu0 + x, uLo), ub = Math.min(iu0 + x + rw, uHi);
                float va = Math.max(iv0 + y, vLo), vb = Math.min(iv0 + y + rh, vHi);
                if (ub - ua > 1e-3F && vb - va > 1e-3F) {
                    out.add(rectangle(q, w, hf, u0, v0, au, av, bu, bv, straight, ua, ub, va, vb));
                }
            }
        }
        return out;
    }

    /** The part of the face that shows the pixels ua..ub (columns) and va..vb (rows) of the picture. */
    private static Quad rectangle(Quad q, int w, int hf, float u0, float v0, float au, float av, float bu, float bv,
                                  boolean straight, float ua, float ub, float va, float vb) {
        float sA, sB, tA, tB;
        if (straight) {
            sA = (ua - u0) / au;
            sB = (ub - u0) / au;
            tA = (va - v0) / bv;
            tB = (vb - v0) / bv;
        } else {
            sA = (va - v0) / av;
            sB = (vb - v0) / av;
            tA = (ua - u0) / bu;
            tB = (ub - u0) / bu;
        }
        float sl = Math.min(sA, sB), sh = Math.max(sA, sB);
        float tl = Math.min(tA, tB), th = Math.max(tA, tB);
        float[][] st = {{sl, tl}, {sh, tl}, {sh, th}, {sl, th}};
        float[] v = q.v;
        Quad r = new Quad();
        r.bx = q.bx;
        r.by = q.by;
        r.bz = q.bz;
        r.sprite = q.sprite;
        r.rgb = q.rgb;
        float cu = (ua + ub) / 2F, cv = (va + vb) / 2F;
        for (int k = 0; k < 4; k++) {
            float s = st[k][0], t = st[k][1];
            for (int c = 0; c < 3; c++) {
                r.v[k * 5 + c] = v[c] + s * (v[5 + c] - v[c]) + t * (v[15 + c] - v[c]);
            }
            float uu = u0 + s * au + t * bu;
            float vv = v0 + s * av + t * bv;
            // a hair inside the rectangle, so rounding cannot pick up the pixel next to it
            uu += Math.signum(cu - uu) * 0.02F;
            vv += Math.signum(cv - vv) * 0.02F;
            r.v[k * 5 + 3] = uu / w;
            r.v[k * 5 + 4] = vv / hf;
        }
        return r;
    }

    // ---------------------------------------------------------------- see-through faces are lit from both sides

    /**
     * A flat face of a see-through block (vines, grates, leaves, plants) has only one normal, so a light on the
     * other side of it leaves it black: the editor lights a face only from the side its normal looks at, even when
     * the material is double-sided. So every face is written twice: the first copy looks one way, the second copy is
     * its mirror twin (reversed corners, so the normal looks the other way) and the two are moved apart by
     * halfGap blocks each, along their own normals. From any side the nearest copy is the one that looks at you,
     * and the gap keeps them from flickering through each other. The texture coordinates stay with the corners,
     * so the holes of both copies lie exactly on top of each other.
     */
    static List<Quad> twoSided(List<Quad> quads, float halfGap) {
        List<Quad> result = new ArrayList<>(quads.size() * 2);
        for (Quad q : quads) {
            float[] v = q.v;
            float ax = v[5] - v[0], ay = v[6] - v[1], az = v[7] - v[2];
            float bx = v[10] - v[0], by = v[11] - v[1], bz = v[12] - v[2];
            float nx = ay * bz - az * by;
            float ny = az * bx - ax * bz;
            float nz = ax * by - ay * bx;
            float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (len < 1e-9F) {
                result.add(q);
                continue;
            }
            nx = nx / len * halfGap;
            ny = ny / len * halfGap;
            nz = nz / len * halfGap;

            Quad front = new Quad();
            Quad back = new Quad();
            front.bx = back.bx = q.bx;
            front.by = back.by = q.by;
            front.bz = back.bz = q.bz;
            front.sprite = back.sprite = q.sprite;
            front.rgb = back.rgb = q.rgb;
            // corner order of the back copy: 0, 3, 2, 1 (turns the face around)
            int[] order = {0, 3, 2, 1};
            for (int k = 0; k < 4; k++) {
                int from = order[k];
                for (int c = 0; c < 5; c++) {
                    front.v[k * 5 + c] = v[k * 5 + c];
                    back.v[k * 5 + c] = v[from * 5 + c];
                }
                front.v[k * 5] += nx;
                front.v[k * 5 + 1] += ny;
                front.v[k * 5 + 2] += nz;
                back.v[k * 5] -= nx;
                back.v[k * 5 + 1] -= ny;
                back.v[k * 5 + 2] -= nz;
            }
            result.add(front);
            result.add(back);
        }
        return result;
    }

    private static boolean sameFace(Quad a, Quad b) {
        if (a.bx != b.bx || a.by != b.by || a.bz != b.bz || a.sprite != b.sprite || a.rgb != b.rgb) {
            return false;
        }
        boolean[] used = new boolean[4];
        for (int i = 0; i < 4; i++) {
            boolean found = false;
            for (int j = 0; j < 4; j++) {
                if (!used[j]
                        && Math.abs(a.v[i * 5] - b.v[j * 5]) < 0.001F
                        && Math.abs(a.v[i * 5 + 1] - b.v[j * 5 + 1]) < 0.001F
                        && Math.abs(a.v[i * 5 + 2] - b.v[j * 5 + 2]) < 0.001F) {
                    used[j] = true;
                    found = true;
                    break;
                }
            }
            if (!found) {
                return false;
            }
        }
        return true;
    }

    private static void writeQuad(DataOutputStream out, Quad q) throws IOException {
        out.writeInt(q.bx);
        out.writeInt(q.by);
        out.writeInt(q.bz);
        out.writeShort(q.sprite);
        out.writeInt(q.rgb);
        for (float f : q.v) {
            out.writeFloat(f);
        }
    }

    private static Quad readQuad(DataInputStream in) throws IOException {
        Quad q = new Quad();
        q.bx = in.readInt();
        q.by = in.readInt();
        q.bz = in.readInt();
        q.sprite = in.readShort();
        q.rgb = in.readInt();
        for (int i = 0; i < 20; i++) {
            q.v[i] = in.readFloat();
        }
        return q;
    }
}
