package com.helixzz.confluence.imgopt.core;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

/**
 * Protects editable diagram PNG attachments (Draw.io, Excalidraw, Gliffy, etc.)
 * from lossy conversion or metadata stripping during bulk/upload optimization.
 */
public class DiagramAttachmentDetector {

    private static final int MAX_CHUNKS_TO_SCAN = 2048;

    /**
     * Checks filename & sibling attachment names on the same page for diagram companion patterns.
     */
    public boolean isProtectedDiagramByName(String fileName, String mediaType, Set<String> siblingNamesLower) {
        if (mediaType != null) {
            String mt = mediaType.toLowerCase(Locale.ROOT);
            if (mt.contains("drawio") || mt.contains("excalidraw") || mt.contains("gliffy") || mt.contains("diagram")) {
                return true;
            }
        }
        if (fileName == null || fileName.isBlank()) {
            return false;
        }
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.contains(".drawio.") || lower.contains(".excalidraw.") || lower.contains(".gliffy.")
                || lower.endsWith(".drawio") || lower.endsWith(".excalidraw") || lower.endsWith(".gliffy")) {
            return true;
        }

        // Draw.io / Excalidraw commonly store companion preview PNG alongside "name", "name.drawio", "name.excalidraw", "name.xml"
        if (lower.endsWith(".png") && siblingNamesLower != null && !siblingNamesLower.isEmpty()) {
            String stem = lower.substring(0, lower.length() - 4);
            if (!stem.isEmpty()) {
                if (siblingNamesLower.contains(stem)
                        || siblingNamesLower.contains(stem + ".drawio")
                        || siblingNamesLower.contains(stem + ".excalidraw")
                        || siblingNamesLower.contains(stem + ".gliffy")
                        || siblingNamesLower.contains(stem + ".xml")
                        || siblingNamesLower.contains(stem + ".tmp")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Zero-decode PNG chunk scan checking tEXt / zTXt / iTXt chunks for embedded diagram source
     * (e.g. Draw.io "mxfile", Excalidraw "application/vnd.excalidraw+json", Gliffy, etc.).
     */
    public boolean hasEmbeddedDiagramMetadata(byte[] data) {
        if (data == null || data.length < 33) {
            return false;
        }
        // Must start with PNG signature
        if ((data[0] & 0xFF) != 0x89 || data[1] != 'P' || data[2] != 'N' || data[3] != 'G'
                || data[4] != 0x0D || data[5] != 0x0A || data[6] != 0x1A || data[7] != 0x0A) {
            return false;
        }

        int pos = 8;
        int chunks = 0;
        while (pos + 12 <= data.length && chunks++ < MAX_CHUNKS_TO_SCAN) {
            long chunkLen = Integer.toUnsignedLong(beInt(data, pos));
            String type = new String(data, pos + 4, 4, StandardCharsets.ISO_8859_1);
            int dataStart = pos + 8;
            if (chunkLen > data.length - dataStart - 4L) {
                break;
            }
            int len = (int) chunkLen;

            if ("tEXt".equals(type) || "zTXt".equals(type) || "iTXt".equals(type)) {
                int inspectLen = Math.min(len, 512);
                String sample = new String(data, dataStart, inspectLen, StandardCharsets.ISO_8859_1)
                        .toLowerCase(Locale.ROOT);
                if (sample.contains("mxfile")
                        || sample.contains("mxgraphmodel")
                        || sample.contains("draw.io")
                        || sample.contains("excalidraw")
                        || sample.contains("gliffy")
                        || sample.contains("plantuml")) {
                    return true;
                }
            }
            if ("IEND".equals(type)) {
                break;
            }
            pos = dataStart + len + 4;
        }
        return false;
    }

    private static int beInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }
}
