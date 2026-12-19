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
        Map<Long, List<Quad>> seen = new HashMap<>();
        List<Quad> result = new ArrayList<>(quads.size());
        for (Quad q : quads) {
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
