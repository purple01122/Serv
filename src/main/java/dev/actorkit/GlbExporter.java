package dev.actorkit;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Writes recorded actors as one animated .glb file (glTF 2.0 binary).
 *
 * This class knows nothing about Minecraft, so it can be tested on its own.
 *
 * Every actor becomes a tree of nodes that copies the model: actor -> flip -> offset -> root -> head, body, ...
 * Every model part that has cubes gets a mesh. With a skin/texture PNG the mesh is textured, otherwise plain colours.
 * Position/rotation of every part is animated with keyframes, one per recorded game tick.
 *
 * The chain actor -> flip -> offset copies what the game does before it draws a living entity:
 *   rotate by (180 - bodyYaw) around Y, scale(-1,-1,1), scale(modelScale), translate(0,-1.501,0).
 * Scale(-1,-1,1) is the same thing as a 180 degree turn around Z, so no negative scale is needed.
 */
public final class GlbExporter {

    // ---------------------------------------------------------------- input data

    public static final class PartPose {
        public float px, py, pz;
        public float rx, ry, rz;
        public float sx = 1F, sy = 1F, sz = 1F;
        public boolean visible = true;
        /** Rotation as a quaternion x, y, z, w (parts of a CPM model); null = use rx, ry, rz. */
        public float[] quat;
    }

    public static final class Frame {
        public int tick;
        /** Time in seconds set by the mini editor; below zero = the tick decides. */
        public float time = -1F;
        public double x, y, z;
        public float bodyYaw;
        /** Used by the in-game playback: head turn, pitch, pose name, held item id, arm swing. */
        public float headYaw;
        public float pitch;
        public String pose = "STANDING";
        public String mainHand;
        public boolean swing;
        /**
         * The turn of the whole body as the game's renderer does it (lying down when swimming, gliding, sleeping...):
         * a quaternion x, y, z, w and the shift in blocks that comes with it. Null = the body just stands and turns by bodyYaw.
         */
        public float[] bodyTurn;
        public float[] bodyShift;
        /** part path ("root/head/hat") -> pose; parents come before children */
        public Map<String, PartPose> parts = new LinkedHashMap<>();

        /** The same pose once more (for a freeze frame). */
        Frame copy() {
            Frame c = new Frame();
            c.tick = tick;
            c.x = x;
            c.y = y;
            c.z = z;
            c.bodyYaw = bodyYaw;
            c.headYaw = headYaw;
            c.pitch = pitch;
            c.pose = pose;
            c.mainHand = mainHand;
            c.swing = swing;
            c.bodyTurn = bodyTurn;
            c.bodyShift = bodyShift;
            c.parts = new LinkedHashMap<>(parts);
            return c;
        }
    }

    public static final class Actor {
        public String name = "actor";
        public String type = "";
        public boolean player;
        public final List<Frame> frames = new ArrayList<>();
        /**
         * part path -> quads. A quad is 20 numbers: four corners, each as x, y, z (model pixels, 1/16 block)
         * followed by u, v (0..1 position on the texture). Corners go counter-clockwise seen from outside.
         */
        public final Map<String, List<float[]>> quads = new LinkedHashMap<>();
        /** Resource id of the texture of a mob (informational; the PNG itself is in texturePng). */
        public String textureId;
        /** PNG file of the skin or texture; null means plain colours. */
        public byte[] texturePng;
        /** The texture sheet of the CPM model of this player, saved in the take; null = no CPM model. */
        public byte[] cpmTexturePng;
        /** Where to get the skin of a player: AUTO, ELY, MOJANG or NONE. */
        public String skinSource = "AUTO";
        /** Nickname to take the skin from; empty means the name of the actor. */
        public String skinNick = "";
        /** Player arms: true = slim (3 pixels), false = wide (4 pixels), null = as they were recorded. */
        public Boolean slimArms = null;
        /** A model from a file: the quads of every part of the player (by Java name, in the space of the part), or null. */
        public Map<String, List<float[]>> customParts = null;
    }

    /** One axis-aligned box of the world (a block or a part of a block), in world coordinates. */
    public static final class StaticBox {
        public float x0, y0, z0, x1, y1, z1;
        public int rgb;
        /** Which faces are written, one bit per face in this order: +X, -X, +Y, -Y, +Z, -Z. */
        public int faceMask = 0x3F;
    }

    /** At most this many quads go into one mesh (4 vertices each, 16-bit indices). */
    private static final int MAX_QUADS_PER_MESH = 16000;

    // ---------------------------------------------------------------- constants

    private static final float TICKS_PER_SECOND = 20F;
    private static final float MODEL_OFFSET_Y = -1.501F;
    private static final float PLAYER_SCALE = 0.9375F;
    /** Second skin layers: they would hide the real parts when there are no textures, so they are skipped for now. */
    private static final Set<String> OVERLAY_PARTS =
            Set.of("hat", "jacket", "left_sleeve", "right_sleeve", "left_pants", "right_pants");
    private static final int[] PALETTE = {
            0xE57373, 0x64B5F6, 0x81C784, 0xFFD54F, 0xBA68C8, 0x4DB6AC, 0xFF8A65, 0xA1887F};

    private static final int[][] FACES = {
            // normal axis, normal sign, u axis, v axis   (u x v = normal)
            {0, 1, 1, 2},
            {0, -1, 2, 1},
            {1, 1, 2, 0},
            {1, -1, 0, 2},
            {2, 1, 0, 1},
            {2, -1, 1, 0},
    };

    // ---------------------------------------------------------------- public entry point

    /** Writes the file with animated actors only. Returns how many actors were exported. */
    public static int export(List<Actor> actors, Path file) throws IOException {
        return export(actors, new ArrayList<>(), file);
    }

    /** Writes the file with animated actors and static blocks. Returns how many actors were exported. */
    public static int export(List<Actor> actors, List<StaticBox> blocks, Path file) throws IOException {
        return export(actors, blocks, null, new HashMap<>(), file);
    }

    /**
     * Writes the file with animated actors, plain boxes and the blocks of a take (which may change over time).
     * spritePngs maps a sprite name ("minecraft:block/stone") to its PNG file; sprites without a PNG get a plain colour.
     */
    public static int export(List<Actor> actors, List<StaticBox> blocks, WorldData worldData,
                             Map<String, byte[]> spritePngs, Path file) throws IOException {
        GlbExporter g = new GlbExporter();
        g.sharp = sharpTextures;
        g.world = g.newNode("ActorKit");
        g.sceneRoots.add(0);

        // Put the middle of the scene at the origin, so it is not hundreds of blocks away in the editor.
        float[] origin = originOf(actors, blocks, worldData);
        g.world.t = new float[]{-origin[0], -origin[1], -origin[2]};

        if (!blocks.isEmpty()) {
            g.addBlocks(blocks);
        }
        boolean hasWorld = worldData != null && !worldData.isEmpty();
        if (hasWorld) {
            g.addWorld(worldData, spritePngs);
        }
        int count = 0;
        for (Actor a : actors) {
            if (!a.frames.isEmpty()) {
                g.addActor(a);
                count++;
            }
        }
        if (count == 0 && blocks.isEmpty() && !hasWorld) {
            throw new IOException("nothing to export");
        }
        Files.write(file, g.build());
        return count;
    }

    private static float[] originOf(List<Actor> actors, List<StaticBox> blocks, WorldData worldData) {
        float minX = Float.POSITIVE_INFINITY, minY = Float.POSITIVE_INFINITY, minZ = Float.POSITIVE_INFINITY;
        float maxX = Float.NEGATIVE_INFINITY, maxZ = Float.NEGATIVE_INFINITY;
        boolean any = false;
        for (StaticBox b : blocks) {
            minX = Math.min(minX, b.x0);
            minY = Math.min(minY, b.y0);
            minZ = Math.min(minZ, b.z0);
            maxX = Math.max(maxX, b.x1);
            maxZ = Math.max(maxZ, b.z1);
            any = true;
        }
        if (worldData != null) {
            for (WorldData.Quad q : worldData.base) {
                for (int k = 0; k < 4; k++) {
                    float x = q.v[k * 5];
                    float y = q.v[k * 5 + 1];
                    float z = q.v[k * 5 + 2];
                    minX = Math.min(minX, x);
                    minY = Math.min(minY, y);
                    minZ = Math.min(minZ, z);
                    maxX = Math.max(maxX, x);
                    maxZ = Math.max(maxZ, z);
                    any = true;
                }
            }
        }
        if (any) {
            return new float[]{(minX + maxX) / 2F, minY, (minZ + maxZ) / 2F};
        }
        for (Actor a : actors) {
            if (!a.frames.isEmpty()) {
                Frame f = a.frames.get(0);
                return new float[]{(float) f.x, (float) f.y, (float) f.z};
            }
        }
        return new float[]{0F, 0F, 0F};
    }

    // ---------------------------------------------------------------- builder state

    private static final class Node {
        String name;
        final List<Integer> children = new ArrayList<>();
        int mesh = -1;
        float[] t;
        float[] r;
        float[] s;
    }

    private final List<Node> nodes = new ArrayList<>();
    private Node world;
    private final List<Integer> sceneRoots = new ArrayList<>();
    private final List<String> meshes = new ArrayList<>();
    private final List<String> materials = new ArrayList<>();
    private final List<String> images = new ArrayList<>();
    private final List<String> textures = new ArrayList<>();
    private final List<String> texSamplers = new ArrayList<>();
    private final Map<Integer, Integer> materialByColor = new HashMap<>();
    private final List<String> accessors = new ArrayList<>();
    private final List<String> bufferViews = new ArrayList<>();
    private final List<String> channels = new ArrayList<>();
    private final List<String> samplers = new ArrayList<>();

    private byte[] bin = new byte[1 << 16];
    private int binSize = 0;

    /** Make the textures bigger without smoothing, so a viewer that smooths textures has nothing to blur. */
    public static volatile boolean sharpTextures = true;

    private boolean sharp = true;
    private final Map<String, Integer> textureByContent = new HashMap<>();
    private final Map<Long, Integer> materialByTexture = new HashMap<>();

    private GlbExporter() {
    }

    // ---------------------------------------------------------------- actors

    private void addActor(Actor a) {
        List<Frame> fr = a.frames;
        int n = fr.size();
        boolean animated = n > 1;

        // times
        float[] times = new float[n];
        for (int i = 0; i < n; i++) {
            times[i] = fr.get(i).time >= 0F ? fr.get(i).time : fr.get(i).tick / TICKS_PER_SECOND;
        }
        int timeAcc = animated ? addFloatAccessor(times, 1, "SCALAR", true, -1) : -1;

        // actor node: world position and yaw
        Node actor = newNode(a.player || a.type.isEmpty() ? a.name : a.name + " (" + a.type + ")");
        int actorIdx = nodes.size() - 1;
        world.children.add(actorIdx);

        float[] aT = new float[3 * n];
        float[] aR = new float[4 * n];
        for (int i = 0; i < n; i++) {
            Frame f = fr.get(i);
            aT[3 * i] = (float) f.x;
            aT[3 * i + 1] = (float) f.y;
            aT[3 * i + 2] = (float) f.z;
            float[] q;
            if (f.bodyTurn != null && f.bodyTurn.length >= 4) {
                q = f.bodyTurn.clone();
                if (f.bodyShift != null && f.bodyShift.length >= 3) {
                    aT[3 * i] += f.bodyShift[0];
                    aT[3 * i + 1] += f.bodyShift[1];
                    aT[3 * i + 2] += f.bodyShift[2];
                }
            } else {
                float angle = (float) Math.toRadians(180.0 - f.bodyYaw);
                q = quatAxis(0, 1, 0, angle);
            }
            System.arraycopy(q, 0, aR, 4 * i, 4);
        }
        fixQuatSigns(aR);
        applyTrack(actor, actorIdx, "translation", aT, 3, timeAcc, animated);
        applyTrack(actor, actorIdx, "rotation", aR, 4, timeAcc, animated);

        // flip + scale node, then offset node
        float scale = a.player ? PLAYER_SCALE : 1F;
        Node flip = newNode("model");
        int flipIdx = nodes.size() - 1;
        flip.r = new float[]{0F, 0F, 1F, 0F}; // 180 degrees around Z == scale(-1,-1,1)
        flip.s = new float[]{scale, scale, scale};
        actor.children.add(flipIdx);

        Node offset = newNode("offset");
        int offsetIdx = nodes.size() - 1;
        offset.t = new float[]{0F, MODEL_OFFSET_Y, 0F};
        flip.children.add(offsetIdx);

        // model parts from the first frame
        Frame first = fr.get(0);
        if (first.parts.isEmpty()) {
            addMarker(offset, a);
            return;
        }

        // parts that only appear in later frames (a CPM model that finished loading after the recording began)
        for (int i = 1; i < fr.size(); i++) {
            for (Map.Entry<String, PartPose> extra : fr.get(i).parts.entrySet()) {
                if (!first.parts.containsKey(extra.getKey())) {
                    first.parts.put(extra.getKey(), extra.getValue());
                }
            }
        }

        if (a.player && a.customParts != null) {
            applyCustomModel(a);
        } else if (a.player && a.slimArms != null) {
            applyArmWidth(a, first, a.slimArms);
        }

        Map<String, Integer> nodeByPath = new HashMap<>();
        // parts that are hidden during the whole take: they get no mesh at all
        java.util.Set<String> neverShown = new java.util.HashSet<>();
        int colorIndex = 0;
        boolean textured = a.texturePng != null;
        int texMat = textured ? texturedMaterial(a.texturePng) : -1;
        for (Map.Entry<String, PartPose> e : first.parts.entrySet()) {
            String path = e.getKey();
            String leaf = path.substring(path.lastIndexOf('/') + 1);
            PartPose p0 = e.getValue();

            Node node = newNode(leaf);
            int idx = nodes.size() - 1;
            nodeByPath.put(path, idx);

            int parent = offsetIdx;
            String up = path;
            while (true) {
                int slash = up.lastIndexOf('/');
                if (slash < 0) {
                    break;
                }
                up = up.substring(0, slash);
                Integer found = nodeByPath.get(up);
                if (found != null) {
                    parent = found;
                    break;
                }
            }
            nodes.get(parent).children.add(idx);

            // pose tracks
            float[] t = new float[3 * n];
            float[] r = new float[4 * n];
            float[] s = new float[3 * n];
            PartPose last = p0;
            for (int i = 0; i < n; i++) {
                PartPose p = fr.get(i).parts.get(path);
                if (p == null) {
                    p = last;
                }
                last = p;
                t[3 * i] = p.px / 16F;
                t[3 * i + 1] = p.py / 16F;
                t[3 * i + 2] = p.pz / 16F;
                float[] q = p.quat != null ? p.quat : eulerZYX(p.rx, p.ry, p.rz);
                System.arraycopy(q, 0, r, 4 * i, 4);
                s[3 * i] = p.sx;
                s[3 * i + 1] = p.sy;
                s[3 * i + 2] = p.sz;
            }
            fixQuatSigns(r);

            boolean hiddenAlways = true;
            for (int i = 0; i < n && hiddenAlways; i++) {
                hiddenAlways = s[3 * i] == 0F && s[3 * i + 1] == 0F && s[3 * i + 2] == 0F;
            }
            for (int cut = path.lastIndexOf('/'); cut > 0 && !hiddenAlways; cut = path.lastIndexOf('/', cut - 1)) {
                hiddenAlways = neverShown.contains(path.substring(0, cut));
            }
            if (hiddenAlways) {
                neverShown.add(path);
            }
            // some editors do not hide a part with scale exactly 0, so a hidden moment gets a tiny scale instead
            for (int i = 0; i < s.length; i++) {
                if (s[i] == 0F) {
                    s[i] = 0.0001F;
                }
            }
            applyTrack(node, idx, "translation", t, 3, timeAcc, animated);
            applyTrack(node, idx, "rotation", r, 4, timeAcc, animated);
            applyTrack(node, idx, "scale", s, 3, timeAcc, animated);

            // mesh
            List<float[]> quads = a.quads.get(path);
            boolean skipOverlay = !textured && OVERLAY_PARTS.contains(leaf);
            if (quads != null && !quads.isEmpty() && p0.visible && !skipOverlay && !hiddenAlways) {
                int mat = textured ? texMat : material(PALETTE[colorIndex++ % PALETTE.length]);
                if (textured) {
                    // a cube that CPM turns inside out (outlines, visor glow): the game draws only its far faces, but
                    // Prisma 3D draws both sides, so it would cover what is inside; such a cube is left out
                    if (path.startsWith("root/cpm") && insideOut(quads)) {
                        quads = new ArrayList<>();
                    }
                    quads = cutHoles(a.texturePng, quads);
                }
                // a part whose faces are all transparent has nothing to draw; a mesh with no vertices is an invalid
                // file (Prisma 3D then refuses to open the whole thing)
                if (!quads.isEmpty()) {
                    node.mesh = addQuadMesh(path, quads, mat, textured);
                }
            }
        }
    }

    /**
     * Replaces the faces of the player's parts with the ones of a model from a file. A part that the model does not
     * have is left out, so the result is exactly the model.
     */
    private static void applyCustomModel(Actor a) {
        for (Map.Entry<String, List<float[]>> e : new ArrayList<>(a.quads.entrySet())) {
            String path = e.getKey();
            String leaf = path.substring(path.lastIndexOf('/') + 1);
            if (ModelFile.isPart(leaf)) {
                a.quads.put(path, a.customParts.getOrDefault(leaf, new ArrayList<>()));
            }
        }
    }

    /** Makes the arms and sleeves of a player slim or wide if they were recorded in the other width. */
    private static void applyArmWidth(Actor a, Frame first, boolean slim) {
        for (String leaf : new String[]{"left_arm", "right_arm", "left_sleeve", "right_sleeve"}) {
            for (Map.Entry<String, List<float[]>> e : new ArrayList<>(a.quads.entrySet())) {
                String path = e.getKey();
                if (!path.equals(leaf) && !path.endsWith("/" + leaf)) {
                    continue;
                }
                List<float[]> quads = e.getValue();
                if (quads.isEmpty()) {
                    continue;
                }
                boolean sleeve = leaf.endsWith("sleeve");
                if (PlayerArms.isSlim(quads, sleeve) == slim) {
                    continue;
                }
                PartPose pose = first.parts.get(path);
                boolean outerIsMin = pose != null && pose.px != 0F ? pose.px < 0F : leaf.startsWith("right");
                a.quads.put(path, PlayerArms.convert(quads, slim, outerIsMin));
            }
        }
    }

    // ---------------------------------------------------------------- blocks of a take (textured, can change)

    private final Map<String, Integer> spriteTexture = new HashMap<>();
    private final Map<Long, Integer> spriteMaterial = new HashMap<>();
    /** Does the picture of a sprite have holes (pixels that are cut away)? Such faces are written for both sides. */
    private final Map<String, Boolean> spriteHasHoles = new HashMap<>();
    /** Decoded pictures of the see-through sprites, for cutting the holes out of the faces. */
    private final Map<String, PngTool.Image> spriteImage = new HashMap<>();
    /** How many faces the cutting of holes may still make in this file (every face is cut into several). */
    private final int[] cutBudget = {Integer.MAX_VALUE};
    /** Decoded pictures of actors (by content), null inside = could not be read or has no holes. */
    private final Map<String, PngTool.Image> actorHoleImage = new HashMap<>();
    /** Half of the gap between the two copies of a see-through face, in blocks (0.005 is under a tenth of a texture pixel). */
    private static final float TWO_SIDED_HALF_GAP = 0.005F;

    private static long cellKey(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFFL);
    }

    private void addWorld(WorldData w, Map<String, byte[]> pngs) {
        Node blocksNode = newNode("Блоки");
        int blocksIdx = nodes.size() - 1;
        world.children.add(blocksIdx);

        // blocks that change during the take get their own nodes, so they can disappear and appear
        Map<Long, List<WorldData.Event>> eventsByCell = new HashMap<>();
        for (WorldData.Event e : w.events) {
            eventsByCell.computeIfAbsent(cellKey(e.bx, e.by, e.bz), k -> new ArrayList<>()).add(e);
        }

        List<WorldData.Quad> stat = new ArrayList<>();
        Map<Long, List<WorldData.Quad>> baseOfChanging = new HashMap<>();
        for (WorldData.Quad q : w.base) {
            long k = cellKey(q.bx, q.by, q.bz);
            if (eventsByCell.containsKey(k)) {
                baseOfChanging.computeIfAbsent(k, x -> new ArrayList<>()).add(q);
            } else {
                stat.add(q);
            }
        }
        emitWorldQuads(blocksNode, w, stat, pngs, "blocks", -1, -1);

        // blocks that appear and disappear at the same moments share their objects
        Map<Long, List<WorldData.Quad>> byLife = new LinkedHashMap<>();
        for (Map.Entry<Long, List<WorldData.Event>> en : eventsByCell.entrySet()) {
            List<WorldData.Event> evs = new ArrayList<>(en.getValue());
            evs.sort((a, b) -> Integer.compare(a.tick, b.tick));
            // timeline of this block: [tick, quads]
            List<int[]> ticks = new ArrayList<>();
            List<List<WorldData.Quad>> states = new ArrayList<>();
            ticks.add(new int[]{0});
            states.add(baseOfChanging.getOrDefault(en.getKey(), new ArrayList<>()));
            for (WorldData.Event e : evs) {
                ticks.add(new int[]{e.tick});
                states.add(e.quads);
            }
            for (int i = 0; i < states.size(); i++) {
                if (states.get(i).isEmpty()) {
                    continue;
                }
                int start = ticks.get(i)[0];
                int end = i + 1 < states.size() ? ticks.get(i + 1)[0] : -1;
                if (end >= 0 && end <= start) {
                    continue; // a fast speed squeezed two changes into one moment
                }
                long life = ((long) start << 32) | (end & 0xFFFFFFFFL);
                byLife.computeIfAbsent(life, x -> new ArrayList<>()).addAll(states.get(i));
            }
        }
        for (Map.Entry<Long, List<WorldData.Quad>> life : byLife.entrySet()) {
            int start = (int) (life.getKey() >> 32);
            int end = (int) life.getKey().longValue();
            emitWorldQuads(blocksNode, w, life.getValue(), pngs, "block_" + (start == 0 ? "start" : "t" + start),
                    start, end);
        }
    }

    /**
     * Groups quads by sprite and tint, makes meshes of at most MAX_QUADS_PER_MESH quads and hangs them under parent.
     * With startTick >= 0 the meshes are only visible from startTick until endTick (-1 = forever).
     */
    private void emitWorldQuads(Node parent, WorldData w, List<WorldData.Quad> quads, Map<String, byte[]> pngs,
                                String prefix, int startTick, int endTick) {
        Map<Long, List<WorldData.Quad>> groups = new LinkedHashMap<>();
        // plants have a second, mirrored face on the same spot: drawn twice they flicker, so keep one
        for (WorldData.Quad q : WorldData.uprightPlants(WorldData.withoutBackFaces(quads))) {
            groups.computeIfAbsent(((long) (q.sprite + 1) << 32) | (q.rgb & 0xFFFFFFL), k -> new ArrayList<>()).add(q);
        }
        for (List<WorldData.Quad> group : groups.values()) {
            WorldData.Quad first = group.get(0);
            String sprite = first.sprite >= 0 && first.sprite < w.sprites.size() ? w.sprites.get(first.sprite) : null;
            byte[] png = sprite == null ? null : pngs.get(sprite);
            int mat;
            float vScale = 1F;
            if (png != null) {
                int texture = spriteTexture.computeIfAbsent(sprite, k -> textureFor(png));
                long mk = ((long) texture << 32) | (first.rgb & 0xFFFFFFL);
                Integer have = spriteMaterial.get(mk);
                if (have == null) {
                    have = texturedMaterial(texture, first.rgb);
                    spriteMaterial.put(mk, have);
                }
                mat = have;
                int[] size = pngSize(png);
                if (size[0] > 0 && size[1] > size[0]) {
                    vScale = (float) size[0] / size[1]; // an animated texture: only the first picture is used
                }
            } else {
                mat = material(first.rgb == 0xFFFFFF ? 0x9E9E9E : first.rgb);
            }

            // vines, grates, leaves...: a face with holes gets a twin that looks the other way, so it is lit from both sides
            List<WorldData.Quad> toWrite = group;
            if (png != null && hasHoles(sprite, png)) {
                PngTool.Image img = spriteImage.get(sprite);
                if (img != null) {
                    toWrite = WorldData.cutOut(toWrite, img.argb, img.w, img.h, cutBudget);
                }
                toWrite = WorldData.twoSided(toWrite, TWO_SIDED_HALF_GAP);
            }
            for (int from = 0; from < toWrite.size(); from += MAX_QUADS_PER_MESH) {
                List<WorldData.Quad> chunk = toWrite.subList(from, Math.min(toWrite.size(), from + MAX_QUADS_PER_MESH));
                int mesh = addWorldQuadMesh(prefix, chunk, mat, png != null, vScale);
                Node child = newNode(prefix);
                int childIdx = nodes.size() - 1;
                child.mesh = mesh;
                parent.children.add(childIdx);
                if (startTick >= 0) {
                    addVisibility(child, childIdx, startTick, endTick);
                }
            }
        }
    }

    /**
     * The faces of a part of a player or mob with the transparent pixels of its texture cut out (Prisma 3D draws them
     * black otherwise). Faces of a picture without holes are returned as they are.
     */
    private List<float[]> cutHoles(byte[] png, List<float[]> quads) {
        String key = contentKey(png);
        if (!actorHoleImage.containsKey(key)) {
            PngTool.Image img = PngTool.decode(png);
            boolean holes = false;
            if (img != null) {
                for (int p : img.argb) {
                    if ((p >>> 24) < 128) {
                        holes = true;
                        break;
                    }
                }
            }
            actorHoleImage.put(key, holes ? img : null);
        }
        PngTool.Image img = actorHoleImage.get(key);
        if (img == null) {
            return quads;
        }
        List<WorldData.Quad> faces = new ArrayList<>(quads.size());
        for (float[] f : quads) {
            WorldData.Quad q = new WorldData.Quad();
            System.arraycopy(f, 0, q.v, 0, 20);
            faces.add(q);
        }
        List<WorldData.Quad> cut = WorldData.cutOut(faces, img.argb, img.w, img.h, img.h, cutBudget);
        List<float[]> result = new ArrayList<>(cut.size());
        for (WorldData.Quad q : cut) {
            result.add(q.v);
        }
        return result;
    }

    /** True if some pixels of the picture are (nearly) fully transparent, i.e. the material cuts them away. */
    private boolean hasHoles(String sprite, byte[] png) {
        Boolean known = spriteHasHoles.get(sprite);
        if (known != null) {
            return known;
        }
        boolean holes = false;
        PngTool.Image img = PngTool.decode(png);
        if (img != null) {
            for (int p : img.argb) {
                if ((p >>> 24) < 128) { // the material cuts away alpha below 0.5
                    holes = true;
                    break;
                }
            }
            if (holes) {
                spriteImage.put(sprite, img);
            }
        }
        spriteHasHoles.put(sprite, holes);
        return holes;
    }

    private int addWorldQuadMesh(String name, List<WorldData.Quad> quads, int materialIndex, boolean withUv, float vScale) {
        List<float[]> list = new ArrayList<>(quads.size());
        for (WorldData.Quad q : quads) {
            float[] c = q.v.clone();
            for (int k = 0; k < 4; k++) {
                c[k * 5 + 4] *= vScale;
            }
            list.add(c);
        }
        // addQuadMesh divides positions by 16 (model pixels), so scale them up here
        for (float[] c : list) {
            for (int k = 0; k < 4; k++) {
                c[k * 5] *= 16F;
                c[k * 5 + 1] *= 16F;
                c[k * 5 + 2] *= 16F;
            }
        }
        return addQuadMesh(name, list, materialIndex, withUv);
    }

    /** A hidden block: almost no size and far under the scene (editors such as Prisma 3D do not hide by size alone). */
    private static final float HIDDEN_SCALE = 0.001F;
    private static final float HIDDEN_DEPTH = -2000F;

    /**
     * Makes a node appear at startTick and disappear at endTick (-1 = never). glTF cannot animate transparency, so a
     * hidden block is shrunk and moved far down; the jump takes one tick.
     */
    private void addVisibility(Node node, int nodeIdx, int startTick, int endTick) {
        if (startTick <= 0 && endTick < 0) {
            return; // always visible
        }
        // keys on whole ticks, like the tracks of the actors: hidden one tick before, shown on the tick itself
        List<Float> times = new ArrayList<>();
        List<Boolean> shown = new ArrayList<>();
        times.add(0F);
        shown.add(startTick <= 0);
        if (startTick > 0) {
            if (startTick > 1) {
                times.add((startTick - 1) / TICKS_PER_SECOND);
                shown.add(false);
            }
            times.add(startTick / TICKS_PER_SECOND);
            shown.add(true);
        }
        if (endTick >= 0) {
            float before = (endTick - 1) / TICKS_PER_SECOND;
            if (before > times.get(times.size() - 1)) {
                times.add(before);
                shown.add(true);
            }
            times.add(endTick / TICKS_PER_SECOND);
            shown.add(false);
        }
        float[] t = new float[times.size()];
        float[] size = new float[times.size() * 3];
        float[] move = new float[times.size() * 3];
        for (int i = 0; i < t.length; i++) {
            t[i] = times.get(i);
            float k = shown.get(i) ? 1F : HIDDEN_SCALE;
            size[i * 3] = k;
            size[i * 3 + 1] = k;
            size[i * 3 + 2] = k;
            move[i * 3 + 1] = shown.get(i) ? 0F : HIDDEN_DEPTH;
        }
        // the node starts as its first key says (as for actors): the file looks right before it is played too
        if (!shown.get(0)) {
            node.s = new float[]{HIDDEN_SCALE, HIDDEN_SCALE, HIDDEN_SCALE};
            node.t = new float[]{0F, HIDDEN_DEPTH, 0F};
        }
        int in = addFloatAccessor(t, 1, "SCALAR", true, -1);
        addChannel(nodeIdx, "scale", in, addFloatAccessor(size, 3, "VEC3", false, -1));
        addChannel(nodeIdx, "translation", in, addFloatAccessor(move, 3, "VEC3", false, -1));
    }

    private void addChannel(int nodeIdx, String path, int in, int out) {
        int sampler = samplers.size();
        samplers.add("{\"input\":" + in + ",\"output\":" + out + ",\"interpolation\":\"LINEAR\"}");
        channels.add("{\"sampler\":" + sampler + ",\"target\":{\"node\":" + nodeIdx + ",\"path\":\"" + path + "\"}}");
    }

    /** Width and height of a PNG from its header, or {0, 0}. */
    static int[] pngSize(byte[] b) {
        if (b == null || b.length < 24) {
            return new int[]{0, 0};
        }
        int w = ((b[16] & 0xFF) << 24) | ((b[17] & 0xFF) << 16) | ((b[18] & 0xFF) << 8) | (b[19] & 0xFF);
        int h = ((b[20] & 0xFF) << 24) | ((b[21] & 0xFF) << 16) | ((b[22] & 0xFF) << 8) | (b[23] & 0xFF);
        return new int[]{w, h};
    }

    // ---------------------------------------------------------------- blocks

    /** Static world blocks: one mesh per colour, split so that each mesh stays small. */
    private void addBlocks(List<StaticBox> boxes) {
        Node blocksNode = newNode("Блоки");
        int blocksIdx = nodes.size() - 1;
        world.children.add(blocksIdx);

        Map<Integer, List<StaticBox>> byColor = new LinkedHashMap<>();
        for (StaticBox b : boxes) {
            byColor.computeIfAbsent(b.rgb, k -> new ArrayList<>()).add(b);
        }

        for (Map.Entry<Integer, List<StaticBox>> e : byColor.entrySet()) {
            List<StaticBox> list = e.getValue();
            int from = 0;
            int part = 0;
            while (from < list.size()) {
                int quads = 0;
                int to = from;
                while (to < list.size()) {
                    int q = Integer.bitCount(list.get(to).faceMask & 0x3F);
                    if (quads + q > MAX_QUADS_PER_MESH && to > from) {
                        break;
                    }
                    quads += q;
                    to++;
                }
                if (quads > 0) {
                    String name = String.format("blocks_%06X_%d", e.getKey() & 0xFFFFFF, part);
                    int mesh = addStaticMesh(name, list.subList(from, to), quads, e.getKey());
                    Node child = newNode(name);
                    child.mesh = mesh;
                    blocksNode.children.add(nodes.size() - 1);
                }
                part++;
                from = to;
            }
        }
    }

    private int addStaticMesh(String name, List<StaticBox> boxes, int quads, int rgb) {
        float[] pos = new float[quads * 4 * 3];
        float[] nor = new float[quads * 4 * 3];
        short[] idx = new short[quads * 6];
        int pi = 0;
        int ii = 0;
        int vertex = 0;

        for (StaticBox b : boxes) {
            float[] min = {Math.min(b.x0, b.x1), Math.min(b.y0, b.y1), Math.min(b.z0, b.z1)};
            float[] max = {Math.max(b.x0, b.x1), Math.max(b.y0, b.y1), Math.max(b.z0, b.z1)};
            for (int fi = 0; fi < FACES.length; fi++) {
                if ((b.faceMask & (1 << fi)) == 0) {
                    continue;
                }
                int[] face = FACES[fi];
                int na = face[0];
                int ua = face[2];
                int va = face[3];
                float[] c = {min[0], min[1], min[2]};
                c[na] = face[1] > 0 ? max[na] : min[na];
                float su = max[ua] - min[ua];
                float sv = max[va] - min[va];

                float[][] corner = new float[4][];
                corner[0] = c.clone();
                corner[1] = c.clone();
                corner[1][ua] += su;
                corner[2] = c.clone();
                corner[2][ua] += su;
                corner[2][va] += sv;
                corner[3] = c.clone();
                corner[3][va] += sv;

                for (int k = 0; k < 4; k++) {
                    pos[pi] = corner[k][0];
                    pos[pi + 1] = corner[k][1];
                    pos[pi + 2] = corner[k][2];
                    nor[pi + na] = face[1];
                    pi += 3;
                }
                idx[ii++] = (short) vertex;
                idx[ii++] = (short) (vertex + 1);
                idx[ii++] = (short) (vertex + 2);
                idx[ii++] = (short) vertex;
                idx[ii++] = (short) (vertex + 2);
                idx[ii++] = (short) (vertex + 3);
                vertex += 4;
            }
        }

        int posAcc = addFloatAccessor(pos, 3, "VEC3", true, 34962);
        int norAcc = addFloatAccessor(nor, 3, "VEC3", false, 34962);
        int idxAcc = addIndexAccessor(idx);
        int mat = material(rgb & 0xFFFFFF);

        int meshIdx = meshes.size();
        meshes.add("{\"name\":" + str(name) + ",\"primitives\":[{\"attributes\":{\"POSITION\":" + posAcc
                + ",\"NORMAL\":" + norAcc + "},\"indices\":" + idxAcc + ",\"material\":" + mat + "}]}");
        return meshIdx;
    }

    /** Actors without a standard model get a small cube so they are still visible. */
    private void addMarker(Node parent, Actor a) {
        Node marker = newNode("marker");
        int idx = nodes.size() - 1;
        parent.children.add(idx);
        List<float[]> quads = quadsFromBox(new float[]{-4F, 8F, -4F, 4F, 24F, 4F});
        marker.mesh = addQuadMesh("marker", quads, material(PALETTE[0]), false);
    }

    /** Six outward-facing quads (no texture coordinates) for a box {minX, minY, minZ, maxX, maxY, maxZ}. */
    public static List<float[]> quadsFromBox(float[] b) {
        float[] min = {Math.min(b[0], b[3]), Math.min(b[1], b[4]), Math.min(b[2], b[5])};
        float[] max = {Math.max(b[0], b[3]), Math.max(b[1], b[4]), Math.max(b[2], b[5])};
        List<float[]> out = new ArrayList<>();
        for (int[] face : FACES) {
            int na = face[0];
            int ua = face[2];
            int va = face[3];
            float[] c = {min[0], min[1], min[2]};
            c[na] = face[1] > 0 ? max[na] : min[na];
            float su = max[ua] - min[ua];
            float sv = max[va] - min[va];
            float[][] corner = new float[4][];
            corner[0] = c.clone();
            corner[1] = c.clone();
            corner[1][ua] += su;
            corner[2] = c.clone();
            corner[2][ua] += su;
            corner[2][va] += sv;
            corner[3] = c.clone();
            corner[3][va] += sv;
            float[] q = new float[20];
            for (int k = 0; k < 4; k++) {
                q[k * 5] = corner[k][0];
                q[k * 5 + 1] = corner[k][1];
                q[k * 5 + 2] = corner[k][2];
            }
            out.add(q);
        }
        return out;
    }

    private Node newNode(String name) {
        Node n = new Node();
        n.name = name;
        nodes.add(n);
        return n;
    }

    // ---------------------------------------------------------------- animation tracks

    /** Static value if nothing changes, otherwise an animation channel. */
    private void applyTrack(Node node, int nodeIdx, String path, float[] values, int comps, int timeAcc, boolean animated) {
        int n = values.length / comps;
        boolean changes = false;
        if (animated) {
            for (int i = 1; i < n && !changes; i++) {
                for (int c = 0; c < comps; c++) {
                    if (Math.abs(values[i * comps + c] - values[c]) > 1e-5F) {
                        changes = true;
                        break;
                    }
                }
            }
        }

        float[] first = new float[comps];
        System.arraycopy(values, 0, first, 0, comps);
        boolean isDefault;
        switch (path) {
            case "translation" -> {
                isDefault = first[0] == 0F && first[1] == 0F && first[2] == 0F;
                if (!isDefault) {
                    node.t = first;
                }
            }
            case "rotation" -> {
                isDefault = first[0] == 0F && first[1] == 0F && first[2] == 0F && first[3] == 1F;
                if (!isDefault) {
                    node.r = first;
                }
            }
            default -> {
                isDefault = first[0] == 1F && first[1] == 1F && first[2] == 1F;
                if (!isDefault) {
                    node.s = first;
                }
            }
        }

        if (changes) {
            int out = addFloatAccessor(values, comps, comps == 4 ? "VEC4" : "VEC3", false, -1);
            int sampler = samplers.size();
            samplers.add("{\"input\":" + timeAcc + ",\"output\":" + out + ",\"interpolation\":\"LINEAR\"}");
            channels.add("{\"sampler\":" + sampler + ",\"target\":{\"node\":" + nodeIdx + ",\"path\":\"" + path + "\"}}");
        }
    }

    // ---------------------------------------------------------------- meshes

    /** One mesh for all quads of a part. Positions are converted from model pixels to blocks. */
    private int addQuadMesh(String name, List<float[]> quads, int materialIndex, boolean withUv) {
        int nq = quads.size();
        float[] pos = new float[nq * 12];
        float[] nor = new float[nq * 12];
        float[] uv = new float[nq * 8];
        short[] idx = new short[nq * 6];

        for (int qi = 0; qi < nq; qi++) {
            float[] q = quads.get(qi);
            for (int k = 0; k < 4; k++) {
                pos[qi * 12 + k * 3] = q[k * 5] / 16F;
                pos[qi * 12 + k * 3 + 1] = q[k * 5 + 1] / 16F;
                pos[qi * 12 + k * 3 + 2] = q[k * 5 + 2] / 16F;
                uv[qi * 8 + k * 2] = q[k * 5 + 3];
                uv[qi * 8 + k * 2 + 1] = q[k * 5 + 4];
            }
            // face normal from the first three corners
            float ax = q[5] - q[0], ay = q[6] - q[1], az = q[7] - q[2];
            float bx = q[10] - q[0], by = q[11] - q[1], bz = q[12] - q[2];
            float nx = ay * bz - az * by;
            float ny = az * bx - ax * bz;
            float nz = ax * by - ay * bx;
            float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (len < 1e-9F) {
                nx = 0F;
                ny = 1F;
                nz = 0F;
            } else {
                nx /= len;
                ny /= len;
                nz /= len;
            }
            for (int k = 0; k < 4; k++) {
                nor[qi * 12 + k * 3] = nx;
                nor[qi * 12 + k * 3 + 1] = ny;
                nor[qi * 12 + k * 3 + 2] = nz;
            }
            int v = qi * 4;
            idx[qi * 6] = (short) v;
            idx[qi * 6 + 1] = (short) (v + 1);
            idx[qi * 6 + 2] = (short) (v + 2);
            idx[qi * 6 + 3] = (short) v;
            idx[qi * 6 + 4] = (short) (v + 2);
            idx[qi * 6 + 5] = (short) (v + 3);
        }

        int posAcc = addFloatAccessor(pos, 3, "VEC3", true, 34962);
        int norAcc = addFloatAccessor(nor, 3, "VEC3", false, 34962);
        int uvAcc = withUv ? addFloatAccessor(uv, 2, "VEC2", false, 34962) : -1;
        int idxAcc = addIndexAccessor(idx);

        int meshIdx = meshes.size();
        meshes.add("{\"name\":" + str(name) + ",\"primitives\":[{\"attributes\":{\"POSITION\":" + posAcc
                + ",\"NORMAL\":" + norAcc + (withUv ? ",\"TEXCOORD_0\":" + uvAcc : "")
                + "},\"indices\":" + idxAcc + ",\"material\":" + materialIndex + "}]}");
        return meshIdx;
    }

    /** Adds the PNG as an image and a texture (pixel-sharp) and returns the texture index. */
    /** True if the faces of a closed box look inward (its volume, counted by the face directions, is negative). */
    private static boolean insideOut(List<float[]> quads) {
        if (quads.size() < 6) {
            return false;
        }
        float cx = 0F, cy = 0F, cz = 0F;
        for (float[] q : quads) {
            for (int k = 0; k < 4; k++) {
                cx += q[k * 5];
                cy += q[k * 5 + 1];
                cz += q[k * 5 + 2];
            }
        }
        float n = quads.size() * 4F;
        cx /= n;
        cy /= n;
        cz /= n;
        double volume = 0;
        for (float[] q : quads) {
            float ax = q[5] - q[0], ay = q[6] - q[1], az = q[7] - q[2];
            float bx = q[10] - q[0], by = q[11] - q[1], bz = q[12] - q[2];
            volume += (ay * bz - az * by) * (q[0] - cx) + (az * bx - ax * bz) * (q[1] - cy)
                    + (ax * by - ay * bx) * (q[2] - cz);
        }
        return volume < -1e-3;
    }

    private int textureFor(byte[] original) {
        return textureFor(original, "");
    }

    private int textureFor(byte[] original, String copy) {
        // the same picture (for example the skin of ten zombies) is stored once
        String key = contentKey(original) + copy;
        Integer known = textureByContent.get(key);
        if (known != null) {
            return known;
        }
        byte[] png = PngTool.optimize(original, sharp);
        if (texSamplers.isEmpty()) {
            texSamplers.add("{\"magFilter\":9728,\"minFilter\":9728,\"wrapS\":10497,\"wrapT\":10497}");
        }
        align4();
        int offset = binSize;
        ensure(png.length);
        System.arraycopy(png, 0, bin, binSize, png.length);
        binSize += png.length;
        int view = addView(offset, png.length, -1);

        int image = images.size();
        images.add("{\"bufferView\":" + view + ",\"mimeType\":\"image/png\"}");
        int texture = textures.size();
        textures.add("{\"sampler\":0,\"source\":" + image + "}");
        textureByContent.put(key, texture);
        return texture;
    }

    private static String contentKey(byte[] data) {
        try {
            StringBuilder sb = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(data)) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            return data.length + ":" + java.util.Arrays.hashCode(data);
        }
    }

    /** A material that shows the PNG; transparent pixels stay transparent. rgb tints the picture (0xFFFFFF = no tint). */
    private int texturedMaterial(byte[] png) {
        return texturedMaterial(textureFor(png), 0xFFFFFF);
    }

    private int texturedMaterial(int texture, int rgb) {
        long materialKey = ((long) texture << 32) | (rgb & 0xFFFFFFL);
        Integer cached = materialByTexture.get(materialKey);
        if (cached != null) {
            return cached;
        }
        int idx = materials.size();
        materialByTexture.put(materialKey, idx);
        String factor = rgb == 0xFFFFFF ? "" : ",\"baseColorFactor\":[" + num(((rgb >> 16) & 0xFF) / 255F) + ","
                + num(((rgb >> 8) & 0xFF) / 255F) + "," + num((rgb & 0xFF) / 255F) + ",1]";
        materials.add("{\"name\":\"tex" + idx + "\",\"pbrMetallicRoughness\":{\"baseColorTexture\":{\"index\":"
                + texture + "}" + factor + ",\"metallicFactor\":0,\"roughnessFactor\":1},\"alphaMode\":\"MASK\",\"alphaCutoff\":0.5,\"doubleSided\":true}");
        return idx;
    }

    private int material(int rgb) {
        Integer have = materialByColor.get(rgb);
        if (have != null) {
            return have;
        }
        float r = ((rgb >> 16) & 0xFF) / 255F;
        float g = ((rgb >> 8) & 0xFF) / 255F;
        float b = (rgb & 0xFF) / 255F;
        int idx = materials.size();
        materials.add("{\"name\":\"color" + idx + "\",\"pbrMetallicRoughness\":{\"baseColorFactor\":["
                + num(r) + "," + num(g) + "," + num(b) + ",1],\"metallicFactor\":0,\"roughnessFactor\":1},\"doubleSided\":true}");
        materialByColor.put(rgb, idx);
        return idx;
    }

    // ---------------------------------------------------------------- binary buffer

    private void ensure(int extra) {
        if (binSize + extra > bin.length) {
            byte[] bigger = new byte[Math.max(bin.length * 2, binSize + extra)];
            System.arraycopy(bin, 0, bigger, 0, binSize);
            bin = bigger;
        }
    }

    private void align4() {
        while ((binSize & 3) != 0) {
            ensure(1);
            bin[binSize++] = 0;
        }
    }

    private int addFloatAccessor(float[] data, int comps, String type, boolean minMax, int target) {
        align4();
        int offset = binSize;
        ensure(data.length * 4);
        ByteBuffer bb = ByteBuffer.wrap(bin, binSize, data.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float v : data) {
            bb.putFloat(Float.isFinite(v) ? v : 0F);
        }
        binSize += data.length * 4;

        int view = addView(offset, data.length * 4, target);
        int count = data.length / comps;
        StringBuilder sb = new StringBuilder();
        sb.append("{\"bufferView\":").append(view).append(",\"componentType\":5126,\"count\":").append(count)
                .append(",\"type\":\"").append(type).append('"');
        if (minMax && count > 0) {
            float[] mn = new float[comps];
            float[] mx = new float[comps];
            for (int c = 0; c < comps; c++) {
                mn[c] = Float.POSITIVE_INFINITY;
                mx[c] = Float.NEGATIVE_INFINITY;
            }
            for (int i = 0; i < count; i++) {
                for (int c = 0; c < comps; c++) {
                    float v = data[i * comps + c];
                    mn[c] = Math.min(mn[c], v);
                    mx[c] = Math.max(mx[c], v);
                }
            }
            sb.append(",\"min\":").append(arr(mn)).append(",\"max\":").append(arr(mx));
        }
        sb.append('}');
        accessors.add(sb.toString());
        return accessors.size() - 1;
    }

    private int addIndexAccessor(short[] data) {
        align4();
        int offset = binSize;
        ensure(data.length * 2);
        ByteBuffer bb = ByteBuffer.wrap(bin, binSize, data.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (short v : data) {
            bb.putShort(v);
        }
        binSize += data.length * 2;
        int view = addView(offset, data.length * 2, 34963);
        accessors.add("{\"bufferView\":" + view + ",\"componentType\":5123,\"count\":" + data.length + ",\"type\":\"SCALAR\"}");
        return accessors.size() - 1;
    }

    private int addView(int offset, int length, int target) {
        String t = target > 0 ? ",\"target\":" + target : "";
        bufferViews.add("{\"buffer\":0,\"byteOffset\":" + offset + ",\"byteLength\":" + length + t + "}");
        return bufferViews.size() - 1;
    }

    // ---------------------------------------------------------------- output

    private byte[] build() {
        align4();

        StringBuilder j = new StringBuilder();
        j.append("{\"asset\":{\"version\":\"2.0\",\"generator\":\"ActorKit\"},\"scene\":0");
        j.append(",\"scenes\":[{\"nodes\":").append(intList(sceneRoots)).append("}]");

        j.append(",\"nodes\":[");
        for (int i = 0; i < nodes.size(); i++) {
            Node n = nodes.get(i);
            if (i > 0) {
                j.append(',');
            }
            j.append("{\"name\":").append(str(n.name));
            if (!n.children.isEmpty()) {
                j.append(",\"children\":").append(intList(n.children));
            }
            if (n.mesh >= 0) {
                j.append(",\"mesh\":").append(n.mesh);
            }
            if (n.t != null) {
                j.append(",\"translation\":").append(arr(n.t));
            }
            if (n.r != null) {
                j.append(",\"rotation\":").append(arr(n.r));
            }
            if (n.s != null) {
                j.append(",\"scale\":").append(arr(n.s));
            }
            j.append('}');
        }
        j.append(']');

        if (!meshes.isEmpty()) {
            j.append(",\"meshes\":[").append(String.join(",", meshes)).append(']');
        }
        if (!materials.isEmpty()) {
            j.append(",\"materials\":[").append(String.join(",", materials)).append(']');
        }
        if (!textures.isEmpty()) {
            j.append(",\"samplers\":[").append(String.join(",", texSamplers)).append(']');
            j.append(",\"images\":[").append(String.join(",", images)).append(']');
            j.append(",\"textures\":[").append(String.join(",", textures)).append(']');
        }
        if (!accessors.isEmpty()) {
            j.append(",\"accessors\":[").append(String.join(",", accessors)).append(']');
        }
        if (!bufferViews.isEmpty()) {
            j.append(",\"bufferViews\":[").append(String.join(",", bufferViews)).append(']');
        }
        j.append(",\"buffers\":[{\"byteLength\":").append(binSize).append("}]");
        if (!channels.isEmpty()) {
            j.append(",\"animations\":[{\"name\":\"take\",\"channels\":[").append(String.join(",", channels))
                    .append("],\"samplers\":[").append(String.join(",", samplers)).append("]}]");
        }
        j.append('}');

        byte[] json = j.toString().getBytes(StandardCharsets.UTF_8);
        int jsonPad = (4 - (json.length & 3)) & 3;
        int jsonLen = json.length + jsonPad;

        int total = 12 + 8 + jsonLen + 8 + binSize;
        ByteBuffer out = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN);
        out.putInt(0x46546C67); // "glTF"
        out.putInt(2);
        out.putInt(total);
        out.putInt(jsonLen);
        out.putInt(0x4E4F534A); // "JSON"
        out.put(json);
        for (int i = 0; i < jsonPad; i++) {
            out.put((byte) 0x20);
        }
        out.putInt(binSize);
        out.putInt(0x004E4942); // "BIN"
        out.put(bin, 0, binSize);
        return out.array();
    }

    // ---------------------------------------------------------------- math

    private static float[] quatAxis(float ax, float ay, float az, float angle) {
        float s = (float) Math.sin(angle / 2.0);
        return new float[]{ax * s, ay * s, az * s, (float) Math.cos(angle / 2.0)};
    }

    /** Hamilton product a * b, quaternions as {x, y, z, w}. */
    private static float[] quatMul(float[] a, float[] b) {
        return new float[]{
                a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1],
                a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0],
                a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3],
                a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2]};
    }

    /** Same as the game's rotationZYX(zRot, yRot, xRot): x is applied first, then y, then z. */
    private static float[] eulerZYX(float rx, float ry, float rz) {
        float[] q = quatMul(quatMul(quatAxis(0, 0, 1, rz), quatAxis(0, 1, 0, ry)), quatAxis(1, 0, 0, rx));
        float len = (float) Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        if (len > 0F) {
            for (int i = 0; i < 4; i++) {
                q[i] /= len;
            }
        }
        return q;
    }

    /** Makes neighbouring quaternions point the same way so interpolation takes the short path. */
    private static void fixQuatSigns(float[] q) {
        int n = q.length / 4;
        for (int i = 1; i < n; i++) {
            float dot = 0F;
            for (int c = 0; c < 4; c++) {
                dot += q[(i - 1) * 4 + c] * q[i * 4 + c];
            }
            if (dot < 0F) {
                for (int c = 0; c < 4; c++) {
                    q[i * 4 + c] = -q[i * 4 + c];
                }
            }
        }
    }

    // ---------------------------------------------------------------- json helpers

    private static String num(float v) {
        if (!Float.isFinite(v)) {
            return "0";
        }
        return Float.toString(v);
    }

    private static String arr(float[] v) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < v.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(num(v[i]));
        }
        return sb.append(']').toString();
    }

    private static String intList(List<Integer> v) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < v.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(v.get(i));
        }
        return sb.append(']').toString();
    }

    private static String str(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }
}
