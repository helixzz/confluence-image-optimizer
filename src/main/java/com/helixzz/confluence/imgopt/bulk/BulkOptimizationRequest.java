package com.helixzz.confluence.imgopt.bulk;

/**
 * Parameters for a bulk optimization / dry-run job over existing Confluence image attachments.
 */
public final class BulkOptimizationRequest {

    private final boolean dryRun;
    private final String spaceKey; // null or blank means all spaces
    private final long minFileSizeBytes;
    private final boolean backupOriginals;
    private final boolean pruneReplacedVersion;

    public BulkOptimizationRequest(
            boolean dryRun,
            String spaceKey,
            long minFileSizeBytes,
            boolean backupOriginals,
            boolean pruneReplacedVersion) {
        this.dryRun = dryRun;
        this.spaceKey = (spaceKey == null || spaceKey.isBlank()) ? null : spaceKey.trim();
        this.minFileSizeBytes = Math.max(16L * 1024L, minFileSizeBytes);
        this.backupOriginals = backupOriginals;
        this.pruneReplacedVersion = pruneReplacedVersion;
    }

    public boolean isDryRun() { return dryRun; }
    public String getSpaceKey() { return spaceKey; }
    public long getMinFileSizeBytes() { return minFileSizeBytes; }
    public boolean isBackupOriginals() { return backupOriginals; }
    public boolean isPruneReplacedVersion() { return pruneReplacedVersion; }
}
