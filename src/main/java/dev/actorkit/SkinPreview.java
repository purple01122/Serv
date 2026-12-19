package dev.actorkit;

import java.util.Arrays;

/**
 * Draws a small picture of a player model with its skin, turned by an angle. It is a tiny software renderer
 * (every texel of the skin is drawn as a small parallelogram), so it needs nothing from the game and looks the same on
 * every version. Used for the preview in the settings of a take.
 * This class knows nothing about Minecraft, so it can be tested on its own.
 */
final class SkinPreview {

    private SkinPreview() {
    }

    /** One box of the player model in model pixels (y points down, the player looks towards -z). */
    private record Box(int u, int v, float x, float y, float z, int dx, int dy, int dz, float grow, boolean overlay,
                       boolean leftLimb) {
    }

    private static Box[] boxes(boolean slim) {
        int arm = slim ? 3 : 4;
        return new Box[]{
                new Box(0, 0, -4, -8, -4, 8, 8, 8, 0, false, false),          // head
                new Box(16, 16, -4, 0, -2, 8, 12, 4, 0, false, false),        // body
                new Box(40, 16, slim ? -7 : -8, 0, -2, arm, 12, 4, 0, false, false),   // right arm
                new Box(32, 48, 4, 0, -2, arm, 12, 4, 0, false, true),        // left arm
                new Box(0, 16, -3.9F, 12, -2, 4, 12, 4, 0, false, false),     // right leg
                new Box(16, 48, -0.1F, 12, -2, 4, 12, 4, 0, false, true),     // left leg
                new Box(32, 0, -4, -8, -4, 8, 8, 8, 0.5F, true, false),       // hat
                new Box(16, 32, -4, 0, -2, 8, 12, 4, 0.25F, true, false),     // jacket
                new Box(40, 32, slim ? -7 : -8, 0, -2, arm, 12, 4, 0.25F, true, false), // right sleeve
                new Box(48, 48, 4, 0, -2, arm, 12, 4, 0.25F, true, true),     // left sleeve
                new Box(0, 32, -3.9F, 12, -2, 4, 12, 4, 0.25F, true, false),  // right pants
                new Box(0, 48, -0.1F, 12, -2, 4, 12, 4, 0.25F, true, true),   // left pants
        };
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

    /**
     * Returns outW x outH pixels (0xAARRGGBB, transparent where there is nothing).
     * yaw turns the player around (0 = seen from the front), pitch looks from above (a little is good).
     */
    static int[] render(PngTool.Image skin, boolean slim, double yawDeg, double pitchDeg, int outW, int outH) {
        int[] out = new int[outW * outH];
        if (skin == null) {
            skin = placeholderSkin();
        }
        boolean legacy = skin.h * 2 == skin.w;       // old 64x32 skins: left limbs copy the right ones, no second layer
        int k = Math.max(1, skin.w / 64);
        float[] depth = new float[outW * outH];
        Arrays.fill(depth, Float.MAX_VALUE);

        double yaw = Math.toRadians(yawDeg);
        double pitch = Math.toRadians(pitchDeg);
        float cy = (float) Math.cos(yaw), sy = (float) Math.sin(yaw);
        float cp = (float) Math.cos(pitch), sp = (float) Math.sin(pitch);
        float scale = Math.min(outW / 21F, outH / 35F);
        float midX = outW / 2F;
        float midY = outH / 2F;
        float modelMidY = 8F; // the model goes from y = -8 (top of the head) to y = 24 (feet)

        for (Box b : boxes(slim)) {
            if (legacy && b.overlay()) {
                continue;
            }
            boolean mirror = legacy && b.leftLimb();
            int u0 = b.u();
            int v0 = b.v();
            if (mirror) {
                // the left limb uses the picture of the right limb, mirrored
                u0 = b.u() == 32 ? 40 : 0;
                v0 = 16;
            }
            float x0 = b.x() - b.grow(), x1 = b.x() + b.dx() + b.grow();
            float y0 = b.y() - b.grow(), y1 = b.y() + b.dy() + b.grow();
            float z0 = b.z() - b.grow(), z1 = b.z() + b.dz() + b.grow();
            float W = x1 - x0, H = y1 - y0, D = z1 - z0;
            int dx = b.dx(), dy = b.dy(), dz = b.dz();

            // six faces: name, texture start (tu, tv), texels across (na) and down (nb)
            for (int face = 0; face < 6; face++) {
                int na, nb, tu, tv;
                float shade;
                switch (face) {
                    case 0 -> { na = dx; nb = dy; tu = u0 + dz; tv = v0 + dz; shade = 0.92F; }                 // front (-z)
                    case 1 -> { na = dx; nb = dy; tu = u0 + 2 * dz + dx; tv = v0 + dz; shade = 0.80F; }        // back (+z)
                    case 2 -> { na = dz; nb = dy; tu = mirror ? u0 + dz + dx : u0; tv = v0 + dz; shade = 0.72F; }   // min x
                    case 3 -> { na = dz; nb = dy; tu = mirror ? u0 : u0 + dz + dx; tv = v0 + dz; shade = 0.72F; }   // max x
                    case 4 -> { na = dx; nb = dz; tu = u0 + dz; tv = v0; shade = 1.00F; }                      // top (min y)
                    default -> { na = dx; nb = dz; tu = u0 + dz + dx; tv = v0; shade = 0.60F; }                // bottom (max y)
                }
                // normal of the face after turning, to skip faces that look away
                float nx0 = face == 2 ? -1 : (face == 3 ? 1 : 0);
                float ny0 = face == 4 ? -1 : (face == 5 ? 1 : 0);
                float nz0 = face == 0 ? -1 : (face == 1 ? 1 : 0);
                float nxr = nx0 * cy + nz0 * sy;
                float nzr = -nx0 * sy + nz0 * cy;
                float nzv = ny0 * sp + nzr * cp;
                if (nzv >= -0.001F) {
                    continue;
                }
                for (int bIdx = 0; bIdx < nb; bIdx++) {
                    for (int aIdx = 0; aIdx < na; aIdx++) {
                        int texU, texV = tv + bIdx;
                        // geometry of this texel: centre and the steps along the two directions of the face
                        float cx, cyy, cz, ax, ay, az, bx, by, bz;
                        int a = aIdx;
                        switch (face) {
                            case 0 -> {
                                int m = mirror ? dx - 1 - a : a;
                                cx = x0 + (m + 0.5F) / dx * W; cyy = y0 + (bIdx + 0.5F) / dy * H; cz = z0;
                                ax = W / dx; ay = 0; az = 0; bx = 0; by = H / dy; bz = 0;
                            }
                            case 1 -> {
                                int m = mirror ? dx - 1 - a : a;
                                cx = x1 - (m + 0.5F) / dx * W; cyy = y0 + (bIdx + 0.5F) / dy * H; cz = z1;
                                ax = -W / dx; ay = 0; az = 0; bx = 0; by = H / dy; bz = 0;
                            }
                            case 2 -> { // min x: viewer's right is -z for the normal layout; mirrored it reads the other way
                                float t = mirror ? (a + 0.5F) / dz : 1F - (a + 0.5F) / dz;
                                cx = x0; cyy = y0 + (bIdx + 0.5F) / dy * H; cz = z0 + t * D;
                                ax = 0; ay = 0; az = (mirror ? 1 : -1) * D / dz; bx = 0; by = H / dy; bz = 0;
                            }
                            case 3 -> {
                                float t = mirror ? 1F - (a + 0.5F) / dz : (a + 0.5F) / dz;
                                cx = x1; cyy = y0 + (bIdx + 0.5F) / dy * H; cz = z0 + t * D;
                                ax = 0; ay = 0; az = (mirror ? -1 : 1) * D / dz; bx = 0; by = H / dy; bz = 0;
                            }
                            case 4 -> {
                                int m = mirror ? dx - 1 - a : a;
                                cx = x0 + (m + 0.5F) / dx * W; cyy = y0; cz = z1 - (bIdx + 0.5F) / dz * D;
                                ax = W / dx; ay = 0; az = 0; bx = 0; by = 0; bz = -D / dz;
                            }
                            default -> {
                                int m = mirror ? dx - 1 - a : a;
                                cx = x0 + (m + 0.5F) / dx * W; cyy = y1; cz = z1 - (bIdx + 0.5F) / dz * D;
                                ax = W / dx; ay = 0; az = 0; bx = 0; by = 0; bz = -D / dz;
                            }
                        }
                        texU = tu + a;
                        int px = (texU * k + k / 2);
                        int py = (texV * k + k / 2);
                        if (px < 0 || py < 0 || px >= skin.w || py >= skin.h) {
                            continue;
                        }
                        int argb = skin.argb[py * skin.w + px];
                        if ((argb >>> 24) < 128) {
                            continue;
                        }
                        splat(out, depth, outW, outH, argb, shade, cx, cyy, cz, ax, ay, az, bx, by, bz,
                                cy, sy, cp, sp, scale, midX, midY, modelMidY);
                    }
                }
            }
        }
        return out;
    }

    /** Draws one texel (a small parallelogram) into the picture. */
    private static void splat(int[] out, float[] depth, int w, int h, int argb, float shade,
                              float cx, float cyy, float cz, float ax, float ay, float az, float bx, float by, float bz,
                              float cy, float sy, float cp, float sp, float scale, float midX, float midY, float modelMidY) {
        // centre and the two step vectors on the screen
        float[] c = project(cx, cyy, cz, cy, sy, cp, sp);
        float[] a = project(cx + ax, cyy + ay, cz + az, cy, sy, cp, sp);
        float[] b = project(cx + bx, cyy + by, cz + bz, cy, sy, cp, sp);
        float ex = (a[0] - c[0]) * scale, ey = (a[1] - c[1]) * scale;
        float fx = (b[0] - c[0]) * scale, fy = (b[1] - c[1]) * scale;
        float det = ex * fy - ey * fx;
        if (Math.abs(det) < 1e-4F) {
            return;
        }
        float sx = midX + c[0] * scale;
        float sY = midY + (c[1] - modelMidY * cp) * scale;
        float halfW = (Math.abs(ex) + Math.abs(fx)) / 2F;
        float halfH = (Math.abs(ey) + Math.abs(fy)) / 2F;
        int xa = Math.max(0, (int) Math.floor(sx - halfW));
        int xb = Math.min(w - 1, (int) Math.ceil(sx + halfW));
        int ya = Math.max(0, (int) Math.floor(sY - halfH));
        int yb = Math.min(h - 1, (int) Math.ceil(sY + halfH));
        int r = (int) (((argb >> 16) & 0xFF) * shade);
        int g = (int) (((argb >> 8) & 0xFF) * shade);
        int bl = (int) ((argb & 0xFF) * shade);
        int color = 0xFF000000 | (r << 16) | (g << 8) | bl;
        for (int y = ya; y <= yb; y++) {
            float dy = y + 0.5F - sY;
            for (int x = xa; x <= xb; x++) {
                float dx = x + 0.5F - sx;
                // dx, dy = s * e + t * f  ->  solve for s and t
                float s = (dx * fy - dy * fx) / det;
                float t = (ex * dy - ey * dx) / det;
                if (s >= -0.5F && s < 0.5F && t >= -0.5F && t < 0.5F) {
                    int i = y * w + x;
                    if (c[2] < depth[i]) {
                        depth[i] = c[2];
                        out[i] = color;
                    }
                }
            }
        }
    }

    /** Turns a point around the vertical axis and tips it forward; returns screen x, screen y (down) and depth. */
    private static float[] project(float x, float y, float z, float cy, float sy, float cp, float sp) {
        float x1 = x * cy + z * sy;
        float z1 = -x * sy + z * cy;
        float y2 = y * cp - z1 * sp;
        float z2 = y * sp + z1 * cp;
        return new float[]{x1, y2, z2};
    }
}
