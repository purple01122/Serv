package dev.actorkit;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the model of the mod "Customizable Player Models" (CPM) of a player: its cubes, its texture and, for every
 * tick, where each cube is, including the poses, gestures and animations of CPM.
 * <p>
 * CPM keeps its model inside itself (it draws it on its own), so the ordinary model parts of the game never show it.
 * Everything here is found by reflection by the names that CPM 0.6.27a for Minecraft 26.2 has, so it cannot stop the
 * mod from building; if CPM is missing, has other names or the player has no CPM model, read() returns null and the
 * recording simply uses the ordinary model, as before.
 */
final class CpmBridge {

    /** What was read from CPM for one player at one moment. */
    static final class Result {
        /** part path -> quads (x, y, z, u, v for 4 corners); only filled when the shape was asked for */
        Map<String, List<float[]>> geometry;
        /** PNG of the texture sheet of the model; only when the shape was asked for */
        byte[] texturePng;
        int sheetW = 64;
        int sheetH = 64;
        /** names of the ordinary parts ("head", "body"...) that CPM replaces with its own cubes */
        final java.util.Set<String> replacedVanilla = new java.util.HashSet<>();
        /**
         * part path -> {x, y, z (pixels), qx, qy, qz, qw, sx, sy, sz}. Parents come before children.
         * A part that carries a mesh has the mesh in a child called "m", so the cube can be hidden without its children.
         */
        final Map<String, float[]> poses = new LinkedHashMap<>();
        int skippedCubes;
        /** false if the CPM animations were asked for but could not be applied (the model is then at its rest pose) */
        boolean animationsApplied = true;
        /** what stopped the animations, for the log */
        String animationNote;
        /** a readable list of every cube (base and current values) for finding mistakes; only when asked for */
        StringBuilder dump;
        /**
         * The mode "only the animations of CPM" was asked for, but the model has no animations of its own, so the
         * ordinary movements were kept (otherwise the model would not move at all).
         */
        boolean vanillaFallback;
    }

    /** Set to a short text when something could not be read; the caller may write it to the log once. */
    static volatile String problem = null;

    private static boolean engineFailed = false;

    private CpmBridge() {
    }

    // ------------------------------------------------------------------------------------------ entry point

    /**
     * renderState: the AvatarRenderState of the player, already filled in by the game (CPM hooks into that and
     * leaves its player and animation state there). vanilla: the pose of each ordinary part by name
     * ("head", "body", "left_arm", "right_arm", "left_leg", "right_leg") as {x, y, z, xRot, yRot, zRot}.
     * animations: apply the CPM animations and gestures (false = the model without them).
     * wantShape: also read the cubes and the texture.
     */
    static Result read(Object renderState, Map<String, float[]> vanilla, boolean animations, boolean wantShape, boolean wantDump,
                       boolean vanillaMotion) {
        try {
            if (renderState == null) {
                return null;
            }
            Object player = call(renderState, "cpm$getPlayer");
            Object animState = call(renderState, "cpm$getAnimationState");
            if (player == null) {
                return null;
            }
            Object def = call(player, "getModelDefinition");
            if (def == null) {
                return null;
            }
            Object ready = call(def, "doRender");
            if (ready instanceof Boolean b && !b) {
                return null;
            }
            Object engine = animations ? animationEngine() : null;
            boolean fallback = !vanillaMotion && animationCount(def) == 0;
            Result res = readDefinition(def, player, animState, engine,
                    vanillaMotion || fallback ? vanilla : withoutTurns(vanilla), animations, wantShape, wantDump);
            if (res != null) {
                res.vanillaFallback = fallback;
            }
            return res;
        } catch (Throwable t) {
            problem = "модель CPM не читается: " + t;
            return null;
        }
    }

    /** How many animations the model has of its own; -1 if that cannot be read. */
    static int animationCount(Object def) {
        try {
            Object registry = call(def, "getAnimations");
            return ((java.util.Collection<?>) call(registry, "getAnimations")).size();
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * The ordinary pose without its turns: the places of the parts stay, the swing of arms and legs, the turn of the head
     * and the lean of the body are left out. CPM adds its own animations to the ordinary pose, so with this only the
     * animations of the model itself move the parts.
     */
    static Map<String, float[]> withoutTurns(Map<String, float[]> vanilla) {
        Map<String, float[]> out = new java.util.HashMap<>();
        if (vanilla != null) {
            for (Map.Entry<String, float[]> e : vanilla.entrySet()) {
                float[] v = e.getValue();
                if (v != null && v.length >= 6) {
                    out.put(e.getKey(), new float[]{v[0], v[1], v[2], 0F, 0F, 0F});
                }
            }
        }
        return out;
    }

    /** The part that does the work, separate so it can be tested on its own. */
    static Result readDefinition(Object def, Object player, Object animState, Object engine,
                                 Map<String, float[]> vanilla, boolean animations, boolean wantShape, boolean wantDump) throws Exception {
        @SuppressWarnings("unchecked")
        Map<Object, Object> roots = (Map<Object, Object>) fieldOf(def, "rootRenderingCubes");
        if (roots == null || roots.isEmpty()) {
            return null;
        }

        // 1) the ordinary pose of every part the model is attached to
        for (Map.Entry<Object, Object> e : roots.entrySet()) {
            String name = vanillaName(e.getKey());
            float[] v = name == null || vanilla == null ? null : vanilla.get(name);
            if (v != null && v.length >= 6) {
                call(e.getValue(), "setRootPosAndRot", v[0], v[1], v[2], v[3], v[4], v[5]);
            }
        }

        // 2) the animations, poses and gestures of CPM (or the plain model without them)
        boolean applied = true;
        String note = null;
        if (animations && engine != null && animState != null && !engineFailed) {
            try {
                // The game picks the pose animations (standing, walking, sneaking...) in a step of its own before it
                // applies the animations; without it only the animations that play all the time would run.
                try {
                    Object persistent = fieldOf(player, "persistentState");
                    if (persistent != null) {
                        call(engine, "prepareAnimations", persistent, animState, def);
                    }
                } catch (Throwable t) {
                    problem = "выбор позы анимации CPM не удался: " + t;
                }
                call(engine, "handleAnimation", animState, player, def);
            } catch (Throwable t) {
                engineFailed = true;
                problem = "анимации CPM не применяются: " + t;
                call(def, "resetAnimationPos");
                applied = false;
                note = "ошибка движка анимаций: " + t;
            }
        } else {
            if (animations) {
                applied = false;
                note = engine == null ? "движок анимаций CPM не найден"
                        : animState == null ? "у игрока нет состояния анимации CPM" : "движок анимаций CPM отключён после ошибки";
            }
            call(def, "resetAnimationPos");
            // resetting forgets the ordinary pose, so it is set again
            for (Map.Entry<Object, Object> e : roots.entrySet()) {
                String name = vanillaName(e.getKey());
                float[] v = name == null || vanilla == null ? null : vanilla.get(name);
                if (v != null && v.length >= 6) {
                    call(e.getValue(), "setRootPosAndRot", v[0], v[1], v[2], v[3], v[4], v[5]);
                }
            }
        }

        // "Copy transform" effects: a cube that takes the position, turn, size, visibility or colour of another one.
        // CPM applies them after the animations and after the ordinary pose of the parts; without this step such
        // cubes stay where the model file put them, and cubes that are shown or hidden by a copy keep the wrong state.
        try {
            call(call(def, "getAnimations"), "applyCopy");
        } catch (Throwable t) {
            problem = "эффект «копировать преобразование» не применён: " + t;
        }

        Result res = new Result();
        res.animationsApplied = applied;
        res.animationNote = note;
        if (wantDump) {
            res.dump = new StringBuilder();
            dumpHeader(res.dump, def, player, animState, animations, applied, note);
        }
        int sheetW = 64;
        int sheetH = 64;
        if (wantShape) {
            Object tex = call(def, "getTexture", skinSheet(), Boolean.FALSE);
            if (tex == null) {
                return null; // no picture, so the cubes would have nothing to show
            }
            Object size = call(tex, "getSize");
            if (size != null) {
                sheetW = Math.max(1, ((Number) fieldOf(size, "x")).intValue());
                sheetH = Math.max(1, ((Number) fieldOf(size, "y")).intValue());
            }
            Object image = call(tex, "getImage");
            if (image == null) {
                return null;
            }
            res.texturePng = png(image);
            if (res.texturePng == null) {
                return null;
            }
            res.sheetW = sheetW;
            res.sheetH = sheetH;
            res.geometry = new LinkedHashMap<>();
        }

        // 3) every root and its cubes, with their poses
        int rootNo = 0;
        for (Map.Entry<Object, Object> e : roots.entrySet()) {
            String vname = vanillaName(e.getKey());
            Object partRoot = e.getValue();
            // Only the parts attached to the six body parts are the player himself. The other roots of CPM (armor,
            // skull and the like) are drawn by the game only in their own cases: recorded as parts of the player they
            // stay in place while the body moves and cover it.
            if (vname == null) {
                continue;
            }
            List<Object> rootElements = rootElements(partRoot);
            if (vname != null) {
                res.replacedVanilla.add(vname);
            }
            for (Object root : rootElements) {
                String path = "root/cpm" + rootNo++;
                float[] pose = poseOf(root, true);
                // "hidden" on a root only means that the ordinary part under it is not drawn: its cubes still are
                boolean hidden = Boolean.FALSE.equals(call(root, "renderPart"));
                if (hidden) {
                    pose[7] = pose[8] = pose[9] = 0F;
                }
                res.poses.put(path, pose);
                if (res.dump != null) {
                    res.dump.append(path).append("  КОРЕНЬ ").append(vname == null ? "своя часть" : vname)
                            .append("  итог pos=").append(vec(pose[0], pose[1], pose[2]))
                            .append("  q=").append(vec(pose[3], pose[4], pose[5])).append(',').append(fmt(pose[6]))
                            .append("  defPos=").append(vecOf(fieldOf(root, "defPos")))
                            .append("  posN=").append(vecOf(fieldOf(root, "posN")))
                            .append("  defRot=").append(rotOf(fieldOf(root, "defRot")))
                            .append("  ванильная анимация отключена=").append(fieldOf(root, "disableVanilla")).append('\n');
                }
                walkChildren(root, path, hidden, res, sheetW, sheetH, wantShape);
            }
        }
        if (res.poses.isEmpty()) {
            return null;
        }
        return res;
    }

    // ------------------------------------------------------------------------------------------ cubes

    private static void walkChildren(Object cube, String path, boolean parentHidden, Result res, int sheetW, int sheetH,
                                     boolean wantShape) throws Exception {
        List<?> children = (List<?>) fieldOf(cube, "children");
        if (children == null) {
            return;
        }
        for (int i = 0; i < children.size(); i++) {
            Object child = children.get(i);
            String childPath = path + "/e" + i;
            float[] pose = poseOf(child, false);
            // a cube (or group) that CPM does not display hides everything inside it too: animations such as
            // blinking switch a whole group of cubes on and off this way
            boolean hiddenAll = parentHidden || !Boolean.TRUE.equals(fieldOf(child, "display"));
            if (hiddenAll) {
                pose[7] = pose[8] = pose[9] = 0F;
            }
            res.poses.put(childPath, pose);
            if (res.dump != null) {
                Object cb = call(child, "getCube");
                res.dump.append(childPath)
                        .append("  pos=").append(vec(pose[0], pose[1], pose[2]))
                        .append(" (в кубе ").append(vecOf(fieldOf(cb, "pos"))).append(')')
                        .append("  q=").append(vec(pose[3], pose[4], pose[5])).append(',').append(fmt(pose[6]))
                        .append(" (в кубе поворот ").append(vecOf(fieldOf(cb, "rotation"))).append(')')
                        .append("  масштаб=").append(vec(pose[7], pose[8], pose[9]))
                        .append("  показ=").append(fieldOf(child, "display"))
                        .append("  смещение=").append(vecOf(fieldOf(cb, "offset")))
                        .append("  размер=").append(vecOf(fieldOf(cb, "size")))
                        .append("  texSize=").append(fieldOf(cb, "texSize")).append('\n');
            }

            // the mesh sits in its own part; hiding is done by the scale of the cube above it
            List<float[]> quads = meshQuads(child, sheetW, sheetH, wantShape, res);
            boolean hasMesh = wantShape ? !quads.isEmpty() : true;
            if (hasMesh) {
                res.poses.put(childPath + "/m", new float[]{0F, 0F, 0F, 0F, 0F, 0F, 1F, 1F, 1F, 1F});
                if (wantShape && !quads.isEmpty()) {
                    res.geometry.put(childPath + "/m", quads);
                }
            }
            walkChildren(child, childPath, hiddenAll, res, sheetW, sheetH, wantShape);
        }
    }

    private static void dumpHeader(StringBuilder b, Object def, Object player, Object animState, boolean asked,
                                   boolean applied, String note) {
        b.append("Анимации CPM запрошены: ").append(asked).append(", применены: ").append(applied);
        if (note != null) {
            b.append(" (").append(note).append(')');
        }
        b.append('\n');
        try {
            Object registry = call(def, "getAnimations");
            b.append("Анимаций в модели: ").append(((java.util.Collection<?>) call(registry, "getAnimations")).size());
            b.append(", жестов/действий в меню: ").append(((java.util.Collection<?>) call(registry, "getNamedActions")).size()).append('\n');
        } catch (Throwable t) {
            b.append("Анимации модели не прочитаны: ").append(t).append('\n');
        }
        try {
            if (animState != null) {
                Object mode = fieldOf(animState, "animationMode");
                Object handler = call(player, "getAnimationHandler", mode);
                java.util.Collection<?> playing = (java.util.Collection<?>) fieldOf(handler, "currentAnimations");
                b.append("Сейчас играет анимаций: ").append(playing.size()).append(", поза: ")
                        .append(fieldOf(animState, "currentPose")).append('\n');
                for (Object p : playing) {
                    Object anim = fieldOf(p, "currentAnimation");
                    Object trigger = fieldOf(p, "trigger");
                    String t = String.valueOf(trigger);
                    b.append("  играет: ").append(anim == null ? "-" : anim.getClass().getSimpleName())
                            .append(", запуск: ").append(trigger == null ? "-" : trigger.getClass().getSimpleName())
                            .append(' ').append(t.length() > 60 ? t.substring(0, 60) : t).append('\n');
                }
                b.append("Состояние игрока для CPM:");
                for (String n : new String[]{"sneaking", "sprinting", "swimming", "crawling", "sleeping", "riding", "elytraFlying",
                        "moveAmountX", "moveAmountY", "moveAmountZ", "yaw", "pitch", "bodyYaw"}) {
                    Object v = fieldOf(animState, n);
                    b.append(' ').append(n).append('=').append(v instanceof Float fl ? fmt(fl) : String.valueOf(v));
                }
                b.append('\n');
            } else {
                b.append("Состояния анимации у игрока нет\n");
            }
        } catch (Throwable t) {
            b.append("Играющие анимации не прочитаны: ").append(t).append('\n');
        }
        b.append("---\n");
    }

    private static String fmt(float v) {
        return String.format(java.util.Locale.ROOT, "%.2f", v);
    }

    private static String vec(float x, float y, float z) {
        return "(" + fmt(x) + "," + fmt(y) + "," + fmt(z) + ")";
    }

    private static String rotOf(Object r) {
        try {
            return r == null ? "-" : vec(f(fieldOf(r, "x")), f(fieldOf(r, "y")), f(fieldOf(r, "z")));
        } catch (Exception e) {
            return "?";
        }
    }

    private static String vecOf(Object v) {
        try {
            return v == null ? "-" : vec(f(fieldOf(v, "x")), f(fieldOf(v, "y")), f(fieldOf(v, "z")));
        } catch (Exception e) {
            return "?";
        }
    }

    /** {x, y, z, qx, qy, qz, qw, sx, sy, sz} of a cube (or of a root, which adds the ordinary part pose). */
    private static float[] poseOf(Object cube, boolean root) throws Exception {
        Object pos = root ? call(cube, "getPos") : fieldOf(cube, "pos");
        Object rot = root ? call(cube, "getRot") : fieldOf(cube, "rotation");
        float[] r = new float[10];
        if (pos != null) {
            r[0] = f(fieldOf(pos, "x"));
            r[1] = f(fieldOf(pos, "y"));
            r[2] = f(fieldOf(pos, "z"));
        }
        r[3] = 0F;
        r[4] = 0F;
        r[5] = 0F;
        r[6] = 1F;
        if (rot != null) {
            Object q = call(rot, "asQ");
            if (q != null) {
                r[3] = f(call(q, "getX"));
                r[4] = f(call(q, "getY"));
                r[5] = f(call(q, "getZ"));
                r[6] = f(call(q, "getW"));
            }
        }
        r[7] = r[8] = r[9] = 1F;
        Object scale = fieldOf(cube, "renderScale");
        if (scale != null) {
            float x = f(fieldOf(scale, "x"));
            float y = f(fieldOf(scale, "y"));
            float z = f(fieldOf(scale, "z"));
            if (x <= 0F && y <= 0F && z <= 0F) {
                r[7] = r[8] = r[9] = 0F; // CPM does not draw it
            } else {
                r[7] = Math.max(x, 0.01F);
                r[8] = Math.max(y, 0.01F);
                r[9] = Math.max(z, 0.01F);
            }
        }
        return r;
    }

    /**
     * The faces of one cube, made by CPM's own box builder in the same way CPM does it. Each face is 20 numbers:
     * four corners as x, y, z (pixels) and u, v (0..1 on the texture sheet), counter-clockwise seen from outside.
     */
    private static List<float[]> meshQuads(Object rc, int sheetW, int sheetH, boolean wantShape, Result res) {
        List<float[]> out = new ArrayList<>();
        if (!wantShape) {
            return out;
        }
        try {
            Object cube = call(rc, "getCube");
            if (cube == null) {
                return out;
            }
            Object offset = fieldOf(cube, "offset");
            Object size = fieldOf(cube, "size");
            Object meshScale = fieldOf(cube, "meshScale");
            float mc = f(fieldOf(cube, "mcScale"));
            int u = ((Number) fieldOf(cube, "u")).intValue();
            int v = ((Number) fieldOf(cube, "v")).intValue();
            int texSize = ((Number) fieldOf(cube, "texSize")).intValue();

            if (f(fieldOf(size, "x")) == 0F && f(fieldOf(size, "y")) == 0F && f(fieldOf(size, "z")) == 0F && mc == 0F) {
                return out;
            }
            if (texSize == 0) {
                res.skippedCubes++; // a cube of one flat colour: the picture has nothing for it
                return out;
            }

            Class<?> box = Class.forName("com.tom.cpm.shared.model.render.BoxRender", true, rc.getClass().getClassLoader());
            Class<?> vec3 = offset.getClass();
            Object mesh;
            if (Boolean.TRUE.equals(fieldOf(rc, "singleTex"))) {
                mesh = invokeStatic(box, "createTexturedSingle", new Class<?>[]{vec3, vec3, vec3, float.class, int.class, int.class,
                        int.class, int.class, int.class}, offset, size, meshScale, mc, u, v, texSize, sheetW, sheetH);
            } else if (Boolean.TRUE.equals(fieldOf(rc, "extrude"))) {
                mesh = invokeStatic(box, "createTexturedExtruded", new Class<?>[]{vec3, vec3, vec3, float.class, int.class,
                        int.class, int.class, int.class, int.class}, offset, size, meshScale, mc, u, v, texSize, sheetW, sheetH);
            } else if (fieldOf(rc, "faceUVs") != null) {
                Object faceUvs = fieldOf(rc, "faceUVs");
                mesh = invokeStatic(box, "createTextured", new Class<?>[]{vec3, vec3, vec3, float.class, faceUvs.getClass(),
                        int.class, int.class, int.class}, offset, size, meshScale, mc, faceUvs, texSize, sheetW, sheetH);
            } else {
                mesh = invokeStatic(box, "createTextured", new Class<?>[]{vec3, vec3, vec3, float.class, int.class, int.class,
                        int.class, int.class, int.class}, offset, size, meshScale, mc, u, v, texSize, sheetW, sheetH);
            }
            if (mesh == null) {
                return out;
            }
            Object list = fieldOf(mesh, "quadList");
            if (!(list instanceof Object[] quads)) {
                res.skippedCubes++; // a kind of mesh that is not a list of faces
                return out;
            }
            for (Object quad : quads) {
                float[] q = quadNumbers(quad);
                if (q != null) {
                    out.add(q);
                }
            }
        } catch (Throwable t) {
            res.skippedCubes++;
            problem = "куб CPM не прочитан: " + t;
        }
        return out;
    }

    private static float[] quadNumbers(Object quad) throws Exception {
        Object[] vs = (Object[]) fieldOf(quad, "vertexPositions");
        if (vs == null || vs.length != 4) {
            return null;
        }
        float[] q = new float[20];
        for (int i = 0; i < 4; i++) {
            Object pos = fieldOf(vs[i], "position");
            q[i * 5] = f(fieldOf(pos, "x"));
            q[i * 5 + 1] = f(fieldOf(pos, "y"));
            q[i * 5 + 2] = f(fieldOf(pos, "z"));
            q[i * 5 + 3] = f(fieldOf(vs[i], "textureU"));
            q[i * 5 + 4] = f(fieldOf(vs[i], "textureV"));
        }
        // make the corner order agree with the outward normal CPM gives
        Object normal = fieldOf(quad, "normal");
        if (normal != null) {
            float ax = q[5] - q[0], ay = q[6] - q[1], az = q[7] - q[2];
            float bx = q[10] - q[0], by = q[11] - q[1], bz = q[12] - q[2];
            float cx = ay * bz - az * by;
            float cy = az * bx - ax * bz;
            float cz = ax * by - ay * bx;
            float dot = cx * f(fieldOf(normal, "x")) + cy * f(fieldOf(normal, "y")) + cz * f(fieldOf(normal, "z"));
            if (dot < 0F) {
                float[] r = new float[20];
                int[] order = {0, 3, 2, 1};
                for (int i = 0; i < 4; i++) {
                    System.arraycopy(q, order[i] * 5, r, i * 5, 5);
                }
                return r;
            }
        }
        return q;
    }

    // ------------------------------------------------------------------------------------------ helpers

    /** "head", "body"... for the ordinary parts CPM models are attached to; null for custom parts. */
    static String vanillaName(Object part) {
        if (!(part instanceof Enum<?> en)) {
            return null;
        }
        return switch (en.name()) {
            case "HEAD" -> "head";
            case "BODY" -> "body";
            case "LEFT_ARM" -> "left_arm";
            case "RIGHT_ARM" -> "right_arm";
            case "LEFT_LEG" -> "left_leg";
            case "RIGHT_LEG" -> "right_leg";
            default -> null;
        };
    }

    @SuppressWarnings("unchecked")
    private static List<Object> rootElements(Object partRoot) throws Exception {
        Object list = fieldOf(partRoot, "elements");
        return list instanceof Collection<?> c ? new ArrayList<>((Collection<Object>) c) : new ArrayList<>();
    }

    private static Object skinSheet() throws Exception {
        Class<?> c = Class.forName("com.tom.cpm.shared.model.TextureSheetType");
        return c.getField("SKIN").get(null);
    }

    private static Object animationEngine() {
        try {
            Class<?> client = Class.forName("com.tom.cpm.client.CustomPlayerModelsClient");
            Object instance = client.getField("INSTANCE").get(null);
            Object manager = fieldOf(instance, "manager");
            Object renderManager = fieldOf(manager, "renderManager");
            return call(renderManager, "getAnimationEngine");
        } catch (Throwable t) {
            problem = "движок анимаций CPM не найден: " + t;
            return null;
        }
    }

    /** A CPM image (ARGB numbers) as a PNG file. */
    private static byte[] png(Object image) throws Exception {
        int w = ((Number) call(image, "getWidth")).intValue();
        int h = ((Number) call(image, "getHeight")).intValue();
        int[] data = (int[]) call(image, "getData");
        if (w <= 0 || h <= 0 || data == null || data.length < w * h) {
            return null;
        }
        return PngTool.encode(new PngTool.Image(w, h, data));
    }

    private static float f(Object o) {
        return o instanceof Number n ? n.floatValue() : 0F;
    }

    static Object fieldOf(Object o, String name) throws Exception {
        if (o == null) {
            return null;
        }
        for (Class<?> c = o.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException ignored) {
                // look in the parent class
            }
        }
        throw new NoSuchFieldException(o.getClass().getName() + "." + name);
    }

    /** Calls a method by name and argument count (arguments are matched by what they are). */
    static Object call(Object o, String name, Object... args) throws Exception {
        for (Class<?> c = o.getClass(); c != null; c = c.getSuperclass()) {
            Object found = tryCall(c, o, name, args);
            if (found != NOT_FOUND) {
                return found;
            }
        }
        for (Class<?> i : o.getClass().getInterfaces()) {
            Object found = tryCall(i, o, name, args);
            if (found != NOT_FOUND) {
                return found;
            }
        }
        throw new NoSuchMethodException(o.getClass().getName() + "." + name);
    }

    private static final Object NOT_FOUND = new Object();

    private static Object tryCall(Class<?> c, Object target, String name, Object[] args) throws Exception {
        for (Method m : c.getDeclaredMethods()) {
            if (!m.getName().equals(name) || m.getParameterCount() != args.length || m.isSynthetic()) {
                continue;
            }
            Class<?>[] types = m.getParameterTypes();
            boolean ok = true;
            for (int i = 0; i < types.length && ok; i++) {
                ok = accepts(types[i], args[i]);
            }
            if (!ok) {
                continue;
            }
            m.setAccessible(true);
            return m.invoke(target, args);
        }
        return NOT_FOUND;
    }

    private static boolean accepts(Class<?> type, Object arg) {
        if (arg == null) {
            return !type.isPrimitive();
        }
        if (type.isPrimitive()) {
            if (type == float.class) {
                return arg instanceof Float;
            }
            if (type == int.class) {
                return arg instanceof Integer;
            }
            if (type == boolean.class) {
                return arg instanceof Boolean;
            }
            if (type == double.class) {
                return arg instanceof Double;
            }
            return false;
        }
        return type.isInstance(arg);
    }

    private static Object invokeStatic(Class<?> c, String name, Class<?>[] types, Object... args) throws Exception {
        Method m = c.getMethod(name, types);
        return m.invoke(null, args);
    }
}
