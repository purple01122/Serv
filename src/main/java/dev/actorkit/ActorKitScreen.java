package dev.actorkit;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** The ActorKit menu: record, choose who and how far, pick an area, manage takes, export to .glb. */
public class ActorKitScreen extends Screen {

    private static final int PANEL_W = 240;
    private static final int PANEL_H = 198;
    private static final int BTN_W = 200;
    private static final int HALF_W = 98;
    private static final int BTN_H = 20;
    private static final int ACCENT = 0xFFA855F7;

    private final ActorKit kit;
    private Button recordButton;
    private Button filterButton;
    private Button radiusButton;
    private Button exportButton;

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
        int xr = x + BTN_W - HALF_W;
        int y = panelTop() + 50;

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
        }).bounds(x, y + 24, HALF_W, BTN_H).build();

        radiusButton = Button.builder(Component.empty(), b -> {
            kit.cycleRadius();
            refreshButtons();
        }).bounds(xr, y + 24, HALF_W, BTN_H).build();

        Button point1Button = Button.builder(Component.literal("Точка 1"), b -> {
            kit.setPoint(1);
            refreshButtons();
        }).bounds(x, y + 48, HALF_W, BTN_H).build();

        Button point2Button = Button.builder(Component.literal("Точка 2"), b -> {
            kit.setPoint(2);
            refreshButtons();
        }).bounds(xr, y + 48, HALF_W, BTN_H).build();

        Button takesButton = Button.builder(Component.literal("Записи..."), b ->
                this.minecraft.gui.setScreen(new TakesScreen(kit, this, 0, null))
        ).bounds(x, y + 72, HALF_W, BTN_H).build();

        exportButton = Button.builder(Component.empty(), b -> {
            kit.exportScene();
            refreshButtons();
        }).bounds(xr, y + 72, HALF_W, BTN_H).build();

        Button clearButton = Button.builder(Component.literal("Блоки..."), b ->
                this.minecraft.gui.setScreen(new BlocksScreen(kit, this))
        ).bounds(x, y + 96, HALF_W, BTN_H).build();

        Button closeButton = Button.builder(Component.literal("Закрыть"), b -> this.onClose())
                .bounds(xr, y + 96, HALF_W, BTN_H).build();

        // the settings button sits in the corner of the panel
        Button settingsButton = Button.builder(Component.literal("Настройки"), b ->
                this.minecraft.gui.setScreen(new SettingsScreen(kit, this))
        ).bounds(panelLeft() + PANEL_W - 64, panelTop() + 3, 60, 14).build();

        this.addRenderableWidget(settingsButton);
        this.addRenderableWidget(recordButton);
        this.addRenderableWidget(filterButton);
        this.addRenderableWidget(radiusButton);
        this.addRenderableWidget(point1Button);
        this.addRenderableWidget(point2Button);
        this.addRenderableWidget(takesButton);
        this.addRenderableWidget(exportButton);
        this.addRenderableWidget(clearButton);
        this.addRenderableWidget(closeButton);
        refreshButtons();
    }

    private void refreshButtons() {
        boolean rec = kit.isRecording();
        recordButton.setMessage(Component.literal(rec ? "Остановить и сохранить" : "Начать запись"));
        filterButton.setMessage(Component.literal("Кто: " + kit.getFilterShortLabel()));
        radiusButton.setMessage(Component.literal("Радиус: " + kit.getRadius()));
        exportButton.setMessage(Component.literal(kit.isExporting() ? "Экспорт..." : "Экспорт .glb"));
        // These can not be changed in the middle of a recording; export needs a scene and no recording.
        filterButton.active = !rec;
        radiusButton.active = !rec;
        exportButton.active = !rec && !kit.isExporting() && kit.canExport();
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
        drawCentered(graphics, "ActorKit", cx, top + 7, 0xFFFFFFFF);
        graphics.fill(left + 12, top + 18, left + PANEL_W - 12, top + 19, ACCENT);

        // Status: recording, area, scene
        if (kit.isRecording()) {
            int sec = (int) (kit.getTick() / 20);
            // with "as long as the main take" the whole length is shown too
            String total = kit.getMatchTicks() > 0 ? " из " + TakeStore.durationText(kit.getMatchTicks()) : "";
            drawCentered(graphics, String.format("ЗАПИСЬ ИДЁТ  %02d:%02d", sec / 60, sec % 60) + total,
                    cx, top + 25, 0xFFFF5555);
            drawCentered(graphics, "Существ записано: " + kit.getActorCount(), cx, top + 36, 0xFFCCCCCC);
        } else {
            drawCentered(graphics, "Запись остановлена", cx, top + 25, 0xFFAAAAAA);
            int areaColor = kit.isAreaTooBig() ? 0xFFFF5555 : (kit.hasArea() ? 0xFFA855F7 : 0xFF888888);
            String area = kit.getAreaText() + (kit.isAreaTooBig() ? " (слишком большая)" : "")
                    + "  ·  в сцене: " + kit.includedCount();
            drawCentered(graphics, area, cx, top + 36, areaColor);
        }

        // Footer: what is happening and the result of the last save / export
        int fy = top + 172;
        if (kit.isExporting()) {
            drawCentered(graphics, "Экспорт идёт, скины качаются...", cx, fy, 0xFFFFD54F);
        } else if (kit.didLastExportFail()) {
            String why = kit.getLastExportError() != null
                    ? kit.getLastExportError() : "Не удалось экспортировать (см. latest.log)";
            drawCentered(graphics, why, cx, fy, 0xFFFF5555);
        } else if (kit.getLastExportName() != null) {
            drawCentered(graphics, "Экспорт готов, папка actorkit:", cx, fy, 0xFF55FF55);
            drawCentered(graphics, kit.getLastExportName(), cx, fy + 11, 0xFFFFFFFF);
        } else if (kit.isPlaying()) {
            drawCentered(graphics, "Проигрывание идёт, существ: " + kit.playingCount(), cx, fy, 0xFF55FF55);
        } else if (kit.getOverwriteTarget() != null) {
            drawCentered(graphics, "Новая запись заменит:", cx, fy, 0xFFFFD54F);
            drawCentered(graphics, kit.takeTitle(kit.getOverwriteTarget()), cx, fy + 11, 0xFFFFFFFF);
        } else if (kit.didLastSaveFail()) {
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
