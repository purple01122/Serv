package dev.actorkit;

import java.util.ArrayList;
import java.util.List;

/**
 * The edits of the mini editor: a speed for the whole take and "freeze frames" (at some moment the pose is held for
 * a while). Only the times of the export change; the take file itself stays as it was recorded.
 */
final class TimeEdit {

    final float speed;
    /** {moment in the take in seconds, extra seconds to hold it} */
    private final List<float[]> holds;

    TimeEdit(float speed, List<float[]> holds) {
        this.speed = speed > 0F ? speed : 1F;
        this.holds = holds;
    }

    boolean isEmpty() {
        return speed == 1F && holds.isEmpty();
    }

    /** The new time (seconds) of a moment of the take, not counting a freeze frame that starts exactly there. */
    float time(int tick) {
        float t = tick / 20F;
        for (float[] h : holds) {
            if (Math.round(h[0] * 20F) < tick) {
                t += h[1];
            }
        }
        return t / speed;
    }

    /** Sets the new times of the frames; a freeze frame becomes a second copy of its frame, later in time. */
    void apply(GlbExporter.Actor actor) {
        if (isEmpty() || actor.frames.isEmpty()) {
            return;
        }
        List<GlbExporter.Frame> out = new ArrayList<>();
        int count = actor.frames.size();
        for (int i = 0; i < count; i++) {
            GlbExporter.Frame f = actor.frames.get(i);
            f.time = time(f.tick);
            out.add(f);
            float extra = 0F;
            for (float[] h : holds) {
                int at = Math.round(h[0] * 20F);
                // a moment past the end of the take holds its last frame
                if (at == f.tick || (i == count - 1 && at > f.tick)) {
                    extra += h[1];
                }
            }
            if (extra > 0F) {
                GlbExporter.Frame copy = f.copy();
                copy.time = f.time + extra / speed;
                out.add(copy);
            }
        }
        actor.frames.clear();
        actor.frames.addAll(out);
    }

    /** Block changes of the world follow the same times. */
    void apply(WorldData world) {
        if (isEmpty() || world == null) {
            return;
        }
        for (WorldData.Event e : world.events) {
            e.tick = Math.round(time(e.tick) * 20F);
        }
    }
}
