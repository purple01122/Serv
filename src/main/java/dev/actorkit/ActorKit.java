package dev.actorkit;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Writer;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * ActorKit 0.4: recording, menu, export of actors and blocks to .glb (no textures yet).
 *
 * Client-side mod. While recording, every game tick it looks at the living entities around
 * the player, asks the game's own renderer to pose their model, and writes position,
 * rotation and the transform of every model part into a JSON file.
 *
 * Open the menu:  key K (changeable in Controls)  or  /actorkit
 * Commands:       /actorkit start   /actorkit stop   /actorkit export   /actorkit area p1|p2|clear   /actorkit status
 * Output:         <game folder>/actorkit/take_<date>.json  and  take_<date>.glb
 */
public class ActorKit implements ClientModInitializer {

    public static final String MOD_ID = "actorkit";
    private static final Logger LOG = LoggerFactory.getLogger(MOD_ID);
    private static final Gson GSON = new GsonBuilder().create();

    /** Radius choices (blocks) offered in the menu. */
    private static final int[] RADII = {16, 32, 64};
    /** Safety limit so a forgotten recording cannot eat all memory: 5 minutes. */
    private static final long MAX_TICKS = 20L * 60L * 5L;

    /** Who is recorded. */
    public enum Filter {
        ALL("Все", "Все"),
        PLAYERS("Только игроки", "Игроки"),
        MOBS("Только мобы", "Мобы");

        public final String label;
        public final String shortLabel;

        Filter(String label, String shortLabel) {
            this.label = label;
            this.shortLabel = shortLabel;
        }

        boolean accepts(Entity e) {
            return switch (this) {
                case ALL -> true;
                case PLAYERS -> e instanceof Player;
                case MOBS -> !(e instanceof Player);
            };
        }
    }

    private static Field childrenField;
    private static Field cubesField;

    static {
        // ModelPart keeps its child parts (head, body, ...) in a private Map and its boxes in a private List.
        // We find them by type, so a renamed field does not break the build.
        for (Field f : ModelPart.class.getDeclaredFields()) {
            if (childrenField == null && Map.class.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                childrenField = f;
            } else if (cubesField == null && List.class.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                cubesField = f;
            }
        }
    }

    private static final class Actor {
        final String type;
        final String name;
        final boolean player;
        final JsonArray frames = new JsonArray();
        /** part path -> list of boxes {minX,minY,minZ,maxX,maxY,maxZ} in model pixels; read once per actor */
        JsonObject geometry;

        Actor(String type, String name, boolean player) {
            this.type = type;
            this.name = name;
            this.player = player;
        }
    }

    private KeyMapping openKey;

    private boolean recording = false;
    private long tick = 0;
    private long lastGameTime = Long.MIN_VALUE;
    private int poseFailures = 0;
    private Map<UUID, Actor> actors = new LinkedHashMap<>();
    /** The last finished recording, kept in memory so it can be exported to .glb. */
    private Map<UUID, Actor> lastTake = null;
    private String lastStamp = null;
    private String lastExportName = null;
    private boolean lastExportFailed = false;
    private String lastExportError = null;
    private BlockPos point1 = null;
    private BlockPos point2 = null;

    private Filter filter = Filter.ALL;
    private int radiusIndex = 1;
    private String lastSavedName = null;
    private boolean lastSaveFailed = false;
    private int menuOpenDelay = -1;

    // ---------------------------------------------------------------- init

    @Override
    public void onInitializeClient() {
        KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath(MOD_ID, "main"));
        openKey = KeyMappingHelper.registerKeyMapping(
                new KeyMapping("key.actorkit.open", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_K, category));

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(ClientCommands.literal("actorkit")
                        .executes(ctx -> {
                            // The chat screen closes right after a command, so the menu opens a few ticks later.
                            menuOpenDelay = 3;
                            return 1;
                        })
                        .then(ClientCommands.literal("start").executes(ctx -> {
                            ctx.getSource().sendFeedback(Component.literal(startRecording()));
                            return 1;
                        }))
                        .then(ClientCommands.literal("stop").executes(ctx -> {
                            ctx.getSource().sendFeedback(Component.literal(stopRecording()));
                            return 1;
                        }))
                        .then(ClientCommands.literal("export").executes(ctx -> {
                            ctx.getSource().sendFeedback(Component.literal(exportScene()));
                            return 1;
                        }))
                        .then(ClientCommands.literal("area")
                                .then(ClientCommands.literal("p1").executes(ctx -> {
                                    ctx.getSource().sendFeedback(Component.literal(setPoint(1)));
                                    return 1;
                                }))
                                .then(ClientCommands.literal("p2").executes(ctx -> {
                                    ctx.getSource().sendFeedback(Component.literal(setPoint(2)));
                                    return 1;
                                }))
                                .then(ClientCommands.literal("clear").executes(ctx -> {
                                    clearArea();
                                    ctx.getSource().sendFeedback(Component.literal("ActorKit: область сброшена."));
                                    return 1;
                                })))
                        .then(ClientCommands.literal("status").executes(ctx -> {
                            ctx.getSource().sendFeedback(Component.literal(recording
                                    ? "ActorKit: идёт запись, тик " + tick + ", существ: " + actors.size()
                                    : "ActorKit: запись не идёт."));
                            return 1;
                        }))));

        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
    }

    // ---------------------------------------------------------------- state for the menu

    public boolean isRecording() {
        return recording;
    }

    public long getTick() {
        return tick;
    }

    public int getActorCount() {
        return actors.size();
    }

    public int getRadius() {
        return RADII[radiusIndex];
    }

    public String getFilterLabel() {
        return filter.label;
    }

    public String getFilterShortLabel() {
        return filter.shortLabel;
    }

    public boolean hasTake() {
        return lastTake != null && !lastTake.isEmpty();
    }

    public boolean hasArea() {
        return point1 != null && point2 != null;
    }

    public boolean canExport() {
        return hasTake() || hasArea();
    }

    /** Text for the export button. */
    public String getExportLabel() {
        if (hasTake() && hasArea()) {
            return "Экспорт: запись + блоки";
        }
        if (hasArea()) {
            return "Экспорт блоков в .glb";
        }
        if (hasTake()) {
            return "Экспорт записи в .glb";
        }
        return "Экспорт в .glb";
    }

    /** One line about the selected area for the menu. */
    public String getAreaText() {
        if (hasArea()) {
            int sx = Math.abs(point1.getX() - point2.getX()) + 1;
            int sy = Math.abs(point1.getY() - point2.getY()) + 1;
            int sz = Math.abs(point1.getZ() - point2.getZ()) + 1;
            return "Область: " + sx + "x" + sy + "x" + sz;
        }
        if (point1 != null) {
            return "Точка 1 задана, нужна точка 2";
        }
        if (point2 != null) {
            return "Точка 2 задана, нужна точка 1";
        }
        return "Область не выбрана";
    }

    public boolean isAreaTooBig() {
        return hasArea() && AreaScanner.volume(point1, point2) > AreaScanner.MAX_VOLUME;
    }

    public String getLastExportName() {
        return lastExportName;
    }

    public String getLastExportError() {
        return lastExportError;
    }

    public boolean didLastExportFail() {
        return lastExportFailed;
    }

    public String getLastSavedName() {
        return lastSavedName;
    }

    public boolean didLastSaveFail() {
        return lastSaveFailed;
    }

    public void cycleRadius() {
        radiusIndex = (radiusIndex + 1) % RADII.length;
    }

    public void cycleFilter() {
        Filter[] all = Filter.values();
        filter = all[(filter.ordinal() + 1) % all.length];
    }

    // ---------------------------------------------------------------- control

    public String startRecording() {
        if (recording) {
            return "ActorKit: запись уже идёт.";
        }
        actors = new LinkedHashMap<>();
        tick = 0;
        lastGameTime = Long.MIN_VALUE;
        poseFailures = 0;
        recording = true;
        return "ActorKit: запись началась.";
    }

    public String stopRecording() {
        if (!recording) {
            return "ActorKit: запись не идёт.";
        }
        return finishAndSave();
    }

    /** Stops recording, writes the file, returns a message for the player. */
    private String finishAndSave() {
        recording = false;
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        String msg;
        try {
            Path dir = FabricLoader.getInstance().getGameDir().resolve("actorkit");
            Files.createDirectories(dir);
            Path file = dir.resolve("take_" + stamp + ".json");

            JsonObject root = new JsonObject();
            root.addProperty("format", 2);
            root.addProperty("minecraft", "26.2");
            root.addProperty("ticksPerSecond", 20);
            root.addProperty("totalTicks", tick);
            JsonArray list = new JsonArray();
            for (Map.Entry<UUID, Actor> e : actors.entrySet()) {
                Actor a = e.getValue();
                JsonObject o = new JsonObject();
                o.addProperty("uuid", e.getKey().toString());
                o.addProperty("type", a.type);
                o.addProperty("name", a.name);
                o.addProperty("player", a.player);
                if (a.geometry != null) {
                    o.add("geometry", a.geometry);
                }
                o.add("frames", a.frames);
                list.add(o);
            }
            root.add("actors", list);

            try (Writer w = Files.newBufferedWriter(file)) {
                GSON.toJson(root, w);
            }
            msg = "ActorKit: сохранено " + actors.size() + " существ, " + tick + " тиков → " + file;
            lastSavedName = file.getFileName().toString();
            lastSaveFailed = false;
        } catch (Exception ex) {
            LOG.error("Could not save take", ex);
            lastSaveFailed = true;
            msg = "ActorKit: не удалось сохранить файл (подробности в latest.log).";
        }

        // Keep the recording in memory so it can still be exported to .glb.
        lastTake = actors;
        lastStamp = stamp;
        lastExportName = null;
        lastExportFailed = false;
        actors = new LinkedHashMap<>();
        return msg;
    }

    /** Sets a corner of the area: the block you look at, or the block you stand in. */
    public String setPoint(int which) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return "ActorKit: нужен загруженный мир.";
        }
        BlockPos p;
        HitResult hit = mc.hitResult;
        if (hit instanceof BlockHitResult blockHit && hit.getType() == HitResult.Type.BLOCK) {
            p = blockHit.getBlockPos();
        } else {
            p = mc.player.blockPosition();
        }
        BlockPos copy = new BlockPos(p.getX(), p.getY(), p.getZ());
        if (which == 1) {
            point1 = copy;
        } else {
            point2 = copy;
        }
        lastExportName = null;
        lastExportFailed = false;
        return "ActorKit: точка " + which + " = " + p.getX() + " " + p.getY() + " " + p.getZ();
    }

    public void clearArea() {
        point1 = null;
        point2 = null;
    }

    /** Writes the last recording and/or the selected blocks as one .glb next to the .json. */
    public String exportScene() {
        if (recording) {
            return "ActorKit: сначала останови запись.";
        }
        boolean take = hasTake();
        boolean area = hasArea();
        if (!take && !area) {
            return "ActorKit: нечего экспортировать: запиши что-нибудь или задай область.";
        }
        lastExportError = null;
        try {
            List<GlbExporter.StaticBox> blocks = new ArrayList<>();
            if (area) {
                Minecraft mc = Minecraft.getInstance();
                if (mc.level == null) {
                    return "ActorKit: нужен загруженный мир.";
                }
                blocks = AreaScanner.scan(mc.level, point1, point2);
            }

            Path dir = FabricLoader.getInstance().getGameDir().resolve("actorkit");
            Files.createDirectories(dir);
            String base = take ? "take_" + lastStamp
                    : "area_" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
            Path file = dir.resolve(base + ".glb");
            List<GlbExporter.Actor> actorList = take ? toExport(lastTake) : new ArrayList<>();
            int count = GlbExporter.export(actorList, blocks, file);
            lastExportName = file.getFileName().toString();
            lastExportFailed = false;
            return "ActorKit: экспорт готов (существ: " + count + ", коробок блоков: " + blocks.size() + ") → " + file;
        } catch (AreaScanner.AreaTooBigException ex) {
            lastExportFailed = true;
            lastExportError = ex.getMessage();
            return "ActorKit: " + ex.getMessage();
        } catch (Exception ex) {
            LOG.error("Could not export", ex);
            lastExportFailed = true;
            return "ActorKit: не удалось экспортировать (подробности в latest.log).";
        }
    }

    /** Turns the recorded JSON frames into the plain data the exporter works with. */
    private static List<GlbExporter.Actor> toExport(Map<UUID, Actor> take) {
        List<GlbExporter.Actor> result = new ArrayList<>();
        for (Actor a : take.values()) {
            GlbExporter.Actor g = new GlbExporter.Actor();
            g.name = a.name;
            g.type = a.type;
            g.player = a.player;

            if (a.geometry != null) {
                for (Map.Entry<String, JsonElement> e : a.geometry.entrySet()) {
                    List<float[]> boxes = new ArrayList<>();
                    for (JsonElement be : e.getValue().getAsJsonArray()) {
                        JsonArray ba = be.getAsJsonArray();
                        float[] b = new float[6];
                        for (int i = 0; i < 6; i++) {
                            b[i] = ba.get(i).getAsFloat();
                        }
                        boxes.add(b);
                    }
                    g.boxes.put(e.getKey(), boxes);
                }
            }

            for (JsonElement fe : a.frames) {
                JsonObject fo = fe.getAsJsonObject();
                GlbExporter.Frame f = new GlbExporter.Frame();
                f.tick = fo.get("t").getAsInt();
                f.x = fo.get("x").getAsDouble();
                f.y = fo.get("y").getAsDouble();
                f.z = fo.get("z").getAsDouble();
                f.bodyYaw = fo.get("bodyYaw").getAsFloat();
                if (fo.has("parts")) {
                    for (Map.Entry<String, JsonElement> pe : fo.getAsJsonObject("parts").entrySet()) {
                        JsonObject po = pe.getValue().getAsJsonObject();
                        GlbExporter.PartPose p = new GlbExporter.PartPose();
                        JsonArray pp = po.getAsJsonArray("p");
                        p.px = pp.get(0).getAsFloat();
                        p.py = pp.get(1).getAsFloat();
                        p.pz = pp.get(2).getAsFloat();
                        JsonArray rr = po.getAsJsonArray("r");
                        p.rx = rr.get(0).getAsFloat();
                        p.ry = rr.get(1).getAsFloat();
                        p.rz = rr.get(2).getAsFloat();
                        if (po.has("s")) {
                            JsonArray ss = po.getAsJsonArray("s");
                            p.sx = ss.get(0).getAsFloat();
                            p.sy = ss.get(1).getAsFloat();
                            p.sz = ss.get(2).getAsFloat();
                        }
                        if (po.has("v")) {
                            p.visible = po.get("v").getAsBoolean();
                        }
                        f.parts.put(pe.getKey(), p);
                    }
                }
                g.frames.add(f);
            }
            result.add(g);
        }
        return result;
    }

    // ---------------------------------------------------------------- tick

    private void onTick(Minecraft mc) {
        // Menu: key and delayed open after /actorkit
        while (openKey.consumeClick()) {
            if (mc.gui.screen() == null) {
                mc.gui.setScreen(new ActorKitScreen(this));
            }
        }
        if (menuOpenDelay >= 0) {
            menuOpenDelay--;
            if (menuOpenDelay < 0 && mc.gui.screen() == null) {
                mc.gui.setScreen(new ActorKitScreen(this));
            }
        }

        if (!recording || mc.level == null || mc.player == null) {
            return;
        }

        // Do not record the same game tick twice (for example while the game is paused).
        long gameTime = mc.level.getGameTime();
        if (gameTime == lastGameTime) {
            return;
        }
        lastGameTime = gameTime;

        AABB box = mc.player.getBoundingBox().inflate(getRadius());
        Filter active = filter;
        List<Entity> found = mc.level.getEntities((Entity) null, box,
                e -> e instanceof LivingEntity && e.isAlive() && active.accepts(e));

        for (Entity e : found) {
            LivingEntity living = (LivingEntity) e;
            Actor actor = actors.computeIfAbsent(living.getUUID(), id -> new Actor(
                    BuiltInRegistries.ENTITY_TYPE.getKey(living.getType()).toString(),
                    living.getName().getString(),
                    living instanceof Player));
            actor.frames.add(captureFrame(living, actor));
        }

        tick++;
        if (tick >= MAX_TICKS) {
            mc.player.sendSystemMessage(Component.literal("ActorKit: достигнут лимит 5 минут. " + finishAndSave()));
        }
    }

    // ---------------------------------------------------------------- capture

    private JsonObject captureFrame(LivingEntity e, Actor actor) {
        JsonObject f = new JsonObject();
        f.addProperty("t", tick);
        f.addProperty("x", r(e.getX()));
        f.addProperty("y", r(e.getY()));
        f.addProperty("z", r(e.getZ()));
        f.addProperty("yaw", r(e.getYRot()));
        f.addProperty("pitch", r(e.getXRot()));
        f.addProperty("bodyYaw", r(e.yBodyRot));
        f.addProperty("headYaw", r(e.yHeadRot));
        f.addProperty("pose", e.getPose().name());
        f.addProperty("baby", e.isBaby());

        ItemStack main = e.getMainHandItem();
        if (!main.isEmpty()) {
            f.addProperty("mainHand", BuiltInRegistries.ITEM.getKey(main.getItem()).toString());
        }
        ItemStack off = e.getOffhandItem();
        if (!off.isEmpty()) {
            f.addProperty("offHand", BuiltInRegistries.ITEM.getKey(off.getItem()).toString());
        }

        ModelPart root = posedRoot(e);
        if (root != null) {
            JsonObject parts = new JsonObject();
            walk("root", root, parts);
            f.add("parts", parts);

            // The shape of the model does not change, so it is read only once per actor.
            if (actor.geometry == null) {
                JsonObject geometry = new JsonObject();
                collectBoxes("root", root, geometry);
                actor.geometry = geometry;
            }
        }
        return f;
    }

    /**
     * Lets the game's own renderer pose the model of this entity and returns its root part.
     * Returns null if the entity has no standard living-entity model.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private ModelPart posedRoot(LivingEntity e) {
        try {
            EntityRenderer renderer = Minecraft.getInstance().getEntityRenderDispatcher().getRenderer(e);
            if (!(renderer instanceof LivingEntityRenderer living)) {
                return null;
            }
            LivingEntityRenderState state = (LivingEntityRenderState) living.createRenderState();
            living.extractRenderState(e, state, 1.0F);
            EntityModel model = (EntityModel) living.getModel();
            model.setupAnim(state);
            return model.root();
        } catch (Throwable t) {
            if (poseFailures++ < 3) {
                LOG.warn("Could not read model pose of {}", e.getType(), t);
            }
            return null;
        }
    }

    /** Reads the boxes of every part: path -> [[minX,minY,minZ,maxX,maxY,maxZ], ...] in model pixels. */
    @SuppressWarnings("unchecked")
    private static void collectBoxes(String path, ModelPart part, JsonObject out) {
        if (cubesField != null) {
            try {
                JsonArray boxes = new JsonArray();
                for (Object cube : (List<Object>) cubesField.get(part)) {
                    float[] b = ModelReflect.cubeBounds(cube);
                    if (b != null) {
                        JsonArray a = new JsonArray();
                        for (float v : b) {
                            a.add(r(v));
                        }
                        boxes.add(a);
                    }
                }
                if (boxes.size() > 0) {
                    out.add(path, boxes);
                }
            } catch (Exception ex) {
                LOG.warn("Could not read boxes of part {}", path, ex);
            }
        }

        if (childrenField == null) {
            return;
        }
        try {
            Map<String, ModelPart> children = (Map<String, ModelPart>) childrenField.get(part);
            for (Map.Entry<String, ModelPart> c : children.entrySet()) {
                collectBoxes(path + "/" + c.getKey(), c.getValue(), out);
            }
        } catch (Exception ignored) {
            // leave the children out rather than break the recording
        }
    }

    @SuppressWarnings("unchecked")
    private static void walk(String path, ModelPart part, JsonObject out) {
        JsonObject o = new JsonObject();

        JsonArray p = new JsonArray();
        p.add(r(part.x));
        p.add(r(part.y));
        p.add(r(part.z));
        o.add("p", p);

        JsonArray rot = new JsonArray();
        rot.add(r(part.xRot));
        rot.add(r(part.yRot));
        rot.add(r(part.zRot));
        o.add("r", rot);

        if (part.xScale != 1F || part.yScale != 1F || part.zScale != 1F) {
            JsonArray s = new JsonArray();
            s.add(r(part.xScale));
            s.add(r(part.yScale));
            s.add(r(part.zScale));
            o.add("s", s);
        }
        if (!part.visible) {
            o.addProperty("v", false);
        }
        out.add(path, o);

        if (childrenField == null) {
            return;
        }
        try {
            Map<String, ModelPart> children = (Map<String, ModelPart>) childrenField.get(part);
            for (Map.Entry<String, ModelPart> c : children.entrySet()) {
                walk(path + "/" + c.getKey(), c.getValue(), out);
            }
        } catch (Exception ignored) {
            // leave the children out rather than break the recording
        }
    }

    private static float r(double v) {
        return Math.round(v * 10000.0) / 10000.0F;
    }
}
