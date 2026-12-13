package dev.actorkit;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** The ActorKit menu: start/stop recording, choose who to record and the radius. */
public class ActorKitScreen extends Screen {

    private static final int PANEL_W = 240;
    private static final int PANEL_H = 176;
    private static final int BTN_W = 200;
    private static final int BTN_H = 20;
    private static final int ACCENT = 0xFFA855F7;

    private final ActorKit kit;
    private Button recordButton;
    private Button filterButton;
    private Button radiusButton;

    public ActorKitScreen(ActorKit kit) {
        super(Component.literal("ActorKit"));
        this.kit = kit;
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
        int y = panelTop() + 54;

        recordButton = Button.builder(Component.empty(), b -> {
            if (kit.isRecording()) {
                kit.stopRecording();
            } else {
                kit.startRecording();
            }
            refreshButtons();
        }).bounds(x, y, BTN_W, BTN_H).build();

        filterButton = Button.builder(Component.empty(), b -> {
            kit.cycleFilter();
            refreshButtons();
        }).bounds(x, y + 24, BTN_W, BTN_H).build();

        radiusButton = Button.builder(Component.empty(), b -> {
            kit.cycleRadius();
            refreshButtons();
        }).bounds(x, y + 48, BTN_W, BTN_H).build();

        Button closeButton = Button.builder(Component.literal("Закрыть"), b -> this.onClose())
                .bounds(x, y + 72, BTN_W, BTN_H).build();

        this.addRenderableWidget(recordButton);
        this.addRenderableWidget(filterButton);
        this.addRenderableWidget(radiusButton);
        this.addRenderableWidget(closeButton);
        refreshButtons();
    }

    private void refreshButtons() {
        boolean rec = kit.isRecording();
        recordButton.setMessage(Component.literal(rec ? "Остановить и сохранить" : "Начать запись"));
        filterButton.setMessage(Component.literal("Кого писать: " + kit.getFilterLabel()));
        radiusButton.setMessage(Component.literal("Радиус: " + kit.getRadius() + " блоков"));
        // These two cannot be changed in the middle of a recording.
        filterButton.active = !rec;
        radiusButton.active = !rec;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        refreshButtons();
        super.extractRenderState(graphics, mouseX, mouseY, delta);

        int left = panelLeft();
        int top = panelTop();
        int cx = this.width / 2;

        // Frame and title
        graphics.outline(left, top, PANEL_W, PANEL_H, ACCENT);
        drawCentered(graphics, "ActorKit", cx, top + 8, 0xFFFFFFFF);
        graphics.fill(left + 12, top + 20, left + PANEL_W - 12, top + 21, ACCENT);

        // Status
        if (kit.isRecording()) {
            int sec = (int) (kit.getTick() / 20);
            drawCentered(graphics, String.format("ЗАПИСЬ ИДЁТ  %02d:%02d", sec / 60, sec % 60),
                    cx, top + 28, 0xFFFF5555);
            drawCentered(graphics, "Существ записано: " + kit.getActorCount(), cx, top + 40, 0xFFCCCCCC);
        } else {
            drawCentered(graphics, "Запись остановлена", cx, top + 28, 0xFFAAAAAA);
        }

        // Footer: result of the last save
        int fy = top + 152;
        if (kit.didLastSaveFail()) {
            drawCentered(graphics, "Не удалось сохранить (см. latest.log)", cx, fy, 0xFFFF5555);
        } else if (kit.getLastSavedName() != null) {
            drawCentered(graphics, "Сохранено в папку actorkit:", cx, fy, 0xFF55FF55);
            drawCentered(graphics, kit.getLastSavedName(), cx, fy + 11, 0xFFFFFFFF);
        } else {
            drawCentered(graphics, "Файлы сохраняются в папку actorkit", cx, fy, 0xFF888888);
        }
    }

    private void drawCentered(GuiGraphicsExtractor graphics, String text, int cx, int y, int color) {
        graphics.text(this.font, text, cx - this.font.width(text) / 2, y, color, true);
    }

    /** The world keeps running while the menu is open, so recording does not pause. */
    public boolean isPauseScreen() {
        return false;
    }
}
