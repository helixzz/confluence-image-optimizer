package com.helixzz.confluence.imgopt.rest;

import com.atlassian.plugins.rest.api.security.annotation.LicensedOnly;
import com.atlassian.plugins.rest.api.security.annotation.SystemAdminOnly;
import com.helixzz.confluence.imgopt.bulk.BulkOptimizationRequest;
import com.helixzz.confluence.imgopt.bulk.BulkOptimizationService;
import com.helixzz.confluence.imgopt.bulk.BulkOptimizationStatus;
import com.helixzz.confluence.imgopt.config.OptimizerSettings;
import com.helixzz.confluence.imgopt.config.OptimizerSettingsService;
import com.helixzz.confluence.imgopt.core.PreviewCacheService;
import com.helixzz.confluence.imgopt.core.VipsImageProcessor;

import javax.inject.Inject;
import javax.ws.rs.Consumes;
import javax.ws.rs.GET;
import javax.ws.rs.POST;
import javax.ws.rs.PUT;
import javax.ws.rs.Path;
import javax.ws.rs.Produces;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * REST v2 endpoints for Image Optimizer configuration, bulk optimization, and client capability checks.
 * Base path: /rest/img-opt/1.0
 */
@Path("/")
@Produces(MediaType.APPLICATION_JSON)
public class AdminConfigResource {

    private final OptimizerSettingsService settingsService;
    private final VipsImageProcessor vipsProcessor;
    private final PreviewCacheService cacheService;
    private final BulkOptimizationService bulkService;

    @Inject
    public AdminConfigResource(
            OptimizerSettingsService settingsService,
            VipsImageProcessor vipsProcessor,
            PreviewCacheService cacheService,
            BulkOptimizationService bulkService) {
        this.settingsService = settingsService;
        this.vipsProcessor = vipsProcessor;
        this.cacheService = cacheService;
        this.bulkService = bulkService;
    }

    /**
     * Minimal non-sensitive flags for authenticated frontend scripts (editor upload toggle & viewer lightbox).
     */
    @GET
    @Path("/client-config")
    @LicensedOnly
    public Response getClientConfig() {
        OptimizerSettings s = settingsService.getSettings();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("uploadCompressionEnabled", s.isUploadCompressionEnabled());
        body.put("allowUserBypassUpload", s.isAllowUserBypassUpload());
        body.put("previewEnabled", s.isPreviewEnabled());
        body.put("previewLightboxWidth", s.getPreviewLightboxWidth());
        return Response.ok(body).build();
    }

    @GET
    @Path("/config")
    @SystemAdminOnly
    public Response getAdminConfig() {
        return Response.ok(buildAdminPayload(settingsService.getSettings())).build();
    }

    @PUT
    @Path("/config")
    @Consumes(MediaType.APPLICATION_JSON)
    @SystemAdminOnly
    public Response updateAdminConfig(Map<String, Object> payload) {
        if (payload == null) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", "Empty request body")).build();
        }
        OptimizerSettings cur = settingsService.getSettings();
        OptimizerSettings updated = new OptimizerSettings(
                boolVal(payload, "uploadCompressionEnabled", cur.isUploadCompressionEnabled()),
                boolVal(payload, "allowUserBypassUpload", cur.isAllowUserBypassUpload()),
                modeVal(payload, "uploadFormatMode", cur.getUploadFormatMode()),
                intVal(payload, "uploadJpegQuality", cur.getUploadJpegQuality()),
                intVal(payload, "uploadWebpQuality", cur.getUploadWebpQuality()),
                intVal(payload, "uploadMinSavingsPercent", cur.getUploadMinSavingsPercent()),
                boolVal(payload, "previewEnabled", cur.isPreviewEnabled()),
                intVal(payload, "previewQuality", cur.getPreviewQuality()),
                intVal(payload, "previewMaxInlineWidth", cur.getPreviewMaxInlineWidth()),
                intVal(payload, "previewLightboxWidth", cur.getPreviewLightboxWidth()),
                longVal(payload, "maxInputBytes", cur.getMaxInputBytes()),
                intVal(payload, "maxDimensionPx", cur.getMaxDimensionPx()),
                longVal(payload, "maxTotalPixels", cur.getMaxTotalPixels()),
                intVal(payload, "maxConcurrency", cur.getMaxConcurrency()),
                intVal(payload, "processTimeoutSeconds", cur.getProcessTimeoutSeconds()),
                longVal(payload, "cacheMaxBytes", cur.getCacheMaxBytes()),
                strVal(payload, "vipsBinaryPath", cur.getVipsBinaryPath())
        );
        OptimizerSettings saved = settingsService.saveSettings(updated);
        return Response.ok(buildAdminPayload(saved)).build();
    }

    @POST
    @Path("/cache/clear")
    @SystemAdminOnly
    public Response clearPreviewCache() {
        long deleted = cacheService.clearAll();
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("deletedFiles", deleted);
        PreviewCacheService.CacheStats stats = cacheService.getStats();
        res.put("remainingFiles", stats.fileCount);
        res.put("remainingBytes", stats.totalBytes);
        return Response.ok(res).build();
    }

    @GET
    @Path("/bulk/status")
    @SystemAdminOnly
    public Response getBulkStatus() {
        return Response.ok(bulkService.getStatusSnapshot().toMap()).build();
    }

    @POST
    @Path("/bulk/start")
    @Consumes(MediaType.APPLICATION_JSON)
    @SystemAdminOnly
    public Response startBulkOptimization(Map<String, Object> payload) {
        Map<String, Object> body = payload == null ? Map.of() : payload;
        boolean dryRun = boolVal(body, "dryRun", true);
        String spaceKey = strVal(body, "spaceKey", null);
        long minKb = longVal(body, "minFileSizeKb", 256L);
        boolean backupOriginals = boolVal(body, "backupOriginals", true);
        boolean pruneOld = boolVal(body, "pruneReplacedVersion", true);

        BulkOptimizationRequest req = new BulkOptimizationRequest(
                dryRun,
                spaceKey,
                Math.max(16L, minKb) * 1024L,
                backupOriginals,
                pruneOld);
        try {
            BulkOptimizationStatus st = bulkService.start(req);
            return Response.accepted(st.toMap()).build();
        } catch (IllegalStateException busy) {
            return Response.status(Response.Status.CONFLICT)
                    .entity(Map.of("error", busy.getMessage(), "status", bulkService.getStatusSnapshot().toMap()))
                    .build();
        }
    }

    @POST
    @Path("/bulk/cancel")
    @SystemAdminOnly
    public Response cancelBulkOptimization() {
        return Response.ok(bulkService.cancel().toMap()).build();
    }

    @POST
    @Path("/bulk/prune-orphaned")
    @Consumes(MediaType.APPLICATION_JSON)
    @SystemAdminOnly
    public Response pruneOrphanedOptimizedVersions(Map<String, Object> payload) {
        Map<String, Object> body = payload == null ? Map.of() : payload;
        boolean backupOriginals = boolVal(body, "backupOriginals", true);
        try {
            BulkOptimizationStatus st = bulkService.startPruneReplacedVersions(backupOriginals);
            return Response.accepted(st.toMap()).build();
        } catch (IllegalStateException busy) {
            return Response.status(Response.Status.CONFLICT)
                    .entity(Map.of("error", busy.getMessage(), "status", bulkService.getStatusSnapshot().toMap()))
                    .build();
        }
    }

    private Map<String, Object> buildAdminPayload(OptimizerSettings s) {
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("uploadCompressionEnabled", s.isUploadCompressionEnabled());
        cfg.put("allowUserBypassUpload", s.isAllowUserBypassUpload());
        cfg.put("uploadFormatMode", s.getUploadFormatMode().name());
        cfg.put("uploadJpegQuality", s.getUploadJpegQuality());
        cfg.put("uploadWebpQuality", s.getUploadWebpQuality());
        cfg.put("uploadMinSavingsPercent", s.getUploadMinSavingsPercent());
        cfg.put("previewEnabled", s.isPreviewEnabled());
        cfg.put("previewQuality", s.getPreviewQuality());
        cfg.put("previewMaxInlineWidth", s.getPreviewMaxInlineWidth());
        cfg.put("previewLightboxWidth", s.getPreviewLightboxWidth());
        cfg.put("maxInputBytes", s.getMaxInputBytes());
        cfg.put("maxDimensionPx", s.getMaxDimensionPx());
        cfg.put("maxTotalPixels", s.getMaxTotalPixels());
        cfg.put("maxConcurrency", s.getMaxConcurrency());
        cfg.put("processTimeoutSeconds", s.getProcessTimeoutSeconds());
        cfg.put("cacheMaxBytes", s.getCacheMaxBytes());
        cfg.put("vipsBinaryPath", s.getVipsBinaryPath());

        VipsImageProcessor.EnvironmentStatus env = vipsProcessor.checkEnvironment();
        Map<String, Object> envMap = new LinkedHashMap<>();
        envMap.put("vipsAvailable", env.vipsAvailable);
        envMap.put("vipsVersion", env.vipsVersion);
        envMap.put("choomAvailable", env.choomAvailable);
        envMap.put("prlimitAvailable", env.prlimitAvailable);
        envMap.put("niceAvailable", env.niceAvailable);

        PreviewCacheService.CacheStats stats = cacheService.getStats();
        Map<String, Object> cacheMap = new LinkedHashMap<>();
        cacheMap.put("fileCount", stats.fileCount);
        cacheMap.put("totalBytes", stats.totalBytes);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("config", cfg);
        root.put("environment", envMap);
        root.put("cache", cacheMap);
        return root;
    }

    private static boolean boolVal(Map<String, Object> m, String key, boolean def) {
        Object v = m.get(key);
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof String) return Boolean.parseBoolean((String) v);
        return def;
    }

    private static int intVal(Map<String, Object> m, String key, int def) {
        Object v = m.get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try { return Integer.parseInt(((String) v).trim()); } catch (NumberFormatException ignored) { }
        }
        return def;
    }

    private static long longVal(Map<String, Object> m, String key, long def) {
        Object v = m.get(key);
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof String) {
            try { return Long.parseLong(((String) v).trim()); } catch (NumberFormatException ignored) { }
        }
        return def;
    }

    private static String strVal(Map<String, Object> m, String key, String def) {
        Object v = m.get(key);
        return (v instanceof String && !((String) v).isBlank()) ? ((String) v).trim() : def;
    }

    private static OptimizerSettings.UploadFormatMode modeVal(
            Map<String, Object> m, String key, OptimizerSettings.UploadFormatMode def) {
        Object v = m.get(key);
        if (v instanceof String) {
            try { return OptimizerSettings.UploadFormatMode.valueOf(((String) v).trim()); }
            catch (IllegalArgumentException ignored) { }
        }
        return def;
    }
}
