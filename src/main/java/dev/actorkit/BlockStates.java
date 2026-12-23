package dev.actorkit;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import java.lang.reflect.Method;
import java.util.Optional;

/**
 * Turns a block state into text ("minecraft:oak_stairs[facing=north,half=bottom]") and back, so the blocks of a take
 * can be saved in the take's file and put into a world again.
 */
final class BlockStates {

    private BlockStates() {
    }

    /** The text for a block state, or null if it could not be made. */
    static String encode(BlockState state) {
        try {
            StringBuilder sb = new StringBuilder(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
            boolean first = true;
            for (Property<?> p : state.getProperties()) {
                sb.append(first ? '[' : ',');
                first = false;
                sb.append(p.getName()).append('=').append(valueName(state, p));
            }
            if (!first) {
                sb.append(']');
            }
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private static <T extends Comparable<T>> String valueName(BlockState state, Property<T> p) {
        return p.getName(state.getValue(p));
    }

    /** The block state for the text, or null if the block is unknown (for example a mod that is not installed). */
    static BlockState decode(String text) {
        try {
            int bracket = text.indexOf('[');
            Block block = blockById(bracket < 0 ? text : text.substring(0, bracket));
            if (block == null) {
                return null;
            }
            BlockState state = block.defaultBlockState();
            if (bracket >= 0 && text.endsWith("]")) {
                for (String pair : text.substring(bracket + 1, text.length() - 1).split(",")) {
                    int eq = pair.indexOf('=');
                    if (eq <= 0) {
                        continue;
                    }
                    Property<?> p = block.getStateDefinition().getProperty(pair.substring(0, eq));
                    if (p != null) {
                        state = withValue(state, p, pair.substring(eq + 1));
                    }
                }
            }
            return state;
        } catch (Throwable t) {
            return null;
        }
    }

    private static <T extends Comparable<T>> BlockState withValue(BlockState state, Property<T> p, String value) {
        Optional<T> v = p.getValue(value);
        return v.isPresent() ? state.setValue(p, v.get()) : state;
    }

    /** Looks the block up by its id. Goes through reflection like the entity lookup, because the registry's methods get renamed. */
    private static Block blockById(String id) throws Exception {
        int colon = id.indexOf(':');
        Identifier location = Identifier.fromNamespaceAndPath(
                colon < 0 ? "minecraft" : id.substring(0, colon), colon < 0 ? id : id.substring(colon + 1));
        Object registry = BuiltInRegistries.BLOCK;
        for (Method m : registry.getClass().getMethods()) {
            if (m.getName().equals("getOptional") && m.getParameterCount() == 1
                    && m.getParameterTypes()[0].isAssignableFrom(Identifier.class)) {
                Object r = m.invoke(registry, location);
                if (r instanceof Optional<?> opt && opt.isPresent()) {
                    Object v = opt.get();
                    if (!(v instanceof Block)) {
                        // a holder around the value
                        for (Method hm : v.getClass().getMethods()) {
                            if (hm.getName().equals("value") && hm.getParameterCount() == 0) {
                                v = hm.invoke(v);
                                break;
                            }
                        }
                    }
                    if (v instanceof Block b) {
                        return b;
                    }
                }
            }
        }
        for (Method m : registry.getClass().getMethods()) {
            if (m.getName().equals("getValue") && m.getParameterCount() == 1
                    && m.getParameterTypes()[0].isAssignableFrom(Identifier.class)) {
                Object r = m.invoke(registry, location);
                // the registry gives air for an unknown id, so check that the id really is the one asked for
                if (r instanceof Block b && location.equals(BuiltInRegistries.BLOCK.getKey(b))) {
                    return b;
                }
            }
        }
        return null;
    }
}
