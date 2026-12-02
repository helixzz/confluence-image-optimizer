package com.helixzz.confluence.imgopt.bulk;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Thread-safe snapshot of a bulk image optimization run (dry-run or live execution).
 */
public final class BulkOptimizationStatus {

    public enum State {
        IDLE,
        RUNNING,
        COMPLETED,
        CANCELLED,
        FAILED
    }

    public String runId;
    public State state = State.IDLE;
    public boolean dryRun;
    public String spaceKey;
    public long minFileSizeBytes;
    public boolean backupOriginals;
    public boolean pruneReplacedVersion;
    public String backupDir;

    public long startedAtMs;
    public long finishedAtMs;

    public int totalPagesDiscovered;
    public int pagesScanned;
    public int attachmentsInspected;
    public int candidatesEvaluated;
    public int optimizedCount;
    public int prunedOldVersions;

    public int skippedBelowThreshold;
    public int skippedProtectedDiagram;
    public int skippedUnsupportedOrAnimated;
    public int skippedInsufficientSavings;
    public int errorCount;

    public long originalBytesOfOptimized;
    public long optimizedBytesOfOptimized;
    public long bytesSaved;

    public String lastMessage;
    public List<Map<String, Object>> recentEvents = new ArrayList<>();

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("runId", runId);
        m.put("state", state.name());
        m.put("dryRun", dryRun);
        m.put("spaceKey", spaceKey == null ? "ALL" : spaceKey);
        m.put("minFileSizeBytes", minFileSizeBytes);
        m.put("backupOriginals", backupOriginals);
        m.put("pruneReplacedVersion", pruneReplacedVersion);
        m.put("backupDir", backupDir);
        m.put("startedAtMs", startedAtMs);
        m.put("finishedAtMs", finishedAtMs);
        m.put("totalPagesDiscovered", totalPagesDiscovered);
        m.put("pagesScanned", pagesScanned);
        m.put("attachmentsInspected", attachmentsInspected);
        m.put("candidatesEvaluated", candidatesEvaluated);
        m.put("optimizedCount", optimizedCount);
        m.put("prunedOldVersions", prunedOldVersions);
        m.put("skippedBelowThreshold", skippedBelowThreshold);
        m.put("skippedProtectedDiagram", skippedProtectedDiagram);
        m.put("skippedUnsupportedOrAnimated", skippedUnsupportedOrAnimated);
        m.put("skippedInsufficientSavings", skippedInsufficientSavings);
        m.put("errorCount", errorCount);
        m.put("originalBytesOfOptimized", originalBytesOfOptimized);
        m.put("optimizedBytesOfOptimized", optimizedBytesOfOptimized);
        m.put("bytesSaved", bytesSaved);
        m.put("lastMessage", lastMessage);
        m.put("recentEvents", recentEvents);
        return m;
    }
}
