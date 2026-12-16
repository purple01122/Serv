package dev.actorkit;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.StringArgumentType;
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
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * ActorKit 0.5: record players and mobs, keep several takes, put them into one scene
 * together with blocks, and export everything as one animated .glb with textures.
 *
 * Client-side mod. Open the menu with key K (changeable in Controls) or /actorkit.
 * Files are in <game folder>/actorkit : take_<date>.json (recordings), take_<date>.glb (export),
 * settings.json (which takes are in the scene, which skin), skins/ (downloaded skins).
 *
 * Commands: /actorkit start | stop | status | export
 *           /actorkit area p1 | p2 | clear
 *           /actorkit skin auto|ely|mojang|none [nickname]   (for the take selected in the menu)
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
        /** part path -> quads (20 numbers each); read once per actor */
        JsonObject geometry;
        /** resource id of the texture of a mob; read once */
        String texture;

        Actor(String type, String name, boolean player) {
            this.type = type;
            this.name = name;
            this.player = player;
        }
    }

    private record Posed(ModelPart root, String texture) {
    }

    private KeyMapping openKey;
    private TakeStore store;

    // recording
    private boolean recording = false;
    private long tick = 0;
    private long lastGameTime = Long.MIN_VALUE;
    private int poseFailures = 0;
    private Map<UUID, Actor> actors = new LinkedHashMap<>();
    private Filter filter = Filter.ALL;
    private int radiusIndex = 1;

    // takes
    private String selectedTake = null;
    private String overwriteTarget = null;
    private String lastSavedName = null;
    private boolean lastSaveFailed = false;

    // export
    private volatile boolean exporting = false;
    private String lastExportName = null;
    private String lastExportError = null;
    private boolean lastExportFailed = false;

    // area
    private BlockPos point1 = null;
    private BlockPos point2 = null;

    private int menuOpenDelay = -1;

    // ---------------------------------------------------------------- init

    @Override
    public void onInitializeClient() {
        store = new TakeStore(FabricLoader.getInstance().getGameDir().resolve("actorkit"));

        KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath(MOD_ID, "main"));
        openKey = KeyMappingHelper.registerKeyMapping(
                new KeyMapping("key.actorkit.open", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_K, category));

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            var root = ClientCommands.literal("actorkit")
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
                    .then(ClientCommands.literal("status").executes(ctx -> {
                        ctx.getSource().sendFeedback(Component.literal(recording
                                ? "ActorKit: идёт запись, тик " + tick + ", существ: " + actors.size()
                                : "ActorKit: запись не идёт. Записей в сцене: " + includedCount()));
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
                            })));

            var skin = ClientCommands.literal("skin");
            for (SkinFetcher.Source source : SkinFetcher.Source.values()) {
                skin.then(ClientCommands.literal(source.command)
                        .executes(ctx -> {
                            ctx.getSource().sendFeedback(Component.literal(setSkin(source, null)));
                            return 1;
                        })
                        .then(ClientCommands.argument("nick", StringArgumentType.word())
                                .executes(ctx -> {
                                    String nick = StringArgumentType.getString(ctx, "nick");
                                    ctx.getSource().sendFeedback(Component.literal(setSkin(source, nick)));
                                    return 1;
                                })));
            }
            root.then(skin);
            dispatcher.register(root);
        });

        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
    }

    // ---------------------------------------------------------------- state for the menus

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

    public String getFilterShortLabel() {
        return filter.shortLabel;
    }

    public void cycleRadius() {
        radiusIndex = (radiusIndex + 1) % RADII.length;
    }

    public void cycleFilter() {
        Filter[] all = Filter.values();
        filter = all[(filter.ordinal() + 1) % all.length];
    }

    public boolean isExporting() {
        return exporting;
    }

    public String getLastSavedName() {
        return lastSavedName;
    }

    public boolean didLastSaveFail() {
        return lastSaveFailed;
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

    public String getOverwriteTarget() {
        return overwriteTarget;
    }

    // area

    public boolean hasArea() {
        return point1 != null && point2 != null;
    }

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

    // takes

    public List<String> takeNames() {
        return store.list();
    }

    public String takeInfo(String name) {
        return TakeStore.shortName(name);
    }

    public boolean isIncluded(String name) {
        return store.get(name).included;
    }

    public void toggleIncluded(String name) {
        TakeStore.Settings s = store.get(name);
        s.included = !s.included;
        store.saveSettings();
    }

    public int includedCount() {
        int n = 0;
        for (String name : store.list()) {
            if (store.get(name).included) {
                n++;
            }
        }
        return n;
    }

    public boolean canExport() {
        return includedCount() > 0 || hasArea();
    }

    public String getSelectedTake() {
        return selectedTake;
    }

    public void setSelectedTake(String name) {
        selectedTake = name;
    }

    /** Next recording replaces this take (press again to cancel). */
    public void toggleOverwrite(String name) {
        overwriteTarget = name.equals(overwriteTarget) ? null : name;
    }

    public void deleteTake(String name) {
        store.delete(name);
        if (name.equals(selectedTake)) {
            selectedTake = null;
        }
        if (name.equals(overwriteTarget)) {
            overwriteTarget = null;
        }
    }

    public String getSkinLabel(String name) {
        return store.get(name).skin.label;
    }

    public String getSkinNick(String name) {
        return store.get(name).nick;
    }

    public void cycleSkin(String name) {
        TakeStore.Settings s = store.get(name);
        s.skin = s.skin.next();
        store.saveSettings();
    }

    /** Sets the skin source (and optionally the nickname) of the selected take, or of the newest one. */
    public String setSkin(SkinFetcher.Source source, String nick) {
        String name = selectedTake;
        if (name == null) {
            List<String> all = store.list();
            if (all.isEmpty()) {
                return "ActorKit: пока нет записей.";
            }
            name = all.get(0);
        }
        TakeStore.Settings s = store.get(name);
        s.skin = source;
        if (nick != null) {
            s.nick = nick;
        }
        store.saveSettings();
        return "ActorKit: запись " + TakeStore.shortName(name) + " — скин: " + source.label
                + (s.nick.isEmpty() ? " (по имени актёра)" : ", ник " + s.nick);
    }

    // ---------------------------------------------------------------- recording control

    public String startRecording() {
        if (recording) {
            return "ActorKit: запись уже идёт.";
        }
        actors = new LinkedHashMap<>();
        tick = 0;
        lastGameTime = Long.MIN_VALUE;
        poseFailures = 0;
        recording = true;
        return overwriteTarget == null
                ? "ActorKit: запись началась."
                : "ActorKit: запись началась, она заменит " + TakeStore.shortName(overwriteTarget) + ".";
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
        String name = overwriteTarget != null ? overwriteTarget
                : "take_" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")) + ".json";
        String msg;
        try {
            Path dir = store.dir();
            Files.createDirectories(dir);
            Path file = dir.resolve(name);

            JsonObject root = new JsonObject();
            root.addProperty("format", 3);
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
                if (a.texture != null) {
                    o.addProperty("texture", a.texture);
                }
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
            // an old .glb made from the replaced take would be out of date
            Files.deleteIfExists(dir.resolve(name.replaceAll("\\.json$", ".glb")));

            msg = "ActorKit: сохранено " + actors.size() + " существ, " + tick + " тиков → " + file;
            lastSavedName = name;
            lastSaveFailed = false;
            selectedTake = name;
            store.get(name).included = true;
            store.saveSettings();
        } catch (Exception ex) {
            LOG.error("Could not save take", ex);
            lastSaveFailed = true;
            msg = "ActorKit: не удалось сохранить файл (подробности в latest.log).";
        }
        overwriteTarget = null;
        lastExportName = null;
        lastExportFailed = false;
        actors = new LinkedHashMap<>();
        return msg;
    }

    // ---------------------------------------------------------------- export

    /** Puts all included takes and the selected blocks into one .glb. Skins are downloaded in the background. */
    public String exportScene() {
        if (recording) {
            return "ActorKit: сначала останови запись.";
        }
        if (exporting) {
            return "ActorKit: экспорт уже идёт.";
        }
        List<String> names = new ArrayList<>();
        List<String> newestFirst = store.list();
        for (int i = newestFirst.size() - 1; i >= 0; i--) {
            if (store.get(newestFirst.get(i)).included) {
                names.add(newestFirst.get(i));
            }
        }
        boolean area = hasArea();
        if (names.isEmpty() && !area) {
            return "ActorKit: нечего экспортировать: включи записи в меню «Записи» или задай область.";
        }

        Minecraft mc = Minecraft.getInstance();
        lastExportError = null;
        lastExportFailed = false;
        lastExportName = null;
        try {
            List<GlbExporter.StaticBox> blocks = new ArrayList<>();
            if (area) {
                if (mc.level == null) {
                    return "ActorKit: нужен загруженный мир.";
                }
                blocks = AreaScanner.scan(mc.level, point1, point2);
            }

            List<GlbExporter.Actor> actorList = new ArrayList<>();
            List<TakeStore.Settings> settingsList = new ArrayList<>();
            for (String n : names) {
                TakeStore.Settings st = store.get(n);
                for (GlbExporter.Actor a : TakeIO.load(store.path(n))) {
                    if (!a.player && a.textureId != null) {
                        a.texturePng = ResourceTextures.load(a.textureId);
                    }
                    actorList.add(a);
                    settingsList.add(st);
                }
            }

            Files.createDirectories(store.dir());
            String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
            String base = names.size() == 1 ? names.get(0).replaceAll("\\.json$", "")
                    : (names.isEmpty() ? "area_" : "scene_") + stamp;
            Path file = store.dir().resolve(base + ".glb");
            Path skinCache = store.skinCache();

            exporting = true;
            List<GlbExporter.StaticBox> blocksFinal = blocks;
            CompletableFuture.runAsync(() -> exportInBackground(actorList, settingsList, blocksFinal, file, skinCache));
            return "ActorKit: экспорт запущен, это может занять несколько секунд.";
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

    /** Runs off the game thread: downloads skins, writes the file, then reports back on the game thread. */
    private void exportInBackground(List<GlbExporter.Actor> actorList, List<TakeStore.Settings> settingsList,
                                    List<GlbExporter.StaticBox> blocks, Path file, Path skinCache) {
        String message;
        String savedName = null;
        String error = null;
        try {
            int noSkin = 0;
            for (int i = 0; i < actorList.size(); i++) {
                GlbExporter.Actor a = actorList.get(i);
                TakeStore.Settings st = settingsList.get(i);
                if (!a.player) {
                    continue;
                }
                String nick = st.nick.isBlank() ? a.name : st.nick;
                byte[] png = SkinFetcher.fetch(skinCache, st.skin, nick);
                if (png != null) {
                    a.texturePng = png;
                } else if (st.skin != SkinFetcher.Source.NONE) {
                    noSkin++;
                }
            }
            int count = GlbExporter.export(actorList, blocks, file);
            savedName = file.getFileName().toString();
            message = "ActorKit: экспорт готов (существ: " + count + ", коробок блоков: " + blocks.size() + ") → " + file
                    + (noSkin > 0 ? ". Скин не найден у игроков: " + noSkin : "");
        } catch (Throwable t) {
            LOG.error("Export failed", t);
            error = "Не удалось экспортировать (см. latest.log)";
            message = "ActorKit: " + error;
        }

        final String doneName = savedName;
        final String doneError = error;
        final String doneMessage = message;
        Minecraft.getInstance().execute(() -> {
            exporting = false;
            lastExportName = doneName;
            lastExportFailed = doneError != null;
            lastExportError = doneError;
            Minecraft mc = Minecraft.getInstance();
            if (mc.player != null) {
                mc.player.sendSystemMessage(Component.literal(doneMessage));
            }
        });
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

        Posed posed = posedModel(e, actor.geometry == null && !actor.player);
        if (posed != null) {
            JsonObject parts = new JsonObject();
            walk("root", posed.root(), parts);
            f.add("parts", parts);

            // The shape and texture of the model do not change, so they are read only once per actor.
            if (actor.geometry == null) {
                JsonObject geometry = new JsonObject();
                collectQuads("root", posed.root(), geometry);
                actor.geometry = geometry;
                actor.texture = posed.texture();
            }
        }
        return f;
    }

    /**
     * Lets the game's own renderer pose the model of this entity and returns its root part
     * (and, if asked, the id of its texture). Returns null if the entity has no standard living-entity model.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private Posed posedModel(LivingEntity e, boolean wantTexture) {
        try {
            EntityRenderer renderer = Minecraft.getInstance().getEntityRenderDispatcher().getRenderer(e);
            if (!(renderer instanceof LivingEntityRenderer living)) {
                return null;
            }
            LivingEntityRenderState state = (LivingEntityRenderState) living.createRenderState();
            living.extractRenderState(e, state, 1.0F);
            EntityModel model = (EntityModel) living.getModel();
            model.setupAnim(state);
            return new Posed(model.root(), wantTexture ? textureIdOf(living, state) : null);
        } catch (Throwable t) {
            if (poseFailures++ < 3) {
                LOG.warn("Could not read model pose of {}", e.getType(), t);
            }
            return null;
        }
    }

    /** Asks the renderer for its texture id by name, so a change in the class does not break the build. */
    private static String textureIdOf(Object renderer, Object state) {
        for (Method m : renderer.getClass().getMethods()) {
            if (!m.getName().equals("getTextureLocation") || m.getParameterCount() != 1) {
                continue;
            }
            try {
                m.setAccessible(true);
                Object result = m.invoke(renderer, state);
                if (result != null && result.toString().endsWith(".png")) {
                    return result.toString();
                }
            } catch (Throwable ignored) {
                // try the next method with this name
            }
        }
        return null;
    }

    /** Reads the faces of every part: path -> list of quads (4 corners with x, y, z in model pixels and u, v). */
    @SuppressWarnings("unchecked")
    private static void collectQuads(String path, ModelPart part, JsonObject out) {
        if (cubesField != null) {
            try {
                JsonArray quads = new JsonArray();
                for (Object cube : (List<Object>) cubesField.get(part)) {
                    for (float[] q : ModelReflect.cubeQuads(cube)) {
                        JsonArray a = new JsonArray();
                        for (float v : q) {
                            a.add(r(v));
                        }
                        quads.add(a);
                    }
                }
                if (quads.size() > 0) {
                    out.add(path, quads);
                }
            } catch (Exception ex) {
                LOG.warn("Could not read faces of part {}", path, ex);
            }
        }

        if (childrenField == null) {
            return;
        }
        try {
            Map<String, ModelPart> children = (Map<String, ModelPart>) childrenField.get(part);
            for (Map.Entry<String, ModelPart> c : children.entrySet()) {
                collectQuads(path + "/" + c.getKey(), c.getValue(), out);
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
