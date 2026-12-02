package com.helixzz.confluence.imgopt.servlet;

import com.atlassian.confluence.core.ContentEntityObject;
import com.atlassian.confluence.pages.Attachment;
import com.atlassian.confluence.pages.AttachmentManager;
import com.atlassian.confluence.security.Permission;
import com.atlassian.confluence.security.PermissionManager;
import com.atlassian.confluence.user.AuthenticatedUserThreadLocal;
import com.atlassian.confluence.user.ConfluenceUser;
import com.helixzz.confluence.imgopt.config.OptimizerSettings;
import com.helixzz.confluence.imgopt.config.OptimizerSettingsService;
import com.helixzz.confluence.imgopt.core.ImageFormat;
import com.helixzz.confluence.imgopt.core.ImageHeaderInfo;
import com.helixzz.confluence.imgopt.core.ImageHeaderInspector;
import com.helixzz.confluence.imgopt.core.PreviewCacheService;
import com.helixzz.confluence.imgopt.core.VipsImageProcessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Permission-checked, cached, on-demand adaptive image preview servlet.
 * Mapped at /plugins/servlet/img-opt/preview
 */
public class ImagePreviewServlet extends HttpServlet {

    private static final Logger log = LoggerFactory.getLogger(ImagePreviewServlet.class);
    private static final int STREAM_BUFFER_SIZE = 16 * 1024;
    private static final int LOCK_STRIPES = 128;

    private final AttachmentManager attachmentManager;
    private final PermissionManager permissionManager;
    private final OptimizerSettingsService settingsService;
    private final ImageHeaderInspector inspector;
    private final VipsImageProcessor vipsProcessor;
    private final PreviewCacheService cacheService;
    private final ConcurrentHashMap<Integer, Object> singleFlightLocks = new ConcurrentHashMap<>();

    public ImagePreviewServlet(
            AttachmentManager attachmentManager,
            PermissionManager permissionManager,
            OptimizerSettingsService settingsService,
            ImageHeaderInspector inspector,
            VipsImageProcessor vipsProcessor,
            PreviewCacheService cacheService) {
        this.attachmentManager = attachmentManager;
        this.permissionManager = permissionManager;
        this.settingsService = settingsService;
        this.inspector = inspector;
        this.vipsProcessor = vipsProcessor;
        this.cacheService = cacheService;
    }

    @Override
    protected void doHead(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        Long attachmentId = parsePositiveLong(req.getParameter("attachmentId"));
        if (attachmentId == null) {
            resp.sendError(HttpServletResponse.SC_BAD_REQUEST, "Invalid attachmentId");
            return;
        }
        Attachment attachment = attachmentManager.getAttachment(attachmentId);
        if (attachment == null) {
            resp.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        ConfluenceUser user = AuthenticatedUserThreadLocal.get();
        ContentEntityObject container = attachment.getContainer();
        if (container == null
                || !permissionManager.hasPermission(user, Permission.VIEW, attachment)
                || !permissionManager.hasPermission(user, Permission.VIEW, container)) {
            resp.sendError(user == null ? HttpServletResponse.SC_UNAUTHORIZED : HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        OptimizerSettings settings = settingsService.getSettings();
        int widthBucket = resolveWidthBucket(req, settings);
        ImageFormat targetFormat = resolveOutputFormat(req, attachment);
        String etag = "\"imgopt-" + attachment.getId()
                + "-v" + attachment.getVersion()
                + "-w" + widthBucket
                + "-" + targetFormat.getExtension()
                + "-q" + settings.getPreviewQuality() + "\"";
        applySecurityAndCacheHeaders(resp, etag, attachment.getFileSize(), widthBucket);
        resp.setContentType(targetFormat.getMimeType());
        resp.setStatus(HttpServletResponse.SC_OK);
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        Long attachmentId = parsePositiveLong(req.getParameter("attachmentId"));
        if (attachmentId == null) {
            resp.sendError(HttpServletResponse.SC_BAD_REQUEST, "Invalid attachmentId");
            return;
        }

        Attachment attachment = attachmentManager.getAttachment(attachmentId);
        if (attachment == null) {
            resp.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }

        // Strict permission check on EVERY request (never skipped on cache hit)
        ConfluenceUser user = AuthenticatedUserThreadLocal.get();
        ContentEntityObject container = attachment.getContainer();
        if (container == null
                || !permissionManager.hasPermission(user, Permission.VIEW, attachment)
                || !permissionManager.hasPermission(user, Permission.VIEW, container)) {
            resp.sendError(user == null ? HttpServletResponse.SC_UNAUTHORIZED : HttpServletResponse.SC_FORBIDDEN);
            return;
        }

        OptimizerSettings settings = settingsService.getSettings();
        int version = attachment.getVersion();
        long origSize = attachment.getFileSize();

        if (!settings.isPreviewEnabled() || origSize <= 0 || origSize > settings.getMaxInputBytes()) {
            streamOriginal(attachment, resp, "BYPASS");
            return;
        }

        int widthBucket = resolveWidthBucket(req, settings);
        ImageFormat targetFormat = resolveOutputFormat(req, attachment);
        int quality = settings.getPreviewQuality();

        String etag = "\"imgopt-" + attachment.getId()
                + "-v" + version
                + "-w" + widthBucket
                + "-" + targetFormat.getExtension()
                + "-q" + quality + "\"";

        applySecurityAndCacheHeaders(resp, etag, origSize, widthBucket);

        String ifNoneMatch = req.getHeader("If-None-Match");
        if (etagMatches(ifNoneMatch, etag)) {
            resp.setStatus(HttpServletResponse.SC_NOT_MODIFIED);
            return;
        }

        // 1. Fast path: cache hit
        Optional<Path> cached = cacheService.getCachedFile(attachment.getId(), version, widthBucket, targetFormat, quality);
        if (cached.isPresent()) {
            streamCachedFile(cached.get(), targetFormat, resp, "HIT");
            return;
        }

        // 2. Single-flight generation per cache key stripe
        String key = attachment.getId() + ":" + version + ":" + widthBucket + ":" + targetFormat.getExtension() + ":" + quality;
        Object lock = singleFlightLocks.computeIfAbsent(Math.floorMod(key.hashCode(), LOCK_STRIPES), k -> new Object());

        Path generatedPath = null;
        synchronized (lock) {
            Optional<Path> recheck = cacheService.getCachedFile(attachment.getId(), version, widthBucket, targetFormat, quality);
            if (recheck.isPresent()) {
                generatedPath = recheck.get();
            } else {
                generatedPath = generateAndCache(attachment, widthBucket, targetFormat, settings);
            }
        }

        if (generatedPath != null) {
            streamCachedFile(generatedPath, targetFormat, resp, "MISS");
        } else {
            streamOriginal(attachment, resp, "FALLBACK");
        }
    }

    private Path generateAndCache(
            Attachment attachment,
            int widthBucket,
            ImageFormat requestedFormat,
            OptimizerSettings settings) {
        Path tempSrc = null;
        try {
            tempSrc = Files.createTempFile("imgopt-src-", ".bin");
            try (InputStream in = attachmentManager.getAttachmentData(attachment);
                 OutputStream out = Files.newOutputStream(tempSrc)) {
                if (in == null) {
                    return null;
                }
                long copied = copyBounded(in, out, settings.getMaxInputBytes() + 1L);
                if (copied <= 0 || copied > settings.getMaxInputBytes()) {
                    return null;
                }
            }

            ImageHeaderInfo header = inspector.inspect(tempSrc, settings.getMaxInputBytes());
            if (!header.isEligibleForProcessing(
                    settings.getMaxDimensionPx(),
                    settings.getMaxTotalPixels(),
                    settings.getMaxInputBytes())) {
                return null;
            }

            // Note: WebP natively preserves alpha; JPEG fallback uses white background flattening in vips
            Optional<VipsImageProcessor.ProcessedImage> previewOpt =
                    vipsProcessor.generatePreview(tempSrc, header, widthBucket, requestedFormat, settings);
            if (previewOpt.isEmpty()) {
                return null;
            }

            byte[] previewBytes = previewOpt.get().getBytes();
            if (previewBytes.length == 0) {
                return null;
            }

            // If preview is somehow larger than original and image was already smaller than bucket, skip caching
            if (header.getWidth() <= widthBucket && previewBytes.length >= header.getFileSizeBytes()) {
                return null;
            }

            return cacheService.putCachedFile(
                    attachment.getId(),
                    attachment.getVersion(),
                    widthBucket,
                    requestedFormat,
                    settings.getPreviewQuality(),
                    previewBytes);
        } catch (Exception e) {
            log.warn("Preview generation error for attachment {}: {}", attachment.getId(), e.getMessage());
            return null;
        } finally {
            if (tempSrc != null) {
                try {
                    Files.deleteIfExists(tempSrc);
                } catch (IOException ignored) {
                    // ignore
                }
            }
        }
    }

    private void streamCachedFile(Path file, ImageFormat format, HttpServletResponse resp, String cacheStatus)
            throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            resp.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        long len = Files.size(file);
        resp.setContentType(format.getMimeType());
        resp.setContentLengthLong(len);
        resp.setHeader("X-ImgOpt-Cache", cacheStatus);
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS);
             OutputStream out = resp.getOutputStream()) {
            in.transferTo(out);
        }
    }

    private void streamOriginal(Attachment attachment, HttpServletResponse resp, String cacheStatus)
            throws IOException {
        String mediaType = attachment.getMediaType();
        if (mediaType == null || mediaType.isBlank()) {
            mediaType = "application/octet-stream";
        }
        resp.setHeader("Cache-Control", "private, max-age=3600");
        resp.setHeader("X-Content-Type-Options", "nosniff");
        resp.setHeader("Content-Security-Policy", "default-src 'none'; sandbox");
        resp.setHeader("X-ImgOpt-Cache", cacheStatus);
        resp.setHeader("X-ImgOpt-Original-Size", Long.toString(attachment.getFileSize()));
        resp.setContentType(mediaType);
        if (attachment.getFileSize() > 0) {
            resp.setContentLengthLong(attachment.getFileSize());
        }
        try (InputStream in = attachmentManager.getAttachmentData(attachment);
             OutputStream out = resp.getOutputStream()) {
            if (in != null) {
                in.transferTo(out);
            }
        }
    }

    private static void applySecurityAndCacheHeaders(
            HttpServletResponse resp, String etag, long origSize, int widthBucket) {
        resp.setHeader("Cache-Control", "private, max-age=86400, immutable");
        resp.setHeader("ETag", etag);
        resp.setHeader("Vary", "Accept");
        resp.setHeader("X-Content-Type-Options", "nosniff");
        resp.setHeader("Content-Security-Policy", "default-src 'none'; sandbox");
        resp.setHeader("X-ImgOpt-Original-Size", Long.toString(origSize));
        resp.setHeader("X-ImgOpt-Preview-Width", Integer.toString(widthBucket));
    }

    private static int resolveWidthBucket(HttpServletRequest req, OptimizerSettings settings) {
        String mode = req.getParameter("mode");
        if ("1080p".equalsIgnoreCase(mode) || "lightbox".equalsIgnoreCase(mode)) {
            return settings.getPreviewLightboxWidth();
        }
        Long w = parsePositiveLong(req.getParameter("w"));
        if (w == null) {
            return settings.getPreviewMaxInlineWidth();
        }
        int clamped = (int) Math.min(w, 1920L);
        return OptimizerSettings.quantizeWidthBucket(clamped, 1920);
    }

    private static boolean etagMatches(String ifNoneMatch, String currentEtag) {
        if (ifNoneMatch == null || ifNoneMatch.isBlank() || currentEtag == null) {
            return false;
        }
        String normCurrent = stripWeakPrefix(currentEtag.trim());
        for (String token : ifNoneMatch.split(",")) {
            String t = token.trim();
            if ("*".equals(t)) {
                return true;
            }
            if (normCurrent.equals(stripWeakPrefix(t))) {
                return true;
            }
        }
        return false;
    }

    private static String stripWeakPrefix(String tag) {
        if (tag.startsWith("W/") || tag.startsWith("w/")) {
            return tag.substring(2).trim();
        }
        return tag;
    }

    private static ImageFormat resolveOutputFormat(HttpServletRequest req, Attachment attachment) {
        String fmtParam = req.getParameter("fmt");
        if (fmtParam != null && !"auto".equalsIgnoreCase(fmtParam)) {
            ImageFormat explicit = ImageFormat.fromFormatParam(fmtParam);
            if (explicit != null) {
                return explicit;
            }
        }
        String accept = req.getHeader("Accept");
        if (accept != null && accept.toLowerCase().contains("image/webp")) {
            return ImageFormat.WEBP;
        }
        return ImageFormat.JPEG;
    }

    private static Long parsePositiveLong(String s) {
        if (s == null || s.isBlank() || s.length() > 18) {
            return null;
        }
        try {
            long val = Long.parseLong(s.trim());
            return val > 0 ? val : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static long copyBounded(InputStream in, OutputStream out, long maxBytes) throws IOException {
        byte[] buf = new byte[STREAM_BUFFER_SIZE];
        long total = 0;
        int r;
        while ((r = in.read(buf)) != -1) {
            total += r;
            if (total > maxBytes) {
                return total;
            }
            out.write(buf, 0, r);
        }
        return total;
    }
}
