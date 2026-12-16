package dev.actorkit;

import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;

import java.io.InputStream;
import java.util.Optional;

/** Reads a texture of a mob (for example "minecraft:textures/entity/creeper/creeper.png") from the game's resources. */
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
            Optional<Resource> resource = Minecraft.getInstance().getResourceManager().getResource(location);
            if (resource.isEmpty()) {
                return null;
            }
            try (InputStream in = resource.get().open()) {
                return in.readAllBytes();
            }
        } catch (Throwable t) {
            return null;
        }
    }
}
