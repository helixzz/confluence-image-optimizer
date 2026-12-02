package com.helixzz.confluence.imgopt.filter;

import com.helixzz.confluence.imgopt.core.UploadCompressionService;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dependency-free, RFC 7578 compliant multipart/form-data rewriter.
 * Preserves all non-file form fields verbatim (e.g. atl_token, comment, minorEdit)
 * and only compresses image file parts while updating filename/Content-Type when format changes.
 */
public final class MultipartRewriter {

    private static final byte[] CRLF = "\r\n".getBytes(StandardCharsets.ISO_8859_1);
    private static final byte[] DOUBLE_CRLF = "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);
    private static final Pattern BOUNDARY_PATTERN = Pattern.compile("boundary\\s*=\\s*(?:\"([^\"]+)\"|([^;\\s]+))", Pattern.CASE_INSENSITIVE);
    private static final Pattern NAME_PATTERN = Pattern.compile("\\bname\\s*=\\s*\"([^\"]*)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern FILENAME_PATTERN = Pattern.compile("\\bfilename\\s*=\\s*\"([^\"]*)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern FILENAME_STAR_PATTERN = Pattern.compile("\\bfilename\\*\\s*=\\s*[^;\\r\\n]+", Pattern.CASE_INSENSITIVE);

    private MultipartRewriter() {}

    public static final class RewriteResult {
        public final boolean modified;
        public final byte[] body;
        public final boolean userRequestedBypass;

        public RewriteResult(boolean modified, byte[] body, boolean userRequestedBypass) {
            this.modified = modified;
            this.body = body;
            this.userRequestedBypass = userRequestedBypass;
        }
    }

    public static String extractBoundary(String contentType) {
        if (contentType == null) {
            return null;
        }
        Matcher m = BOUNDARY_PATTERN.matcher(contentType);
        if (!m.find()) {
            return null;
        }
        String b = m.group(1) != null ? m.group(1) : m.group(2);
        return (b == null || b.isBlank()) ? null : b.trim();
    }

    public static RewriteResult rewrite(
            byte[] rawBody,
            String boundary,
            boolean allowUserBypass,
            UploadCompressionService compressionService) {
        if (rawBody == null || rawBody.length == 0 || boundary == null || boundary.isBlank()) {
            return new RewriteResult(false, rawBody, false);
        }

        byte[] delimiter = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        List<Integer> positions = findAll(rawBody, delimiter);
        if (positions.size() < 2) {
            return new RewriteResult(false, rawBody, false);
        }

        // First pass: parse parts and check if user sent imgOptCompress=false
        List<Part> parts = new ArrayList<>();
        boolean bypassRequested = false;

        for (int i = 0; i < positions.size() - 1; i++) {
            int delimStart = positions.get(i);
            int afterDelim = delimStart + delimiter.length;
            if (afterDelim + 1 < rawBody.length && rawBody[afterDelim] == '-' && rawBody[afterDelim + 1] == '-') {
                break; // closing boundary reached
            }
            if (afterDelim + 1 >= rawBody.length || rawBody[afterDelim] != '\r' || rawBody[afterDelim + 1] != '\n') {
                return new RewriteResult(false, rawBody, false);
            }
            int partStart = afterDelim + 2;
            int nextDelim = positions.get(i + 1);
            // Strip preceding \r\n before next boundary
            int partEnd = nextDelim;
            if (partEnd >= 2 && rawBody[partEnd - 2] == '\r' && rawBody[partEnd - 1] == '\n') {
                partEnd -= 2;
            }
            if (partEnd < partStart) {
                return new RewriteResult(false, rawBody, false);
            }

            int hdrSep = indexOf(rawBody, DOUBLE_CRLF, partStart, partEnd);
            if (hdrSep < 0) {
                return new RewriteResult(false, rawBody, false);
            }

            String headerBlock = new String(rawBody, partStart, hdrSep - partStart, StandardCharsets.UTF_8);
            int contentStart = hdrSep + DOUBLE_CRLF.length;
            byte[] content = Arrays.copyOfRange(rawBody, contentStart, partEnd);

            Part part = new Part(headerBlock, content);
            parts.add(part);

            if (allowUserBypass && part.fileName == null && "imgOptCompress".equals(part.fieldName)) {
                String val = new String(content, StandardCharsets.UTF_8).trim();
                if ("false".equalsIgnoreCase(val) || "0".equals(val) || "off".equalsIgnoreCase(val)) {
                    bypassRequested = true;
                }
            }
        }

        if (bypassRequested) {
            return new RewriteResult(false, rawBody, true);
        }

        boolean anyModified = false;
        for (Part p : parts) {
            if (p.fileName != null && p.content.length > 0) {
                UploadCompressionService.CompressionOutcome outcome =
                        compressionService.maybeCompress(p.content, p.fileName, p.contentType);
                if (outcome.isCompressed()) {
                    p.content = outcome.getBytes();
                    p.headerBlock = rewritePartHeaders(p.headerBlock, p.fileName, outcome.getFileName(), outcome.getContentType());
                    anyModified = true;
                }
            }
        }

        if (!anyModified) {
            return new RewriteResult(false, rawBody, false);
        }

        // Reassemble preserving exact boundary
        ByteArrayOutputStream out = new ByteArrayOutputStream(rawBody.length);
        for (Part p : parts) {
            out.writeBytes(delimiter);
            out.writeBytes(CRLF);
            out.writeBytes(p.headerBlock.getBytes(StandardCharsets.UTF_8));
            out.writeBytes(DOUBLE_CRLF);
            out.writeBytes(p.content);
            out.writeBytes(CRLF);
        }
        out.writeBytes(delimiter);
        out.writeBytes("--".getBytes(StandardCharsets.ISO_8859_1));
        out.writeBytes(CRLF);

        return new RewriteResult(true, out.toByteArray(), false);
    }

    private static String rewritePartHeaders(String headerBlock, String oldFileName, String newFileName, String newContentType) {
        String[] lines = headerBlock.split("\r\n");
        StringBuilder sb = new StringBuilder(headerBlock.length() + 32);
        boolean sawContentType = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (i > 0) {
                sb.append("\r\n");
            }
            String lower = line.toLowerCase();
            if (lower.startsWith("content-disposition:")) {
                String updated = line;
                if (newFileName != null && !newFileName.equals(oldFileName)) {
                    String safeNew = newFileName.replace("\"", "_").replace("\r", "").replace("\n", "");
                    updated = FILENAME_PATTERN.matcher(updated)
                            .replaceFirst(Matcher.quoteReplacement("filename=\"" + safeNew + "\""));
                    // Remove stale RFC 5987 filename* if extension changed
                    updated = FILENAME_STAR_PATTERN.matcher(updated).replaceAll("");
                    updated = updated.replaceAll(";\\s*;", ";").replaceAll(";\\s*$", "");
                }
                sb.append(updated);
            } else if (lower.startsWith("content-type:")) {
                sawContentType = true;
                sb.append("Content-Type: ").append(newContentType);
            } else {
                sb.append(line);
            }
        }
        if (!sawContentType && newContentType != null) {
            sb.append("\r\nContent-Type: ").append(newContentType);
        }
        return sb.toString();
    }

    private static List<Integer> findAll(byte[] data, byte[] needle) {
        List<Integer> res = new ArrayList<>();
        int idx = 0;
        while (idx <= data.length - needle.length) {
            int found = indexOf(data, needle, idx, data.length);
            if (found < 0) {
                break;
            }
            res.add(found);
            idx = found + needle.length;
        }
        return res;
    }

    private static int indexOf(byte[] data, byte[] needle, int from, int to) {
        int max = Math.min(to, data.length) - needle.length;
        outer:
        for (int i = from; i <= max; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (data[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static final class Part {
        String headerBlock;
        byte[] content;
        final String fieldName;
        final String fileName;
        final String contentType;

        Part(String headerBlock, byte[] content) {
            this.headerBlock = headerBlock;
            this.content = content;
            String fn = null;
            String file = null;
            String ct = null;
            for (String line : headerBlock.split("\r\n")) {
                String lower = line.toLowerCase();
                if (lower.startsWith("content-disposition:")) {
                    Matcher nm = NAME_PATTERN.matcher(line);
                    if (nm.find()) fn = nm.group(1);
                    Matcher fm = FILENAME_PATTERN.matcher(line);
                    if (fm.find()) file = fm.group(1);
                } else if (lower.startsWith("content-type:")) {
                    ct = line.substring("content-type:".length()).trim();
                }
            }
            this.fieldName = fn;
            this.fileName = file;
            this.contentType = ct;
        }
    }
}
