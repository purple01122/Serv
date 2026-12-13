package dev.actorkit;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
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
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Writer;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * ActorKit 0.2: recording with a menu.
 *
 * Client-side mod. While recording, every game tick it looks at the living entities around
 * the player, asks the game's own renderer to pose their model, and writes position,
 * rotation and the transform of every model part into a JSON file.
 *
 * Open the menu:  key K (changeable in Controls)  or  /actorkit
 * Commands:       /actorkit start   /actorkit stop   /actorkit status
 * Output:         <game folder>/actorkit/take_<date>.json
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
        ALL("Все"),
        PLAYERS("Только игроки"),
        MOBS("Только мобы");

        public final String label;

        Filter(String label) {
            this.label = label;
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

    static {
        // ModelPart keeps its child parts (head, body, ...) in a private Map. We find it by type.
        for (Field f : ModelPart.class.getDeclaredFields()) {
            if (Map.class.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                childrenField = f;
                break;
            }
        }
    }

    private static final class Actor {
        final String type;
        final String name;
        final boolean player;
        final JsonArray frames = new JsonArray();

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
    private final Map<UUID, Actor> actors = new LinkedHashMap<>();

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
        actors.clear();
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
        try {
            Path dir = FabricLoader.getInstance().getGameDir().resolve("actorkit");
            Files.createDirectories(dir);
            String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
            Path file = dir.resolve("take_" + stamp + ".json");

            JsonObject root = new JsonObject();
            root.addProperty("format", 1);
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
                o.add("frames", a.frames);
                list.add(o);
            }
            root.add("actors", list);

            try (Writer w = Files.newBufferedWriter(file)) {
                GSON.toJson(root, w);
            }
            String msg = "ActorKit: сохранено " + actors.size() + " существ, " + tick + " тиков → " + file;
            lastSavedName = file.getFileName().toString();
            lastSaveFailed = false;
            actors.clear();
            return msg;
        } catch (Exception ex) {
            LOG.error("Could not save take", ex);
            lastSaveFailed = true;
            return "ActorKit: не удалось сохранить файл (подробности в latest.log).";
        }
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
            actor.frames.add(captureFrame(living));
        }

        tick++;
        if (tick >= MAX_TICKS) {
            mc.player.sendSystemMessage(Component.literal("ActorKit: достигнут лимит 5 минут. " + finishAndSave()));
        }
    }

    // ---------------------------------------------------------------- capture

    private JsonObject captureFrame(LivingEntity e) {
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

        JsonObject parts = capturePose(e);
        if (parts != null) {
            f.add("parts", parts);
        }
        return f;
    }

    /**
     * Lets the game's own renderer pose the model of this entity and reads every part.
     * Returns null if the entity has no standard living-entity model.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private JsonObject capturePose(LivingEntity e) {
        try {
            EntityRenderer renderer = Minecraft.getInstance().getEntityRenderDispatcher().getRenderer(e);
            if (!(renderer instanceof LivingEntityRenderer living)) {
                return null;
            }
            LivingEntityRenderState state = (LivingEntityRenderState) living.createRenderState();
            living.extractRenderState(e, state, 1.0F);
            EntityModel model = (EntityModel) living.getModel();
            model.setupAnim(state);

            JsonObject parts = new JsonObject();
            walk("root", model.root(), parts);
            return parts;
        } catch (Throwable t) {
            if (poseFailures++ < 3) {
                LOG.warn("Could not read model pose of {}", e.getType(), t);
            }
            return null;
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
