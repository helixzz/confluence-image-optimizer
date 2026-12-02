package com.helixzz.confluence.imgopt.core;

/**
 * Supported static raster image formats after strict magic-byte verification.
 */
public enum ImageFormat {
    JPEG("jpg", "image/jpeg"),
    PNG("png", "image/png"),
    WEBP("webp", "image/webp"),
    UNSUPPORTED("", "application/octet-stream");

    private final String extension;
    private final String mimeType;

    ImageFormat(String extension, String mimeType) {
        this.extension = extension;
        this.mimeType = mimeType;
    }

    public String getExtension() {
        return extension;
    }

    public String getMimeType() {
        return mimeType;
    }

    public boolean isSupported() {
        return this != UNSUPPORTED;
    }

    public static ImageFormat fromFormatParam(String param) {
        if (param == null) {
            return null;
        }
        return switch (param.toLowerCase()) {
            case "webp" -> WEBP;
            case "jpg", "jpeg" -> JPEG;
            case "png" -> PNG;
            default -> null;
        };
    }
}
