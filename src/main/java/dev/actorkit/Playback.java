package dev.actorkit;

import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ItemLike;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.resources.Identifier;
import net.minecraft.core.registries.BuiltInRegistries;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Plays recorded takes inside the world, as real entities moved by the (integrated) server every tick.
 * Players are shown as mannequins that take their skin from the nickname; mobs are created as the same mob.
 *
 * The game's entity classes change often, so the risky steps (creating the entity, giving it a skin, an item)
 * go through reflection; if one fails, the reason is kept in {@link #problem()} and shown in chat.
 */
final class Playback {

    /** Entities made by this class; the recorder ignores them so they do not end up in a new take. */
    static final Set<UUID> GHOSTS = ConcurrentHashMap.newKeySet();
    /** Written into the entity so that leftovers (after a crash) can be found and removed. */
    static final String TAG = "actorkit_ghost";

    private static final class Ghost {
        final GlbExporter.Actor actor;
        final String nick;
        final SkinFetcher.Result skin;
        Entity entity;
        int pointer = 0;
        boolean spawned = false;
        boolean finished = false;
        boolean wasSwinging = false;
        String heldItem = null;

        Ghost(GlbExporter.Actor actor, String nick, SkinFetcher.Result skin) {
            this.actor = actor;
            this.nick = nick;
            this.skin = skin;
        }
    }

    private final List<Ghost> ghosts = new ArrayList<>();
    private ServerLevel level;
    private long playTick;
    private double dx, dy, dz;
    private volatile boolean running = false;
    private volatile String problem = null;
    private volatile int shown = 0;

    // Blocks put into the world while playing (only when the player turned that on in the settings).
    /** Most blocks put per game tick, so a big build does not freeze a weak phone. */
    private static final int BLOCKS_PER_TICK = 2000;
    /** Flag 2 = tell the players, 16 = no neighbour updates (so nothing pops off or falls while the build appears). */
    private static final int PLACE_FLAGS = 2 | 16;
    private volatile String notice = null;
    private WorldData blocks = null;
    private BlockState[] blockStates = new BlockState[0];
    private int baseIndex = 0;
    private int eventIndex = 0;
    private boolean baseDone = false;
    private int blockOffX, blockOffY, blockOffZ;
    private int placedBlocks = 0;
    private int unknownBlocks = 0;
    private int unloadedBlocks = 0;
    /** The block that stood there before, for every position that was replaced; kept until the player undoes it. */
    private final Map<Long, BlockState> replaced = new HashMap<>();

    boolean isRunning() {
        return running;
    }

    /** First problem found since the last start, or null. */
    String problem() {
        return problem;
    }

    int shownCount() {
        return shown;
    }

    /** A message about the blocks (not a failure, the playback goes on), or null. Changes when something new happened. */
    String notice() {
        return notice;
    }

    // ---------------------------------------------------------------- control (server thread)

    void start(MinecraftServer server, UUID playerId, List<GlbExporter.Actor> actors, List<String> nicks,
               List<SkinFetcher.Result> skins, boolean atPlayer, WorldData blockData) {
        stop();
        problem = null;
        notice = null;
        ServerPlayer player = server.getPlayerList().getPlayer(playerId);
        if (player == null || !(player.level() instanceof ServerLevel sl)) {
            problem = "не найден игрок или мир на сервере";
            return;
        }
        level = sl;
        removeLeftovers(server);

        dx = 0;
        dy = 0;
        dz = 0;
        if (atPlayer) {
            for (GlbExporter.Actor a : actors) {
                if (!a.frames.isEmpty()) {
                    GlbExporter.Frame f = a.frames.get(0);
                    dx = player.getX() - f.x;
                    dy = player.getY() - f.y;
                    dz = player.getZ() - f.z;
                    break;
                }
            }
        }

        // blocks: only in creative mode; the offset is made whole so the blocks and the doubles stay together
        blocks = null;
        baseIndex = 0;
        eventIndex = 0;
        baseDone = false;
        placedBlocks = 0;
        unknownBlocks = 0;
        unloadedBlocks = 0;
        if (blockData != null) {
            if (!player.isCreative()) {
                notice = "блоки ставятся только в творческом режиме";
            } else {
                dx = Math.rint(dx);
                dy = Math.rint(dy);
                dz = Math.rint(dz);
                blockOffX = (int) dx;
                blockOffY = (int) dy;
                blockOffZ = (int) dz;
                // places where a block appears only later start as air (also for takes recorded before)
                java.util.Set<BlockPos> known = new java.util.HashSet<>();
                for (int[] b : blockData.baseBlocks) {
                    known.add(new BlockPos(b[0], b[1], b[2]));
                }
                for (WorldData.Event e : blockData.events) {
                    if (e.state >= 0 && known.add(new BlockPos(e.bx, e.by, e.bz))) {
                        blockData.baseBlocks.add(new int[]{e.bx, e.by, e.bz, blockData.stateId("minecraft:air")});
                    }
                }
                blockStates = new BlockState[blockData.states.size()];
                for (int i = 0; i < blockStates.length; i++) {
                    blockStates[i] = BlockStates.decode(blockData.states.get(i));
                }
                blocks = blockData;
            }
        }

        ghosts.clear();
        for (int i = 0; i < actors.size(); i++) {
            if (!actors.get(i).frames.isEmpty()) {
                ghosts.add(new Ghost(actors.get(i), nicks.get(i), skins.get(i)));
            }
        }
        playTick = 0;
        running = !ghosts.isEmpty();
        if (ghosts.isEmpty()) {
            problem = "в записях нет кадров";
        }
    }

    /** Removes every entity of the playback. */
    void stop() {
        for (Ghost g : ghosts) {
            if (g.entity != null) {
                try {
                    g.entity.discard();
                } catch (Throwable ignored) {
                    // already gone
                }
                GHOSTS.remove(g.entity.getUUID());
            }
        }
        ghosts.clear();
        running = false;
        shown = 0;
        blocks = null;
    }

    /** Forgets what could be undone (the world is gone). */
    void forgetBlocks() {
        replaced.clear();
    }

    /** Puts back every block that a playback replaced. Server thread. Returns how many blocks were put back. */
    int restoreBlocks() {
        if (level == null || replaced.isEmpty()) {
            return 0;
        }
        int n = 0;
        try {
            for (Map.Entry<Long, BlockState> e : replaced.entrySet()) {
                BlockPos pos = BlockPos.of(e.getKey());
                if (level.hasChunkAt(pos)) {
                    level.setBlock(pos, e.getValue(), PLACE_FLAGS);
                    n++;
                }
            }
        } catch (Throwable t) {
            notice = "не удалось вернуть блоки: " + describe(t);
        }
        replaced.clear();
        return n;
    }

    /** How many replaced blocks can still be put back. */
    int undoCount() {
        return replaced.size();
    }

    /**
     * Puts the blocks of the take into the world: first the area as it was when the recording started (a part every
     * tick), then every change at its time. With everything = true the rest is put at once (the playback ended).
     */
    private void placeBlocks(boolean everything) {
        WorldData w = blocks;
        if (w == null || level == null) {
            return;
        }
        try {
            int budget = everything ? Integer.MAX_VALUE : BLOCKS_PER_TICK;
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            while (!baseDone && budget > 0) {
                if (baseIndex >= w.baseBlocks.size()) {
                    baseDone = true;
                    if (placedBlocks == 0 && unloadedBlocks > 0) {
                        notice = "область блоков не загружена, подойди ближе: блоки не поставлены";
                    } else if (placedBlocks == 0) {
                        notice = "блоки уже на месте";
                    } else {
                        notice = "блоки поставлены: " + placedBlocks
                                + (unknownBlocks > 0 ? ", неизвестных: " + unknownBlocks : "")
                                + (unloadedBlocks > 0 ? ", не загружено: " + unloadedBlocks : "")
                                + ". Вернуть как было: Настройки → «Вернуть блоки»";
                    }
                    break;
                }
                int[] b = w.baseBlocks.get(baseIndex++);
                BlockState target = blockStates[b[3]];
                if (target == null) {
                    unknownBlocks++;
                } else if (put(pos.set(b[0] + blockOffX, b[1] + blockOffY, b[2] + blockOffZ), target)) {
                    budget--;
                }
            }
            // a change is only put when the area is in place, so a late arriving area cannot cover it
            while (baseDone && budget > 0 && eventIndex < w.events.size()) {
                WorldData.Event e = w.events.get(eventIndex);
                if (!everything && e.tick > playTick) {
                    break;
                }
                eventIndex++;
                BlockState target = e.state >= 0 && e.state < blockStates.length ? blockStates[e.state] : null;
                if (target != null && put(pos.set(e.bx + blockOffX, e.by + blockOffY, e.bz + blockOffZ), target)) {
                    budget--;
                }
            }
        } catch (Throwable t) {
            notice = "ошибка при установке блоков: " + describe(t);
            blocks = null;
        }
    }

    /** Puts one block (only if it is different and the place is loaded) and remembers the old one. */
    private boolean put(BlockPos pos, BlockState target) {
        if (!level.hasChunkAt(pos)) {
            unloadedBlocks++;
            return false;
        }
        BlockState old = level.getBlockState(pos);
        if (old == target) {
            return false;
        }
        replaced.putIfAbsent(pos.asLong(), old);
        level.setBlock(pos, target, PLACE_FLAGS);
        placedBlocks++;
        return true;
    }

    /** Removes entities left behind by an earlier run (for example after a crash). */
    private void removeLeftovers(MinecraftServer server) {
        try {
            for (ServerLevel l : server.getAllLevels()) {
                List<Entity> old = new ArrayList<>();
                for (Entity e : l.getAllEntities()) {
                    if (tagsOf(e).contains(TAG)) {
                        old.add(e);
                    }
                }
                for (Entity e : old) {
                    e.discard();
                }
            }
        } catch (Throwable ignored) {
            // cleaning is a bonus
        }
    }

    // ---------------------------------------------------------------- every server tick

    void tick(MinecraftServer server) {
        if (!running) {
            return;
        }
        placeBlocks(false);
        int alive = 0;
        for (Ghost g : ghosts) {
            if (g.finished) {
                continue;
            }
            List<GlbExporter.Frame> frames = g.actor.frames;
            int firstTick = frames.get(0).tick;
            int lastTick = frames.get(frames.size() - 1).tick;

            if (!g.spawned && playTick >= firstTick) {
                spawn(g);
            }
            if (g.spawned && g.entity != null) {
                if (g.entity.isRemoved()) {
                    GHOSTS.remove(g.entity.getUUID());
                    g.finished = true;
                    continue;
                }
                if (playTick > lastTick) {
                    GHOSTS.remove(g.entity.getUUID());
                    g.entity.discard();
                    g.finished = true;
                    continue;
                }
                while (g.pointer + 1 < frames.size() && frames.get(g.pointer + 1).tick <= playTick) {
                    g.pointer++;
                }
                apply(g, frames.get(g.pointer));
                alive++;
            } else if (!g.spawned && playTick <= lastTick && problem == null) {
                alive++; // waiting for its turn
            } else if (!g.spawned) {
                g.finished = true; // could not be created
            }
        }
        shown = alive;
        playTick++;
        if (alive == 0) {
            placeBlocks(true); // the doubles are done: put what is left, so the end of the scene is complete
            stop();
        }
    }

    // ---------------------------------------------------------------- entities

    private void spawn(Ghost g) {
        try {
            String typeId = g.actor.player ? "minecraft:mannequin" : g.actor.type;
            Entity e = create(typeId);
            GlbExporter.Frame f = g.actor.frames.get(0);
            e.setPos(f.x + dx, f.y + dy, f.z + dz);
            e.setYRot(f.bodyYaw);
            e.setXRot(f.pitch);
            e.setNoGravity(true);
            e.setInvulnerable(true);
            e.setSilent(true);
            e.addTag(TAG);
            e.setCustomName(Component.literal(g.nick));
            e.setCustomNameVisible(g.actor.player);
            if (g.actor.player) {
                giveSkin(e, g.nick, g.skin);
            }
            if (!level.addFreshEntity(e)) {
                throw new IllegalStateException("мир не принял сущность");
            }
            g.entity = e;
            g.spawned = true;
            GHOSTS.add(e.getUUID());
        } catch (Throwable t) {
            if (problem == null) {
                problem = "не удалось создать " + (g.actor.player ? "двойника игрока" : g.actor.type) + ": " + describe(t);
            }
            g.finished = true;
        }
    }

    private Entity create(String typeId) throws Exception {
        EntityType<?> type = entityTypeById(typeId);
        if (type == null) {
            throw new IllegalStateException("неизвестный тип " + typeId);
        }
        for (Method m : type.getClass().getMethods()) {
            if (!m.getName().equals("create")) {
                continue;
            }
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 2 && p[0].isAssignableFrom(level.getClass()) && p[1].isEnum()) {
                Object reason = enumConstant(p[1], "COMMAND", "EVENT", "LOAD");
                Object r = m.invoke(type, level, reason);
                if (r instanceof Entity e) {
                    return e;
                }
            }
        }
        for (Method m : type.getClass().getMethods()) {
            if (m.getName().equals("create") && m.getParameterCount() == 1
                    && m.getParameterTypes()[0].isAssignableFrom(level.getClass())) {
                Object r = m.invoke(type, level);
                if (r instanceof Entity e) {
                    return e;
                }
            }
        }
        throw new IllegalStateException("у EntityType не найден метод create");
    }

    private static Object enumConstant(Class<?> type, String... names) {
        Object[] all = type.getEnumConstants();
        for (String n : names) {
            for (Object o : all) {
                if (o.toString().equals(n)) {
                    return o;
                }
            }
        }
        return all[0];
    }

    /**
     * A mannequin shows the skin of the profile it is given. If we know where the skin is (it was found on Ely.by or
     * at Mojang), the profile carries that address, so the right skin shows whatever account system the game uses.
     * Otherwise the profile is looked up by nickname, which only finds players of the game's own account system.
     */
    private void giveSkin(Entity mannequin, String nick, SkinFetcher.Result skin) {
        if (skin != null && skin.source == SkinFetcher.Source.FILE) {
            // A skin from a file has no address that a profile could carry, so the double keeps the default skin;
            // the file is used in the export. (No "problem" is set here: a problem stops doubles that are still waiting.)
            return;
        }
        try {
            Object profile = null;
            if (skin != null && skin.url != null) {
                try {
                    profile = profileWithSkinAddress(nick, skin.url, skin.model);
                } catch (Throwable t) {
                    if (problem == null) {
                        problem = "скин по ссылке не применился, ищу по нику: " + describe(t);
                    }
                }
            }
            if (profile == null) {
                profile = profileByName(nick);
            }
            for (Method m : mannequin.getClass().getMethods()) {
                if (m.getName().equals("setProfile") && m.getParameterCount() == 1
                        && m.getParameterTypes()[0].isAssignableFrom(profile.getClass())) {
                    m.invoke(mannequin, profile);
                    return;
                }
            }
            throw new IllegalStateException("у манекена нет setProfile");
        } catch (Throwable t) {
            if (problem == null) {
                problem = "скин не применён (двойник без скина): " + describe(t);
            }
        }
    }

    private static Class<?> profileClass() throws ClassNotFoundException {
        return Class.forName("net.minecraft.world.item.component.ResolvableProfile");
    }

    private static Object profileByName(String nick) throws Exception {
        for (Method m : profileClass().getMethods()) {
            if (m.getName().equals("createUnresolved") && m.getParameterCount() == 1
                    && m.getParameterTypes()[0] == String.class) {
                return m.invoke(null, nick);
            }
        }
        throw new IllegalStateException("нет ResolvableProfile.createUnresolved");
    }

    /** A finished profile whose "textures" property points to the skin file. */
    private static Object profileWithSkinAddress(String nick, String url, String model) throws Exception {
        String json = "{\"textures\":{\"SKIN\":{\"url\":\"" + url + "\""
                + ("slim".equals(model) ? ",\"metadata\":{\"model\":\"slim\"}" : "") + "}}}";
        String value = Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));

        Class<?> propertyClass = Class.forName("com.mojang.authlib.properties.Property");
        Object property = propertyClass.getConstructor(String.class, String.class).newInstance("textures", value);

        Class<?> mapClass = Class.forName("com.mojang.authlib.properties.PropertyMap");
        Object map = null;
        for (Constructor<?> c : mapClass.getConstructors()) {
            if (c.getParameterCount() == 1 && c.getParameterTypes()[0].getName().equals("com.google.common.collect.Multimap")) {
                Object multimap = Class.forName("com.google.common.collect.LinkedHashMultimap").getMethod("create").invoke(null);
                multimap.getClass().getMethod("put", Object.class, Object.class).invoke(multimap, "textures", property);
                map = c.newInstance(multimap);
                break;
            }
        }
        if (map == null) {
            map = mapClass.getConstructor().newInstance();
            putProperty(map, property);
        }

        UUID id = UUID.nameUUIDFromBytes(("ActorKit:" + nick).getBytes(StandardCharsets.UTF_8));
        Class<?> gameProfileClass = Class.forName("com.mojang.authlib.GameProfile");
        Object gameProfile = null;
        for (Constructor<?> c : gameProfileClass.getConstructors()) {
            Class<?>[] p = c.getParameterTypes();
            if (p.length == 3 && p[0] == UUID.class && p[1] == String.class && p[2].isAssignableFrom(mapClass)) {
                gameProfile = c.newInstance(id, nick, map);
                break;
            }
        }
        if (gameProfile == null) {
            gameProfile = gameProfileClass.getConstructor(UUID.class, String.class).newInstance(id, nick);
            for (Method m : gameProfileClass.getMethods()) {
                if (m.getParameterCount() == 0 && (m.getName().equals("getProperties") || m.getName().equals("properties"))) {
                    putProperty(m.invoke(gameProfile), property);
                    break;
                }
            }
        }

        Class<?> rp = profileClass();
        for (Method m : rp.getMethods()) {
            if (Modifier.isStatic(m.getModifiers()) && m.getName().equals("createResolved") && m.getParameterCount() == 1
                    && m.getParameterTypes()[0].isAssignableFrom(gameProfileClass)) {
                return m.invoke(null, gameProfile);
            }
        }
        for (Constructor<?> c : rp.getConstructors()) {
            if (c.getParameterCount() == 1 && c.getParameterTypes()[0].isAssignableFrom(gameProfileClass)) {
                return c.newInstance(gameProfile);
            }
        }
        throw new IllegalStateException("не нашёл, как создать готовый профиль");
    }

    private static void putProperty(Object propertyMap, Object property) throws Exception {
        for (Method m : propertyMap.getClass().getMethods()) {
            if (m.getName().equals("put") && m.getParameterCount() == 2) {
                m.invoke(propertyMap, "textures", property);
                return;
            }
        }
        throw new IllegalStateException("у PropertyMap нет put");
    }

    private void apply(Ghost g, GlbExporter.Frame f) {
        try {
            Entity e = g.entity;
            e.setPos(f.x + dx, f.y + dy, f.z + dz);
            e.setYRot(f.bodyYaw);
            e.setXRot(f.pitch);
            e.setDeltaMovement(0.0, 0.0, 0.0);
            if (e instanceof LivingEntity le) {
                le.yBodyRot = f.bodyYaw;
                le.yHeadRot = f.headYaw;
                try {
                    le.setPose(Pose.valueOf(f.pose));
                } catch (IllegalArgumentException ignored) {
                    // unknown pose name
                }
                le.setShiftKeyDown("CROUCHING".equals(f.pose));
                if (f.swing && !g.wasSwinging) {
                    le.swing(InteractionHand.MAIN_HAND);
                }
                g.wasSwinging = f.swing;
                if (!java.util.Objects.equals(g.heldItem, f.mainHand)) {
                    g.heldItem = f.mainHand;
                    setHeldItem(le, f.mainHand);
                }
            }
        } catch (Throwable t) {
            if (problem == null) {
                problem = "ошибка при проигрывании: " + describe(t);
            }
        }
    }

    private void setHeldItem(LivingEntity entity, String itemId) {
        try {
            ItemStack stack = ItemStack.EMPTY;
            if (itemId != null) {
                int colon = itemId.indexOf(':');
                Identifier id = Identifier.fromNamespaceAndPath(
                        colon < 0 ? "minecraft" : itemId.substring(0, colon), colon < 0 ? itemId : itemId.substring(colon + 1));
                Object registry = BuiltInRegistries.ITEM;
                for (Method m : registry.getClass().getMethods()) {
                    if ((m.getName().equals("getValue") || m.getName().equals("get")) && m.getParameterCount() == 1
                            && m.getParameterTypes()[0].isAssignableFrom(Identifier.class)) {
                        Object r = m.invoke(registry, id);
                        if (r instanceof Item item) {
                            stack = new ItemStack((ItemLike) item);
                            break;
                        }
                    }
                }
            }
            entity.setItemSlot(EquipmentSlot.MAINHAND, stack);
        } catch (Throwable t) {
            if (problem == null) {
                problem = "предмет в руке не поставлен: " + describe(t);
            }
        }
    }

    /** The tags of an entity; the accessor has had different names in different versions. */
    private static Set<String> tagsOf(Entity e) {
        for (Method m : e.getClass().getMethods()) {
            if (m.getParameterCount() == 0 && Set.class.isAssignableFrom(m.getReturnType())
                    && (m.getName().equals("getTags") || m.getName().equals("entityTags") || m.getName().equals("tags"))) {
                try {
                    Object r = m.invoke(e);
                    if (r instanceof Set<?> set) {
                        Set<String> out = new HashSet<>();
                        for (Object o : set) {
                            out.add(String.valueOf(o));
                        }
                        return out;
                    }
                } catch (Throwable ignored) {
                    // try the next method
                }
            }
        }
        return Set.of();
    }

    /** Looks an entity type up in the registry by id such as "minecraft:zombie"; null if there is none. */
    private static EntityType<?> entityTypeById(String id) throws Exception {
        int colon = id.indexOf(':');
        Identifier location = Identifier.fromNamespaceAndPath(
                colon < 0 ? "minecraft" : id.substring(0, colon), colon < 0 ? id : id.substring(colon + 1));
        Object registry = BuiltInRegistries.ENTITY_TYPE;
        for (Method m : registry.getClass().getMethods()) {
            if (m.getName().equals("getOptional") && m.getParameterCount() == 1
                    && m.getParameterTypes()[0].isAssignableFrom(Identifier.class)) {
                Object r = m.invoke(registry, location);
                if (r instanceof Optional<?> opt && opt.isPresent()) {
                    Object v = opt.get();
                    if (!(v instanceof EntityType<?>)) {
                        // a holder around the value
                        for (Method hm : v.getClass().getMethods()) {
                            if (hm.getName().equals("value") && hm.getParameterCount() == 0) {
                                v = hm.invoke(v);
                                break;
                            }
                        }
                    }
                    if (v instanceof EntityType<?> t) {
                        return t;
                    }
                }
            }
        }
        for (Method m : registry.getClass().getMethods()) {
            if (m.getName().equals("getValue") && m.getParameterCount() == 1
                    && m.getParameterTypes()[0].isAssignableFrom(Identifier.class)) {
                Object r = m.invoke(registry, location);
                if (r instanceof EntityType<?> t && location.equals(BuiltInRegistries.ENTITY_TYPE.getKey(t))) {
                    return t;
                }
            }
        }
        return null;
    }

    private static String describe(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) {
            c = c.getCause();
        }
        return c.getClass().getSimpleName() + (c.getMessage() == null ? "" : " " + c.getMessage());
    }
}
