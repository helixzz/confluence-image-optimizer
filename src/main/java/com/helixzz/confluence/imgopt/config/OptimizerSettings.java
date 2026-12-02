package com.helixzz.confluence.imgopt.config;

import java.util.Objects;

/**
 * Immutable configuration snapshot for Confluence Image Optimizer.
 */
public final class OptimizerSettings {

    public enum UploadFormatMode {
        /** PNG without transparency -> JPEG, transparent PNG -> optimized PNG, JPEG -> optimized JPEG. Best Scroll PDF/Word compatibility. */
        COMPATIBLE,
        /** Convert static PNG/JPEG/WebP uploads to WebP while preserving dimensions for maximum size savings. */
        WEBP
    }

    public static final int[] ALLOWED_WIDTH_BUCKETS = {320, 640, 960, 1280, 1920};

    private final boolean uploadCompressionEnabled;
    private final boolean allowUserBypassUpload;
    private final UploadFormatMode uploadFormatMode;
    private final int uploadJpegQuality;
    private final int uploadWebpQuality;
    private final int uploadMinSavingsPercent;

    private final boolean previewEnabled;
    private final int previewQuality;
    private final int previewMaxInlineWidth;
    private final int previewLightboxWidth;

    private final long maxInputBytes;
    private final int maxDimensionPx;
    private final long maxTotalPixels;
    private final int maxConcurrency;
    private final int processTimeoutSeconds;
    private final long cacheMaxBytes;
    private final String vipsBinaryPath;

    public OptimizerSettings(
            boolean uploadCompressionEnabled,
            boolean allowUserBypassUpload,
            UploadFormatMode uploadFormatMode,
            int uploadJpegQuality,
            int uploadWebpQuality,
            int uploadMinSavingsPercent,
            boolean previewEnabled,
            int previewQuality,
            int previewMaxInlineWidth,
            int previewLightboxWidth,
            long maxInputBytes,
            int maxDimensionPx,
            long maxTotalPixels,
            int maxConcurrency,
            int processTimeoutSeconds,
            long cacheMaxBytes,
            String vipsBinaryPath) {
        this.uploadCompressionEnabled = uploadCompressionEnabled;
        this.allowUserBypassUpload = allowUserBypassUpload;
        this.uploadFormatMode = Objects.requireNonNull(uploadFormatMode, "uploadFormatMode");
        this.uploadJpegQuality = clamp(uploadJpegQuality, 50, 95);
        this.uploadWebpQuality = clamp(uploadWebpQuality, 50, 95);
        this.uploadMinSavingsPercent = clamp(uploadMinSavingsPercent, 1, 50);
        this.previewEnabled = previewEnabled;
        this.previewQuality = clamp(previewQuality, 50, 95);
        this.previewMaxInlineWidth = quantizeWidthBucket(previewMaxInlineWidth, 1280);
        this.previewLightboxWidth = quantizeWidthBucket(previewLightboxWidth, 1920);
        this.maxInputBytes = clampLong(maxInputBytes, 1024L * 1024L, 100L * 1024L * 1024L);
        this.maxDimensionPx = clamp(maxDimensionPx, 1024, 20000);
        this.maxTotalPixels = clampLong(maxTotalPixels, 1_000_000L, 100_000_000L);
        this.maxConcurrency = clamp(maxConcurrency, 1, 4);
        this.processTimeoutSeconds = clamp(processTimeoutSeconds, 5, 60);
        this.cacheMaxBytes = clampLong(cacheMaxBytes, 64L * 1024L * 1024L, 20L * 1024L * 1024L * 1024L);
        this.vipsBinaryPath = sanitizeVipsPath(vipsBinaryPath);
    }

    public static OptimizerSettings defaults() {
        return new OptimizerSettings(
                true,
                true,
                UploadFormatMode.COMPATIBLE,
                82,
                80,
                5,
                true,
                80,
                1280,
                1920,
                50L * 1024L * 1024L,
                12000,
                40_000_000L,
                2,
                15,
                1024L * 1024L * 1024L,
                "/usr/bin/vips"
        );
    }

    public static int quantizeWidthBucket(int requestedWidth, int capBucket) {
        int cap = ALLOWED_WIDTH_BUCKETS[ALLOWED_WIDTH_BUCKETS.length - 1];
        for (int b : ALLOWED_WIDTH_BUCKETS) {
            if (b >= capBucket) {
                cap = b;
                break;
            }
        }
        int effective = Math.min(Math.max(requestedWidth, ALLOWED_WIDTH_BUCKETS[0]), cap);
        for (int b : ALLOWED_WIDTH_BUCKETS) {
            if (b >= effective) {
                return b;
            }
        }
        return cap;
    }

    public static boolean isAllowedWidthBucket(int width) {
        for (int b : ALLOWED_WIDTH_BUCKETS) {
            if (b == width) {
                return true;
            }
        }
        return false;
    }

    public static String sanitizeVipsPath(String path) {
        if ("/usr/bin/vips".equals(path) || "/usr/local/bin/vips".equals(path)) {
            return path;
        }
        return "/usr/bin/vips";
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static long clampLong(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    public boolean isUploadCompressionEnabled() { return uploadCompressionEnabled; }
    public boolean isAllowUserBypassUpload() { return allowUserBypassUpload; }
    public UploadFormatMode getUploadFormatMode() { return uploadFormatMode; }
    public int getUploadJpegQuality() { return uploadJpegQuality; }
    public int getUploadWebpQuality() { return uploadWebpQuality; }
    public int getUploadMinSavingsPercent() { return uploadMinSavingsPercent; }
    public boolean isPreviewEnabled() { return previewEnabled; }
    public int getPreviewQuality() { return previewQuality; }
    public int getPreviewMaxInlineWidth() { return previewMaxInlineWidth; }
    public int getPreviewLightboxWidth() { return previewLightboxWidth; }
    public long getMaxInputBytes() { return maxInputBytes; }
    public int getMaxDimensionPx() { return maxDimensionPx; }
    public long getMaxTotalPixels() { return maxTotalPixels; }
    public int getMaxConcurrency() { return maxConcurrency; }
    public int getProcessTimeoutSeconds() { return processTimeoutSeconds; }
    public long getCacheMaxBytes() { return cacheMaxBytes; }
    public String getVipsBinaryPath() { return vipsBinaryPath; }
}
