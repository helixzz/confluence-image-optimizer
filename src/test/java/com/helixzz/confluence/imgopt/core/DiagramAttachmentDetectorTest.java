package com.helixzz.confluence.imgopt.core;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class DiagramAttachmentDetectorTest {

    private final DiagramAttachmentDetector detector = new DiagramAttachmentDetector();

    @Test
    void detectsDrawioAndExcalidrawCompanionFilesByName() {
        Set<String> siblings = Set.of("architecture", "architecture.png", "flow.excalidraw", "flow.png", "photo.png");

        assertTrue(detector.isProtectedDiagramByName("architecture.png", "image/png", siblings));
        assertTrue(detector.isProtectedDiagramByName("flow.png", "image/png", siblings));
        assertTrue(detector.isProtectedDiagramByName("seq.drawio.png", "image/png", Set.of("seq.drawio.png")));
        assertTrue(detector.isProtectedDiagramByName("sketch.excalidraw.png", "image/png", Set.of()));
        assertFalse(detector.isProtectedDiagramByName("photo.png", "image/png", siblings));
    }

    @Test
    void detectsEmbeddedMxfileAndExcalidrawInPngTextChunks() {
        byte[] drawioPng = buildPngWithTextChunk("tEXt", "mxfile\0<mxfile host=\"confluence\"/>");
        byte[] excalidrawPng = buildPngWithTextChunk("iTXt", "application/vnd.excalidraw+json\0{}");
        byte[] plainPng = buildPngWithTextChunk("tEXt", "Software\0ScreenshotTool");

        assertTrue(detector.hasEmbeddedDiagramMetadata(drawioPng));
        assertTrue(detector.hasEmbeddedDiagramMetadata(excalidrawPng));
        assertFalse(detector.hasEmbeddedDiagramMetadata(plainPng));
    }

    private static byte[] buildPngWithTextChunk(String chunkType, String textPayload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});
        byte[] ihdr = new byte[13];
        ihdr[3] = 10; ihdr[7] = 10; ihdr[8] = 8; ihdr[9] = 6;
        writeChunk(out, "IHDR", ihdr);
        writeChunk(out, "IDAT", new byte[]{1, 2, 3, 4});
        writeChunk(out, chunkType, textPayload.getBytes(StandardCharsets.ISO_8859_1));
        writeChunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }

    private static void writeChunk(ByteArrayOutputStream out, String type, byte[] data) {
        int len = data.length;
        out.write((len >>> 24) & 0xFF);
        out.write((len >>> 16) & 0xFF);
        out.write((len >>> 8) & 0xFF);
        out.write(len & 0xFF);
        out.writeBytes(type.getBytes(StandardCharsets.ISO_8859_1));
        out.writeBytes(data);
        out.writeBytes(new byte[4]);
    }
}
