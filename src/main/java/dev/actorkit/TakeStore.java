package dev.actorkit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** The folder with saved takes, plus a small settings file (which takes go into the scene, which skin). */
final class TakeStore {

    static final class Settings {
        boolean included = true;
        SkinFetcher.Source skin = SkinFetcher.Source.AUTO;
        String nick = "";
    }

    private final Path dir;
    private final Path settingsFile;
    private final Map<String, Settings> settings = new LinkedHashMap<>();

    TakeStore(Path dir) {
        this.dir = dir;
        this.settingsFile = dir.resolve("settings.json");
        loadSettings();
    }

    Path dir() {
        return dir;
    }

    Path skinCache() {
        return dir.resolve("skins");
    }

    Path path(String name) {
        return dir.resolve(name);
    }

    /** File names of saved takes, newest first. */
    List<String> list() {
        List<String> names = new ArrayList<>();
        if (Files.isDirectory(dir)) {
            try (Stream<Path> s = Files.list(dir)) {
                s.map(p -> p.getFileName().toString())
                        .filter(n -> n.startsWith("take_") && n.endsWith(".json"))
                        .forEach(names::add);
            } catch (IOException ignored) {
                // return what we have
            }
        }
        names.sort(Collections.reverseOrder());
        return names;
    }

    long sizeKb(String name) {
        try {
            return Math.max(1, Files.size(path(name)) / 1024);
        } catch (IOException e) {
            return 0;
        }
    }

    Settings get(String name) {
        return settings.computeIfAbsent(name, k -> new Settings());
    }

    /** Deletes the take (and the .glb made from it). */
    boolean delete(String name) {
        try {
            Files.deleteIfExists(path(name));
            Files.deleteIfExists(path(name.replaceAll("\\.json$", ".glb")));
        } catch (IOException e) {
            return false;
        }
        settings.remove(name);
        saveSettings();
        return true;
    }

    /** "take_20261213_150911.json" -> "12-13 15:09:11". */
    static String shortName(String name) {
        String core = name.replaceAll("^take_", "").replaceAll("\\.json$", "");
        if (core.matches("\\d{8}_\\d{6}")) {
            return core.substring(4, 6) + "-" + core.substring(6, 8) + " "
                    + core.substring(9, 11) + ":" + core.substring(11, 13) + ":" + core.substring(13, 15);
        }
        return core;
    }

    // ---------------------------------------------------------------- settings file

    private void loadSettings() {
        try {
            if (!Files.isRegularFile(settingsFile)) {
                return;
            }
            Map<String, Object> root = MiniJson.obj(MiniJson.parse(Files.readString(settingsFile, StandardCharsets.UTF_8)));
            for (Map.Entry<String, Object> e : MiniJson.obj(root.get("takes")).entrySet()) {
                Map<String, Object> o = MiniJson.obj(e.getValue());
                Settings s = new Settings();
                s.included = MiniJson.bool(o.get("included"), true);
                s.skin = SkinFetcher.Source.byName(MiniJson.str(o.get("skin"), "AUTO"));
                s.nick = MiniJson.str(o.get("nick"), "");
                settings.put(e.getKey(), s);
            }
        } catch (Exception ignored) {
            // a broken settings file is simply ignored
        }
    }

    void saveSettings() {
        try {
            Files.createDirectories(dir);
            Map<String, Object> takes = new LinkedHashMap<>();
            for (Map.Entry<String, Settings> e : settings.entrySet()) {
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("included", e.getValue().included);
                o.put("skin", e.getValue().skin.name());
                o.put("nick", e.getValue().nick);
                takes.put(e.getKey(), o);
            }
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("takes", takes);
            Files.writeString(settingsFile, MiniJson.stringify(root), StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // settings are a convenience, not critical
        }
    }
}
