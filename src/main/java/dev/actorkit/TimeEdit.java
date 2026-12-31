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

    /** Speed waves: {start second, end second, speed on this piece of the take}. */
    private final List<float[]> waves;
    /** times.get(i) = new time of tick i without freeze frames; grows when asked. */
    private final List<Float> times = new ArrayList<>();

    TimeEdit(float speed, List<float[]> holds, List<float[]> waves) {
        this.waves = waves;
        this.speed = speed > 0F ? speed : 1F;
        this.holds = holds;
    }

    boolean isEmpty() {
        return speed == 1F && holds.isEmpty() && waves.isEmpty();
    }

    /** The new time (seconds) of a moment of the take, not counting a freeze frame that starts exactly there. */
    float time(int tick) {
        if (times.isEmpty()) {
            times.add(0F);
        }
        while (times.size() <= tick) {
            int last = times.size() - 1;
            times.add(times.get(last) + 0.05F / speedAt((last + 0.5F) / 20F));
        }
        float t = times.get(Math.max(0, tick));
        for (float[] h : holds) {
            if (Math.round(h[0] * 20F) < tick) {
                t += h[1] / speed;
            }
        }
        return t;
    }

    /** The speed at a second of the take. A wave starts and ends smoothly; a newer wave wins over an older one. */
    float speedAt(float second) {
        float result = 1F;
        for (float[] w : waves) {
            if (second < w[0] || second >= w[1]) {
                continue;
            }
            float ramp = Math.min(0.5F, (w[1] - w[0]) / 4F);
            float k = ramp <= 0F ? 1F : Math.min(1F, Math.min(second - w[0], w[1] - second) / ramp);
            result = (float) Math.pow(w[2], k);
        }
        return result * speed;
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
