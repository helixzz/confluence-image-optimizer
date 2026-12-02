package com.helixzz.confluence.imgopt.config;

import com.atlassian.sal.api.pluginsettings.PluginSettings;
import com.atlassian.sal.api.pluginsettings.PluginSettingsFactory;
import com.atlassian.sal.api.transaction.TransactionTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Multi-node safe settings service backed by SAL PluginSettingsFactory.
 * Uses short prefixed string keys (< 100 chars) compatible with Confluence DC 9.x/10.x.
 */
public class OptimizerSettingsService {

    private static final Logger log = LoggerFactory.getLogger(OptimizerSettingsService.class);
    private static final String PREFIX = "imgopt.v1.";
    private static final long CACHE_TTL_MS = 5_000L;

    private final PluginSettingsFactory pluginSettingsFactory;
    private final TransactionTemplate transactionTemplate;

    private volatile OptimizerSettings cached;
    private volatile long cachedAtMs;

    public OptimizerSettingsService(PluginSettingsFactory pluginSettingsFactory,
                                    TransactionTemplate transactionTemplate) {
        this.pluginSettingsFactory = pluginSettingsFactory;
        this.transactionTemplate = transactionTemplate;
    }

    public OptimizerSettings getSettings() {
        long now = System.currentTimeMillis();
        OptimizerSettings local = cached;
        if (local != null && (now - cachedAtMs) < CACHE_TTL_MS) {
            return local;
        }
        OptimizerSettings loaded = loadFromStorage();
        cached = loaded;
        cachedAtMs = now;
        return loaded;
    }

    public OptimizerSettings saveSettings(OptimizerSettings settings) {
        transactionTemplate.execute(() -> {
            PluginSettings ps = pluginSettingsFactory.createGlobalSettings();
            ps.put(PREFIX + "uploadEnabled", Boolean.toString(settings.isUploadCompressionEnabled()));
            ps.put(PREFIX + "allowUserBypass", Boolean.toString(settings.isAllowUserBypassUpload()));
            ps.put(PREFIX + "uploadFormatMode", settings.getUploadFormatMode().name());
            ps.put(PREFIX + "uploadJpegQ", Integer.toString(settings.getUploadJpegQuality()));
            ps.put(PREFIX + "uploadWebpQ", Integer.toString(settings.getUploadWebpQuality()));
            ps.put(PREFIX + "uploadMinSavings", Integer.toString(settings.getUploadMinSavingsPercent()));
            ps.put(PREFIX + "previewEnabled", Boolean.toString(settings.isPreviewEnabled()));
            ps.put(PREFIX + "previewQ", Integer.toString(settings.getPreviewQuality()));
            ps.put(PREFIX + "previewInlineW", Integer.toString(settings.getPreviewMaxInlineWidth()));
            ps.put(PREFIX + "previewLightboxW", Integer.toString(settings.getPreviewLightboxWidth()));
            ps.put(PREFIX + "maxInputBytes", Long.toString(settings.getMaxInputBytes()));
            ps.put(PREFIX + "maxDimPx", Integer.toString(settings.getMaxDimensionPx()));
            ps.put(PREFIX + "maxTotalPixels", Long.toString(settings.getMaxTotalPixels()));
            ps.put(PREFIX + "maxConcurrency", Integer.toString(settings.getMaxConcurrency()));
            ps.put(PREFIX + "timeoutSec", Integer.toString(settings.getProcessTimeoutSeconds()));
            ps.put(PREFIX + "cacheMaxBytes", Long.toString(settings.getCacheMaxBytes()));
            ps.put(PREFIX + "vipsPath", settings.getVipsBinaryPath());
            return null;
        });
        cached = settings;
        cachedAtMs = System.currentTimeMillis();
        return settings;
    }

    public void invalidateCache() {
        cached = null;
        cachedAtMs = 0L;
    }

    private OptimizerSettings loadFromStorage() {
        OptimizerSettings d = OptimizerSettings.defaults();
        try {
            PluginSettings ps = pluginSettingsFactory.createGlobalSettings();
            return new OptimizerSettings(
                    getBool(ps, "uploadEnabled", d.isUploadCompressionEnabled()),
                    getBool(ps, "allowUserBypass", d.isAllowUserBypassUpload()),
                    getMode(ps, "uploadFormatMode", d.getUploadFormatMode()),
                    getInt(ps, "uploadJpegQ", d.getUploadJpegQuality()),
                    getInt(ps, "uploadWebpQ", d.getUploadWebpQuality()),
                    getInt(ps, "uploadMinSavings", d.getUploadMinSavingsPercent()),
                    getBool(ps, "previewEnabled", d.isPreviewEnabled()),
                    getInt(ps, "previewQ", d.getPreviewQuality()),
                    getInt(ps, "previewInlineW", d.getPreviewMaxInlineWidth()),
                    getInt(ps, "previewLightboxW", d.getPreviewLightboxWidth()),
                    getLong(ps, "maxInputBytes", d.getMaxInputBytes()),
                    getInt(ps, "maxDimPx", d.getMaxDimensionPx()),
                    getLong(ps, "maxTotalPixels", d.getMaxTotalPixels()),
                    getInt(ps, "maxConcurrency", d.getMaxConcurrency()),
                    getInt(ps, "timeoutSec", d.getProcessTimeoutSeconds()),
                    getLong(ps, "cacheMaxBytes", d.getCacheMaxBytes()),
                    getStr(ps, "vipsPath", d.getVipsBinaryPath())
            );
        } catch (Exception e) {
            log.warn("Failed to load image optimizer settings, falling back to defaults: {}", e.getMessage());
            return d;
        }
    }

    private static String getStr(PluginSettings ps, String key, String def) {
        Object val = ps.get(PREFIX + key);
        return (val instanceof String && !((String) val).isEmpty()) ? (String) val : def;
    }

    private static boolean getBool(PluginSettings ps, String key, boolean def) {
        String s = getStr(ps, key, null);
        return s == null ? def : Boolean.parseBoolean(s);
    }

    private static int getInt(PluginSettings ps, String key, int def) {
        String s = getStr(ps, key, null);
        if (s == null) return def;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException ignored) {
            return def;
        }
    }

    private static long getLong(PluginSettings ps, String key, long def) {
        String s = getStr(ps, key, null);
        if (s == null) return def;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException ignored) {
            return def;
        }
    }

    private static OptimizerSettings.UploadFormatMode getMode(
            PluginSettings ps, String key, OptimizerSettings.UploadFormatMode def) {
        String s = getStr(ps, key, null);
        if (s == null) return def;
        try {
            return OptimizerSettings.UploadFormatMode.valueOf(s);
        } catch (IllegalArgumentException ignored) {
            return def;
        }
    }
}
