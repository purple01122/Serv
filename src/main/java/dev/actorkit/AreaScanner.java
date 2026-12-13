package dev.actorkit;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns the blocks of a selected area into plain coloured boxes for the exporter.
 *
 * The shape of every block comes from the game (so slabs, stairs and fences keep their form),
 * the colour is the block's map colour. Faces that touch another full block are skipped, so the
 * inside of the area stays empty and the file stays small. No textures and no water yet.
 */
final class AreaScanner {

    /** Largest area in blocks (48 x 48 x 48). */
    static final int MAX_VOLUME = 48 * 48 * 48;
    /** Largest number of visible faces, to keep the file small enough for a phone. */
    static final int MAX_QUADS = 150_000;

    /** Raised when the area is too big; the message is shown to the player. */
    static final class AreaTooBigException extends Exception {
        AreaTooBigException(String message) {
            super(message);
        }
    }

    private static final int[][] DIRS = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};

    private AreaScanner() {
    }

    static long volume(BlockPos a, BlockPos b) {
        long sx = Math.abs(a.getX() - b.getX()) + 1L;
        long sy = Math.abs(a.getY() - b.getY()) + 1L;
        long sz = Math.abs(a.getZ() - b.getZ()) + 1L;
        return sx * sy * sz;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    static List<GlbExporter.StaticBox> scan(Level level, BlockPos p1, BlockPos p2) throws AreaTooBigException {
        if (volume(p1, p2) > MAX_VOLUME) {
            throw new AreaTooBigException("Область слишком большая (максимум 48x48x48)");
        }
        int x0 = Math.min(p1.getX(), p2.getX());
        int y0 = Math.min(p1.getY(), p2.getY());
        int z0 = Math.min(p1.getZ(), p2.getZ());
        int sx = Math.abs(p1.getX() - p2.getX()) + 1;
        int sy = Math.abs(p1.getY() - p2.getY()) + 1;
        int sz = Math.abs(p1.getZ() - p2.getZ()) + 1;
        int total = sx * sy * sz;

        List<AABB>[] shapes = new List[total];
        int[] colors = new int[total];
        boolean[] full = new boolean[total];

        // pass 1: read every block once
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = 0; x < sx; x++) {
            for (int y = 0; y < sy; y++) {
                for (int z = 0; z < sz; z++) {
                    pos.set(x0 + x, y0 + y, z0 + z);
                    BlockState state = level.getBlockState(pos);
                    if (state.isAir()) {
                        continue;
                    }
                    VoxelShape shape = state.getShape(level, pos);
                    if (shape.isEmpty()) {
                        continue;
                    }
                    List<AABB> list = shape.toAabbs();
                    if (list.isEmpty()) {
                        continue;
                    }
                    int i = index(x, y, z, sy, sz);
                    shapes[i] = list;
                    full[i] = isFullCube(list);
                    int rgb = 0x9E9E9E;
                    try {
                        int col = state.getMapColor(level, pos).col & 0xFFFFFF;
                        if (col != 0) {
                            rgb = col;
                        }
                    } catch (Throwable ignored) {
                        // keep the grey fallback
                    }
                    colors[i] = rgb;
                }
            }
        }

        // pass 2: boxes, skipping faces that are hidden by a neighbouring full block
        List<GlbExporter.StaticBox> result = new ArrayList<>();
        long quads = 0;
        for (int x = 0; x < sx; x++) {
            for (int y = 0; y < sy; y++) {
                for (int z = 0; z < sz; z++) {
                    int i = index(x, y, z, sy, sz);
                    if (shapes[i] == null) {
                        continue;
                    }
                    int mask = 0x3F;
                    if (full[i]) {
                        mask = 0;
                        for (int d = 0; d < 6; d++) {
                            int nx = x + DIRS[d][0];
                            int ny = y + DIRS[d][1];
                            int nz = z + DIRS[d][2];
                            boolean hidden = nx >= 0 && ny >= 0 && nz >= 0 && nx < sx && ny < sy && nz < sz
                                    && full[index(nx, ny, nz, sy, sz)];
                            if (!hidden) {
                                mask |= 1 << d;
                            }
                        }
                        if (mask == 0) {
                            continue;
                        }
                    }
                    for (AABB bb : shapes[i]) {
                        GlbExporter.StaticBox b = new GlbExporter.StaticBox();
                        b.x0 = (float) (x0 + x + bb.minX);
                        b.y0 = (float) (y0 + y + bb.minY);
                        b.z0 = (float) (z0 + z + bb.minZ);
                        b.x1 = (float) (x0 + x + bb.maxX);
                        b.y1 = (float) (y0 + y + bb.maxY);
                        b.z1 = (float) (z0 + z + bb.maxZ);
                        b.rgb = colors[i];
                        b.faceMask = mask;
                        result.add(b);
                        quads += Integer.bitCount(mask);
                    }
                    if (quads > MAX_QUADS) {
                        throw new AreaTooBigException("Слишком много граней, уменьши область");
                    }
                }
            }
        }
        return result;
    }

    private static int index(int x, int y, int z, int sy, int sz) {
        return (x * sy + y) * sz + z;
    }

    private static boolean isFullCube(List<AABB> list) {
        if (list.size() != 1) {
            return false;
        }
        AABB b = list.get(0);
        return b.minX <= 0.001 && b.minY <= 0.001 && b.minZ <= 0.001
                && b.maxX >= 0.999 && b.maxY >= 0.999 && b.maxZ >= 0.999;
    }
}
