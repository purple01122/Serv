package dev.actorkit;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Reads the size of a model cube without compiling against its internals, so small changes
 * in the game's class layout do not break the build. Knows nothing about Minecraft classes.
 */
final class ModelReflect {

    private ModelReflect() {
    }

    /** {minX, minY, minZ, maxX, maxY, maxZ} in model pixels (1/16 block), or null if unreadable. */
    static float[] cubeBounds(Object cube) {
        float[] fromFields = readBoundsFields(cube);
        float[] fromVertices = readBoundsVertices(cube);
        if (fromVertices == null) {
            return fromFields;
        }
        if (fromFields == null) {
            return scaled(fromVertices, 16F);
        }
        // Vertices are normally stored in blocks (pixels / 16). Compare sizes to be sure.
        double dField = diagonal(fromFields);
        double d16 = diagonal(scaled(fromVertices, 16F));
        double d1 = diagonal(fromVertices);
        float k = Math.abs(d16 - dField) <= Math.abs(d1 - dField) ? 16F : 1F;
        return scaled(fromVertices, k);
    }

    private static float[] readBoundsFields(Object cube) {
        String[] names = {"minX", "minY", "minZ", "maxX", "maxY", "maxZ"};
        float[] b = new float[6];
        for (int i = 0; i < 6; i++) {
            float v = readFloat(cube, names[i]);
            if (Float.isNaN(v)) {
                return null;
            }
            b[i] = v;
        }
        return b;
    }

    private static float[] readBoundsVertices(Object cube) {
        float[] b = {Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY,
                Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY};
        boolean any = false;
        try {
            for (Field f : cube.getClass().getDeclaredFields()) {
                if (!f.getType().isArray()) {
                    continue;
                }
                f.setAccessible(true);
                Object polygons = f.get(cube);
                if (polygons == null) {
                    continue;
                }
                for (int i = 0; i < Array.getLength(polygons); i++) {
                    Object vertices = readMember(Array.get(polygons, i), "vertices");
                    if (vertices == null || !vertices.getClass().isArray()) {
                        continue;
                    }
                    for (int k = 0; k < Array.getLength(vertices); k++) {
                        Object v = Array.get(vertices, k);
                        float x = readFloat(v, "x");
                        float y = readFloat(v, "y");
                        float z = readFloat(v, "z");
                        if (Float.isNaN(x) || Float.isNaN(y) || Float.isNaN(z)) {
                            Object pos = readMember(v, "pos");
                            x = readFloat(pos, "x");
                            y = readFloat(pos, "y");
                            z = readFloat(pos, "z");
                        }
                        if (Float.isNaN(x) || Float.isNaN(y) || Float.isNaN(z)) {
                            continue;
                        }
                        b[0] = Math.min(b[0], x);
                        b[1] = Math.min(b[1], y);
                        b[2] = Math.min(b[2], z);
                        b[3] = Math.max(b[3], x);
                        b[4] = Math.max(b[4], y);
                        b[5] = Math.max(b[5], z);
                        any = true;
                    }
                }
            }
        } catch (Exception e) {
            return null;
        }
        return any ? b : null;
    }

    /** Field first (any visibility), then a no-argument method with the same name. */
    static Object readMember(Object o, String name) {
        if (o == null) {
            return null;
        }
        for (Class<?> c = o.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException ignored) {
                // try the parent class
            } catch (Exception e) {
                return null;
            }
        }
        try {
            Method m = o.getClass().getMethod(name);
            return m.invoke(o);
        } catch (Exception e) {
            return null;
        }
    }

    static float readFloat(Object o, String name) {
        Object v = readMember(o, name);
        return v instanceof Number n ? n.floatValue() : Float.NaN;
    }

    private static float[] scaled(float[] b, float k) {
        float[] r = new float[6];
        for (int i = 0; i < 6; i++) {
            r[i] = b[i] * k;
        }
        return r;
    }

    private static double diagonal(float[] b) {
        double dx = b[3] - b[0];
        double dy = b[4] - b[1];
        double dz = b[5] - b[2];
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }
}
