package dev.actorkit;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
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
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * ActorKit 0.6: record players, mobs and block changes, keep several takes, mark one as the main take
 * (it holds the blocks), play takes back in the world, and export everything as one animated .glb with textures.
 *
 * Client-side mod. Open the menu with key K (changeable in Controls) or /actorkit.
 * Files are in <game folder>/actorkit : take_<date>.json (recordings), take_<date>.glb (export),
 * settings.json (which takes are in the scene, which skin), skins/ (downloaded skins; put your own .png skins here too).
 *
 * Commands: /actorkit start | stop | status | export
 *           /actorkit area p1 | p2 | clear
 *           /actorkit skin auto|ely|mojang|none [nickname]   (for the take selected in the menu)
 *           /actorkit skin ely|mojang|auto <nick> [auto|wide|slim]   (the last word is the width of the arms)
 *           /actorkit skin model auto|wide|slim              (arms of all players of the take selected in the menu)
 *           /actorkit skin file [file name] [slim|wide]      (skin from skins/<file name>.png)
 *           /actorkit skin list                              (which skin files are in the skins folder)
 *           /actorkit name [text]                            (name of the take selected in the menu; no text = date)
 *           /actorkit undo                                   (put back the blocks that a playback replaced)
 *           /actorkit play | play all | play stop     /actorkit main     /actorkit debug block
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
        /** the CPM model of this player was read (shape and texture are in the take) */
        boolean cpmDone;
        /** texture sheet of the CPM model, PNG as base64 */
        String cpmTexture;
        /** last written pose of every CPM part, so only changes are written */
        final Map<String, float[]> cpmLast = new HashMap<>();
        /** ticks since the CPM model was read (for the diagnostic file) */
        int cpmTicks;

        Actor(String type, String name, boolean player) {
            this.type = type;
            this.name = name;
            this.player = player;
        }
    }

    /** body: the turn of the whole body (swimming, gliding, sleeping...) or null if there is none or it is switched off. */
    private record Posed(ModelPart root, String texture, PoseCapture.Result body, Object state) {
    }

    private boolean poseProblemLogged = false;

    private KeyMapping openKey;
    private TakeStore store;

    // recording
    private boolean recording = false;
    private long tick = 0;
    /** If above 0, the recording stops after this many ticks (the length of the main take). */
    private long matchTicks = 0;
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

    // blocks and playback
    private BlockRecorder worldRecorder = null;
    private final Playback playback = new Playback();
    private boolean playAtPlayer = false;
    private boolean backgroundOn = true;
    private String reportedProblem = null;
    private String reportedNotice = null;

    private int menuOpenDelay = -1;

    // ---------------------------------------------------------------- init

    @Override
    public void onInitializeClient() {
        store = new TakeStore(FabricLoader.getInstance().getGameDir().resolve("actorkit"));
        ModelFile.ensureDefaults(store.modelsDir()); // the folder "models" with the usual model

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
                // A file name may have spaces and any letters, so for "file" the argument is the whole rest of the line.
                StringArgumentType nickType = source == SkinFetcher.Source.FILE
                        ? StringArgumentType.greedyString()
                        : StringArgumentType.word();
                var nickArgument = ClientCommands.argument("nick", nickType)
                        .executes(ctx -> {
                            String nick = StringArgumentType.getString(ctx, "nick");
                            ctx.getSource().sendFeedback(Component.literal(setSkin(source, nick)));
                            return 1;
                        });
                if (source == SkinFetcher.Source.FILE) {
                    // while typing, chat offers the names of the files from the skins folder
                    nickArgument.suggests((ctx, builder) -> {
                        String typed = builder.getRemaining();
                        for (String fileName : SkinFetcher.localNames(store.skinCache())) {
                            if (fileName.regionMatches(true, 0, typed, 0, typed.length())) {
                                builder.suggest(fileName);
                            }
                        }
                        return builder.buildFuture();
                    });
                } else {
                    // /actorkit skin ely Nick slim
                    nickArgument.then(ClientCommands.argument("model", StringArgumentType.word())
                            .suggests((ctx, builder) -> {
                                for (String m : modelWords()) {
                                    if (m.startsWith(builder.getRemainingLowerCase())) {
                                        builder.suggest(m);
                                    }
                                }
                                return builder.buildFuture();
                            })
                            .executes(ctx -> {
                                String nick = StringArgumentType.getString(ctx, "nick");
                                String model = StringArgumentType.getString(ctx, "model");
                                ctx.getSource().sendFeedback(Component.literal(setSkin(source, nick, model)));
                                return 1;
                            }));
                }
                skin.then(ClientCommands.literal(source.command)
                        .executes(ctx -> {
                            ctx.getSource().sendFeedback(Component.literal(setSkin(source, null)));
                            return 1;
                        })
                        .then(nickArgument));
            }
            skin.then(ClientCommands.literal("model").then(ClientCommands.argument("model", StringArgumentType.word())
                    .suggests((ctx, builder) -> {
                        for (String m : modelWords()) {
                            if (m.startsWith(builder.getRemainingLowerCase())) {
                                builder.suggest(m);
                            }
                        }
                        return builder.buildFuture();
                    })
                    .executes(ctx -> {
                        ctx.getSource().sendFeedback(Component.literal(
                                setModelOfSelected(StringArgumentType.getString(ctx, "model"))));
                        return 1;
                    })));
            skin.then(ClientCommands.literal("list").executes(ctx -> {
                ctx.getSource().sendFeedback(Component.literal(listSkinFiles()));
                return 1;
            }));
            root.then(skin);
            root.then(ClientCommands.literal("play")
                    .executes(ctx -> {
                        ctx.getSource().sendFeedback(Component.literal(playSelected()));
                        return 1;
                    })
                    .then(ClientCommands.literal("all").executes(ctx -> {
                        ctx.getSource().sendFeedback(Component.literal(playScene()));
                        return 1;
                    }))
                    .then(ClientCommands.literal("stop").executes(ctx -> {
                        ctx.getSource().sendFeedback(Component.literal(stopPlayback()));
                        return 1;
                    })));
            root.then(ClientCommands.literal("name")
                    .executes(ctx -> {
                        ctx.getSource().sendFeedback(Component.literal(nameSelected("")));
                        return 1;
                    })
                    .then(ClientCommands.argument("text", StringArgumentType.greedyString())
                            .executes(ctx -> {
                                ctx.getSource().sendFeedback(Component.literal(
                                        nameSelected(StringArgumentType.getString(ctx, "text"))));
                                return 1;
                            })));
            root.then(ClientCommands.literal("models").executes(ctx -> {
                ctx.getSource().sendFeedback(Component.literal(describeModels()));
                return 1;
            }));
            root.then(ClientCommands.literal("undo").executes(ctx -> {
                ctx.getSource().sendFeedback(Component.literal(undoBlocks()));
                return 1;
            }));
            root.then(ClientCommands.literal("main").executes(ctx -> {
                ctx.getSource().sendFeedback(Component.literal(toggleMainSelected()));
                return 1;
            }));
            root.then(ClientCommands.literal("debug").then(ClientCommands.literal("block").executes(ctx -> {
                ctx.getSource().sendFeedback(Component.literal(debugBlock()));
                return 1;
            })));
            dispatcher.register(root);
        });

        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
        // Playback entities are moved by the (integrated) server every tick.
        ServerTickEvents.END_SERVER_TICK.register(playback::tick);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            playback.stop();
            playback.forgetBlocks();
        });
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
        if (blockMode != 0) {
            return (blockMode == 2 ? "Блоки за игроком: " : "Блоки: радиус ") + blockRadius();
        }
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

    // blocks: the selected area, or a cube around the player

    private static final int[] BLOCK_RADII = {8, 16, 32, 64, 127};
    /** 0 = selected area, 1 = cube around the player, 2 = cube that follows the player */
    private int blockMode = 0;
    private int blockRadiusIndex = 1;

    int blockMode() {
        return blockMode;
    }

    void cycleBlockMode() {
        blockMode = (blockMode + 1) % 3;
        if (blockMode == 2 && blockRadiusIndex > 2) {
            blockRadiusIndex = 2; // a moving cube larger than 32 is too slow
        }
    }

    int blockRadius() {
        return BLOCK_RADII[blockRadiusIndex];
    }

    void cycleBlockRadius() {
        blockRadiusIndex = (blockRadiusIndex + 1) % (blockMode == 2 ? 3 : BLOCK_RADII.length);
    }

    /** The two corners of the blocks to take (around where the player stands now), or null if nothing is chosen. */
    private BlockPos[] blockBox() {
        if (blockMode == 0) {
            return hasArea() ? new BlockPos[]{point1, point2} : null;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return null;
        }
        BlockPos p = mc.player.blockPosition();
        int r = blockRadius();
        return new BlockPos[]{new BlockPos(p.getX() - r, p.getY() - r, p.getZ() - r),
                new BlockPos(p.getX() + r, p.getY() + r, p.getZ() + r)};
    }

    public boolean isAreaTooBig() {
        return blockMode == 0 && hasArea() && AreaScanner.volume(point1, point2) > AreaScanner.MAX_VOLUME;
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

    // playback

    public boolean isPlaying() {
        return playback.isRunning();
    }

    public int playingCount() {
        return playback.shownCount();
    }

    public boolean isPlayAtPlayer() {
        return playAtPlayer;
    }

    public void togglePlayAtPlayer() {
        playAtPlayer = !playAtPlayer;
    }

    public boolean isBackgroundOn() {
        return backgroundOn;
    }

    public void toggleBackground() {
        backgroundOn = !backgroundOn;
    }

    // takes

    public boolean isMain(String name) {
        return store.get(name).main;
    }

    public boolean hasWorld(String name) {
        return store.hasWorld(name);
    }

    public void toggleMain(String name) {
        store.toggleMain(name);
    }

    public String toggleMainSelected() {
        String name = selectedTake != null ? selectedTake : (store.list().isEmpty() ? null : store.list().get(0));
        if (name == null) {
            return "ActorKit: пока нет записей.";
        }
        store.toggleMain(name);
        return store.get(name).main
                ? "ActorKit: главная запись — " + TakeStore.shortName(name) + (store.hasWorld(name) ? "" : " (в ней нет блоков)")
                : "ActorKit: главная запись снята.";
    }

    public List<String> takeNames() {
        return store.list();
    }

    /** The name of the take for lists: what the player typed, or the date. */
    public String takeTitle(String name) {
        return store.displayName(name);
    }

    /** The name the player gave to the take, "" if none (the list then shows the date). */
    public String getTakeName(String name) {
        return store.get(name).name;
    }

    /** The length of the take as "0:12", "" if it is not known. */
    public String takeDuration(String name) {
        long ticks = store.ticksOf(name);
        return ticks > 0 ? TakeStore.durationText(ticks) : "";
    }

    public String takeInfo(String name) {
        String d = takeDuration(name);
        return store.displayName(name) + (d.isEmpty() ? "" : " · " + d);
    }

    public void setTakeName(String name, String text) {
        store.rename(name, text);
    }

    /** /actorkit name: names the take selected in the menu; empty text gives the name back to the date. */
    public String nameSelected(String text) {
        if (selectedTake == null || !Files.isRegularFile(store.path(selectedTake))) {
            return "ActorKit: сначала выбери запись в меню «Записи».";
        }
        String kept = store.rename(selectedTake, text);
        return kept.isEmpty()
                ? "ActorKit: название убрано, запись снова называется по дате (" + TakeStore.shortName(selectedTake) + ")."
                : "ActorKit: запись теперь называется «" + kept + "».";
    }

    // ---- settings menu

    public boolean isPlaceBlocks() {
        return store.options.placeBlocks;
    }

    public void togglePlaceBlocks() {
        store.options.placeBlocks = !store.options.placeBlocks;
        store.saveSettings();
    }

    public boolean isMatchMainTime() {
        return store.options.matchMainTime;
    }

    public void toggleMatchMainTime() {
        store.options.matchMainTime = !store.options.matchMainTime;
        store.saveSettings();
    }

    /** Title and length of the main take, or null if there is none. */
    public String mainTakeInfo() {
        String main = store.mainName();
        return main == null ? null : takeInfo(main);
    }

    public long getMatchTicks() {
        return matchTicks;
    }

    /** How many blocks replaced by a playback can still be put back. */
    public int undoableBlocks() {
        return playback.undoCount();
    }

    /** Puts back the blocks that a playback replaced. */
    public String undoBlocks() {
        MinecraftServer server = Minecraft.getInstance().getSingleplayerServer();
        if (server == null) {
            return "ActorKit: это работает только в одиночной игре.";
        }
        if (playback.undoCount() == 0) {
            return "ActorKit: нечего возвращать.";
        }
        server.execute(() -> {
            int n = playback.restoreBlocks();
            Minecraft.getInstance().execute(() -> {
                Minecraft m = Minecraft.getInstance();
                if (m.player != null) {
                    m.player.sendSystemMessage(Component.literal("ActorKit: блоки возвращены: " + n + "."));
                }
            });
        });
        return "ActorKit: возвращаю блоки...";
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
        return includedCount() > 0 || blockBox() != null;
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

    /** True if the skin of this take comes from a file in the skins folder (then "nick" is the file name). */
    public boolean isSkinFromFile(String name) {
        return store.get(name).skin == SkinFetcher.Source.FILE;
    }

    /** Where the skins folder is and which skin files lie in it. */
    private String listSkinFiles() {
        Path folder = store.skinCache();
        try {
            Files.createDirectories(folder);
        } catch (Exception ignored) {
            // the folder is only a convenience
        }
        List<String> names = SkinFetcher.localNames(folder);
        return "ActorKit: папка скинов: " + folder.toAbsolutePath()
                + (names.isEmpty()
                ? ". Пока пусто: положи туда файлы .png (скин 64×64 или 64×32)."
                : ". Файлы: " + String.join(", ", names) + ". Выбрать: /actorkit skin file имя");
    }

    /** Says at once whether the skin file of the take is there. A file is checked on the spot, no network is needed. */
    private String describeFileSkin(String takeName, TakeStore.Settings s) {
        Path folder = store.skinCache();
        try {
            Files.createDirectories(folder);
        } catch (Exception ignored) {
            // the folder is only a convenience
        }
        String head = "ActorKit: запись " + TakeStore.shortName(takeName) + " — скин из файла";
        if (s.nick.isBlank()) {
            return head + " (имя файла = имя актёра, например Steve.png). Папка: " + folder.toAbsolutePath();
        }
        String shown = SkinFetcher.withoutPng(s.nick) + ".png";
        if (SkinFetcher.localFile(folder, s.nick) == null) {
            return head + ": файл «" + shown + "» не найден. Папка: " + folder.toAbsolutePath()
                    + ". Что в ней лежит: /actorkit skin list";
        }
        if (SkinFetcher.cached(folder, SkinFetcher.Source.FILE, s.nick) == null) {
            return head + ": файл «" + shown + "» найден, но это не скин. Нужен PNG 64×64 или 64×32 (или в 2–4 раза больше).";
        }
        return head + ": «" + shown + "» найден. Он попадёт в экспорт .glb (в мире двойник пока со скином по умолчанию).";
    }

    public void cycleSkin(String name) {
        TakeStore.Settings s = store.get(name);
        s.skin = s.skin.next();
        store.saveSettings();
    }

    /** Sets the skin source (and optionally the nickname) of the selected take, or of the newest one. */
    /** Understands "auto", "wide" (also normal, regular, classic, default) and "slim" (thin, alex); null if it is none of them. */
    static TakeStore.Model parseModel(String text) {
        if (text == null) {
            return null;
        }
        return switch (text.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "auto", "авто" -> TakeStore.Model.AUTO;
            case "wide", "normal", "regular", "classic", "default", "steve", "обычная", "обычные" -> TakeStore.Model.WIDE;
            case "slim", "thin", "alex", "тонкая", "тонкие" -> TakeStore.Model.SLIM;
            default -> null;
        };
    }

    private static final String MODEL_HELP = "Варианты: auto, wide (обычная), slim (тонкие руки) или имя файла из папки models (/actorkit models).";

    /** What a model word means: one of the usual models, or a file of the models folder (then file is its name). */
    private record ModelChoice(TakeStore.Model model, String file) {
        String label() {
            return model == TakeStore.Model.CUSTOM ? "своя: " + file : model.label;
        }
    }

    /** auto / wide / slim, or the name of a model file; null if it is none of them. */
    private ModelChoice parseChoice(String text) {
        TakeStore.Model m = parseModel(text);
        if (m != null) {
            return new ModelChoice(m, "");
        }
        String file = ModelFile.canonicalName(store.modelsDir(), text);
        return file == null ? null : new ModelChoice(TakeStore.Model.CUSTOM, file);
    }

    /** The words that /actorkit skin model suggests: the usual models and the files of the models folder. */
    private List<String> modelWords() {
        List<String> words = new ArrayList<>(List.of("auto", "wide", "slim"));
        words.addAll(ModelFile.names(store.modelsDir()));
        return words;
    }

    /** /actorkit models: where the folder is and which models lie in it. */
    public String describeModels() {
        Path folder = store.modelsDir();
        ModelFile.ensureDefaults(folder);
        List<String> names = ModelFile.names(folder);
        return "ActorKit: папка моделей: " + folder.toAbsolutePath()
                + (names.isEmpty() ? ". Пока пусто." : ". Модели: " + String.join(", ", names)
                + ". Выбрать: /actorkit skin model имя или шестерёнка у записи.");
    }

    /** /actorkit skin model slim: the arms of all players of the take selected in the menu. */
    public String setModelOfSelected(String text) {
        ModelChoice model = parseChoice(text);
        if (model == null) {
            return "ActorKit: модель «" + text + "» не знаю. " + MODEL_HELP;
        }
        String name = selectedTake;
        if (name == null) {
            List<String> all = store.list();
            if (all.isEmpty()) {
                return "ActorKit: пока нет записей.";
            }
            name = all.get(0);
        }
        store.get(name).model = model.model();
        store.get(name).modelFile = model.file();
        store.saveSettings();
        return "ActorKit: запись " + TakeStore.shortName(name) + " — модель: " + model.label() + ".";
    }

    public String setSkin(SkinFetcher.Source source, String nick) {
        return setSkin(source, nick, null);
    }

    public String setSkin(SkinFetcher.Source source, String nick, String modelText) {
        // for a file the name is the whole rest of the line, so a model word at the end is cut off here
        // (unless a file with exactly that long name exists)
        if (source == SkinFetcher.Source.FILE && nick != null) {
            int space = nick.lastIndexOf(' ');
            if (space > 0 && parseChoice(nick.substring(space + 1)) != null
                    && SkinFetcher.localFile(store.skinCache(), nick) == null) {
                modelText = nick.substring(space + 1);
                nick = nick.substring(0, space).trim();
            }
        }
        ModelChoice model = null;
        if (modelText != null) {
            model = parseChoice(modelText);
            if (model == null) {
                return "ActorKit: модель «" + modelText + "» не знаю. " + MODEL_HELP;
            }
        }
        final String modelNote = model == null ? "" : " Модель: " + model.label() + ".";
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
        if (model != null) {
            s.model = model.model();
            s.modelFile = model.file();
        }
        store.saveSettings();

        if (source == SkinFetcher.Source.FILE) {
            return describeFileSkin(name, s) + modelNote;
        }

        // Download the skin now and say whether it was found, so a wrong nickname or no internet shows at once.
        if (nick != null && !nick.isEmpty() && source != SkinFetcher.Source.NONE) {
            Path cache = store.skinCache();
            String wanted = nick;
            CompletableFuture.runAsync(() -> {
                SkinFetcher.Result r = SkinFetcher.fetchResult(cache, source, wanted);
                String text = r == null
                        ? "ActorKit: скин «" + wanted + "» не найден (" + source.label + "). Проверь ник и интернет."
                        : "ActorKit: скин «" + wanted + "» найден (" + r.source.label + ")"
                        + ("slim".equals(r.model) ? ", тонкие руки" : "") + "." + modelNote;
                Minecraft.getInstance().execute(() -> {
                    Minecraft m = Minecraft.getInstance();
                    if (m.player != null) {
                        m.player.sendSystemMessage(Component.literal(text));
                    }
                });
            });
        }
        return "ActorKit: запись " + TakeStore.shortName(name) + " — скин: " + source.label
                + (s.nick.isEmpty() ? " (по имени актёра)" : ", ник " + s.nick) + "." + modelNote;
    }

    // ---- advanced settings of one take (the gear screen): single players, their skin and model, the preview

    /** The picture of a player for the preview: the skin (null if not known), the model, its name and a status text. */
    record PreviewData(PngTool.Image skin, List<float[]> quads, String modelText, String status, CpmView cpm) {
    }

    /** The model of a player as quads for the preview, and its name. A model that cannot be read is shown as the usual one. */
    private PreviewData withModel(String take, String actor, PngTool.Image skin, SkinFetcher.Result r, String status) {
        TakeStore.Model model = store.modelFor(take, actor);
        if (model == TakeStore.Model.CUSTOM) {
            String file = store.modelFileFor(take, actor);
            ModelFile.Model m = ModelFile.load(store.modelsDir(), file);
            if (m != null) {
                return new PreviewData(skin, m.all, "Своя модель: " + file, status, null);
            }
            return new PreviewData(skin, ModelFile.standard(false).all, "Модель «" + file + "» не найдена, показана обычная", status, null);
        }
        Boolean slim = SkinFetcher.slimFor(model, r);
        boolean isSlim = slim != null && slim;
        if (skin != null && skin.h * 2 == skin.w) {
            return new PreviewData(skin, SkinPreview.legacyPlayer(), "Обычные руки (старый скин)", status, null);
        }
        return new PreviewData(skin, ModelFile.standard(isSlim).all, isSlim ? "Тонкие руки" : "Обычные руки", status, null);
    }

    private final java.util.Set<String> previewFetching = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Names of the players (not mobs) of the take, in the order of the file. */
    // ------------------------------------------------------------------ mini editor

    float takeSeconds(String take) {
        return store.ticksOf(take) / 20F;
    }

    float takeSpeed(String take) {
        return store.get(take).speed;
    }

    void setTakeSpeed(String take, float speed) {
        store.get(take).speed = speed;
        store.saveSettings();
    }

    List<float[]> takeHolds(String take) {
        return store.get(take).holds;
    }

    void addTakeHold(String take, float moment, float extra) {
        store.get(take).holds.add(new float[]{moment, extra});
        store.saveSettings();
    }

    void removeTakeHold(String take) {
        List<float[]> holds = store.get(take).holds;
        if (!holds.isEmpty()) {
            holds.remove(holds.size() - 1);
            store.saveSettings();
        }
    }

    int takeWaves(String take) {
        return store.get(take).waves.size();
    }

    void addTakeWave(String take, float from, float to, float speed) {
        store.get(take).waves.add(new float[]{from, to, speed});
        store.saveSettings();
    }

    void removeTakeWave(String take) {
        List<float[]> waves = store.get(take).waves;
        if (!waves.isEmpty()) {
            waves.remove(waves.size() - 1);
            store.saveSettings();
        }
    }

    TimeEdit timeEdit(String take) {
        return new TimeEdit(store.get(take).speed, store.get(take).holds, store.get(take).waves);
    }

    public List<String> takePlayers(String take) {
        List<String> result = new ArrayList<>();
        try {
            for (GlbExporter.Actor a : TakeIO.load(store.path(take))) {
                if (a.player && !result.contains(a.name)) {
                    result.add(a.name);
                }
            }
        } catch (Exception ex) {
            LOG.warn("Could not read the players of a take", ex);
        }
        return result;
    }

    /** The own skin source of a player: "по записи (...)" while there is none. */
    public String actorSkinLabel(String take, String actor) {
        TakeStore.ActorSettings a = store.get(take).actors.get(actor);
        return a != null && a.skin != null ? a.skin.label : "по записи (" + store.get(take).skin.label + ")";
    }

    /** As the player has it now (own or the one of the take). */
    public String actorNick(String take, String actor) {
        return store.nickFor(take, actor);
    }

    public boolean actorSkinFromFile(String take, String actor) {
        return store.skinFor(take, actor) == SkinFetcher.Source.FILE;
    }

    private static String modelText(TakeStore.Model model, String file) {
        return model == TakeStore.Model.CUSTOM ? "Своя: " + file : model.label;
    }

    public String actorModelLabel(String take, String actor) {
        TakeStore.ActorSettings a = store.get(take).actors.get(actor);
        return a != null && a.model != null ? modelText(a.model, a.modelFile)
                : "по записи (" + modelText(store.get(take).model, store.get(take).modelFile) + ")";
    }

    /** Own skin source of the player: as the take, Auto, Ely.by, Mojang, file, none, and round again. */
    public void cycleActorSkin(String take, String actor) {
        TakeStore.ActorSettings a = store.actorSettings(take, actor);
        a.skin = a.skin == null ? SkinFetcher.Source.AUTO
                : (a.skin == SkinFetcher.Source.NONE ? null : a.skin.next());
        cleanActor(take, actor);
    }

    /** Own model of the player: as the take, Auto, wide, slim, then every file of the models folder, and round again. */
    public void cycleActorModel(String take, String actor) {
        TakeStore.ActorSettings a = store.actorSettings(take, actor);
        List<String> files = ModelFile.names(store.modelsDir());
        if (a.model == null) {
            a.model = TakeStore.Model.AUTO;
        } else if (a.model == TakeStore.Model.AUTO) {
            a.model = TakeStore.Model.WIDE;
        } else if (a.model == TakeStore.Model.WIDE) {
            a.model = TakeStore.Model.SLIM;
        } else {
            int index = a.model == TakeStore.Model.CUSTOM ? files.indexOf(a.modelFile) + 1 : 0;
            if (index < files.size()) {
                a.model = TakeStore.Model.CUSTOM;
                a.modelFile = files.get(index);
            } else {
                a.model = null;
                a.modelFile = null;
            }
        }
        cleanActor(take, actor);
    }

    /** Own nickname (or skin file name) of the player; empty text means "the name of the actor". */
    public void setActorNick(String take, String actor, String text) {
        TakeStore.ActorSettings a = store.actorSettings(take, actor);
        a.nick = text == null ? "" : text.trim();
        cleanActor(take, actor);
    }

    public void resetActor(String take, String actor) {
        store.resetActor(take, actor);
    }

    private void cleanActor(String take, String actor) {
        TakeStore.ActorSettings a = store.get(take).actors.get(actor);
        if (a != null && a.isEmpty()) {
            store.get(take).actors.remove(actor);
        }
        store.saveSettings();
    }

    /**
     * The preview of a player. If the take has the CPM model of this player (recorded with the CPM option), the preview
     * shows that model with its recorded poses, gestures and animations, frame after frame, exactly as the export has it.
     */
    PreviewData preview(String take, String actor) {
        try {
            for (GlbExporter.Actor a : TakeIO.load(store.path(take))) {
                if (a.player && a.name.equals(actor)) {
                    CpmView view = CpmView.of(a);
                    PngTool.Image sheet = view == null ? null : PngTool.decode(a.cpmTexturePng);
                    if (view != null && sheet != null) {
                        return new PreviewData(sheet, view.quadsAt(0), "Модель CPM: кубов " + view.cubes() + ", кадров " + view.frames(),
                                "модель CPM из записи", view);
                    }
                    break;
                }
            }
        } catch (Exception ex) {
            LOG.warn("ActorKit: просмотр модели CPM не удался", ex);
        }
        return previewOfSkin(take, actor);
    }

    /** The skin of a player as the preview needs it. Only what is already on the disk is used; a missing skin is fetched. */
    private PreviewData previewOfSkin(String take, String actor) {
        SkinFetcher.Source source = store.skinFor(take, actor);
        String nick = store.nickFor(take, actor);
        TakeStore.Model model = store.modelFor(take, actor);
        if (source == SkinFetcher.Source.NONE) {
            return withModel(take, actor, null, null, "без текстуры");
        }
        Path cache = store.skinCache();
        SkinFetcher.Result r = SkinFetcher.cached(cache, source, nick);
        if (r == null) {
            String status;
            if (source == SkinFetcher.Source.FILE) {
                status = "файл «" + SkinFetcher.withoutPng(nick) + ".png» не найден в папке skins";
            } else if (previewFetching.add(source + "|" + nick)) {
                CompletableFuture.runAsync(() -> SkinFetcher.fetchResult(cache, source, nick));
                status = "скачиваю скин...";
            } else {
                status = "скин не найден (пока): " + nick;
            }
            return withModel(take, actor, null, null, status);
        }
        return withModel(take, actor, PngTool.decode(r.png), r, "скин найден (" + r.source.label + ")");
    }

    /**
     * 0 = ordinary skin model, 1 = CPM model without its animations, 2 = CPM model with its poses, gestures and
     * animations on top of the ordinary movements, 3 = the same but only the animations of the CPM model move it.
     */
    public int cpmMode() {
        if (!store.options.useCpm) {
            return 0;
        }
        if (!store.options.recordAnimations) {
            return 1;
        }
        return store.options.cpmVanillaMotion ? 2 : 3;
    }

    public void cycleCpmMode() {
        int next = (cpmMode() + 1) % 4;
        store.options.useCpm = next != 0;
        store.options.recordAnimations = next >= 2;
        store.options.cpmVanillaMotion = next != 3;
        store.saveSettings();
    }

    public boolean isRecordPoses() {
        return store.options.recordPoses;
    }

    public void toggleRecordPoses() {
        store.options.recordPoses = !store.options.recordPoses;
        store.saveSettings();
    }

    public boolean isSharpTextures() {
        return store.options.sharpTextures;
    }

    public void toggleSharpTextures() {
        store.options.sharpTextures = !store.options.sharpTextures;
        store.saveSettings();
    }

    // ---------------------------------------------------------------- recording control

    public String startRecording() {
        if (recording) {
            return "ActorKit: запись уже идёт.";
        }
        Minecraft mc = Minecraft.getInstance();
        actors = new LinkedHashMap<>();
        tick = 0;
        lastGameTime = Long.MIN_VALUE;
        poseFailures = 0;
        worldRecorder = null;

        StringBuilder note = new StringBuilder();
        BlockPos[] box = blockBox();
        if (box != null && mc.level != null) {
            try {
                worldRecorder = blockMode == 2
                        ? new FollowRecorder(mc.level, blockRadius(),
                        () -> mc.player == null ? null : mc.player.blockPosition())
                        : new WorldRecorder(mc.level, box[0], box[1]);
                note.append(" Блоки области записываются.");
            } catch (AreaScanner.AreaTooBigException ex) {
                return "ActorKit: " + ex.getMessage();
            } catch (Throwable t) {
                LOG.error("Could not start recording the blocks", t);
                worldRecorder = null;
                note.append(" Блоки записать не удалось (см. latest.log).");
            }
        }
        recording = true;

        // "as long as the main take": the recording stops when the main take would end, and the main take plays along
        matchTicks = 0;
        String main = store.mainName();
        if (store.options.matchMainTime && main != null && !main.equals(overwriteTarget)) {
            long mainTicks = store.ticksOf(main);
            if (mainTicks > 0) {
                matchTicks = mainTicks;
                note.append(" Запись закончится сама через ").append(TakeStore.durationText(mainTicks))
                        .append(" (как главная).");
            } else {
                note.append(" Длину главной записи узнать не удалось, запись без ограничения.");
            }
        }

        if (backgroundOn || matchTicks > 0) {
            List<String> names = backgroundOn ? includedNamesOldestFirst() : new ArrayList<>();
            if (matchTicks > 0 && !names.contains(main)) {
                names.add(main);
            }
            if (overwriteTarget != null) {
                names.remove(overwriteTarget);
            }
            if (!names.isEmpty()) {
                // with "place blocks" on they are put while recording too, and become part of the new recording
                note.append(' ').append(playTakes(names, true));
            }
        }
        return (overwriteTarget == null
                ? "ActorKit: запись началась."
                : "ActorKit: запись началась, она заменит " + TakeStore.shortName(overwriteTarget) + ".") + note;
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
        matchTicks = 0;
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
                if (a.cpmTexture != null) {
                    o.addProperty("cpmTexture", a.cpmTexture);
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

            // blocks of the area: how it looked at the start and every change
            boolean wroteWorld = false;
            int blockChanges = 0;
            if (worldRecorder != null) {
                WorldData wd = worldRecorder.finish();
                blockChanges = wd.events.size();
                if (!wd.isEmpty()) {
                    wd.write(store.worldPath(name));
                    wroteWorld = true;
                }
            } else {
                Files.deleteIfExists(store.worldPath(name));
            }

            msg = "ActorKit: сохранено " + actors.size() + " существ, " + tick + " тиков"
                    + (wroteWorld ? ", изменений блоков: " + blockChanges : "") + " → " + file;
            lastSavedName = name;
            lastSaveFailed = false;
            selectedTake = name;
            store.get(name).included = true;
            if (wroteWorld && store.mainName() == null) {
                store.get(name).main = true; // the first take with blocks becomes the main one
            }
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
        worldRecorder = null;
        stopPlayback();
        return msg;
    }

    // ---------------------------------------------------------------- export

    private List<String> includedNamesOldestFirst() {
        List<String> names = new ArrayList<>();
        List<String> newestFirst = store.list();
        for (int i = newestFirst.size() - 1; i >= 0; i--) {
            if (store.get(newestFirst.get(i)).included) {
                names.add(newestFirst.get(i));
            }
        }
        return names;
    }

    /** "minecraft:block/stone" -> "minecraft:textures/block/stone.png" */
    private static String spriteToTexture(String sprite) {
        int colon = sprite.indexOf(':');
        String ns = colon < 0 ? "minecraft" : sprite.substring(0, colon);
        String path = colon < 0 ? sprite : sprite.substring(colon + 1);
        return ns + ":textures/" + path + ".png";
    }

    /**
     * Puts all included takes into one .glb. The blocks come from the main take (with the block changes);
     * if there is none, the area selected right now is used. Skins are downloaded in the background.
     */
    public String exportScene() {
        return export(false);
    }

    /** Only the blocks as they are now, no recording needed. */
    String exportBlocks() {
        if (blockBox() == null) {
            return "ActorKit: сначала задай точки 1 и 2 или выбери радиус.";
        }
        return export(true);
    }

    private String export(boolean blocksOnly) {
        if (recording) {
            return "ActorKit: сначала останови запись.";
        }
        if (exporting) {
            return "ActorKit: экспорт уже идёт.";
        }
        List<String> names = blocksOnly ? new ArrayList<>() : includedNamesOldestFirst();
        String mainName = store.mainName();
        // whose recorded blocks go into the file: the main take if it is exported too, else the newest exported
        // take that has blocks of its own, else the main take as scenery
        String worldTake = null;
        if (!blocksOnly) {
            if (mainName != null && names.contains(mainName) && store.hasWorld(mainName)) {
                worldTake = mainName;
            }
            for (int i = names.size() - 1; i >= 0 && worldTake == null; i--) {
                if (store.hasWorld(names.get(i))) {
                    worldTake = names.get(i);
                }
            }
            if (worldTake == null && mainName != null && store.hasWorld(mainName)) {
                worldTake = mainName;
            }
        }
        boolean mainWorld = worldTake != null;
        BlockPos[] box = blockBox();
        boolean area = box != null;
        if (names.isEmpty() && !mainWorld && !area) {
            return "ActorKit: нечего экспортировать: включи записи в меню «Записи» или задай область.";
        }

        Minecraft mc = Minecraft.getInstance();
        lastExportError = null;
        lastExportFailed = false;
        lastExportName = null;
        try {
            WorldData worldData = null;
            if (mainWorld) {
                worldData = WorldData.read(store.worldPath(worldTake));
            } else if (area) {
                if (mc.level == null) {
                    return "ActorKit: нужен загруженный мир.";
                }
                worldData = AreaScanner.scan(mc.level, box[0], box[1], null);
            }
            if (mainWorld) {
                timeEdit(worldTake).apply(worldData);
            }
            Map<String, byte[]> spritePngs = new HashMap<>();
            if (worldData != null) {
                for (String sprite : worldData.sprites) {
                    byte[] png = ResourceTextures.load(spriteToTexture(sprite));
                    if (png != null) {
                        spritePngs.put(sprite, png);
                    }
                }
            }

            List<GlbExporter.Actor> actorList = new ArrayList<>();
            List<SkinPlan> plans = new ArrayList<>();
            for (String n : names) {
                for (GlbExporter.Actor a : TakeIO.load(store.path(n))) {
                    if (!a.player && a.textureId != null) {
                        a.texturePng = ResourceTextures.load(a.textureId);
                    }
                    timeEdit(n).apply(a);
                    actorList.add(a);
                    plans.add(new SkinPlan(store.skinFor(n, a.name), store.nickFor(n, a.name), store.modelFor(n, a.name),
                            store.modelFileFor(n, a.name)));
                }
            }
            GlbExporter.sharpTextures = store.options.sharpTextures;

            Files.createDirectories(store.dir());
            String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
            String base = names.size() == 1 ? names.get(0).replaceAll("\\.json$", "")
                    : (names.isEmpty() ? (blocksOnly ? "blocks_" : "area_") : "scene_") + stamp;
            Path file = store.dir().resolve(base + ".glb");
            Path skinCache = store.skinCache();

            exporting = true;
            WorldData worldFinal = worldData;
            CompletableFuture.runAsync(() ->
                    exportInBackground(actorList, plans, worldFinal, spritePngs, file, skinCache));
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
    /** Where the skin of a player comes from and how wide the arms are, decided before the export starts. */
    private record SkinPlan(SkinFetcher.Source source, String nick, TakeStore.Model model, String modelFile) {
    }

    private void exportInBackground(List<GlbExporter.Actor> actorList, List<SkinPlan> plans,
                                    WorldData worldData, Map<String, byte[]> spritePngs, Path file, Path skinCache) {
        String message;
        String savedName = null;
        String error = null;
        try {
            int noSkin = 0;
            int noModel = 0;
            Map<String, ModelFile.Model> models = new HashMap<>();
            for (int i = 0; i < actorList.size(); i++) {
                GlbExporter.Actor a = actorList.get(i);
                SkinPlan plan = plans.get(i);
                if (!a.player) {
                    continue;
                }
                if (a.cpmTexturePng != null) {
                    a.texturePng = a.cpmTexturePng; // the texture sheet of the CPM model is in the take
                    continue;
                }
                SkinFetcher.Result skin = SkinFetcher.fetchResult(skinCache, plan.source(), plan.nick());
                if (skin != null) {
                    a.texturePng = skin.png;
                } else if (plan.source() != SkinFetcher.Source.NONE) {
                    noSkin++;
                }
                if (plan.model() == TakeStore.Model.CUSTOM) {
                    ModelFile.Model m = models.computeIfAbsent(plan.modelFile(), f -> ModelFile.load(store.modelsDir(), f));
                    if (m != null) {
                        a.customParts = m.parts;
                    } else {
                        noModel++;
                    }
                } else {
                    a.slimArms = SkinFetcher.slimFor(plan.model(), skin);
                }
            }
            int count = GlbExporter.export(actorList, new ArrayList<>(), worldData, spritePngs, file);
            savedName = file.getFileName().toString();
            int textures = spritePngs.size();
            message = "ActorKit: экспорт готов (существ: " + count
                    + (worldData == null ? "" : ", граней блоков: " + worldData.base.size()
                    + ", изменений: " + worldData.events.size() + ", текстур блоков: " + textures)
                    + ") → " + file + (noSkin > 0 ? ". Скин не найден у игроков: " + noSkin : "")
                    + (noModel > 0 ? ". Модель из файла не найдена или не читается у игроков: " + noModel + " (/actorkit models)" : "");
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

    // ---------------------------------------------------------------- playback in the world

    public String playSelected() {
        if (selectedTake == null) {
            List<String> all = store.list();
            if (all.isEmpty()) {
                return "ActorKit: пока нет записей.";
            }
            selectedTake = all.get(0);
        }
        List<String> one = new ArrayList<>();
        one.add(selectedTake);
        return playTakes(one, true);
    }

    public String playScene() {
        return playTakes(includedNamesOldestFirst(), true);
    }

    /** The take whose blocks are put into the world: the main take if it is played, otherwise the first one with blocks. */
    private String blockSourceOf(List<String> names) {
        String main = store.mainName();
        if (main != null && names.contains(main) && store.hasWorld(main)) {
            return main;
        }
        for (String n : names) {
            if (store.hasWorld(n)) {
                return n;
            }
        }
        return null;
    }

    private String playTakes(List<String> names, boolean allowBlocks) {
        Minecraft mc = Minecraft.getInstance();
        MinecraftServer server = mc.getSingleplayerServer();
        if (server == null || mc.player == null) {
            return "Проигрывание работает пока только в одиночной игре.";
        }
        if (names.isEmpty()) {
            return "Нет записей для проигрывания.";
        }
        try {
            List<GlbExporter.Actor> list = new ArrayList<>();
            List<String> nicks = new ArrayList<>();
            List<SkinFetcher.Result> skins = new ArrayList<>();
            List<Runnable> downloads = new ArrayList<>();
            int fileSkins = 0;
            int missingFiles = 0;
            Path cache = store.skinCache();
            for (String n : names) {
                for (GlbExporter.Actor a : TakeIO.load(store.path(n))) {
                    final SkinFetcher.Source source = store.skinFor(n, a.name);
                    final String nick = store.nickFor(n, a.name);
                    list.add(a);
                    // for a skin file the "nick" is a file name: the double must not be looked up under that name
                    nicks.add(source == SkinFetcher.Source.FILE ? a.name : nick);
                    SkinFetcher.Result skin = null;
                    if (a.player && source != SkinFetcher.Source.NONE) {
                        // Only the cache is used here, so the playback starts at once and stays in step with a recording.
                        skin = SkinFetcher.cached(cache, source, nick);
                        if (skin == null) {
                            if (source == SkinFetcher.Source.FILE) {
                                missingFiles++;
                            } else {
                                downloads.add(() -> SkinFetcher.fetchResult(cache, source, nick));
                            }
                        } else if (source == SkinFetcher.Source.FILE) {
                            fileSkins++;
                        }
                    }
                    skins.add(skin);
                }
            }
            UUID id = mc.player.getUUID();
            boolean here = playAtPlayer;
            reportedProblem = null;
            reportedNotice = null;

            // blocks: only if the player turned it on in the settings
            WorldData blockData = null;
            String blockNote = "";
            if (allowBlocks && store.options.placeBlocks) {
                String blockSource = blockSourceOf(names);
                if (blockSource == null) {
                    blockNote = " Блоки не ставятся: среди записей нет записи с блоками.";
                } else {
                    try {
                        WorldData wd = WorldData.read(store.worldPath(blockSource));
                        if (wd.hasBlockStates()) {
                            blockData = wd;
                            blockNote = " Блоки ставятся (только в творческом режиме).";
                        } else {
                            blockNote = " Блоки не ставятся: эта запись сделана старой версией, запиши её заново.";
                        }
                    } catch (Exception worldEx) {
                        LOG.error("Could not read the blocks of a take", worldEx);
                        blockNote = " Блоки не ставятся: файл блоков не прочитался (см. latest.log).";
                    }
                }
            }
            final WorldData blocksToPlace = blockData;
            server.execute(() -> playback.start(server, id, list, nicks, skins, here, blocksToPlace));
            String fileNote = (fileSkins > 0 ? " Скин из файла в мире пока не показывается (он есть в экспорте .glb)." : "")
                    + (missingFiles > 0 ? " Файл скина не найден у игроков: " + missingFiles + " (/actorkit skin list)." : "")
                    + blockNote;
            if (!downloads.isEmpty()) {
                // Skins that are not downloaded yet: fetch them now so that the next playback shows them.
                CompletableFuture.runAsync(() -> downloads.forEach(Runnable::run));
                return "Проигрывание запущено (записей: " + names.size() + "). Скины ещё не скачаны, при следующем запуске они появятся." + fileNote;
            }
            return "Проигрывание запущено (записей: " + names.size() + ")." + fileNote;
        } catch (Exception ex) {
            LOG.error("Could not start playback", ex);
            return "Не удалось запустить проигрывание (см. latest.log).";
        }
    }

    public String stopPlayback() {
        MinecraftServer server = Minecraft.getInstance().getSingleplayerServer();
        if (server != null) {
            server.execute(playback::stop);
        }
        return "ActorKit: проигрывание остановлено.";
    }

    /** Tells what the game's model reader finds for the block you look at (for finding problems). */
    private String debugBlock() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return "ActorKit: нужен загруженный мир.";
        }
        HitResult hit = mc.hitResult;
        if (!(hit instanceof BlockHitResult blockHit) || hit.getType() != HitResult.Type.BLOCK) {
            return "ActorKit: посмотри на блок.";
        }
        BlockPos pos = blockHit.getBlockPos();
        BlockState state = mc.level.getBlockState(pos);
        BlockModelReader.clearCache();
        List<BakedQuadReader.ModelQuad> quads = BlockModelReader.quadsOf(state);
        if (quads == null) {
            return "ActorKit: модель блока не прочиталась (" + BlockModelReader.lastProblem() + "), будут простые коробки.";
        }
        StringBuilder sprites = new StringBuilder();
        for (BakedQuadReader.ModelQuad q : quads) {
            if (q.sprite != null && sprites.indexOf(q.sprite) < 0) {
                sprites.append(sprites.length() == 0 ? "" : ", ").append(q.sprite);
            }
        }
        return "ActorKit: у блока " + quads.size() + " граней, текстуры: " + sprites;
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

        String notice = playback.notice();
        if (notice != null && !notice.equals(reportedNotice) && mc.player != null) {
            reportedNotice = notice;
            mc.player.sendSystemMessage(Component.literal("ActorKit: " + notice + "."));
        }

        String problem = playback.problem();
        if (problem != null && !problem.equals(reportedProblem) && mc.player != null) {
            reportedProblem = problem;
            mc.player.sendSystemMessage(Component.literal("ActorKit: проигрывание: " + problem));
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

        if (worldRecorder != null) {
            worldRecorder.poll((int) tick);
        }

        AABB box = mc.player.getBoundingBox().inflate(getRadius());
        Filter active = filter;
        List<Entity> found = mc.level.getEntities((Entity) null, box,
                e -> e instanceof LivingEntity && e.isAlive() && active.accepts(e)
                        && !Playback.GHOSTS.contains(e.getUUID()));

        for (Entity e : found) {
            LivingEntity living = (LivingEntity) e;
            Actor actor = actors.computeIfAbsent(living.getUUID(), id -> new Actor(
                    BuiltInRegistries.ENTITY_TYPE.getKey(living.getType()).toString(),
                    living.getName().getString(),
                    living instanceof Player));
            actor.frames.add(captureFrame(living, actor));
        }

        tick++;
        long limit = matchTicks > 0 ? Math.min(matchTicks, MAX_TICKS) : MAX_TICKS;
        if (tick >= limit) {
            String why = matchTicks > 0 && matchTicks <= MAX_TICKS
                    ? "запись закончилась вместе с главной. " : "достигнут лимит 5 минут. ";
            mc.player.sendSystemMessage(Component.literal("ActorKit: " + why + finishAndSave()));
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
        if (ModelReflect.readMember(e, "swinging") instanceof Boolean swinging && swinging) {
            f.addProperty("sw", 1);
        }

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
            if (posed.body() != null) {
                // swimming, crawling, gliding, sleeping...: the game turns the whole body before it draws the parts
                PoseCapture.Result b = posed.body();
                JsonArray q = new JsonArray();
                q.add(r4(b.qx));
                q.add(r4(b.qy));
                q.add(r4(b.qz));
                q.add(r4(b.qw));
                f.add("q", q);
                JsonArray o = new JsonArray();
                o.add(r4(b.tx));
                o.add(r4(b.ty));
                o.add(r4(b.tz));
                f.add("o", o);
            }
            JsonObject parts = new JsonObject();
            walk("root", posed.root(), parts);
            f.add("parts", parts);

            // A player with a CPM model: its cubes, texture, poses, gestures and animations
            if (store.options.useCpm && actor.player) {
                mergeCpm(actor, posed, parts);
            }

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
            PoseCapture.Result body = store.options.recordPoses ? PoseCapture.capture(living, state, e.yBodyRot) : null;
            if (PoseCapture.problem != null && !poseProblemLogged) {
                poseProblemLogged = true;
                LOG.warn("ActorKit: {}", PoseCapture.problem);
            }
            return new Posed(model.root(), wantTexture ? textureIdOf(living, state) : null, body, state);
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
    private boolean cpmProblemLogged = false;
    private boolean cpmFallbackLogged = false;

    /**
     * If the player has a CPM model (mod Customizable Player Models), records its cubes and texture once and, every tick,
     * the poses of its cubes (only what changed). The ordinary parts of the skin model that CPM does not replace stay.
     */
    private void mergeCpm(Actor actor, Posed posed, JsonObject parts) {
        try {
            boolean wantShape = !actor.cpmDone;
            boolean wantDump = wantShape || actor.cpmTicks == 60 || actor.cpmTicks == 120;
            CpmBridge.Result cpm = CpmBridge.read(posed.state(), vanillaPoses(posed.root()),
                    store.options.recordAnimations, wantShape, wantDump, store.options.cpmVanillaMotion);
            if (cpm != null && cpm.dump != null) {
                writeCpmDump(actor, cpm.dump, wantShape ? "в начале записи" : "через " + actor.cpmTicks + " тиков");
            }
            if (actor.cpmDone) {
                actor.cpmTicks++;
            }
            if (CpmBridge.problem != null && !cpmProblemLogged) {
                cpmProblemLogged = true;
                LOG.warn("ActorKit: {}", CpmBridge.problem);
            }
            if (cpm == null) {
                return;
            }
            if (cpm.vanillaFallback && !cpmFallbackLogged) {
                cpmFallbackLogged = true;
                LOG.info("ActorKit: у модели CPM нет своих анимаций, поэтому обычные движения тела оставлены");
            }
            if (store.options.recordAnimations && !cpm.animationsApplied && !cpmProblemLogged) {
                cpmProblemLogged = true;
                LOG.warn("ActorKit: анимации CPM не применены: {}", cpm.animationNote);
            }
            if (wantShape && cpm.geometry != null && cpm.texturePng != null) {
                JsonObject geometry = new JsonObject();

                // ordinary parts that CPM does not replace keep their cubes (the CPM texture sheet has the skin in its corner)
                JsonObject vanillaGeometry = new JsonObject();
                collectQuads("root", posed.root(), vanillaGeometry);
                float scaleU = 64F / cpm.sheetW;
                float scaleV = 64F / cpm.sheetH;
                for (Map.Entry<String, JsonElement> e : vanillaGeometry.entrySet()) {
                    String[] segments = e.getKey().split("/");
                    String top = segments.length > 1 ? segments[1] : "";
                    if (cpm.replacedVanilla.contains(top)) {
                        continue;
                    }
                    JsonArray quads = new JsonArray();
                    for (JsonElement q : e.getValue().getAsJsonArray()) {
                        JsonArray src = q.getAsJsonArray();
                        JsonArray dst = new JsonArray();
                        for (int i = 0; i < src.size(); i++) {
                            float v = src.get(i).getAsFloat();
                            if (i % 5 == 3) {
                                v *= scaleU;
                            } else if (i % 5 == 4) {
                                v *= scaleV;
                            }
                            dst.add(v);
                        }
                        quads.add(dst);
                    }
                    geometry.add(e.getKey(), quads);
                }

                for (Map.Entry<String, List<float[]>> e : cpm.geometry.entrySet()) {
                    JsonArray quads = new JsonArray();
                    for (float[] q : e.getValue()) {
                        JsonArray a = new JsonArray();
                        for (float v : q) {
                            a.add(r4(v));
                        }
                        quads.add(a);
                    }
                    geometry.add(e.getKey(), quads);
                }
                actor.geometry = geometry;
                actor.cpmTexture = java.util.Base64.getEncoder().encodeToString(cpm.texturePng);
                actor.cpmDone = true;
                actor.cpmLast.clear();
                LOG.info("ActorKit: модель CPM игрока {} прочитана (частей: {}, кубов с формой: {}, пропущено кубов: {})",
                        actor.name, cpm.poses.size(), cpm.geometry.size(), cpm.skippedCubes);
            }
            if (!actor.cpmDone) {
                return; // the shape was not read yet; the poses would have nothing to move
            }
            for (Map.Entry<String, float[]> e : cpm.poses.entrySet()) {
                float[] now = e.getValue();
                float[] before = actor.cpmLast.get(e.getKey());
                if (before != null && sameWithin(before, now, 0.0005F)) {
                    continue;
                }
                actor.cpmLast.put(e.getKey(), now.clone());

                JsonObject o = new JsonObject();
                JsonArray p = new JsonArray();
                p.add(r(now[0]));
                p.add(r(now[1]));
                p.add(r(now[2]));
                o.add("p", p);
                JsonArray rot = new JsonArray();
                rot.add(0);
                rot.add(0);
                rot.add(0);
                o.add("r", rot);
                JsonArray q = new JsonArray();
                q.add(r4(now[3]));
                q.add(r4(now[4]));
                q.add(r4(now[5]));
                q.add(r4(now[6]));
                o.add("q", q);
                if (now[7] != 1F || now[8] != 1F || now[9] != 1F) {
                    JsonArray s = new JsonArray();
                    s.add(r4(now[7]));
                    s.add(r4(now[8]));
                    s.add(r4(now[9]));
                    o.add("s", s);
                }
                parts.add(e.getKey(), o);
            }
        } catch (Throwable t) {
            if (!cpmProblemLogged) {
                cpmProblemLogged = true;
                LOG.warn("ActorKit: модель CPM не записана", t);
            }
        }
    }

    /** Writes what was read from CPM into a text file next to the takes, so that a mistake can be found without the game. */
    private void writeCpmDump(Actor actor, StringBuilder dump, String when) {
        try {
            java.nio.file.Path file = store.dir().resolve("cpm_отчёт_" + actor.name.replaceAll("[^A-Za-z0-9_.-]", "_") + ".txt");
            String text = "=== " + when + " ===\n" + dump + "\n";
            if (when.startsWith("в начале")) {
                java.nio.file.Files.writeString(file, text);
            } else {
                java.nio.file.Files.writeString(file, text, java.nio.file.StandardOpenOption.APPEND);
            }
        } catch (Exception ex) {
            LOG.warn("ActorKit: не удалось записать отчёт CPM", ex);
        }
    }

    private static boolean sameWithin(float[] a, float[] b, float eps) {
        if (a.length != b.length) {
            return false;
        }
        for (int i = 0; i < a.length; i++) {
            if (Math.abs(a[i] - b[i]) > eps) {
                return false;
            }
        }
        return true;
    }

    /** The pose of the ordinary parts by name, as {x, y, z, xRot, yRot, zRot}: the base CPM adds its own motion to. */
    @SuppressWarnings("unchecked")
    private static Map<String, float[]> vanillaPoses(ModelPart root) {
        Map<String, float[]> out = new HashMap<>();
        if (childrenField == null) {
            return out;
        }
        try {
            Map<String, ModelPart> children = (Map<String, ModelPart>) childrenField.get(root);
            for (String name : new String[]{"head", "body", "left_arm", "right_arm", "left_leg", "right_leg"}) {
                ModelPart c = children.get(name);
                if (c != null) {
                    out.put(name, new float[]{c.x, c.y, c.z, c.xRot, c.yRot, c.zRot});
                }
            }
        } catch (Exception ignored) {
            // without the ordinary pose the CPM model stays at its rest pose
        }
        return out;
    }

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

    /** Rounds to four decimals (for rotations, which need to be finer than positions). */
    private static float r4(double v) {
        return Math.round(v * 10000.0) / 10000F;
    }

    private static float r(double v) {
        return Math.round(v * 10000.0) / 10000.0F;
    }
}
