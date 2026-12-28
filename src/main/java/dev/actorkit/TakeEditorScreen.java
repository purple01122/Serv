package dev.actorkit;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.List;
import java.util.Locale;

/** The mini editor of a take: speed and freeze frames. */
public class TakeEditorScreen extends Screen {

    private static final int ACCENT = 0xFFA855F7;
    private static final int PANEL_W = 270;
    private static final int PANEL_H = 214;
    private static final float[] SPEEDS = {0.25F, 0.5F, 0.75F, 1F, 1.25F, 1.5F, 2F, 3F, 4F};

    private final ActorKit kit;
    private final Screen parent;
    private final String take;
    private final float length;
    private final ActorKit.PreviewData preview;

    private float moment = 0F;
    private float hold = 3F;

    public TakeEditorScreen(ActorKit kit, Screen parent, String take, String actor) {
        super(Component.literal("Редактор записи"));
        this.kit = kit;
        this.parent = parent;
        this.take = take;
        this.length = kit.takeSeconds(take);
        this.preview = actor == null ? null : kit.preview(take, actor);
    }

    private int left() {
        return (this.width - PANEL_W) / 2;
    }

    private int top() {
        return Math.max(2, (this.height - PANEL_H) / 2);
    }

    private void button(String text, int x, int y, int w, Runnable action) {
        this.addRenderableWidget(Button.builder(Component.literal(text), b -> action.run()).bounds(x, y, w, 18).build());
    }

    private void moveMoment(float by) {
        moment = Math.max(0F, Math.min(length, Math.round((moment + by) * 10F) / 10F));
    }

    private void stepSpeed(int by) {
        float now = kit.takeSpeed(take);
        int i = 0;
        while (i < SPEEDS.length - 1 && SPEEDS[i] < now) {
            i++;
        }
        kit.setTakeSpeed(take, SPEEDS[Math.max(0, Math.min(SPEEDS.length - 1, i + by))]);
    }

    @Override
    protected void init() {
        int x = left();
        int y = top();
        button("-", x + 190, y + 22, 34, () -> stepSpeed(-1));
        button("+", x + 228, y + 22, 34, () -> stepSpeed(1));

        button("-1", x + 110, y + 46, 34, () -> moveMoment(-1F));
        button("-0.1", x + 148, y + 46, 38, () -> moveMoment(-0.1F));
        button("+0.1", x + 190, y + 46, 34, () -> moveMoment(0.1F));
        button("+1", x + 228, y + 46, 34, () -> moveMoment(1F));

        button("-", x + 190, y + 70, 34, () -> hold = Math.max(0.5F, hold - 0.5F));
        button("+", x + 228, y + 70, 34, () -> hold = Math.min(60F, hold + 0.5F));

        button("Добавить стоп-кадр", x + 8, y + 94, 126, () -> kit.addTakeHold(take, moment, hold));
        button("Убрать последний", x + 138, y + 94, 124, () -> kit.removeTakeHold(take));
        button("Готово", x + 8, y + 190, 126, this::onClose);
    }

    private static String num(float v) {
        return String.format(Locale.ROOT, "%.1f", v);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        super.extractRenderState(graphics, mouseX, mouseY, delta);
        int x = left();
        int y = top();
        graphics.outline(x, y, PANEL_W, PANEL_H, ACCENT);
        graphics.text(this.font, "Редактор записи", x + 8, y + 7, 0xFFFFFFFF, true);
        graphics.text(this.font, "Скорость: x" + kit.takeSpeed(take), x + 8, y + 27, 0xFFCCCCCC, true);
        graphics.text(this.font, "Момент: " + num(moment) + " с", x + 8, y + 51, 0xFFCCCCCC, true);
        graphics.text(this.font, "Стоять ещё: " + num(hold) + " с", x + 8, y + 75, 0xFFCCCCCC, true);

        List<float[]> holds = kit.takeHolds(take);
        float total = length;
        for (float[] h : holds) {
            total += h[1];
        }
        total /= kit.takeSpeed(take);
        graphics.text(this.font, "Было: " + num(length) + " с", x + 8, y + 118, 0xFF888888, true);
        graphics.text(this.font, "Станет: " + num(total) + " с", x + 8, y + 130, 0xFFFFD54F, true);
        for (int i = Math.max(0, holds.size() - 3), row = 0; i < holds.size(); i++, row++) {
            graphics.text(this.font, (i + 1) + ") на " + num(holds.get(i)[0]) + " с: +" + num(holds.get(i)[1]) + " с",
                    x + 8, y + 144 + row * 12, 0xFFCCCCCC, true);
        }

        // the pose at the chosen moment
        int px = x + 148;
        int py = y + 118;
        int w = 114;
        int h = 90;
        graphics.fill(px, py, px + w, py + h, 0xFF1B1B1B);
        if (preview != null) {
            List<float[]> quads = preview.cpm() != null ? preview.cpm().quadsAt(Math.round(moment * 20F)) : preview.quads();
            double yaw = (System.currentTimeMillis() % 9000L) / 9000.0 * 360.0;
            TakeSettingsScreen.drawModel(graphics, SkinPreview.render(preview.skin(), quads, yaw, 14, w, h), px, py, w, h);
        }
    }

    @Override
    public void onClose() {
        this.minecraft.gui.setScreen(parent);
    }

    public boolean isPauseScreen() {
        return false;
    }
}
