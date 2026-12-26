package dev.actorkit;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;

/**
 * Remembers the blocks of the chosen area when a recording starts, then watches the area every tick and
 * writes down every block that is broken or placed.
 */
final class WorldRecorder {

    private static final int MAX_EVENTS = 20_000;

    private final Level level;
    private final int x0, y0, z0, sx, sy, sz;
    private final BlockState[] previous;
    private final WorldData data;
    private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
    private final BlockPos[] corners;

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
        this.corners = new BlockPos[]{
                new BlockPos(x0, y0, z0), new BlockPos(x0 + sx - 1, y0, z0), new BlockPos(x0, y0, z0 + sz - 1),
                new BlockPos(x0 + sx - 1, y0 + sy - 1, z0 + sz - 1), new BlockPos(x0 + sx / 2, y0, z0 + sz / 2)};
    }

    int events() {
        return data.events.size();
    }

    /** Looks at the whole area once; call every game tick while recording. */
    void poll(int tick) {
        if (data.events.size() >= MAX_EVENTS) {
            return;
        }
        for (BlockPos c : corners) {
            if (!level.hasChunkAt(c)) {
                return; // the area is not loaded, a change here would only be the world unloading
            }
        }
        for (int x = 0; x < sx; x++) {
            for (int y = 0; y < sy; y++) {
                for (int z = 0; z < sz; z++) {
                    pos.set(x0 + x, y0 + y, z0 + z);
                    BlockState now = level.getBlockState(pos);
                    int i = AreaScanner.index(x, y, z, sy, sz);
                    BlockState before = previous[i];
                    if (now == before) {
                        continue;
                    }
                    previous[i] = now;
                    boolean hadSomething = CellBuilder.hasGeometry(level, before, pos);
                    boolean hasSomething = CellBuilder.hasGeometry(level, now, pos);
                    if (!hadSomething && !hasSomething) {
                        continue;
                    }
                    WorldData.Event e = new WorldData.Event();
                    e.tick = tick;
                    e.bx = pos.getX();
                    e.by = pos.getY();
                    e.bz = pos.getZ();
                    String text = BlockStates.encode(now);
                    e.state = text == null ? -1 : data.stateId(text);
                    List<WorldData.Quad> quads = new ArrayList<>();
                    CellBuilder.addCell(data, quads, level, now, pos, null);
                    e.quads.addAll(quads);
                    data.events.add(e);
                }
            }
        }
    }

    WorldData finish() {
        return data;
    }
}
