package com.helixzz.confluence.imgopt.servlet;

import com.atlassian.sal.api.user.UserKey;
import com.atlassian.sal.api.user.UserManager;
import com.helixzz.confluence.imgopt.config.OptimizerSettings;
import com.helixzz.confluence.imgopt.config.OptimizerSettingsService;
import com.helixzz.confluence.imgopt.core.PreviewCacheService;
import com.helixzz.confluence.imgopt.core.VipsImageProcessor;

import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.Locale;

/**
 * System Administrator configuration page for Confluence Image Optimizer.
 * Auto-selects English or Simplified Chinese based on request locale.
 * Mapped at /plugins/servlet/img-opt/admin
 */
public class AdminConfigServlet extends HttpServlet {

    private final UserManager salUserManager;
    private final OptimizerSettingsService settingsService;
    private final VipsImageProcessor vipsProcessor;
    private final PreviewCacheService cacheService;

    public AdminConfigServlet(
            UserManager salUserManager,
            OptimizerSettingsService settingsService,
            VipsImageProcessor vipsProcessor,
            PreviewCacheService cacheService) {
        this.salUserManager = salUserManager;
        this.settingsService = settingsService;
        this.vipsProcessor = vipsProcessor;
        this.cacheService = cacheService;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        UserKey userKey = salUserManager.getRemoteUserKey(req);
        if (userKey == null) {
            resp.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Authentication required");
            return;
        }
        if (!salUserManager.isSystemAdmin(userKey)) {
            resp.sendError(HttpServletResponse.SC_FORBIDDEN, "System Administrator privileges required");
            return;
        }

        boolean zh = isChinese(req);
        OptimizerSettings s = settingsService.getSettings();
        VipsImageProcessor.EnvironmentStatus env = vipsProcessor.checkEnvironment();
        PreviewCacheService.CacheStats stats = cacheService.getStats();
        String ctx = req.getContextPath() == null ? "" : req.getContextPath();

        resp.setContentType("text/html; charset=UTF-8");
        resp.setHeader("Cache-Control", "no-store");
        resp.setHeader("X-Content-Type-Options", "nosniff");

        PrintWriter out = resp.getWriter();
        out.write("<!DOCTYPE html><html lang=\"" + (zh ? "zh-CN" : "en") + "\"><head><meta charset=\"UTF-8\">");
        out.write("<title>Confluence Image Optimizer - " + (zh ? "管理配置" : "Administration") + "</title>");
        out.write("<meta name=\"decorator\" content=\"atl.admin\">");
        out.write("<style>");
        out.write(".imgopt-admin{max-width:860px;margin:20px auto;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;color:#172b4d;}");
        out.write(".imgopt-card{background:#fff;border:1px solid #dfe1e6;border-radius:6px;padding:18px 22px;margin-bottom:18px;}");
        out.write(".imgopt-card h2{margin:0 0 14px;font-size:16px;border-bottom:1px solid #ebecf0;padding-bottom:8px;}");
        out.write(".imgopt-row{display:flex;align-items:center;justify-content:space-between;padding:8px 0;gap:16px;}");
        out.write(".imgopt-row label{font-weight:500;flex:1;}");
        out.write(".imgopt-row .desc{display:block;font-weight:400;font-size:12px;color:#5e6c84;margin-top:2px;}");
        out.write(".imgopt-row input[type=number],.imgopt-row select{width:190px;padding:6px 8px;border:1px solid #c1c7d0;border-radius:4px;}");
        out.write(".imgopt-badge{display:inline-block;padding:2px 8px;border-radius:10px;font-size:12px;font-weight:600;}");
        out.write(".imgopt-ok{background:#e3fcef;color:#006644;}.imgopt-bad{background:#ffebe6;color:#bf2600;}");
        out.write(".imgopt-actions{display:flex;gap:12px;align-items:center;margin-top:12px;}");
        out.write(".imgopt-btn{padding:8px 16px;border-radius:4px;border:none;cursor:pointer;font-weight:600;font-size:14px;}");
        out.write(".imgopt-btn-primary{background:#0052cc;color:#fff;}.imgopt-btn-danger{background:#de350b;color:#fff;}");
        out.write("#imgopt-msg{font-size:13px;font-weight:500;}");
        out.write("</style></head><body><div class=\"imgopt-admin\">");
        out.write("<h1>Confluence Image Optimizer</h1>");

        out.write("<div class=\"imgopt-card\"><h2>" + (zh ? "运行环境与缓存状态" : "Runtime Environment & Cache") + "</h2>");
        out.write("<div class=\"imgopt-row\"><span>" + (zh ? "libvips 引擎" : "libvips Engine") + " (" + esc(s.getVipsBinaryPath()) + ")</span>"
                + badge(env.vipsAvailable, env.vipsVersion) + "</div>");
        out.write("<div class=\"imgopt-row\"><span>" + (zh ? "OOM 保护 (choom +500) / 资源限制 (prlimit) / 降优先级 (nice)" : "OOM Guard (choom +500) / Resource Caps (prlimit) / Priority (nice)") + "</span><span>"
                + badge(env.choomAvailable, "choom") + " "
                + badge(env.prlimitAvailable, "prlimit") + " "
                + badge(env.niceAvailable, "nice") + "</span></div>");
        String cacheStatText = zh
                ? stats.fileCount + " 个文件，共 " + String.format("%.2f MB", stats.totalBytes / (1024.0 * 1024.0))
                  + "（上限 " + (s.getCacheMaxBytes() / (1024L * 1024L)) + " MB）"
                : stats.fileCount + " files, " + String.format("%.2f MB", stats.totalBytes / (1024.0 * 1024.0))
                  + " (quota " + (s.getCacheMaxBytes() / (1024L * 1024L)) + " MB)";
        out.write("<div class=\"imgopt-row\"><span>" + (zh ? "预览磁盘缓存" : "Preview Disk Cache")
                + "</span><span id=\"imgopt-cache-stat\">" + cacheStatText + "</span></div>");
        out.write("<div class=\"imgopt-actions\"><button type=\"button\" class=\"imgopt-btn imgopt-btn-danger\" id=\"imgopt-clear-cache\">"
                + (zh ? "清空预览缓存" : "Clear Preview Cache") + "</button></div>");
        out.write("</div>");

        out.write("<form id=\"imgopt-form\">");
        out.write("<div class=\"imgopt-card\"><h2>" + (zh ? "方向 1：上传时服务器端自动压缩（保持原尺寸）" : "1. Server-Side Upload Compression (Original Dimensions)") + "</h2>");
        out.write(checkboxRow("uploadCompressionEnabled",
                zh ? "启用上传自动压缩" : "Enable automatic upload compression",
                zh ? "拦截上传图片并执行保持原尺寸的高质量重编码" : "Intercept uploaded images and re-encode while preserving original pixel dimensions",
                s.isUploadCompressionEnabled()));
        out.write(checkboxRow("allowUserBypassUpload",
                zh ? "允许用户在上传界面手动关闭压缩" : "Allow users to toggle compression off per upload",
                zh ? "默认勾选压缩，用户可按需取消以保留原图" : "Checked by default; users can uncheck in the editor or attachment form to keep the original",
                s.isAllowUserBypassUpload()));
        out.write("<div class=\"imgopt-row\"><label>" + (zh ? "目标格式策略" : "Target Format Strategy")
                + "<span class=\"desc\">" + (zh
                ? "COMPATIBLE：无透明 PNG→JPEG、透明 PNG 保 PNG（100% 兼容 Scroll PDF/Word）；WEBP：极限瘦身"
                : "COMPATIBLE: opaque PNG→JPEG, alpha PNG→PNG (100% Scroll PDF/Word compatible); WEBP: maximum savings")
                + "</span></label><select name=\"uploadFormatMode\">"
                + option("COMPATIBLE", zh ? "COMPATIBLE (推荐)" : "COMPATIBLE (Recommended)", s.getUploadFormatMode().name())
                + option("WEBP", zh ? "WEBP (极限压缩)" : "WEBP (Max Compression)", s.getUploadFormatMode().name())
                + "</select></div>");
        out.write(numberRow("uploadJpegQuality",
                zh ? "JPEG 重编码质量 (50-95)" : "JPEG Quality (50-95)",
                zh ? "推荐 80-85" : "Recommended: 80-85", s.getUploadJpegQuality(), 50, 95));
        out.write(numberRow("uploadWebpQuality",
                zh ? "WebP 重编码质量 (50-95)" : "WebP Quality (50-95)",
                zh ? "推荐 78-84" : "Recommended: 78-84", s.getUploadWebpQuality(), 50, 95));
        out.write(numberRow("uploadMinSavingsPercent",
                zh ? "最小节省比例门槛 (%)" : "Minimum Size Savings Threshold (%)",
                zh ? "压缩后未节省达到该比例则保留原图" : "Keep original file if re-encoding saves less than this percentage",
                s.getUploadMinSavingsPercent(), 1, 50));
        out.write("</div>");

        out.write("<div class=\"imgopt-card\"><h2>" + (zh ? "方向 2：查看页懒加载 + 自适应低分辨率预览" : "2. Lazy Loading & Adaptive Low-Res Previews") + "</h2>");
        out.write(checkboxRow("previewEnabled",
                zh ? "启用查看页懒加载与预览" : "Enable view-page lazy loading & adaptive previews",
                zh ? "不影响编辑器和 Scroll PDF/Word 导出" : "Skips editor, REST APIs, and Scroll PDF/Word exporters automatically",
                s.isPreviewEnabled()));
        out.write(numberRow("previewQuality",
                zh ? "预览图质量 (50-95)" : "Preview Quality (50-95)",
                zh ? "推荐 78-82（WebP 优先）" : "Recommended: 78-82 (WebP preferred with automatic JPEG fallback)",
                s.getPreviewQuality(), 50, 95));
        out.write("<div class=\"imgopt-row\"><label>" + (zh ? "页面正文内嵌最大宽度档位" : "Max Inline Preview Width Bucket")
                + "<span class=\"desc\">" + (zh ? "按实际展示宽度 2x Retina 量化到此上限" : "Quantizes 2x Retina display width up to this cap")
                + "</span></label><select name=\"previewMaxInlineWidth\">"
                + bucketOptions(s.getPreviewMaxInlineWidth()) + "</select></div>");
        out.write("<div class=\"imgopt-row\"><label>" + (zh ? "灯箱点击放大默认宽度档位" : "Lightbox Default Preview Width Bucket")
                + "<span class=\"desc\">" + (zh ? "默认 1920（1080p），点击“加载原图”后再拉原图" : "Defaults to 1920 (1080p); full original loads only on explicit click")
                + "</span></label><select name=\"previewLightboxWidth\">"
                + bucketOptions(s.getPreviewLightboxWidth()) + "</select></div>");
        out.write("</div>");

        out.write("<div class=\"imgopt-card\"><h2>" + (zh ? "安全与资源限制" : "Security & Resource Limits") + "</h2>");
        out.write(numberRow("maxConcurrency",
                zh ? "最大并发子进程数 (1-4)" : "Max Concurrent libvips Processes (1-4)",
                zh ? "内存紧张主机建议保持 1-2" : "Keep at 1-2 on memory-constrained hosts",
                s.getMaxConcurrency(), 1, 4));
        out.write(numberRow("processTimeoutSeconds",
                zh ? "单图处理超时（秒）" : "Per-Image Process Timeout (seconds)",
                zh ? "超时自动强杀进程树并回退原图" : "Force-kills process tree on timeout and falls back to original",
                s.getProcessTimeoutSeconds(), 5, 60));
        out.write(numberRow("cacheMaxMb",
                zh ? "预览缓存最大磁盘配额 (MB)" : "Preview Cache Disk Quota (MB)",
                zh ? "超出后自动按 LRU 清理" : "Automatically evicted via LRU when exceeded",
                (int) (s.getCacheMaxBytes() / (1024L * 1024L)), 64, 20480));
        out.write("</div>");

        out.write("<div class=\"imgopt-actions\">"
                + "<button type=\"submit\" class=\"imgopt-btn imgopt-btn-primary\">" + (zh ? "保存配置" : "Save Settings") + "</button>"
                + "<span id=\"imgopt-msg\"></span></div>");
        out.write("</form></div>");

        String msgSaving = zh ? "保存中..." : "Saving...";
        String msgSaved = zh ? "配置已保存！" : "Settings saved!";
        String msgErr = zh ? "保存失败: " : "Save failed: ";
        String msgCleared = zh ? "已清理 " : "Cleared ";
        String msgClearedMid = zh ? " 个文件（当前剩余 " : " files (remaining ";
        String msgClearedEnd = zh ? " 个）" : ")";

        out.write("<script>(function(){"
                + "var base=" + jsString(ctx + "/rest/img-opt/1.0") + ";"
                + "var msg=document.getElementById('imgopt-msg');"
                + "document.getElementById('imgopt-form').addEventListener('submit',function(e){"
                + "e.preventDefault();var f=e.target;"
                + "var body={"
                + "uploadCompressionEnabled:f.uploadCompressionEnabled.checked,"
                + "allowUserBypassUpload:f.allowUserBypassUpload.checked,"
                + "uploadFormatMode:f.uploadFormatMode.value,"
                + "uploadJpegQuality:parseInt(f.uploadJpegQuality.value,10),"
                + "uploadWebpQuality:parseInt(f.uploadWebpQuality.value,10),"
                + "uploadMinSavingsPercent:parseInt(f.uploadMinSavingsPercent.value,10),"
                + "previewEnabled:f.previewEnabled.checked,"
                + "previewQuality:parseInt(f.previewQuality.value,10),"
                + "previewMaxInlineWidth:parseInt(f.previewMaxInlineWidth.value,10),"
                + "previewLightboxWidth:parseInt(f.previewLightboxWidth.value,10),"
                + "maxConcurrency:parseInt(f.maxConcurrency.value,10),"
                + "processTimeoutSeconds:parseInt(f.processTimeoutSeconds.value,10),"
                + "cacheMaxBytes:parseInt(f.cacheMaxMb.value,10)*1024*1024"
                + "};"
                + "msg.textContent=" + jsString(msgSaving) + ";"
                + "fetch(base+'/config',{method:'PUT',headers:{'Content-Type':'application/json','X-Atlassian-Token':'no-check'},body:JSON.stringify(body)})"
                + ".then(function(r){if(!r.ok)throw new Error('HTTP '+r.status);return r.json();})"
                + ".then(function(){msg.style.color='#006644';msg.textContent=" + jsString(msgSaved) + ";})"
                + ".catch(function(err){msg.style.color='#bf2600';msg.textContent=" + jsString(msgErr) + "+err.message;});"
                + "});"
                + "document.getElementById('imgopt-clear-cache').addEventListener('click',function(){"
                + "fetch(base+'/cache/clear',{method:'POST',headers:{'X-Atlassian-Token':'no-check'}})"
                + ".then(function(r){if(!r.ok)throw new Error('HTTP '+r.status);return r.json();})"
                + ".then(function(d){document.getElementById('imgopt-cache-stat').textContent="
                + jsString(msgCleared) + "+d.deletedFiles+" + jsString(msgClearedMid) + "+d.remainingFiles+" + jsString(msgClearedEnd) + ";})"
                + ".catch(function(err){alert(err.message);});"
                + "});"
                + "})();</script></body></html>");
    }

    private static boolean isChinese(HttpServletRequest req) {
        Locale loc = req.getLocale();
        return loc != null && "zh".equalsIgnoreCase(loc.getLanguage());
    }

    private static String badge(boolean ok, String text) {
        return "<span class=\"imgopt-badge " + (ok ? "imgopt-ok" : "imgopt-bad") + "\">" + esc(text) + "</span>";
    }

    private static String checkboxRow(String name, String label, String desc, boolean checked) {
        return "<div class=\"imgopt-row\"><label for=\"f_" + name + "\">" + esc(label)
                + "<span class=\"desc\">" + esc(desc) + "</span></label>"
                + "<input id=\"f_" + name + "\" type=\"checkbox\" name=\"" + name + "\""
                + (checked ? " checked" : "") + "></div>";
    }

    private static String numberRow(String name, String label, String desc, int value, int min, int max) {
        return "<div class=\"imgopt-row\"><label for=\"f_" + name + "\">" + esc(label)
                + "<span class=\"desc\">" + esc(desc) + "</span></label>"
                + "<input id=\"f_" + name + "\" type=\"number\" name=\"" + name + "\" value=\"" + value
                + "\" min=\"" + min + "\" max=\"" + max + "\"></div>";
    }

    private static String option(String val, String label, String current) {
        return "<option value=\"" + esc(val) + "\"" + (val.equals(current) ? " selected" : "") + ">" + esc(label) + "</option>";
    }

    private static String bucketOptions(int current) {
        StringBuilder sb = new StringBuilder();
        for (int b : OptimizerSettings.ALLOWED_WIDTH_BUCKETS) {
            sb.append(option(Integer.toString(b), b + " px", Integer.toString(current)));
        }
        return sb.toString();
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static String jsString(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("<", "\\u003c") + "\"";
    }
}
