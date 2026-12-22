package dev.actorkit;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns the arms of a player model from wide (4 pixels, "Steve") into slim (3 pixels, "Alex") and back.
 * The model comes from the recording as quads (4 corners with x, y, z in model pixels, then u, v of each corner),
 * so the arm quads are changed in place of rebuilding the model: the outer side moves in or out by one pixel, and the
 * pictures on the faces are cut or widened exactly as the game lays out a slim arm on the skin.
 * This class knows nothing about Minecraft, so it can be tested on its own.
 */
final class PlayerArms {

    /** The player skin is 64 texels wide in the modern layout (the pictures in the quads are 0..1 of that). */
    private static final float TEX = 64F;
    private static final float EPS = 0.01F;

    private PlayerArms() {
    }

    /** True if the arm (or sleeve) quads describe a slim arm. A sleeve is 0.5 pixel wider than the arm, so sleeve = true. */
    static boolean isSlim(List<float[]> quads, boolean sleeve) {
        float min = Float.MAX_VALUE;
        float max = -Float.MAX_VALUE;
        for (float[] q : quads) {
            for (int k = 0; k < 4; k++) {
                min = Math.min(min, q[k * 5]);
                max = Math.max(max, q[k * 5]);
            }
        }
        float width = max - min - (sleeve ? 0.5F : 0F);
        return width < 3.5F;
    }

    /**
     * Returns new quads for the arm in the other width.
     * outerIsMin: the outer side of the arm (the side away from the body) is the one with the smaller x.
     */
    static List<float[]> convert(List<float[]> quads, boolean toSlim, boolean outerIsMin) {
        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
        float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        float minZ = Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
        float minU = Float.MAX_VALUE;
        for (float[] q : quads) {
            for (int k = 0; k < 4; k++) {
                minX = Math.min(minX, q[k * 5]);
                maxX = Math.max(maxX, q[k * 5]);
                minY = Math.min(minY, q[k * 5 + 1]);
                maxY = Math.max(maxY, q[k * 5 + 1]);
                minZ = Math.min(minZ, q[k * 5 + 2]);
                maxZ = Math.max(maxZ, q[k * 5 + 2]);
                minU = Math.min(minU, q[k * 5 + 3]);
            }
        }
        float uOff = Math.round(minU * TEX);          // where the box starts on the skin: the left edge of its "west" picture
        float dzTex = 4F;
        float oldDx = toSlim ? 4F : 3F;
        float newDx = toSlim ? 3F : 4F;
        float ratio = newDx / oldDx;
        float outerX = outerIsMin ? minX : maxX;
        float move = (toSlim ? 1F : -1F) * (outerIsMin ? 1F : -1F); // slim: the outer side comes in; wide: it goes out

        List<float[]> result = new ArrayList<>(quads.size());
        for (float[] q : quads) {
            float[] n = q.clone();
            boolean xConst = same(q, 0);
            boolean yConst = same(q, 1);
            boolean zConst = same(q, 2);

            if (xConst && Math.abs(q[0] - maxX) < EPS && Math.abs(q[0] - minX) >= EPS) {
                shiftU(n, (newDx - oldDx) / TEX);                      // the inner side picture follows the narrower front/back
            } else if (zConst && Math.abs(q[2] - minZ) < EPS) {
                stretchU(n, (uOff + dzTex) / TEX, (uOff + dzTex) / TEX, ratio);              // front
            } else if (zConst && Math.abs(q[2] - maxZ) < EPS) {
                stretchU(n, (uOff + 2 * dzTex + oldDx) / TEX, (uOff + 2 * dzTex + newDx) / TEX, ratio); // back
            } else if (yConst && Math.abs(q[1] - minY) < EPS) {
                stretchU(n, (uOff + dzTex) / TEX, (uOff + dzTex) / TEX, ratio);              // top
            } else if (yConst && Math.abs(q[1] - maxY) < EPS) {
                stretchU(n, (uOff + dzTex + oldDx) / TEX, (uOff + dzTex + newDx) / TEX, ratio);          // bottom
            }
            for (int k = 0; k < 4; k++) {
                if (Math.abs(q[k * 5] - outerX) < EPS) {
                    n[k * 5] += move;
                }
            }
            result.add(n);
        }
        return result;
    }

    /** True if the coordinate (0 = x, 1 = y, 2 = z) is the same in all four corners. */
    private static boolean same(float[] q, int axis) {
        for (int k = 1; k < 4; k++) {
            if (Math.abs(q[k * 5 + axis] - q[axis]) >= EPS) {
                return false;
            }
        }
        return true;
    }

    private static void shiftU(float[] q, float by) {
        for (int k = 0; k < 4; k++) {
            q[k * 5 + 3] += by;
        }
    }

    /** Maps u of every corner from the picture starting at oldStart to the picture starting at newStart, scaled by ratio. */
    private static void stretchU(float[] q, float oldStart, float newStart, float ratio) {
        for (int k = 0; k < 4; k++) {
            q[k * 5 + 3] = newStart + (q[k * 5 + 3] - oldStart) * ratio;
        }
    }
}
