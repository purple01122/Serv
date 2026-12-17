package dev.actorkit;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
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
    }

    /** Sprite names such as "minecraft:block/stone". */
    final List<String> sprites = new ArrayList<>();
    private final Map<String, Integer> spriteIndex = new HashMap<>();
    /** The area at the start of the recording. */
    final List<Quad> base = new ArrayList<>();
    final List<Event> events = new ArrayList<>();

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
        }
        return w;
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
