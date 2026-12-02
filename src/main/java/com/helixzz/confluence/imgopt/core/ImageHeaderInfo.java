package com.helixzz.confluence.imgopt.core;

/**
 * Result of zero-decode image header inspection.
 */
public final class ImageHeaderInfo {

    private final ImageFormat format;
    private final int width;
    private final int height;
    private final boolean animated;
    private final boolean hasAlphaChannelHint;
    private final boolean hasTrnsChunk;
    private final long fileSizeBytes;
    private final String rejectReason;

    private ImageHeaderInfo(
            ImageFormat format,
            int width,
            int height,
            boolean animated,
            boolean hasAlphaChannelHint,
            boolean hasTrnsChunk,
            long fileSizeBytes,
            String rejectReason) {
        this.format = format;
        this.width = width;
        this.height = height;
        this.animated = animated;
        this.hasAlphaChannelHint = hasAlphaChannelHint;
        this.hasTrnsChunk = hasTrnsChunk;
        this.fileSizeBytes = fileSizeBytes;
        this.rejectReason = rejectReason;
    }

    public static ImageHeaderInfo valid(
            ImageFormat format,
            int width,
            int height,
            boolean animated,
            boolean hasAlphaChannelHint,
            boolean hasTrnsChunk,
            long fileSizeBytes) {
        return new ImageHeaderInfo(format, width, height, animated, hasAlphaChannelHint, hasTrnsChunk, fileSizeBytes, null);
    }

    public static ImageHeaderInfo rejected(ImageFormat format, long fileSizeBytes, String reason) {
        return new ImageHeaderInfo(format, 0, 0, false, false, false, fileSizeBytes, reason);
    }

    public ImageFormat getFormat() { return format; }
    public int getWidth() { return width; }
    public int getHeight() { return height; }
    public long getTotalPixels() { return (long) width * (long) height; }
    public boolean isAnimated() { return animated; }
    public boolean hasAlphaChannelHint() { return hasAlphaChannelHint; }
    public boolean hasTrnsChunk() { return hasTrnsChunk; }
    public long getFileSizeBytes() { return fileSizeBytes; }
    public String getRejectReason() { return rejectReason; }

    public boolean isEligibleForProcessing(int maxDimensionPx, long maxTotalPixels, long maxInputBytes) {
        if (rejectReason != null || !format.isSupported()) {
            return false;
        }
        if (animated) {
            return false;
        }
        if (fileSizeBytes <= 0 || fileSizeBytes > maxInputBytes) {
            return false;
        }
        if (width <= 0 || height <= 0 || width > maxDimensionPx || height > maxDimensionPx) {
            return false;
        }
        return getTotalPixels() <= maxTotalPixels;
    }
}
