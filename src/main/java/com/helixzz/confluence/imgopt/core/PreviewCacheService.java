package com.helixzz.confluence.imgopt.core;

import com.helixzz.confluence.imgopt.config.OptimizerSettingsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Disk-backed LRU cache for generated preview images.
 * Uses SHA-256 sharded paths (immune to traversal), 0700 permissions, atomic moves, and bounded disk quota.
 */
public class PreviewCacheService {

    private static final Logger log = LoggerFactory.getLogger(PreviewCacheService.class);
    private static final long EVICTION_MIN_INTERVAL_MS = 120_000L;

    private final Path cacheRoot;
    private final OptimizerSettingsService settingsService;
    private final AtomicLong lastEvictionMs = new AtomicLong(0L);
    private final AtomicLong writesSinceEviction = new AtomicLong(0L);

    public PreviewCacheService(Path cacheRoot, OptimizerSettingsService settingsService) {
        this.cacheRoot = cacheRoot;
        this.settingsService = settingsService;
        ensureSecureDir(cacheRoot);
    }

    public static final class CacheStats {
        public final long fileCount;
        public final long totalBytes;

        public CacheStats(long fileCount, long totalBytes) {
            this.fileCount = fileCount;
            this.totalBytes = totalBytes;
        }
    }

    public Optional<Path> getCachedFile(long attachmentId, int version, int widthBucket,
                                        ImageFormat format, int quality) {
        Path p = resolvePath(attachmentId, version, widthBucket, format, quality);
        if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try {
            // Touch mtime for LRU tracking (best effort)
            Files.setLastModifiedTime(p, FileTime.from(Instant.now()));
        } catch (IOException ignored) {
            // ignore
        }
        return Optional.of(p);
    }

    public Path putCachedFile(long attachmentId, int version, int widthBucket,
                              ImageFormat format, int quality, byte[] bytes) throws IOException {
        Path target = resolvePath(attachmentId, version, widthBucket, format, quality);
        Path parent = target.getParent();
        ensureSecureDir(parent);

        Path tmp = parent.resolve(".tmp-" + UUID.randomUUID());
        try {
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }

        maybeEvict();
        return target;
    }

    public CacheStats getStats() {
        if (!Files.isDirectory(cacheRoot)) {
            return new CacheStats(0, 0);
        }
        long count = 0;
        long bytes = 0;
        try (Stream<Path> walk = Files.walk(cacheRoot)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
                        && !p.getFileName().toString().startsWith(".tmp-")) {
                    count++;
                    bytes += Files.size(p);
                }
            }
        } catch (Exception e) {
            log.debug("Failed computing preview cache stats: {}", e.getMessage());
        }
        return new CacheStats(count, bytes);
    }

    public long clearAll() {
        long deleted = 0;
        if (!Files.isDirectory(cacheRoot)) {
            return 0;
        }
        try (Stream<Path> walk = Files.walk(cacheRoot)) {
            List<Path> files = walk
                    .filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .toList();
            for (Path f : files) {
                if (Files.deleteIfExists(f)) {
                    deleted++;
                }
            }
        } catch (Exception e) {
            log.warn("Error clearing preview cache: {}", e.getMessage());
        }
        return deleted;
    }

    public void evictIfOverQuota() {
        long maxBytes = settingsService.getSettings().getCacheMaxBytes();
        long targetBytes = (long) (maxBytes * 0.85);
        if (!Files.isDirectory(cacheRoot)) {
            return;
        }
        List<FileEntry> entries = new ArrayList<>();
        long total = 0;
        try (Stream<Path> walk = Files.walk(cacheRoot)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
                        && !p.getFileName().toString().startsWith(".tmp-")) {
                    long sz = Files.size(p);
                    long mtime = Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS).toMillis();
                    entries.add(new FileEntry(p, sz, mtime));
                    total += sz;
                }
            }
        } catch (Exception e) {
            log.debug("Error scanning cache for LRU eviction: {}", e.getMessage());
            return;
        }

        if (total <= maxBytes) {
            return;
        }

        entries.sort(Comparator.comparingLong(e -> e.mtime));
        int removed = 0;
        for (FileEntry entry : entries) {
            if (total <= targetBytes) {
                break;
            }
            try {
                if (Files.deleteIfExists(entry.path)) {
                    total -= entry.size;
                    removed++;
                }
            } catch (IOException ignored) {
                // ignore
            }
        }
        if (removed > 0) {
            log.info("Evicted {} cached preview files; remaining cache bytes={}", removed, total);
        }
    }

    private void maybeEvict() {
        long count = writesSinceEviction.incrementAndGet();
        long now = System.currentTimeMillis();
        long last = lastEvictionMs.get();
        if ((count >= 25 || (now - last) >= EVICTION_MIN_INTERVAL_MS)
                && lastEvictionMs.compareAndSet(last, now)) {
            writesSinceEviction.set(0);
            evictIfOverQuota();
        }
    }

    Path resolvePath(long attachmentId, int version, int widthBucket, ImageFormat format, int quality) {
        String key = attachmentId + ":" + version + ":" + widthBucket + ":" + format.getExtension() + ":q" + quality;
        String hash = sha256Hex(key);
        return cacheRoot
                .resolve(hash.substring(0, 2))
                .resolve(hash.substring(2, 4))
                .resolve(hash + "." + format.getExtension());
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void ensureSecureDir(Path dir) {
        try {
            Files.createDirectories(dir);
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        } catch (Exception ignored) {
            // ignore
        }
    }

    private static final class FileEntry {
        final Path path;
        final long size;
        final long mtime;

        FileEntry(Path path, long size, long mtime) {
            this.path = path;
            this.size = size;
            this.mtime = mtime;
        }
    }
}
