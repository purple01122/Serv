package dev.actorkit;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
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

    /** A found skin: the picture, where it can be downloaded from, and the arm model ("default" or "slim"). */
    static final class Result {
        final byte[] png;
        final String url;
        final String model;
        final Source source;

        Result(byte[] png, String url, String model, Source source) {
            this.png = png;
            this.url = url;
            this.model = model;
            this.source = source;
        }
    }

    private static final Pattern NICK = Pattern.compile("[A-Za-z0-9_.\\-]{1,32}");

    private SkinFetcher() {
    }

    // ---------------------------------------------------------------- public

    /** Returns the skin as a 64x64-style PNG, or null if nothing was found. Never throws. */
    static byte[] fetch(Path cacheDir, Source source, String nick) {
        Result r = fetchResult(cacheDir, source, nick);
        return r == null ? null : r.png;
    }

    /** Looks for the skin (downloading it if needed). Never throws. */
    static Result fetchResult(Path cacheDir, Source source, String nick) {
        for (Source s : order(source, nick)) {
            Result r = fetchOne(cacheDir, s, nick, true);
            if (r != null) {
                return r;
            }
        }
        return null;
    }

    /** Only looks in the cache, never uses the network. Fast, so it can be called on the game thread. */
    static Result cached(Path cacheDir, Source source, String nick) {
        for (Source s : order(source, nick)) {
            Result r = fetchOne(cacheDir, s, nick, false);
            if (r != null) {
                return r;
            }
        }
        return null;
    }

    private static List<Source> order(Source source, String nick) {
        if (source == Source.NONE || nick == null || !NICK.matcher(nick).matches()) {
            return List.of();
        }
        return source == Source.AUTO ? List.of(Source.ELY, Source.MOJANG) : List.of(source);
    }

    // ---------------------------------------------------------------- one source

    private static Result fetchOne(Path cacheDir, Source s, String nick, boolean allowNetwork) {
        String key = s.command + "_" + nick.toLowerCase(Locale.ROOT);
        Path pngFile = cacheDir.resolve(key + ".png");
        Path infoFile = cacheDir.resolve(key + ".txt");

        try {
            if (Files.isRegularFile(pngFile)) {
                byte[] c = Files.readAllBytes(pngFile);
                if (looksLikeSkin(c)) {
                    String url = s == Source.ELY ? elyUrl(nick) : null;
                    String model = "default";
                    if (Files.isRegularFile(infoFile)) {
                        List<String> lines = Files.readAllLines(infoFile, StandardCharsets.UTF_8);
                        if (!lines.isEmpty() && !lines.get(0).isBlank()) {
                            url = lines.get(0);
                        }
                        if (lines.size() > 1 && !lines.get(1).isBlank()) {
                            model = lines.get(1);
                        }
                    }
                    return new Result(c, url, model, s);
                }
            }
        } catch (IOException ignored) {
            // download again
        }
        if (!allowNetwork) {
            return null;
        }

        try {
            byte[] png;
            String url;
            String model = "default";
            if (s == Source.ELY) {
                url = elyUrl(nick);
                png = get(url);
                if (png != null) {
                    model = elyModel(nick);
                }
            } else if (s == Source.MOJANG) {
                String[] info = mojangSkinInfo(nick);
                if (info == null) {
                    return null;
                }
                url = info[0];
                model = info[1];
                png = get(url);
            } else {
                return null;
            }
            if (png == null || !looksLikeSkin(png)) {
                return null;
            }
            png = toModernLayout(png);
            try {
                Files.createDirectories(cacheDir);
                Files.write(pngFile, png);
                Files.writeString(infoFile, url + "\n" + model + "\n", StandardCharsets.UTF_8);
            } catch (IOException ignored) {
                // caching is optional
            }
            return new Result(png, url, model, s);
        } catch (Exception e) {
            return null;
        }
    }

    private static String elyUrl(String nick) {
        return "https://skinsystem.ely.by/skins/" + nick + ".png";
    }

    /** Ely.by tells in its "textures" answer whether the skin is the slim (thin arms) model. */
    private static String elyModel(String nick) {
        try {
            byte[] json = get("https://skinsystem.ely.by/textures/" + nick);
            if (json == null) {
                return "default";
            }
            Map<String, Object> root = MiniJson.obj(MiniJson.parse(new String(json, StandardCharsets.UTF_8)));
            Map<String, Object> meta = MiniJson.obj(MiniJson.obj(root.get("SKIN")).get("metadata"));
            return "slim".equals(MiniJson.str(meta.get("model"), "")) ? "slim" : "default";
        } catch (Exception e) {
            return "default";
        }
    }

    /** {skin address, model} from the official servers, or null. */
    private static String[] mojangSkinInfo(String nick) throws IOException {
        byte[] idJson = get("https://api.mojang.com/users/profiles/minecraft/" + nick);
        if (idJson == null) {
            return null;
        }
        String id = MiniJson.str(MiniJson.obj(MiniJson.parse(new String(idJson, StandardCharsets.UTF_8))).get("id"), null);
        if (id == null) {
            return null;
        }
        byte[] profile = get("https://sessionserver.mojang.com/session/minecraft/profile/" + id);
        return profile == null ? null : parseMojangSkin(new String(profile, StandardCharsets.UTF_8));
    }

    /** Pulls {skin address, model} out of the profile JSON that the Mojang session server returns. */
    static String[] parseMojangSkin(String profileJson) {
        try {
            for (Object po : MiniJson.list(MiniJson.obj(MiniJson.parse(profileJson)).get("properties"))) {
                Map<String, Object> p = MiniJson.obj(po);
                if (!"textures".equals(MiniJson.str(p.get("name"), ""))) {
                    continue;
                }
                String decoded = new String(Base64.getDecoder().decode(MiniJson.str(p.get("value"), "")),
                        StandardCharsets.UTF_8);
                Map<String, Object> skin = MiniJson.obj(MiniJson.obj(MiniJson.obj(MiniJson.parse(decoded)).get("textures")).get("SKIN"));
                String url = MiniJson.str(skin.get("url"), null);
                if (url != null) {
                    String model = "slim".equals(MiniJson.str(MiniJson.obj(skin.get("metadata")).get("model"), "")) ? "slim" : "default";
                    return new String[]{url.startsWith("http://") ? "https://" + url.substring(7) : url, model};
                }
            }
        } catch (RuntimeException e) {
            return null;
        }
        return null;
    }

    /** Only the address; kept for tests. */
    static String parseMojangSkinUrl(String profileJson) {
        String[] r = parseMojangSkin(profileJson);
        return r == null ? null : r[0];
    }

    /** Plain HTTP GET with the tools every Java has. Returns the body, or null if the answer is not "200 OK". */
    private static byte[] get(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(10000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "ActorKit/0.6");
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
