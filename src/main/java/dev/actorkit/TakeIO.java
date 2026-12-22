package dev.actorkit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Reads a saved take (a .json file written by ActorKit) into the plain data the exporter uses. */
final class TakeIO {

    private TakeIO() {
    }

    static List<GlbExporter.Actor> load(Path file) throws IOException {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        Map<String, Object> root = MiniJson.obj(MiniJson.parse(text));
        List<GlbExporter.Actor> result = new ArrayList<>();
        for (Object ao : MiniJson.list(root.get("actors"))) {
            result.add(actor(MiniJson.obj(ao)));
        }
        return result;
    }

    private static GlbExporter.Actor actor(Map<String, Object> a) {
        GlbExporter.Actor g = new GlbExporter.Actor();
        g.name = MiniJson.str(a.get("name"), "actor");
        g.type = MiniJson.str(a.get("type"), "");
        g.player = MiniJson.bool(a.get("player"), false);
        g.textureId = MiniJson.str(a.get("texture"), null);
        String cpmTexture = MiniJson.str(a.get("cpmTexture"), null);
        if (cpmTexture != null && !cpmTexture.isEmpty()) {
            try {
                g.cpmTexturePng = java.util.Base64.getDecoder().decode(cpmTexture);
            } catch (IllegalArgumentException ignored) {
                // a damaged picture: the player keeps his ordinary skin
            }
        }

        // geometry: part -> list of quads (20 numbers) or, in old takes, boxes (6 numbers)
        for (Map.Entry<String, Object> e : MiniJson.obj(a.get("geometry")).entrySet()) {
            List<float[]> quads = new ArrayList<>();
            for (Object item : MiniJson.list(e.getValue())) {
                List<Object> nums = MiniJson.list(item);
                if (nums.size() == 20) {
                    quads.add(floats(nums, 20));
                } else if (nums.size() == 6) {
                    quads.addAll(GlbExporter.quadsFromBox(floats(nums, 6)));
                }
            }
            if (!quads.isEmpty()) {
                g.quads.put(e.getKey(), quads);
            }
        }

        for (Object fo : MiniJson.list(a.get("frames"))) {
            Map<String, Object> f = MiniJson.obj(fo);
            GlbExporter.Frame frame = new GlbExporter.Frame();
            frame.tick = (int) MiniJson.num(f.get("t"), 0);
            frame.x = MiniJson.num(f.get("x"), 0);
            frame.y = MiniJson.num(f.get("y"), 0);
            frame.z = MiniJson.num(f.get("z"), 0);
            frame.bodyYaw = (float) MiniJson.num(f.get("bodyYaw"), 0);
            frame.headYaw = (float) MiniJson.num(f.get("headYaw"), frame.bodyYaw);
            frame.pitch = (float) MiniJson.num(f.get("pitch"), 0);
            frame.pose = MiniJson.str(f.get("pose"), "STANDING");
            frame.mainHand = MiniJson.str(f.get("mainHand"), null);
            frame.swing = MiniJson.num(f.get("sw"), 0) > 0;
            List<Object> bq = MiniJson.list(f.get("q"));
            if (bq.size() >= 4) {
                frame.bodyTurn = floats(bq, 4);
                List<Object> bo = MiniJson.list(f.get("o"));
                frame.bodyShift = bo.size() >= 3 ? floats(bo, 3) : new float[3];
            }
            for (Map.Entry<String, Object> pe : MiniJson.obj(f.get("parts")).entrySet()) {
                Map<String, Object> po = MiniJson.obj(pe.getValue());
                GlbExporter.PartPose p = new GlbExporter.PartPose();
                List<Object> pp = MiniJson.list(po.get("p"));
                List<Object> rr = MiniJson.list(po.get("r"));
                List<Object> qq = MiniJson.list(po.get("q"));
                if (qq.size() >= 4) {
                    p.quat = floats(qq, 4);
                }
                if (pp.size() >= 3 && rr.size() >= 3) {
                    p.px = (float) MiniJson.num(pp.get(0), 0);
                    p.py = (float) MiniJson.num(pp.get(1), 0);
                    p.pz = (float) MiniJson.num(pp.get(2), 0);
                    p.rx = (float) MiniJson.num(rr.get(0), 0);
                    p.ry = (float) MiniJson.num(rr.get(1), 0);
                    p.rz = (float) MiniJson.num(rr.get(2), 0);
                }
                List<Object> ss = MiniJson.list(po.get("s"));
                if (ss.size() >= 3) {
                    p.sx = (float) MiniJson.num(ss.get(0), 1);
                    p.sy = (float) MiniJson.num(ss.get(1), 1);
                    p.sz = (float) MiniJson.num(ss.get(2), 1);
                }
                p.visible = MiniJson.bool(po.get("v"), true);
                frame.parts.put(pe.getKey(), p);
            }
            g.frames.add(frame);
        }
        return g;
    }

    private static float[] floats(List<Object> nums, int n) {
        float[] r = new float[n];
        for (int i = 0; i < n; i++) {
            r[i] = (float) MiniJson.num(nums.get(i), 0);
        }
        return r;
    }
}
