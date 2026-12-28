package dev.actorkit;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Predicate;

/**
 * Reads the faces of a block model through reflection, so a rename in the game's classes does not break the
 * build; if something is not found the caller falls back to simple boxes. Knows nothing about Minecraft classes.
 */
final class BakedQuadReader {

    /** A face of a block model: corners x, y, z in block units (0..1) and u, v (0..1 on its sprite). */
    static final class ModelQuad {
        final float[] v = new float[20];
        /** Sprite name such as "minecraft:block/stone", or null if it could not be read. */
        String sprite;
        /** -1 if the face is not tinted, otherwise the tint index the game uses for biome colours. */
        int tintIndex = -1;
        /** Index of the block side that hides this face (Direction ordinal), -1 if it is never hidden. */
        int cull = -1;
    }

    private BakedQuadReader() {
    }

    /**
     * Asks the model for all its faces. directions is the list of block sides (Direction.values()),
     * random is a RandomSource. Returns null if the model has no known way to give its faces.
     */
    static List<ModelQuad> quadsFromModel(Object model, Object random, Object[] directions) {
        try {
            List<Object> parts = new ArrayList<>();
            Method collect2 = find(model.getClass(), "collectParts", 2);
            if (collect2 != null) {
                collect2.invoke(model, random, parts);
            } else {
                Method collect1 = find(model.getClass(), "collectParts", 1);
                if (collect1 != null) {
                    Object r = collect1.invoke(model, random);
                    if (r instanceof Collection<?> c) {
                        parts.addAll(c);
                    }
                } else if (find(model.getClass(), "getQuads", 1) != null) {
                    parts.add(model); // the model itself hands out faces
                } else {
                    return null;
                }
            }

            List<ModelQuad> result = new ArrayList<>();
            for (Object part : parts) {
                Method getQuads = find(part.getClass(), "getQuads", 1);
                if (getQuads == null) {
                    continue;
                }
                collectFrom(part, getQuads, null, -1, result);
                for (int i = 0; i < directions.length; i++) {
                    collectFrom(part, getQuads, directions[i], i, result);
                }
            }
            return result;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void collectFrom(Object part, Method getQuads, Object direction, int cullIndex, List<ModelQuad> out)
            throws ReflectiveOperationException {
        Object list = getQuads.invoke(part, direction);
        if (!(list instanceof Collection<?> quads)) {
            return;
        }
        for (Object q : quads) {
            ModelQuad mq = readQuad(q);
            if (mq != null) {
                mq.cull = cullIndex;
                out.add(mq);
            }
        }
    }

    /** One baked quad: four corners (position0..3), four packed texture coordinates, the sprite, the tint. */
    static ModelQuad readQuad(Object q) {
        ModelQuad mq = new ModelQuad();
        Object sprite = deepFind(q, o -> o.getClass().getName().contains("TextureAtlasSprite"), 2);
        if (sprite == null) {
            return null;
        }
        float u0 = readFloatAny(sprite, "getU0", "u0");
        float u1 = readFloatAny(sprite, "getU1", "u1");
        float v0 = readFloatAny(sprite, "getV0", "v0");
        float v1 = readFloatAny(sprite, "getV1", "v1");
        if (Float.isNaN(u0) || Float.isNaN(u1) || Float.isNaN(v0) || Float.isNaN(v1) || u1 == u0 || v1 == v0) {
            return null;
        }
        mq.sprite = spriteName(sprite);
        mq.tintIndex = (int) deepNumber(q, "tintIndex", -1);

        for (int i = 0; i < 4; i++) {
            Object p = ModelReflect.readMember(q, "position" + i);
            float x = ModelReflect.readFloat(p, "x");
            float y = ModelReflect.readFloat(p, "y");
            float z = ModelReflect.readFloat(p, "z");
            Object packed = ModelReflect.readMember(q, "packedUV" + i);
            if (Float.isNaN(x) || Float.isNaN(y) || Float.isNaN(z) || !(packed instanceof Number n)) {
                return null;
            }
            long bits = n.longValue();
            float a = Float.intBitsToFloat((int) bits);
            float b = Float.intBitsToFloat((int) (bits >>> 32));
            // the game packs u in the low half and v in the high half; if that does not fit the sprite, try the other way
            float u = a;
            float v = b;
            if (!inside(a, u0, u1) || !inside(b, v0, v1)) {
                if (inside(b, u0, u1) && inside(a, v0, v1)) {
                    u = b;
                    v = a;
                }
            }
            mq.v[i * 5] = x;
            mq.v[i * 5 + 1] = y;
            mq.v[i * 5 + 2] = z;
            mq.v[i * 5 + 3] = (u - u0) / (u1 - u0);
            mq.v[i * 5 + 4] = (v - v0) / (v1 - v0);
        }
        return mq;
    }

    private static boolean inside(float value, float a, float b) {
        float lo = Math.min(a, b) - 0.001F;
        float hi = Math.max(a, b) + 0.001F;
        return value >= lo && value <= hi;
    }

    private static String spriteName(Object sprite) {
        Object contents = ModelReflect.readMember(sprite, "contents");
        Object name = ModelReflect.readMember(contents, "name");
        if (name == null) {
            name = ModelReflect.readMember(sprite, "name");
        }
        return name == null ? null : name.toString();
    }

    // ---------------------------------------------------------------- reflection helpers

    private static Method find(Class<?> c, String name, int params) {
        for (Method m : c.getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == params) {
                try {
                    m.setAccessible(true);
                } catch (Throwable ignored) {
                    // still try to call it
                }
                return m;
            }
        }
        return null;
    }

    private static float readFloatAny(Object o, String... names) {
        for (String n : names) {
            float v = ModelReflect.readFloat(o, n);
            if (!Float.isNaN(v)) {
                return v;
            }
        }
        return Float.NaN;
    }

    /** Looks in the fields of o, and one or two levels deeper, for the first object that passes the test. */
    private static Object deepFind(Object o, Predicate<Object> test, int depth) {
        if (o == null) {
            return null;
        }
        for (Class<?> c = o.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object v = f.get(o);
                    if (v == null || v.getClass().isPrimitive() || v instanceof Number || v instanceof String
                            || v instanceof Boolean || v.getClass().isArray()) {
                        continue;
                    }
                    if (test.test(v)) {
                        return v;
                    }
                    if (depth > 0 && !v.getClass().getName().startsWith("java.")) {
                        Object r = deepFind(v, test, depth - 1);
                        if (r != null) {
                            return r;
                        }
                    }
                } catch (Throwable ignored) {
                    // next field
                }
            }
        }
        return null;
    }

    private static double deepNumber(Object o, String name, double fallback) {
        Object v = ModelReflect.readMember(o, name);
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        Object nested = deepFind(o, x -> ModelReflect.readMember(x, name) instanceof Number, 2);
        if (nested != null) {
            return ((Number) ModelReflect.readMember(nested, name)).doubleValue();
        }
        return fallback;
    }
}
