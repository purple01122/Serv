package dev.actorkit;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Records a cube of blocks that moves with the player. Blocks that come into the cube appear in the export, blocks
 * that leave it disappear; breaking and placing inside the cube is recorded as usual.
 */
final class FollowRecorder extends BlockRecorder {

    private static final int CELLS_PER_TICK = 120_000;
    private static final int[][] DIRS = {{0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}};

    private interface Cell {
        void visit(int x, int y, int z);
    }

    private final Level level;
    private final int r;
    private final int size;
    private final Supplier<BlockPos> center;
    private final WorldData data;
    /** The cube as a ring: a block keeps its slot while it stays inside. */
    private final BlockState[] states;
    private final boolean[] visible;
    /** Blocks already listed for a playback. */
    private final Set<BlockPos> listed = new HashSet<>();
    private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
    private int cx, cy, cz;
    private int cursor = 0;

    FollowRecorder(Level level, int radius, Supplier<BlockPos> center) throws AreaScanner.AreaTooBigException {
        this.level = level;
        this.r = radius;
        this.size = radius * 2 + 1;
        this.center = center;
        BlockPos c = center.get();
        cx = c.getX();
        cy = c.getY();
        cz = c.getZ();
        BlockState[] first = new BlockState[size * size * size];
        data = AreaScanner.scan(level, new BlockPos(cx - r, cy - r, cz - r), new BlockPos(cx + r, cy + r, cz + r),
                first);
        states = new BlockState[first.length];
        visible = new boolean[first.length];
        for (int x = 0; x < size; x++) {
            for (int y = 0; y < size; y++) {
                for (int z = 0; z < size; z++) {
                    states[slot(cx - r + x, cy - r + y, cz - r + z)] = first[AreaScanner.index(x, y, z, size, size)];
                }
            }
        }
        for (WorldData.Quad q : data.base) {
            visible[slot(q.bx, q.by, q.bz)] = true;
        }
        for (int[] b : data.baseBlocks) {
            listed.add(new BlockPos(b[0], b[1], b[2]));
        }
    }

    private int slot(int x, int y, int z) {
        return (Math.floorMod(x, size) * size + Math.floorMod(y, size)) * size + Math.floorMod(z, size);
    }

    private boolean inside(int x, int y, int z) {
        return Math.abs(x - cx) <= r && Math.abs(y - cy) <= r && Math.abs(z - cz) <= r;
    }

    /** Visits the blocks of the cube around a that are not in the cube around b. */
    private void outside(int ax, int ay, int az, int bx, int by, int bz, Cell cell) {
        for (int x = ax - r; x <= ax + r; x++) {
            for (int y = ay - r; y <= ay + r; y++) {
                boolean shared = Math.abs(x - bx) <= r && Math.abs(y - by) <= r;
                for (int z = az - r; z <= az + r; z++) {
                    if (shared && Math.abs(z - bz) <= r) {
                        z = bz + r; // jump over the common part
                        continue;
                    }
                    cell.visit(x, y, z);
                }
            }
        }
    }

    @Override
    void poll(int tick) {
        BlockPos c = center.get();
        if (c != null && (c.getX() != cx || c.getY() != cy || c.getZ() != cz)) {
            int ox = cx, oy = cy, oz = cz;
            int nx = c.getX(), ny = c.getY(), nz = c.getZ();
            // first what is left behind, then what comes in: they use the same slots
            outside(ox, oy, oz, nx, ny, nz, (x, y, z) -> {
                int i = slot(x, y, z);
                if (visible[i]) {
                    add(tick, x, y, z, -1, new ArrayList<>());
                    visible[i] = false;
                }
            });
            cx = nx;
            cy = ny;
            cz = nz;
            outside(nx, ny, nz, ox, oy, oz, (x, y, z) -> {
                int i = slot(x, y, z);
                pos.set(x, y, z);
                BlockState state = level.getBlockState(pos);
                states[i] = state;
                visible[i] = false;
                if (state.isAir()) {
                    return;
                }
                List<WorldData.Quad> quads = faces(state, x, y, z);
                if (quads.isEmpty()) {
                    return;
                }
                visible[i] = true;
                add(tick, x, y, z, -1, quads);
                if (listed.add(new BlockPos(x, y, z))) {
                    int id = stateId(state);
                    if (id >= 0) {
                        data.baseBlocks.add(new int[]{x, y, z, id});
                    }
                }
            });
        }

        // blocks broken, placed or changed inside the cube
        Set<BlockPos> changed = new LinkedHashSet<>();
        for (int step = Math.min(states.length, CELLS_PER_TICK); step > 0; step--) {
            int i = cursor;
            cursor = (cursor + 1) % states.length;
            int x = cx - r + Math.floorMod(i / (size * size) - (cx - r), size);
            int y = cy - r + Math.floorMod((i / size) % size - (cy - r), size);
            int z = cz - r + Math.floorMod(i % size - (cz - r), size);
            pos.set(x, y, z);
            BlockState now = level.getBlockState(pos);
            if (now != states[i] && level.hasChunkAt(pos)) {
                states[i] = now;
                changed.add(new BlockPos(x, y, z));
            }
        }
        if (changed.isEmpty()) {
            return;
        }
        Set<BlockPos> affected = new LinkedHashSet<>(changed);
        for (BlockPos p : changed) {
            for (int[] d : DIRS) {
                int x = p.getX() + d[0], y = p.getY() + d[1], z = p.getZ() + d[2];
                if (inside(x, y, z) && !states[slot(x, y, z)].isAir()) {
                    affected.add(new BlockPos(x, y, z));
                }
            }
        }
        for (BlockPos p : affected) {
            int i = slot(p.getX(), p.getY(), p.getZ());
            BlockState state = states[i];
            List<WorldData.Quad> quads = state.isAir() ? new ArrayList<>() : faces(state, p.getX(), p.getY(), p.getZ());
            // only a real change is put back into a world by a playback; neighbours are for the export
            add(tick, p.getX(), p.getY(), p.getZ(), changed.contains(p) ? stateId(state) : -1, quads);
            visible[i] = !quads.isEmpty();
        }
    }

    private int stateId(BlockState state) {
        String text = BlockStates.encode(state);
        return text == null ? -1 : data.stateId(text);
    }

    private void add(int tick, int x, int y, int z, int state, List<WorldData.Quad> quads) {
        WorldData.Event e = new WorldData.Event();
        e.tick = tick;
        e.bx = x;
        e.by = y;
        e.bz = z;
        e.state = state;
        e.quads.addAll(quads);
        data.events.add(e);
    }

    /** The faces of a block that the blocks around it do not cover. */
    private List<WorldData.Quad> faces(BlockState state, int x, int y, int z) {
        boolean[] hidden = new boolean[6];
        for (int d = 0; d < 6; d++) {
            pos.set(x + DIRS[d][0], y + DIRS[d][1], z + DIRS[d][2]);
            BlockState other = level.getBlockState(pos);
            hidden[d] = !other.isAir() && AreaScanner.isFullCube(other.getShape(level, pos))
                    && (other.canOcclude() || other.getBlock() == state.getBlock());
        }
        List<WorldData.Quad> quads = new ArrayList<>();
        pos.set(x, y, z);
        CellBuilder.addCell(data, quads, level, state, pos, hidden);
        return quads;
    }

    @Override
    WorldData finish() {
        return data;
    }

    @Override
    int events() {
        return data.events.size();
    }
}
