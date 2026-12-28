package dev.actorkit;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Settings of the whole mod: put the blocks of the main take into the world while playing, record as long as the main
 * take, sharp textures in the export, undo of the blocks.
 */
public class SettingsScreen extends Screen {

    private static final int PANEL_W = 260;
    private static final int PANEL_H = 250;
    private static final int BTN_W = 220;
    private static final int BTN_H = 20;
    private static final int ACCENT = 0xFFA855F7;

    private final ActorKit kit;
    private final Screen parent;
    private Button placeButton;
    private Button matchButton;
    private Button sharpButton;
    private Button poseButton;
    private Button cpmButton;
    private Button undoButton;

    public SettingsScreen(ActorKit kit, Screen parent) {
        super(Component.literal("Настройки"));
        this.kit = kit;
        this.parent = parent;
    }

    private int panelLeft() {
        return (this.width - PANEL_W) / 2;
    }

    private int panelTop() {
        return Math.max(4, (this.height - PANEL_H) / 2);
    }

    @Override
    protected void init() {
        int x = (this.width - BTN_W) / 2;
        int top = panelTop();

        placeButton = Button.builder(Component.empty(), b -> {
            kit.togglePlaceBlocks();
            refreshButtons();
        }).bounds(x, top + 24, BTN_W, BTN_H).build();

        matchButton = Button.builder(Component.empty(), b -> {
            kit.toggleMatchMainTime();
            refreshButtons();
        }).bounds(x, top + 64, BTN_W, BTN_H).build();

        sharpButton = Button.builder(Component.empty(), b -> {
            kit.toggleSharpTextures();
            refreshButtons();
        }).bounds(x, top + 104, BTN_W, BTN_H).build();

        poseButton = Button.builder(Component.empty(), b -> {
            kit.toggleRecordPoses();
            refreshButtons();
        }).bounds(x, top + 144, BTN_W, BTN_H).build();

        cpmButton = Button.builder(Component.empty(), b -> {
            kit.cycleCpmMode();
            refreshButtons();
        }).bounds(x, top + 184, BTN_W, BTN_H).build();

        undoButton = Button.builder(Component.empty(), b -> {
            say(kit.undoBlocks());
            refreshButtons();
        }).bounds(x, top + 224, BTN_W / 2 - 2, BTN_H).build();

        Button backButton = Button.builder(Component.literal("Назад"), b -> this.onClose())
                .bounds(x + BTN_W / 2 + 2, top + 224, BTN_W / 2 - 2, BTN_H).build();

        this.addRenderableWidget(placeButton);
        this.addRenderableWidget(matchButton);
        this.addRenderableWidget(sharpButton);
        this.addRenderableWidget(poseButton);
        this.addRenderableWidget(cpmButton);
        this.addRenderableWidget(undoButton);
        this.addRenderableWidget(backButton);
        refreshButtons();
    }

    /** Shows the answer of a command in the chat, like a typed command would. */
    private void say(String text) {
        if (this.minecraft != null && this.minecraft.player != null) {
            this.minecraft.player.sendSystemMessage(Component.literal(text));
        }
    }

    private void refreshButtons() {
        placeButton.setMessage(Component.literal("Ставить блоки: " + (kit.isPlaceBlocks() ? "да" : "нет")));
        matchButton.setMessage(Component.literal("Запись как главная по времени: " + (kit.isMatchMainTime() ? "да" : "нет")));
        sharpButton.setMessage(Component.literal("Чёткие текстуры: " + (kit.isSharpTextures() ? "да" : "нет")));
        poseButton.setMessage(Component.literal("Записывать позы тела: " + (kit.isRecordPoses() ? "да" : "нет")));
        int cpm = kit.cpmMode();
        cpmButton.setMessage(Component.literal("Модель CPM: " + (cpm == 0 ? "нет" : cpm == 1 ? "да, без анимаций" : cpm == 2 ? "да, с анимациями" : "только анимации CPM")));
        int n = kit.undoableBlocks();
        undoButton.setMessage(Component.literal(n > 0 ? "Вернуть блоки (" + n + ")" : "Вернуть блоки"));
        undoButton.active = n > 0;
    }

    @Override
    public void onClose() {
        this.minecraft.gui.setScreen(parent);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        refreshButtons();
        super.extractRenderState(graphics, mouseX, mouseY, delta);

        int left = panelLeft();
        int top = panelTop();
        int cx = this.width / 2;
        int textLeft = (this.width - BTN_W) / 2;

        graphics.outline(left, top, PANEL_W, PANEL_H, ACCENT);
        drawCentered(graphics, "Настройки", cx, top + 7, 0xFFFFFFFF);
        graphics.fill(left + 12, top + 18, left + PANEL_W - 12, top + 19, ACCENT);

        drawWrapped(graphics, "При проигрывании ставит блоки главной записи (только творческий режим).",
                textLeft, top + 45, BTN_W);

        String main = kit.mainTakeInfo();
        if (main != null && main.length() > 16) {
            main = main.substring(0, 15) + "..";
        }
        drawWrapped(graphics, main == null
                        ? "Длина как у главной, она играет вместе. Сначала выбери главную (Гл)."
                        : "Длина как у главной (" + main + "), она играет вместе.",
                textLeft, top + 85, BTN_W);

        drawWrapped(graphics, "Экспорт: текстуры крупнее в 4 раза без сглаживания, пиксели чёткие.",
                textLeft, top + 125, BTN_W);

        drawWrapped(graphics, "Плавание, ползание, элитры, сон: тело ложится как в игре. Для новых записей.",
                textLeft, top + 165, BTN_W);

        drawWrapped(graphics, "Модель из CPM. «Только анимации CPM» — без обычной ходьбы, если у модели есть свои.",
                textLeft, top + 205, BTN_W);
    }

    private void drawCentered(GuiGraphicsExtractor graphics, String text, int cx, int y, int color) {
        graphics.text(this.font, text, cx - this.font.width(text) / 2, y, color, true);
    }

    /** Draws grey text in at most two lines of the given width (the rest is cut). */
    private void drawWrapped(GuiGraphicsExtractor graphics, String text, int x, int y, int width) {
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (String word : text.split(" ")) {
            String next = line.length() == 0 ? word : line + " " + word;
            if (this.font.width(next) > width && line.length() > 0) {
                lines.add(line.toString());
                line = new StringBuilder(word);
            } else {
                line = new StringBuilder(next);
            }
        }
        lines.add(line.toString());
        for (int i = 0; i < Math.min(2, lines.size()); i++) {
            graphics.text(this.font, lines.get(i), x, y + i * 10, 0xFF888888, true);
        }
    }

    public boolean isPauseScreen() {
        return false;
    }
}
