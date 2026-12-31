package dev.actorkit;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Which blocks are taken (a selected area or a radius around the player) and their export without a recording. */
public class BlocksScreen extends Screen {

    private final ActorKit kit;
    private final Screen parent;
    private String message = "";

    public BlocksScreen(ActorKit kit, Screen parent) {
        super(Component.literal("Блоки"));
        this.kit = kit;
        this.parent = parent;
    }

    private void button(String text, int row, Runnable action) {
        this.addRenderableWidget(Button.builder(Component.literal(text), b -> action.run())
                .bounds(this.width / 2 - 100, this.height / 2 - 60 + row * 24, 200, 20).build());
    }

    @Override
    protected void init() {
        String mode = kit.blockMode() == 0 ? "область (точки 1 и 2)"
                : kit.blockMode() == 1 ? "радиус от игрока" : "следует за игроком";
        button("Как брать: " + mode, 0, () -> {
            kit.cycleBlockMode();
            this.rebuildWidgets();
        });
        if (kit.blockMode() != 0) {
            button("Радиус блоков: " + kit.blockRadius(), 1, () -> {
                kit.cycleBlockRadius();
                this.rebuildWidgets();
            });
        } else {
            button("Сбросить область", 1, () -> {
                kit.clearArea();
                this.rebuildWidgets();
            });
        }
        button("Экспорт только блоков (.glb)", 2, () -> message = kit.exportBlocks());
        button("Назад", 3, this::onClose);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        super.extractRenderState(graphics, mouseX, mouseY, delta);
        String title = kit.blockMode() != 0 ? "Блоки вокруг игрока" : kit.getAreaText();
        graphics.text(this.font, title, this.width / 2 - this.font.width(title) / 2, this.height / 2 - 76,
                0xFFFFFFFF, true);
        // the result of the export comes to the chat as well
        String text = message.replace("ActorKit: ", "");
        graphics.text(this.font, text, Math.max(4, this.width / 2 - this.font.width(text) / 2), this.height / 2 + 42,
                0xFFFFD54F, true);
    }

    @Override
    public void onClose() {
        this.minecraft.gui.setScreen(parent);
    }

    public boolean isPauseScreen() {
        return false;
    }
}
