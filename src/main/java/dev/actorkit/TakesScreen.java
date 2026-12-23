package dev.actorkit;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.List;

/**
 * List of saved takes. For every take: put it into the scene or not, make it the main one (it holds the blocks),
 * replace it with a new recording, delete it. Below: skin, playback in the world.
 */
public class TakesScreen extends Screen {

    private static final int PANEL_W = 276;
    private static final int PANEL_H = 230;
    private static final int ROWS = 3;
    private static final int ACCENT = 0xFFA855F7;

    private final ActorKit kit;
    private final Screen parent;
    private final String pendingDelete;
    private int page;
    private List<String> names;
    /** Top-left corners of the gear buttons of the visible rows. */
    private final List<int[]> gears = new java.util.ArrayList<>();

    public TakesScreen(ActorKit kit, Screen parent, int page, String pendingDelete) {
        super(Component.literal("Записи"));
        this.kit = kit;
        this.parent = parent;
        this.page = page;
        this.pendingDelete = pendingDelete;
    }

    private int panelLeft() {
        return (this.width - PANEL_W) / 2;
    }

    private int panelTop() {
        return Math.max(4, (this.height - PANEL_H) / 2);
    }

    private int pageCount() {
        return Math.max(1, (names.size() + ROWS - 1) / ROWS);
    }

    /** Every change opens a fresh copy of this screen, which keeps the code simple. */
    private void reopen(int newPage, String newPendingDelete) {
        this.minecraft.gui.setScreen(new TakesScreen(kit, parent, newPage, newPendingDelete));
    }

    @Override
    protected void init() {
        names = kit.takeNames();
        gears.clear();
        page = Math.min(Math.max(page, 0), pageCount() - 1);
        if (!names.isEmpty() && (kit.getSelectedTake() == null || !names.contains(kit.getSelectedTake()))) {
            kit.setSelectedTake(names.get(0));
        }

        int x0 = panelLeft() + 8;
        int top = panelTop();

        for (int r = 0; r < ROWS; r++) {
            int idx = page * ROWS + r;
            if (idx >= names.size()) {
                break;
            }
            final String name = names.get(idx);
            int y = top + 36 + r * 22;

            this.addRenderableWidget(Button.builder(Component.literal(rowLabel(name)), b -> {
                kit.setSelectedTake(name);
                kit.toggleIncluded(name);
                reopen(page, null);
            }).bounds(x0, y, 96, 20).build());

            // the gear opens the advanced settings of this one take
            this.addRenderableWidget(Button.builder(Component.empty(), b -> {
                kit.setSelectedTake(name);
                this.minecraft.gui.setScreen(new TakeSettingsScreen(kit, this, name));
            }).bounds(x0 + 100, y, 20, 20).build());
            gears.add(new int[]{x0 + 100, y});

            this.addRenderableWidget(Button.builder(Component.literal(kit.isMain(name) ? "[Гл]" : "Гл"), b -> {
                kit.setSelectedTake(name);
                kit.toggleMain(name);
                reopen(page, null);
            }).bounds(x0 + 124, y, 30, 20).build());

            String overwriteLabel = name.equals(kit.getOverwriteTarget()) ? "Отмена" : "Перезап.";
            this.addRenderableWidget(Button.builder(Component.literal(overwriteLabel), b -> {
                kit.setSelectedTake(name);
                kit.toggleOverwrite(name);
                reopen(page, null);
            }).bounds(x0 + 158, y, 50, 20).build());

            String deleteLabel = name.equals(pendingDelete) ? "Точно?" : "Удалить";
            this.addRenderableWidget(Button.builder(Component.literal(deleteLabel), b -> {
                if (name.equals(pendingDelete)) {
                    kit.deleteTake(name);
                    reopen(page, null);
                } else {
                    kit.setSelectedTake(name);
                    reopen(page, name);
                }
            }).bounds(x0 + 212, y, 48, 20).build());
        }

        String selected = kit.getSelectedTake();

        // skin and "play while recording"
        Button skinButton = Button.builder(
                Component.literal(selected == null ? "Скин: —" : "Скин: " + kit.getSkinLabel(selected)),
                b -> {
                    if (selected != null) {
                        kit.cycleSkin(selected);
                        reopen(page, null);
                    }
                }).bounds(x0, top + 104, 128, 20).build();
        skinButton.active = selected != null;
        this.addRenderableWidget(skinButton);

        this.addRenderableWidget(Button.builder(
                Component.literal("Фон при записи: " + (kit.isBackgroundOn() ? "да" : "нет")), b -> {
                    kit.toggleBackground();
                    reopen(page, null);
                }).bounds(x0 + 132, top + 104, 128, 20).build());

        // playback in the world
        Button play = Button.builder(Component.literal("Играть"), b -> {
            kit.playSelected();
            reopen(page, null);
        }).bounds(x0, top + 128, 84, 20).build();
        play.active = selected != null;
        this.addRenderableWidget(play);

        Button playAll = Button.builder(Component.literal("Играть все"), b -> {
            kit.playScene();
            reopen(page, null);
        }).bounds(x0 + 88, top + 128, 84, 20).build();
        playAll.active = kit.includedCount() > 0;
        this.addRenderableWidget(playAll);

        this.addRenderableWidget(Button.builder(Component.literal("Стоп"), b -> {
            kit.stopPlayback();
            reopen(page, null);
        }).bounds(x0 + 176, top + 128, 84, 20).build());

        // name of the selected take, and the settings
        Button rename = Button.builder(Component.literal("Назвать запись"), b -> {
            if (selected != null) {
                this.minecraft.gui.setScreen(new TextPromptScreen(this, "Название записи",
                        TakeStore.shortName(selected), kit.getTakeName(selected), 40, "/actorkit name Название",
                        text -> kit.setTakeName(selected, text)));
            }
        }).bounds(x0, top + 176, 128, 20).build();
        rename.active = selected != null;
        this.addRenderableWidget(rename);

        this.addRenderableWidget(Button.builder(Component.literal("Настройки"), b ->
                this.minecraft.gui.setScreen(new SettingsScreen(kit, this))
        ).bounds(x0 + 132, top + 176, 128, 20).build());

        // navigation and where to play
        Button prev = Button.builder(Component.literal("<"), b -> reopen(page - 1, null))
                .bounds(x0, top + 152, 32, 20).build();
        prev.active = page > 0;
        Button next = Button.builder(Component.literal(">"), b -> reopen(page + 1, null))
                .bounds(x0 + 36, top + 152, 32, 20).build();
        next.active = page < pageCount() - 1;
        this.addRenderableWidget(prev);
        this.addRenderableWidget(next);

        this.addRenderableWidget(Button.builder(
                Component.literal(kit.isPlayAtPlayer() ? "Где: у меня" : "Где: на месте"), b -> {
                    kit.togglePlayAtPlayer();
                    reopen(page, null);
                }).bounds(x0 + 72, top + 152, 108, 20).build());

        this.addRenderableWidget(Button.builder(Component.literal("Назад"), b -> this.onClose())
                .bounds(x0 + 184, top + 152, 76, 20).build());
    }

    /** "[+] Name 0:12": the name is cut (with "..") so that everything fits the button. */
    private String rowLabel(String name) {
        String prefix = kit.isIncluded(name) ? "[+] " : "[ ] ";
        String duration = kit.takeDuration(name);
        String suffix = duration.isEmpty() ? "" : " " + duration;
        String title = kit.takeTitle(name);
        int maxWidth = 88;
        String shown = title;
        while (shown.length() > 1
                && this.font.width(prefix + shown + (shown.length() < title.length() ? ".." : "") + suffix) > maxWidth) {
            shown = shown.substring(0, shown.length() - 1);
        }
        return prefix + shown + (shown.length() < title.length() ? ".." : "") + suffix;
    }

    @Override
    public void onClose() {
        this.minecraft.gui.setScreen(parent);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        super.extractRenderState(graphics, mouseX, mouseY, delta);
        for (int[] g : gears) {
            boolean hover = mouseX >= g[0] && mouseX < g[0] + 20 && mouseY >= g[1] && mouseY < g[1] + 20;
            GearIcon.draw(graphics, g[0], g[1], 20, 20, hover ? 0xFFFFFF55 : 0xFFFFFFFF);
        }

        int left = panelLeft();
        int top = panelTop();
        int cx = this.width / 2;
        int x0 = left + 8;

        graphics.outline(left, top, PANEL_W, PANEL_H, ACCENT);
        drawCentered(graphics, "Записи", cx, top + 7, 0xFFFFFFFF);
        graphics.fill(left + 12, top + 18, left + PANEL_W - 12, top + 19, ACCENT);

        if (kit.isPlaying()) {
            drawCentered(graphics, "Проигрывание идёт, существ: " + kit.playingCount(), cx, top + 24, 0xFF55FF55);
        } else {
            drawCentered(graphics, "Записей: " + names.size() + "  ·  в сцене: " + kit.includedCount()
                    + "  ·  стр. " + (page + 1) + "/" + pageCount(), cx, top + 24, 0xFFAAAAAA);
        }
        if (names.isEmpty()) {
            drawCentered(graphics, "Пока нет записей", cx, top + 60, 0xFF888888);
        }

        // Frame around the selected row
        String selected = kit.getSelectedTake();
        for (int r = 0; r < ROWS; r++) {
            int idx = page * ROWS + r;
            if (idx < names.size() && names.get(idx).equals(selected)) {
                graphics.outline(x0 - 2, top + 36 + r * 22 - 2, 264, 24, ACCENT);
            }
        }

        // Info about the selected take
        if (selected != null) {
            String nick = kit.getSkinNick(selected);
            boolean fromFile = kit.isSkinFromFile(selected);
            drawCentered(graphics, (fromFile ? "Файл скина: " : "Ник скина: ") + (nick.isEmpty() ? "имя актёра" : nick)
                    + "  ·  блоки: " + (kit.hasWorld(selected) ? "есть" : "нет")
                    + (kit.isMain(selected) ? "  ·  главная" : ""), cx, top + 202, 0xFFCCCCCC);
            drawCentered(graphics, fromFile ? "Сменить файл: /actorkit skin file имя" : "Сменить ник: /actorkit skin ely ник",
                    cx, top + 214, 0xFF888888);
        }
    }

    private void drawCentered(GuiGraphicsExtractor graphics, String text, int cx, int y, int color) {
        graphics.text(this.font, text, cx - this.font.width(text) / 2, y, color, true);
    }

    /** The world keeps running while the menu is open. */
    public boolean isPauseScreen() {
        return false;
    }
}
