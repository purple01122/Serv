package dev.actorkit;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import javax.imageio.ImageIO;

/** Turns an old 64x32 skin into the modern 64x64 layout. Kept apart because it needs the Java image library. */
final class LegacySkin {

    private LegacySkin() {
    }

    static byte[] convert(byte[] png, int width) throws IOException {
        BufferedImage src = ImageIO.read(new ByteArrayInputStream(png));
        if (src == null) {
            return png;
        }
        int f = width / 64;
        BufferedImage out = new BufferedImage(width, width, BufferedImage.TYPE_INT_ARGB);
        out.getGraphics().drawImage(src, 0, 0, null);
        // x, y, xOffset, yOffset, width, height - every piece is mirrored left to right
        int[][] rects = {
                {4, 16, 16, 32, 4, 4}, {8, 16, 16, 32, 4, 4}, {0, 20, 24, 32, 4, 12},
                {4, 20, 16, 32, 4, 12}, {8, 20, 8, 32, 4, 12}, {12, 20, 16, 32, 4, 12},
                {44, 16, -8, 32, 4, 4}, {48, 16, -8, 32, 4, 4}, {40, 20, 0, 32, 4, 12},
                {44, 20, -8, 32, 4, 12}, {48, 20, -16, 32, 4, 12}, {52, 20, -8, 32, 4, 12}};
        for (int[] r : rects) {
            for (int j = 0; j < r[5] * f; j++) {
                for (int i = 0; i < r[4] * f; i++) {
                    int px = out.getRGB(r[0] * f + i, r[1] * f + j);
                    int dx = (r[0] + r[2]) * f + (r[4] * f - 1 - i);
                    int dy = (r[1] + r[3]) * f + j;
                    out.setRGB(dx, dy, px);
                }
            }
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(out, "png", baos);
        return baos.toByteArray();
    }
}
