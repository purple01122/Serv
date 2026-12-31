package dev.actorkit;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the blocks of a selected area into WorldData: the faces of every block (real model with textures when
 * possible), without faces hidden by neighbouring full blocks, so the inside of the area stays empty.
 */
final class AreaScanner {

    /** Not a gameplay limit: beyond this (256 x 256 x 256) the game runs out of memory and crashes. */
    static final int MAX_VOLUME = 256 * 256 * 256;

    /** Raised when the area is too big; the message is shown to the player. */
    static final class AreaTooBigException extends Exception {
        AreaTooBigException(String message) {
            super(message);
        }
    }

    // Direction order: down, up, north, south, west, east
    private static final int[][] DIRS = {{0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}};

    private AreaScanner() {
    }

    static long volume(BlockPos a, BlockPos b) {
        long sx = Math.abs(a.getX() - b.getX()) + 1L;
        long sy = Math.abs(a.getY() - b.getY()) + 1L;
        long sz = Math.abs(a.getZ() - b.getZ()) + 1L;
        return sx * sy * sz;
    }

    static int index(int x, int y, int z, int sy, int sz) {
        return (x * sy + y) * sz + z;
    }

    /** statesOut, if not null, must have volume entries and receives the block state of every cell. */
    static WorldData scan(Level level, BlockPos p1, BlockPos p2, BlockState[] statesOut) throws AreaTooBigException {
        if (volume(p1, p2) > MAX_VOLUME) {
            throw new AreaTooBigException("Область не помещается в память (больше 256x256x256)");
        }
        BlockModelReader.clearCache();
        int x0 = Math.min(p1.getX(), p2.getX());
        int y0 = Math.min(p1.getY(), p2.getY());
        int z0 = Math.min(p1.getZ(), p2.getZ());
        int sx = Math.abs(p1.getX() - p2.getX()) + 1;
        int sy = Math.abs(p1.getY() - p2.getY()) + 1;
        int sz = Math.abs(p1.getZ() - p2.getZ()) + 1;
        int total = sx * sy * sz;

        BlockState[] states = statesOut != null ? statesOut : new BlockState[total];
        boolean[] full = new boolean[total];
        // "opaque" = the block really hides what is behind it. Leaves, glass and ice have a full-cube shape but are
        // see-through (canOcclude is false), so the faces of the blocks next to them must stay.
        boolean[] opaque = new boolean[total];

        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = 0; x < sx; x++) {
            for (int y = 0; y < sy; y++) {
                for (int z = 0; z < sz; z++) {
                    pos.set(x0 + x, y0 + y, z0 + z);
                    BlockState state = level.getBlockState(pos);
                    int i = index(x, y, z, sy, sz);
                    states[i] = state;
                    if (!state.isAir()) {
                        full[i] = isFullCube(state.getShape(level, pos));
                        opaque[i] = state.canOcclude();
                    }
                }
            }
        }

        WorldData data = new WorldData();
        Map<BlockState, Integer> stateIds = new HashMap<>();
        boolean[] hidden = new boolean[6];
        for (int x = 0; x < sx; x++) {
            for (int y = 0; y < sy; y++) {
                for (int z = 0; z < sz; z++) {
                    int i = index(x, y, z, sy, sz);
                    BlockState state = states[i];
                    if (state.isAir()) {
                        // remembered so that a playback clears the place; air has no faces and is not exported
                        if (total <= 2_000_000) {
                            data.baseBlocks.add(new int[]{x0 + x, y0 + y, z0 + z, data.stateId("minecraft:air")});
                        }
                        continue;
                    }
                    // the block itself, so a playback can put it back into a world
                    Integer sid = stateIds.get(state);
                    if (sid == null) {
                        String text = BlockStates.encode(state);
                        sid = text == null ? -1 : data.stateId(text);
                        stateIds.put(state, sid);
                    }
                    if (sid >= 0) {
                        data.baseBlocks.add(new int[]{x0 + x, y0 + y, z0 + z, sid});
                    }
                    for (int d = 0; d < 6; d++) {
                        int nx = x + DIRS[d][0];
                        int ny = y + DIRS[d][1];
                        int nz = z + DIRS[d][2];
                        boolean inside = nx >= 0 && ny >= 0 && nz >= 0 && nx < sx && ny < sy && nz < sz;
                        int ni = inside ? index(nx, ny, nz, sy, sz) : -1;
                        // hidden by an opaque full block; two blocks of the same see-through kind (glass next to glass)
                        // also hide each other, as in the game
                        hidden[d] = inside && full[ni]
                                && (opaque[ni] || states[ni].getBlock() == state.getBlock());
                    }
                    pos.set(x0 + x, y0 + y, z0 + z);
                    CellBuilder.addCell(data, data.base, level, state, pos, hidden);
                }
            }
        }
        return data;
    }

    static boolean isFullCube(VoxelShape shape) {
        if (shape.isEmpty()) {
            return false;
        }
        List<AABB> list = shape.toAabbs();
        if (list.size() != 1) {
            return false;
        }
        AABB b = list.get(0);
        return b.minX <= 0.001 && b.minY <= 0.001 && b.minZ <= 0.001
                && b.maxX >= 0.999 && b.maxY >= 0.999 && b.maxZ >= 0.999;
    }
}
