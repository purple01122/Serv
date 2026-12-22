package dev.actorkit;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * Asks the game's own renderer how it turns the whole body of a living entity: lying down when swimming or crawling,
 * tilting forward when gliding with elytra, lying in a bed, falling over when dead. These turns are not part of the
 * model parts (the renderer does them before it draws the parts), so the part poses alone never show them.
 * The renderer's own method is called, so every case of the game is covered without copying its maths.
 * Everything is found by reflection, so a rename in the game cannot stop the mod from building; if something is not
 * found, capture returns null and the recording simply has no body turn (as before).
 * Knows nothing about Minecraft classes except by name, so it can be tested on its own.
 */
final class PoseCapture {

    /** The turn of the body (a quaternion) and the shift that comes with it, in blocks, relative to the entity's feet. */
    static final class Result {
        float qx, qy, qz, qw;
        float tx, ty, tz;
    }

    /** Set to a short text when something could not be read; the caller may write it to the log once. */
    static volatile String problem = null;

    private static boolean failed = false;
    private static Class<?> rendererClass;
    private static Method setup;
    private static Constructor<?> poseStackCtor;
    private static Method lastMethod;
    private static Method poseMethod;
    private static Method getMethod;

    private PoseCapture() {
    }

    /**
     * renderer: the LivingEntityRenderer of the entity, state: its render state (already filled in),
     * bodyRot: the body yaw in degrees (the same number the game gives to the renderer).
     * Returns null if nothing special is going on (the body just stands and turns around) or if it cannot be read.
     */
    static Result capture(Object renderer, Object state, float bodyRot) {
        if (failed || renderer == null || state == null) {
            return null;
        }
        try {
            if (setup == null || rendererClass != renderer.getClass()) {
                init(renderer);
            }
            Object stack = poseStackCtor.newInstance();
            Class<?>[] types = setup.getParameterTypes();
            Object[] args = new Object[types.length];
            int floats = 0;
            for (int i = 0; i < types.length; i++) {
                Class<?> t = types[i];
                if (t == float.class) {
                    // first float is the body yaw, the second is the scale of the entity
                    args[i] = floats == 0 ? bodyRot : scaleOf(state);
                    floats++;
                } else if (t == double.class) {
                    args[i] = (double) (floats == 0 ? bodyRot : scaleOf(state));
                    floats++;
                } else if (t.isInstance(stack)) {
                    args[i] = stack;
                } else if (t.isInstance(state)) {
                    args[i] = state;
                } else {
                    throw new IllegalStateException("unknown parameter " + t.getName());
                }
            }
            setup.invoke(renderer, args);

            Object pose = lastMethod.invoke(stack);
            Object matrix = poseMethod.invoke(pose);
            if (getMethod == null) {
                getMethod = matrix.getClass().getMethod("get", float[].class);
            }
            float[] m = new float[16];
            getMethod.invoke(matrix, (Object) m);
            return fromColumnMajor(m, bodyRot);
        } catch (Throwable t) {
            failed = true;
            problem = "поворот тела не читается: " + t;
            return null;
        }
    }

    private static void init(Object renderer) throws ReflectiveOperationException {
        rendererClass = renderer.getClass();
        ClassLoader loader = rendererClass.getClassLoader();
        Class<?> poseStackClass = Class.forName("com.mojang.blaze3d.vertex.PoseStack", true, loader);
        poseStackCtor = poseStackClass.getConstructor();
        lastMethod = poseStackClass.getMethod("last");
        poseMethod = lastMethod.getReturnType().getMethod("pose");
        getMethod = null;

        // the most specific version of setupRotations (the player renderer has its own)
        setup = null;
        for (Class<?> c = rendererClass; c != null && c != Object.class && setup == null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals("setupRotations") || Modifier.isStatic(m.getModifiers()) || m.isSynthetic()) {
                    continue;
                }
                boolean hasStack = false;
                for (Class<?> p : m.getParameterTypes()) {
                    if (p.isAssignableFrom(poseStackClass)) {
                        hasStack = true;
                    }
                }
                if (hasStack) {
                    m.setAccessible(true);
                    setup = m;
                    break;
                }
            }
        }
        if (setup == null) {
            throw new NoSuchMethodException("setupRotations");
        }
    }

    private static float scaleOf(Object state) {
        Object v = ModelReflect.readMember(state, "scale");
        return v instanceof Number n ? n.floatValue() : 1F;
    }

    /**
     * Turns a 4x4 matrix (16 numbers, column after column) into a quaternion and a shift. Returns null if the result is
     * the plain "turn around the vertical axis by 180 - bodyRot" that every entity gets anyway.
     */
    static Result fromColumnMajor(float[] m, float bodyRot) {
        // the three columns of the rotation part, without any scale
        float[][] c = new float[3][3];
        for (int col = 0; col < 3; col++) {
            float x = m[col * 4], y = m[col * 4 + 1], z = m[col * 4 + 2];
            float len = (float) Math.sqrt(x * x + y * y + z * z);
            if (len < 1e-6F) {
                return null;
            }
            c[col][0] = x / len;
            c[col][1] = y / len;
            c[col][2] = z / len;
        }
        // r[row][col]
        float r00 = c[0][0], r10 = c[0][1], r20 = c[0][2];
        float r01 = c[1][0], r11 = c[1][1], r21 = c[1][2];
        float r02 = c[2][0], r12 = c[2][1], r22 = c[2][2];

        float qx, qy, qz, qw;
        float trace = r00 + r11 + r22;
        if (trace > 0F) {
            float s = (float) Math.sqrt(trace + 1F) * 2F;
            qw = 0.25F * s;
            qx = (r21 - r12) / s;
            qy = (r02 - r20) / s;
            qz = (r10 - r01) / s;
        } else if (r00 > r11 && r00 > r22) {
            float s = (float) Math.sqrt(1F + r00 - r11 - r22) * 2F;
            qw = (r21 - r12) / s;
            qx = 0.25F * s;
            qy = (r01 + r10) / s;
            qz = (r02 + r20) / s;
        } else if (r11 > r22) {
            float s = (float) Math.sqrt(1F + r11 - r00 - r22) * 2F;
            qw = (r02 - r20) / s;
            qx = (r01 + r10) / s;
            qy = 0.25F * s;
            qz = (r12 + r21) / s;
        } else {
            float s = (float) Math.sqrt(1F + r22 - r00 - r11) * 2F;
            qw = (r10 - r01) / s;
            qx = (r02 + r20) / s;
            qy = (r12 + r21) / s;
            qz = 0.25F * s;
        }
        float n = (float) Math.sqrt(qx * qx + qy * qy + qz * qz + qw * qw);
        if (n < 1e-6F) {
            return null;
        }
        qx /= n;
        qy /= n;
        qz /= n;
        qw /= n;

        float tx = m[12], ty = m[13], tz = m[14];

        // the ordinary turn: around Y by (180 - bodyRot)
        double half = Math.toRadians(180.0 - bodyRot) / 2.0;
        float bx = 0F, by = (float) Math.sin(half), bz = 0F, bw = (float) Math.cos(half);
        float dot = Math.abs(qx * bx + qy * by + qz * bz + qw * bw);
        boolean plainTurn = dot > 0.99995F;
        boolean noShift = Math.abs(tx) < 0.001F && Math.abs(ty) < 0.001F && Math.abs(tz) < 0.001F;
        if (plainTurn && noShift) {
            return null;
        }
        Result res = new Result();
        res.qx = qx;
        res.qy = qy;
        res.qz = qz;
        res.qw = qw;
        res.tx = tx;
        res.ty = ty;
        res.tz = tz;
        return res;
    }
}
