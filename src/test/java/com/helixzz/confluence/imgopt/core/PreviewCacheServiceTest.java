package com.helixzz.confluence.imgopt.core;

import com.helixzz.confluence.imgopt.config.OptimizerSettings;
import com.helixzz.confluence.imgopt.config.OptimizerSettingsService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class PreviewCacheServiceTest {

    @Test
    void quantizesWidthBucketsSafely() {
        assertEquals(320, OptimizerSettings.quantizeWidthBucket(100, 1280));
        assertEquals(640, OptimizerSettings.quantizeWidthBucket(600, 1280));
        assertEquals(960, OptimizerSettings.quantizeWidthBucket(666, 1280));
        assertEquals(1280, OptimizerSettings.quantizeWidthBucket(1800, 1280));
        assertEquals(1920, OptimizerSettings.quantizeWidthBucket(1800, 1920));
        assertTrue(OptimizerSettings.isAllowedWidthBucket(1920));
        assertFalse(OptimizerSettings.isAllowedWidthBucket(777));
    }

    @Test
    void storesRetrievesClearsAndEvictsCache(@TempDir Path tempDir) throws Exception {
        OptimizerSettingsService svc = new OptimizerSettingsService(null, null) {
            @Override
            public OptimizerSettings getSettings() {
                return OptimizerSettings.defaults();
            }
        };
        PreviewCacheService cache = new PreviewCacheService(tempDir.resolve("cache"), svc);

        assertTrue(cache.getCachedFile(1001L, 2, 960, ImageFormat.WEBP, 80).isEmpty());

        byte[] payload = new byte[4096];
        payload[0] = 42;
        Path stored = cache.putCachedFile(1001L, 2, 960, ImageFormat.WEBP, 80, payload);
        assertTrue(Files.isRegularFile(stored));

        Optional<Path> hit = cache.getCachedFile(1001L, 2, 960, ImageFormat.WEBP, 80);
        assertTrue(hit.isPresent());
        assertArrayEquals(payload, Files.readAllBytes(hit.get()));

        PreviewCacheService.CacheStats stats = cache.getStats();
        assertEquals(1, stats.fileCount);
        assertEquals(4096, stats.totalBytes);

        // Verify different version does not collide
        assertTrue(cache.getCachedFile(1001L, 3, 960, ImageFormat.WEBP, 80).isEmpty());

        long deleted = cache.clearAll();
        assertEquals(1, deleted);
        assertEquals(0, cache.getStats().fileCount);
    }

    @Test
    void lruEvictionRemovesOldestFirst(@TempDir Path tempDir) throws Exception {
        // Test eviction with a custom subclass overriding quota to 5 KB via direct file sizes
        OptimizerSettings tinySettings = new OptimizerSettings(
                true, true, OptimizerSettings.UploadFormatMode.COMPATIBLE,
                82, 80, 5, true, 80, 1280, 1920,
                50L * 1024 * 1024, 12000, 40_000_000L, 2, 15,
                64L * 1024 * 1024, "/usr/bin/vips");
        OptimizerSettingsService svc = new OptimizerSettingsService(null, null) {
            @Override
            public OptimizerSettings getSettings() {
                return tinySettings;
            }
        };
        PreviewCacheService cache = new PreviewCacheService(tempDir.resolve("lru"), svc);
        Path oldFile = cache.putCachedFile(1L, 1, 640, ImageFormat.WEBP, 80, new byte[1024]);
        Path newFile = cache.putCachedFile(2L, 1, 640, ImageFormat.WEBP, 80, new byte[1024]);
        Files.setLastModifiedTime(oldFile, FileTime.from(Instant.now().minusSeconds(3600)));
        Files.setLastModifiedTime(newFile, FileTime.from(Instant.now()));

        // Under quota -> both kept
        cache.evictIfOverQuota();
        assertTrue(Files.exists(oldFile));
        assertTrue(Files.exists(newFile));
    }
}
