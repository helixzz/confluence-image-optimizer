package com.helixzz.confluence.imgopt.filter;

import com.atlassian.confluence.user.AuthenticatedUserThreadLocal;
import com.atlassian.confluence.user.ConfluenceUser;
import com.helixzz.confluence.imgopt.config.OptimizerSettings;
import com.helixzz.confluence.imgopt.config.OptimizerSettingsService;
import com.helixzz.confluence.imgopt.core.UploadCompressionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ReadListener;
import javax.servlet.ServletException;
import javax.servlet.ServletInputStream;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.Cookie;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletRequestWrapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;

/**
 * Intercepts authenticated Confluence image uploads (drag-and-drop/paste raw stream,
 * attachments form multipart, REST API multipart) and performs dimension-preserving
 * server-side compression before Confluence stores the attachment.
 */
public class UploadCompressionFilter implements Filter {

    private static final Logger log = LoggerFactory.getLogger(UploadCompressionFilter.class);
    private static final long MULTIPART_OVERHEAD_ALLOWANCE = 2L * 1024L * 1024L;
    private static final String BYPASS_COOKIE_NAME = "imgopt_upload_compress";

    private final OptimizerSettingsService settingsService;
    private final UploadCompressionService compressionService;

    public UploadCompressionFilter(
            OptimizerSettingsService settingsService,
            UploadCompressionService compressionService) {
        this.settingsService = settingsService;
        this.compressionService = compressionService;
    }

    @Override
    public void init(FilterConfig filterConfig) {
        // no-op
    }

    @Override
    public void destroy() {
        // no-op
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!(request instanceof HttpServletRequest req)) {
            chain.doFilter(request, response);
            return;
        }
        if (!"POST".equalsIgnoreCase(req.getMethod()) || !isUploadEndpoint(req)) {
            chain.doFilter(request, response);
            return;
        }

        // Security: never buffer or invoke image processor for unauthenticated requests
        ConfluenceUser user = AuthenticatedUserThreadLocal.get();
        if (user == null) {
            chain.doFilter(request, response);
            return;
        }

        OptimizerSettings settings = settingsService.getSettings();
        if (!settings.isUploadCompressionEnabled()) {
            chain.doFilter(request, response);
            return;
        }

        // Respect user-selected toggle (default ON; user may uncheck if admin permits)
        if (settings.isAllowUserBypassUpload() && isUserBypassRequested(req)) {
            log.debug("Upload compression bypassed by authenticated user {}", user.getName());
            chain.doFilter(request, response);
            return;
        }

        long maxReadBytes = settings.getMaxInputBytes() + MULTIPART_OVERHEAD_ALLOWANCE;
        long declaredLength = req.getContentLengthLong();
        if (declaredLength > maxReadBytes) {
            chain.doFilter(request, response);
            return;
        }

        String contentType = req.getContentType();
        if (contentType == null) {
            chain.doFilter(request, response);
            return;
        }

        String lowerCt = contentType.toLowerCase();
        try {
            if (lowerCt.startsWith("multipart/form-data")) {
                handleMultipartUpload(req, response, chain, settings, maxReadBytes, contentType);
            } else if (isRawDragAndDropUpload(req, lowerCt)) {
                handleRawUpload(req, response, chain, maxReadBytes, contentType);
            } else {
                chain.doFilter(request, response);
            }
        } catch (Exception e) {
            log.warn("Upload compression filter error (fail-open): {}", e.getMessage());
            chain.doFilter(request, response);
        }
    }

    private void handleRawUpload(
            HttpServletRequest req,
            ServletResponse response,
            FilterChain chain,
            long maxReadBytes,
            String contentType) throws IOException, ServletException {
        BoundedRead read = readBounded(req.getInputStream(), maxReadBytes);
        if (read.exceeded) {
            chain.doFilter(new ReplayRequestWrapper(req, read.bytes, read.remaining, null, null, null), response);
            return;
        }

        String origFileName = req.getParameter("filename");
        if (origFileName == null || origFileName.isBlank()) {
            origFileName = req.getHeader("X-File-Name");
        }
        UploadCompressionService.CompressionOutcome outcome =
                compressionService.maybeCompress(read.bytes, origFileName, contentType);

        if (outcome.isCompressed()) {
            String newFileName = outcome.getFileName();
            chain.doFilter(
                    new ReplayRequestWrapper(req, outcome.getBytes(), null, outcome.getContentType(), origFileName, newFileName),
                    response);
        } else {
            chain.doFilter(new ReplayRequestWrapper(req, read.bytes, null, null, null, null), response);
        }
    }

    private void handleMultipartUpload(
            HttpServletRequest req,
            ServletResponse response,
            FilterChain chain,
            OptimizerSettings settings,
            long maxReadBytes,
            String contentType) throws IOException, ServletException {
        String boundary = MultipartRewriter.extractBoundary(contentType);
        if (boundary == null) {
            chain.doFilter(req, response);
            return;
        }

        BoundedRead read = readBounded(req.getInputStream(), maxReadBytes);
        if (read.exceeded) {
            chain.doFilter(new ReplayRequestWrapper(req, read.bytes, read.remaining, null, null, null), response);
            return;
        }

        MultipartRewriter.RewriteResult res = MultipartRewriter.rewrite(
                read.bytes, boundary, settings.isAllowUserBypassUpload(), compressionService);

        if (res.modified) {
            chain.doFilter(new ReplayRequestWrapper(req, res.body, null, null, null, null), response);
        } else {
            chain.doFilter(new ReplayRequestWrapper(req, read.bytes, null, null, null, null), response);
        }
    }

    private static boolean isUploadEndpoint(HttpServletRequest req) {
        String uri = req.getRequestURI();
        if (uri == null) return false;
        String ctx = req.getContextPath();
        String path = (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx)) ? uri.substring(ctx.length()) : uri;

        if ("/plugins/drag-and-drop/upload.action".equals(path)
                || "/pages/doattachfile.action".equals(path)
                || "/pages/plugins/attachments/doattachfile.action".equals(path)) {
            return true;
        }
        return path.startsWith("/rest/api/content/") && path.contains("/child/attachment");
    }

    private static boolean isRawDragAndDropUpload(HttpServletRequest req, String lowerCt) {
        String uri = req.getRequestURI();
        if (uri == null || !uri.endsWith("/plugins/drag-and-drop/upload.action")) {
            return false;
        }
        return lowerCt.startsWith("image/") || lowerCt.startsWith("application/octet-stream");
    }

    private static boolean isUserBypassRequested(HttpServletRequest req) {
        String param = req.getParameter("imgOptCompress");
        if (isFalseToken(param)) {
            return true;
        }
        String hdr = req.getHeader("X-ImgOpt-Compress");
        if (isFalseToken(hdr)) {
            return true;
        }
        Cookie[] cookies = req.getCookies();
        if (cookies != null) {
            for (Cookie c : cookies) {
                if (BYPASS_COOKIE_NAME.equals(c.getName()) && isFalseToken(c.getValue())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isFalseToken(String val) {
        if (val == null) return false;
        String v = val.trim();
        return "false".equalsIgnoreCase(v) || "0".equals(v) || "off".equalsIgnoreCase(v);
    }

    private static BoundedRead readBounded(InputStream in, long maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        long total = 0;
        int r;
        while ((r = in.read(buf)) != -1) {
            out.write(buf, 0, r);
            total += r;
            if (total > maxBytes) {
                return new BoundedRead(out.toByteArray(), in, true);
            }
        }
        return new BoundedRead(out.toByteArray(), null, false);
    }

    private static final class BoundedRead {
        final byte[] bytes;
        final InputStream remaining;
        final boolean exceeded;

        BoundedRead(byte[] bytes, InputStream remaining, boolean exceeded) {
            this.bytes = bytes;
            this.remaining = remaining;
            this.exceeded = exceeded;
        }
    }

    private static final class ReplayRequestWrapper extends HttpServletRequestWrapper {
        private final byte[] body;
        private final InputStream tail;
        private final String overriddenContentType;
        private final String overriddenFileName;
        private final String originalFileName;
        private ServletInputStream cachedStream;

        ReplayRequestWrapper(HttpServletRequest request, byte[] body, InputStream tail,
                             String overriddenContentType, String originalFileName, String overriddenFileName) {
            super(request);
            this.body = body;
            this.tail = tail;
            this.overriddenContentType = overriddenContentType;
            this.originalFileName = originalFileName;
            this.overriddenFileName = overriddenFileName;
        }

        @Override
        public ServletInputStream getInputStream() {
            if (cachedStream == null) {
                InputStream src = (tail == null)
                        ? new ByteArrayInputStream(body)
                        : new SequenceInputStream(new ByteArrayInputStream(body), tail);
                cachedStream = new DelegatingServletInputStream(src);
            }
            return cachedStream;
        }

        @Override
        public int getContentLength() {
            return tail == null ? body.length : super.getContentLength();
        }

        @Override
        public long getContentLengthLong() {
            return tail == null ? body.length : super.getContentLengthLong();
        }

        @Override
        public String getContentType() {
            return overriddenContentType != null ? overriddenContentType : super.getContentType();
        }

        @Override
        public String getHeader(String name) {
            if (name != null) {
                if ("Content-Length".equalsIgnoreCase(name) && tail == null) {
                    return Long.toString(body.length);
                }
                if ("Content-Type".equalsIgnoreCase(name) && overriddenContentType != null) {
                    return overriddenContentType;
                }
                if ("X-File-Name".equalsIgnoreCase(name) && overriddenFileName != null && super.getHeader(name) != null) {
                    return overriddenFileName;
                }
            }
            return super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            if (name != null) {
                if ("Content-Length".equalsIgnoreCase(name) && tail == null) {
                    return Collections.enumeration(Collections.singletonList(Long.toString(body.length)));
                }
                if ("Content-Type".equalsIgnoreCase(name) && overriddenContentType != null) {
                    return Collections.enumeration(Collections.singletonList(overriddenContentType));
                }
                if ("X-File-Name".equalsIgnoreCase(name) && overriddenFileName != null && super.getHeader(name) != null) {
                    return Collections.enumeration(Collections.singletonList(overriddenFileName));
                }
            }
            return super.getHeaders(name);
        }

        @Override
        public int getIntHeader(String name) {
            if ("Content-Length".equalsIgnoreCase(name) && tail == null) {
                return body.length;
            }
            return super.getIntHeader(name);
        }

        @Override
        public String getParameter(String name) {
            if ("filename".equals(name) && overriddenFileName != null) {
                return overriddenFileName;
            }
            if ("mimeType".equals(name) && overriddenContentType != null && super.getParameter(name) != null) {
                return overriddenContentType;
            }
            if ("size".equals(name) && tail == null && super.getParameter(name) != null) {
                return Long.toString(body.length);
            }
            return super.getParameter(name);
        }

        @Override
        public String[] getParameterValues(String name) {
            if ("filename".equals(name) && overriddenFileName != null) {
                return new String[]{overriddenFileName};
            }
            if ("mimeType".equals(name) && overriddenContentType != null && super.getParameter(name) != null) {
                return new String[]{overriddenContentType};
            }
            if ("size".equals(name) && tail == null && super.getParameter(name) != null) {
                return new String[]{Long.toString(body.length)};
            }
            return super.getParameterValues(name);
        }

        @Override
        public Map<String, String[]> getParameterMap() {
            if (overriddenFileName == null && overriddenContentType == null && tail != null) {
                return super.getParameterMap();
            }
            Map<String, String[]> map = new HashMap<>(super.getParameterMap());
            if (overriddenFileName != null) {
                map.put("filename", new String[]{overriddenFileName});
            }
            if (overriddenContentType != null && map.containsKey("mimeType")) {
                map.put("mimeType", new String[]{overriddenContentType});
            }
            if (tail == null && map.containsKey("size")) {
                map.put("size", new String[]{Long.toString(body.length)});
            }
            return Collections.unmodifiableMap(map);
        }

        @Override
        public String getQueryString() {
            String qs = super.getQueryString();
            if (qs == null || overriddenFileName == null || originalFileName == null
                    || overriddenFileName.equals(originalFileName)) {
                return qs;
            }
            String encOld = URLEncoder.encode(originalFileName, StandardCharsets.UTF_8);
            String encNew = URLEncoder.encode(overriddenFileName, StandardCharsets.UTF_8);
            return qs.replace("filename=" + encOld, "filename=" + encNew)
                     .replace("filename=" + originalFileName, "filename=" + encNew);
        }
    }

    private static final class DelegatingServletInputStream extends ServletInputStream {
        private final InputStream delegate;
        private boolean finished;

        DelegatingServletInputStream(InputStream delegate) {
            this.delegate = delegate;
        }

        @Override
        public int read() throws IOException {
            int b = delegate.read();
            if (b == -1) finished = true;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = delegate.read(b, off, len);
            if (n == -1) finished = true;
            return n;
        }

        @Override
        public boolean isFinished() {
            return finished;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            // synchronous servlet stream
        }
    }
}
