package dev.actorkit;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Reads and writes PNG files with plain Java (no javax.imageio: some phone launchers ship a Java without it).
 * Used for the skin preview, for telling slim skins from wide ones and for making the exported textures smaller and sharper.
 * This class knows nothing about Minecraft, so it can be tested on its own.
 */
final class PngTool {

    static final class Image {
        final int w;
        final int h;
        /** Pixels as 0xAARRGGBB, row by row. */
        final int[] argb;

        Image(int w, int h, int[] argb) {
            this.w = w;
            this.h = h;
            this.argb = argb;
        }
    }

    private static final byte[] SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    private static final int MAX_PIXELS = 64 * 1024 * 1024;

    private PngTool() {
    }

    // ---------------------------------------------------------------- reading

    /** Decodes a PNG (not interlaced, any usual colour type and bit depth). Returns null if it cannot be read. */
    static Image decode(byte[] png) {
        try {
            return decodeOrThrow(png);
        } catch (Exception | OutOfMemoryError e) {
            return null;
        }
    }

    private static Image decodeOrThrow(byte[] png) throws DataFormatException {
        if (png == null || png.length < 33) {
            return null;
        }
        for (int i = 0; i < 8; i++) {
            if (png[i] != SIGNATURE[i]) {
                return null;
            }
        }
        int w = 0, h = 0, depth = 0, type = 0, interlace = 0;
        byte[] palette = null;
        byte[] trns = null;
        ByteArrayOutputStream idat = new ByteArrayOutputStream();
        int pos = 8;
        while (pos + 8 <= png.length) {
            int len = readInt(png, pos);
            String name = new String(png, pos + 4, 4, StandardCharsets.ISO_8859_1);
            int data = pos + 8;
            if (len < 0 || data + len > png.length) {
                return null;
            }
            switch (name) {
                case "IHDR" -> {
                    w = readInt(png, data);
                    h = readInt(png, data + 4);
                    depth = png[data + 8] & 0xFF;
                    type = png[data + 9] & 0xFF;
                    interlace = png[data + 12] & 0xFF;
                }
                case "PLTE" -> palette = java.util.Arrays.copyOfRange(png, data, data + len);
                case "tRNS" -> trns = java.util.Arrays.copyOfRange(png, data, data + len);
                case "IDAT" -> idat.write(png, data, len);
                default -> {
                }
            }
            if (name.equals("IEND")) {
                break;
            }
            pos = data + len + 4;
        }
        if (w <= 0 || h <= 0 || (long) w * h > MAX_PIXELS || interlace != 0) {
            return null;
        }
        int channels = switch (type) {
            case 0, 3 -> 1;
            case 2 -> 3;
            case 4 -> 2;
            case 6 -> 4;
            default -> 0;
        };
        if (channels == 0 || (depth != 1 && depth != 2 && depth != 4 && depth != 8 && depth != 16)) {
            return null;
        }
        if (type == 3 && palette == null) {
            return null;
        }
        int bitsPerPixel = channels * depth;
        int stride = (w * bitsPerPixel + 7) / 8;
        int bpp = Math.max(1, bitsPerPixel / 8);

        byte[] raw = new byte[(stride + 1) * h];
        Inflater inflater = new Inflater();
        inflater.setInput(idat.toByteArray());
        int got = 0;
        while (got < raw.length) {
            int n = inflater.inflate(raw, got, raw.length - got);
            if (n == 0 && (inflater.finished() || inflater.needsInput() || inflater.needsDictionary())) {
                break;
            }
            got += n;
        }
        inflater.end();
        if (got < raw.length) {
            return null;
        }

        byte[] prev = new byte[stride];
        byte[] cur = new byte[stride];
        int[] out = new int[w * h];
        for (int y = 0; y < h; y++) {
            int filter = raw[y * (stride + 1)] & 0xFF;
            System.arraycopy(raw, y * (stride + 1) + 1, cur, 0, stride);
            unfilter(filter, cur, prev, bpp);
            for (int x = 0; x < w; x++) {
                out[y * w + x] = pixel(cur, x, type, depth, palette, trns);
            }
            byte[] t = prev;
            prev = cur;
            cur = t;
        }
        return new Image(w, h, out);
    }

    private static void unfilter(int filter, byte[] cur, byte[] prev, int bpp) {
        for (int i = 0; i < cur.length; i++) {
            int a = i >= bpp ? cur[i - bpp] & 0xFF : 0;
            int b = prev[i] & 0xFF;
            int c = i >= bpp ? prev[i - bpp] & 0xFF : 0;
            int add = switch (filter) {
                case 1 -> a;
                case 2 -> b;
                case 3 -> (a + b) / 2;
                case 4 -> paeth(a, b, c);
                default -> 0;
            };
            cur[i] = (byte) (cur[i] + add);
        }
    }

    private static int paeth(int a, int b, int c) {
        int p = a + b - c;
        int pa = Math.abs(p - a);
        int pb = Math.abs(p - b);
        int pc = Math.abs(p - c);
        return pa <= pb && pa <= pc ? a : (pb <= pc ? b : c);
    }

    /** One pixel of a scanline as 0xAARRGGBB. */
    private static int pixel(byte[] line, int x, int type, int depth, byte[] palette, byte[] trns) {
        switch (type) {
            case 6: {
                int s = depth == 8 ? x * 4 : x * 8;
                int step = depth == 8 ? 1 : 2;
                return argb(line[s + 3 * step] & 0xFF, line[s] & 0xFF, line[s + step] & 0xFF, line[s + 2 * step] & 0xFF);
            }
            case 2: {
                int step = depth == 8 ? 1 : 2;
                int s = x * 3 * step;
                int r = line[s] & 0xFF;
                int g = line[s + step] & 0xFF;
                int b = line[s + 2 * step] & 0xFF;
                int a = 255;
                if (trns != null && trns.length >= 6) {
                    int tr = trns[depth == 8 ? 1 : 0] & 0xFF;
                    int tg = trns[depth == 8 ? 3 : 2] & 0xFF;
                    int tb = trns[depth == 8 ? 5 : 4] & 0xFF;
                    if (depth == 8 ? (r == tr && g == tg && b == tb) : false) {
                        a = 0;
                    }
                }
                return argb(a, r, g, b);
            }
            case 4: {
                int step = depth == 8 ? 1 : 2;
                int s = x * 2 * step;
                int v = line[s] & 0xFF;
                return argb(line[s + step] & 0xFF, v, v, v);
            }
            case 0: {
                int v;
                if (depth == 16) {
                    v = line[x * 2] & 0xFF;
                } else if (depth == 8) {
                    v = line[x] & 0xFF;
                } else {
                    int bits = x * depth;
                    int raw = (line[bits / 8] >> (8 - depth - bits % 8)) & ((1 << depth) - 1);
                    v = raw * 255 / ((1 << depth) - 1);
                }
                return argb(255, v, v, v);
            }
            default: { // palette
                int index;
                if (depth == 8) {
                    index = line[x] & 0xFF;
                } else {
                    int bits = x * depth;
                    index = (line[bits / 8] >> (8 - depth - bits % 8)) & ((1 << depth) - 1);
                }
                if (index * 3 + 2 >= palette.length) {
                    return 0;
                }
                int a = trns != null && index < trns.length ? trns[index] & 0xFF : 255;
                return argb(a, palette[index * 3] & 0xFF, palette[index * 3 + 1] & 0xFF, palette[index * 3 + 2] & 0xFF);
            }
        }
    }

    private static int argb(int a, int r, int g, int b) {
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static int readInt(byte[] b, int p) {
        return ((b[p] & 0xFF) << 24) | ((b[p + 1] & 0xFF) << 16) | ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF);
    }

    // ---------------------------------------------------------------- writing

    /** Encodes the image. With at most 256 different colours a palette is used, which makes the file much smaller. */
    static byte[] encode(Image img) {
        Map<Integer, Integer> colors = new LinkedHashMap<>();
        for (int c : img.argb) {
            // fully transparent pixels all count as one colour
            int key = (c >>> 24) == 0 ? 0 : c;
            if (!colors.containsKey(key)) {
                if (colors.size() >= 256) {
                    colors = null;
                    break;
                }
                colors.put(key, colors.size());
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(SIGNATURE, 0, 8);
        byte[] ihdr = new byte[13];
        writeInt(ihdr, 0, img.w);
        writeInt(ihdr, 4, img.h);
        ihdr[8] = 8;
        ihdr[9] = (byte) (colors != null ? 3 : 6);
        writeChunk(out, "IHDR", ihdr);

        byte[] scan;
        if (colors != null) {
            byte[] plte = new byte[colors.size() * 3];
            byte[] trns = new byte[colors.size()];
            boolean anyAlpha = false;
            int last = -1;
            for (Map.Entry<Integer, Integer> e : colors.entrySet()) {
                int c = e.getKey();
                int i = e.getValue();
                plte[i * 3] = (byte) (c >> 16);
                plte[i * 3 + 1] = (byte) (c >> 8);
                plte[i * 3 + 2] = (byte) c;
                trns[i] = (byte) (c >>> 24);
                if ((c >>> 24) != 255) {
                    anyAlpha = true;
                    last = i;
                }
            }
            writeChunk(out, "PLTE", plte);
            if (anyAlpha) {
                writeChunk(out, "tRNS", java.util.Arrays.copyOf(trns, last + 1));
            }
            scan = new byte[(img.w + 1) * img.h];
            for (int y = 0; y < img.h; y++) {
                for (int x = 0; x < img.w; x++) {
                    int c = img.argb[y * img.w + x];
                    scan[y * (img.w + 1) + 1 + x] = (byte) (int) colors.get((c >>> 24) == 0 ? 0 : c);
                }
            }
        } else {
            scan = new byte[(img.w * 4 + 1) * img.h];
            for (int y = 0; y < img.h; y++) {
                int o = y * (img.w * 4 + 1) + 1;
                for (int x = 0; x < img.w; x++) {
                    int c = img.argb[y * img.w + x];
                    scan[o++] = (byte) (c >> 16);
                    scan[o++] = (byte) (c >> 8);
                    scan[o++] = (byte) c;
                    scan[o++] = (byte) (c >>> 24);
                }
            }
        }
        Deflater deflater = new Deflater(9);
        deflater.setInput(scan);
        deflater.finish();
        ByteArrayOutputStream z = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        while (!deflater.finished()) {
            z.write(buf, 0, deflater.deflate(buf));
        }
        deflater.end();
        writeChunk(out, "IDAT", z.toByteArray());
        writeChunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }

    private static void writeChunk(ByteArrayOutputStream out, String name, byte[] data) {
        byte[] head = new byte[8];
        writeInt(head, 0, data.length);
        byte[] nm = name.getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(nm, 0, head, 4, 4);
        out.write(head, 0, 8);
        out.write(data, 0, data.length);
        CRC32 crc = new CRC32();
        crc.update(nm);
        crc.update(data);
        byte[] c = new byte[4];
        writeInt(c, 0, (int) crc.getValue());
        out.write(c, 0, 4);
    }

    private static void writeInt(byte[] b, int p, int v) {
        b[p] = (byte) (v >> 24);
        b[p + 1] = (byte) (v >> 16);
        b[p + 2] = (byte) (v >> 8);
        b[p + 3] = (byte) v;
    }

    // ---------------------------------------------------------------- helpers

    /** Makes every pixel factor x factor pixels big, without smoothing. */
    static Image scaleNearest(Image img, int factor) {
        if (factor <= 1) {
            return img;
        }
        int nw = img.w * factor;
        int nh = img.h * factor;
        int[] out = new int[nw * nh];
        for (int y = 0; y < nh; y++) {
            int sy = y / factor;
            for (int x = 0; x < nw; x++) {
                out[y * nw + x] = img.argb[sy * img.w + x / factor];
            }
        }
        return new Image(nw, nh, out);
    }

    /**
     * A texture made sharper and smaller: small pictures are enlarged without smoothing (so a viewer that smooths
     * textures anyway has nothing to blur), and the file is written again with a palette where possible.
     * With enlarge = false only the file is made smaller. Returns the original bytes if the PNG cannot be read.
     */
    static byte[] optimize(byte[] png, boolean enlarge) {
        Image img = decode(png);
        if (img == null) {
            return png;
        }
        int factor = 1;
        if (enlarge) {
            int side = Math.max(img.w, img.h);
            factor = side <= 64 ? 4 : (side <= 128 ? 2 : 1);
            while (factor > 1 && (img.w * factor > 2048 || img.h * factor > 4096)) {
                factor /= 2;
            }
        }
        byte[] result = encode(scaleNearest(img, factor));
        // keep the original if the new file is not smaller and the picture was not enlarged
        return factor == 1 && result.length >= png.length ? png : result;
    }

    /**
     * True if a skin in the modern layout has slim (3 pixel) arms: the right arm of a slim skin leaves its last texture
     * columns empty. Skins in the old 64x32 layout are always wide.
     */
    static boolean looksSlim(Image skin) {
        if (skin == null || skin.w < 64 || skin.h != skin.w) {
            return false;
        }
        int k = skin.w / 64;
        for (int y = 20 * k; y < 32 * k; y++) {
            for (int x = 54 * k; x < 56 * k; x++) {
                if ((skin.argb[y * skin.w + x] >>> 24) != 0) {
                    return false;
                }
            }
        }
        return true;
    }
}
