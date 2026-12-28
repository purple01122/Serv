package dev.actorkit;

import java.util.Arrays;
import java.util.List;

/**
 * Draws a small picture of a model with its skin, turned by an angle. It is a tiny software renderer (every quad of the
 * model is drawn pixel by pixel with the nearest texel, so the picture is blocky like the game), so it needs nothing from
 * the game and looks the same on every version. It draws the same quads that the export uses, so the preview shows what
 * the exported model will look like, also for a model from a file.
 * This class knows nothing about Minecraft, so it can be tested on its own.
 */
final class SkinPreview {

    private SkinPreview() {
    }

    /** A plain grey-blue player for when no skin is known: the base layer is filled, the second layer is empty. */
    static PngTool.Image placeholderSkin() {
        int[] px = new int[64 * 64];
        for (int y = 0; y < 32; y++) {
            for (int x = 0; x < 64; x++) {
                boolean hatArea = y < 16 && x >= 32;
                px[y * 64 + x] = hatArea ? 0 : 0xFF8795AB;
            }
        }
        for (int y = 48; y < 64; y++) {
            for (int x = 16; x < 48; x++) {
                px[y * 64 + x] = 0xFF8795AB;
            }
        }
        return new PngTool.Image(64, 64, px);
    }

    /** The usual player with wide or slim arms. A skin in the old 64x32 layout gets the left limbs from the right ones. */
    static int[] render(PngTool.Image skin, boolean slim, double yawDeg, double pitchDeg, int outW, int outH) {
        if (skin != null && skin.h * 2 == skin.w) {
            return render(skin, legacyPlayer(), yawDeg, pitchDeg, outW, outH);
        }
        return render(skin, ModelFile.standard(slim).all, yawDeg, pitchDeg, outW, outH);
    }

    /** The player of the old skin layout: no second layer, the left arm and leg are the mirrored right ones. */
    static List<float[]> legacyPlayer() {
        List<float[]> q = new java.util.ArrayList<>();
        q.addAll(ModelFile.cube(64, 32, 0, 0, -4, -8, -4, 8, 8, 8, 0, false, null));
        q.addAll(ModelFile.cube(64, 32, 16, 16, -4, 0, -2, 8, 12, 4, 0, false, null));
        q.addAll(ModelFile.cube(64, 32, 40, 16, -8, 0, -2, 4, 12, 4, 0, false, null));
        q.addAll(ModelFile.cube(64, 32, 40, 16, 4, 0, -2, 4, 12, 4, 0, true, null));
        q.addAll(ModelFile.cube(64, 32, 0, 16, -3.9F, 12, -2, 4, 12, 4, 0, false, null));
        q.addAll(ModelFile.cube(64, 32, 0, 16, -0.1F, 12, -2, 4, 12, 4, 0, true, null));
        return q;
    }

    /**
     * Returns outW x outH pixels (0xAARRGGBB, transparent where there is nothing).
     * quads: the model (see ModelFile.Model.all). yaw turns it around (0 = seen from the front), pitch looks from above.
     */
    static int[] render(PngTool.Image skin, List<float[]> quads, double yawDeg, double pitchDeg, int outW, int outH) {
        int[] out = new int[outW * outH];
        if (skin == null) {
            skin = placeholderSkin();
        }
        float[] depth = new float[outW * outH];
        Arrays.fill(depth, Float.MAX_VALUE);

        float cy = (float) Math.cos(Math.toRadians(yawDeg)), sy = (float) Math.sin(Math.toRadians(yawDeg));
        float cp = (float) Math.cos(Math.toRadians(pitchDeg)), sp = (float) Math.sin(Math.toRadians(pitchDeg));

        // the model must fit the picture whatever its size and however it is turned
        float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE, radius = 1;
        for (float[] q : quads) {
            for (int k = 0; k < 4; k++) {
                minY = Math.min(minY, q[k * 5 + 1]);
                maxY = Math.max(maxY, q[k * 5 + 1]);
                radius = Math.max(radius, (float) Math.hypot(q[k * 5], q[k * 5 + 2]));
            }
        }
        if (quads.isEmpty()) {
            return out;
        }
        float height = Math.max(1F, maxY - minY);
        float scale = Math.min(outW / (2 * radius * 1.06F), outH / (height * cp + 2 * radius * sp + 2F));
        float midX = outW / 2F;
        float midY = outH / 2F;
        float modelMidY = (minY + maxY) / 2F;

        float[] a = new float[3], b = new float[3], c = new float[3], d = new float[3];
        for (float[] q : quads) {
            // outward normal (the corners go round the face the same way for every face)
            float ax = q[5] - q[0], ay = q[6] - q[1], az = q[7] - q[2];
            float bx = q[10] - q[0], by = q[11] - q[1], bz = q[12] - q[2];
            float nx = ay * bz - az * by;
            float ny = az * bx - ax * bz;
            float nz = ax * by - ay * bx;
            float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (len < 1e-9F) {
                continue;
            }
            nx /= len;
            ny /= len;
            nz /= len;
            // the normal after turning; a face that looks away from the camera (at -z) is skipped
            float nxr = nx * cy + nz * sy;
            float nzr = -nx * sy + nz * cy;
            float nyv = ny * cp - nzr * sp;
            float nzv = ny * sp + nzr * cp;
            if (nzv >= -0.001F) {
                continue;
            }
            float light = nxr * 0.25F + nyv * -0.75F + nzv * -0.6F;
            float shade = 0.55F + 0.45F * Math.max(0F, light / 0.992F);

            project(q, 0, cy, sy, cp, sp, a);
            project(q, 1, cy, sy, cp, sp, b);
            project(q, 2, cy, sy, cp, sp, c);
            project(q, 3, cy, sy, cp, sp, d);
            float s0x = midX + a[0] * scale, s0y = midY + (a[1] - modelMidY * cp) * scale;
            float e1x = (b[0] - a[0]) * scale, e1y = (b[1] - a[1]) * scale;
            float e2x = (d[0] - a[0]) * scale, e2y = (d[1] - a[1]) * scale;
            float det = e1x * e2y - e1y * e2x;
            if (Math.abs(det) < 1e-3F) {
                continue;
            }
            float minSx = Math.min(Math.min(0, e1x), Math.min(e2x, e1x + e2x));
            float maxSx = Math.max(Math.max(0, e1x), Math.max(e2x, e1x + e2x));
            float minSy = Math.min(Math.min(0, e1y), Math.min(e2y, e1y + e2y));
            float maxSy = Math.max(Math.max(0, e1y), Math.max(e2y, e1y + e2y));
            int xa = Math.max(0, (int) Math.floor(s0x + minSx));
            int xb = Math.min(outW - 1, (int) Math.ceil(s0x + maxSx));
            int ya = Math.max(0, (int) Math.floor(s0y + minSy));
            int yb = Math.min(outH - 1, (int) Math.ceil(s0y + maxSy));
            float u0 = q[3], v0 = q[4];
            float du1 = q[8] - q[3], dv1 = q[9] - q[4];
            float du2 = q[18] - q[3], dv2 = q[19] - q[4];
            float dz1 = b[2] - a[2], dz2 = d[2] - a[2];
            for (int y = ya; y <= yb; y++) {
                float py = y + 0.5F - s0y;
                for (int x = xa; x <= xb; x++) {
                    float px = x + 0.5F - s0x;
                    float s = (px * e2y - py * e2x) / det;
                    float t = (e1x * py - e1y * px) / det;
                    if (s < 0F || s >= 1F || t < 0F || t >= 1F) {
                        continue;
                    }
                    float z = a[2] + s * dz1 + t * dz2;
                    int i = y * outW + x;
                    if (z >= depth[i]) {
                        continue;
                    }
                    float u = u0 + s * du1 + t * du2;
                    float v = v0 + s * dv1 + t * dv2;
                    int tx = Math.min(skin.w - 1, Math.max(0, (int) Math.floor(u * skin.w)));
                    int ty = Math.min(skin.h - 1, Math.max(0, (int) Math.floor(v * skin.h)));
                    int argb = skin.argb[ty * skin.w + tx];
                    if ((argb >>> 24) < 128) {
                        continue;
                    }
                    depth[i] = z;
                    int r = (int) (((argb >> 16) & 0xFF) * shade);
                    int g = (int) (((argb >> 8) & 0xFF) * shade);
                    int bl = (int) ((argb & 0xFF) * shade);
                    out[i] = 0xFF000000 | (r << 16) | (g << 8) | bl;
                }
            }
        }
        return out;
    }

    /** Turns corner k of the quad around the vertical axis and tips it forward: screen x, screen y (down) and depth. */
    private static void project(float[] q, int k, float cy, float sy, float cp, float sp, float[] out) {
        float x = q[k * 5], y = q[k * 5 + 1], z = q[k * 5 + 2];
        float x1 = x * cy + z * sy;
        float z1 = -x * sy + z * cy;
        out[0] = x1;
        out[1] = y * cp - z1 * sp;
        out[2] = y * sp + z1 * cp;
    }
}
