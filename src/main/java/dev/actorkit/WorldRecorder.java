package dev.actorkit;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Remembers the blocks of the chosen area when a recording starts, then watches the area every tick and
 * writes down every block that is broken or placed.
 */
final class WorldRecorder extends BlockRecorder {

    /** A big area is looked through in pieces, this many blocks per tick, so the game does not freeze. */
    private static final int CELLS_PER_TICK = 120_000;

    private int cursor = 0;
    private final Set<BlockPos> opened = new HashSet<>();
    private final List<WorldData.Quad> openedQuads = new ArrayList<>();

    private final Level level;
    private final int x0, y0, z0, sx, sy, sz;
    private final BlockState[] previous;
    private final WorldData data;
    private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

    WorldRecorder(Level level, BlockPos p1, BlockPos p2) throws AreaScanner.AreaTooBigException {
        this.level = level;
        this.x0 = Math.min(p1.getX(), p2.getX());
        this.y0 = Math.min(p1.getY(), p2.getY());
        this.z0 = Math.min(p1.getZ(), p2.getZ());
        this.sx = Math.abs(p1.getX() - p2.getX()) + 1;
        this.sy = Math.abs(p1.getY() - p2.getY()) + 1;
        this.sz = Math.abs(p1.getZ() - p2.getZ()) + 1;
        this.previous = new BlockState[sx * sy * sz];
        this.data = AreaScanner.scan(level, p1, p2, previous);
    }

    int events() {
        return data.events.size();
    }

    /** Looks at the whole area once; call every game tick while recording. */
    void poll(int tick) {
        // 1) every block that was broken, placed or changed its state since it was last looked at
        Map<Integer, BlockState> changed = new LinkedHashMap<>();
        int total = previous.length;
        for (int step = Math.min(total, CELLS_PER_TICK); step > 0; step--) {
            int i = cursor;
            cursor = (cursor + 1) % total;
            setPos(i);
            BlockState now = level.getBlockState(pos);
            // a part of the area that is not loaded reads as air: that is not a broken block
            if (now != previous[i] && level.hasChunkAt(pos)) {
                changed.put(i, previous[i]);
                previous[i] = now;
            }
        }
        if (changed.isEmpty()) {
            return;
        }
        // 2) a changed block and its neighbours get all their faces: then breaking a block leaves no holes around it
        for (Map.Entry<Integer, BlockState> c : changed.entrySet()) {
            int i = c.getKey();
            open(i, c.getValue());
            for (int[] d : DIRS) {
                int n = neighbour(i, d);
                if (n >= 0) {
                    open(n, changed.containsKey(n) ? changed.get(n) : previous[n]);
                }
            }
        }
        // 3) what is there now
        for (Map.Entry<Integer, BlockState> c : changed.entrySet()) {
            BlockState now = previous[c.getKey()];
            setPos(c.getKey());
            if (!CellBuilder.hasGeometry(level, c.getValue(), pos) && !CellBuilder.hasGeometry(level, now, pos)) {
                continue;
            }
            setPos(c.getKey());
            WorldData.Event e = new WorldData.Event();
            e.tick = tick;
            e.bx = pos.getX();
            e.by = pos.getY();
            e.bz = pos.getZ();
            String text = BlockStates.encode(now);
            e.state = text == null ? -1 : data.stateId(text);
            CellBuilder.addCell(data, e.quads, level, now, pos, new boolean[6]);
            data.events.add(e);
        }
    }

    /** Once per block: remembers it with all six faces, in the state it had at the start of the take. */
    private void open(int i, BlockState start) {
        setPos(i);
        if (opened.add(pos.immutable())) {
            CellBuilder.addCell(data, openedQuads, level, start, pos, new boolean[6]);
        }
    }

    // Direction order: down, up, north, south, west, east
    private static final int[][] DIRS = {{0, -1, 0}, {0, 1, 0}, {0, 0, -1}, {0, 0, 1}, {-1, 0, 0}, {1, 0, 0}};

    /** Puts pos on the block with this index. */
    private void setPos(int i) {
        pos.set(x0 + i / (sy * sz), y0 + (i / sz) % sy, z0 + i % sz);
    }

    /** The index of the block next to i, or -1 outside the area. */
    private int neighbour(int i, int[] d) {
        int x = i / (sy * sz) + d[0];
        int y = (i / sz) % sy + d[1];
        int z = i % sz + d[2];
        if (x < 0 || y < 0 || z < 0 || x >= sx || y >= sy || z >= sz) {
            return -1;
        }
        return AreaScanner.index(x, y, z, sy, sz);
    }

    WorldData finish() {
        if (!openedQuads.isEmpty()) {
            data.base.removeIf(q -> opened.contains(new BlockPos(q.bx, q.by, q.bz)));
            data.base.addAll(openedQuads);
            openedQuads.clear();
        }
        return data;
    }
}
