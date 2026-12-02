package com.helixzz.confluence.imgopt.core;

import com.helixzz.confluence.imgopt.config.OptimizerSettings;
import com.helixzz.confluence.imgopt.config.OptimizerSettingsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Sandboxed libvips CLI image processor.
 * Enforces:
 * - Absolute whitelisted binary path (no shell)
 * - UUID-only isolated 0700 temp directories (prevents libvips [option] filename injection)
 * - Minimal environment with VIPS_BLOCK_UNTRUSTED=1, VIPS_CONCURRENCY=1, VIPS_DISC_THRESHOLD=10m
 * - Global Semaphore concurrency cap + hard timeout with process-tree kill
 * - nice + choom (+500 OOM score) + prlimit resource caps to protect Confluence JVM
 */
public class VipsImageProcessor {

    private static final Logger log = LoggerFactory.getLogger(VipsImageProcessor.class);

    private static final Path NICE_BIN = Paths.get("/usr/bin/nice");
    private static final Path CHOOM_BIN = Paths.get("/usr/bin/choom");
    private static final Path PRLIMIT_BIN = Paths.get("/usr/bin/prlimit");
    private static final Path VIPSHEADER_BIN = Paths.get("/usr/bin/vipsheader");
    private static final long FSIZE_LIMIT_BYTES = 268_435_456L; // 256 MB (handles 40MP uncompressed vips temp disc)
    private static final int NOFILE_LIMIT = 128;
    private static final long PERMIT_WAIT_SECONDS = 2L;

    private final Path workRootDir;
    private final OptimizerSettingsService settingsService;
    private volatile Semaphore semaphore;
    private volatile int semaphoreCapacity;
    private final AtomicInteger opsSinceSweep = new AtomicInteger(0);

    public VipsImageProcessor(Path workRootDir, OptimizerSettingsService settingsService) {
        this.workRootDir = workRootDir;
        this.settingsService = settingsService;
        int cap = settingsService.getSettings().getMaxConcurrency();
        this.semaphore = new Semaphore(cap, true);
        this.semaphoreCapacity = cap;
        ensureSecureDir(workRootDir);
        cleanupOrphanWorkDirs();
    }

    public static final class ProcessedImage {
        private final byte[] bytes;
        private final ImageFormat format;

        public ProcessedImage(byte[] bytes, ImageFormat format) {
            this.bytes = bytes;
            this.format = format;
        }

        public byte[] getBytes() { return bytes; }
        public ImageFormat getFormat() { return format; }
    }

    public static final class EnvironmentStatus {
        public final boolean vipsAvailable;
        public final String vipsVersion;
        public final boolean choomAvailable;
        public final boolean prlimitAvailable;
        public final boolean niceAvailable;

        public EnvironmentStatus(boolean vipsAvailable, String vipsVersion,
                                 boolean choomAvailable, boolean prlimitAvailable, boolean niceAvailable) {
            this.vipsAvailable = vipsAvailable;
            this.vipsVersion = vipsVersion;
            this.choomAvailable = choomAvailable;
            this.prlimitAvailable = prlimitAvailable;
            this.niceAvailable = niceAvailable;
        }
    }

    public EnvironmentStatus checkEnvironment() {
        OptimizerSettings settings = settingsService.getSettings();
        Path vipsPath = Paths.get(settings.getVipsBinaryPath());
        boolean vipsOk = isExecutableBinary(vipsPath);
        String version = "unavailable";
        if (vipsOk) {
            try {
                ExecResult res = runRaw(List.of(vipsPath.toString(), "--version"), workRootDir, 5);
                if (res.exitCode == 0 && !res.stdout.isBlank()) {
                    version = res.stdout.trim();
                } else {
                    vipsOk = false;
                }
            } catch (Exception e) {
                vipsOk = false;
                version = "error: " + e.getMessage();
            }
        }
        return new EnvironmentStatus(
                vipsOk,
                version,
                isExecutableBinary(CHOOM_BIN),
                isExecutableBinary(PRLIMIT_BIN),
                isExecutableBinary(NICE_BIN)
        );
    }

    /**
     * Re-encodes an uploaded image while strictly preserving its original pixel dimensions.
     */
    public Optional<ProcessedImage> compressForUpload(
            byte[] inputBytes,
            ImageHeaderInfo header,
            OptimizerSettings settings) {
        if (!acquirePermit(settings)) {
            log.debug("Upload compression skipped: concurrency limit reached");
            return Optional.empty();
        }
        Path taskDir = null;
        try {
            taskDir = createTaskDir();
            Path inFile = taskDir.resolve("in." + header.getFormat().getExtension());
            Files.write(inFile, inputBytes);

            int timeout = settings.getProcessTimeoutSeconds();
            Path vipsBin = Paths.get(settings.getVipsBinaryPath());
            if (!isExecutableBinary(vipsBin)) {
                log.warn("Configured vips binary is not executable: {}", vipsBin);
                return Optional.empty();
            }

            if (settings.getUploadFormatMode() == OptimizerSettings.UploadFormatMode.WEBP) {
                Path outFile = taskDir.resolve("out.webp");
                String outSpec = outFile.toString() + "[Q=" + settings.getUploadWebpQuality() + ",effort=4,keep=icc]";
                ExecResult r = runVips(vipsBin, List.of("autorot", inFile.toString(), outSpec), taskDir, timeout);
                if (r.exitCode == 0 && Files.isRegularFile(outFile, LinkOption.NOFOLLOW_LINKS)) {
                    return Optional.of(new ProcessedImage(Files.readAllBytes(outFile), ImageFormat.WEBP));
                }
                log.debug("vips WEBP upload compress failed (code={}): {}", r.exitCode, r.stderr);
                return Optional.empty();
            }

            // COMPATIBLE mode (best Scroll PDF / Word Exporter compatibility)
            if (header.getFormat() == ImageFormat.PNG) {
                boolean hasRealAlpha = header.hasTrnsChunk();
                if (!hasRealAlpha && header.hasAlphaChannelHint()) {
                    hasRealAlpha = detectRealAlpha(vipsBin, inFile, taskDir, timeout);
                }

                if (!hasRealAlpha) {
                    Path outFile = taskDir.resolve("out.jpg");
                    String outSpec = outFile.toString()
                            + "[Q=" + settings.getUploadJpegQuality()
                            + ",optimize_coding,interlace,keep=icc]";
                    List<String> args = header.hasAlphaChannelHint()
                            ? List.of("flatten", inFile.toString(), outSpec, "--background", "255 255 255")
                            : List.of("jpegsave", inFile.toString(), outFile.toString(),
                                    "--Q", Integer.toString(settings.getUploadJpegQuality()),
                                    "--optimize-coding", "--interlace", "--keep", "icc");
                    ExecResult r = runVips(vipsBin, args, taskDir, timeout);
                    if (r.exitCode == 0 && Files.isRegularFile(outFile, LinkOption.NOFOLLOW_LINKS)) {
                        return Optional.of(new ProcessedImage(Files.readAllBytes(outFile), ImageFormat.JPEG));
                    }
                    log.debug("vips PNG->JPEG compress failed (code={}): {}", r.exitCode, r.stderr);
                    return Optional.empty();
                } else {
                    Path outFile = taskDir.resolve("out.png");
                    ExecResult r = runVips(vipsBin, List.of(
                            "pngsave", inFile.toString(), outFile.toString(),
                            "--compression", "9", "--filter", "all", "--keep", "icc"), taskDir, timeout);
                    if (r.exitCode == 0 && Files.isRegularFile(outFile, LinkOption.NOFOLLOW_LINKS)) {
                        return Optional.of(new ProcessedImage(Files.readAllBytes(outFile), ImageFormat.PNG));
                    }
                    log.debug("vips transparent PNG compress failed (code={}): {}", r.exitCode, r.stderr);
                    return Optional.empty();
                }
            } else if (header.getFormat() == ImageFormat.JPEG) {
                Path outFile = taskDir.resolve("out.jpg");
                String outSpec = outFile.toString()
                        + "[Q=" + settings.getUploadJpegQuality()
                        + ",optimize_coding,interlace,keep=icc]";
                ExecResult r = runVips(vipsBin, List.of("autorot", inFile.toString(), outSpec), taskDir, timeout);
                if (r.exitCode == 0 && Files.isRegularFile(outFile, LinkOption.NOFOLLOW_LINKS)) {
                    return Optional.of(new ProcessedImage(Files.readAllBytes(outFile), ImageFormat.JPEG));
                }
                log.debug("vips JPEG compress failed (code={}): {}", r.exitCode, r.stderr);
                return Optional.empty();
            } else if (header.getFormat() == ImageFormat.WEBP) {
                Path outFile = taskDir.resolve("out.webp");
                String outSpec = outFile.toString()
                        + "[Q=" + settings.getUploadWebpQuality()
                        + ",effort=4,keep=icc]";
                ExecResult r = runVips(vipsBin, List.of("autorot", inFile.toString(), outSpec), taskDir, timeout);
                if (r.exitCode == 0 && Files.isRegularFile(outFile, LinkOption.NOFOLLOW_LINKS)) {
                    return Optional.of(new ProcessedImage(Files.readAllBytes(outFile), ImageFormat.WEBP));
                }
                return Optional.empty();
            }
            return Optional.empty();
        } catch (Exception e) {
            log.warn("Upload compression failed safely (fail-open): {}", e.getMessage());
            return Optional.empty();
        } finally {
            releasePermit();
            deleteQuietly(taskDir);
            maybeSweepOrphans();
        }
    }

    /**
     * Generates a downscaled preview image (never upscales) for viewing pages and lightbox.
     */
    public Optional<ProcessedImage> generatePreview(
            Path sourceTempFile,
            ImageHeaderInfo header,
            int widthBucket,
            ImageFormat outputFormat,
            OptimizerSettings settings) {
        if (!OptimizerSettings.isAllowedWidthBucket(widthBucket) || !outputFormat.isSupported()) {
            return Optional.empty();
        }
        if (!acquirePermit(settings)) {
            log.debug("Preview generation skipped: concurrency limit reached");
            return Optional.empty();
        }
        Path taskDir = null;
        try {
            taskDir = createTaskDir();
            // Copy into UUID-only filename with magic-verified extension inside taskDir
            Path inFile = taskDir.resolve("in." + header.getFormat().getExtension());
            Files.copy(sourceTempFile, inFile);

            Path vipsBin = Paths.get(settings.getVipsBinaryPath());
            if (!isExecutableBinary(vipsBin)) {
                return Optional.empty();
            }

            Path outFile = taskDir.resolve("out." + outputFormat.getExtension());
            int q = settings.getPreviewQuality();
            String outSpec;
            if (outputFormat == ImageFormat.WEBP) {
                outSpec = outFile.toString() + "[Q=" + q + ",effort=4,keep=icc]";
            } else if (outputFormat == ImageFormat.JPEG) {
                outSpec = outFile.toString() + "[Q=" + q + ",optimize_coding,interlace,background=255 255 255,keep=icc]";
            } else {
                outSpec = outFile.toString() + "[compression=6,keep=icc]";
            }

            ExecResult r = runVips(
                    vipsBin,
                    List.of("thumbnail", inFile.toString(), outSpec, Integer.toString(widthBucket), "--size", "down"),
                    taskDir,
                    settings.getProcessTimeoutSeconds());
            if (r.exitCode == 0 && Files.isRegularFile(outFile, LinkOption.NOFOLLOW_LINKS)) {
                return Optional.of(new ProcessedImage(Files.readAllBytes(outFile), outputFormat));
            }
            log.debug("vips preview generation failed (code={}): {}", r.exitCode, r.stderr);
            return Optional.empty();
        } catch (Exception e) {
            log.warn("Preview generation failed safely: {}", e.getMessage());
            return Optional.empty();
        } finally {
            releasePermit();
            deleteQuietly(taskDir);
            maybeSweepOrphans();
        }
    }

    private boolean detectRealAlpha(Path vipsBin, Path pngFile, Path taskDir, int timeoutSec) {
        try {
            if (!isExecutableBinary(VIPSHEADER_BIN)) {
                return true; // conservative: keep PNG if unable to inspect
            }
            ExecResult bandsRes = runWithLimits(
                    List.of(VIPSHEADER_BIN.toString(), "-f", "bands", pngFile.toString()),
                    taskDir,
                    Math.min(timeoutSec, 5));
            if (bandsRes.exitCode != 0) {
                return true;
            }
            int bands = Integer.parseInt(bandsRes.stdout.trim());
            if (bands != 2 && bands != 4) {
                return false;
            }
            Path alphaFile = taskDir.resolve("alpha.v");
            ExecResult ext = runVips(
                    vipsBin,
                    List.of("extract_band", pngFile.toString(), alphaFile.toString(), Integer.toString(bands - 1)),
                    taskDir,
                    Math.min(timeoutSec, 8));
            if (ext.exitCode != 0) {
                return true;
            }
            ExecResult minRes = runVips(
                    vipsBin,
                    List.of("min", alphaFile.toString()),
                    taskDir,
                    Math.min(timeoutSec, 5));
            if (minRes.exitCode != 0) {
                return true;
            }
            double minAlpha = Double.parseDouble(minRes.stdout.trim());
            return minAlpha < 254.5;
        } catch (Exception e) {
            log.debug("Alpha inspection fallback to preserving PNG: {}", e.getMessage());
            return true;
        }
    }

    private ExecResult runVips(Path vipsBin, List<String> vipsArgs, Path taskDir, int timeoutSec)
            throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add(vipsBin.toString());
        cmd.addAll(vipsArgs);
        return runWithLimits(cmd, taskDir, timeoutSec);
    }

    private ExecResult runWithLimits(List<String> innerCmd, Path taskDir, int timeoutSec)
            throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        if (isExecutableBinary(NICE_BIN)) {
            cmd.add(NICE_BIN.toString());
            cmd.add("-n");
            cmd.add("15");
        }
        if (isExecutableBinary(CHOOM_BIN)) {
            cmd.add(CHOOM_BIN.toString());
            cmd.add("-n");
            cmd.add("+500");
            cmd.add("--");
        }
        if (isExecutableBinary(PRLIMIT_BIN)) {
            cmd.add(PRLIMIT_BIN.toString());
            cmd.add("--cpu=" + timeoutSec);
            cmd.add("--fsize=" + FSIZE_LIMIT_BYTES);
            cmd.add("--nofile=" + NOFILE_LIMIT);
            cmd.add("--");
        }
        cmd.addAll(innerCmd);
        return runRaw(cmd, taskDir, timeoutSec);
    }

    private ExecResult runRaw(List<String> cmd, Path taskDir, int timeoutSec)
            throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(taskDir.toFile());
        Map<String, String> env = pb.environment();
        env.clear();
        env.put("PATH", "/usr/bin:/bin");
        env.put("VIPS_BLOCK_UNTRUSTED", "1");
        env.put("VIPS_CONCURRENCY", "1");
        env.put("VIPS_DISC_THRESHOLD", "10m");
        env.put("MALLOC_ARENA_MAX", "2");
        env.put("LC_ALL", "C");
        env.put("TMPDIR", taskDir.toString());

        Process proc = pb.start();
        StreamCollector outCollector = new StreamCollector(proc.getInputStream(), 64 * 1024);
        StreamCollector errCollector = new StreamCollector(proc.getErrorStream(), 64 * 1024);
        Thread outThread = new Thread(outCollector, "imgopt-stdout");
        Thread errThread = new Thread(errCollector, "imgopt-stderr");
        outThread.setDaemon(true);
        errThread.setDaemon(true);
        outThread.start();
        errThread.start();

        boolean finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS);
        if (!finished) {
            destroyProcessTree(proc);
            outThread.join(500);
            errThread.join(500);
            return new ExecResult(-1, outCollector.asString(), "Timed out after " + timeoutSec + "s");
        }
        outThread.join(1000);
        errThread.join(1000);
        return new ExecResult(proc.exitValue(), outCollector.asString(), errCollector.asString());
    }

    private static void destroyProcessTree(Process proc) {
        try {
            proc.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception ignored) {
            // ignore
        }
        proc.destroyForcibly();
    }

    private synchronized Semaphore getSemaphoreFor(OptimizerSettings settings) {
        int desired = settings.getMaxConcurrency();
        if (desired != semaphoreCapacity) {
            semaphore = new Semaphore(desired, true);
            semaphoreCapacity = desired;
        }
        return semaphore;
    }

    private boolean acquirePermit(OptimizerSettings settings) {
        try {
            return getSemaphoreFor(settings).tryAcquire(PERMIT_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void releasePermit() {
        Semaphore s = semaphore;
        if (s != null) {
            s.release();
        }
    }

    private Path createTaskDir() throws IOException {
        ensureSecureDir(workRootDir);
        Path dir = workRootDir.resolve(UUID.randomUUID().toString());
        Files.createDirectories(dir);
        try {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // non-POSIX filesystem fallback
        }
        return dir;
    }

    private static void ensureSecureDir(Path dir) {
        try {
            Files.createDirectories(dir);
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        } catch (Exception ignored) {
            // ignore
        }
    }

    private static boolean isExecutableBinary(Path p) {
        try {
            return Files.isRegularFile(p) && Files.isExecutable(p);
        } catch (Exception e) {
            return false;
        }
    }

    private void maybeSweepOrphans() {
        if (opsSinceSweep.incrementAndGet() % 100 == 0) {
            cleanupOrphanWorkDirs();
        }
    }

    private void cleanupOrphanWorkDirs() {
        if (!Files.isDirectory(workRootDir)) {
            return;
        }
        Instant cutoff = Instant.now().minusSeconds(600);
        try (Stream<Path> children = Files.list(workRootDir)) {
            children.forEach(p -> {
                try {
                    if (Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS).toInstant().isBefore(cutoff)) {
                        deleteQuietly(p);
                    }
                } catch (Exception ignored) {
                    // ignore
                }
            });
        } catch (Exception ignored) {
            // ignore
        }
    }

    private static void deleteQuietly(Path dir) {
        if (dir == null || !Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // ignore
                }
            });
        } catch (Exception ignored) {
            // ignore
        }
    }

    private static final class ExecResult {
        final int exitCode;
        final String stdout;
        final String stderr;

        ExecResult(int exitCode, String stdout, String stderr) {
            this.exitCode = exitCode;
            this.stdout = stdout;
            this.stderr = stderr;
        }
    }

    private static final class StreamCollector implements Runnable {
        private final InputStream in;
        private final int maxBytes;
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();

        StreamCollector(InputStream in, int maxBytes) {
            this.in = in;
            this.maxBytes = maxBytes;
        }

        @Override
        public void run() {
            byte[] chunk = new byte[4096];
            int total = 0;
            try {
                int r;
                while ((r = in.read(chunk)) != -1) {
                    if (total < maxBytes) {
                        int toWrite = Math.min(r, maxBytes - total);
                        buf.write(chunk, 0, toWrite);
                        total += toWrite;
                    }
                }
            } catch (IOException ignored) {
                // ignore
            }
        }

        String asString() {
            return buf.toString(StandardCharsets.UTF_8);
        }
    }
}
