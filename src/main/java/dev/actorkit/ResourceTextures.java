package dev.actorkit;

import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.Optional;

/**
 * Reads a texture from the game's resources (for example "minecraft:textures/entity/creeper/creeper.png"
 * or a block texture). The resource classes are used by name, so a rename in the game does not break the build.
 */
final class ResourceTextures {

    private ResourceTextures() {
    }

    /** Returns the PNG bytes, or null if the texture is not found. Never throws. */
    static byte[] load(String id) {
        try {
            int colon = id.indexOf(':');
            String namespace = colon < 0 ? "minecraft" : id.substring(0, colon);
            String path = colon < 0 ? id : id.substring(colon + 1);
            Identifier location = Identifier.fromNamespaceAndPath(namespace, path);

            Object manager = Minecraft.class.getMethod("getResourceManager").invoke(Minecraft.getInstance());
            for (Method m : manager.getClass().getMethods()) {
                if (!m.getName().equals("getResource") || m.getParameterCount() != 1
                        || !m.getParameterTypes()[0].isAssignableFrom(Identifier.class)) {
                    continue;
                }
                m.setAccessible(true);
                Object result = m.invoke(manager, location);
                if (!(result instanceof Optional<?> optional) || optional.isEmpty()) {
                    continue;
                }
                Object resource = optional.get();
                Method open = resource.getClass().getMethod("open");
                open.setAccessible(true);
                try (InputStream in = (InputStream) open.invoke(resource)) {
                    return in.readAllBytes();
                }
            }
        } catch (Throwable t) {
            // not found
        }
        return null;
    }
}
