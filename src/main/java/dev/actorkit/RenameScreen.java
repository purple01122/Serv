package dev.actorkit;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * Asks for the name of a take. The text field (the game's EditBox) is made and read through reflection, so a change
 * in its constructor cannot break the build; if it cannot be made, the command /actorkit name is shown instead.
 */
public class RenameScreen extends Screen {

    private static final int PANEL_W = 260;
    private static final int PANEL_H = 112;
    private static final int ACCENT = 0xFFA855F7;

    private final ActorKit kit;
    private final Screen parent;
    private final String take;
    private AbstractWidget box;

    public RenameScreen(ActorKit kit, Screen parent, String take) {
        super(Component.literal("Название записи"));
        this.kit = kit;
        this.parent = parent;
        this.take = take;
    }

    private int panelLeft() {
        return (this.width - PANEL_W) / 2;
    }

    private int panelTop() {
        return Math.max(4, (this.height - PANEL_H) / 2);
    }

    @Override
    protected void init() {
        int x = panelLeft() + 20;
        int top = panelTop();
        int w = PANEL_W - 40;

        box = makeTextField(x, top + 36, w, 20, kit.getTakeName(take));
        if (box != null) {
            this.addRenderableWidget(box);
        }

        Button save = Button.builder(Component.literal("Сохранить"), b -> {
            String text = readText();
            if (text != null) {
                kit.setTakeName(take, text);
            }
            this.onClose();
        }).bounds(x, top + 82, 70, 20).build();
        save.active = box != null;

        Button clear = Button.builder(Component.literal("Убрать"), b -> {
            kit.setTakeName(take, "");
            this.onClose();
        }).bounds(x + 74, top + 82, 70, 20).build();

        Button cancel = Button.builder(Component.literal("Отмена"), b -> this.onClose())
                .bounds(x + 148, top + 82, w - 148, 20).build();

        this.addRenderableWidget(save);
        this.addRenderableWidget(clear);
        this.addRenderableWidget(cancel);
    }

    /** Makes the game's EditBox without naming its constructor; null if that is not possible. */
    private AbstractWidget makeTextField(int x, int y, int w, int h, String start) {
        try {
            Class<?> cls = Class.forName("net.minecraft.client.gui.components.EditBox");
            for (Constructor<?> c : cls.getConstructors()) {
                Class<?>[] p = c.getParameterTypes();
                if (p.length == 6 && p[0].isInstance(this.font) && p[1] == int.class && p[2] == int.class
                        && p[3] == int.class && p[4] == int.class && p[5].isAssignableFrom(Component.class)) {
                    Object edit = c.newInstance(this.font, x, y, w, h, Component.literal("Название"));
                    call(edit, "setMaxLength", 40);
                    call(edit, "setValue", start == null ? "" : start);
                    if (edit instanceof AbstractWidget widget) {
                        return widget;
                    }
                }
            }
        } catch (Throwable ignored) {
            // the hint on the screen tells about the command instead
        }
        return null;
    }

    /** Calls a method with one argument (a String, int or boolean) by name. */
    private static void call(Object target, String name, Object arg) {
        for (Method m : target.getClass().getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == 1) {
                Class<?> t = m.getParameterTypes()[0];
                boolean fits = (arg instanceof String && t == String.class)
                        || (arg instanceof Integer && t == int.class)
                        || (arg instanceof Boolean && t == boolean.class);
                if (fits) {
                    try {
                        m.invoke(target, arg);
                    } catch (ReflectiveOperationException ignored) {
                        // keep going without it
                    }
                    return;
                }
            }
        }
    }

    private String readText() {
        if (box == null) {
            return null;
        }
        try {
            for (Method m : box.getClass().getMethods()) {
                if (m.getName().equals("getValue") && m.getParameterCount() == 0 && m.getReturnType() == String.class) {
                    return (String) m.invoke(box);
                }
            }
        } catch (ReflectiveOperationException ignored) {
            // no text
        }
        return null;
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

        graphics.outline(left, top, PANEL_W, PANEL_H, ACCENT);
        drawCentered(graphics, "Название записи", cx, top + 7, 0xFFFFFFFF);
        graphics.fill(left + 12, top + 18, left + PANEL_W - 12, top + 19, ACCENT);
        drawCentered(graphics, TakeStore.shortName(take), cx, top + 23, 0xFF888888);
        if (box == null) {
            drawCentered(graphics, "Поле не создалось. Команда: /actorkit name Название", cx, top + 62, 0xFFFFD54F);
        } else {
            drawCentered(graphics, "Нажми на поле и напиши название", cx, top + 62, 0xFF888888);
        }
    }

    private void drawCentered(GuiGraphicsExtractor graphics, String text, int cx, int y, int color) {
        graphics.text(this.font, text, cx - this.font.width(text) / 2, y, color, true);
    }

    public boolean isPauseScreen() {
        return false;
    }
}
