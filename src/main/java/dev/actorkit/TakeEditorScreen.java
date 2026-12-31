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
    private static final int PANEL_W = 300;
    private static final int PANEL_H = 214;
    private static final float[] SPEEDS = {0.25F, 0.5F, 0.75F, 1F, 1.25F, 1.5F, 2F, 3F, 4F};

    private final ActorKit kit;
    private final Screen parent;
    private final String take;
    private final float length;
    private final ActorKit.PreviewData preview;

    private float moment = 0F;
    private float hold = 3F;
    /** false = freeze frames, true = speed waves */
    private boolean waveMode = false;
    private float waveLength = 2F;
    private int waveSpeed = 6;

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

        button(waveMode ? "К стоп-кадрам" : "К волнам скорости", x + 176, y + 2, 116, () -> {
            waveMode = !waveMode;
            this.rebuildWidgets();
        });
        if (waveMode) {
            button("-", x + 190, y + 70, 34, () -> waveLength = Math.max(0.5F, waveLength - 0.5F));
            button("+", x + 228, y + 70, 34, () -> waveLength = Math.min(120F, waveLength + 0.5F));
            button("-", x + 190, y + 92, 34, () -> waveSpeed = Math.max(0, waveSpeed - 1));
            button("+", x + 228, y + 92, 34, () -> waveSpeed = Math.min(SPEEDS.length - 1, waveSpeed + 1));
            button("Добавить волну", x + 8, y + 114, 140,
                    () -> kit.addTakeWave(take, moment, Math.min(length, moment + waveLength), SPEEDS[waveSpeed]));
            button("Убрать последнюю", x + 152, y + 114, 140, () -> kit.removeTakeWave(take));
        } else {
            button("-", x + 190, y + 70, 34, () -> hold = Math.max(0.5F, hold - 0.5F));
            button("+", x + 228, y + 70, 34, () -> hold = Math.min(60F, hold + 0.5F));
            button("Добавить стоп-кадр", x + 8, y + 114, 140, () -> kit.addTakeHold(take, moment, hold));
            button("Убрать последний", x + 152, y + 114, 140, () -> kit.removeTakeHold(take));
        }
        button("Готово", x + 8, y + 192, 140, this::onClose);
    }

    private static int mix(int a, int b, float k) {
        int out = 0xFF000000;
        for (int shift = 0; shift <= 16; shift += 8) {
            int from = (a >> shift) & 255;
            int to = (b >> shift) & 255;
            out |= Math.round(from + (to - from) * k) << shift;
        }
        return out;
    }

    /** Green = normal, bluer = slower, redder = faster. */
    private static int speedColor(float v) {
        float k = (float) (Math.log(v) / Math.log(2)) / 2F;
        return k < 0F ? mix(0x33CC55, 0x2255FF, Math.min(1F, -k)) : mix(0x33CC55, 0xFF3322, Math.min(1F, k));
    }

    /** Top bar: the result (white = recording, purple = freeze frame); under it the speed. */
    private void timeline(GuiGraphicsExtractor graphics, int bx, int by, int w) {
        TimeEdit edit = kit.timeEdit(take);
        List<float[]> holds = kit.takeHolds(take);
        int ticks = Math.max(1, Math.round(length * 20F));
        // a freeze frame placed at the very end lies after the last tick
        float total = Math.max(0.05F, edit.time(ticks + 1));
        int tick = 0;
        for (int px = 0; px < w; px++) {
            float t = (px + 0.5F) / w * total;
            while (tick < ticks && edit.time(tick + 1) <= t) {
                tick++;
            }
            float frozen = 0F;
            for (float[] h : holds) {
                if (Math.min(ticks, Math.round(h[0] * 20F)) == tick) {
                    frozen += h[1] / kit.takeSpeed(take);
                }
            }
            boolean still = frozen > 0F && t - edit.time(tick) < frozen;
            graphics.fill(bx + px, by, bx + px + 1, by + 10, still ? ACCENT : 0xFFFFFFFF);
            graphics.fill(bx + px, by + 12, bx + px + 1, by + 18, speedColor(edit.speedAt((tick + 0.5F) / 20F)));
        }
        // the chosen moment
        int m = bx + Math.min(w - 1, (int) (edit.time(Math.round(moment * 20F)) / total * w));
        graphics.fill(m, by - 3, m + 2, by + 21, 0xFFFFD54F);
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
        if (waveMode) {
            graphics.text(this.font, "Длина волны: " + num(waveLength) + " с", x + 8, y + 75, 0xFFCCCCCC, true);
            graphics.text(this.font, "В волне: x" + SPEEDS[waveSpeed], x + 8, y + 97, speedColor(SPEEDS[waveSpeed]), true);
        } else {
            graphics.text(this.font, "Стоять ещё: " + num(hold) + " с", x + 8, y + 75, 0xFFCCCCCC, true);
        }

        timeline(graphics, x + 8, y + 140, PANEL_W - 16);
        float result = kit.timeEdit(take).time(Math.round(length * 20F) + 1) - 0.05F;
        graphics.text(this.font, "Было: " + num(length) + " с", x + 8, y + 163, 0xFF888888, true);
        graphics.text(this.font, "Станет: " + num(Math.max(0F, result)) + " с", x + 8, y + 175, 0xFFFFD54F, true);

        // the pose at the chosen moment
        int px = x + 180;
        int py = y + 161;
        int w = 112;
        int h = 50;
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
