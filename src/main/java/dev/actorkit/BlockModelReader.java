package dev.actorkit;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Gets the real model faces of a block (with textures) from the game. The game's model classes change often,
 * so the model is found by looking at what the model manager offers instead of by fixed names.
 * If nothing works, quadsOf returns null and the caller uses simple boxes.
 */
final class BlockModelReader {

    private static final Map<BlockState, List<BakedQuadReader.ModelQuad>> CACHE = new HashMap<>();
    private static Method providerMethod;
    private static Method modelMethod;
    private static boolean failedBefore = false;
    private static String lastProblem = "";

    private BlockModelReader() {
    }

    static void clearCache() {
        CACHE.clear();
    }

    static String lastProblem() {
        return lastProblem;
    }

    /** All faces of the block's model, or null if the model could not be read. */
    static List<BakedQuadReader.ModelQuad> quadsOf(BlockState state) {
        if (CACHE.containsKey(state)) {
            return CACHE.get(state);
        }
        List<BakedQuadReader.ModelQuad> quads = null;
        try {
            Object model = modelOf(state);
            if (model != null) {
                quads = BakedQuadReader.quadsFromModel(model, RandomSource.create(42L), Direction.values());
                if (quads == null) {
                    lastProblem = "модель найдена, но грани не читаются (" + model.getClass().getName() + ")";
                }
            } else if (!failedBefore) {
                lastProblem = "не найден способ получить модель блока у ModelManager";
            }
        } catch (Throwable t) {
            lastProblem = "ошибка чтения модели: " + t;
        }
        if (quads == null) {
            failedBefore = true;
        }
        CACHE.put(state, quads);
        return quads;
    }

    /** Finds the model object of a block state: first the way that worked last time, then by trying what is on offer. */
    private static Object modelOf(BlockState state) throws ReflectiveOperationException {
        Object manager = Minecraft.class.getMethod("getModelManager").invoke(Minecraft.getInstance());
        if (providerMethod != null && modelMethod != null) {
            try {
                Object provider = providerMethod.invoke(manager);
                Object model = modelMethod.invoke(provider, state);
                if (model != null) {
                    return model;
                }
            } catch (Throwable ignored) {
                providerMethod = null;
                modelMethod = null;
            }
        }
        for (Method pm : manager.getClass().getMethods()) {
            if (pm.getParameterCount() != 0 || pm.getReturnType().isPrimitive() || pm.getReturnType() == void.class) {
                continue;
            }
            Object provider;
            try {
                provider = pm.invoke(manager);
            } catch (Throwable t) {
                continue;
            }
            if (provider == null) {
                continue;
            }
            for (Method gm : provider.getClass().getMethods()) {
                if (gm.getParameterCount() != 1 || !gm.getParameterTypes()[0].isAssignableFrom(BlockState.class)) {
                    continue;
                }
                String n = gm.getName();
                if (!n.equals("get") && !n.equals("getBlockModel") && !n.equals("getBlockStateModel")) {
                    continue;
                }
                try {
                    Object model = gm.invoke(provider, state);
                    if (model != null && hasMethod(model.getClass(), "collectParts")) {
                        providerMethod = pm;
                        modelMethod = gm;
                        return model;
                    }
                } catch (Throwable ignored) {
                    // try the next one
                }
            }
        }
        return null;
    }

    private static boolean hasMethod(Class<?> c, String name) {
        for (Method m : c.getMethods()) {
            if (m.getName().equals(name)) {
                return true;
            }
        }
        return false;
    }

    /** The biome tint of a block (for example grass green) as 0xRRGGBB. Falls back to a grass green. */
    static int tint(BlockState state, Level level, BlockPos pos, int tintIndex) {
        try {
            Object colors = Minecraft.class.getMethod("getBlockColors").invoke(Minecraft.getInstance());
            for (Method m : colors.getClass().getMethods()) {
                if (m.getName().equals("getColor") && m.getParameterCount() == 4) {
                    Object r = m.invoke(colors, state, level, pos, tintIndex);
                    if (r instanceof Integer c && c != -1) {
                        return c & 0xFFFFFF;
                    }
                }
            }
        } catch (Throwable ignored) {
            // use the fallback
        }
        return 0x7FB238;
    }
}
