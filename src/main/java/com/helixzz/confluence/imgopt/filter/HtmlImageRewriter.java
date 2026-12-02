package com.helixzz.confluence.imgopt.filter;

import com.helixzz.confluence.imgopt.config.OptimizerSettings;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Safely rewrites embedded attachment images in Confluence view-page HTML using Jsoup.
 * Adds loading="lazy" decoding="async", swaps src to adaptive preview endpoint,
 * and preserves original src in data-imgopt-orig-src for explicit "Load Original".
 */
public class HtmlImageRewriter {

    private static final Pattern ATTACHMENT_SRC_PATTERN = Pattern.compile(
            "^(?:[^\"'<>]*?)/download/attachments/\\d+/[^\"'<>]+$");
    private static final Pattern STYLE_WIDTH_PATTERN = Pattern.compile(
            "(?:^|;)\\s*width\\s*:\\s*(\\d+(?:\\.\\d+)?)px", Pattern.CASE_INSENSITIVE);
    private static final Pattern STYLE_HEIGHT_PATTERN = Pattern.compile(
            "(?:^|;)\\s*height\\s*:\\s*(\\d+(?:\\.\\d+)?)px", Pattern.CASE_INSENSITIVE);
    private static final Pattern POSITIVE_INT = Pattern.compile("^\\d{1,18}$");

    public static final class RewriteOutcome {
        public final String html;
        public final int rewrittenCount;

        public RewriteOutcome(String html, int rewrittenCount) {
            this.html = html;
            this.rewrittenCount = rewrittenCount;
        }
    }

    public RewriteOutcome rewritePageHtml(String html, String contextPath, OptimizerSettings settings) {
        if (html == null || html.isEmpty() || !html.contains("confluence-embedded-image")) {
            return new RewriteOutcome(html, 0);
        }

        Document doc = Jsoup.parse(html);
        doc.outputSettings().prettyPrint(false);

        // Only rewrite images inside the main rendered page content area (never nav/header/editor)
        Elements images = doc.select(
                "#main-content img.confluence-embedded-image[data-linked-resource-type=attachment], "
                        + ".wiki-content img.confluence-embedded-image[data-linked-resource-type=attachment]");

        if (images.isEmpty()) {
            return new RewriteOutcome(html, 0);
        }

        String ctx = (contextPath == null) ? "" : contextPath;
        int rewritten = 0;

        for (Element img : images) {
            if (img.hasAttr("data-imgopt-rewritten")) {
                continue;
            }
            String contentType = img.attr("data-linked-resource-content-type").toLowerCase();
            if (!isOptimizableMimeType(contentType)) {
                // Still safe to lazy-load GIFs/others without altering src
                if (!img.hasAttr("loading")) {
                    img.attr("loading", "lazy");
                }
                continue;
            }

            String attId = img.attr("data-linked-resource-id").trim();
            if (!POSITIVE_INT.matcher(attId).matches()) {
                continue;
            }
            String version = img.attr("data-linked-resource-version").trim();
            if (!POSITIVE_INT.matcher(version).matches()) {
                version = "1";
            }

            String origSrc = img.attr("src").trim();
            String dataImgSrc = img.attr("data-image-src").trim();

            // Always apply lazy loading & async decoding
            img.attr("loading", "lazy");
            img.attr("decoding", "async");

            // Only rewrite src when currently pointing to full /download/attachments/...
            if (!ATTACHMENT_SRC_PATTERN.matcher(origSrc).matches()) {
                // e.g. already a /download/thumbnails/... image; still annotate for lightbox 1080p
                if (ATTACHMENT_SRC_PATTERN.matcher(dataImgSrc).matches()) {
                    img.attr("data-imgopt-orig-src", dataImgSrc);
                    img.attr("data-imgopt-lightbox-w", Integer.toString(settings.getPreviewLightboxWidth()));
                    img.attr("data-imgopt-rewritten", "thumb");
                    rewritten++;
                }
                continue;
            }

            int widthBucket = computeTargetWidthBucket(img, settings.getPreviewMaxInlineWidth());
            String previewUrl = ctx + "/plugins/servlet/img-opt/preview?attachmentId=" + attId
                    + "&v=" + version
                    + "&w=" + widthBucket;

            img.attr("src", previewUrl);
            img.attr("data-imgopt-orig-src", !dataImgSrc.isEmpty() ? dataImgSrc : origSrc);
            img.attr("data-imgopt-preview-w", Integer.toString(widthBucket));
            img.attr("data-imgopt-lightbox-w", Integer.toString(settings.getPreviewLightboxWidth()));
            img.attr("data-imgopt-rewritten", "1");
            rewritten++;
        }

        if (rewritten == 0) {
            return new RewriteOutcome(html, 0);
        }
        return new RewriteOutcome(doc.outerHtml(), rewritten);
    }

    static int computeTargetWidthBucket(Element img, int maxInlineWidth) {
        int displayWidth = parseDimension(img.attr("width"));
        if (displayWidth <= 0) {
            displayWidth = parseStylePx(img.attr("style"), STYLE_WIDTH_PATTERN);
        }
        if (displayWidth > 0) {
            // 2x Retina target capped by maxInlineWidth
            int target = Math.min(displayWidth * 2, maxInlineWidth);
            return OptimizerSettings.quantizeWidthBucket(target, maxInlineWidth);
        }

        int displayHeight = parseDimension(img.attr("height"));
        if (displayHeight <= 0) {
            displayHeight = parseStylePx(img.attr("style"), STYLE_HEIGHT_PATTERN);
        }
        if (displayHeight > 0) {
            // Estimate width assuming landscape aspect ratio up to ~1.8x, then 2x Retina
            int estimated = (int) Math.round(displayHeight * 1.8 * 2.0);
            int target = Math.min(estimated, maxInlineWidth);
            return OptimizerSettings.quantizeWidthBucket(target, maxInlineWidth);
        }

        return OptimizerSettings.quantizeWidthBucket(maxInlineWidth, maxInlineWidth);
    }

    private static boolean isOptimizableMimeType(String contentType) {
        return "image/jpeg".equals(contentType)
                || "image/jpg".equals(contentType)
                || "image/png".equals(contentType)
                || "image/webp".equals(contentType);
    }

    private static int parseDimension(String raw) {
        if (raw == null || raw.isBlank()) {
            return -1;
        }
        String s = raw.trim().toLowerCase();
        if (s.endsWith("px")) {
            s = s.substring(0, s.length() - 2).trim();
        }
        try {
            double v = Double.parseDouble(s);
            return (v > 0 && v < 20000) ? (int) Math.round(v) : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static int parseStylePx(String style, Pattern pat) {
        if (style == null || style.isBlank()) {
            return -1;
        }
        Matcher m = pat.matcher(style);
        if (m.find()) {
            try {
                return (int) Math.round(Double.parseDouble(m.group(1)));
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        return -1;
    }
}
