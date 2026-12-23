package dev.actorkit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Player models from files. A model is a Bedrock geometry file (.geo.json, the format that Blockbench saves for
 * entities): bones with boxes. The bones with the names of the parts of the player (head, body, rightArm, leftArm,
 * rightLeg, leftLeg, hat, jacket, rightSleeve, leftSleeve, rightPants, leftPants) move with the recorded animation;
 * any other bone moves with its parent bone. The folder "models" holds them; "default" is the usual model with wide arms.
 * This class knows nothing about Minecraft, so it can be tested on its own.
 */
final class ModelFile {

    /** A model as quads (4 corners with x, y, z in model pixels and u, v of each corner, 20 floats). */
    static final class Model {
        final int texW;
        final int texH;
        /** The quads of every part of the player (Java names such as right_arm), in the space of the part: its pivot is 0. */
        final Map<String, List<float[]>> parts = new LinkedHashMap<>();
        /** All quads in the space of the whole model (y points down, the shoulders are at y = 0), for the preview. */
        final List<float[]> all = new ArrayList<>();
        final List<String> warnings = new ArrayList<>();

        Model(int texW, int texH) {
            this.texW = texW;
            this.texH = texH;
        }
    }

    /** Where the parts of the player turn (x, y, z in model pixels): the quads are made relative to these points. */
    private static final Map<String, float[]> PIVOT = new LinkedHashMap<>();

    static {
        for (String p : new String[]{"head", "hat", "body", "jacket"}) {
            PIVOT.put(p, new float[]{0, 0, 0});
        }
        for (String p : new String[]{"right_arm", "right_sleeve"}) {
            PIVOT.put(p, new float[]{-5, 2, 0});
        }
        for (String p : new String[]{"left_arm", "left_sleeve"}) {
            PIVOT.put(p, new float[]{5, 2, 0});
        }
        for (String p : new String[]{"right_leg", "right_pants"}) {
            PIVOT.put(p, new float[]{-1.9F, 12, 0});
        }
        for (String p : new String[]{"left_leg", "left_pants"}) {
            PIVOT.put(p, new float[]{1.9F, 12, 0});
        }
    }

    /** The names of the parts that a model can move. */
    static boolean isPart(String name) {
        return PIVOT.containsKey(name);
    }

    private ModelFile() {
    }

    // ---------------------------------------------------------------- the usual model

    /** The usual player: wide arms (Steve) or slim arms (Alex), as a model file. */
    static String defaultJson(boolean slim) {
        int arm = slim ? 3 : 4;
        StringBuilder sb = new StringBuilder();
        sb.append("{\n  \"format_version\": \"1.12.0\",\n  \"minecraft:geometry\": [\n    {\n");
        sb.append("      \"description\": {\n        \"identifier\": \"geometry.actorkit.").append(slim ? "slim" : "default").append("\",\n");
        sb.append("        \"texture_width\": 64,\n        \"texture_height\": 64,\n");
        sb.append("        \"visible_bounds_width\": 2,\n        \"visible_bounds_height\": 3,\n");
        sb.append("        \"visible_bounds_offset\": [0, 1.5, 0]\n      },\n      \"bones\": [\n");
        List<String> bones = new ArrayList<>();
        bones.add(bone("head", null, "[0, 24, 0]", "{\"origin\": [-4, 24, -4], \"size\": [8, 8, 8], \"uv\": [0, 0]}"));
        bones.add(bone("hat", "head", "[0, 24, 0]", "{\"origin\": [-4, 24, -4], \"size\": [8, 8, 8], \"uv\": [32, 0], \"inflate\": 0.5}"));
        bones.add(bone("body", null, "[0, 24, 0]", "{\"origin\": [-4, 12, -2], \"size\": [8, 12, 4], \"uv\": [16, 16]}"));
        bones.add(bone("jacket", "body", "[0, 24, 0]", "{\"origin\": [-4, 12, -2], \"size\": [8, 12, 4], \"uv\": [16, 32], \"inflate\": 0.25}"));
        String ra = "{\"origin\": [" + (slim ? -7 : -8) + ", 12, -2], \"size\": [" + arm + ", 12, 4], \"uv\": [40, 16]";
        String rs = "{\"origin\": [" + (slim ? -7 : -8) + ", 12, -2], \"size\": [" + arm + ", 12, 4], \"uv\": [40, 32], \"inflate\": 0.25}";
        String la = "{\"origin\": [4, 12, -2], \"size\": [" + arm + ", 12, 4], \"uv\": [32, 48]";
        String ls = "{\"origin\": [4, 12, -2], \"size\": [" + arm + ", 12, 4], \"uv\": [48, 48], \"inflate\": 0.25}";
        bones.add(bone("rightArm", null, "[-5, 22, 0]", ra + "}"));
        bones.add(bone("rightSleeve", "rightArm", "[-5, 22, 0]", rs));
        bones.add(bone("leftArm", null, "[5, 22, 0]", la + "}"));
        bones.add(bone("leftSleeve", "leftArm", "[5, 22, 0]", ls));
        bones.add(bone("rightLeg", null, "[-1.9, 12, 0]", "{\"origin\": [-3.9, 0, -2], \"size\": [4, 12, 4], \"uv\": [0, 16]}"));
        bones.add(bone("rightPants", "rightLeg", "[-1.9, 12, 0]", "{\"origin\": [-3.9, 0, -2], \"size\": [4, 12, 4], \"uv\": [0, 32], \"inflate\": 0.25}"));
        bones.add(bone("leftLeg", null, "[1.9, 12, 0]", "{\"origin\": [-0.1, 0, -2], \"size\": [4, 12, 4], \"uv\": [16, 48]}"));
        bones.add(bone("leftPants", "leftLeg", "[1.9, 12, 0]", "{\"origin\": [-0.1, 0, -2], \"size\": [4, 12, 4], \"uv\": [0, 48], \"inflate\": 0.25}"));
        sb.append(String.join(",\n", bones));
        sb.append("\n      ]\n    }\n  ]\n}\n");
        return sb.toString();
    }

    private static String bone(String name, String parent, String pivot, String cube) {
        return "        {\n          \"name\": \"" + name + "\",\n"
                + (parent == null ? "" : "          \"parent\": \"" + parent + "\",\n")
                + "          \"pivot\": " + pivot + ",\n          \"cubes\": [" + cube + "]\n        }";
    }

    private static final String README = String.join("\r\n",
            "Папка моделей ActorKit",
            "",
            "Сюда кладутся модели игрока: файлы .geo.json (формат Bedrock Entity, его сохраняет Blockbench).",
            "",
            "default.geo.json - обычная модель с широкими руками (4 пикселя). Её можно скопировать и менять как шаблон.",
            "Менять саму default.geo.json не надо: мод создаёт её заново, если файла нет.",
            "",
            "Как выбрать модель:",
            "  - шестерёнка у записи -> игрок -> кнопка \"Модель\" листает файлы из этой папки;",
            "  - или команда /actorkit skin model имя_файла (без .geo.json).",
            "",
            "Правила:",
            "  - кости с именами head, hat, body, jacket, rightArm, leftArm, rightLeg, leftLeg,",
            "    rightSleeve, leftSleeve, rightPants, leftPants двигаются по записанной анимации;",
            "  - любая другая кость (хвост, уши, шляпа) двигается вместе с родительской костью (parent);",
            "  - повороты (rotation) пока не читаются, делай кубы без поворота;",
            "  - текстура берётся из скина игрока, размер текстуры задаётся texture_width/texture_height в файле.",
            "");

    /** Makes the folder and the usual model (and a short explanation) if they are not there. Never replaces a file. */
    static void ensureDefaults(Path dir) {
        try {
            Files.createDirectories(dir);
            Path def = dir.resolve("default.geo.json");
            if (!Files.exists(def)) {
                Files.writeString(def, defaultJson(false), StandardCharsets.UTF_8);
            }
            Path readme = dir.resolve("README.txt");
            if (!Files.exists(readme)) {
                Files.writeString(readme, README, StandardCharsets.UTF_8);
            }
        } catch (IOException | RuntimeException ignored) {
            // the folder is a convenience; models can still be put there by hand
        }
    }

    /** The usual model built from the same text that lies in default.geo.json. */
    static Model standard(boolean slim) {
        return parse(defaultJson(slim));
    }

    // ---------------------------------------------------------------- files

    /** Names of the models in the folder, without ".geo.json", sorted. */
    static List<String> names(Path dir) {
        List<String> result = new ArrayList<>();
        if (Files.isDirectory(dir)) {
            try (Stream<Path> s = Files.list(dir)) {
                s.map(p -> p.getFileName().toString())
                        .filter(n -> n.toLowerCase(Locale.ROOT).endsWith(".json"))
                        .map(n -> n.toLowerCase(Locale.ROOT).endsWith(".geo.json") ? n.substring(0, n.length() - 9) : n.substring(0, n.length() - 5))
                        .forEach(result::add);
            } catch (IOException ignored) {
                // list what we have
            }
        }
        result.sort(String.CASE_INSENSITIVE_ORDER);
        return result;
    }

    /** The name as it is written in the folder (capital letters and ".geo.json" in the text do not matter), or null. */
    static String canonicalName(Path dir, String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String n = text.trim();
        if (n.toLowerCase(Locale.ROOT).endsWith(".json")) {
            n = n.substring(0, n.length() - 5);
        }
        if (n.toLowerCase(Locale.ROOT).endsWith(".geo")) {
            n = n.substring(0, n.length() - 4);
        }
        for (String name : names(dir)) {
            if (name.equalsIgnoreCase(n)) {
                return name;
            }
        }
        return null;
    }

    /** The file of the model with this name (capital letters do not matter), or null. */
    static Path find(Path dir, String name) {
        if (name == null || name.isBlank() || name.contains("/") || name.contains("\\") || name.contains("..")) {
            return null;
        }
        String n = name.trim();
        if (n.toLowerCase(Locale.ROOT).endsWith(".json")) {
            n = n.substring(0, n.length() - 5);
        }
        if (n.toLowerCase(Locale.ROOT).endsWith(".geo")) {
            n = n.substring(0, n.length() - 4);
        }
        if (!Files.isDirectory(dir)) {
            return null;
        }
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String f = p.getFileName().toString().toLowerCase(Locale.ROOT);
                if (Files.isRegularFile(p) && (f.equals(n.toLowerCase(Locale.ROOT) + ".geo.json")
                        || f.equals(n.toLowerCase(Locale.ROOT) + ".json"))) {
                    return p;
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // no such model
        }
        return null;
    }

    /** Reads a model file; null if there is no such model or it cannot be read. */
    static Model load(Path dir, String name) {
        Path file = find(dir, name);
        if (file == null) {
            return null;
        }
        try {
            return parse(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- reading a geometry

    /** Reads Bedrock geometry text; null if it holds no geometry. */
    static Model parse(String json) {
        Object root;
        try {
            root = MiniJson.parse(json);
        } catch (RuntimeException e) {
            return null;
        }
        Map<String, Object> geo = null;
        int texW = 64;
        int texH = 64;
        Map<String, Object> top = MiniJson.obj(root);
        List<Object> list = MiniJson.list(top.get("minecraft:geometry"));
        if (!list.isEmpty()) {                                    // new format
            geo = MiniJson.obj(list.get(0));
            Map<String, Object> d = MiniJson.obj(geo.get("description"));
            texW = (int) MiniJson.num(d.get("texture_width"), 64);
            texH = (int) MiniJson.num(d.get("texture_height"), 64);
        } else {                                                  // old format: "geometry.name": {...}
            for (Map.Entry<String, Object> e : top.entrySet()) {
                if (e.getKey().startsWith("geometry.")) {
                    geo = MiniJson.obj(e.getValue());
                    texW = (int) MiniJson.num(geo.get("texturewidth"), 64);
                    texH = (int) MiniJson.num(geo.get("textureheight"), 64);
                    break;
                }
            }
        }
        if (geo == null || MiniJson.list(geo.get("bones")).isEmpty() || texW <= 0 || texH <= 0) {
            return null;
        }
        Model model = new Model(texW, texH);

        // which bone belongs to which part of the player
        Map<String, Map<String, Object>> bones = new LinkedHashMap<>();
        for (Object b : MiniJson.list(geo.get("bones"))) {
            Map<String, Object> bo = MiniJson.obj(b);
            String n = MiniJson.str(bo.get("name"), "");
            if (!n.isEmpty()) {
                bones.put(n, bo);
            }
        }
        for (Map<String, Object> bo : bones.values()) {
            String name = MiniJson.str(bo.get("name"), "");
            String owner = ownerOf(name, bones);
            if (bo.get("rotation") != null) {
                model.warnings.add("кость " + name + ": поворот (rotation) не читается");
            }
            boolean boneMirror = MiniJson.bool(bo.get("mirror"), false);
            float boneInflate = (float) MiniJson.num(bo.get("inflate"), 0);
            for (Object c : MiniJson.list(bo.get("cubes"))) {
                Map<String, Object> cube = MiniJson.obj(c);
                if (cube.get("rotation") != null) {
                    model.warnings.add("кость " + name + ": у куба есть поворот, он не читается");
                }
                List<Object> origin = MiniJson.list(cube.get("origin"));
                List<Object> size = MiniJson.list(cube.get("size"));
                if (origin.size() < 3 || size.size() < 3) {
                    continue;
                }
                float ox = (float) MiniJson.num(origin.get(0), 0);
                float oy = (float) MiniJson.num(origin.get(1), 0);
                float oz = (float) MiniJson.num(origin.get(2), 0);
                float dx = (float) MiniJson.num(size.get(0), 0);
                float dy = (float) MiniJson.num(size.get(1), 0);
                float dz = (float) MiniJson.num(size.get(2), 0);
                float grow = (float) MiniJson.num(cube.get("inflate"), boneInflate);
                boolean mirror = MiniJson.bool(cube.get("mirror"), boneMirror);
                // Bedrock has y up, the player model here has y down with the shoulders at 0 (Bedrock: 24)
                float jy = 24F - (oy + dy);
                float[][] faceUv = null;
                float u = 0, v = 0;
                Object uvValue = cube.get("uv");
                if (uvValue instanceof List<?> uvList && uvList.size() >= 2) {
                    u = (float) MiniJson.num(uvList.get(0), 0);
                    v = (float) MiniJson.num(uvList.get(1), 0);
                } else if (uvValue instanceof Map<?, ?>) {
                    faceUv = faceRegions(MiniJson.obj(uvValue), u, v);
                }
                List<float[]> quads = cube(model.texW, model.texH, u, v, ox, jy, oz, dx, dy, dz, grow, mirror, faceUv);
                float[] pivot = PIVOT.get(owner);
                List<float[]> local = model.parts.computeIfAbsent(owner, k -> new ArrayList<>());
                for (float[] q : quads) {
                    model.all.add(q);
                    float[] l = q.clone();
                    for (int k = 0; k < 4; k++) {
                        l[k * 5] -= pivot[0];
                        l[k * 5 + 1] -= pivot[1];
                        l[k * 5 + 2] -= pivot[2];
                    }
                    local.add(l);
                }
            }
        }
        return model.all.isEmpty() ? null : model;
    }

    /** The Java part of the player that a bone moves with: its own name, or the one of the nearest known parent. */
    private static String ownerOf(String bone, Map<String, Map<String, Object>> bones) {
        String current = bone;
        for (int depth = 0; depth < 32 && current != null; depth++) {
            String part = javaPartName(current);
            if (part != null) {
                return part;
            }
            Map<String, Object> bo = bones.get(current);
            current = bo == null ? null : MiniJson.str(bo.get("parent"), null);
        }
        return "body";
    }

    /** head, rightArm, right_arm, RightArm... -> right_arm; null if it is no part of the player. */
    static String javaPartName(String bone) {
        String n = bone.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "").replace(" ", "");
        return switch (n) {
            case "head" -> "head";
            case "hat" -> "hat";
            case "body" -> "body";
            case "jacket" -> "jacket";
            case "rightarm" -> "right_arm";
            case "leftarm" -> "left_arm";
            case "rightleg" -> "right_leg";
            case "leftleg" -> "left_leg";
            case "rightsleeve" -> "right_sleeve";
            case "leftsleeve" -> "left_sleeve";
            case "rightpants" -> "right_pants";
            case "leftpants" -> "left_pants";
            default -> null;
        };
    }

    /**
     * Pictures given for every face: {u1, v1, u2, v2} in texels for the six faces in the order of the game's box:
     * top (smallest y), bottom, west (x smallest), north, east, south. Bedrock calls the west face "east" and the
     * other way round, because its box layout starts with "east" on the left, like the game's starts with west.
     */
    private static float[][] faceRegions(Map<String, Object> uv, float defU, float defV) {
        String[] names = {"up", "down", "east", "north", "west", "south"};
        float[][] r = new float[6][];
        for (int i = 0; i < 6; i++) {
            Map<String, Object> f = MiniJson.obj(uv.get(names[i]));
            List<Object> p = MiniJson.list(f.get("uv"));
            List<Object> s = MiniJson.list(f.get("uv_size"));
            if (p.size() < 2 || s.size() < 2) {
                continue; // this face has no picture: it is left out
            }
            float u1 = (float) MiniJson.num(p.get(0), 0);
            float v1 = (float) MiniJson.num(p.get(1), 0);
            r[i] = new float[]{u1, v1, u1 + (float) MiniJson.num(s.get(0), 0), v1 + (float) MiniJson.num(s.get(1), 0)};
        }
        return r;
    }

    // ---------------------------------------------------------------- one box

    /**
     * The six faces of a box the way the game builds them (ModelPart.Cube): corners in the order of the game, and
     * the picture of each face at the place of the skin that the box layout gives. (x, y, z) is the smallest corner in
     * model space (y down). With faceUv the pictures are given for every face (null entries leave the face out).
     */
    static List<float[]> cube(int texW, int texH, float U, float V, float x, float y, float z,
                              float dx, float dy, float dz, float grow, boolean mirror, float[][] faceUv) {
        float x0 = x - grow, y0 = y - grow, z0 = z - grow;
        float x1 = x + dx + grow, y1 = y + dy + grow, z1 = z + dz + grow;
        if (mirror) {
            float t = x1;
            x1 = x0;
            x0 = t;
        }
        float[] v7 = {x0, y0, z0}, v = {x1, y0, z0}, v1 = {x1, y1, z0}, v2 = {x0, y1, z0};
        float[] v3 = {x0, y0, z1}, v4 = {x1, y0, z1}, v5 = {x1, y1, z1}, v6 = {x0, y1, z1};
        float[][][] corners = {{v4, v3, v7, v}, {v1, v2, v6, v5}, {v7, v3, v6, v2}, {v, v7, v2, v1}, {v4, v, v1, v5}, {v3, v4, v5, v6}};
        float f3 = U, f4 = U + dz, f5 = U + dz + dx, f6 = U + dz + dx + dx, f7 = U + dz + dx + dz, f8 = U + dz + dx + dz + dx;
        float f9 = V, f10 = V + dz, f11 = V + dz + dy;
        float[][] box = {{f4, f9, f5, f10}, {f5, f10, f6, f9}, {f3, f10, f4, f11}, {f4, f10, f5, f11}, {f5, f10, f7, f11}, {f7, f10, f8, f11}};
        List<float[]> result = new ArrayList<>(6);
        for (int face = 0; face < 6; face++) {
            float[] r = faceUv != null ? faceUv[face] : box[face];
            if (r == null) {
                continue;
            }
            float[][] c = corners[face];
            float[][] uv = {{r[2], r[1]}, {r[0], r[1]}, {r[0], r[3]}, {r[2], r[3]}};
            float[] q = new float[20];
            for (int k = 0; k < 4; k++) {
                int from = mirror ? 3 - k : k;       // the game reverses the corners of a mirrored box
                q[k * 5] = c[from][0];
                q[k * 5 + 1] = c[from][1];
                q[k * 5 + 2] = c[from][2];
                q[k * 5 + 3] = uv[from][0] / texW;
                q[k * 5 + 4] = uv[from][1] / texH;
            }
            result.add(q);
        }
        return result;
    }
}
