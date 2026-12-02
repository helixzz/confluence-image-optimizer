package com.helixzz.confluence.imgopt.bulk;

import com.atlassian.confluence.core.DefaultSaveContext;
import com.atlassian.confluence.pages.AbstractPage;
import com.atlassian.confluence.pages.Attachment;
import com.atlassian.confluence.pages.AttachmentManager;
import com.atlassian.confluence.pages.BlogPost;
import com.atlassian.confluence.pages.PageManager;
import com.atlassian.confluence.spaces.Space;
import com.atlassian.confluence.spaces.SpaceManager;
import com.atlassian.confluence.user.AuthenticatedUserThreadLocal;
import com.atlassian.confluence.user.ConfluenceUser;
import com.atlassian.sal.api.transaction.TransactionTemplate;
import com.helixzz.confluence.imgopt.config.OptimizerSettings;
import com.helixzz.confluence.imgopt.config.OptimizerSettingsService;
import com.helixzz.confluence.imgopt.core.DiagramAttachmentDetector;
import com.helixzz.confluence.imgopt.core.ImageFormat;
import com.helixzz.confluence.imgopt.core.ImageHeaderInfo;
import com.helixzz.confluence.imgopt.core.ImageHeaderInspector;
import com.helixzz.confluence.imgopt.core.VipsImageProcessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Background bulk optimizer for existing Confluence image attachments.
 * Supports:
 * - Read-only Dry-Run mode (accurate savings preview without touching storage)
 * - Automatic Draw.io / Excalidraw / Gliffy diagram protection (companion names + PNG text chunks)
 * - Preserving original attachment filenames (updates binary & MEDIA_TYPE only -> zero broken links)
 * - Offline per-run backup with JSONL manifest & SHA-256 before modifying any attachment
 * - Read-back dimension/size verification prior to pruning replaced old versions
 * - Cooperative cancellation and gentle throttling
 */
public class BulkOptimizationService implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(BulkOptimizationService.class);
    private static final int MAX_RECENT_EVENTS = 40;
    private static final DateTimeFormatter RUN_ID_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    private final SpaceManager spaceManager;
    private final PageManager pageManager;
    private final AttachmentManager attachmentManager;
    private final TransactionTemplate transactionTemplate;
    private final OptimizerSettingsService settingsService;
    private final ImageHeaderInspector inspector;
    private final DiagramAttachmentDetector diagramDetector;
    private final VipsImageProcessor vipsProcessor;
    private final Path backupRootDir;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "imgopt-bulk-worker");
        t.setDaemon(true);
        return t;
    });

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);
    private final Object statusLock = new Object();
    private BulkOptimizationStatus currentStatus = new BulkOptimizationStatus();
    private final Deque<Map<String, Object>> recentEvents = new ArrayDeque<>();

    public BulkOptimizationService(
            SpaceManager spaceManager,
            PageManager pageManager,
            AttachmentManager attachmentManager,
            TransactionTemplate transactionTemplate,
            OptimizerSettingsService settingsService,
            ImageHeaderInspector inspector,
            DiagramAttachmentDetector diagramDetector,
            VipsImageProcessor vipsProcessor,
            Path backupRootDir) {
        this.spaceManager = spaceManager;
        this.pageManager = pageManager;
        this.attachmentManager = attachmentManager;
        this.transactionTemplate = transactionTemplate;
        this.settingsService = settingsService;
        this.inspector = inspector;
        this.diagramDetector = diagramDetector;
        this.vipsProcessor = vipsProcessor;
        this.backupRootDir = backupRootDir;
    }

    public BulkOptimizationStatus start(BulkOptimizationRequest request) {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("A bulk optimization job is already running");
        }
        cancelRequested.set(false);

        String runId = (request.isDryRun() ? "dryrun-" : "run-") + RUN_ID_FMT.format(Instant.now());
        Path runBackupDir = (!request.isDryRun() && request.isBackupOriginals())
                ? backupRootDir.resolve(runId)
                : null;

        synchronized (statusLock) {
            BulkOptimizationStatus st = new BulkOptimizationStatus();
            st.runId = runId;
            st.state = BulkOptimizationStatus.State.RUNNING;
            st.dryRun = request.isDryRun();
            st.spaceKey = request.getSpaceKey();
            st.minFileSizeBytes = request.getMinFileSizeBytes();
            st.backupOriginals = request.isBackupOriginals();
            st.pruneReplacedVersion = request.isPruneReplacedVersion();
            st.backupDir = runBackupDir != null ? runBackupDir.toString() : null;
            st.startedAtMs = System.currentTimeMillis();
            st.lastMessage = request.isDryRun() ? "Starting dry-run scan..." : "Starting bulk optimization...";
            this.currentStatus = st;
            this.recentEvents.clear();
        }

        ConfluenceUser initiator = AuthenticatedUserThreadLocal.get();
        executor.submit(() -> executeRun(request, runId, runBackupDir, initiator));
        return getStatusSnapshot();
    }

    public BulkOptimizationStatus startPruneReplacedVersions(boolean backupOriginals) {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("A bulk optimization job is already running");
        }
        cancelRequested.set(false);
        String runId = "prune-" + RUN_ID_FMT.format(Instant.now());
        Path runBackupDir = backupOriginals ? backupRootDir.resolve(runId) : null;
        synchronized (statusLock) {
            BulkOptimizationStatus st = new BulkOptimizationStatus();
            st.runId = runId;
            st.state = BulkOptimizationStatus.State.RUNNING;
            st.dryRun = false;
            st.spaceKey = "ALL";
            st.backupOriginals = backupOriginals;
            st.pruneReplacedVersion = true;
            st.backupDir = runBackupDir != null ? runBackupDir.toString() : null;
            st.startedAtMs = System.currentTimeMillis();
            st.lastMessage = "Starting safe prune of replaced previous versions...";
            this.currentStatus = st;
            this.recentEvents.clear();
        }
        ConfluenceUser initiator = AuthenticatedUserThreadLocal.get();
        executor.submit(() -> executePruneRun(runId, runBackupDir, initiator));
        return getStatusSnapshot();
    }

    private void executePruneRun(String runId, Path runBackupDir, ConfluenceUser initiator) {
        ConfluenceUser prevUser = AuthenticatedUserThreadLocal.get();
        try {
            if (initiator != null) {
                AuthenticatedUserThreadLocal.set(initiator);
            }
            if (runBackupDir != null) {
                ensureSecureDir(runBackupDir);
            }
            OptimizerSettings settings = settingsService.getSettings();
            List<Long> contentIds = discoverContentIds(null);
            synchronized (statusLock) {
                currentStatus.totalPagesDiscovered = contentIds.size();
            }

            for (Long contentId : contentIds) {
                if (cancelRequested.get()) {
                    break;
                }
                List<AttachmentCandidate> toCheck = transactionTemplate.execute(() -> {
                    AbstractPage page = pageManager.getAbstractPage(contentId);
                    if (page == null) return List.of();
                    List<Attachment> latest = attachmentManager.getLatestVersionsOfAttachments(page);
                    if (latest == null) return List.of();
                    List<AttachmentCandidate> list = new ArrayList<>();
                    for (Attachment att : latest) {
                        String cmt = att.getVersionComment();
                        if (att.getVersion() > 1 && cmt != null && cmt.startsWith("Optimized by Confluence Image Optimizer")) {
                            list.add(new AttachmentCandidate(
                                    att.getId(), contentId, att.getVersion(),
                                    att.getFileName(), att.getMediaType(), att.getFileSize()));
                        }
                    }
                    return list;
                });

                for (AttachmentCandidate cur : toCheck) {
                    if (cancelRequested.get()) break;
                    synchronized (statusLock) {
                        currentStatus.attachmentsInspected++;
                    }
                    try {
                        // Verify current latest version is intact before touching its previous version
                        byte[] curBytes = readAttachmentBytesBounded(cur.attachmentId, settings.getMaxInputBytes());
                        if (curBytes == null || curBytes.length == 0) {
                            synchronized (statusLock) { currentStatus.errorCount++; }
                            continue;
                        }
                        ImageHeaderInfo curHdr = inspector.inspectBytes(curBytes, settings.getMaxInputBytes());
                        if (!curHdr.getFormat().isSupported()) {
                            synchronized (statusLock) { currentStatus.errorCount++; }
                            continue;
                        }

                        int targetPrevVer = cur.version - 1;
                        byte[] prevBytes = readPreviousVersionBytes(cur.attachmentId, targetPrevVer, settings.getMaxInputBytes());
                        if (prevBytes == null) {
                            continue; // already pruned
                        }

                        if (runBackupDir != null) {
                            AttachmentCandidate prevMeta = new AttachmentCandidate(
                                    cur.attachmentId, cur.pageId, targetPrevVer,
                                    cur.fileName, cur.mediaType, prevBytes.length);
                            backupOriginal(runBackupDir, prevMeta, prevBytes, curBytes.length, cur.mediaType);
                        }

                        if (prunePreviousVersion(cur.attachmentId, targetPrevVer)) {
                            synchronized (statusLock) {
                                currentStatus.prunedOldVersions++;
                                currentStatus.bytesSaved += prevBytes.length;
                                currentStatus.originalBytesOfOptimized += prevBytes.length;
                                currentStatus.optimizedBytesOfOptimized += curBytes.length;
                            }
                        }
                    } catch (Exception e) {
                        log.warn("Error pruning previous version of attachment {}: {}", cur.attachmentId, e.getMessage());
                        synchronized (statusLock) { currentStatus.errorCount++; }
                    }
                }
                synchronized (statusLock) {
                    currentStatus.pagesScanned++;
                }
            }

            synchronized (statusLock) {
                currentStatus.finishedAtMs = System.currentTimeMillis();
                currentStatus.state = cancelRequested.get()
                        ? BulkOptimizationStatus.State.CANCELLED
                        : BulkOptimizationStatus.State.COMPLETED;
                currentStatus.lastMessage = String.format(Locale.ROOT,
                        "Prune completed: removed %d replaced old versions (%.2f MB freed, errors=%d)",
                        currentStatus.prunedOldVersions,
                        currentStatus.bytesSaved / (1024.0 * 1024.0),
                        currentStatus.errorCount);
            }
        } catch (Exception e) {
            log.error("Prune run {} failed: {}", runId, e.getMessage(), e);
            synchronized (statusLock) {
                currentStatus.state = BulkOptimizationStatus.State.FAILED;
                currentStatus.finishedAtMs = System.currentTimeMillis();
                currentStatus.lastMessage = "Prune failed: " + e.getMessage();
            }
        } finally {
            AuthenticatedUserThreadLocal.set(prevUser);
            running.set(false);
        }
    }

    private byte[] readPreviousVersionBytes(long attachmentId, int prevVersionNumber, long maxBytes) {
        return transactionTemplate.execute(() -> {
            Attachment latest = attachmentManager.getAttachment(attachmentId);
            if (latest == null) return null;
            List<Attachment> prevs = attachmentManager.getPreviousVersions(latest);
            if (prevs == null) return null;
            for (Attachment prev : prevs) {
                if (prev.getVersion() == prevVersionNumber) {
                    try (InputStream in = attachmentManager.getAttachmentData(prev)) {
                        if (in == null) return null;
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        byte[] buf = new byte[16 * 1024];
                        long total = 0;
                        int r;
                        while ((r = in.read(buf)) != -1) {
                            total += r;
                            if (total > maxBytes) return null;
                            out.write(buf, 0, r);
                        }
                        return out.toByteArray();
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                }
            }
            return null;
        });
    }

    public BulkOptimizationStatus cancel() {
        if (running.get()) {
            cancelRequested.set(true);
            synchronized (statusLock) {
                currentStatus.lastMessage = "Cancellation requested; stopping after current image...";
            }
        }
        return getStatusSnapshot();
    }

    public BulkOptimizationStatus getStatusSnapshot() {
        synchronized (statusLock) {
            BulkOptimizationStatus copy = new BulkOptimizationStatus();
            copy.runId = currentStatus.runId;
            copy.state = currentStatus.state;
            copy.dryRun = currentStatus.dryRun;
            copy.spaceKey = currentStatus.spaceKey;
            copy.minFileSizeBytes = currentStatus.minFileSizeBytes;
            copy.backupOriginals = currentStatus.backupOriginals;
            copy.pruneReplacedVersion = currentStatus.pruneReplacedVersion;
            copy.backupDir = currentStatus.backupDir;
            copy.startedAtMs = currentStatus.startedAtMs;
            copy.finishedAtMs = currentStatus.finishedAtMs;
            copy.totalPagesDiscovered = currentStatus.totalPagesDiscovered;
            copy.pagesScanned = currentStatus.pagesScanned;
            copy.attachmentsInspected = currentStatus.attachmentsInspected;
            copy.candidatesEvaluated = currentStatus.candidatesEvaluated;
            copy.optimizedCount = currentStatus.optimizedCount;
            copy.prunedOldVersions = currentStatus.prunedOldVersions;
            copy.skippedBelowThreshold = currentStatus.skippedBelowThreshold;
            copy.skippedProtectedDiagram = currentStatus.skippedProtectedDiagram;
            copy.skippedUnsupportedOrAnimated = currentStatus.skippedUnsupportedOrAnimated;
            copy.skippedInsufficientSavings = currentStatus.skippedInsufficientSavings;
            copy.errorCount = currentStatus.errorCount;
            copy.originalBytesOfOptimized = currentStatus.originalBytesOfOptimized;
            copy.optimizedBytesOfOptimized = currentStatus.optimizedBytesOfOptimized;
            copy.bytesSaved = currentStatus.bytesSaved;
            copy.lastMessage = currentStatus.lastMessage;
            copy.recentEvents = new ArrayList<>(recentEvents);
            return copy;
        }
    }

    private void executeRun(BulkOptimizationRequest request, String runId, Path runBackupDir, ConfluenceUser initiator) {
        ConfluenceUser prevUser = AuthenticatedUserThreadLocal.get();
        try {
            if (initiator != null) {
                AuthenticatedUserThreadLocal.set(initiator);
            }
            if (runBackupDir != null) {
                ensureSecureDir(runBackupDir);
            }

            List<Long> contentIds = discoverContentIds(request.getSpaceKey());
            synchronized (statusLock) {
                currentStatus.totalPagesDiscovered = contentIds.size();
                currentStatus.lastMessage = "Discovered " + contentIds.size() + " pages/blogs to scan";
            }

            for (Long contentId : contentIds) {
                if (cancelRequested.get()) {
                    break;
                }
                processPage(contentId, request, runBackupDir);
                synchronized (statusLock) {
                    currentStatus.pagesScanned++;
                }
            }

            synchronized (statusLock) {
                currentStatus.finishedAtMs = System.currentTimeMillis();
                if (cancelRequested.get()) {
                    currentStatus.state = BulkOptimizationStatus.State.CANCELLED;
                    currentStatus.lastMessage = "Cancelled cleanly after scanning " + currentStatus.pagesScanned + " pages";
                } else {
                    currentStatus.state = BulkOptimizationStatus.State.COMPLETED;
                    currentStatus.lastMessage = String.format(Locale.ROOT,
                            "%s completed: %d images %s, saved %.2f MB (skipped diagrams=%d, errors=%d)",
                            request.isDryRun() ? "Dry-run" : "Bulk optimization",
                            currentStatus.optimizedCount,
                            request.isDryRun() ? "eligible" : "optimized",
                            currentStatus.bytesSaved / (1024.0 * 1024.0),
                            currentStatus.skippedProtectedDiagram,
                            currentStatus.errorCount);
                }
            }
            log.info("Bulk run {} finished: state={}, optimized={}, bytesSaved={}",
                    runId, currentStatus.state, currentStatus.optimizedCount, currentStatus.bytesSaved);
        } catch (Exception e) {
            log.error("Bulk optimization run {} failed: {}", runId, e.getMessage(), e);
            synchronized (statusLock) {
                currentStatus.state = BulkOptimizationStatus.State.FAILED;
                currentStatus.finishedAtMs = System.currentTimeMillis();
                currentStatus.lastMessage = "Failed: " + e.getMessage();
            }
        } finally {
            AuthenticatedUserThreadLocal.set(prevUser);
            running.set(false);
        }
    }

    private List<Long> discoverContentIds(String spaceKey) {
        return transactionTemplate.execute(() -> {
            List<Space> spaces = new ArrayList<>();
            if (spaceKey != null) {
                Space sp = spaceManager.getSpace(spaceKey);
                if (sp != null) {
                    spaces.add(sp);
                }
            } else {
                List<Space> all = spaceManager.getAllSpaces();
                if (all != null) {
                    spaces.addAll(all);
                }
            }
            List<Long> ids = new ArrayList<>();
            for (Space sp : spaces) {
                Collection<Long> pageIds = pageManager.getPageIds(sp);
                if (pageIds != null) {
                    ids.addAll(pageIds);
                }
                List<BlogPost> blogs = pageManager.getBlogPosts(sp, true);
                if (blogs != null) {
                    for (BlogPost bp : blogs) {
                        ids.add(bp.getId());
                    }
                }
            }
            return ids;
        });
    }

    private void processPage(Long contentId, BulkOptimizationRequest request, Path runBackupDir) {
        PageAttachmentsSnapshot snap = transactionTemplate.execute(() -> {
            AbstractPage page = pageManager.getAbstractPage(contentId);
            if (page == null) {
                return null;
            }
            List<Attachment> latest = attachmentManager.getLatestVersionsOfAttachments(page);
            if (latest == null || latest.isEmpty()) {
                return null;
            }
            Set<String> siblingNamesLower = new HashSet<>();
            List<AttachmentCandidate> candidates = new ArrayList<>();
            for (Attachment att : latest) {
                if (att.getFileName() != null) {
                    siblingNamesLower.add(att.getFileName().toLowerCase(Locale.ROOT));
                }
                candidates.add(new AttachmentCandidate(
                        att.getId(),
                        contentId,
                        att.getVersion(),
                        att.getFileName(),
                        att.getMediaType(),
                        att.getFileSize()));
            }
            return new PageAttachmentsSnapshot(siblingNamesLower, candidates);
        });

        if (snap == null) {
            return;
        }

        OptimizerSettings settings = settingsService.getSettings();
        for (AttachmentCandidate cand : snap.candidates) {
            if (cancelRequested.get()) {
                break;
            }
            synchronized (statusLock) {
                currentStatus.attachmentsInspected++;
            }

            if (!isImageCandidate(cand)) {
                continue;
            }
            if (cand.fileSize < request.getMinFileSizeBytes()) {
                synchronized (statusLock) {
                    currentStatus.skippedBelowThreshold++;
                }
                continue;
            }
            if (cand.fileSize > settings.getMaxInputBytes()) {
                synchronized (statusLock) {
                    currentStatus.skippedUnsupportedOrAnimated++;
                }
                continue;
            }
            if (diagramDetector.isProtectedDiagramByName(cand.fileName, cand.mediaType, snap.siblingNamesLower)) {
                synchronized (statusLock) {
                    currentStatus.skippedProtectedDiagram++;
                }
                continue;
            }

            processCandidate(cand, request, settings, runBackupDir);

            // Gentle pacing so live Confluence traffic stays snappy
            try {
                Thread.sleep(25L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                cancelRequested.set(true);
                break;
            }
        }
    }

    private void processCandidate(
            AttachmentCandidate cand,
            BulkOptimizationRequest request,
            OptimizerSettings settings,
            Path runBackupDir) {
        synchronized (statusLock) {
            currentStatus.candidatesEvaluated++;
        }

        try {
            byte[] originalBytes = readAttachmentBytesBounded(cand.attachmentId, settings.getMaxInputBytes());
            if (originalBytes == null || originalBytes.length < request.getMinFileSizeBytes()) {
                synchronized (statusLock) {
                    currentStatus.skippedBelowThreshold++;
                }
                return;
            }

            ImageHeaderInfo origHeader = inspector.inspectBytes(originalBytes, settings.getMaxInputBytes());
            if (!origHeader.isEligibleForProcessing(
                    settings.getMaxDimensionPx(),
                    settings.getMaxTotalPixels(),
                    settings.getMaxInputBytes())) {
                synchronized (statusLock) {
                    currentStatus.skippedUnsupportedOrAnimated++;
                }
                return;
            }

            // Deep PNG text-chunk scan for embedded Draw.io / Excalidraw / Gliffy / PlantUML source
            if (origHeader.getFormat() == ImageFormat.PNG && diagramDetector.hasEmbeddedDiagramMetadata(originalBytes)) {
                synchronized (statusLock) {
                    currentStatus.skippedProtectedDiagram++;
                }
                recordEvent("SKIP_DIAGRAM", cand, originalBytes.length, originalBytes.length, "Embedded diagram metadata");
                return;
            }

            Optional<VipsImageProcessor.ProcessedImage> processedOpt =
                    vipsProcessor.compressForUpload(originalBytes, origHeader, settings);
            if (processedOpt.isEmpty()) {
                synchronized (statusLock) {
                    currentStatus.skippedInsufficientSavings++;
                }
                return;
            }

            VipsImageProcessor.ProcessedImage processed = processedOpt.get();
            byte[] outBytes = processed.getBytes();

            // Verify output dimensions match original (allowing 90/270 EXIF autorot swap)
            ImageHeaderInfo outHeader = inspector.inspectBytes(outBytes, settings.getMaxInputBytes());
            if (!dimensionsCompatible(origHeader, outHeader)) {
                log.warn("Dimension mismatch after compression for attId={} ({}x{} -> {}x{}), skipping",
                        cand.attachmentId, origHeader.getWidth(), origHeader.getHeight(),
                        outHeader.getWidth(), outHeader.getHeight());
                synchronized (statusLock) {
                    currentStatus.errorCount++;
                }
                return;
            }

            long maxAllowed = (long) (originalBytes.length * (100.0 - settings.getUploadMinSavingsPercent()) / 100.0);
            if (outBytes.length == 0 || outBytes.length > maxAllowed) {
                synchronized (statusLock) {
                    currentStatus.skippedInsufficientSavings++;
                }
                return;
            }

            long saved = originalBytes.length - outBytes.length;

            if (request.isDryRun()) {
                synchronized (statusLock) {
                    currentStatus.optimizedCount++;
                    currentStatus.originalBytesOfOptimized += originalBytes.length;
                    currentStatus.optimizedBytesOfOptimized += outBytes.length;
                    currentStatus.bytesSaved += saved;
                }
                recordEvent("DRYRUN_WOULD_OPTIMIZE", cand, originalBytes.length, outBytes.length,
                        origHeader.getFormat() + "->" + processed.getFormat());
                return;
            }

            // LIVE MODE: 1) Backup original first (mandatory if backupOriginals=true)
            if (runBackupDir != null) {
                backupOriginal(runBackupDir, cand, originalBytes, outBytes.length, processed.getFormat().getMimeType());
            }

            // 2) Save updated version (keep original filename -> zero broken links, update MEDIA_TYPE)
            Integer newVersion = saveOptimizedAttachment(cand, outBytes, processed.getFormat().getMimeType());
            if (newVersion == null) {
                synchronized (statusLock) {
                    currentStatus.errorCount++;
                }
                recordEvent("SKIP_CONFLICT", cand, originalBytes.length, outBytes.length, "Concurrent modification");
                return;
            }

            // 3) Read-back verification of newly stored version
            byte[] readBack = readAttachmentBytesBounded(cand.attachmentId, settings.getMaxInputBytes());
            boolean verified = false;
            if (readBack != null && readBack.length == outBytes.length) {
                ImageHeaderInfo rbHeader = inspector.inspectBytes(readBack, settings.getMaxInputBytes());
                verified = dimensionsCompatible(origHeader, rbHeader);
            }
            if (!verified) {
                log.error("Read-back verification failed for attachment {} (skipping old-version prune!)", cand.attachmentId);
                synchronized (statusLock) {
                    currentStatus.errorCount++;
                }
                recordEvent("VERIFY_FAILED", cand, originalBytes.length, outBytes.length, "Kept old version intact");
                return;
            }

            // 4) Prune the replaced previous version if requested and read-back passed
            boolean pruned = false;
            if (request.isPruneReplacedVersion()) {
                pruned = prunePreviousVersion(cand.attachmentId, cand.version);
            }

            synchronized (statusLock) {
                currentStatus.optimizedCount++;
                if (pruned) {
                    currentStatus.prunedOldVersions++;
                }
                currentStatus.originalBytesOfOptimized += originalBytes.length;
                currentStatus.optimizedBytesOfOptimized += outBytes.length;
                currentStatus.bytesSaved += saved;
            }
            recordEvent("OPTIMIZED", cand, originalBytes.length, outBytes.length,
                    origHeader.getFormat() + "->" + processed.getFormat() + (pruned ? " (pruned v" + cand.version + ")" : ""));
        } catch (Exception e) {
            log.warn("Bulk optimization error for attachment {} ({}): {}", cand.attachmentId, cand.fileName, e.getMessage());
            synchronized (statusLock) {
                currentStatus.errorCount++;
            }
            recordEvent("ERROR", cand, cand.fileSize, cand.fileSize, e.getMessage());
        }
    }

    private byte[] readAttachmentBytesBounded(long attachmentId, long maxBytes) {
        return transactionTemplate.execute(() -> {
            Attachment att = attachmentManager.getAttachment(attachmentId);
            if (att == null) {
                return null;
            }
            try (InputStream in = attachmentManager.getAttachmentData(att)) {
                if (in == null) {
                    return null;
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16 * 1024];
                long total = 0;
                int r;
                while ((r = in.read(buf)) != -1) {
                    total += r;
                    if (total > maxBytes) {
                        return null;
                    }
                    out.write(buf, 0, r);
                }
                return out.toByteArray();
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
    }

    private Integer saveOptimizedAttachment(AttachmentCandidate cand, byte[] compressedBytes, String newMimeType) {
        return transactionTemplate.execute(() -> {
            Attachment current = attachmentManager.getAttachment(cand.attachmentId);
            if (current == null || current.getVersion() != cand.version) {
                return null; // concurrent modification guard
            }
            try {
                Attachment previousSnapshot = current.copyLatestVersion();
                previousSnapshot.setContainer(current.getContainer());
                previousSnapshot.setVersion(current.getVersion());
                previousSnapshot.setCreator(current.getCreator());
                previousSnapshot.setCreationDate(current.getCreationDate());
                previousSnapshot.setLastModifier(current.getLastModifier());
                previousSnapshot.setLastModificationDate(current.getLastModificationDate());
                previousSnapshot.setVersionComment(current.getVersionComment());
                current.setFileSize(compressedBytes.length);
                current.setMediaType(newMimeType);
                current.setVersionComment("Optimized by Confluence Image Optimizer");
                attachmentManager.saveAttachment(
                        current,
                        previousSnapshot,
                        new ByteArrayInputStream(compressedBytes),
                        DefaultSaveContext.SUPPRESS_NOTIFICATIONS);
                return current.getVersion();
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
    }

    private boolean prunePreviousVersion(long attachmentId, int oldVersionNumber) {
        return Boolean.TRUE.equals(transactionTemplate.execute(() -> {
            Attachment latest = attachmentManager.getAttachment(attachmentId);
            if (latest == null) {
                return false;
            }
            List<Attachment> prevs = attachmentManager.getPreviousVersions(latest);
            if (prevs == null) {
                return false;
            }
            for (Attachment prev : prevs) {
                if (prev.getVersion() == oldVersionNumber) {
                    attachmentManager.removeAttachmentVersionFromServerWithoutNotifications(prev);
                    return true;
                }
            }
            return false;
        }));
    }

    private void backupOriginal(Path runBackupDir, AttachmentCandidate cand, byte[] origBytes,
                                long newSize, String newMime) throws IOException {
        Path pageDir = runBackupDir.resolve(Long.toString(cand.pageId));
        ensureSecureDir(pageDir);
        String safeName = sanitizeForBackupFilename(cand.fileName);
        Path target = pageDir.resolve(cand.attachmentId + "_v" + cand.version + "_" + safeName);
        Files.write(target, origBytes);

        String manifestLine = String.format(Locale.ROOT,
                "{\"attachmentId\":%d,\"pageId\":%d,\"version\":%d,\"fileName\":%s,\"origMime\":%s,\"newMime\":%s,\"origBytes\":%d,\"newBytes\":%d,\"sha256\":\"%s\",\"backupFile\":%s}\n",
                cand.attachmentId, cand.pageId, cand.version,
                jsonStr(cand.fileName), jsonStr(cand.mediaType), jsonStr(newMime),
                origBytes.length, newSize, sha256Hex(origBytes), jsonStr(target.toString()));
        Files.writeString(
                runBackupDir.resolve("manifest.jsonl"),
                manifestLine,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);
    }

    private void recordEvent(String action, AttachmentCandidate cand, long origBytes, long newBytes, String detail) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("action", action);
        ev.put("attachmentId", cand.attachmentId);
        ev.put("pageId", cand.pageId);
        ev.put("fileName", cand.fileName);
        ev.put("origBytes", origBytes);
        ev.put("newBytes", newBytes);
        ev.put("detail", detail);
        synchronized (statusLock) {
            if (recentEvents.size() >= MAX_RECENT_EVENTS) {
                recentEvents.removeFirst();
            }
            recentEvents.addLast(ev);
        }
    }

    private static boolean isImageCandidate(AttachmentCandidate cand) {
        String mt = cand.mediaType == null ? "" : cand.mediaType.toLowerCase(Locale.ROOT);
        if (mt.equals("image/png") || mt.equals("image/jpeg") || mt.equals("image/jpg") || mt.equals("image/webp")) {
            return true;
        }
        String fn = cand.fileName == null ? "" : cand.fileName.toLowerCase(Locale.ROOT);
        return fn.endsWith(".png") || fn.endsWith(".jpg") || fn.endsWith(".jpeg") || fn.endsWith(".webp");
    }

    static boolean dimensionsCompatible(ImageHeaderInfo orig, ImageHeaderInfo out) {
        if (!orig.getFormat().isSupported() || !out.getFormat().isSupported()) {
            return false;
        }
        return (orig.getWidth() == out.getWidth() && orig.getHeight() == out.getHeight())
                || (orig.getWidth() == out.getHeight() && orig.getHeight() == out.getWidth());
    }

    private static String sanitizeForBackupFilename(String name) {
        if (name == null || name.isBlank()) {
            return "file.bin";
        }
        String cleaned = name.replaceAll("[^a-zA-Z0-9._-]", "_");
        return cleaned.length() > 80 ? cleaned.substring(cleaned.length() - 80) : cleaned;
    }

    private static String jsonStr(String s) {
        if (s == null) return "null";
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "") + "\"";
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static void ensureSecureDir(Path dir) throws IOException {
        Files.createDirectories(dir);
        try {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // ignore on non-POSIX
        }
    }

    @Override
    public void destroy() {
        cancelRequested.set(true);
        executor.shutdownNow();
    }

    private static final class PageAttachmentsSnapshot {
        final Set<String> siblingNamesLower;
        final List<AttachmentCandidate> candidates;

        PageAttachmentsSnapshot(Set<String> siblingNamesLower, List<AttachmentCandidate> candidates) {
            this.siblingNamesLower = siblingNamesLower;
            this.candidates = candidates;
        }
    }

    private static final class AttachmentCandidate {
        final long attachmentId;
        final long pageId;
        final int version;
        final String fileName;
        final String mediaType;
        final long fileSize;

        AttachmentCandidate(long attachmentId, long pageId, int version,
                            String fileName, String mediaType, long fileSize) {
            this.attachmentId = attachmentId;
            this.pageId = pageId;
            this.version = version;
            this.fileName = fileName;
            this.mediaType = mediaType;
            this.fileSize = fileSize;
        }
    }
}
