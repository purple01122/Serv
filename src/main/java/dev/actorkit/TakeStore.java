package dev.actorkit;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** The folder with saved takes, plus a small settings file (which takes go into the scene, which skin). */
final class TakeStore {

    static final class Settings {
        boolean included = true;
        /** The main take: its blocks (and block changes) go into the scene. */
        boolean main = false;
        SkinFetcher.Source skin = SkinFetcher.Source.AUTO;
        String nick = "";
        /** The name the player gave to the take; empty = show the date. */
        String name = "";
        /** Arms of the players of this take, unless a player has an own setting. */
        Model model = Model.AUTO;
        /** The model file (name without .geo.json) when model is CUSTOM. */
        String modelFile = "";
        /** Mini editor: speed of the export. */
        float speed = 1F;
        /** Mini editor: freeze frames as {moment in seconds, extra seconds}. */
        final List<float[]> holds = new ArrayList<>();
        /** Mini editor: speed waves as {start second, end second, speed}. */
        final List<float[]> waves = new ArrayList<>();
        /** Own skin and model of single players of the take (the key is the name of the actor). */
        final Map<String, ActorSettings> actors = new LinkedHashMap<>();
    }

    /** The model of the player: the usual one with wide or slim arms, or one from a file in the models folder. */
    enum Model {
        AUTO("Авто"), WIDE("Обычная"), SLIM("Тонкие руки"), CUSTOM("Своя");

        final String label;

        Model(String label) {
            this.label = label;
        }

        /** Auto, wide, slim, and round again (a model from a file is chosen by its name, not by cycling here). */
        Model next() {
            return this == AUTO ? WIDE : (this == WIDE ? SLIM : AUTO);
        }

        static Model byName(String name) {
            for (Model m : values()) {
                if (m.name().equalsIgnoreCase(name)) {
                    return m;
                }
            }
            return AUTO;
        }
    }

    /** Settings of one player in a take. A field that is null is taken from the take. */
    static final class ActorSettings {
        SkinFetcher.Source skin = null;
        String nick = null;
        Model model = null;
        /** The model file when model is CUSTOM. */
        String modelFile = null;

        boolean isEmpty() {
            return skin == null && nick == null && model == null;
        }
    }

    /** Options from the settings menu. Both are off until the player turns them on. */
    static final class Options {
        /** While a take is played, put the blocks of the main take into the (creative) world. */
        boolean placeBlocks = false;
        /** A new recording lasts exactly as long as the main take, and the main take plays along. */
        boolean matchMainTime = false;
        /** Exported textures are made bigger without smoothing, so a viewer that smooths them has nothing to blur. */
        boolean sharpTextures = false;
        /** While recording, also write the turn of the whole body (lying when swimming or crawling, gliding, sleeping). On by default. */
        boolean recordPoses = true;
        /** Use the CPM model of a player (shape, texture) instead of the ordinary skin model, if the player has one. */
        boolean useCpm = true;
        /** With a CPM model: also record its poses, gestures and animations. */
        boolean recordAnimations = true;
        /** With a CPM model: let the ordinary movements of the body (walking swing, head turn...) add to CPM's animations. */
        boolean cpmVanillaMotion = true;
    }

    private static final int MAX_NAME_LENGTH = 40;
    private static final Pattern TOTAL_TICKS = Pattern.compile("\"totalTicks\"\\s*:\\s*(\\d+)");

    final Options options = new Options();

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

    /** The file with the blocks of a take ("take_x.json" -> "take_x.world"). */
    Path worldPath(String name) {
        return dir.resolve(name.replaceAll("\\.json$", ".world"));
    }

    boolean hasWorld(String name) {
        return Files.isRegularFile(worldPath(name));
    }

    /** Name of the main take, or null. */
    String mainName() {
        for (Map.Entry<String, Settings> e : settings.entrySet()) {
            if (e.getValue().main && Files.isRegularFile(path(e.getKey()))) {
                return e.getKey();
            }
        }
        return null;
    }

    /** Makes this take the main one (only one at a time); calling it again for the same take clears it. */
    void toggleMain(String name) {
        boolean wasMain = get(name).main;
        for (Settings s : settings.values()) {
            s.main = false;
        }
        get(name).main = !wasMain;
        saveSettings();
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
            Files.deleteIfExists(worldPath(name));
        } catch (IOException e) {
            return false;
        }
        settings.remove(name);
        saveSettings();
        return true;
    }

    // ---------------------------------------------------------------- skin and model of single players

    SkinFetcher.Source skinFor(String take, String actor) {
        ActorSettings a = get(take).actors.get(actor);
        return a != null && a.skin != null ? a.skin : get(take).skin;
    }

    /** The nickname (or file name) for the skin of a player; the name of the actor if none is set. */
    String nickFor(String take, String actor) {
        ActorSettings a = get(take).actors.get(actor);
        String nick = a != null && a.nick != null ? a.nick : get(take).nick;
        return nick == null || nick.isBlank() ? actor : nick;
    }

    /** The model file (name) of a player; only meaningful when modelFor(...) is CUSTOM. */
    String modelFileFor(String take, String actor) {
        ActorSettings a = get(take).actors.get(actor);
        String file = a != null && a.model != null ? a.modelFile : get(take).modelFile;
        return file == null ? "" : file;
    }

    /** The folder of the player models (.geo.json). */
    Path modelsDir() {
        return dir.resolve("models");
    }

    Model modelFor(String take, String actor) {
        ActorSettings a = get(take).actors.get(actor);
        return a != null && a.model != null ? a.model : get(take).model;
    }

    /** The own settings of a player, made if they are not there yet. Call saveSettings() after changing them. */
    ActorSettings actorSettings(String take, String actor) {
        return get(take).actors.computeIfAbsent(actor, k -> new ActorSettings());
    }

    /** Back to the settings of the take for this player. */
    void resetActor(String take, String actor) {
        get(take).actors.remove(actor);
        saveSettings();
    }

    /** The name of the take for lists: what the player typed, or the date if there is no name. */
    String displayName(String name) {
        String n = get(name).name;
        return n == null || n.isBlank() ? shortName(name) : n;
    }

    /** Gives the take a name; empty text removes it. Returns the name that was kept. */
    String rename(String name, String text) {
        String clean = text == null ? "" : text.replaceAll("\\p{Cntrl}", " ").trim();
        if (clean.length() > MAX_NAME_LENGTH) {
            clean = clean.substring(0, MAX_NAME_LENGTH).trim();
        }
        get(name).name = clean;
        saveSettings();
        return clean;
    }

    /**
     * Length of the take in game ticks (20 per second), 0 if it cannot be read. The number is written near the
     * start of the file, so only the first bytes are read.
     */
    long ticksOf(String name) {
        try (InputStream in = Files.newInputStream(path(name))) {
            Matcher m = TOTAL_TICKS.matcher(new String(in.readNBytes(2048), StandardCharsets.UTF_8));
            if (m.find()) {
                return Long.parseLong(m.group(1));
            }
        } catch (IOException | RuntimeException ignored) {
            // no length known
        }
        return 0;
    }

    /** 240 ticks -> "0:12", 2400 ticks -> "2:00". */
    static String durationText(long ticks) {
        long sec = Math.round(ticks / 20.0);
        return (sec / 60) + ":" + String.format("%02d", sec % 60);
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
                s.main = MiniJson.bool(o.get("main"), false);
                s.skin = SkinFetcher.Source.byName(MiniJson.str(o.get("skin"), "AUTO"));
                s.nick = MiniJson.str(o.get("nick"), "");
                s.name = MiniJson.str(o.get("name"), "");
                s.model = Model.byName(MiniJson.str(o.get("model"), "AUTO"));
                s.modelFile = MiniJson.str(o.get("modelFile"), "");
                try {
                    s.speed = Float.parseFloat(MiniJson.str(o.get("speed"), "1"));
                    for (String part : MiniJson.str(o.get("holds"), "").split(";")) {
                        String[] h = part.split(":");
                        if (h.length == 2) {
                            s.holds.add(new float[]{Float.parseFloat(h[0]), Float.parseFloat(h[1])});
                        }
                    }
                    for (String part : MiniJson.str(o.get("waves"), "").split(";")) {
                        String[] w = part.split(":");
                        if (w.length == 3) {
                            s.waves.add(new float[]{Float.parseFloat(w[0]), Float.parseFloat(w[1]),
                                    Float.parseFloat(w[2])});
                        }
                    }
                } catch (NumberFormatException ignored) {
                    // damaged edits: the take plays as recorded
                }
                for (Map.Entry<String, Object> ae : MiniJson.obj(o.get("actors")).entrySet()) {
                    Map<String, Object> ao = MiniJson.obj(ae.getValue());
                    ActorSettings as = new ActorSettings();
                    if (ao.get("skin") != null) {
                        as.skin = SkinFetcher.Source.byName(MiniJson.str(ao.get("skin"), "AUTO"));
                    }
                    if (ao.get("nick") != null) {
                        as.nick = MiniJson.str(ao.get("nick"), "");
                    }
                    if (ao.get("model") != null) {
                        as.model = Model.byName(MiniJson.str(ao.get("model"), "AUTO"));
                        as.modelFile = MiniJson.str(ao.get("modelFile"), "");
                    }
                    if (!as.isEmpty()) {
                        s.actors.put(ae.getKey(), as);
                    }
                }
                settings.put(e.getKey(), s);
            }
            Map<String, Object> opt = MiniJson.obj(root.get("options"));
            options.placeBlocks = MiniJson.bool(opt.get("placeBlocks"), false);
            options.matchMainTime = MiniJson.bool(opt.get("matchMainTime"), false);
            options.sharpTextures = MiniJson.bool(opt.get("sharpTextures2"), false);
            options.recordPoses = MiniJson.bool(opt.get("recordPoses"), true);
            options.useCpm = MiniJson.bool(opt.get("useCpm"), true);
            options.recordAnimations = MiniJson.bool(opt.get("recordAnimations"), true);
            options.cpmVanillaMotion = MiniJson.bool(opt.get("cpmVanillaMotion"), true);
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
                o.put("main", e.getValue().main);
                o.put("skin", e.getValue().skin.name());
                o.put("nick", e.getValue().nick);
                o.put("name", e.getValue().name);
                o.put("model", e.getValue().model.name());
                o.put("modelFile", e.getValue().modelFile);
                o.put("speed", String.valueOf(e.getValue().speed));
                StringBuilder holds = new StringBuilder();
                for (float[] h : e.getValue().holds) {
                    holds.append(h[0]).append(':').append(h[1]).append(';');
                }
                o.put("holds", holds.toString());
                StringBuilder waves = new StringBuilder();
                for (float[] w : e.getValue().waves) {
                    waves.append(w[0]).append(':').append(w[1]).append(':').append(w[2]).append(';');
                }
                o.put("waves", waves.toString());
                Map<String, Object> actorMap = new LinkedHashMap<>();
                for (Map.Entry<String, ActorSettings> ae : e.getValue().actors.entrySet()) {
                    Map<String, Object> ao = new LinkedHashMap<>();
                    ActorSettings as = ae.getValue();
                    if (as.skin != null) {
                        ao.put("skin", as.skin.name());
                    }
                    if (as.nick != null) {
                        ao.put("nick", as.nick);
                    }
                    if (as.model != null) {
                        ao.put("model", as.model.name());
                        ao.put("modelFile", as.modelFile == null ? "" : as.modelFile);
                    }
                    if (!ao.isEmpty()) {
                        actorMap.put(ae.getKey(), ao);
                    }
                }
                o.put("actors", actorMap);
                takes.put(e.getKey(), o);
            }
            Map<String, Object> opt = new LinkedHashMap<>();
            opt.put("placeBlocks", options.placeBlocks);
            opt.put("matchMainTime", options.matchMainTime);
            opt.put("sharpTextures2", options.sharpTextures);
            opt.put("recordPoses", options.recordPoses);
            opt.put("useCpm", options.useCpm);
            opt.put("recordAnimations", options.recordAnimations);
            opt.put("cpmVanillaMotion", options.cpmVanillaMotion);
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("takes", takes);
            root.put("options", opt);
            Files.writeString(settingsFile, MiniJson.stringify(root), StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // settings are a convenience, not critical
        }
    }
}
