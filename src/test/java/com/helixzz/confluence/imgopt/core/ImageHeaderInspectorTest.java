package com.helixzz.confluence.imgopt.core;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class ImageHeaderInspectorTest {

    private final ImageHeaderInspector inspector = new ImageHeaderInspector();
    private static final long MAX_BYTES = 50L * 1024 * 1024;

    @Test
    void inspectsValidRgbPngWithoutAlpha() {
        byte[] png = buildPng(5712, 4284, 2, false, false);
        ImageHeaderInfo info = inspector.inspectBytes(png, MAX_BYTES);

        assertEquals(ImageFormat.PNG, info.getFormat());
        assertEquals(5712, info.getWidth());
        assertEquals(4284, info.getHeight());
        assertFalse(info.isAnimated());
        assertFalse(info.hasAlphaChannelHint());
        assertFalse(info.hasTrnsChunk());
        assertTrue(info.isEligibleForProcessing(12000, 40_000_000L, MAX_BYTES));
    }

    @Test
    void detectsRgbaAndTrnsPng() {
        byte[] rgba = buildPng(800, 600, 6, false, false);
        ImageHeaderInfo rgbaInfo = inspector.inspectBytes(rgba, MAX_BYTES);
        assertTrue(rgbaInfo.hasAlphaChannelHint());
        assertFalse(rgbaInfo.hasTrnsChunk());

        byte[] paletteTrns = buildPng(800, 600, 3, false, true);
        ImageHeaderInfo trnsInfo = inspector.inspectBytes(paletteTrns, MAX_BYTES);
        assertTrue(trnsInfo.hasAlphaChannelHint());
        assertTrue(trnsInfo.hasTrnsChunk());
    }

    @Test
    void rejectsAnimatedApng() {
        byte[] apng = buildPng(400, 400, 6, true, false);
        ImageHeaderInfo info = inspector.inspectBytes(apng, MAX_BYTES);
        assertEquals(ImageFormat.PNG, info.getFormat());
        assertTrue(info.isAnimated());
        assertFalse(info.isEligibleForProcessing(12000, 40_000_000L, MAX_BYTES));
    }

    @Test
    void blocksPixelBombPngWithoutDecoding() {
        byte[] bomb = buildPng(65535, 65535, 2, false, false);
        ImageHeaderInfo info = inspector.inspectBytes(bomb, MAX_BYTES);
        assertEquals(ImageFormat.PNG, info.getFormat());
        assertEquals(65535, info.getWidth());
        assertFalse(info.isEligibleForProcessing(12000, 40_000_000L, MAX_BYTES));
    }

    @Test
    void inspectsValidJpeg() {
        byte[] jpg = buildMinimalJpeg(4032, 3024);
        ImageHeaderInfo info = inspector.inspectBytes(jpg, MAX_BYTES);
        assertEquals(ImageFormat.JPEG, info.getFormat());
        assertEquals(4032, info.getWidth());
        assertEquals(3024, info.getHeight());
        assertFalse(info.isAnimated());
        assertTrue(info.isEligibleForProcessing(12000, 40_000_000L, MAX_BYTES));
    }

    @Test
    void distinguishesStaticAndAnimatedWebpVp8x() {
        byte[] staticWebp = buildWebpVp8x(1920, 1080, false, true);
        ImageHeaderInfo staticInfo = inspector.inspectBytes(staticWebp, MAX_BYTES);
        assertEquals(ImageFormat.WEBP, staticInfo.getFormat());
        assertEquals(1920, staticInfo.getWidth());
        assertEquals(1080, staticInfo.getHeight());
        assertFalse(staticInfo.isAnimated());
        assertTrue(staticInfo.hasAlphaChannelHint());
        assertTrue(staticInfo.isEligibleForProcessing(12000, 40_000_000L, MAX_BYTES));

        byte[] animWebp = buildWebpVp8x(640, 480, true, false);
        ImageHeaderInfo animInfo = inspector.inspectBytes(animWebp, MAX_BYTES);
        assertEquals(ImageFormat.WEBP, animInfo.getFormat());
        assertTrue(animInfo.isAnimated());
        assertFalse(animInfo.isEligibleForProcessing(12000, 40_000_000L, MAX_BYTES));
    }

    @Test
    void rejectsSvgPdfGifAndSpoofedFiles() {
        byte[] svg = "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>".getBytes(StandardCharsets.UTF_8);
        byte[] pdf = "%PDF-1.7\n1 0 obj << /Type /Catalog >> endobj\n".getBytes(StandardCharsets.UTF_8);
        byte[] gif = "GIF89a\u0010\u0000\u0010\u0000\u0080\u0000\u0000\u0000\u0000\u0000\u00ff\u00ff\u00ff!".getBytes(StandardCharsets.ISO_8859_1);

        assertFalse(inspector.inspectBytes(svg, MAX_BYTES).isEligibleForProcessing(12000, 40_000_000L, MAX_BYTES));
        assertFalse(inspector.inspectBytes(pdf, MAX_BYTES).isEligibleForProcessing(12000, 40_000_000L, MAX_BYTES));
        assertFalse(inspector.inspectBytes(gif, MAX_BYTES).isEligibleForProcessing(12000, 40_000_000L, MAX_BYTES));
    }

    private static byte[] buildPng(int w, int h, int colorType, boolean withAcTL, boolean withTRNS) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});
        byte[] ihdr = new byte[13];
        writeBeInt(ihdr, 0, w);
        writeBeInt(ihdr, 4, h);
        ihdr[8] = 8; // bit depth
        ihdr[9] = (byte) colorType;
        writePngChunk(out, "IHDR", ihdr);
        if (withAcTL) {
            writePngChunk(out, "acTL", new byte[8]);
        }
        if (withTRNS) {
            writePngChunk(out, "tRNS", new byte[]{0x00});
        }
        writePngChunk(out, "IDAT", new byte[]{0x78, (byte) 0x9C, 0x03, 0x00, 0x00, 0x00, 0x00, 0x01});
        writePngChunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }

    private static void writePngChunk(ByteArrayOutputStream out, String type, byte[] data) {
        byte[] len = new byte[4];
        writeBeInt(len, 0, data.length);
        out.writeBytes(len);
        out.writeBytes(type.getBytes(StandardCharsets.ISO_8859_1));
        out.writeBytes(data);
        out.writeBytes(new byte[4]); // dummy CRC (inspector does not need CRC verification)
    }

    private static void writeBeInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static byte[] buildMinimalJpeg(int w, int h) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0xFF); out.write(0xD8); // SOI
        // APP0 segment (length 10)
        out.write(0xFF); out.write(0xE0);
        out.write(0x00); out.write(0x0A);
        out.writeBytes(new byte[]{'J', 'F', 'I', 'F', 0, 1, 1, 0});
        // SOF0 segment (length 11)
        out.write(0xFF); out.write(0xC0);
        out.write(0x00); out.write(0x0B);
        out.write(8); // precision
        out.write((h >>> 8) & 0xFF); out.write(h & 0xFF);
        out.write((w >>> 8) & 0xFF); out.write(w & 0xFF);
        out.write(3); // components
        out.writeBytes(new byte[]{1, 0x11, 0});
        out.write(0xFF); out.write(0xD9); // EOI
        return out.toByteArray();
    }

    private static byte[] buildWebpVp8x(int w, int h, boolean animated, boolean alpha) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes("RIFF".getBytes(StandardCharsets.ISO_8859_1));
        out.writeBytes(new byte[]{0x20, 0, 0, 0});
        out.writeBytes("WEBP".getBytes(StandardCharsets.ISO_8859_1));
        out.writeBytes("VP8X".getBytes(StandardCharsets.ISO_8859_1));
        out.writeBytes(new byte[]{10, 0, 0, 0});
        int flags = (animated ? 0x02 : 0) | (alpha ? 0x10 : 0);
        out.write(flags);
        out.writeBytes(new byte[]{0, 0, 0});
        int wm1 = w - 1;
        int hm1 = h - 1;
        out.write(wm1 & 0xFF); out.write((wm1 >>> 8) & 0xFF); out.write((wm1 >>> 16) & 0xFF);
        out.write(hm1 & 0xFF); out.write((hm1 >>> 8) & 0xFF); out.write((hm1 >>> 16) & 0xFF);
        return out.toByteArray();
    }
}
