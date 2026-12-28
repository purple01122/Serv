package dev.actorkit;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.List;

/** Turns one block into faces for WorldData: its real model if it can be read, otherwise coloured boxes. */
final class CellBuilder {

    private CellBuilder() {
    }

    /** True if the block has anything to draw. */
    static boolean hasGeometry(Level level, BlockState state, BlockPos pos) {
        if (state.isAir()) {
            return false;
        }
        List<BakedQuadReader.ModelQuad> quads = BlockModelReader.quadsOf(state);
        if (quads != null && !quads.isEmpty()) {
            return true;
        }
        VoxelShape shape = state.getShape(level, pos);
        return !shape.isEmpty();
    }

    /**
     * Adds the faces of the block at pos to out. hiddenSides[i] says that the neighbour on side i (Direction order:
     * down, up, north, south, west, east) is a full block, so faces that look that way are skipped; may be null.
     */
    static void addCell(WorldData data, List<WorldData.Quad> out, Level level, BlockState state, BlockPos pos,
                        boolean[] hiddenSides) {
        if (state.isAir()) {
            return;
        }
        int bx = pos.getX();
        int by = pos.getY();
        int bz = pos.getZ();

        List<BakedQuadReader.ModelQuad> quads = BlockModelReader.quadsOf(state);
        if (quads != null && !quads.isEmpty()) {
            for (BakedQuadReader.ModelQuad mq : quads) {
                if (mq.cull >= 0 && hiddenSides != null && hiddenSides[mq.cull]) {
                    continue;
                }
                WorldData.Quad q = new WorldData.Quad();
                q.bx = bx;
                q.by = by;
                q.bz = bz;
                q.sprite = mq.sprite == null ? -1 : data.spriteId(mq.sprite);
                q.rgb = mq.tintIndex >= 0 ? BlockModelReader.tint(state, level, pos, mq.tintIndex) : 0xFFFFFF;
                for (int k = 0; k < 4; k++) {
                    q.v[k * 5] = bx + mq.v[k * 5];
                    q.v[k * 5 + 1] = by + mq.v[k * 5 + 1];
                    q.v[k * 5 + 2] = bz + mq.v[k * 5 + 2];
                    q.v[k * 5 + 3] = mq.v[k * 5 + 3];
                    q.v[k * 5 + 4] = mq.v[k * 5 + 4];
                }
                out.add(q);
            }
            return;
        }

        // fallback: the block's shape as plain coloured boxes
        VoxelShape shape = state.getShape(level, pos);
        if (shape.isEmpty()) {
            return;
        }
        int rgb = 0x9E9E9E;
        try {
            int col = state.getMapColor(level, pos).col & 0xFFFFFF;
            if (col != 0) {
                rgb = col;
            }
        } catch (Throwable ignored) {
            // grey
        }
        for (AABB bb : shape.toAabbs()) {
            for (float[] box : GlbExporter.quadsFromBox(new float[]{
                    (float) bb.minX, (float) bb.minY, (float) bb.minZ, (float) bb.maxX, (float) bb.maxY, (float) bb.maxZ})) {
                WorldData.Quad q = new WorldData.Quad();
                q.bx = bx;
                q.by = by;
                q.bz = bz;
                q.sprite = -1;
                q.rgb = rgb;
                for (int k = 0; k < 4; k++) {
                    q.v[k * 5] = bx + box[k * 5];
                    q.v[k * 5 + 1] = by + box[k * 5 + 1];
                    q.v[k * 5 + 2] = bz + box[k * 5 + 2];
                }
                out.add(q);
            }
        }
    }
}
