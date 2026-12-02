package com.helixzz.confluence.imgopt.filter;

import com.helixzz.confluence.imgopt.core.UploadCompressionService;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class MultipartRewriterTest {

    private static UploadCompressionService stubCompressingService() {
        return new UploadCompressionService(null, null, null, null) {
            @Override
            public CompressionOutcome maybeCompress(byte[] originalBytes, String originalFileName, String originalContentType) {
                byte[] shrunk = "COMPRESSED_JPEG_BYTES".getBytes(StandardCharsets.ISO_8859_1);
                return CompressionOutcome.compressed(
                        shrunk,
                        replaceImageExtension(originalFileName, "jpg"),
                        "image/jpeg",
                        originalBytes.length);
            }
        };
    }

    @Test
    void preservesFormFieldsAndUpdatesCompressedFilePartHeaders() {
        String boundary = "----WebKitFormBoundaryABC123";
        String bodyStr = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"atl_token\"\r\n\r\n"
                + "test-atl-token-value\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file_0\"; filename=\"photo.png\"; filename*=UTF-8''photo.png\r\n"
                + "Content-Type: image/png\r\n\r\n"
                + "ORIGINAL_HUGE_PNG_PAYLOAD_DATA\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"comment_0\"\r\n\r\n"
                + "sample photo 样例\r\n"
                + "--" + boundary + "--\r\n";

        MultipartRewriter.RewriteResult res = MultipartRewriter.rewrite(
                bodyStr.getBytes(StandardCharsets.UTF_8),
                boundary,
                true,
                stubCompressingService());

        assertTrue(res.modified);
        assertFalse(res.userRequestedBypass);
        String out = new String(res.body, StandardCharsets.UTF_8);
        assertTrue(out.contains("test-atl-token-value"));
        assertTrue(out.contains("sample photo 样例"));
        assertTrue(out.contains("filename=\"photo.jpg\""));
        assertFalse(out.contains("filename*="));
        assertTrue(out.contains("Content-Type: image/jpeg"));
        assertTrue(out.contains("COMPRESSED_JPEG_BYTES"));
        assertFalse(out.contains("ORIGINAL_HUGE_PNG_PAYLOAD_DATA"));
    }

    @Test
    void respectsUserBypassFieldWhenAllowed() {
        String boundary = "----B1";
        String bodyStr = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"imgOptCompress\"\r\n\r\n"
                + "false\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file_0\"; filename=\"photo.png\"\r\n"
                + "Content-Type: image/png\r\n\r\n"
                + "ORIGINAL_PNG\r\n"
                + "--" + boundary + "--\r\n";
        byte[] raw = bodyStr.getBytes(StandardCharsets.UTF_8);

        // When allowed -> bypassed untouched
        MultipartRewriter.RewriteResult bypassed = MultipartRewriter.rewrite(raw, boundary, true, stubCompressingService());
        assertFalse(bypassed.modified);
        assertTrue(bypassed.userRequestedBypass);
        assertArrayEquals(raw, bypassed.body);

        // When disallowed by admin -> bypass ignored and compressed
        MultipartRewriter.RewriteResult enforced = MultipartRewriter.rewrite(raw, boundary, false, stubCompressingService());
        assertTrue(enforced.modified);
        assertFalse(enforced.userRequestedBypass);
    }
}
