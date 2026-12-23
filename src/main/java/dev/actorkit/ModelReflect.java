package dev.actorkit;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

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

    /**
     * The faces of a cube as quads of 20 numbers: four corners, each x, y, z (model pixels) and u, v (0..1 on the texture).
     * Every quad is turned so that its corners go counter-clockwise seen from outside the cube.
     * Returns an empty list if the faces can not be read.
     */
    static List<float[]> cubeQuads(Object cube) {
        List<float[]> quads = new ArrayList<>();
        try {
            float[] fromFields = readBoundsFields(cube);
            float[] fromVertices = readBoundsVertices(cube);
            if (fromVertices == null) {
                return quads;
            }
            float k = 16F;
            if (fromFields != null) {
                double dField = diagonal(fromFields);
                k = Math.abs(diagonal(scaled(fromVertices, 16F)) - dField) <= Math.abs(diagonal(fromVertices) - dField) ? 16F : 1F;
            }
            float cx = (fromVertices[0] + fromVertices[3]) / 2F * k;
            float cy = (fromVertices[1] + fromVertices[4]) / 2F * k;
            float cz = (fromVertices[2] + fromVertices[5]) / 2F * k;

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
                    if (vertices == null || !vertices.getClass().isArray() || Array.getLength(vertices) != 4) {
                        continue;
                    }
                    float[] q = new float[20];
                    boolean ok = true;
                    for (int v = 0; v < 4; v++) {
                        Object vert = Array.get(vertices, v);
                        float x = readFloat(vert, "x");
                        float y = readFloat(vert, "y");
                        float z = readFloat(vert, "z");
                        if (Float.isNaN(x) || Float.isNaN(y) || Float.isNaN(z)) {
                            Object pos = readMember(vert, "pos");
                            x = readFloat(pos, "x");
                            y = readFloat(pos, "y");
                            z = readFloat(pos, "z");
                        }
                        float u = readFloat(vert, "u");
                        float w = readFloat(vert, "v");
                        if (Float.isNaN(x) || Float.isNaN(y) || Float.isNaN(z)) {
                            ok = false;
                            break;
                        }
                        q[v * 5] = x * k;
                        q[v * 5 + 1] = y * k;
                        q[v * 5 + 2] = z * k;
                        q[v * 5 + 3] = Float.isNaN(u) ? 0F : u;
                        q[v * 5 + 4] = Float.isNaN(w) ? 0F : w;
                    }
                    if (!ok) {
                        continue;
                    }
                    orientOutward(q, cx, cy, cz);
                    quads.add(q);
                }
            }
        } catch (Exception e) {
            return new ArrayList<>();
        }
        return quads;
    }

    /** If the quad faces the middle of the cube, swap two corners so it faces away from it. */
    private static void orientOutward(float[] q, float cx, float cy, float cz) {
        float ax = q[5] - q[0], ay = q[6] - q[1], az = q[7] - q[2];
        float bx = q[10] - q[0], by = q[11] - q[1], bz = q[12] - q[2];
        float nx = ay * bz - az * by;
        float ny = az * bx - ax * bz;
        float nz = ax * by - ay * bx;
        float mx = (q[0] + q[5] + q[10] + q[15]) / 4F - cx;
        float my = (q[1] + q[6] + q[11] + q[16]) / 4F - cy;
        float mz = (q[2] + q[7] + q[12] + q[17]) / 4F - cz;
        if (nx * mx + ny * my + nz * mz < 0F) {
            for (int c = 0; c < 5; c++) {
                float t = q[5 + c];
                q[5 + c] = q[15 + c];
                q[15 + c] = t;
            }
        }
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
