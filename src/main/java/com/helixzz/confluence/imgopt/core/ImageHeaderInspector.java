package com.helixzz.confluence.imgopt.core;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * Pure Java zero-decode image security gate.
 * Validates magic bytes, extracts dimensions without full pixel decoding,
 * detects animated PNG (APNG) / animated WebP, and blocks decompression bombs
 * or dangerous formats (SVG/PDF/TIFF/HEIF/GIF/etc.) before any native process is launched.
 */
public class ImageHeaderInspector {

    private static final int MAX_PNG_CHUNKS_TO_SCAN = 64;
    private static final int MAX_JPEG_SEGMENTS_TO_SCAN = 256;

    public ImageHeaderInfo inspect(Path file, long maxInputBytes) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return ImageHeaderInfo.rejected(ImageFormat.UNSUPPORTED, 0, "Not a regular file");
        }
        long size = Files.size(file);
        if (size <= 16) {
            return ImageHeaderInfo.rejected(ImageFormat.UNSUPPORTED, size, "File too small");
        }
        if (size > maxInputBytes) {
            return ImageHeaderInfo.rejected(ImageFormat.UNSUPPORTED, size, "File exceeds maxInputBytes");
        }
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            return inspectStream(in, size);
        }
    }

    public ImageHeaderInfo inspectBytes(byte[] data, long maxInputBytes) {
        if (data == null || data.length <= 16) {
            return ImageHeaderInfo.rejected(ImageFormat.UNSUPPORTED, data == null ? 0 : data.length, "Data too small");
        }
        if (data.length > maxInputBytes) {
            return ImageHeaderInfo.rejected(ImageFormat.UNSUPPORTED, data.length, "Data exceeds maxInputBytes");
        }
        try (InputStream in = new ByteArrayInputStream(data)) {
            return inspectStream(in, data.length);
        } catch (IOException e) {
            return ImageHeaderInfo.rejected(ImageFormat.UNSUPPORTED, data.length, "Malformed header: " + e.getMessage());
        }
    }

    private ImageHeaderInfo inspectStream(InputStream in, long fileSize) throws IOException {
        byte[] magic = readExact(in, 12);
        if (magic == null) {
            return ImageHeaderInfo.rejected(ImageFormat.UNSUPPORTED, fileSize, "Truncated header");
        }

        // 1. PNG: 89 50 4E 47 0D 0A 1A 0A
        if (isPngMagic(magic)) {
            return parsePng(magic, in, fileSize);
        }

        // 2. JPEG: FF D8 FF
        if ((magic[0] & 0xFF) == 0xFF && (magic[1] & 0xFF) == 0xD8 && (magic[2] & 0xFF) == 0xFF) {
            return parseJpeg(magic, in, fileSize);
        }

        // 3. WebP: RIFF <4 bytes> WEBP
        if (isWebpMagic(magic)) {
            return parseWebp(in, fileSize);
        }

        return ImageHeaderInfo.rejected(ImageFormat.UNSUPPORTED, fileSize, "Unsupported magic bytes");
    }

    private static boolean isPngMagic(byte[] b) {
        return (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G'
                && b[4] == 0x0D && b[5] == 0x0A && b[6] == 0x1A && b[7] == 0x0A;
    }

    private static boolean isWebpMagic(byte[] b) {
        return b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P';
    }

    private ImageHeaderInfo parsePng(byte[] first12, InputStream in, long fileSize) throws IOException {
        // Bytes 8..11 are the length of the first chunk (IHDR must be 13 bytes)
        int ihdrLen = beInt(first12, 8);
        if (ihdrLen != 13) {
            return ImageHeaderInfo.rejected(ImageFormat.PNG, fileSize, "Invalid PNG IHDR length");
        }
        byte[] ihdrTypeAndData = readExact(in, 4 + 13 + 4); // type + data + crc
        if (ihdrTypeAndData == null) {
            return ImageHeaderInfo.rejected(ImageFormat.PNG, fileSize, "Truncated PNG IHDR");
        }
        if (ihdrTypeAndData[0] != 'I' || ihdrTypeAndData[1] != 'H'
                || ihdrTypeAndData[2] != 'D' || ihdrTypeAndData[3] != 'R') {
            return ImageHeaderInfo.rejected(ImageFormat.PNG, fileSize, "First PNG chunk is not IHDR");
        }
        int width = beInt(ihdrTypeAndData, 4);
        int height = beInt(ihdrTypeAndData, 8);
        int colorType = ihdrTypeAndData[13] & 0xFF;

        if (width <= 0 || height <= 0) {
            return ImageHeaderInfo.rejected(ImageFormat.PNG, fileSize, "Non-positive PNG dimensions");
        }

        boolean hasAlphaHint = (colorType == 4 || colorType == 6);
        boolean hasTrns = false;
        boolean animated = false;

        // Scan chunks prior to IDAT for acTL (APNG) and tRNS (transparency)
        byte[] chunkHdr = new byte[8];
        for (int i = 0; i < MAX_PNG_CHUNKS_TO_SCAN; i++) {
            int r = readFully(in, chunkHdr, 0, 8);
            if (r < 8) {
                break;
            }
            long chunkLen = Integer.toUnsignedLong(beInt(chunkHdr, 0));
            String type = new String(chunkHdr, 4, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
            if ("acTL".equals(type)) {
                animated = true;
                break;
            }
            if ("tRNS".equals(type)) {
                hasTrns = true;
                hasAlphaHint = true;
            }
            if ("IDAT".equals(type) || "IEND".equals(type)) {
                break;
            }
            // Skip chunk payload + 4-byte CRC safely
            long toSkip = chunkLen + 4L;
            if (toSkip > fileSize || !skipExact(in, toSkip)) {
                break;
            }
        }

        return ImageHeaderInfo.valid(ImageFormat.PNG, width, height, animated, hasAlphaHint, hasTrns, fileSize);
    }

    private ImageHeaderInfo parseJpeg(byte[] first12, InputStream in, long fileSize) throws IOException {
        // Re-wrap remaining bytes from first12 (index 2..11) + stream
        InputStream combined = new PrefixedInputStream(first12, 2, 10, in);
        int segments = 0;
        while (segments++ < MAX_JPEG_SEGMENTS_TO_SCAN) {
            int b = combined.read();
            if (b == -1) {
                break;
            }
            if (b != 0xFF) {
                continue;
            }
            int marker;
            do {
                marker = combined.read();
                if (marker == -1) {
                    return ImageHeaderInfo.rejected(ImageFormat.JPEG, fileSize, "Unexpected EOF in JPEG marker");
                }
            } while (marker == 0xFF);

            if (marker == 0x00 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD8)) {
                continue; // standalone markers / stuffed zero
            }
            if (marker == 0xD9 || marker == 0xDA) {
                // EOI or SOS reached before SOF
                break;
            }

            byte[] lenBytes = readExact(combined, 2);
            if (lenBytes == null) {
                break;
            }
            int segLen = beShort(lenBytes, 0);
            if (segLen < 2) {
                return ImageHeaderInfo.rejected(ImageFormat.JPEG, fileSize, "Invalid JPEG segment length");
            }

            if (isSofMarker(marker)) {
                if (segLen < 7) {
                    return ImageHeaderInfo.rejected(ImageFormat.JPEG, fileSize, "Truncated JPEG SOF");
                }
                byte[] sof = readExact(combined, 5);
                if (sof == null) {
                    return ImageHeaderInfo.rejected(ImageFormat.JPEG, fileSize, "EOF reading JPEG SOF");
                }
                int height = beShort(sof, 1);
                int width = beShort(sof, 3);
                if (width <= 0 || height <= 0) {
                    return ImageHeaderInfo.rejected(ImageFormat.JPEG, fileSize, "Non-positive JPEG dimensions");
                }
                return ImageHeaderInfo.valid(ImageFormat.JPEG, width, height, false, false, false, fileSize);
            } else {
                if (!skipExact(combined, segLen - 2L)) {
                    break;
                }
            }
        }
        return ImageHeaderInfo.rejected(ImageFormat.JPEG, fileSize, "JPEG SOF marker not found");
    }

    private static boolean isSofMarker(int m) {
        return (m >= 0xC0 && m <= 0xC3)
                || (m >= 0xC5 && m <= 0xC7)
                || (m >= 0xC9 && m <= 0xCB)
                || (m >= 0xCD && m <= 0xCF);
    }

    private ImageHeaderInfo parseWebp(InputStream in, long fileSize) throws IOException {
        byte[] chunkHdr = readExact(in, 8);
        if (chunkHdr == null) {
            return ImageHeaderInfo.rejected(ImageFormat.WEBP, fileSize, "Truncated WebP chunk header");
        }
        String fourCC = new String(chunkHdr, 0, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
        if ("VP8X".equals(fourCC)) {
            byte[] payload = readExact(in, 10);
            if (payload == null) {
                return ImageHeaderInfo.rejected(ImageFormat.WEBP, fileSize, "Truncated VP8X payload");
            }
            int flags = payload[0] & 0xFF;
            boolean animated = (flags & 0x02) != 0;
            boolean alpha = (flags & 0x10) != 0;
            int width = 1 + ((payload[4] & 0xFF) | ((payload[5] & 0xFF) << 8) | ((payload[6] & 0xFF) << 16));
            int height = 1 + ((payload[7] & 0xFF) | ((payload[8] & 0xFF) << 8) | ((payload[9] & 0xFF) << 16));
            return ImageHeaderInfo.valid(ImageFormat.WEBP, width, height, animated, alpha, false, fileSize);
        } else if ("VP8 ".equals(fourCC)) {
            byte[] payload = readExact(in, 10);
            if (payload == null) {
                return ImageHeaderInfo.rejected(ImageFormat.WEBP, fileSize, "Truncated VP8 payload");
            }
            // Start code at bytes 3..5: 9D 01 2A
            if ((payload[3] & 0xFF) != 0x9D || (payload[4] & 0xFF) != 0x01 || (payload[5] & 0xFF) != 0x2A) {
                return ImageHeaderInfo.rejected(ImageFormat.WEBP, fileSize, "Invalid VP8 start code");
            }
            int width = ((payload[6] & 0xFF) | ((payload[7] & 0xFF) << 8)) & 0x3FFF;
            int height = ((payload[8] & 0xFF) | ((payload[9] & 0xFF) << 8)) & 0x3FFF;
            return ImageHeaderInfo.valid(ImageFormat.WEBP, width, height, false, false, false, fileSize);
        } else if ("VP8L".equals(fourCC)) {
            byte[] payload = readExact(in, 5);
            if (payload == null || (payload[0] & 0xFF) != 0x2F) {
                return ImageHeaderInfo.rejected(ImageFormat.WEBP, fileSize, "Invalid VP8L header");
            }
            int bits = (payload[1] & 0xFF)
                    | ((payload[2] & 0xFF) << 8)
                    | ((payload[3] & 0xFF) << 16)
                    | ((payload[4] & 0xFF) << 24);
            int width = 1 + (bits & 0x3FFF);
            int height = 1 + ((bits >>> 14) & 0x3FFF);
            boolean alpha = ((bits >>> 28) & 1) != 0;
            return ImageHeaderInfo.valid(ImageFormat.WEBP, width, height, false, alpha, false, fileSize);
        }
        return ImageHeaderInfo.rejected(ImageFormat.WEBP, fileSize, "Unknown WebP chunk: " + fourCC);
    }

    private static int beInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private static int beShort(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        return readFully(in, buf, 0, len) == len ? buf : null;
    }

    private static int readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int n = in.read(buf, off + total, len - total);
            if (n < 0) {
                break;
            }
            total += n;
        }
        return total;
    }

    private static boolean skipExact(InputStream in, long n) throws IOException {
        long remaining = n;
        byte[] scratch = new byte[1024];
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped > 0) {
                remaining -= skipped;
            } else {
                int r = in.read(scratch, 0, (int) Math.min(scratch.length, remaining));
                if (r < 0) {
                    return false;
                }
                remaining -= r;
            }
        }
        return true;
    }

    private static final class PrefixedInputStream extends InputStream {
        private final byte[] prefix;
        private int pos;
        private final int end;
        private final InputStream delegate;

        PrefixedInputStream(byte[] prefix, int offset, int length, InputStream delegate) {
            this.prefix = prefix;
            this.pos = offset;
            this.end = offset + length;
            this.delegate = delegate;
        }

        @Override
        public int read() throws IOException {
            if (pos < end) {
                return prefix[pos++] & 0xFF;
            }
            return delegate.read();
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (pos < end) {
                int avail = Math.min(len, end - pos);
                System.arraycopy(prefix, pos, b, off, avail);
                pos += avail;
                return avail;
            }
            return delegate.read(b, off, len);
        }

        @Override
        public long skip(long n) throws IOException {
            if (pos < end) {
                long avail = Math.min(n, end - pos);
                pos += (int) avail;
                return avail;
            }
            return delegate.skip(n);
        }
    }
}
