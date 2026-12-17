package dev.actorkit;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Downloads a player skin (PNG) by nickname from Ely.by or from the official Mojang servers.
 * Downloaded skins are cached in a folder, so a skin that was found once also works offline.
 * Knows nothing about Minecraft classes.
 */
final class SkinFetcher {

    enum Source {
        AUTO("auto", "Авто"),
        ELY("ely", "Ely.by"),
        MOJANG("mojang", "Mojang"),
        NONE("none", "Без текстуры");

        final String command;
        final String label;

        Source(String command, String label) {
            this.command = command;
            this.label = label;
        }

        Source next() {
            Source[] all = values();
            return all[(ordinal() + 1) % all.length];
        }

        static Source byName(String name) {
            for (Source s : values()) {
                if (s.name().equalsIgnoreCase(name)) {
                    return s;
                }
            }
            return AUTO;
        }
    }

    private static final Pattern NICK = Pattern.compile("[A-Za-z0-9_.\\-]{1,32}");

    private SkinFetcher() {
    }

    /** Returns the skin as a 64x64-style PNG, or null if nothing was found. Never throws. */
    static byte[] fetch(Path cacheDir, Source source, String nick) {
        if (source == Source.NONE || nick == null || !NICK.matcher(nick).matches()) {
            return null;
        }
        List<Source> order = source == Source.AUTO ? List.of(Source.ELY, Source.MOJANG) : List.of(source);
        for (Source s : order) {
            byte[] png = fetchOne(cacheDir, s, nick);
            if (png != null) {
                return png;
            }
        }
        return null;
    }

    private static byte[] fetchOne(Path cacheDir, Source s, String nick) {
        Path cached = cacheDir.resolve(s.command + "_" + nick.toLowerCase(Locale.ROOT) + ".png");
        try {
            if (Files.isRegularFile(cached)) {
                byte[] c = Files.readAllBytes(cached);
                if (looksLikeSkin(c)) {
                    return c;
                }
            }
        } catch (IOException ignored) {
            // download again
        }

        byte[] png = null;
        try {
            if (s == Source.ELY) {
                png = get("https://skinsystem.ely.by/skins/" + nick + ".png");
            } else if (s == Source.MOJANG) {
                String url = mojangSkinUrl(nick);
                if (url != null) {
                    png = get(url);
                }
            }
        } catch (Exception e) {
            return null;
        }
        if (png == null || !looksLikeSkin(png)) {
            return null;
        }
        png = toModernLayout(png);
        try {
            Files.createDirectories(cacheDir);
            Files.write(cached, png);
        } catch (IOException ignored) {
            // caching is optional
        }
        return png;
    }

    private static String mojangSkinUrl(String nick) throws IOException {
        byte[] idJson = get("https://api.mojang.com/users/profiles/minecraft/" + nick);
        if (idJson == null) {
            return null;
        }
        String id = MiniJson.str(MiniJson.obj(MiniJson.parse(new String(idJson, java.nio.charset.StandardCharsets.UTF_8))).get("id"), null);
        if (id == null) {
            return null;
        }
        byte[] profile = get("https://sessionserver.mojang.com/session/minecraft/profile/" + id);
        return profile == null ? null : parseMojangSkinUrl(new String(profile, java.nio.charset.StandardCharsets.UTF_8));
    }

    /** Pulls the skin address out of the profile JSON that the Mojang session server returns. */
    static String parseMojangSkinUrl(String profileJson) {
        try {
            for (Object po : MiniJson.list(MiniJson.obj(MiniJson.parse(profileJson)).get("properties"))) {
                Map<String, Object> p = MiniJson.obj(po);
                if (!"textures".equals(MiniJson.str(p.get("name"), ""))) {
                    continue;
                }
                String decoded = new String(Base64.getDecoder().decode(MiniJson.str(p.get("value"), "")),
                        java.nio.charset.StandardCharsets.UTF_8);
                Map<String, Object> skin = MiniJson.obj(MiniJson.obj(MiniJson.obj(MiniJson.parse(decoded)).get("textures")).get("SKIN"));
                String url = MiniJson.str(skin.get("url"), null);
                if (url != null) {
                    return url.startsWith("http://") ? "https://" + url.substring(7) : url;
                }
            }
        } catch (RuntimeException e) {
            return null;
        }
        return null;
    }

    /** Plain HTTP GET with the tools every Java has. Returns the body, or null if the answer is not "200 OK". */
    private static byte[] get(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(10000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "ActorKit/0.5");
        try {
            if (c.getResponseCode() != 200) {
                return null;
            }
            try (InputStream in = c.getInputStream()) {
                return in.readAllBytes();
            }
        } finally {
            c.disconnect();
        }
    }

    // ---------------------------------------------------------------- PNG checks

    /** PNG signature and a size that fits a skin: 64 wide, 64 or 32 high (or a bigger multiple). */
    static boolean looksLikeSkin(byte[] b) {
        if (b == null || b.length < 33) {
            return false;
        }
        int[] sig = {0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        for (int i = 0; i < 8; i++) {
            if ((b[i] & 0xFF) != sig[i]) {
                return false;
            }
        }
        int w = readInt(b, 16);
        int h = readInt(b, 20);
        return w >= 64 && w % 64 == 0 && (h == w || h * 2 == w);
    }

    private static int readInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    // ---------------------------------------------------------------- old 64x32 skins

    /**
     * Old skins are 64x32 and have no separate left arm and leg. The game copies the right ones, mirrored,
     * to the lower half; LegacySkin does the same so the texture matches the model.
     * If the image tools are not available in this Java, the skin is returned unchanged.
     */
    static byte[] toModernLayout(byte[] png) {
        int w = readInt(png, 16);
        int h = readInt(png, 20);
        if (h * 2 != w) {
            return png;
        }
        try {
            return LegacySkin.convert(png, w);
        } catch (Throwable t) {
            return png;
        }
    }
}
