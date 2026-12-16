package dev.actorkit;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.List;

/**
 * List of saved takes. For every take: put it into the scene or not, replace it with a new recording,
 * delete it. The selected take also gets its skin source here.
 */
public class TakesScreen extends Screen {

    private static final int PANEL_W = 262;
    private static final int PANEL_H = 200;
    private static final int ROWS = 4;
    private static final int ACCENT = 0xFFA855F7;

    private final ActorKit kit;
    private final Screen parent;
    private final String pendingDelete;
    private int page;
    private List<String> names;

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

            String label = (kit.isIncluded(name) ? "[+] " : "[ ] ") + kit.takeInfo(name);
            this.addRenderableWidget(Button.builder(Component.literal(label), b -> {
                kit.setSelectedTake(name);
                kit.toggleIncluded(name);
                reopen(page, null);
            }).bounds(x0, y, 118, 20).build());

            String overwriteLabel = name.equals(kit.getOverwriteTarget()) ? "Отмена" : "Перезап.";
            this.addRenderableWidget(Button.builder(Component.literal(overwriteLabel), b -> {
                kit.setSelectedTake(name);
                kit.toggleOverwrite(name);
                reopen(page, null);
            }).bounds(x0 + 122, y, 60, 20).build());

            String deleteLabel = name.equals(pendingDelete) ? "Точно?" : "Удалить";
            this.addRenderableWidget(Button.builder(Component.literal(deleteLabel), b -> {
                if (name.equals(pendingDelete)) {
                    kit.deleteTake(name);
                    reopen(page, null);
                } else {
                    kit.setSelectedTake(name);
                    reopen(page, name);
                }
            }).bounds(x0 + 186, y, 60, 20).build());
        }

        String selected = kit.getSelectedTake();
        Button skinButton = Button.builder(
                Component.literal(selected == null ? "Скин: —" : "Скин: " + kit.getSkinLabel(selected)),
                b -> {
                    if (selected != null) {
                        kit.cycleSkin(selected);
                        reopen(page, null);
                    }
                }).bounds(x0, top + 128, 246, 20).build();
        skinButton.active = selected != null;
        this.addRenderableWidget(skinButton);

        Button prev = Button.builder(Component.literal("<"), b -> reopen(page - 1, null))
                .bounds(x0, top + 176, 40, 20).build();
        prev.active = page > 0;
        Button next = Button.builder(Component.literal(">"), b -> reopen(page + 1, null))
                .bounds(x0 + 44, top + 176, 40, 20).build();
        next.active = page < pageCount() - 1;
        this.addRenderableWidget(prev);
        this.addRenderableWidget(next);
        this.addRenderableWidget(Button.builder(Component.literal("Назад"), b -> this.onClose())
                .bounds(x0 + 88, top + 176, 158, 20).build());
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
        int cx = this.width / 2;
        int x0 = left + 8;

        graphics.outline(left, top, PANEL_W, PANEL_H, ACCENT);
        drawCentered(graphics, "Записи", cx, top + 7, 0xFFFFFFFF);
        graphics.fill(left + 12, top + 18, left + PANEL_W - 12, top + 19, ACCENT);

        if (names.isEmpty()) {
            drawCentered(graphics, "Пока нет записей", cx, top + 70, 0xFF888888);
        }
        drawCentered(graphics, "Записей: " + names.size() + "  ·  в сцене: " + kit.includedCount()
                + "  ·  стр. " + (page + 1) + "/" + pageCount(), cx, top + 24, 0xFFAAAAAA);

        // Frame around the selected row
        String selected = kit.getSelectedTake();
        for (int r = 0; r < ROWS; r++) {
            int idx = page * ROWS + r;
            if (idx < names.size() && names.get(idx).equals(selected)) {
                graphics.outline(x0 - 2, top + 36 + r * 22 - 2, 250, 24, ACCENT);
            }
        }

        // Skin info for the selected take
        if (selected != null) {
            String nick = kit.getSkinNick(selected);
            drawCentered(graphics, "Ник скина: " + (nick.isEmpty() ? "имя актёра" : nick), cx, top + 152, 0xFFCCCCCC);
            drawCentered(graphics, "Сменить: /actorkit skin ely ник", cx, top + 163, 0xFF888888);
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
