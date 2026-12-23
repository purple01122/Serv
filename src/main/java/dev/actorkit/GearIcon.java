package dev.actorkit;

import net.minecraft.client.gui.GuiGraphicsExtractor;

/** A small gear drawn with filled squares, so it does not depend on a font having the gear sign. */
final class GearIcon {

    private static final String[] PATTERN = {
            "....###....",
            "..#.###.#..",
            ".#########.",
            "..#######..",
            "####...####",
            "####...####",
            "####...####",
            "..#######..",
            ".#########.",
            "..#.###.#..",
            "....###....",
    };

    private GearIcon() {
    }

    /** Draws the gear in the middle of the box (x, y, w, h), for example on a button. */
    static void draw(GuiGraphicsExtractor graphics, int x, int y, int w, int h, int color) {
        int size = PATTERN.length;
        int left = x + (w - size) / 2;
        int top = y + (h - size) / 2;
        for (int row = 0; row < size; row++) {
            int start = -1;
            for (int col = 0; col <= size; col++) {
                boolean on = col < size && PATTERN[row].charAt(col) == '#';
                if (on && start < 0) {
                    start = col;
                } else if (!on && start >= 0) {
                    graphics.fill(left + start, top + row, left + col, top + row + 1, color);
                    start = -1;
                }
            }
        }
    }
}
