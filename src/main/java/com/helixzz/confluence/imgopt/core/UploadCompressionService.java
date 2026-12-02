package com.helixzz.confluence.imgopt.core;

import com.helixzz.confluence.imgopt.config.OptimizerSettings;
import com.helixzz.confluence.imgopt.config.OptimizerSettingsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;

/**
 * Coordinates zero-decode validation, dimension-preserving compression, savings threshold check,
 * filename extension updates, and fail-open passthrough for uploaded images.
 */
public class UploadCompressionService {

    private static final Logger log = LoggerFactory.getLogger(UploadCompressionService.class);
    private static final int MIN_COMPRESSIBLE_BYTES = 16 * 1024; // skip tiny icons < 16 KB

    private final ImageHeaderInspector inspector;
    private final DiagramAttachmentDetector diagramDetector;
    private final VipsImageProcessor vipsProcessor;
    private final OptimizerSettingsService settingsService;

    public UploadCompressionService(
            ImageHeaderInspector inspector,
            DiagramAttachmentDetector diagramDetector,
            VipsImageProcessor vipsProcessor,
            OptimizerSettingsService settingsService) {
        this.inspector = inspector;
        this.diagramDetector = diagramDetector;
        this.vipsProcessor = vipsProcessor;
        this.settingsService = settingsService;
    }

    public static final class CompressionOutcome {
        private final boolean compressed;
        private final byte[] bytes;
        private final String fileName;
        private final String contentType;
        private final long originalBytes;
        private final long finalBytes;

        private CompressionOutcome(boolean compressed, byte[] bytes, String fileName,
                                   String contentType, long originalBytes, long finalBytes) {
            this.compressed = compressed;
            this.bytes = bytes;
            this.fileName = fileName;
            this.contentType = contentType;
            this.originalBytes = originalBytes;
            this.finalBytes = finalBytes;
        }

        public static CompressionOutcome unchanged(byte[] bytes, String fileName, String contentType) {
            long len = bytes == null ? 0 : bytes.length;
            return new CompressionOutcome(false, bytes, fileName, contentType, len, len);
        }

        public static CompressionOutcome compressed(byte[] bytes, String fileName, String contentType, long originalBytes) {
            return new CompressionOutcome(true, bytes, fileName, contentType, originalBytes, bytes.length);
        }

        public boolean isCompressed() { return compressed; }
        public byte[] getBytes() { return bytes; }
        public String getFileName() { return fileName; }
        public String getContentType() { return contentType; }
        public long getOriginalBytes() { return originalBytes; }
        public long getFinalBytes() { return finalBytes; }
    }

    public CompressionOutcome maybeCompress(byte[] originalBytes, String originalFileName, String originalContentType) {
        OptimizerSettings settings = settingsService.getSettings();
        if (!settings.isUploadCompressionEnabled()) {
            return CompressionOutcome.unchanged(originalBytes, originalFileName, originalContentType);
        }
        if (originalBytes == null || originalBytes.length < MIN_COMPRESSIBLE_BYTES
                || originalBytes.length > settings.getMaxInputBytes()) {
            return CompressionOutcome.unchanged(originalBytes, originalFileName, originalContentType);
        }

        ImageHeaderInfo header = inspector.inspectBytes(originalBytes, settings.getMaxInputBytes());
        if (!header.isEligibleForProcessing(
                settings.getMaxDimensionPx(),
                settings.getMaxTotalPixels(),
                settings.getMaxInputBytes())) {
            log.debug("Skipping upload compression for {}: format={}, animated={}, reason={}",
                    originalFileName, header.getFormat(), header.isAnimated(), header.getRejectReason());
            return CompressionOutcome.unchanged(originalBytes, originalFileName, originalContentType);
        }

        if (diagramDetector != null
                && (diagramDetector.isProtectedDiagramByName(originalFileName, originalContentType, null)
                    || (header.getFormat() == ImageFormat.PNG && diagramDetector.hasEmbeddedDiagramMetadata(originalBytes)))) {
            log.debug("Skipping upload compression for protected diagram image {}", originalFileName);
            return CompressionOutcome.unchanged(originalBytes, originalFileName, originalContentType);
        }

        Optional<VipsImageProcessor.ProcessedImage> processedOpt =
                vipsProcessor.compressForUpload(originalBytes, header, settings);
        if (processedOpt.isEmpty()) {
            return CompressionOutcome.unchanged(originalBytes, originalFileName, originalContentType);
        }

        VipsImageProcessor.ProcessedImage processed = processedOpt.get();
        byte[] outBytes = processed.getBytes();
        long maxAllowedResult = (long) (originalBytes.length * (100.0 - settings.getUploadMinSavingsPercent()) / 100.0);
        if (outBytes.length == 0 || outBytes.length > maxAllowedResult) {
            log.debug("Keeping original upload {} (orig={}B, re-encoded={}B did not save {}%)",
                    originalFileName, originalBytes.length, outBytes.length, settings.getUploadMinSavingsPercent());
            return CompressionOutcome.unchanged(originalBytes, originalFileName, originalContentType);
        }

        String updatedName = replaceImageExtension(originalFileName, processed.getFormat().getExtension());
        log.info("Compressed uploaded image {} ({}x{}, {}B -> {}B, -{}%, format={}->{})",
                originalFileName,
                header.getWidth(), header.getHeight(),
                originalBytes.length, outBytes.length,
                Math.round((1.0 - (double) outBytes.length / originalBytes.length) * 100.0),
                header.getFormat(), processed.getFormat());

        return CompressionOutcome.compressed(
                outBytes,
                updatedName,
                processed.getFormat().getMimeType(),
                originalBytes.length);
    }

    public static String replaceImageExtension(String fileName, String newExt) {
        if (fileName == null || fileName.isBlank() || newExt == null || newExt.isBlank()) {
            return fileName;
        }
        int dot = fileName.lastIndexOf('.');
        if (dot > 0 && dot < fileName.length() - 1) {
            String ext = fileName.substring(dot + 1).toLowerCase();
            if ("png".equals(ext) || "jpg".equals(ext) || "jpeg".equals(ext) || "webp".equals(ext)) {
                return fileName.substring(0, dot + 1) + newExt;
            }
        }
        return fileName + "." + newExt;
    }
}
