package dev.actorkit;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Advanced settings of one take (opened with the gear). The left half shows the selected player as a turning 3D model
 * with its skin, the right half has the list of all players of the take and their model and skin settings.
 */
public class TakeSettingsScreen extends Screen {

    private static final int ACCENT = 0xFFA855F7;
    private static final int LIST_ROWS = 4;
    private static final int PANEL_H = 210;

    private final ActorKit kit;
    private final Screen parent;
    private final String take;

    private List<String> players = null;
    private int selected = 0;
    private int page = 0;
    private ActorKit.PreviewData preview = null;
    private int frames = 0;
    private Button modelButton;
    private Button skinButton;
    private Button nickButton;
    private Button resetButton;

    public TakeSettingsScreen(ActorKit kit, Screen parent, String take) {
        super(Component.literal("Настройки записи"));
        this.kit = kit;
        this.parent = parent;
        this.take = take;
    }

    /** The same screen again with what it had (the list of players is not read from the file once more). */
    private TakeSettingsScreen(ActorKit kit, Screen parent, String take, List<String> players, int selected, int page) {
        this(kit, parent, take);
        this.players = players;
        this.selected = selected;
        this.page = page;
    }

    /** Draws the screen again from the start; the state is kept. */
    private void reopenSelf() {
        this.minecraft.gui.setScreen(new TakeSettingsScreen(kit, parent, take, players, selected, page));
    }

    private int panelW() {
        return Math.min(330, this.width - 8);
    }

    private int panelLeft() {
        return (this.width - panelW()) / 2;
    }

    private int panelTop() {
        return Math.max(4, (this.height - PANEL_H) / 2);
    }

    private String actor() {
        return players == null || players.isEmpty() ? null : players.get(Math.min(selected, players.size() - 1));
    }

    @Override
    protected void init() {
        if (players == null) {
            players = kit.takePlayers(take); // read once: the file can be big
        }
        selected = Math.min(selected, Math.max(0, players.size() - 1));
        page = Math.min(page, Math.max(0, (players.size() - 1) / LIST_ROWS));

        int left = panelLeft();
        int top = panelTop();
        int half = panelW() / 2;
        int rx = left + half + 2;
        int rw = panelW() - half - 10;

        // the list of players
        for (int i = 0; i < LIST_ROWS; i++) {
            int idx = page * LIST_ROWS + i;
            if (idx >= players.size()) {
                break;
            }
            final int pick = idx;
            String label = (idx == selected ? "> " : "") + fit(players.get(idx), rw - 14);
            this.addRenderableWidget(Button.builder(Component.literal(label), b -> {
                selected = pick;
                reopenSelf();
            }).bounds(rx, top + 36 + i * 18, rw, 16).build());
        }
        if (players.size() > LIST_ROWS) {
            int pages = (players.size() + LIST_ROWS - 1) / LIST_ROWS;
            this.addRenderableWidget(Button.builder(Component.literal("<"), b -> {
                page = (page + pages - 1) % pages;
                reopenSelf();
            }).bounds(rx + rw - 34, top + 21, 16, 12).build());
            this.addRenderableWidget(Button.builder(Component.literal(">"), b -> {
                page = (page + 1) % pages;
                reopenSelf();
            }).bounds(rx + rw - 16, top + 21, 16, 12).build());
        }

        modelButton = Button.builder(Component.empty(), b -> {
            if (actor() != null) {
                kit.cycleActorModel(take, actor());
                changed();
            }
        }).bounds(rx, top + 112, rw, 20).build();

        skinButton = Button.builder(Component.empty(), b -> {
            if (actor() != null) {
                kit.cycleActorSkin(take, actor());
                changed();
            }
        }).bounds(rx, top + 134, rw, 20).build();

        nickButton = Button.builder(Component.empty(), b -> {
            String who = actor();
            if (who == null) {
                return;
            }
            boolean file = kit.actorSkinFromFile(take, who);
            String current = kit.actorNick(take, who);
            this.minecraft.gui.setScreen(new TextPromptScreen(this,
                    file ? "Файл скина (из папки skins)" : "Ник для скина",
                    who, who.equals(current) ? "" : current, 60,
                    "/actorkit skin ely Ник",
                    text -> kit.setActorNick(take, who, text)));
        }).bounds(rx, top + 156, rw, 20).build();

        resetButton = Button.builder(Component.literal("Сбросить"), b -> {
            if (actor() != null) {
                kit.resetActor(take, actor());
                changed();
            }
        }).bounds(rx, top + 182, rw / 3 - 2, 20).build();

        Button done = Button.builder(Component.literal("Готово"), b -> this.onClose())
                .bounds(rx + rw - rw / 3 + 2, top + 182, rw / 3 - 2, 20).build();

        this.addRenderableWidget(Button.builder(Component.literal("Монтаж"),
                        b -> this.minecraft.gui.setScreen(new TakeEditorScreen(kit, this, take, actor())))
                .bounds(rx + rw / 3, top + 182, rw / 3, 20).build());

        this.addRenderableWidget(modelButton);
        this.addRenderableWidget(skinButton);
        this.addRenderableWidget(nickButton);
        this.addRenderableWidget(resetButton);
        this.addRenderableWidget(done);
        boolean any = actor() != null;
        modelButton.active = any;
        skinButton.active = any;
        nickButton.active = any;
        resetButton.active = any;
        refreshLabels();
        refreshPreview();
    }

    /** A setting was changed: new texts and a new picture. */
    private void changed() {
        refreshLabels();
        refreshPreview();
    }

    private void refreshLabels() {
        String who = actor();
        if (who == null) {
            return;
        }
        int rw = panelW() - panelW() / 2 - 10;
        modelButton.setMessage(Component.literal(fit("Модель: " + kit.actorModelLabel(take, who), rw - 8)));
        skinButton.setMessage(Component.literal(fit("Скин: " + kit.actorSkinLabel(take, who), rw - 8)));
        boolean file = kit.actorSkinFromFile(take, who);
        nickButton.setMessage(Component.literal(fit((file ? "Файл: " : "Ник: ") + kit.actorNick(take, who), rw - 8)));
    }

    private void refreshPreview() {
        String who = actor();
        preview = who == null ? null : kit.preview(take, who);
    }

    /** Cuts the text (with "..") so that it is at most maxWidth pixels wide. */
    private String fit(String text, int maxWidth) {
        if (this.font.width(text) <= maxWidth) {
            return text;
        }
        String cut = text;
        while (cut.length() > 1 && this.font.width(cut + "..") > maxWidth) {
            cut = cut.substring(0, cut.length() - 1);
        }
        return cut + "..";
    }

    @Override
    public void onClose() {
        this.minecraft.gui.setScreen(parent);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        super.extractRenderState(graphics, mouseX, mouseY, delta);

        int left = panelLeft();
        int top = panelTop();
        int pw = panelW();
        int half = pw / 2;
        int rx = left + half + 2;

        graphics.outline(left, top, pw, PANEL_H, ACCENT);
        drawCentered(graphics, fit("Настройки записи: " + kit.takeTitle(take), pw - 16), left + pw / 2, top + 6, 0xFFFFFFFF);
        graphics.fill(left + 8, top + 17, left + pw - 8, top + 18, ACCENT);

        String who = actor();
        graphics.text(this.font, who == null ? "В записи нет игроков" : fit("Игрок: " + who, half - 20),
                left + 8, top + 23, 0xFFCCCCCC, true);
        graphics.text(this.font, "Все игроки (" + players.size() + ")", rx, top + 23, 0xFFCCCCCC, true);

        // the picture of the model: the left half of the window
        int px = left + 8;
        int py = top + 34;
        int w = half - 14;
        int h = 136;
        graphics.fill(px, py, px + w, py + h, 0xFF1B1B1B);
        graphics.outline(px - 1, py - 1, w + 2, h + 2, 0xFF555555);
        if (preview != null) {
            frames++;
            String state = preview.status() == null ? "" : preview.status();
            if (frames % 40 == 0 && (state.contains("скачиваю") || state.contains("(пока)"))) {
                refreshPreview(); // the skin may have arrived
            }
            double yaw = (System.currentTimeMillis() % 9000L) / 9000.0 * 360.0;
            List<float[]> quads = preview.quads();
            String modelText = preview.modelText();
            if (preview.cpm() != null) {
                // a CPM model from the take: shown moving, one recorded tick after another (20 per second)
                int frame = (int) ((System.currentTimeMillis() / 50L) % preview.cpm().frames());
                quads = preview.cpm().quadsAt(frame);
                modelText = "CPM: кадр " + (frame + 1) + "/" + preview.cpm().frames() + ", кубов " + preview.cpm().cubes()
                        + ", движутся " + preview.cpm().moving();
            }
            drawModel(graphics, SkinPreview.render(preview.skin(), quads, yaw, 14, w, h), px, py, w, h);
            graphics.text(this.font, fit(preview.status() == null ? "" : preview.status(), w), px, py + h + 5, 0xFF888888, true);
            graphics.text(this.font, fit(modelText, w), px, py + h + 17, 0xFF888888, true);
        }
    }

    /** Draws the picture as filled rectangles: equal pixels next to each other and below each other become one. */
    static void drawModel(GuiGraphicsExtractor graphics, int[] img, int px, int py, int w, int h) {
        List<int[]> rects = new ArrayList<>();
        Map<Long, int[]> previous = new HashMap<>();
        for (int y = 0; y < h; y++) {
            Map<Long, int[]> current = new HashMap<>();
            int x = 0;
            while (x < w) {
                int c = img[y * w + x];
                if (c == 0) {
                    x++;
                    continue;
                }
                int x0 = x;
                while (x < w && img[y * w + x] == c) {
                    x++;
                }
                long key = ((long) x0 << 42) | ((long) x << 32) | (c & 0xFFFFFFFFL);
                int[] rect = previous.get(key);
                if (rect != null) {
                    rect[3] = y + 1;
                } else {
                    rect = new int[]{x0, x, y, y + 1, c};
                    rects.add(rect);
                }
                current.put(key, rect);
            }
            previous = current;
        }
        for (int[] r : rects) {
            graphics.fill(px + r[0], py + r[2], px + r[1], py + r[3], r[4]);
        }
    }

    private void drawCentered(GuiGraphicsExtractor graphics, String text, int cx, int y, int color) {
        graphics.text(this.font, text, cx - this.font.width(text) / 2, y, color, true);
    }

    public boolean isPauseScreen() {
        return false;
    }
}
